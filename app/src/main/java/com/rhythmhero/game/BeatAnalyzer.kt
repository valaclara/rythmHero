package com.rhythmhero.game

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlin.random.Random

enum class Difficulty(val label: String, val multiplier: Double, val minGapMs: Long) {
    EASY("Easy", 1.75, 420L),
    NORMAL("Normal", 1.45, 250L),
    HARD("Hard", 1.25, 160L)
}

data class NoteData(
    val timeMs: Long,
    val lane: Int, // 0, 1, 2, 3
    val durationMs: Long = 0L, // > 0 jika Long Note
    var hit: Boolean = false,
    var missed: Boolean = false,
    var isHolding: Boolean = false,
    var holdCompleted: Boolean = false
)

data class SavedSong(
    val id: String,
    val title: String,
    val uriString: String,
    val noteCount: Int,
    val createdAt: Long
)

object BeatAnalyzer {

    fun notesToJson(notes: List<NoteData>): String {
        val array = JSONArray()
        for (n in notes) {
            val obj = JSONObject()
            obj.put("t", n.timeMs)
            obj.put("l", n.lane)
            obj.put("d", n.durationMs)
            array.put(obj)
        }
        return array.toString()
    }

    fun jsonToNotes(jsonStr: String): MutableList<NoteData> {
        val list = mutableListOf<NoteData>()
        val array = JSONArray(jsonStr)
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            list.add(
                NoteData(
                    timeMs = obj.getLong("t"),
                    lane = obj.getInt("l"),
                    durationMs = obj.optLong("d", 0L)
                )
            )
        }
        return list.sortedBy { it.timeMs }.toMutableList()
    }

    // Simpan lagu beserta beatmap-nya ke penyimpanan lokal aplikasi
    fun saveSongWithBeatmap(
        context: Context,
        title: String,
        uri: Uri,
        notes: List<NoteData>
    ) {
        val songId = uri.toString().hashCode().toString()
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)

        // Simpan JSON beatmap
        prefs.edit().putString("notes_$songId", notesToJson(notes)).apply()

        // Update daftar metadata lagu
        val listJson = prefs.getString("song_list", "[]") ?: "[]"
        val array = JSONArray(listJson)
        val newArray = JSONArray()

        // Hapus entri lama jika ID sama agar tidak duplikat
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            if (item.getString("id") != songId) {
                newArray.put(item)
            }
        }

        val newEntry = JSONObject().apply {
            put("id", songId)
            put("title", title)
            put("uri", uri.toString())
            put("count", notes.size)
            put("created", System.currentTimeMillis())
        }
        newArray.put(newEntry)

        prefs.edit().putString("song_list", newArray.toString()).apply()
    }

    fun getSavedSongs(context: Context): List<SavedSong> {
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)
        val listJson = prefs.getString("song_list", "[]") ?: "[]"
        val array = JSONArray(listJson)
        val result = mutableListOf<SavedSong>()

        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            result.add(
                SavedSong(
                    id = obj.getString("id"),
                    title = obj.getString("title"),
                    uriString = obj.getString("uri"),
                    noteCount = obj.getInt("count"),
                    createdAt = obj.optLong("created", 0L)
                )
            )
        }
        return result.sortedByDescending { it.createdAt }
    }

    fun getBeatmapJsonById(context: Context, songId: String): String? {
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)
        return prefs.getString("notes_$songId", null)
    }

    fun deleteSavedSong(context: Context, songId: String) {
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)
        val listJson = prefs.getString("song_list", "[]") ?: "[]"
        val array = JSONArray(listJson)
        val newArray = JSONArray()

        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            if (item.getString("id") != songId) {
                newArray.put(item)
            }
        }
        prefs.edit()
            .remove("notes_$songId")
            .putString("song_list", newArray.toString())
            .apply()
    }

    // Auto-Beat Generator dengan dukungan tingkat kesulitan & deteksi sustain (Long Notes)
    fun generateAutoBeats(
        context: Context,
        audioUri: Uri,
        difficulty: Difficulty
    ): MutableList<NoteData> {
        val notes = mutableListOf<NoteData>()
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, audioUri, null)
            var audioTrackIndex = -1
            var format: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = trackFormat
                    break
                }
            }

            if (audioTrackIndex == -1 || format == null) return notes

            extractor.selectTrack(audioTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var isEOS = false
            val windowEnergies = mutableListOf<Pair<Long, Double>>()

            var currentWindowSum = 0.0
            var currentWindowSamples = 0
            val samplesPerWindow = (sampleRate * channelCount * 0.04).toInt()
            var totalSamplesProcessed = 0L

            while (!isEOS) {
                val inputIndex = codec.dequeueInputBuffer(5000)
                if (inputIndex >= 0) {
                    val inputBuffer = codec.getInputBuffer(inputIndex)!!
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        isEOS = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }

                var outputIndex = codec.dequeueOutputBuffer(bufferInfo, 5000)
                while (outputIndex >= 0) {
                    val outputBuffer = codec.getOutputBuffer(outputIndex)!!
                    outputBuffer.order(ByteOrder.LITTLE_ENDIAN)
                    val shortBuffer = outputBuffer.asShortBuffer()

                    while (shortBuffer.hasRemaining()) {
                        val sample = shortBuffer.get().toDouble() / 32768.0
                        currentWindowSum += sample * sample
                        currentWindowSamples++
                        totalSamplesProcessed++

                        if (currentWindowSamples >= samplesPerWindow) {
                            val rms = sqrt(currentWindowSum / currentWindowSamples)
                            val timeMs = (totalSamplesProcessed * 1000L) / (sampleRate * channelCount)
                            windowEnergies.add(Pair(timeMs, rms))
                            currentWindowSum = 0.0
                            currentWindowSamples = 0
                        }
                    }

                    codec.releaseOutputBuffer(outputIndex, false)
                    outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
                }
            }

            codec.stop()
            codec.release()
            extractor.release()

            var lastNoteEndTime = -1000L
            var lastLane = -1
            val historySize = 25

            for (i in historySize until windowEnergies.size) {
                val (timeMs, energy) = windowEnergies[i]
                if (timeMs < 1500L) continue

                var localSum = 0.0
                for (j in (i - historySize) until i) {
                    localSum += windowEnergies[j].second
                }
                val localAvg = localSum / historySize

                if (energy > localAvg * difficulty.multiplier &&
                    energy > 0.05 &&
                    (timeMs - lastNoteEndTime) >= difficulty.minGapMs
                ) {
                    var lane = Random.nextInt(4)
                    if (lane == lastLane) lane = (lane + 1) % 4

                    // Cek apakah energi bertahan tinggi (sustain) untuk dijadikan Long Note
                    var sustainWindows = 0
                    var k = i + 1
                    while (k < windowEnergies.size && sustainWindows < 25) {
                        if (windowEnergies[k].second > localAvg * 1.1) {
                            sustainWindows++
                            k++
                        } else {
                            break
                        }
                    }

                    val durationMs = if (sustainWindows >= 8) (sustainWindows * 40L) else 0L
                    notes.add(NoteData(timeMs, lane, durationMs))

                    lastNoteEndTime = timeMs + durationMs
                    lastLane = lane
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes
    }
}
