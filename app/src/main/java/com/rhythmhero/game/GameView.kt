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

    // Sistem Star Power 2x (0.0f .. 1.0f)
    private var starPowerCharge = 0f
    private var isStarPowerActive = false
    private val starPowerDurationMs = 8000f // 8 detik penuh saat 100%
    private var lastFrameRealTimeMs = 0L
    private val starPowerBtnRect = RectF()

    private val laneColors = intArrayOf(
        Color.parseColor("#00E676"), // Hijau
        Color.parseColor("#FF1744"), // Merah
        Color.parseColor("#FFEA00"), // Kuning
        Color.parseColor("#00B0FF")  // Biru
    )

    private val lanePressed = BooleanArray(4)
    private val recordPressStartTime = LongArray(4) { -1L }
    private val recordedNotes = CopyOnWriteArrayList<NoteData>()
    private val notes = initialNotes

    private val noteTravelTimeMs = (1400f / noteSpeedMultiplier).toLong()
    private val perfectWindowMs = 80L
    private val goodWindowMs = 155L

    private var score = 0
    private var combo = 0
    private var maxCombo = 0
    private var lastJudgement = ""
    private var lastJudgementColor = Color.WHITE
    private var judgementAlpha = 0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var hitLineY = 0f
    private var boardLeft = 0f
    private var boardRight = 0f
    private var laneWidth = 0f
    private var noteRadius = 40f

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
        val boardWidth = (w * 0.48f).coerceIn(h * 0.65f, w * 0.64f)
        boardLeft = (w - boardWidth) / 2f
        boardRight = boardLeft + boardWidth
        laneWidth = boardWidth / 4f
        hitLineY = h * 0.82f
        noteRadius = min(laneWidth * 0.33f, h * 0.085f)

        // Area tombol Star Power di panel kiri bawah
        val btnRight = (boardLeft - 24f).coerceAtLeast(240f)
        starPowerBtnRect.set(32f, h * 0.56f, btnRight, h * 0.82f)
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

    private fun activateStarPower() {
        if (isRecordMode || isCountingDown || isStarPowerActive) return
        if (starPowerCharge >= 0.50f) {
            isStarPowerActive = true
            triggerHaptic(45L)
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

        if (isRecordMode) return

        // Kurangi energi Star Power secara bertahap saat aktif
        if (isStarPowerActive && !isCountingDown) {
            starPowerCharge -= (dtMs.toFloat() / starPowerDurationMs)
            if (starPowerCharge <= 0f) {
                starPowerCharge = 0f
                isStarPowerActive = false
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
                    if (!isStarPowerActive) {
                        starPowerCharge = (starPowerCharge + 0.10f).coerceAtMost(1f)
                    }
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

    private fun drawGame(canvas: Canvas) {
        canvas.drawColor(Color.parseColor("#0D0F14"))

        // Papan jalur di tengah layar (menyala cyan saat Star Power 2x aktif)
        paint.style = Paint.Style.FILL
        paint.color = if (isStarPowerActive) Color.parseColor("#11212B") else Color.parseColor("#131720")
        canvas.drawRect(boardLeft, 0f, boardRight, height.toFloat(), paint)

        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#2E3546")
        paint.strokeWidth = if (isStarPowerActive) 6f else 4f
        canvas.drawLine(boardLeft, 0f, boardLeft, height.toFloat(), paint)

        for (i in 0 until 4) {
            val left = boardLeft + (i * laneWidth)
            val right = left + laneWidth

            if (lanePressed[i]) {
                paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else laneColors[i]
                paint.alpha = 55
                canvas.drawRect(left, 0f, right, height.toFloat(), paint)
                paint.alpha = 255
            }

            paint.color = when {
                i == 3 && isStarPowerActive -> Color.parseColor("#00E5FF")
                i == 3 -> Color.parseColor("#2E3546")
                else -> Color.parseColor("#222632")
            }
            paint.strokeWidth = if (i == 3) (if (isStarPowerActive) 6f else 4f) else 3f
            canvas.drawLine(right, 0f, right, height.toFloat(), paint)

            val cx = left + (laneWidth / 2f)
            paint.style = if (lanePressed[i]) Paint.Style.FILL else Paint.Style.STROKE
            paint.strokeWidth = 7f
            paint.color = laneColors[i]
            canvas.drawCircle(cx, hitLineY, noteRadius, paint)
            paint.style = Paint.Style.FILL
        }

        // Garis horizontal target pukul
        paint.color = if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.WHITE
        paint.alpha = if (isStarPowerActive) 180 else 90
        paint.strokeWidth = if (isStarPowerActive) 6f else 4f
        canvas.drawLine(boardLeft, hitLineY, boardRight, hitLineY, paint)
        paint.alpha = 255

        val currentTime = getCurrentSongTime()

        if (!isRecordMode) {
            for (note in notes) {
                if (note.missed) continue
                if (note.hit && (note.durationMs == 0L || note.holdCompleted)) continue

                val headDiff = note.timeMs - currentTime
                val tailDiff = (note.timeMs + note.durationMs) - currentTime

                if (headDiff <= noteTravelTimeMs && tailDiff >= -goodWindowMs) {
                    val headProgress = 1f - (headDiff.toFloat() / noteTravelTimeMs.toFloat())
                    var headY = headProgress * hitLineY
                    if (note.isHolding && headY > hitLineY) headY = hitLineY

                    val cx = boardLeft + (note.lane * laneWidth) + (laneWidth / 2f)
                    val r = noteRadius * 0.94f

                    if (note.durationMs > 0L) {
                        val tailProgress = 1f - (tailDiff.toFloat() / noteTravelTimeMs.toFloat())
                        val tailY = tailProgress * hitLineY
                        val barHalfWidth = r * 0.45f

                        paint.color = laneColors[note.lane]
                        paint.alpha = if (note.isHolding) 220 else 130
                        canvas.drawRect(
                            cx - barHalfWidth,
                            tailY,
                            cx + barHalfWidth,
                            headY,
                            paint
                        )
                        paint.alpha = 255

                        canvas.drawCircle(cx, tailY, barHalfWidth, paint)
                    }

                    paint.color = laneColors[note.lane]
                    canvas.drawCircle(cx, headY, r, paint)

                    paint.color = if (isStarPowerActive) Color.parseColor("#E0F7FA") else Color.WHITE
                    canvas.drawCircle(cx, headY, r * 0.42f, paint)
                }
            }
        } else {
            for (i in 0 until 4) {
                if (lanePressed[i] && recordPressStartTime[i] >= 0L) {
                    val holdElapsed = currentTime - recordPressStartTime[i]
                    val cx = boardLeft + (i * laneWidth) + (laneWidth / 2f)
                    paint.color = laneColors[i]
                    paint.alpha = 180
                    val barHeight = (holdElapsed * 0.5f).coerceAtMost(hitLineY)
                    canvas.drawRect(cx - 22f, hitLineY - barHeight, cx + 22f, hitLineY, paint)
                    paint.alpha = 255
                }
            }

            for (rec in recordedNotes) {
                val elapsed = currentTime - (rec.timeMs + rec.durationMs)
                if (elapsed in 0..500) {
                    val noteY = hitLineY - (elapsed * 0.6f)
                    val cx = boardLeft + (rec.lane * laneWidth) + (laneWidth / 2f)
                    paint.color = laneColors[rec.lane]
                    paint.alpha = (255 * (1f - elapsed / 500f)).toInt().coerceIn(0, 255)
                    canvas.drawCircle(cx, noteY, noteRadius * 0.78f, paint)
                    paint.alpha = 255
                }
            }
        }

        // HUD Sisi Kiri (Skor, Combo & Star Power 2x)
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

            // Gambar Meteran & Tombol Star Power 2x di Sisi Kiri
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
            canvas.drawText("BERSIAP...", width / 2f, height * 0.34f, paint)

            paint.color = Color.WHITE
            paint.textSize = 130f
            canvas.drawText("$secondsLeft", width / 2f, height * 0.54f, paint)
        } else if (goFlashAlpha > 0) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = Color.parseColor("#00E676")
            paint.alpha = goFlashAlpha
            paint.textSize = 96f
            canvas.drawText("GO!", width / 2f, height * 0.48f, paint)
            paint.alpha = 255
            if (!isPaused) {
                goFlashAlpha = (goFlashAlpha - 14).coerceAtLeast(0)
            }
        }

        // Teks Judgement
        if (judgementAlpha > 0 && !isRecordMode) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = lastJudgementColor
            paint.alpha = judgementAlpha
            paint.textSize = 50f
            canvas.drawText(lastJudgement, width / 2f, hitLineY - (height * 0.24f), paint)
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
        val barLeft = 36f
        val barRight = (boardLeft - 28f).coerceAtLeast(220f)
        val barTop = height * 0.62f
        val barBottom = barTop + 26f
        val isReady = starPowerCharge >= 0.50f

        // Label Star Power
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = 24f
        paint.color = when {
            isStarPowerActive -> Color.parseColor("#00E5FF")
            isReady -> Color.parseColor("#FFD740")
            else -> Color.LTGRAY
        }
        val pct = (starPowerCharge * 100).toInt()
        canvas.drawText("STAR POWER ($pct%)", barLeft, barTop - 12f, paint)

        // Background bar
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#1E2433")
        canvas.drawRoundRect(barLeft, barTop, barRight, barBottom, 12f, 12f, paint)

        // Isi bar
        val fillRight = barLeft + ((barRight - barLeft) * starPowerCharge.coerceIn(0f, 1f))
        if (fillRight > barLeft) {
            paint.color = if (isStarPowerActive || isReady) {
                Color.parseColor("#00E5FF")
            } else {
                Color.parseColor("#4FC3F7")
            }
            canvas.drawRoundRect(barLeft, barTop, fillRight, barBottom, 12f, 12f, paint)
        }

        // Garis batas 50% siap aktif
        val halfX = barLeft + ((barRight - barLeft) * 0.5f)
        paint.color = Color.WHITE
        paint.strokeWidth = 3f
        canvas.drawLine(halfX, barTop, halfX, barBottom, paint)

        // Tombol Aktivasi saat >= 50%
        if (isReady && !isStarPowerActive) {
            val btnTop = barBottom + 16f
            val btnBottom = btnTop + 56f
            starPowerBtnRect.set(barLeft, btnTop, barRight, btnBottom)

            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#00E5FF")
            canvas.drawRoundRect(starPowerBtnRect, 14f, 14f, paint)

            paint.textAlign = Paint.Align.CENTER
            paint.color = Color.parseColor("#0D0F14")
            paint.textSize = 26f
            canvas.drawText(
                "★ AKTIFKAN 2X ★",
                starPowerBtnRect.centerX(),
                starPowerBtnRect.centerY() + 9f,
                paint
            )
        }
    }

    private fun getLaneFromX(x: Float): Int {
        return ((x - boardLeft) / laneWidth).toInt().coerceIn(0, 3)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isPaused) return true

        val action = event.actionMasked
        val pointerIndex = event.actionIndex

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            val x = event.getX(pointerIndex)
            val y = event.getY(pointerIndex)

            // Cek tombol [ PAUSE ] di pojok kanan atas
            if (y < 110f && x > width - 260f) {
                pauseGame()
                return true
            }

            // Cek tombol [ SIMPAN ] khusus Mode Rekam
            if (isRecordMode && y in 110f..185f && x > width - 260f) {
                stopGame(completed = true)
                return true
            }

            // Cek tap di area kiri luar papan untuk mengaktifkan Star Power 2x dengan mudah
            if (!isRecordMode && x < boardLeft - 12f && y > 160f) {
                if (starPowerCharge >= 0.50f && !isStarPowerActive) {
                    activateStarPower()
                    return true
                }
            }

            val lane = getLaneFromX(x)
            handleLaneDown(lane)
        }

        val newPressed = BooleanArray(4)
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            for (i in 0 until event.pointerCount) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == pointerIndex) continue
                val tx = event.getX(i)
                val ty = event.getY(i)
                // Abaikan jari yang sedang menekan area Star Power kiri agar tidak memicu jalur Hijau
                if (!isRecordMode && tx < boardLeft - 12f && ty > 160f) continue
                val lane = getLaneFromX(tx)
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
            triggerHaptic(18L)

            val multiplier = if (isStarPowerActive) 2 else 1
            val diff = abs(targetNote.timeMs - currentTime)

            if (diff <= perfectWindowMs) {
                score += (100 + (combo * 5)) * multiplier
                combo++
                if (!isStarPowerActive) {
                    starPowerCharge = (starPowerCharge + 0.08f).coerceAtMost(1f)
                }
                showJudgement(
                    if (isStarPowerActive) "PERFECT 2X!" else "PERFECT!",
                    if (isStarPowerActive) Color.parseColor("#00E5FF") else Color.parseColor("#00E676")
                )
            } else {
                score += (50 + (combo * 2)) * multiplier
                combo++
                if (!isStarPowerActive) {
                    starPowerCharge = (starPowerCharge + 0.03f).coerceAtMost(1f)
                }
                showJudgement(
                    if (isStarPowerActive) "GOOD 2X" else "GOOD",
                    Color.parseColor("#00B0FF")
                )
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
