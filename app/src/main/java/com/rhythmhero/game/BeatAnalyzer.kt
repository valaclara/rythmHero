package com.rhythmhero.game

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sqrt

enum class Difficulty(
    val label: String,
    val onsetSensitivity: Double,
    val minGapMs: Long,
    val allowChords: Boolean
) {
    EASY("Easy", 1.85, 380L, false),
    NORMAL("Normal", 1.45, 220L, true),
    HARD("Hard", 1.18, 140L, true)
}

data class NoteData(
    val timeMs: Long,
    val lane: Int, // 0 = Hijau (Bass), 1 = Merah (Low-Mid), 2 = Kuning (Mid/Snare), 3 = Biru (High/Treble)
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

private data class BandFrame(
    val timeMs: Long,
    val lowEnergy: Double,
    val midEnergy: Double,
    val highEnergy: Double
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
                    lane = obj.getInt("l").coerceIn(0, 3),
                    durationMs = obj.optLong("d", 0L)
                )
            )
        }
        return list.sortedWith(compareBy({ it.timeMs }, { it.lane })).toMutableList()
    }

    fun saveSongWithBeatmap(
        context: Context,
        title: String,
        uri: Uri,
        notes: List<NoteData>
    ) {
        val songId = uri.toString().hashCode().toString()
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)

        prefs.edit().putString("notes_$songId", notesToJson(notes)).apply()

        val listJson = prefs.getString("song_list", "[]") ?: "[]"
        val array = JSONArray(listJson)
        val newArray = JSONArray()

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

    /**
     * Mesin Auto-Beat v2:
     * 1. Pemisahan 3-Band Frekuensi (Bass <150Hz, Mid 150-2500Hz, Treble >2500Hz)
     * 2. Onset Detection (Spectral Flux / lonjakan mendadak antar frame 20ms)
     * 3. Estimasi BPM otomatis & Beat Grid Quantization
     * 4. Pemetaan jalur berdasarkan karakter nada + Chord Notes pada hentakan besar
     */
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
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var isEOS = false
            val frames = mutableListOf<BandFrame>()

            // Koefisien filter 1-pole IIR untuk pemisahan Bass (<150Hz) & Treble (>2500Hz)
            val dt = 1.0 / sampleRate.toDouble()
            val rcLow = 1.0 / (2.0 * PI * 150.0)
            val alphaLow = dt / (rcLow + dt)

            val rcHigh = 1.0 / (2.0 * PI * 2500.0)
            val alphaHigh = rcHigh / (rcHigh + dt)

            var prevLow = 0.0
            var prevHigh = 0.0
            var prevMono = 0.0

            var sumLowSq = 0.0
            var sumMidSq = 0.0
            var sumHighSq = 0.0
            var monoSampleCount = 0
            var totalMonoSamples = 0L

            // Jendela analisis 20ms untuk deteksi serangan ketukan (onset) yang tajam
            val frameDurationMs = 20L
            val samplesPerFrame = (sampleRate * 0.02).toInt().coerceAtLeast(1)

            var channelAcc = 0.0
            var channelIdx = 0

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
                        val s = shortBuffer.get().toDouble() / 32768.0
                        channelAcc += s
                        channelIdx++

                        if (channelIdx >= channelCount) {
                            val mono = channelAcc / channelCount
                            channelAcc = 0.0
                            channelIdx = 0

                            // Filter Bass, Treble, dan Mid
                            val low = prevLow + alphaLow * (mono - prevLow)
                            prevLow = low

                            val high = alphaHigh * (prevHigh + mono - prevMono)
                            prevHigh = high
                            prevMono = mono

                            val mid = mono - low - high

                            sumLowSq += low * low
                            sumMidSq += mid * mid
                            sumHighSq += high * high

                            monoSampleCount++
                            totalMonoSamples++

                            if (monoSampleCount >= samplesPerFrame) {
                                val timeMs = (totalMonoSamples * 1000L) / sampleRate
                                frames.add(
                                    BandFrame(
                                        timeMs = timeMs,
                                        lowEnergy = sqrt(sumLowSq / monoSampleCount),
                                        midEnergy = sqrt(sumMidSq / monoSampleCount),
                                        highEnergy = sqrt(sumHighSq / monoSampleCount)
                                    )
                                )
                                sumLowSq = 0.0
                                sumMidSq = 0.0
                                sumHighSq = 0.0
                                monoSampleCount = 0
                            }
                        }
                    }

                    codec.releaseOutputBuffer(outputIndex, false)
                    outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
                }
            }

            codec.stop()
            codec.release()
            extractor.release()

            if (frames.size < 60) return notes

            // Hitung Onset (lonjakan energi positif antar frame berurutan)
            val n = frames.size
            val lowOnset = DoubleArray(n)
            val midOnset = DoubleArray(n)
            val highOnset = DoubleArray(n)
            val combinedOnset = DoubleArray(n)

            for (i in 1 until n) {
                lowOnset[i] = max(0.0, frames[i].lowEnergy - frames[i - 1].lowEnergy)
                midOnset[i] = max(0.0, frames[i].midEnergy - frames[i - 1].midEnergy)
                highOnset[i] = max(0.0, frames[i].highEnergy - frames[i - 1].highEnergy)
                combinedOnset[i] = (lowOnset[i] * 1.6) + (midOnset[i] * 1.2) + (highOnset[i] * 0.8)
            }

            // Estimasi BPM lagu (rentang 75 - 175 BPM) menggunakan autokorelasi
            val minLag = (60.0 / (175.0 * 0.02)).toInt().coerceAtLeast(15) // ~17 frame
            val maxLag = (60.0 / (75.0 * 0.02)).toInt().coerceAtMost(45)  // ~40 frame
            var bestLag = 25 // default ~120 BPM
            var bestCorr = -1.0

            val analysisStart = (n / 6).coerceAtMost(n - maxLag - 1).coerceAtLeast(1)
            val analysisEnd = (n - maxLag - 1).coerceAtMost(analysisStart + 3000)

            if (analysisEnd > analysisStart + 50) {
                for (lag in minLag..maxLag) {
                    var corr = 0.0
                    for (i in analysisStart until analysisEnd) {
                        corr += combinedOnset[i] * combinedOnset[i + lag]
                    }
                    if (corr > bestCorr) {
                        bestCorr = corr
                        bestLag = lag
                    }
                }
            }

            val beatPeriodMs = bestLag * frameDurationMs.toDouble()
            val gridStepMs = beatPeriodMs / 4.0 // Grid ketukan 1/16 beat

            // Cari fase grid terbaik yang paling sejajar dengan dentuman bass
            var bestPhaseMs = 0.0
            var bestPhaseScore = -1.0
            val phaseSteps = 10
            for (p in 0 until phaseSteps) {
                val candidatePhase = (gridStepMs * p) / phaseSteps.toDouble()
                var score = 0.0
                for (i in analysisStart until analysisEnd) {
                    if (lowOnset[i] > 0.005) {
                        val t = frames[i].timeMs.toDouble()
                        val dist = abs(((t - candidatePhase) % gridStepMs + gridStepMs) % gridStepMs)
                        val wrapDist = minOf(dist, gridStepMs - dist)
                        if (wrapDist < 22.0) {
                            score += lowOnset[i]
                        }
                    }
                }
                if (score > bestPhaseScore) {
                    bestPhaseScore = score
                    bestPhaseMs = candidatePhase
                }
            }

            // Deteksi puncak onset lokal & pemetaan nada ke 4 jalur
            val windowSize = 35 // ~0.7 detik konteks lokal
            var lastNoteEndTime = -1000L
            var lastPrimaryLane = -1
            var sameLaneStreak = 0

            for (i in windowSize until (n - 2)) {
                val timeMs = frames[i].timeMs
                if (timeMs < 1200L) continue

                // Pastikan ini adalah puncak lokal (lebih tinggi dari frame sebelum & sesudahnya)
                val isLocalPeak = combinedOnset[i] >= combinedOnset[i - 1] &&
                        combinedOnset[i] > combinedOnset[i + 1]
                if (!isLocalPeak) continue

                // Hitung rata-rata onset & energi lokal
                var sumLowOnset = 0.0
                var sumMidOnset = 0.0
                var sumHighOnset = 0.0
                var sumLocalEnergy = 0.0

                for (j in (i - windowSize) until i) {
                    sumLowOnset += lowOnset[j]
                    sumMidOnset += midOnset[j]
                    sumHighOnset += highOnset[j]
                    sumLocalEnergy += frames[j].lowEnergy + frames[j].midEnergy + frames[j].highEnergy
                }

                val avgLowOnset = sumLowOnset / windowSize
                val avgMidOnset = sumMidOnset / windowSize
                val avgHighOnset = sumHighOnset / windowSize
                val avgTotalEnergy = sumLocalEnergy / windowSize

                // Abaikan bagian lagu yang hampir hening
                val currentTotalEnergy = frames[i].lowEnergy + frames[i].midEnergy + frames[i].highEnergy
                if (currentTotalEnergy < 0.025 || currentTotalEnergy < avgTotalEnergy * 0.55) continue

                val sens = difficulty.onsetSensitivity
                val lowRatio = if (avgLowOnset > 1e-6) lowOnset[i] / avgLowOnset else 0.0
                val midRatio = if (avgMidOnset > 1e-6) midOnset[i] / avgMidOnset else 0.0
                val highRatio = if (avgHighOnset > 1e-6) highOnset[i] / avgHighOnset else 0.0

                val kickTriggered = lowRatio > sens && lowOnset[i] > 0.008
                val snareTriggered = midRatio > sens && midOnset[i] > 0.006
                val hatTriggered = highRatio > (sens * 1.15) && highOnset[i] > 0.004

                if (!kickTriggered && !snareTriggered && !hatTriggered) continue

                // Snap halus (75%) ke grid ketukan BPM agar ritme rapi & presisi
                val rawTime = timeMs.toDouble()
                val gridIndex = ((rawTime - bestPhaseMs) / gridStepMs).roundToLong()
                val nearestGridMs = bestPhaseMs + (gridIndex * gridStepMs)
                val snappedTimeMs = (rawTime + 0.75 * (nearestGridMs - rawTime)).roundToLong()

                if ((snappedTimeMs - lastNoteEndTime) < difficulty.minGapMs) continue

                // Tentukan jalur utama berdasarkan karakter frekuensi dominan
                var primaryLane = when {
                    kickTriggered && lowRatio >= midRatio && lowRatio >= highRatio -> {
                        if (lastPrimaryLane == 0) 1 else 0
                    }
                    snareTriggered && midRatio >= highRatio -> {
                        if (lastPrimaryLane == 2) 1 else 2
                    }
                    hatTriggered -> {
                        if (lastPrimaryLane == 3) 2 else 3
                    }
                    else -> 1
                }

                // Hindari pengulangan jalur yang sama lebih dari 2 kali berturut-turut
                if (primaryLane == lastPrimaryLane) {
                    sameLaneStreak++
                    if (sameLaneStreak >= 2) {
                        primaryLane = (primaryLane + 1) % 4
                        sameLaneStreak = 0
                    }
                } else {
                    sameLaneStreak = 0
                }

                // Cek apakah nada bertahan (sustain) untuk dijadikan Long Note
                var sustainFrames = 0
                var k = i + 1
                val baseSustainLevel = (frames[i].lowEnergy + frames[i].midEnergy) * 0.68
                while (k < n && sustainFrames < 45) {
                    val e = frames[k].lowEnergy + frames[k].midEnergy
                    // Berhenti jika suara melemah atau ada hentakan baru yang jauh lebih kuat
                    if (e > baseSustainLevel && combinedOnset[k] < combinedOnset[i] * 0.85) {
                        sustainFrames++
                        k++
                    } else {
                        break
                    }
                }

                val durationMs = if (sustainFrames >= 16) (sustainFrames * frameDurationMs) else 0L
                notes.add(NoteData(snappedTimeMs, primaryLane, durationMs))

                // Tambahkan Chord (not ganda) jika Bass + Snare/Treble meledak bersamaan (bukan Long Note)
                if (difficulty.allowChords && durationMs == 0L && kickTriggered && (snareTriggered || hatTriggered)) {
                    val strongBurst = lowRatio > (sens * 1.25) && max(midRatio, highRatio) > (sens * 1.2)
                    if (strongBurst) {
                        val secondaryLane = if (primaryLane <= 1) {
                            if (hatTriggered) 3 else 2
                        } else {
                            0
                        }
                        if (secondaryLane != primaryLane) {
                            notes.add(NoteData(snappedTimeMs, secondaryLane, 0L))
                        }
                    }
                }

                lastNoteEndTime = snappedTimeMs + durationMs
                lastPrimaryLane = primaryLane
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes.sortedWith(compareBy({ it.timeMs }, { it.lane })).toMutableList()
    }
}
