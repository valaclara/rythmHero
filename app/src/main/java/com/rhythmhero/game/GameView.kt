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
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.pow

class GameView(
    context: Context,
    private val audioUri: Uri,
    private val isRecordMode: Boolean,
    private val initialNotes: MutableList<NoteData>,
    private val audioOffsetMs: Long,
    private val noteSpeedMultiplier: Float,
    private val onPauseRequested: () -> Unit,
    private val onGameFinished: (score: Int, maxCombo: Int, recordedNotes: List<NoteData>?) -> Unit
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
        Color.parseColor("#007A3D"),
        Color.parseColor("#990022"),
        Color.parseColor("#998A00"),
        Color.parseColor("#005F8C")
    )

    private val lanePressed = BooleanArray(4)
    private val laneHitFlash = IntArray(4)
    private val recordPressStartTime = LongArray(4) { -1L }
    private val recordedNotes = CopyOnWriteArrayList<NoteData>()
    private val notes = initialNotes

    private val noteTravelTimeMs = (1450f / noteSpeedMultiplier).toLong()
    private val perfectWindowMs = 80L
    private val goodWindowMs = 155L

    private var score = 0
    private var combo = 0
    private var maxCombo = 0
    private var lastJudgement = ""
    private var lastJudgementColor = Color.WHITE
    private var judgementAlpha = 0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highwayPath = Path()
    private val railPath = Path()
    private val holdRibbonPath = Path()

    // Dimensi perspektif papan melengkung (Guitar Hero style)
    private var centerX = 0f
    private var topHalfWidth = 0f
    private var bottomHalfWidth = 0f
    private var hitLineBaseY = 0f
    private var hitLineHalfWidth = 0f
    private var baseNoteRadiusX = 44f
    private val perspectivePower = 1.38f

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
        topHalfWidth = (w * 0.058f).coerceAtLeast(56f)
        bottomHalfWidth = (w * 0.31f).coerceIn(h * 0.44f, w * 0.36f)
        hitLineBaseY = h * 0.83f
        hitLineHalfWidth = getHalfWidthAtY(hitLineBaseY)
        val hitLaneWidth = (hitLineHalfWidth * 2f) / 4f
        baseNoteRadiusX = min(hitLaneWidth * 0.36f, h * 0.088f)
    }

    private fun getHalfWidthAtY(y: Float): Float {
        if (height <= 0) return bottomHalfWidth
        val yNorm = (y / height.toFloat()).coerceIn(0f, 1.15f)
        val curve = yNorm.pow(perspectivePower)
        return topHalfWidth + (bottomHalfWidth - topHalfWidth) * curve
    }

    /**
     * Menghitung koordinat X pada papan melengkung untuk posisi horizontal u (0.0 .. 1.0) dan ketinggian y
     */
    private fun getHighwayX(u: Float, y: Float): Float {
        val halfW = getHalfWidthAtY(y)
        return centerX + ((u - 0.5f) * 2f * halfW)
    }

    /**
     * Sedikit lengkungan busur perspektif pada garis target pukul untuk tiap jalur (0..3)
     */
    private fun getTargetYForLane(lane: Int): Float {
        val u = (lane + 0.5f) / 4f
        val distFromCenter = abs(u - 0.5f) * 2f // 0 di tengah, 1 di tepi
        val arcDrop = (1f - distFromCenter * distFromCenter) * (height * 0.018f)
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

        for (i in 0 until 4) {
            if (laneHitFlash[i] > 0) {
                laneHitFlash[i] = (laneHitFlash[i] - 18).coerceAtLeast(0)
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
                combo = 0
                showJudgement("MISS", Color.GRAY)
            }

            if (note.durationMs > 0L && note.isHolding && !note.holdCompleted) {
                val endTime = note.timeMs + note.durationMs
                if (currentTime >= endTime) {
                    note.isHolding = false
                    note.holdCompleted = true
                    score += 100 * multiplier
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
                    score += 2 * multiplier
                }
            }
        }
    }

    private fun drawCurvedHighway(canvas: Canvas) {
        val steps = 28
        val h = height.toFloat()

        // 1. Bentuk badan papan melengkung (trapesium cekung 3D)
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
        paint.color = if (isStarPowerActive) Color.parseColor("#0B1922") else Color.parseColor("#090B10")
        canvas.drawPath(highwayPath, paint)

        // 2. Sorotan jalur saat ditekan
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
                paint.alpha = 45
                canvas.drawPath(railPath, paint)
                paint.alpha = 255
            }
        }

        // 3. Garis tepi luar & pembatas 4 jalur yang melengkung halus
        paint.style = Paint.Style.STROKE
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
                isOuterRail -> Color.parseColor("#4FC3F7")
                isStarPowerActive -> Color.parseColor("#1D4E63")
                else -> Color.parseColor("#252B3B")
            }
            paint.strokeWidth = if (isOuterRail) (if (isStarPowerActive) 7f else 5f) else 2.5f
            canvas.drawPath(railPath, paint)
        }

        // 4. Garis busur target pukul melintang
        railPath.reset()
        val arcSteps = 20
        for (s in 0..arcSteps) {
            val u = s / arcSteps.toFloat()
            val distFromCenter = abs(u - 0.5f) * 2f
            val y = hitLineBaseY + (1f - distFromCenter * distFromCenter) * (h * 0.018f)
            val x = getHighwayX(u, y)
            if (s == 0) railPath.moveTo(x, y) else railPath.lineTo(x, y)
        }
        paint.style = Paint.Style.STROKE
        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.WHITE
        paint.alpha = if (isStarPowerActive) 210 else 135
        paint.strokeWidth = if (isStarPowerActive) 6f else 4f
        canvas.drawPath(railPath, paint)
        paint.alpha = 255

        // 5. Tombol 4 Fret Perspektif (Hijau, Merah, Kuning, Biru) di garis pukul
        for (lane in 0 until 4) {
            val uCenter = (lane + 0.5f) / 4f
            val targetY = getTargetYForLane(lane)
            val cx = getHighwayX(uCenter, targetY)
            val scale = (getHalfWidthAtY(targetY) / hitLineHalfWidth).coerceIn(0.85f, 1.15f)
            val rx = baseNoteRadiusX * scale
            val ry = rx * 0.64f

            // Cincin luar gelap (dudukan fret)
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#151924")
            canvas.drawOval(cx - rx * 1.12f, targetY - ry * 1.12f + 5f, cx + rx * 1.12f, targetY + ry * 1.12f + 5f, paint)

            if (lanePressed[lane]) {
                // Tombol menyala penuh saat ditekan
                paint.color = laneColors[lane]
                canvas.drawOval(cx - rx, targetY - ry, cx + rx, targetY + ry, paint)

                paint.color = Color.WHITE
                paint.alpha = 180
                canvas.drawOval(cx - rx * 0.55f, targetY - ry * 0.55f, cx + rx * 0.55f, targetY + ry * 0.55f, paint)
                paint.alpha = 255
            } else {
                // Cincin berwarna saat idle
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 7f
                paint.color = laneColors[lane]
                canvas.drawOval(cx - rx, targetY - ry, cx + rx, targetY + ry, paint)

                paint.style = Paint.Style.FILL
                paint.color = laneDarkColors[lane]
                paint.alpha = 90
                canvas.drawOval(cx - rx * 0.85f, targetY - ry * 0.85f, cx + rx * 0.85f, targetY + ry * 0.85f, paint)
                paint.alpha = 255
            }

            // Efek kilatan cahaya saat berhasil memukul not
            if (laneHitFlash[lane] > 0) {
                paint.style = Paint.Style.FILL
                paint.color = Color.WHITE
                paint.alpha = laneHitFlash[lane]
                val burstScale = 1f + ((255 - laneHitFlash[lane]) / 255f) * 0.45f
                canvas.drawOval(
                    cx - rx * burstScale,
                    targetY - ry * burstScale,
                    cx + rx * burstScale,
                    targetY + ry * burstScale,
                    paint
                )
                paint.alpha = 255
            }
        }
        paint.style = Paint.Style.FILL
    }

    private fun drawPerspectiveNote(
        canvas: Canvas,
        lane: Int,
        y: Float,
        alpha: Int = 255
    ) {
        val uCenter = (lane + 0.5f) / 4f
        val cx = getHighwayX(uCenter, y)
        val scale = (getHalfWidthAtY(y) / hitLineHalfWidth).coerceIn(0.16f, 1.25f)
        val rx = baseNoteRadiusX * scale * 0.94f
        val ry = rx * 0.62f
        val thickness = (10f * scale).coerceAtLeast(2f)

        paint.style = Paint.Style.FILL

        // Sisi bawah 3D puck (ketebalan not)
        paint.color = laneDarkColors[lane]
        paint.alpha = alpha
        canvas.drawOval(cx - rx, y - ry + thickness, cx + rx, y + ry + thickness, paint)

        // Permukaan atas not berwarna
        paint.color = laneColors[lane]
        paint.alpha = alpha
        canvas.drawOval(cx - rx, y - ry, cx + rx, y + ry, paint)

        // Bagian tengah putih / cyan bercahaya
        paint.color = if (isStarPowerActive) Color.parseColor("#E0F7FA") else Color.WHITE
        paint.alpha = alpha
        canvas.drawOval(cx - rx * 0.48f, y - ry * 0.48f, cx + rx * 0.48f, y + ry * 0.48f, paint)
        paint.alpha = 255
    }

    private fun drawGame(canvas: Canvas) {
        // Latar panggung gelap dengan sedikit nuansa biru panggung
        canvas.drawColor(Color.parseColor("#0B0E17"))

        // Gambar papan melengkung & 4 fret target
        drawCurvedHighway(canvas)

        val currentTime = getCurrentSongTime()

        if (!isRecordMode) {
            for (note in notes) {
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

                    // Pita Long Note yang menyempit mengikuti perspektif papan
                    if (note.durationMs > 0L) {
                        val tailLinearProgress = 1f - (tailDiff.toFloat() / noteTravelTimeMs.toFloat())
                        val tailVisualProgress = tailLinearProgress.coerceAtLeast(0f).pow(1.35f)
                        val tailY = (tailVisualProgress * targetY).coerceAtMost(headY)

                        val headCx = getHighwayX(uCenter, headY)
                        val tailCx = getHighwayX(uCenter, tailY)
                        val headScale = (getHalfWidthAtY(headY) / hitLineHalfWidth).coerceIn(0.16f, 1.25f)
                        val tailScale = (getHalfWidthAtY(tailY) / hitLineHalfWidth).coerceIn(0.16f, 1.25f)

                        val headHalfBar = baseNoteRadiusX * headScale * 0.42f
                        val tailHalfBar = baseNoteRadiusX * tailScale * 0.42f

                        holdRibbonPath.reset()
                        holdRibbonPath.moveTo(headCx - headHalfBar, headY)
                        holdRibbonPath.lineTo(tailCx - tailHalfBar, tailY)
                        holdRibbonPath.lineTo(tailCx + tailHalfBar, tailY)
                        holdRibbonPath.lineTo(headCx + headHalfBar, headY)
                        holdRibbonPath.close()

                        paint.style = Paint.Style.FILL
                        paint.color = laneColors[note.lane]
                        paint.alpha = if (note.isHolding) 220 else 135
                        canvas.drawPath(holdRibbonPath, paint)
                        paint.alpha = 255

                        // Ujung bulat ekor Long Note
                        val tailRy = tailHalfBar * 0.62f
                        canvas.drawOval(
                            tailCx - tailHalfBar,
                            tailY - tailRy,
                            tailCx + tailHalfBar,
                            tailY + tailRy,
                            paint
                        )
                    }

                    // Kepala not 3D
                    drawPerspectiveNote(canvas, note.lane, headY)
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
                    val botHalf = baseNoteRadiusX * 0.42f
                    val topHalf = baseNoteRadiusX * (getHalfWidthAtY(topY) / hitLineHalfWidth).coerceIn(0.2f, 1f) * 0.42f

                    holdRibbonPath.reset()
                    holdRibbonPath.moveTo(botCx - botHalf, targetY)
                    holdRibbonPath.lineTo(topCx - topHalf, topY)
                    holdRibbonPath.lineTo(topCx + topHalf, topY)
                    holdRibbonPath.lineTo(botCx + botHalf, targetY)
                    holdRibbonPath.close()

                    paint.style = Paint.Style.FILL
                    paint.color = laneColors[lane]
                    paint.alpha = 180
                    canvas.drawPath(holdRibbonPath, paint)
                    paint.alpha = 255
                }
            }

            // Efek not naik ke atas saat Mode Rekam
            for (rec in recordedNotes) {
                val elapsed = currentTime - (rec.timeMs + rec.durationMs)
                if (elapsed in 0..500) {
                    val targetY = getTargetYForLane(rec.lane)
                    val noteY = (targetY - (elapsed * 0.65f)).coerceAtLeast(20f)
                    val alpha = (255 * (1f - elapsed / 500f)).toInt().coerceIn(0, 255)
                    drawPerspectiveNote(canvas, rec.lane, noteY, alpha)
                }
            }
        }

        // HUD Sisi Kiri (Skor, Combo & Star Power 100 Note)
        paint.textAlign = Paint.Align.LEFT
        paint.color = Color.WHITE
        paint.textSize = 36f
        paint.typeface = Typeface.DEFAULT_BOLD

        if (isRecordMode) {
            paint.color = Color.parseColor("#FF5252")
            canvas.drawText("● REC (${recordedNotes.size})", 36f, 76f, paint)
            paint.color = Color.LTGRAY
            paint.textSize = 26f
            canvas.drawText("Tap = Biasa", 36f, 118f, paint)
            canvas.drawText("Tahan = Long", 36f, 152f, paint)
        } else {
            canvas.drawText("SCORE", 36f, 62f, paint)
            paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#00E676")
            paint.textSize = 44f
            canvas.drawText("$score", 36f, 110f, paint)

            if (isStarPowerActive) {
                paint.color = Color.parseColor("#00E5FF")
                paint.textSize = 30f
                canvas.drawText("★ 2X MULTIPLIER", 36f, 152f, paint)
            } else if (combo > 1) {
                paint.color = Color.parseColor("#FFD740")
                paint.textSize = 32f
                canvas.drawText("${combo}x COMBO", 36f, 152f, paint)
            }

            drawStarPowerWidget(canvas)
        }

        // HUD Sisi Kanan
        paint.textAlign = Paint.Align.RIGHT
        paint.color = Color.parseColor("#FFD740")
        paint.textSize = 36f
        canvas.drawText("[ PAUSE ]", width - 36f, 76f, paint)

        if (isRecordMode) {
            paint.color = Color.parseColor("#00E676")
            paint.textSize = 34f
            canvas.drawText("[ SIMPAN ]", width - 36f, 145f, paint)
        }

        // Hitung mundur 3 - 2 - 1 - GO!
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

        // Teks Judgement di atas papan pukul
        if (judgementAlpha > 0 && !isRecordMode) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = lastJudgementColor
            paint.alpha = judgementAlpha
            paint.textSize = 48f
            canvas.drawText(lastJudgement, centerX, hitLineBaseY - (height * 0.16f), paint)
            paint.alpha = 255
            if (!isPaused) {
                judgementAlpha = (judgementAlpha - 12).coerceAtLeast(0)
            }
        }

        // Overlay gelap saat Pause
        if (isPaused) {
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(145, 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        }
    }

    private fun drawStarPowerWidget(canvas: Canvas) {
        val leftEdgeAtBottom = centerX - bottomHalfWidth
        val barLeft = 32f
        val barRight = (leftEdgeAtBottom - 24f).coerceIn(180f, 320f)
        val barTop = height * 0.68f
        val barBottom = barTop + 26f

        val progress = if (isStarPowerActive) {
            (starPowerRemainingMs / starPowerDurationMs).coerceIn(0f, 1f)
        } else {
            (starPowerNotesHit.toFloat() / starPowerTargetNotes.toFloat()).coerceIn(0f, 1f)
        }

        paint.textAlign = Paint.Align.LEFT
        paint.textSize = 22f
        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#FFD740")
        val headerText = if (isStarPowerActive) {
            val secLeft = ceil(starPowerRemainingMs / 1000f).toInt().coerceAtLeast(1)
            "★ 2X AKTIF (${secLeft}d)"
        } else {
            "STAR ($starPowerNotesHit/$starPowerTargetNotes)"
        }
        canvas.drawText(headerText, barLeft, barTop - 12f, paint)

        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#1E2433")
        canvas.drawRoundRect(barLeft, barTop, barRight, barBottom, 13f, 13f, paint)

        val fillRight = barLeft + ((barRight - barLeft) * progress)
        if (fillRight > barLeft) {
            paint.color = if (isStarPowerActive) {
                Color.parseColor("#00E5FF")
            } else {
                Color.parseColor("#4FC3F7")
            }
            canvas.drawRoundRect(barLeft, barTop, fillRight, barBottom, 13f, 13f, paint)
        }

        paint.textSize = 18f
        paint.color = Color.LTGRAY
        val subText = if (isStarPowerActive) "Skor digandakan 2x!" else "Auto-aktif 100 note"
        canvas.drawText(subText, barLeft, barBottom + 24f, paint)
    }

    private fun getLaneFromTouch(x: Float, y: Float): Int {
        // Gunakan lebar papan di area garis pukul (atau posisi y jika di bagian bawah) agar akurat di layar melengkung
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
                laneHitFlash[lane] = 200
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
            laneHitFlash[lane] = 255
            triggerHaptic(18L)

            val wasAlreadyActive = isStarPowerActive
            registerNoteHitForStarPower()

            val multiplier = if (isStarPowerActive) 2 else 1
            val diff = abs(targetNote.timeMs - currentTime)

            if (diff <= perfectWindowMs) {
                score += (100 + (combo * 5)) * multiplier
                combo++
                if (wasAlreadyActive || !isStarPowerActive) {
                    showJudgement(
                        if (isStarPowerActive) "PERFECT 2X!" else "PERFECT!",
                        if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#00E676")
                    )
                }
            } else {
                score += (50 + (combo * 2)) * multiplier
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

            post {
                onGameFinished(score, maxCombo, finalRecorded)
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
