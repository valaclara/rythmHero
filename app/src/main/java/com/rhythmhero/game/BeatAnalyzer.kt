package com.rhythmhero.game

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

data class NoteData(
    val timeMs: Long,
    val lane: Int, // 0, 1, 2, 3
    var hit: Boolean = false,
    var missed: Boolean = false
)

object BeatAnalyzer {

    fun notesToJson(notes: List<NoteData>): String {
        val array = JSONArray()
        for (n in notes) {
            val obj = JSONObject()
            obj.put("t", n.timeMs)
            obj.put("l", n.lane)
            array.put(obj)
        }
        return array.toString()
    }

    fun jsonToNotes(jsonStr: String): MutableList<NoteData> {
        val list = mutableListOf<NoteData>()
        val array = JSONArray(jsonStr)
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            list.add(NoteData(obj.getLong("t"), obj.getInt("l")))
        }
        return list.sortedBy { it.timeMs }.toMutableList()
    }

    // Membaca audio PCM dan mendeteksi lonjakan energi (hentakan beat/bass)
    fun generateAutoBeats(context: Context, audioUri: Uri): MutableList<NoteData> {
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
            val windowEnergies = mutableListOf<Pair<Long, Double>>() // (timeMs, energy)

            var currentWindowSum = 0.0
            var currentWindowSamples = 0
            val samplesPerWindow = (sampleRate * channelCount * 0.04).toInt() // 40ms window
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

            // Deteksi puncak (peak) energi lokal dibanding rata-rata 1 detik sekitarnya
            var lastNoteTime = -1000L
            var lastLane = -1
            val historySize = 25 // ~1 detik (25 * 40ms)

            for (i in historySize until windowEnergies.size) {
                val (timeMs, energy) = windowEnergies[i]
                if (timeMs < 1500L) continue // Lewati 1.5 detik pertama biar siap-siap

                var localSum = 0.0
                for (j in (i - historySize) until i) {
                    localSum += windowEnergies[j].second
                }
                val localAvg = localSum / historySize

                // Jika energi melonjak 1.45x dari rata-rata sekitar & jeda minimal 220ms
                if (energy > localAvg * 1.45 && energy > 0.05 && (timeMs - lastNoteTime) >= 220L) {
                    var lane = Random.nextInt(4)
                    if (lane == lastLane) lane = (lane + 1) % 4
                    notes.add(NoteData(timeMs, lane))
                    lastNoteTime = timeMs
                    lastLane = lane
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes
    }
}
