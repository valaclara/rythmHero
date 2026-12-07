package com.rhythmhero.game

import android.content.Context
import android.graphics.*
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

class GameView(
    context: Context,
    private val audioUri: Uri,
    private val isRecordMode: Boolean,
    private val initialNotes: MutableList<NoteData>,
    private val audioOffsetMs: Long,
    private val noteSpeedMultiplier: Float,
    private val onGameFinished: (score: Int, maxCombo: Int, recordedNotes: List<NoteData>?) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private var gameThread: Thread? = null
    @Volatile private var isRunning = false
    private var mediaPlayer: MediaPlayer? = null
    private val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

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
    private var laneWidth = 0f

    init {
        holder.addCallback(this)
        isFocusable = true
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        laneWidth = width / 4f
        hitLineY = height * 0.84f
        startAudioAndLoop()
    }

    private fun startAudioAndLoop() {
        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(context, audioUri)
                prepare()
                setOnCompletionListener {
                    stopGame(completed = true)
                }
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        isRunning = true
        gameThread = Thread(this)
        gameThread?.start()
    }

    override fun run() {
        while (isRunning) {
            if (!holder.surface.isValid) continue
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas()
                if (canvas != null) {
                    update()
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

        for (i in 0 until 4) {
            val left = i * laneWidth
            val right = left + laneWidth

            if (lanePressed[i]) {
                paint.color = laneColors[i]
                paint.alpha = 50
                canvas.drawRect(left, 0f, right, height.toFloat(), paint)
                paint.alpha = 255
            }

            paint.color = Color.parseColor("#222632")
            paint.strokeWidth = 3f
            canvas.drawLine(right, 0f, right, height.toFloat(), paint)

            val cx = left + laneWidth / 2f
            val radius = laneWidth * 0.36f
            paint.style = if (lanePressed[i]) Paint.Style.FILL else Paint.Style.STROKE
            paint.strokeWidth = 8f
            paint.color = laneColors[i]
            canvas.drawCircle(cx, hitLineY, radius, paint)
            paint.style = Paint.Style.FILL
        }

        paint.color = Color.WHITE
        paint.alpha = 80
        paint.strokeWidth = 4f
        canvas.drawLine(0f, hitLineY, width.toFloat(), hitLineY, paint)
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

                    val cx = (note.lane * laneWidth) + (laneWidth / 2f)
                    val radius = laneWidth * 0.34f

                    if (note.durationMs > 0L) {
                        val tailProgress = 1f - (tailDiff.toFloat() / noteTravelTimeMs.toFloat())
                        val tailY = tailProgress * hitLineY
                        val barHalfWidth = radius * 0.45f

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
                    canvas.drawCircle(cx, headY, radius, paint)

                    paint.color = Color.WHITE
                    canvas.drawCircle(cx, headY, radius * 0.42f, paint)
                }
            }
        } else {
            for (i in 0 until 4) {
                if (lanePressed[i] && recordPressStartTime[i] >= 0L) {
                    val holdElapsed = currentTime - recordPressStartTime[i]
                    val cx = (i * laneWidth) + (laneWidth / 2f)
                    paint.color = laneColors[i]
                    paint.alpha = 180
                    val barHeight = (holdElapsed * 0.5f).coerceAtMost(hitLineY)
                    canvas.drawRect(cx - 24f, hitLineY - barHeight, cx + 24f, hitLineY, paint)
                    paint.alpha = 255
                }
            }

            for (rec in recordedNotes) {
                val elapsed = currentTime - (rec.timeMs + rec.durationMs)
                if (elapsed in 0..500) {
                    val noteY = hitLineY - (elapsed * 0.6f)
                    val cx = (rec.lane * laneWidth) + (laneWidth / 2f)
                    paint.color = laneColors[rec.lane]
                    paint.alpha = (255 * (1f - elapsed / 500f)).toInt().coerceIn(0, 255)
                    canvas.drawCircle(cx, noteY, laneWidth * 0.28f, paint)
                    paint.alpha = 255
                }
            }
        }

        paint.textAlign = Paint.Align.LEFT
        paint.color = Color.WHITE
        paint.textSize = 46f
        paint.typeface = Typeface.DEFAULT_BOLD

        if (isRecordMode) {
            paint.color = Color.parseColor("#FF5252")
            canvas.drawText("● REC (${recordedNotes.size} Not)", 40f, 88f, paint)
            paint.color = Color.LTGRAY
            paint.textSize = 32f
            canvas.drawText("Tap = Not Biasa | Tahan = Long Note", 40f, 136f, paint)
        } else {
            canvas.drawText("SCORE: $score", 40f, 88f, paint)
            if (combo > 1) {
                paint.color = Color.parseColor("#FFD740")
                paint.textSize = 38f
                canvas.drawText("${combo}x COMBO", 40f, 140f, paint)
            }
        }

        paint.textAlign = Paint.Align.RIGHT
        paint.color = Color.parseColor("#FF8A80")
        paint.textSize = 36f
        canvas.drawText("[ SELESAI ]", width - 40f, 88f, paint)

        if (judgementAlpha > 0 && !isRecordMode) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = lastJudgementColor
            paint.alpha = judgementAlpha
            paint.textSize = 60f
            canvas.drawText(lastJudgement, width / 2f, hitLineY - 170f, paint)
            paint.alpha = 255
            judgementAlpha = (judgementAlpha - 12).coerceAtLeast(0)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val pointerIndex = event.actionIndex

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            val x = event.getX(pointerIndex)
            val y = event.getY(pointerIndex)

            if (y < 150f && x > width - 260f) {
                stopGame(completed = true)
                return true
            }

            val lane = (x / laneWidth).toInt().coerceIn(0, 3)
            handleLaneDown(lane)
        }

        val newPressed = BooleanArray(4)
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            for (i in 0 until event.pointerCount) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == pointerIndex) continue
                val lane = (event.getX(i) / laneWidth).toInt().coerceIn(0, 3)
                newPressed[lane] = true
            }
        }

        if (isRecordMode) {
            val currentTime = getCurrentSongTime()
            for (lane in 0 until 4) {
                if (lanePressed[lane] && !newPressed[lane] && recordPressStartTime[lane] >= 0L) {
                    val startTime = recordPressStartTime[lane]
                    val holdDuration = currentTime - startTime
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
        val currentTime = getCurrentSongTime()

        if (isRecordMode) {
            if (recordPressStartTime[lane] < 0L) {
                recordPressStartTime[lane] = currentTime
                triggerHaptic()
            }
            return
        }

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

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopGame(completed = false)
        try {
            gameThread?.join(500)
        } catch (_: Exception) {}
    }
}
