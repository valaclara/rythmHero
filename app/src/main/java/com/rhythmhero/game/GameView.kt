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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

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
        Color.parseColor("#006B35"),
        Color.parseColor("#8E001C"),
        Color.parseColor("#8A7D00"),
        Color.parseColor("#00527A")
    )

    private val lanePressed = BooleanArray(4)
    private val laneFlameIntensity = FloatArray(4)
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
    private val highwayPath = Path()
    private val railPath = Path()
    private val holdRibbonPath = Path()
    private val gemPath = Path()
    private val flamePath = Path()

    // Dimensi perspektif papan melengkung (bagian bawah dibuat lebih lebar ala Guitar Hero)
    private var centerX = 0f
    private var topHalfWidth = 0f
    private var bottomHalfWidth = 0f
    private var hitLineBaseY = 0f
    private var hitLineHalfWidth = 0f
    private var baseNoteRadiusX = 48f
    private val perspectivePower = 1.36f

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
        topHalfWidth = (w * 0.068f).coerceAtLeast(64f)
        // Bagian bawah papan diperlebar agar fret 4 jalur terasa luas dan mantap
        bottomHalfWidth = (w * 0.37f).coerceIn(h * 0.52f, w * 0.42f)
        hitLineBaseY = h * 0.83f
        hitLineHalfWidth = getHalfWidthAtY(hitLineBaseY)
        val hitLaneWidth = (hitLineHalfWidth * 2f) / 4f
        baseNoteRadiusX = min(hitLaneWidth * 0.37f, h * 0.092f)
    }

    private fun getHalfWidthAtY(y: Float): Float {
        if (height <= 0) return bottomHalfWidth
        val yNorm = (y / height.toFloat()).coerceIn(0f, 1.15f)
        val curve = yNorm.pow(perspectivePower)
        return topHalfWidth + (bottomHalfWidth - topHalfWidth) * curve
    }

    private fun getHighwayX(u: Float, y: Float): Float {
        val halfW = getHalfWidthAtY(y)
        return centerX + ((u - 0.5f) * 2f * halfW)
    }

    private fun getTargetYForLane(lane: Int): Float {
        val u = (lane + 0.5f) / 4f
        val distFromCenter = abs(u - 0.5f) * 2f
        val arcDrop = (1f - distFromCenter * distFromCenter) * (height * 0.016f)
        return hitLineBaseY + arcDrop
    }

    private fun startAudioAndLoop() {
        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(context, audioUri)
                prepare()
                setOnCompletionListener {
                    stopGame(completed = true)
                }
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
            }
        }

        // Redupkan intensitas nyala api fret secara halus
        for (i in 0 until 4) {
            if (laneFlameIntensity[i] > 0f) {
                laneFlameIntensity[i] = (laneFlameIntensity[i] - (dtMs / 240f)).coerceAtLeast(0f)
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
                    laneFlameIntensity[note.lane] = 1.0f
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
                    // Pertahankan nyala api selama menahan Long Note
                    laneFlameIntensity[note.lane] = 0.85f
                    addScore(2 * multiplier)
                }
            }
        }
    }

    private fun drawCurvedHighway(canvas: Canvas, currentTime: Long) {
        val steps = 28
        val h = height.toFloat()

        // 1. Badan papan fretboard gelap 3D
        highwayPath.reset()
        highwayPath.moveTo(getHighwayX(0f, 0f), 0f)
        for (s in 1..steps) {
            val y = (h * s) / steps.toFloat()
            highwayPath.lineTo(getHighwayX(0f, y), y)
        }
        for (s in steps downTo 0) {
            val y = (h * s) / steps.toFloat()
            highwayPath.lineTo(getHighwayX(1f, y), y)
        }
        highwayPath.close()

        paint.style = Paint.Style.FILL
        paint.color = if (isStarPowerActive) Color.parseColor("#081721") else Color.parseColor("#090B10")
        canvas.drawPath(highwayPath, paint)

        // 2. Garis fret melintang & ornamen fretboard bergerak mengikuti tempo
        val fretCycleMs = 650L
        val scrollOffset = ((currentTime % fretCycleMs + fretCycleMs) % fretCycleMs).toFloat() / fretCycleMs.toFloat()
        paint.style = Paint.Style.STROKE
        for (fIdx in 0..5) {
            val normPos = ((fIdx + scrollOffset) / 6f).coerceIn(0f, 1f)
            val fretY = normPos.pow(1.35f) * hitLineBaseY
            if (fretY > 8f) {
                val leftX = getHighwayX(0f, fretY)
                val rightX = getHighwayX(1f, fretY)
                paint.color = if (isStarPowerActive) Color.parseColor("#13384A") else Color.parseColor("#1A1F2C")
                paint.strokeWidth = (1.5f + normPos * 2.5f)
                canvas.drawLine(leftX, fretY, rightX, fretY, paint)
            }
        }

        // 3. Sorotan jalur saat ditekan
        for (lane in 0 until 4) {
            if (lanePressed[lane]) {
                val uLeft = lane / 4f
                val uRight = (lane + 1) / 4f
                railPath.reset()
                railPath.moveTo(getHighwayX(uLeft, 0f), 0f)
                for (s in 1..steps) {
                    val y = (h * s) / steps.toFloat()
                    railPath.lineTo(getHighwayX(uLeft, y), y)
                }
                for (s in steps downTo 0) {
                    val y = (h * s) / steps.toFloat()
                    railPath.lineTo(getHighwayX(uRight, y), y)
                }
                railPath.close()

                paint.style = Paint.Style.FILL
                paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else laneColors[lane]
                paint.alpha = 42
                canvas.drawPath(railPath, paint)
                paint.alpha = 255
            }
        }

        // 4. Empat senar gitar di tengah tiap jalur (seperti Guitar Hero)
        paint.style = Paint.Style.STROKE
        for (lane in 0 until 4) {
            val uString = (lane + 0.5f) / 4f
            railPath.reset()
            railPath.moveTo(getHighwayX(uString, 0f), 0f)
            for (s in 1..steps) {
                val y = (h * s) / steps.toFloat()
                railPath.lineTo(getHighwayX(uString, y), y)
            }
            paint.color = if (isStarPowerActive) Color.parseColor("#1E5266") else Color.parseColor("#2A3040")
            paint.strokeWidth = 2.2f
            canvas.drawPath(railPath, paint)
        }

        // 5. Pembatas jalur & rel samping metalik papan
        for (div in 0..4) {
            val u = div / 4f
            val isOuterRail = (div == 0 || div == 4)

            railPath.reset()
            railPath.moveTo(getHighwayX(u, 0f), 0f)
            for (s in 1..steps) {
                val y = (h * s) / steps.toFloat()
                railPath.lineTo(getHighwayX(u, y), y)
            }

            paint.color = when {
                isOuterRail && isStarPowerActive -> Color.parseColor("#00E5FF")
                isOuterRail -> Color.parseColor("#90A4AE")
                isStarPowerActive -> Color.parseColor("#164254")
                else -> Color.parseColor("#202634")
            }
            paint.strokeWidth = if (isOuterRail) (if (isStarPowerActive) 8f else 6f) else 2f
            canvas.drawPath(railPath, paint)
        }

        // 6. Garis busur target pukul melintang
        railPath.reset()
        val arcSteps = 20
        for (s in 0..arcSteps) {
            val u = s / arcSteps.toFloat()
            val distFromCenter = abs(u - 0.5f) * 2f
            val y = hitLineBaseY + (1f - distFromCenter * distFromCenter) * (h * 0.016f)
            val x = getHighwayX(u, y)
            if (s == 0) railPath.moveTo(x, y) else railPath.lineTo(x, y)
        }
        paint.style = Paint.Style.STROKE
        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#B0BEC5")
        paint.alpha = if (isStarPowerActive) 220 else 150
        paint.strokeWidth = if (isStarPowerActive) 6f else 4f
        canvas.drawPath(railPath, paint)
        paint.alpha = 255

        // 7. Tombol 4 Fret Metalik ala Guitar Hero (Hijau, Merah, Kuning, Biru)
        for (lane in 0 until 4) {
            val uCenter = (lane + 0.5f) / 4f
            val targetY = getTargetYForLane(lane)
            val cx = getHighwayX(uCenter, targetY)
            val scale = (getHalfWidthAtY(targetY) / hitLineHalfWidth).coerceIn(0.88f, 1.15f)
            val rx = baseNoteRadiusX * scale
            val ry = rx * 0.62f

            // Dudukan bawah gelap 3D
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#0D1017")
            canvas.drawOval(cx - rx * 1.14f, targetY - ry * 1.14f + 7f, cx + rx * 1.14f, targetY + ry * 1.14f + 7f, paint)

            // Cincin warna luar tebal
            paint.color = laneColors[lane]
            canvas.drawOval(cx - rx * 1.05f, targetY - ry * 1.05f, cx + rx * 1.05f, targetY + ry * 1.05f, paint)

            // Cincin metalik perak di tengah
            paint.color = Color.parseColor("#CFD8DC")
            canvas.drawOval(cx - rx * 0.80f, targetY - ry * 0.80f, cx + rx * 0.80f, targetY + ry * 0.80f, paint)

            // Pad dalam tombol (menyala terang saat ditekan, gelap mengilap saat idle)
            if (lanePressed[lane]) {
                paint.color = Color.WHITE
                canvas.drawOval(cx - rx * 0.66f, targetY - ry * 0.66f, cx + rx * 0.66f, targetY + ry * 0.66f, paint)
            } else {
                paint.color = Color.parseColor("#181C26")
                canvas.drawOval(cx - rx * 0.66f, targetY - ry * 0.66f, cx + rx * 0.66f, targetY + ry * 0.66f, paint)

                // Pantulan cahaya kecil di tengah pad
                paint.color = laneColors[lane]
                paint.alpha = 70
                canvas.drawOval(cx - rx * 0.42f, targetY - ry * 0.42f, cx + rx * 0.42f, targetY + ry * 0.42f, paint)
                paint.alpha = 255
            }
        }
        paint.style = Paint.Style.FILL
    }

    /**
     * Efek semburan api di atas fret saat not dipukul atau ditahan (ala Guitar Hero)
     */
    private fun drawFretFlames(canvas: Canvas, currentTime: Long) {
        val flickerPhase = (currentTime % 180L).toFloat() / 180f * (2f * PI.toFloat())
        for (lane in 0 until 4) {
            val intensity = laneFlameIntensity[lane]
            if (intensity <= 0.02f) continue

            val uCenter = (lane + 0.5f) / 4f
            val targetY = getTargetYForLane(lane)
            val cx = getHighwayX(uCenter, targetY)
            val rx = baseNoteRadiusX * 0.95f
            val flameHeight = (height * 0.19f) * intensity * (0.9f + 0.1f * sin(flickerPhase + lane))
            val sway = sin(flickerPhase * 1.5f + lane) * (rx * 0.25f)

            val outerFlameColor = if (isStarPowerActive) {
                Color.parseColor("#00B0FF")
            } else {
                Color.parseColor("#FF5722")
            }
            val innerFlameColor = if (isStarPowerActive) {
                Color.parseColor("#E0F7FA")
            } else {
                Color.parseColor("#FFEA00")
            }

            // Lidah api luar
            flamePath.reset()
            flamePath.moveTo(cx - rx * 0.85f, targetY)
            flamePath.quadTo(cx - rx * 0.95f, targetY - flameHeight * 0.45f, cx + sway, targetY - flameHeight)
            flamePath.quadTo(cx + rx * 0.95f, targetY - flameHeight * 0.45f, cx + rx * 0.85f, targetY)
            flamePath.close()

            paint.style = Paint.Style.FILL
            paint.color = outerFlameColor
            paint.alpha = (225 * intensity).toInt().coerceIn(0, 255)
            canvas.drawPath(flamePath, paint)

            // Inti api dalam yang lebih terang
            flamePath.reset()
            flamePath.moveTo(cx - rx * 0.48f, targetY)
            flamePath.quadTo(cx - rx * 0.50f, targetY - flameHeight * 0.35f, cx - sway * 0.6f, targetY - flameHeight * 0.72f)
            flamePath.quadTo(cx + rx * 0.50f, targetY - flameHeight * 0.35f, cx + rx * 0.48f, targetY)
            flamePath.close()

            paint.color = innerFlameColor
            paint.alpha = (245 * intensity).toInt().coerceIn(0, 255)
            canvas.drawPath(flamePath, paint)

            // Kilatan cahaya di dasar fret
            paint.color = Color.WHITE
            paint.alpha = (210 * intensity).toInt().coerceIn(0, 255)
            canvas.drawOval(cx - rx * 0.75f, targetY - rx * 0.38f, cx + rx * 0.75f, targetY + rx * 0.38f, paint)
            paint.alpha = 255
        }
    }

    /**
     * Menggambar 3D Gem Note ala Guitar Hero (Gem Bulat Berbevel Metalik & Gem Bintang Star Power)
     */
    private fun drawGuitarHeroGem(
        canvas: Canvas,
        lane: Int,
        y: Float,
        isStarGem: Boolean,
        alpha: Int = 255
    ) {
        val uCenter = (lane + 0.5f) / 4f
        val cx = getHighwayX(uCenter, y)
        val scale = (getHalfWidthAtY(y) / hitLineHalfWidth).coerceIn(0.16f, 1.25f)
        val rx = baseNoteRadiusX * scale * 0.95f
        val ry = rx * 0.60f
        val thickness = (11f * scale).coerceAtLeast(2.5f)

        paint.style = Paint.Style.FILL

        if (isStarGem) {
            // Gem Bintang 5-sudut ala Guitar Hero (seperti di referensi gambar)
            val starRx = rx * 1.22f
            val starRy = ry * 1.22f

            // Bayangan bawah bintang 3D
            buildStarPath(gemPath, cx, y + thickness, starRx, starRy)
            paint.color = laneDarkColors[lane]
            paint.alpha = alpha
            canvas.drawPath(gemPath, paint)

            // Badan bintang berwarna
            buildStarPath(gemPath, cx, y, starRx, starRy)
            paint.color = laneColors[lane]
            paint.alpha = alpha
            canvas.drawPath(gemPath, paint)

            // Garis tepi cyan bercahaya pada gem bintang
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = (3.5f * scale).coerceAtLeast(1.5f)
            paint.color = Color.parseColor("#00E5FF")
            paint.alpha = alpha
            canvas.drawPath(gemPath, paint)
            paint.style = Paint.Style.FILL
        } else {
            // Gem Bulat Klasik Guitar Hero
            // 1. Dasar 3D gelap
            paint.color = laneDarkColors[lane]
            paint.alpha = alpha
            canvas.drawOval(cx - rx, y - ry + thickness, cx + rx, y + ry + thickness, paint)

            // 2. Badan warna utama gem
            paint.color = laneColors[lane]
            paint.alpha = alpha
            canvas.drawOval(cx - rx, y - ry, cx + rx, y + ry, paint)

            // 3. Bevel cincin metalik
            paint.color = Color.parseColor("#B0BEC5")
            paint.alpha = alpha
            canvas.drawOval(cx - rx * 0.76f, y - ry * 0.76f, cx + rx * 0.76f, y + ry * 0.76f, paint)
        }

        // 4. Tutup atas putih menyala khas Guitar Hero
        val capY = y - (thickness * 0.22f)
        paint.color = if (isStarPowerActive || isStarGem) Color.parseColor("#E0F7FA") else Color.WHITE
        paint.alpha = alpha
        canvas.drawOval(cx - rx * 0.56f, capY - ry * 0.56f, cx + rx * 0.56f, capY + ry * 0.56f, paint)
        paint.alpha = 255
    }

    private fun buildStarPath(path: Path, cx: Float, cy: Float, rx: Float, ry: Float) {
        path.reset()
        val points = 5
        val innerRatio = 0.48f
        val startAngle = -PI / 2.0
        for (i in 0 until points * 2) {
            val angle = startAngle + (i * PI / points)
            val rScale = if (i % 2 == 0) 1.0f else innerRatio
            val px = cx + (cos(angle).toFloat() * rx * rScale)
            val py = cy + (sin(angle).toFloat() * ry * rScale)
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
    }

    private fun drawGame(canvas: Canvas) {
        canvas.drawColor(Color.parseColor("#0B0E17"))

        val currentTime = getCurrentSongTime()

        // 1. Papan fretboard melengkung + senar + 4 tombol fret
        drawCurvedHighway(canvas, currentTime)

        // 2. Render not & pita sustain 3D
        if (!isRecordMode) {
            for (idx in notes.indices) {
                val note = notes[idx]
                if (note.missed) continue
                if (note.hit && (note.durationMs == 0L || note.holdCompleted)) continue

                val headDiff = note.timeMs - currentTime
                val tailDiff = (note.timeMs + note.durationMs) - currentTime

                if (headDiff <= noteTravelTimeMs && tailDiff >= -goodWindowMs) {
                    val targetY = getTargetYForLane(note.lane)
                    val headLinearProgress = 1f - (headDiff.toFloat() / noteTravelTimeMs.toFloat())
                    val headVisualProgress = headLinearProgress.coerceAtLeast(0f).pow(1.35f)
                    var headY = headVisualProgress * targetY
                    if (note.isHolding && headY > targetY) headY = targetY

                    val uCenter = (note.lane + 0.5f) / 4f

                    // Pita Long Note 3D bercahaya (dengan inti sinar putih mengilap di tengahnya)
                    if (note.durationMs > 0L) {
                        val tailLinearProgress = 1f - (tailDiff.toFloat() / noteTravelTimeMs.toFloat())
                        val tailVisualProgress = tailLinearProgress.coerceAtLeast(0f).pow(1.35f)
                        val tailY = (tailVisualProgress * targetY).coerceAtMost(headY)

                        val headCx = getHighwayX(uCenter, headY)
                        val tailCx = getHighwayX(uCenter, tailY)
                        val headScale = (getHalfWidthAtY(headY) / hitLineHalfWidth).coerceIn(0.16f, 1.25f)
                        val tailScale = (getHalfWidthAtY(tailY) / hitLineHalfWidth).coerceIn(0.16f, 1.25f)

                        val headHalfBar = baseNoteRadiusX * headScale * 0.34f
                        val tailHalfBar = baseNoteRadiusX * tailScale * 0.34f

                        // Lapisan luar pita berwarna
                        holdRibbonPath.reset()
                        holdRibbonPath.moveTo(headCx - headHalfBar, headY)
                        holdRibbonPath.lineTo(tailCx - tailHalfBar, tailY)
                        holdRibbonPath.lineTo(tailCx + tailHalfBar, tailY)
                        holdRibbonPath.lineTo(headCx + headHalfBar, headY)
                        holdRibbonPath.close()

                        paint.style = Paint.Style.FILL
                        paint.color = laneColors[note.lane]
                        paint.alpha = if (note.isHolding) 240 else 175
                        canvas.drawPath(holdRibbonPath, paint)

                        // Inti kilau putih di tengah pita (efek tabung neon 3D)
                        val headCore = headHalfBar * 0.38f
                        val tailCore = tailHalfBar * 0.38f
                        holdRibbonPath.reset()
                        holdRibbonPath.moveTo(headCx - headCore, headY)
                        holdRibbonPath.lineTo(tailCx - tailCore, tailY)
                        holdRibbonPath.lineTo(tailCx + tailCore, tailY)
                        holdRibbonPath.lineTo(headCx + headCore, headY)
                        holdRibbonPath.close()

                        paint.color = Color.WHITE
                        paint.alpha = if (note.isHolding) 220 else 145
                        canvas.drawPath(holdRibbonPath, paint)
                        paint.alpha = 255

                        // Ujung bulat ekor Long Note
                        val tailRy = tailHalfBar * 0.62f
                        paint.color = laneColors[note.lane]
                        canvas.drawOval(
                            tailCx - tailHalfBar,
                            tailY - tailRy,
                            tailCx + tailHalfBar,
                            tailY + tailRy,
                            paint
                        )
                    }

                    // Setiap kelipatan 10 not (atau saat Star Power 2x aktif) tampil sebagai Gem Bintang!
                    val isStarGem = isStarPowerActive || ((idx + 1) % 10 == 0)
                    drawGuitarHeroGem(canvas, note.lane, headY, isStarGem)
                }
            }
        } else {
            // Visual pita tahan saat Mode Rekam
            for (lane in 0 until 4) {
                if (lanePressed[lane] && recordPressStartTime[lane] >= 0L) {
                    val holdElapsed = currentTime - recordPressStartTime[lane]
                    val targetY = getTargetYForLane(lane)
                    val topY = (targetY - (holdElapsed * 0.5f)).coerceAtLeast(40f)
                    val uCenter = (lane + 0.5f) / 4f

                    val botCx = getHighwayX(uCenter, targetY)
                    val topCx = getHighwayX(uCenter, topY)
                    val botHalf = baseNoteRadiusX * 0.34f
                    val topHalf = baseNoteRadiusX * (getHalfWidthAtY(topY) / hitLineHalfWidth).coerceIn(0.2f, 1f) * 0.34f

                    holdRibbonPath.reset()
                    holdRibbonPath.moveTo(botCx - botHalf, targetY)
                    holdRibbonPath.lineTo(topCx - topHalf, topY)
                    holdRibbonPath.lineTo(topCx + topHalf, topY)
                    holdRibbonPath.lineTo(botCx + botHalf, targetY)
                    holdRibbonPath.close()

                    paint.style = Paint.Style.FILL
                    paint.color = laneColors[lane]
                    paint.alpha = 190
                    canvas.drawPath(holdRibbonPath, paint)
                    paint.alpha = 255
                }
            }

            for (rec in recordedNotes) {
                val elapsed = currentTime - (rec.timeMs + rec.durationMs)
                if (elapsed in 0..500) {
                    val targetY = getTargetYForLane(rec.lane)
                    val noteY = (targetY - (elapsed * 0.65f)).coerceAtLeast(20f)
                    val alpha = (255 * (1f - elapsed / 500f)).toInt().coerceIn(0, 255)
                    drawGuitarHeroGem(canvas, rec.lane, noteY, isStarGem = false, alpha = alpha)
                }
            }
        }

        // 3. Semburan api di fret saat not dipukul/ditahan
        drawFretFlames(canvas, currentTime)

        // 4. HUD Sisi Kiri (Score, High Score, Akurasi %, Rank, Combo & Star Power)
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
            // Score
            paint.color = Color.LTGRAY
            paint.textSize = 22f
            canvas.drawText("SCORE", 30f, 44f, paint)

            paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#00E676")
            paint.textSize = 40f
            canvas.drawText("$score", 30f, 84f, paint)

            // High Score
            paint.color = Color.parseColor("#FFD740")
            paint.textSize = 22f
            canvas.drawText("BEST: $highScore", 30f, 116f, paint)

            // Akurasi (%) & Rank
            val liveAcc = getLiveAccuracy()
            val liveRank = calculateRank(liveAcc, missCount, max(1, perfectCount + goodCount + missCount))
            paint.color = Color.WHITE
            paint.textSize = 23f
            canvas.drawText(String.format("ACC: %.1f%%", liveAcc), 30f, 148f, paint)

            paint.color = getRankColor(liveRank)
            paint.textSize = 28f
            canvas.drawText("RANK $liveRank", 30f, 182f, paint)

            // Combo / 2x Multiplier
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

        // 5. HUD Sisi Kanan
        paint.textAlign = Paint.Align.RIGHT
        paint.color = Color.parseColor("#FFD740")
        paint.textSize = 34f
        canvas.drawText("[ PAUSE ]", width - 30f, 68f, paint)

        if (isRecordMode) {
            paint.color = Color.parseColor("#00E676")
            paint.textSize = 32f
            canvas.drawText("[ SIMPAN ]", width - 30f, 134f, paint)
        }

        // 6. Hitung mundur 3 - 2 - 1 - GO!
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

        // 7. Teks Judgement di atas papan pukul
        if (judgementAlpha > 0 && !isRecordMode) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = lastJudgementColor
            paint.alpha = judgementAlpha
            paint.textSize = 46f
            canvas.drawText(lastJudgement, centerX, hitLineBaseY - (height * 0.17f), paint)
            paint.alpha = 255
            if (!isPaused) {
                judgementAlpha = (judgementAlpha - 12).coerceAtLeast(0)
            }
        }

        // 8. Overlay gelap saat Pause
        if (isPaused) {
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(145, 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private fun drawStarPowerWidget(canvas: Canvas) {
        // Ditempatkan di sisi kiri-tengah agar tidak bertabrakan dengan bagian bawah papan yang diperlebar
        val barTop = height * 0.54f
        val barBottom = barTop + 24f
        val leftEdgeAtBar = centerX - getHalfWidthAtY(barBottom)
        val barLeft = 30f
        val barRight = (leftEdgeAtBar - 20f).coerceIn(155f, 275f)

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
        val refY = y.coerceAtLeast(hitLineBaseY * 0.92f)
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
                laneFlameIntensity[lane] = 0.9f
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
            laneFlameIntensity[lane] = 1.0f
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

        if (completed) {
            val finalRecorded = if (isRecordMode) {
                recordedNotes.sortedBy { it.timeMs }
            } else null

            val finalAcc = getFinalAccuracy()
            val finalRank = calculateRank(finalAcc, missCount, notes.size)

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
