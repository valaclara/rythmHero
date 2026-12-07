package com.rhythmhero.game

import android.content.Context
import android.graphics.*
import android.media.MediaPlayer
import android.net.Uri
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlin.math.abs

class GameView(
    context: Context,
    private val audioUri: Uri,
    private val isRecordMode: Boolean,
    private val initialNotes: MutableList<NoteData>,
    private val audioOffsetMs: Long,
    private val onGameFinished: (score: Int, maxCombo: Int, recordedNotes: List<NoteData>?) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback, Runnable {

    private var gameThread: Thread? = null
    @Volatile private var isRunning = false
    private var mediaPlayer: MediaPlayer? = null

    private val laneColors = intArrayOf(
        Color.parseColor("#00E676"), // Hijau Neon
        Color.parseColor("#FF1744"), // Merah Neon
        Color.parseColor("#FFEA00"), // Kuning Neon
        Color.parseColor("#00B0FF")  // Biru Neon
    )

    private val lanePressed = BooleanArray(4)
    private val recordedNotes = mutableListOf<NoteData>()
    private val notes = initialNotes

    // Pengaturan timing & kecepatan
    private val noteTravelTimeMs = 1300L // Waktu not jatuh dari atas ke garis pukul
    private val perfectWindowMs = 75L
    private val goodWindowMs = 150L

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
            val canvas = holder.lockCanvas()
            if (canvas != null) {
                try {
                    update()
                    drawGame(canvas)
                } finally {
                    holder.unlockCanvasAndPost(canvas)
                }
            }
        }
    }

    private fun getCurrentSongTime(): Long {
        val rawPos = try {
            mediaPlayer?.currentPosition?.toLong() ?: 0L
        } catch (e: Exception) {
            0L
        }
        return rawPos + audioOffsetMs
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
        }
    }

    private fun drawGame(canvas: Canvas) {
        // Background gelap elegan
        canvas.drawColor(Color.parseColor("#0D0F14"))

        // Gambar 4 jalur & efek tekan
        for (i in 0 until 4) {
            val left = i * laneWidth
            val right = left + laneWidth

            if (lanePressed[i]) {
                paint.color = laneColors[i]
                paint.alpha = 55
                canvas.drawRect(left, 0f, right, height.toFloat(), paint)
                paint.alpha = 255
            }

            // Garis pemisah jalur
            paint.color = Color.parseColor("#222632")
            paint.strokeWidth = 3f
            canvas.drawLine(right, 0f, right, height.toFloat(), paint)

            // Tombol target di garis hitLineY
            val cx = left + laneWidth / 2f
            val radius = laneWidth * 0.36f
            paint.style = if (lanePressed[i]) Paint.Style.FILL else Paint.Style.STROKE
            paint.strokeWidth = 8f
            paint.color = laneColors[i]
            canvas.drawCircle(cx, hitLineY, radius, paint)
            paint.style = Paint.Style.FILL
        }

        // Garis horizontal zona pukul
        paint.color = Color.WHITE
        paint.alpha = 80
        paint.strokeWidth = 4f
        canvas.drawLine(0f, hitLineY, width.toFloat(), hitLineY, paint)
        paint.alpha = 255

        val currentTime = getCurrentSongTime()

        if (!isRecordMode) {
            // Gambar not yang jatuh
            for (note in notes) {
                if (note.hit || note.missed) continue
                val timeDiff = note.timeMs - currentTime
                if (timeDiff <= noteTravelTimeMs && timeDiff >= -goodWindowMs) {
                    val progress = 1f - (timeDiff.toFloat() / noteTravelTimeMs.toFloat())
                    val noteY = progress * hitLineY
                    val cx = (note.lane * laneWidth) + (laneWidth / 2f)
                    val radius = laneWidth * 0.34f

                    paint.color = laneColors[note.lane]
                    canvas.drawCircle(cx, noteY, radius, paint)

                    // Inti putih di tengah not biar kontras
                    paint.color = Color.WHITE
                    canvas.drawCircle(cx, noteY, radius * 0.45f, paint)
                }
            }
        } else {
            // Visualisasi not yang baru saja direkam di mode Rekam Beat
            for (rec in recordedNotes) {
                val elapsed = currentTime - rec.timeMs
                if (elapsed in 0..600) {
                    val noteY = hitLineY - (elapsed * 0.6f)
                    val cx = (rec.lane * laneWidth) + (laneWidth / 2f)
                    paint.color = laneColors[rec.lane]
                    paint.alpha = (255 * (1f - elapsed / 600f)).toInt().coerceIn(0, 255)
                    canvas.drawCircle(cx, noteY, laneWidth * 0.3f, paint)
                    paint.alpha = 255
                }
            }
        }

        // HUD Atas (Skor, Combo, atau Status Rekam)
        paint.textAlign = Paint.Align.LEFT
        paint.color = Color.WHITE
        paint.textSize = 48f
        paint.typeface = Typeface.DEFAULT_BOLD

        if (isRecordMode) {
            paint.color = Color.parseColor("#FF5252")
            canvas.drawText("● REC BEAT (${recordedNotes.size} Not)", 40f, 90f, paint)
            paint.color = Color.LTGRAY
            paint.textSize = 34f
            canvas.drawText("Ketuk 4 tombol di bawah sesuai irama lagu!", 40f, 140f, paint)
        } else {
            canvas.drawText("SCORE: $score", 40f, 90f, paint)
            if (combo > 1) {
                paint.color = Color.parseColor("#FFD740")
                paint.textSize = 40f
                canvas.drawText("${combo}x COMBO", 40f, 145f, paint)
            }
        }

        // Tombol STOP / SELESAI di pojok kanan atas
        paint.textAlign = Paint.Align.RIGHT
        paint.color = Color.parseColor("#FF8A80")
        paint.textSize = 38f
        canvas.drawText("[ SELESAI ]", width - 40f, 90f, paint)

        // Teks Judgement di tengah layar
        if (judgementAlpha > 0 && !isRecordMode) {
            paint.textAlign = Paint.Align.CENTER
            paint.color = lastJudgementColor
            paint.alpha = judgementAlpha
            paint.textSize = 64f
            canvas.drawText(lastJudgement, width / 2f, hitLineY - 180f, paint)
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

            // Cek tombol [ SELESAI ] di pojok kanan atas
            if (y < 150f && x > width - 260f) {
                stopGame(completed = true)
                return true
            }

            val lane = (x / laneWidth).toInt().coerceIn(0, 3)
            handleLaneTap(lane)
        }

        // Update status visual tombol yang sedang ditekan (multi-touch)
        lanePressed.fill(false)
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) {
            for (i in 0 until event.pointerCount) {
                if (action == MotionEvent.ACTION_POINTER_UP && i == pointerIndex) continue
                val lane = (event.getX(i) / laneWidth).toInt().coerceIn(0, 3)
                lanePressed[lane] = true
            }
        }
        return true
    }

    private fun handleLaneTap(lane: Int) {
        val currentTime = getCurrentSongTime()

        if (isRecordMode) {
            recordedNotes.add(NoteData(currentTime, lane))
            return
        }

        // Cari not terdekat yang belum kena di jalur tersebut
        val targetNote = notes.firstOrNull {
            !it.hit && !it.missed && it.lane == lane && abs(it.timeMs - currentTime) <= goodWindowMs
        }

        if (targetNote != null) {
            targetNote.hit = true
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
        isRunning = false
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null

        if (completed) {
            post {
                onGameFinished(
                    score,
                    maxCombo,
                    if (isRecordMode) recordedNotes.toList() else null
                )
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        stopGame(completed = false)
    }
}
