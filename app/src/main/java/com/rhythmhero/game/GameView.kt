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
        if (isCountingDown) {
            countdownStartTimeMs = SystemClock.elapsedRealtime() - countdownPausedElapsedMs
        } else {
            try {
                mediaPlayer?.start()
            } catch (_: Exception) {}
        }
        isPaused = false
    }

    override fun run() {
        while (isRunning) {
            if (!holder.surface.isValid) continue
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas()
                if (canvas != null) {
                    if (!isPaused) {
                        update()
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

    private fun triggerHaptic() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(18)
            }
        } catch (_: Exception) {}
    }

    private fun update() {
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
                    score += 100
                    showJudgement("HOLD COMPLETE!", Color.parseColor("#00E676"))
                } else if (!lanePressed[note.lane]) {
                    note.isHolding = false
                    note.holdCompleted = true
                    if (endTime - currentTime > 180L) {
                        combo = 0
                        showJudgement("RELEASED EARLY", Color.parseColor("#FF8A80"))
                    }
                } else {
                    score += 2
                }
            }
        }
    }

    private fun drawGame(canvas: Canvas) {
        canvas.drawColor(Color.parseColor("#0D0F14"))

        // Papan jalur di tengah layar
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#131720")
        canvas.drawRect(boardLeft, 0f, boardRight, height.toFloat(), paint)

        paint.color = Color.parseColor("#2E3546")
        paint.strokeWidth = 4f
        canvas.drawLine(boardLeft, 0f, boardLeft, height.toFloat(), paint)

        for (i in 0 until 4) {
            val left = boardLeft + (i * laneWidth)
            val right = left + laneWidth

            if (lanePressed[i]) {
                paint.color = laneColors[i]
                paint.alpha = 55
                canvas.drawRect(left, 0f, right, height.toFloat(), paint)
                paint.alpha = 255
            }

            paint.color = if (i == 3) Color.parseColor("#2E3546") else Color.parseColor("#222632")
            paint.strokeWidth = if (i == 3) 4f else 3f
            canvas.drawLine(right, 0f, right, height.toFloat(), paint)

            val cx = left + (laneWidth / 2f)
            paint.style = if (lanePressed[i]) Paint.Style.FILL else Paint.Style.STROKE
            paint.strokeWidth = 7f
            paint.color = laneColors[i]
            canvas.drawCircle(cx, hitLineY, noteRadius, paint)
            paint.style = Paint.Style.FILL
        }

        // Garis horizontal target pukul
        paint.color = Color.WHITE
        paint.alpha = 90
        paint.strokeWidth = 4f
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

                    paint.color = Color.WHITE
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

        // HUD Sisi Kiri
        paint.textAlign = Paint.Align.LEFT
        paint.color = Color.WHITE
        paint.textSize = 40f
        paint.typeface = Typeface.DEFAULT_BOLD

        if (isRecordMode) {
            paint.color = Color.parseColor("#FF5252")
            canvas.drawText("● REC (${recordedNotes.size})", 36f, 76f, paint)
            paint.color = Color.LTGRAY
            paint.textSize = 26f
            canvas.drawText("Tap = Biasa", 36f, 118f, paint)
            canvas.drawText("Tahan = Long", 36f, 152f, paint)
        } else {
            canvas.drawText("SCORE", 36f, 68f, paint)
            paint.color = Color.parseColor("#00E676")
            paint.textSize = 46f
            canvas.drawText("$score", 36f, 120f, paint)

            if (combo > 1) {
                paint.color = Color.parseColor("#FFD740")
                paint.textSize = 36f
                canvas.drawText("${combo}x COMBO", 36f, 174f, paint)
            }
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

        // Hitung mundur 3 - 2 - 1 - GO! di tengah layar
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
            paint.textSize = 54f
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

            if (y < 110f && x > width - 260f) {
                pauseGame()
                return true
            }

            if (isRecordMode && y in 110f..185f && x > width - 260f) {
                stopGame(completed = true)
                return true
            }

            val lane = getLaneFromX(x)
            handleLaneDown(lane)
        }

        val newPressed = BooleanArray(4)
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            for (i in 0 until event.pointerCount) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == pointerIndex) continue
                val lane = getLaneFromX(event.getX(i))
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
            // Jangan rekam ketukan selama masa hitung mundur 3 detik
            if (isCountingDown) return
            val currentTime = getCurrentSongTime().coerceAtLeast(0L)
            if (recordPressStartTime[lane] < 0L) {
                recordPressStartTime[lane] = currentTime
                triggerHaptic()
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
            triggerHaptic()

            val diff = abs(targetNote.timeMs - currentTime)
            if (diff <= perfectWindowMs) {
                score += 100 + (combo * 5)
                combo++
                showJudgement("PERFECT!", Color.parseColor("#00E676"))
            } else {
                score += 50 + (combo * 2)
                combo++
                showJudgement("GOOD", Color.parseColor("#00B0FF"))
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
