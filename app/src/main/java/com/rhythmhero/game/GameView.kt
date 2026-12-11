package com.rhythmhero.game

import android.content.Context
import android.graphics.*
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class GameView(
    context: Context,
    private val audioUri: Uri,
    private val isRecordMode: Boolean,
    private val initialNotes: MutableList<NoteData>,
    private val savedHighScore: Int,
    private val audioOffsetMs: Long,
    private val noteSpeedMultiplier: Float,
    private val onPauseRequested: () -> Unit,
    private val onGameFinished: (GameResult) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private var gameThread: Thread? = null
    @Volatile private var isRunning = false
    @Volatile private var isPaused = false
    private var mediaPlayer: MediaPlayer? = null
    private val stemPlayers = mutableListOf<MediaPlayer>()
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    // Jeda persiapan 3 detik sebelum lagu dimulai
    private val countdownDurationMs = 3000L
    @Volatile private var isCountingDown = true
    private var countdownStartTimeMs = 0L
    private var countdownPausedElapsedMs = 0L
    private var goFlashAlpha = 0

    // Sistem Star Power 2x Otomatis (penuh setelah menekan 100 note)
    private var starPowerNotesHit = 0
    private val starPowerTargetNotes = 100
    private var isStarPowerActive = false
    private var starPowerRemainingMs = 0f
    private val starPowerDurationMs = 8000f
    private var lastFrameRealTimeMs = 0L

    private val laneColors = intArrayOf(
        Color.parseColor("#00E676"), // Hijau
        Color.parseColor("#FF1744"), // Merah
        Color.parseColor("#FFEA00"), // Kuning
        Color.parseColor("#00B0FF")  // Biru
    )

    private val laneDarkColors = intArrayOf(
        Color.parseColor("#007A3D"),
        Color.parseColor("#9E0022"),
        Color.parseColor("#9E8E00"),
        Color.parseColor("#006094")
    )

    private val lanePressed = BooleanArray(4)
    private val laneHitFlash = FloatArray(4)
    private val recordPressStartTime = LongArray(4) { -1L }
    private val recordedNotes = CopyOnWriteArrayList<NoteData>()
    private val notes = initialNotes

    private val noteTravelTimeMs = (1450f / noteSpeedMultiplier).toLong()
    private val perfectWindowMs = 80L
    private val goodWindowMs = 155L

    private var score = 0
    private var highScore = savedHighScore
    private var combo = 0
    private var maxCombo = 0
    private var perfectCount = 0
    private var goodCount = 0
    private var missCount = 0

    private var lastJudgement = ""
    private var lastJudgementColor = Color.WHITE
    private var judgementAlpha = 0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trapezoidPath = Path()
    private val laneHighlightPath = Path()
    private val holdRibbonPath = Path()

    // Dimensi papan trapesium dengan bagian bawah sedikit lebih lebar
    private var centerX = 0f
    private var topHalfWidth = 0f
    private var bottomHalfWidth = 0f
    private var hitLineY = 0f
    private var hitLineHalfWidth = 0f
    private var baseNoteRadiusX = 46f

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        calculateLayoutDimensions(width, height)
        if (mediaPlayer == null) {
            startAudioAndLoop()
        } else if (!isRunning) {
            isRunning = true
            lastFrameRealTimeMs = SystemClock.elapsedRealtime()
            gameThread = Thread(this)
            gameThread?.start()
        }
    }

    private fun calculateLayoutDimensions(w: Int, h: Int) {
        centerX = w / 2f
        topHalfWidth = (w * 0.085f).coerceAtLeast(72f)
        // Bagian bawah trapesium dibuat agak lebar agar 4 jalur terasa lebih lega
        bottomHalfWidth = (w * 0.345f).coerceIn(h * 0.48f, w * 0.39f)
        hitLineY = h * 0.84f
        hitLineHalfWidth = getHalfWidthAtY(hitLineY)
        val hitLaneWidth = (hitLineHalfWidth * 2f) / 4f
        baseNoteRadiusX = min(hitLaneWidth * 0.36f, h * 0.088f)
    }

    private fun getHalfWidthAtY(y: Float): Float {
        if (height <= 0) return bottomHalfWidth
        val t = (y / height.toFloat()).coerceIn(0f, 1.15f)
        return topHalfWidth + (bottomHalfWidth - topHalfWidth) * t
    }

    private fun getHighwayX(u: Float, y: Float): Float {
        val halfW = getHalfWidthAtY(y)
        return centerX + ((u - 0.5f) * 2f * halfW)
    }

    private fun startAudioAndLoop() {
        try {
            val mainPlayer = MediaPlayer().apply {
                setDataSource(context, audioUri)
                prepare()
            }
            mediaPlayer = mainPlayer

            val allPlayers = mutableListOf(mainPlayer)

            // Muat file audio stem pendamping jika berasal dari impor .sng
            if (audioUri.scheme == "file") {
                val mainFile = audioUri.path?.let { File(it) }
                val parentDir = mainFile?.parentFile
                if (parentDir != null && parentDir.parentFile?.name == "sng_songs") {
                    parentDir.listFiles()?.forEach { sibling ->
                        if (sibling.isFile && sibling.absolutePath != mainFile.absolutePath) {
                            try {
                                val sp = MediaPlayer().apply {
                                    setDataSource(sibling.absolutePath)
                                    prepare()
                                }
                                stemPlayers.add(sp)
                                allPlayers.add(sp)
                            } catch (_: Exception) {}
                        }
                    }
                }
            }

            // Pasang listener selesai pada trek audio yang durasinya paling panjang
            val longestPlayer = allPlayers.maxByOrNull {
                try { it.duration } catch (_: Exception) { 0 }
            } ?: mainPlayer

            longestPlayer.setOnCompletionListener {
                stopGame(completed = true)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        isRunning = true
        isPaused = false
        isCountingDown = true
        countdownStartTimeMs = SystemClock.elapsedRealtime()
        countdownPausedElapsedMs = 0L
        lastFrameRealTimeMs = SystemClock.elapsedRealtime()

        gameThread = Thread(this)
        gameThread?.start()
    }

    fun pauseGame() {
        if (!isRunning || isPaused) return
        val currentTime = getCurrentSongTime()
        isPaused = true

        if (isCountingDown) {
            countdownPausedElapsedMs = (SystemClock.elapsedRealtime() - countdownStartTimeMs)
                .coerceIn(0L, countdownDurationMs)
        } else {
            try {
                if (mediaPlayer?.isPlaying == true) {
                    mediaPlayer?.pause()
                }
            } catch (_: Exception) {}
            stemPlayers.forEach {
                try {
                    if (it.isPlaying) it.pause()
                } catch (_: Exception) {}
            }
        }

        if (isRecordMode) {
            for (lane in 0 until 4) {
                if (recordPressStartTime[lane] >= 0L) {
                    val startTime = recordPressStartTime[lane]
                    val holdDuration = (currentTime - startTime).coerceAtLeast(0L)
                    val finalDuration = if (holdDuration >= 220L) holdDuration else 0L
                    recordedNotes.add(NoteData(startTime, lane, finalDuration))
                    recordPressStartTime[lane] = -1L
                }
            }
        }

        lanePressed.fill(false)
        post { onPauseRequested() }
    }

    fun resumeGame() {
        if (!isRunning || !isPaused) return
        val now = SystemClock.elapsedRealtime()
        if (isCountingDown) {
            countdownStartTimeMs = now - countdownPausedElapsedMs
        } else {
            try {
                mediaPlayer?.start()
            } catch (_: Exception) {}
            stemPlayers.forEach {
                try {
                    it.start()
                } catch (_: Exception) {}
            }
        }
        lastFrameRealTimeMs = now
        isPaused = false
    }

    override fun run() {
        while (isRunning) {
            if (!holder.surface.isValid) continue
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas()
                if (canvas != null) {
                    val now = SystemClock.elapsedRealtime()
                    val dtMs = (now - lastFrameRealTimeMs).coerceIn(0L, 100L)
                    lastFrameRealTimeMs = now

                    if (!isPaused) {
                        update(dtMs)
                    }
                    drawGame(canvas)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun getCurrentSongTime(): Long {
        if (isCountingDown) {
            val elapsed = if (isPaused) {
                countdownPausedElapsedMs
            } else {
                SystemClock.elapsedRealtime() - countdownStartTimeMs
            }
            val remaining = (countdownDurationMs - elapsed).coerceAtLeast(0L)
            return -remaining + audioOffsetMs
        }

        val player = mediaPlayer ?: return audioOffsetMs
        val rawPos = try {
            player.currentPosition.toLong()
        } catch (_: Exception) {
            0L
        }
        return rawPos + audioOffsetMs
    }

    private fun getLiveAccuracy(): Float {
        val judged = perfectCount + goodCount + missCount
        if (judged <= 0) return 100f
        val weighted = (perfectCount * 100f) + (goodCount * 65f)
        return (weighted / judged.toFloat()).coerceIn(0f, 100f)
    }

    private fun getFinalAccuracy(): Float {
        val total = max(1, notes.size)
        val weighted = (perfectCount * 100f) + (goodCount * 65f)
        return (weighted / total.toFloat()).coerceIn(0f, 100f)
    }

    private fun getRankColor(rank: String): Int {
        return when (rank) {
            "S+" -> Color.parseColor("#00E5FF")
            "S" -> Color.parseColor("#FFD740")
            "A" -> Color.parseColor("#00E676")
            "B" -> Color.parseColor("#40C4FF")
            "C" -> Color.parseColor("#FFAB40")
            else -> Color.parseColor("#FF5252")
        }
    }

    private fun triggerHaptic(durationMs: Long = 18L) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(durationMs)
            }
        } catch (_: Exception) {}
    }

    private fun registerNoteHitForStarPower() {
        if (isRecordMode || isStarPowerActive) return
        starPowerNotesHit++
        if (starPowerNotesHit >= starPowerTargetNotes) {
            starPowerNotesHit = starPowerTargetNotes
            isStarPowerActive = true
            starPowerRemainingMs = starPowerDurationMs
            triggerHaptic(55L)
            showJudgement("★ STAR POWER 2X! ★", Color.parseColor("#00E5FF"))
        }
    }

    private fun addScore(points: Int) {
        score += points
        if (score > highScore) {
            highScore = score
        }
    }

    private fun update(dtMs: Long) {
        if (isCountingDown) {
            val elapsed = SystemClock.elapsedRealtime() - countdownStartTimeMs
            if (elapsed >= countdownDurationMs) {
                isCountingDown = false
                goFlashAlpha = 255
                try {
                    mediaPlayer?.start()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
                stemPlayers.forEach {
                    try {
                        it.start()
                    } catch (_: Exception) {}
                }
            }
        }

        for (i in 0 until 4) {
            if (laneHitFlash[i] > 0f) {
                laneHitFlash[i] = (laneHitFlash[i] - (dtMs / 200f)).coerceAtLeast(0f)
            }
        }

        if (isRecordMode) return

        if (isStarPowerActive && !isCountingDown) {
            starPowerRemainingMs -= dtMs.toFloat()
            if (starPowerRemainingMs <= 0f) {
                starPowerRemainingMs = 0f
                isStarPowerActive = false
                starPowerNotesHit = 0
            }
        }

        val multiplier = if (isStarPowerActive) 2 else 1
        val currentTime = getCurrentSongTime()

        for (note in notes) {
            if (!note.hit && !note.missed && currentTime - note.timeMs > goodWindowMs) {
                note.missed = true
                missCount++
                combo = 0
                showJudgement("MISS", Color.GRAY)
            }

            if (note.durationMs > 0L && note.isHolding && !note.holdCompleted) {
                val endTime = note.timeMs + note.durationMs
                if (currentTime >= endTime) {
                    note.isHolding = false
                    note.holdCompleted = true
                    laneHitFlash[note.lane] = 1.0f
                    addScore(100 * multiplier)
                    showJudgement(
                        if (isStarPowerActive) "HOLD 2X! +200" else "HOLD COMPLETE!",
                        Color.parseColor("#00E676")
                    )
                } else if (!lanePressed[note.lane]) {
                    note.isHolding = false
                    note.holdCompleted = true
                    if (endTime - currentTime > 180L) {
                        combo = 0
                        showJudgement("RELEASED EARLY", Color.parseColor("#FF8A80"))
                    }
                } else {
                    laneHitFlash[note.lane] = 0.75f
                    addScore(2 * multiplier)
                }
            }
        }
    }

    private fun drawTrapezoidBoard(canvas: Canvas, currentTime: Long) {
        val h = height.toFloat()

        // 1. Badan papan trapesium
        trapezoidPath.reset()
        trapezoidPath.moveTo(getHighwayX(0f, 0f), 0f)
        trapezoidPath.lineTo(getHighwayX(0f, h), h)
        trapezoidPath.lineTo(getHighwayX(1f, h), h)
        trapezoidPath.lineTo(getHighwayX(1f, 0f), 0f)
        trapezoidPath.close()

        paint.style = Paint.Style.FILL
        paint.color = if (isStarPowerActive) Color.parseColor("#091B26") else Color.parseColor("#111520")
        canvas.drawPath(trapezoidPath, paint)

        // 2. Garis beat melintang tipis bergerak mengikuti tempo
        val beatCycleMs = 650L
        val scrollOffset = ((currentTime % beatCycleMs + beatCycleMs) % beatCycleMs).toFloat() / beatCycleMs.toFloat()
        paint.style = Paint.Style.STROKE
        for (idx in 0..5) {
            val norm = ((idx + scrollOffset) / 6f).coerceIn(0f, 1f)
            val lineY = norm.pow(1.22f) * hitLineY
            if (lineY > 8f) {
                paint.color = if (isStarPowerActive) Color.parseColor("#12394D") else Color.parseColor("#1B2130")
                paint.strokeWidth = 2f
                canvas.drawLine(getHighwayX(0f, lineY), lineY, getHighwayX(1f, lineY), lineY, paint)
            }
        }

        // 3. Sorotan trapesium tiap jalur saat tombol ditekan
        for (lane in 0 until 4) {
            if (lanePressed[lane]) {
                val uLeft = lane / 4f
                val uRight = (lane + 1) / 4f
                laneHighlightPath.reset()
                laneHighlightPath.moveTo(getHighwayX(uLeft, 0f), 0f)
                laneHighlightPath.lineTo(getHighwayX(uLeft, h), h)
                laneHighlightPath.lineTo(getHighwayX(uRight, h), h)
                laneHighlightPath.lineTo(getHighwayX(uRight, 0f), 0f)
                laneHighlightPath.close()

                paint.style = Paint.Style.FILL
                paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else laneColors[lane]
                paint.alpha = 40
                canvas.drawPath(laneHighlightPath, paint)
                paint.alpha = 255
            }
        }

        // 4. Garis pembatas 4 jalur & sisi luar trapesium
        paint.style = Paint.Style.STROKE
        for (div in 0..4) {
            val u = div / 4f
            val isOuterEdge = (div == 0 || div == 4)
            paint.color = when {
                isOuterEdge && isStarPowerActive -> Color.parseColor("#00E5FF")
                isOuterEdge -> Color.parseColor("#546E7A")
                isStarPowerActive -> Color.parseColor("#164659")
                else -> Color.parseColor("#232A3B")
            }
            paint.strokeWidth = if (isOuterEdge) 5f else 2.5f
            canvas.drawLine(getHighwayX(u, 0f), 0f, getHighwayX(u, h), h, paint)
        }

        // 5. Garis batas target pukul horizontal
        val hitLeftX = getHighwayX(0f, hitLineY)
        val hitRightX = getHighwayX(1f, hitLineY)
        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#90A4AE")
        paint.alpha = if (isStarPowerActive) 210 else 135
        paint.strokeWidth = if (isStarPowerActive) 5f else 3.5f
        canvas.drawLine(hitLeftX, hitLineY, hitRightX, hitLineY, paint)
        paint.alpha = 255

        // 6. Tombol target 4 jalur di bagian bawah trapesium
        for (lane in 0 until 4) {
            val uCenter = (lane + 0.5f) / 4f
            val cx = getHighwayX(uCenter, hitLineY)
            val rx = baseNoteRadiusX
            val ry = rx * 0.62f

            // Kilatan cahaya saat note kena
            val flash = laneHitFlash[lane]
            if (flash > 0.02f) {
                paint.style = Paint.Style.FILL
                paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else laneColors[lane]
                paint.alpha = (130 * flash).toInt().coerceIn(0, 255)
                val pulse = 1.15f + (0.28f * flash)
                canvas.drawOval(cx - rx * pulse, hitLineY - ry * pulse, cx + rx * pulse, hitLineY + ry * pulse, paint)
                paint.alpha = 255
            }

            // Cincin luar berwarna
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 6f
            paint.color = laneColors[lane]
            canvas.drawOval(cx - rx, hitLineY - ry, cx + rx, hitLineY + ry, paint)

            // Isi tombol
            paint.style = Paint.Style.FILL
            if (lanePressed[lane]) {
                paint.color = laneColors[lane]
                paint.alpha = 185
                canvas.drawOval(cx - rx * 0.85f, hitLineY - ry * 0.85f, cx + rx * 0.85f, hitLineY + ry * 0.85f, paint)
                paint.alpha = 255
            } else {
                paint.color = Color.parseColor("#181D2B")
                canvas.drawOval(cx - rx * 0.85f, hitLineY - ry * 0.85f, cx + rx * 0.85f, hitLineY + ry * 0.85f, paint)
            }
        }
        paint.style = Paint.Style.FILL
    }

    private fun drawTrapezoidNote(
        canvas: Canvas,
        lane: Int,
        y: Float,
        alpha: Int = 255
    ) {
        val uCenter = (lane + 0.5f) / 4f
        val cx = getHighwayX(uCenter, y)
        val scale = (getHalfWidthAtY(y) / hitLineHalfWidth).coerceIn(0.20f, 1.18f)
        val rx = baseNoteRadiusX * scale * 0.92f
        val ry = rx * 0.62f
        val depth = (8f * scale).coerceAtLeast(2f)

        paint.style = Paint.Style.FILL

        // Sisi bawah 3D gelap
        paint.color = laneDarkColors[lane]
        paint.alpha = alpha
        canvas.drawOval(cx - rx, y - ry + depth, cx + rx, y + ry + depth, paint)

        // Badan warna utama note
        paint.color = laneColors[lane]
        paint.alpha = alpha
        canvas.drawOval(cx - rx, y - ry, cx + rx, y + ry, paint)

        // Pusat cahaya terang di tengah note
        paint.color = if (isStarPowerActive) Color.parseColor("#E0F7FA") else Color.WHITE
        paint.alpha = (alpha * 0.88f).toInt().coerceIn(0, 255)
        canvas.drawOval(cx - rx * 0.52f, y - ry * 0.52f, cx + rx * 0.52f, y + ry * 0.52f, paint)
        paint.alpha = 255
    }

    private fun drawGame(canvas: Canvas) {
        canvas.drawColor(Color.parseColor("#0D0F14"))

        val currentTime = getCurrentSongTime()

        // 1. Papan trapesium + 4 tombol bawah
        drawTrapezoidBoard(canvas, currentTime)

        // 2. Render not & pita Long Note mengikuti perspektif trapesium
        if (!isRecordMode) {
            for (note in notes) {
                if (note.missed) continue
                if (note.hit && (note.durationMs == 0L || note.holdCompleted)) continue

                val headDiff = note.timeMs - currentTime
                val tailDiff = (note.timeMs + note.durationMs) - currentTime

                if (headDiff <= noteTravelTimeMs && tailDiff >= -goodWindowMs) {
                    val headLinear = 1f - (headDiff.toFloat() / noteTravelTimeMs.toFloat())
                    val headProgress = headLinear.coerceAtLeast(0f).pow(1.22f)
                    var headY = headProgress * hitLineY
                    if (note.isHolding && headY > hitLineY) headY = hitLineY

                    val uCenter = (note.lane + 0.5f) / 4f

                    // Pita Long Note trapesium
                    if (note.durationMs > 0L) {
                        val tailLinear = 1f - (tailDiff.toFloat() / noteTravelTimeMs.toFloat())
                        val tailProgress = tailLinear.coerceAtLeast(0f).pow(1.22f)
                        val tailY = (tailProgress * hitLineY).coerceAtMost(headY)

                        val headCx = getHighwayX(uCenter, headY)
                        val tailCx = getHighwayX(uCenter, tailY)
                        val headScale = (getHalfWidthAtY(headY) / hitLineHalfWidth).coerceIn(0.20f, 1.18f)
                        val tailScale = (getHalfWidthAtY(tailY) / hitLineHalfWidth).coerceIn(0.20f, 1.18f)

                        val headHalfBar = baseNoteRadiusX * headScale * 0.34f
                        val tailHalfBar = baseNoteRadiusX * tailScale * 0.34f

                        holdRibbonPath.reset()
                        holdRibbonPath.moveTo(headCx - headHalfBar, headY)
                        holdRibbonPath.lineTo(tailCx - tailHalfBar, tailY)
                        holdRibbonPath.lineTo(tailCx + tailHalfBar, tailY)
                        holdRibbonPath.lineTo(headCx + headHalfBar, headY)
                        holdRibbonPath.close()

                        paint.style = Paint.Style.FILL
                        paint.color = laneColors[note.lane]
                        paint.alpha = if (note.isHolding) 235 else 165
                        canvas.drawPath(holdRibbonPath, paint)
                        paint.alpha = 255

                        val tailRy = tailHalfBar * 0.62f
                        canvas.drawOval(
                            tailCx - tailHalfBar,
                            tailY - tailRy,
                            tailCx + tailHalfBar,
                            tailY + tailRy,
                            paint
                        )
                    }

                    drawTrapezoidNote(canvas, note.lane, headY)
                }
            }
        } else {
            // Visual saat Mode Rekam
            for (lane in 0 until 4) {
                if (lanePressed[lane] && recordPressStartTime[lane] >= 0L) {
                    val holdElapsed = currentTime - recordPressStartTime[lane]
                    val topY = (hitLineY - (holdElapsed * 0.5f)).coerceAtLeast(40f)
                    val uCenter = (lane + 0.5f) / 4f

                    val botCx = getHighwayX(uCenter, hitLineY)
                    val topCx = getHighwayX(uCenter, topY)
                    val botHalf = baseNoteRadiusX * 0.34f
                    val topHalf = baseNoteRadiusX * (getHalfWidthAtY(topY) / hitLineHalfWidth).coerceIn(0.2f, 1f) * 0.34f

                    holdRibbonPath.reset()
                    holdRibbonPath.moveTo(botCx - botHalf, hitLineY)
                    holdRibbonPath.lineTo(topCx - topHalf, topY)
                    holdRibbonPath.lineTo(topCx + topHalf, topY)
                    holdRibbonPath.lineTo(botCx + botHalf, hitLineY)
                    holdRibbonPath.close()

                    paint.style = Paint.Style.FILL
                    paint.color = laneColors[lane]
                    paint.alpha = 185
                    canvas.drawPath(holdRibbonPath, paint)
                    paint.alpha = 255
                }
            }

            for (rec in recordedNotes) {
                val elapsed = currentTime - (rec.timeMs + rec.durationMs)
                if (elapsed in 0..500) {
                    val noteY = (hitLineY - (elapsed * 0.65f)).coerceAtLeast(20f)
                    val alpha = (255 * (1f - elapsed / 500f)).toInt().coerceIn(0, 255)
                    drawTrapezoidNote(canvas, rec.lane, noteY, alpha = alpha)
                }
            }
        }

        // 3. HUD Sisi Kiri (Score, High Score, Akurasi %, Rank, Combo & Star Power)
        paint.textAlign = Paint.Align.LEFT
        paint.typeface = Typeface.DEFAULT_BOLD

        if (isRecordMode) {
            paint.color = Color.parseColor("#FF5252")
            paint.textSize = 36f
            canvas.drawText("● REC (${recordedNotes.size})", 32f, 68f, paint)
            paint.color = Color.LTGRAY
            paint.textSize = 24f
            canvas.drawText("Tap = Biasa", 32f, 108f, paint)
            canvas.drawText("Tahan = Long", 32f, 140f, paint)
        } else {
            paint.color = Color.LTGRAY
            paint.textSize = 22f
            canvas.drawText("SCORE", 30f, 44f, paint)

            paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#00E676")
            paint.textSize = 40f
            canvas.drawText("$score", 30f, 84f, paint)

            paint.color = Color.parseColor("#FFD740")
            paint.textSize = 22f
            canvas.drawText("BEST: $highScore", 30f, 116f, paint)

            val liveAcc = getLiveAccuracy()
            val liveRank = BeatAnalyzer.calculateRank(liveAcc, missCount, max(1, perfectCount + goodCount + missCount))
            paint.color = Color.WHITE
            paint.textSize = 23f
            canvas.drawText(String.format("ACC: %.1f%%", liveAcc), 30f, 148f, paint)

            paint.color = getRankColor(liveRank)
            paint.textSize = 28f
            canvas.drawText("RANK $liveRank", 30f, 182f, paint)

            if (isStarPowerActive) {
                paint.color = Color.parseColor("#00E5FF")
                paint.textSize = 25f
                canvas.drawText("★ 2X MULTIPLIER", 30f, 218f, paint)
            } else if (combo > 1) {
                paint.color = Color.parseColor("#FFD740")
                paint.textSize = 26f
                canvas.drawText("${combo}x COMBO", 30f, 218f, paint)
            }

            drawStarPowerWidget(canvas)
        }

        // 4. HUD Sisi Kanan
        paint.textAlign = Paint.Align.RIGHT
        paint.color = Color.parseColor("#FFD740")
        paint.textSize = 34f
        canvas.drawText("[ PAUSE ]", width - 30f, 68f, paint)

        if (isRecordMode) {
            paint.color = Color.parseColor("#00E676")
            paint.textSize = 32f
            canvas.drawText("[ SIMPAN ]", width - 30f, 134f, paint)
        }

        // 5. Hitung mundur 3 - 2 - 1 - GO!
        if (isCountingDown) {
            val elapsed = if (isPaused) {
                countdownPausedElapsedMs
            } else {
                SystemClock.elapsedRealtime() - countdownStartTimeMs
            }
            val remainingMs = (countdownDurationMs - elapsed).coerceAtLeast(1L)
            val secondsLeft = ceil(remainingMs / 1000.0).toInt().coerceIn(1, 3)

            paint.textAlign = Paint.Align.CENTER
            paint.color = Color.parseColor("#FFD740")
            paint.textSize = 34f
            canvas.drawText("BERSIAP...", centerX, height * 0.34f, paint)

            paint.color = Color.WHITE
            paint.textSize = 130f
            canvas.drawText("$secondsLeft", centerX, height * 0.54f, paint)
        } else if (goFlashAlpha > 0) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = Color.parseColor("#00E676")
            paint.alpha = goFlashAlpha
            paint.textSize = 96f
            canvas.drawText("GO!", centerX, height * 0.48f, paint)
            paint.alpha = 255
            if (!isPaused) {
                goFlashAlpha = (goFlashAlpha - 14).coerceAtLeast(0)
            }
        }

        // 6. Teks Judgement
        if (judgementAlpha > 0 && !isRecordMode) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = lastJudgementColor
            paint.alpha = judgementAlpha
            paint.textSize = 46f
            canvas.drawText(lastJudgement, centerX, hitLineY - (height * 0.17f), paint)
            paint.alpha = 255
            if (!isPaused) {
                judgementAlpha = (judgementAlpha - 12).coerceAtLeast(0)
            }
        }

        // 7. Overlay gelap saat Pause
        if (isPaused) {
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(145, 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private fun drawStarPowerWidget(canvas: Canvas) {
        val barTop = height * 0.54f
        val barBottom = barTop + 24f
        val leftEdgeAtBar = centerX - getHalfWidthAtY(barBottom)
        val barLeft = 30f
        val barRight = (leftEdgeAtBar - 24f).coerceIn(155f, 275f)

        val progress = if (isStarPowerActive) {
            (starPowerRemainingMs / starPowerDurationMs).coerceIn(0f, 1f)
        } else {
            (starPowerNotesHit.toFloat() / starPowerTargetNotes.toFloat()).coerceIn(0f, 1f)
        }

        paint.textAlign = Paint.Align.LEFT
        paint.textSize = 20f
        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#FFD740")
        val headerText = if (isStarPowerActive) {
            val secLeft = ceil(starPowerRemainingMs / 1000f).toInt().coerceAtLeast(1)
            "★ 2X (${secLeft}d)"
        } else {
            "STAR $starPowerNotesHit/$starPowerTargetNotes"
        }
        canvas.drawText(headerText, barLeft, barTop - 10f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#1E2433")
        canvas.drawRoundRect(barLeft, barTop, barRight, barBottom, 12f, 12f, paint)

        val fillRight = barLeft + ((barRight - barLeft) * progress)
        if (fillRight > barLeft) {
            paint.color = if (isStarPowerActive) {
                Color.parseColor("#00E5FF")
            } else {
                Color.parseColor("#4FC3F7")
            }
            canvas.drawRoundRect(barLeft, barTop, fillRight, barBottom, 12f, 12f, paint)
        }

        paint.textSize = 17f
        paint.color = Color.LTGRAY
        val subText = if (isStarPowerActive) "Skor 2x aktif!" else "Auto-2x 100 note"
        canvas.drawText(subText, barLeft, barBottom + 22f, paint)
    }

    private fun getLaneFromTouch(x: Float, y: Float): Int {
        val refY = y.coerceAtLeast(hitLineY * 0.90f)
        val halfW = getHalfWidthAtY(refY)
        val left = centerX - halfW
        val laneW = (halfW * 2f) / 4f
        return ((x - left) / laneW).toInt().coerceIn(0, 3)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isPaused) return true

        val action = event.actionMasked
        val pointerIndex = event.actionIndex

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            val x = event.getX(pointerIndex)
            val y = event.getY(pointerIndex)

            if (y < 110f && x > width - 260f) {
                pauseGame()
                return true
            }

            if (isRecordMode && y in 110f..185f && x > width - 260f) {
                stopGame(completed = true)
                return true
            }

            val lane = getLaneFromTouch(x, y)
            handleLaneDown(lane)
        }

        val newPressed = BooleanArray(4)
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            for (i in 0 until event.pointerCount) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == pointerIndex) continue
                val lane = getLaneFromTouch(event.getX(i), event.getY(i))
                newPressed[lane] = true
            }
        }

        if (isRecordMode) {
            val currentTime = getCurrentSongTime()
            for (lane in 0 until 4) {
                if (lanePressed[lane] && !newPressed[lane] && recordPressStartTime[lane] >= 0L) {
                    val startTime = recordPressStartTime[lane]
                    val holdDuration = (currentTime - startTime).coerceAtLeast(0L)
                    val finalDuration = if (holdDuration >= 220L) holdDuration else 0L
                    recordedNotes.add(NoteData(startTime, lane, finalDuration))
                    recordPressStartTime[lane] = -1L
                }
            }
        }

        for (i in 0 until 4) {
            lanePressed[i] = newPressed[i]
        }
        return true
    }

    private fun handleLaneDown(lane: Int) {
        if (isRecordMode) {
            if (isCountingDown) return
            val currentTime = getCurrentSongTime().coerceAtLeast(0L)
            if (recordPressStartTime[lane] < 0L) {
                recordPressStartTime[lane] = currentTime
                laneHitFlash[lane] = 0.85f
                triggerHaptic(18L)
            }
            return
        }

        val currentTime = getCurrentSongTime()
        val targetNote = notes.firstOrNull {
            !it.hit && !it.missed && it.lane == lane && abs(it.timeMs - currentTime) <= goodWindowMs
        }

        if (targetNote != null) {
            targetNote.hit = true
            if (targetNote.durationMs > 0L) {
                targetNote.isHolding = true
            }
            laneHitFlash[lane] = 1.0f
            triggerHaptic(18L)

            val wasAlreadyActive = isStarPowerActive
            registerNoteHitForStarPower()

            val multiplier = if (isStarPowerActive) 2 else 1
            val diff = abs(targetNote.timeMs - currentTime)

            if (diff <= perfectWindowMs) {
                perfectCount++
                addScore((100 + (combo * 5)) * multiplier)
                combo++
                if (wasAlreadyActive || !isStarPowerActive) {
                    showJudgement(
                        if (isStarPowerActive) "PERFECT 2X!" else "PERFECT!",
                        if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#00E676")
                    )
                }
            } else {
                goodCount++
                addScore((50 + (combo * 2)) * multiplier)
                combo++
                if (wasAlreadyActive || !isStarPowerActive) {
                    showJudgement(
                        if (isStarPowerActive) "GOOD 2X" else "GOOD",
                        Color.parseColor("#00B0FF")
                    )
                }
            }
            if (combo > maxCombo) maxCombo = combo
        }
    }

    private fun showJudgement(text: String, color: Int) {
        lastJudgement = text
        lastJudgementColor = color
        judgementAlpha = 255
    }

    fun stopGame(completed: Boolean) {
        if (!isRunning) return
        val currentTime = getCurrentSongTime()
        isRunning = false
        isPaused = false

        if (isRecordMode) {
            for (lane in 0 until 4) {
                if (recordPressStartTime[lane] >= 0L) {
                    val startTime = recordPressStartTime[lane]
                    val holdDuration = (currentTime - startTime).coerceAtLeast(0L)
                    val finalDuration = if (holdDuration >= 220L) holdDuration else 0L
                    recordedNotes.add(NoteData(startTime, lane, finalDuration))
                    recordPressStartTime[lane] = -1L
                }
            }
        }

        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null

        stemPlayers.forEach {
            try {
                it.stop()
                it.release()
            } catch (_: Exception) {}
        }
        stemPlayers.clear()

        if (completed) {
            val finalRecorded = if (isRecordMode) {
                recordedNotes.sortedBy { it.timeMs }
            } else null

            val finalAcc = getFinalAccuracy()
            val finalRank = BeatAnalyzer.calculateRank(finalAcc, missCount, notes.size)

            val result = GameResult(
                score = score,
                maxCombo = maxCombo,
                accuracy = finalAcc,
                rank = finalRank,
                perfectCount = perfectCount,
                goodCount = goodCount,
                missCount = missCount,
                recordedNotes = finalRecorded
            )

            post {
                onGameFinished(result)
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        calculateLayoutDimensions(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopGame(completed = false)
        try {
            gameThread?.join(500)
        } catch (_: Exception) {}
    }
}
