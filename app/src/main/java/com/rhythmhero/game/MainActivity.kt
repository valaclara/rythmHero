package com.rhythmhero.game

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private var selectedAudioUri: Uri? = null
    private var selectedSongName: String = "Belum ada lagu dipilih"
    private var pendingAction: String = "" // "AUTO", "RECORD", "PLAY_SAVED"
    private var audioOffsetMs: Long = 0L
    private var isInGame = false

    private lateinit var tvSongStatus: TextView
    private lateinit var tvOffsetValue: TextView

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

            selectedAudioUri = uri
            selectedSongName = uri.lastPathSegment?.substringAfterLast("/") ?: "Lagu Custom.mp3"
            tvSongStatus.text = "Lagu aktif: $selectedSongName"

            when (pendingAction) {
                "AUTO" -> startAutoBeatMode(uri)
                "RECORD" -> startRecordMode(uri)
                "PLAY_SAVED" -> startSavedBeatMode(uri)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("rhythm_prefs", Context.MODE_PRIVATE)
        audioOffsetMs = prefs.getLong("offset_ms", 0L)
        showMainMenu()
    }

    private fun showMainMenu() {
        isInGame = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
            setPadding(56, 80, 56, 56)
        }

        val title = TextView(this).apply {
            text = "RHYTHM HERO"
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E676"))
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "Custom MP3 & Beat Recorder"
            textSize = 15f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 48)
        }

        tvSongStatus = TextView(this).apply {
            text = "Lagu aktif: $selectedSongName"
            textSize = 14f
            setTextColor(Color.parseColor("#FFD740"))
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#181C26"))
        }

        val btnAutoBeat = createMenuButton("1. MAIN INSTAN (AUTO-BEAT BASS)", "#00B0FF") {
            pickAudioAndRun("AUTO")
        }

        val btnRecordBeat = createMenuButton("2. REKAM BEAT SENDIRI (AKURAT)", "#FF1744") {
            pickAudioAndRun("RECORD")
        }

        val btnPlaySaved = createMenuButton("3. MAINKAN BEAT REKAMAN", "#00E676") {
            pickAudioAndRun("PLAY_SAVED")
        }

        // Pengaturan Kalibrasi Offset
        tvOffsetValue = TextView(this).apply {
            text = "Kalibrasi Audio Offset: ${audioOffsetMs} ms"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 48, 0, 12)
        }

        val seekOffset = SeekBar(this).apply {
            max = 400 // -200ms sampai +200ms
            progress = (audioOffsetMs + 200).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    audioOffsetMs = (progress - 200).toLong()
                    tvOffsetValue.text = "Kalibrasi Audio Offset: ${audioOffsetMs} ms"
                    getSharedPreferences("rhythm_prefs", Context.MODE_PRIVATE)
                        .edit().putLong("offset_ms", audioOffsetMs).apply()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val hintText = TextView(this).apply {
            text = "Tips: Geser (+) jika not terasa telat dari musik,\ngeser (-) jika not muncul terlalu cepat."
            textSize = 12f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(tvSongStatus)
        root.addView(createSpacer(32))
        root.addView(btnAutoBeat)
        root.addView(createSpacer(20))
        root.addView(btnRecordBeat)
        root.addView(createSpacer(20))
        root.addView(btnPlaySaved)
        root.addView(tvOffsetValue)
        root.addView(seekOffset)
        root.addView(hintText)

        setContentView(root)
    }

    private fun createMenuButton(label: String, hexColor: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0D0F14"))
            setBackgroundColor(Color.parseColor(hexColor))
            setPadding(32, 36, 32, 36)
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

    private fun startAutoBeatMode(uri: Uri) {
        val loadingDialog = AlertDialog.Builder(this)
            .setTitle("Menganalisis Beat Lagu...")
            .setMessage("Membaca gelombang bass & hentakan lagu, tunggu sebentar...")
            .setCancelable(false)
            .show()

        thread {
            val generatedNotes = BeatAnalyzer.generateAutoBeats(this, uri)
            runOnUiThread {
                loadingDialog.dismiss()
                if (generatedNotes.isEmpty()) {
                    Toast.makeText(this, "Gagal membaca beat lagu ini.", Toast.LENGTH_LONG).show()
                } else {
                    launchGameView(uri, isRecordMode = false, notes = generatedNotes)
                }
            }
        }
    }

    private fun startRecordMode(uri: Uri) {
        Toast.makeText(this, "Ketuk layar sesuai irama lagu!", Toast.LENGTH_SHORT).show()
        launchGameView(uri, isRecordMode = true, notes = mutableListOf())
    }

    private fun startSavedBeatMode(uri: Uri) {
        val key = "beatmap_${uri.toString().hashCode()}"
        val savedJson = getSharedPreferences("rhythm_beatmaps", Context.MODE_PRIVATE)
            .getString(key, null)

        if (savedJson == null) {
            Toast.makeText(
                this,
                "Belum ada rekaman beat untuk lagu ini. Pilih menu nomor 2 dulu!",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val notes = BeatAnalyzer.jsonToNotes(savedJson)
        launchGameView(uri, isRecordMode = false, notes = notes)
    }

    private fun launchGameView(uri: Uri, isRecordMode: Boolean, notes: MutableList<NoteData>) {
        isInGame = true
        val gameView = GameView(
            context = this,
            audioUri = uri,
            isRecordMode = isRecordMode,
            initialNotes = notes,
            audioOffsetMs = audioOffsetMs
        ) { score, maxCombo, recordedNotes ->
            if (isRecordMode && recordedNotes != null) {
                val key = "beatmap_${uri.toString().hashCode()}"
                val json = BeatAnalyzer.notesToJson(recordedNotes)
                getSharedPreferences("rhythm_beatmaps", Context.MODE_PRIVATE)
                    .edit().putString(key, json).apply()

                AlertDialog.Builder(this)
                    .setTitle("Beat Berhasil Disimpan!")
                    .setMessage("Terekam ${recordedNotes.size} ketukan not.\nSekarang kamu bisa memainkannya di menu nomor 3!")
                    .setPositiveButton("Mainkan Sekarang") { _, _ ->
                        launchGameView(uri, isRecordMode = false, notes = recordedNotes.toMutableList())
                    }
                    .setNegativeButton("Ke Menu") { _, _ -> showMainMenu() }
                    .setCancelable(false)
                    .show()
            } else {
                AlertDialog.Builder(this)
                    .setTitle("Lagu Selesai!")
                    .setMessage("Skor Akhir: $score\nMax Combo: ${maxCombo}x")
                    .setPositiveButton("Main Lagi") { _, _ ->
                        // Reset status not
                        notes.forEach { it.hit = false; it.missed = false }
                        launchGameView(uri, isRecordMode = false, notes = notes)
                    }
                    .setNegativeButton("Menu Utama") { _, _ -> showMainMenu() }
                    .setCancelable(false)
                    .show()
            }
        }
        setContentView(gameView)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isInGame) {
            showMainMenu()
        } else {
            super.onBackPressed()
        }
    }
}
