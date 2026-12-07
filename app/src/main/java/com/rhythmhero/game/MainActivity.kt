package com.rhythmhero.game

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private var pendingAction: String = "" // "AUTO" atau "RECORD"
    private var selectedDifficulty = Difficulty.NORMAL
    private var selectedScanMode = ScanMode.RHYTHM
    private var audioOffsetMs: Long = 0L
    private var noteSpeedMultiplier: Float = 1.2f
    private var isInGame = false
    private var activeGameView: GameView? = null

    private val audioPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.data ?: return@registerForActivityResult
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}

            val songTitle = getFileNameFromUri(uri)

            when (pendingAction) {
                "AUTO" -> startAutoBeatMode(uri, songTitle)
                "RECORD" -> startRecordMode(uri, songTitle)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("rhythm_prefs", Context.MODE_PRIVATE)
        audioOffsetMs = prefs.getLong("offset_ms", 0L)
        noteSpeedMultiplier = prefs.getFloat("note_speed", 1.2f)
        showMainMenu()
    }

    override fun onPause() {
        super.onPause()
        if (isInGame) {
            activeGameView?.pauseGame()
        }
    }

    private fun getFileNameFromUri(uri: Uri): String {
        var name: String? = null
        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = cursor.getString(idx)
                }
            }
        }
        return (name ?: uri.lastPathSegment?.substringAfterLast("/") ?: "Lagu Custom")
            .substringBeforeLast(".")
    }

    private fun showMainMenu() {
        isInGame = false
        activeGameView = null

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }

        val outerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(64, 40, 64, 48)
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val contentWidth = (screenWidth * 0.72f).toInt().coerceAtLeast(600)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(contentWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val title = TextView(this).apply {
            text = "RHYTHM HERO"
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E676"))
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "v1.3 • Dual Auto-Beat & Auto Star Power 2x"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 28)
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val btnRecordBeat = createButton("+ REKAM BEAT BARU", "#FF1744", "#FFFFFF") {
            pickAudioAndRun("RECORD")
        }.apply {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(0, 0, 12, 0)
            layoutParams = lp
        }

        val btnAutoBeat = createButton("+ AUTO-BEAT (PILIH MODE)", "#00B0FF", "#0D0F14") {
            showScanModeDialog()
        }.apply {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(12, 0, 0, 0)
            layoutParams = lp
        }

        actionRow.addView(btnRecordBeat)
        actionRow.addView(btnAutoBeat)

        root.addView(title)
        root.addView(subtitle)
        root.addView(actionRow)

        val settingsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#161A24"))
            setPadding(28, 22, 28, 22)
        }

        val tvSpeed = TextView(this).apply {
            text = "Kecepatan Not (Note Speed): ${String.format("%.1f", noteSpeedMultiplier)}x"
            textSize = 14f
            setTextColor(Color.WHITE)
        }

        val seekSpeed = SeekBar(this).apply {
            max = 15
            progress = ((noteSpeedMultiplier - 1.0f) * 10).toInt().coerceIn(0, 15)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    noteSpeedMultiplier = 1.0f + (p / 10f)
                    tvSpeed.text = "Kecepatan Not (Note Speed): ${String.format("%.1f", noteSpeedMultiplier)}x"
                    getSharedPreferences("rhythm_prefs", Context.MODE_PRIVATE)
                        .edit().putFloat("note_speed", noteSpeedMultiplier).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val tvOffset = TextView(this).apply {
            text = "Audio Offset: ${audioOffsetMs} ms"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 0)
        }

        val seekOffset = SeekBar(this).apply {
            max = 400
            progress = (audioOffsetMs + 200).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    audioOffsetMs = (p - 200).toLong()
                    tvOffset.text = "Audio Offset: ${audioOffsetMs} ms"
                    getSharedPreferences("rhythm_prefs", Context.MODE_PRIVATE)
                        .edit().putLong("offset_ms", audioOffsetMs).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        settingsBox.addView(tvSpeed)
        settingsBox.addView(seekSpeed)
        settingsBox.addView(tvOffset)
        settingsBox.addView(seekOffset)

        root.addView(createSpacer(22))
        root.addView(settingsBox)

        val libraryHeader = TextView(this).apply {
            text = "DAFTAR LAGU TERSIMPAN"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFD740"))
            setPadding(0, 32, 0, 12)
        }
        root.addView(libraryHeader)

        val savedSongs = BeatAnalyzer.getSavedSongs(this)
        if (savedSongs.isEmpty()) {
            val emptyLabel = TextView(this).apply {
                text = "Belum ada lagu tersimpan.\nRekam beat atau buat Auto-Beat untuk menyimpannya di sini otomatis."
                textSize = 13f
                setTextColor(Color.GRAY)
                setPadding(24, 28, 24, 28)
                setBackgroundColor(Color.parseColor("#161A24"))
            }
            root.addView(emptyLabel)
        } else {
            for (song in savedSongs) {
                root.addView(createSongCard(song))
                root.addView(createSpacer(12))
            }
        }

        outerContainer.addView(root)
        scroll.addView(outerContainer)
        setContentView(scroll)
    }

    private fun createSongCard(song: SavedSong): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#181D28"))
            setPadding(24, 20, 24, 20)
        }

        val tvTitle = TextView(this).apply {
            text = song.title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }

        val tvInfo = TextView(this).apply {
            text = "${song.noteCount} Not tersimpan • Tap MAIN untuk langsung mulai"
            textSize = 12f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 4, 0, 14)
        }

        val rowButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val btnPlay = Button(this).apply {
            text = "▶ MAIN"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0D0F14"))
            setBackgroundColor(Color.parseColor("#00E676"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f)
            setOnClickListener { playSavedSong(song) }
        }

        val btnShare = Button(this).apply {
            text = "EXPORT JSON"
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2A3244"))
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
            lp.setMargins(12, 0, 12, 0)
            layoutParams = lp
            setOnClickListener { shareBeatmapJson(song) }
        }

        val btnDelete = Button(this).apply {
            text = "HAPUS"
            textSize = 12f
            setTextColor(Color.parseColor("#FF8A80"))
            setBackgroundColor(Color.parseColor("#2A1D24"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Hapus Lagu?")
                    .setMessage("Hapus '${song.title}' dari daftar tersimpan?")
                    .setPositiveButton("Hapus") { _, _ ->
                        BeatAnalyzer.deleteSavedSong(this@MainActivity, song.id)
                        showMainMenu()
                    }
                    .setNegativeButton("Batal", null)
                    .show()
            }
        }

        rowButtons.addView(btnPlay)
        rowButtons.addView(btnShare)
        rowButtons.addView(btnDelete)

        card.addView(tvTitle)
        card.addView(tvInfo)
        card.addView(rowButtons)
        return card
    }

    private fun showScanModeDialog() {
        val modes = arrayOf(
            "Mode Ketukan (Drum & Bass)\nCocok untuk Pop, EDM, Hip-Hop & beat cepat",
            "Mode Melodi (Gitar & Lead)\nMengikuti naik-turun nada gitar & melodi utama"
        )
        AlertDialog.Builder(this)
            .setTitle("Pilih Jenis Scan Auto-Beat")
            .setItems(modes) { _, which ->
                selectedScanMode = if (which == 1) ScanMode.MELODY else ScanMode.RHYTHM
                showDifficultyDialog()
            }
            .show()
    }

    private fun showDifficultyDialog() {
        val items = arrayOf(
            "Easy (Santai, cocok untuk pemula)",
            "Normal (Seimbang & responsif)",
            "Hard (Padat & cepat)"
        )
        AlertDialog.Builder(this)
            .setTitle("Tingkat Kesulitan (${selectedScanMode.shortTag})")
            .setItems(items) { _, which ->
                selectedDifficulty = when (which) {
                    0 -> Difficulty.EASY
                    2 -> Difficulty.HARD
                    else -> Difficulty.NORMAL
                }
                pickAudioAndRun("AUTO")
            }
            .show()
    }

    private fun playSavedSong(song: SavedSong) {
        val json = BeatAnalyzer.getBeatmapJsonById(this, song.id)
        if (json == null) {
            Toast.makeText(this, "Data beatmap tidak ditemukan.", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.parse(song.uriString)
        val notes = BeatAnalyzer.jsonToNotes(json)
        launchGameView(uri, song.title, isRecordMode = false, notes = notes)
    }

    private fun shareBeatmapJson(song: SavedSong) {
        val json = BeatAnalyzer.getBeatmapJsonById(this, song.id) ?: return
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Beatmap Rhythm Hero - ${song.title}")
            putExtra(Intent.EXTRA_TEXT, json)
        }
        startActivity(Intent.createChooser(sendIntent, "Bagikan Beatmap JSON"))
    }

    private fun createButton(label: String, bgHex: String, textHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(textHex))
            setBackgroundColor(Color.parseColor(bgHex))
            setPadding(24, 28, 24, 28)
            setOnClickListener { onClick() }
        }
    }

    private fun createSpacer(heightPx: Int): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                heightPx
            )
        }
    }

    private fun pickAudioAndRun(action: String) {
        pendingAction = action
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        audioPickerLauncher.launch(intent)
    }

    private fun startAutoBeatMode(uri: Uri, songTitle: String) {
        val modeDesc = if (selectedScanMode == ScanMode.MELODY) {
            "Melacak frekuensi nada gitar & melodi..."
        } else {
            "Mendeteksi ketukan bass, snare & BPM..."
        }

        val loadingDialog = AlertDialog.Builder(this)
            .setTitle("Scan ${selectedScanMode.shortTag} (${selectedDifficulty.label})...")
            .setMessage(modeDesc)
            .setCancelable(false)
            .show()

        thread {
            val generatedNotes = BeatAnalyzer.generateAutoBeats(
                this,
                uri,
                selectedDifficulty,
                selectedScanMode
            )
            runOnUiThread {
                loadingDialog.dismiss()
                if (generatedNotes.isEmpty()) {
                    Toast.makeText(this, "Gagal membaca nada/beat lagu ini.", Toast.LENGTH_LONG).show()
                } else {
                    val savedTitle = "$songTitle [${selectedScanMode.shortTag} - ${selectedDifficulty.label}]"
                    BeatAnalyzer.saveSongWithBeatmap(this, savedTitle, uri, generatedNotes)
                    launchGameView(uri, savedTitle, isRecordMode = false, notes = generatedNotes)
                }
            }
        }
    }

    private fun startRecordMode(uri: Uri, songTitle: String) {
        Toast.makeText(this, "Bersiap 3 detik sebelum musik mulai!", Toast.LENGTH_SHORT).show()
        launchGameView(uri, songTitle, isRecordMode = true, notes = mutableListOf())
    }

    private fun showPauseDialog(
        gameView: GameView,
        uri: Uri,
        songTitle: String,
        isRecordMode: Boolean,
        notes: MutableList<NoteData>
    ) {
        AlertDialog.Builder(this)
            .setTitle("GAME PAUSED")
            .setMessage(songTitle)
            .setPositiveButton("RESUME") { _, _ ->
                gameView.resumeGame()
            }
            .setNeutralButton("RESTART") { _, _ ->
                gameView.stopGame(completed = false)
                if (isRecordMode) {
                    launchGameView(uri, songTitle, isRecordMode = true, notes = mutableListOf())
                } else {
                    notes.forEach {
                        it.hit = false
                        it.missed = false
                        it.isHolding = false
                        it.holdCompleted = false
                    }
                    launchGameView(uri, songTitle, isRecordMode = false, notes = notes)
                }
            }
            .setNegativeButton("QUIT") { _, _ ->
                gameView.stopGame(completed = false)
                showMainMenu()
            }
            .setCancelable(false)
            .show()
    }

    private fun launchGameView(
        uri: Uri,
        songTitle: String,
        isRecordMode: Boolean,
        notes: MutableList<NoteData>
    ) {
        isInGame = true
        lateinit var gameView: GameView
        gameView = GameView(
            context = this,
            audioUri = uri,
            isRecordMode = isRecordMode,
            initialNotes = notes,
            audioOffsetMs = audioOffsetMs,
            noteSpeedMultiplier = noteSpeedMultiplier,
            onPauseRequested = {
                showPauseDialog(gameView, uri, songTitle, isRecordMode, notes)
            },
            onGameFinished = { score, maxCombo, recordedNotes ->
                isInGame = false
                activeGameView = null
                if (isRecordMode && recordedNotes != null) {
                    BeatAnalyzer.saveSongWithBeatmap(this, songTitle, uri, recordedNotes)

                    AlertDialog.Builder(this)
                        .setTitle("Tersimpan Otomatis!")
                        .setMessage("Lagu '$songTitle' (${recordedNotes.size} not) sudah masuk ke Daftar Lagu di Menu Utama.")
                        .setPositiveButton("Mainkan Sekarang") { _, _ ->
                            launchGameView(uri, songTitle, isRecordMode = false, notes = recordedNotes.toMutableList())
                        }
                        .setNegativeButton("Ke Menu Utama") { _, _ -> showMainMenu() }
                        .setCancelable(false)
                        .show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Lagu Selesai!")
                        .setMessage("$songTitle\n\nSkor Akhir: $score\nMax Combo: ${maxCombo}x")
                        .setPositiveButton("Main Lagi") { _, _ ->
                            notes.forEach {
                                it.hit = false
                                it.missed = false
                                it.isHolding = false
                                it.holdCompleted = false
                            }
                            launchGameView(uri, songTitle, isRecordMode = false, notes = notes)
                        }
                        .setNegativeButton("Menu Utama") { _, _ -> showMainMenu() }
                        .setCancelable(false)
                        .show()
                }
            }
        )
        activeGameView = gameView
        setContentView(gameView)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isInGame) {
            activeGameView?.pauseGame()
        } else {
            super.onBackPressed()
        }
    }
}
