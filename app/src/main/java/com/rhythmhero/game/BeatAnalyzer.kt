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
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sqrt

enum class ScanMode(val label: String, val shortTag: String) {
    RHYTHM("Mode Ketukan (Drum & Bass)", "Ketukan"),
    MELODY("Mode Melodi (Gitar & Lead)", "Melodi")
}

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
    val lane: Int, // 0 = Hijau, 1 = Merah, 2 = Kuning, 3 = Biru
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
    val createdAt: Long,
    val highScore: Int = 0,
    val bestAccuracy: Float = 0f,
    val bestRank: String = "-"
)

data class GameResult(
    val score: Int,
    val maxCombo: Int,
    val accuracy: Float,
    val rank: String,
    val perfectCount: Int,
    val goodCount: Int,
    val missCount: Int,
    val recordedNotes: List<NoteData>?
)

private data class BandFrame(
    val timeMs: Long,
    val lowEnergy: Double,
    val midEnergy: Double,
    val highEnergy: Double,
    val guitarEnergy: Double,
    val pitchHz: Double,
    val clarity: Double
)

private data class MelodyCandidate(
    val frameIndex: Int,
    val timeMs: Long,
    val pitchHz: Double,
    val durationMs: Long
)

object BeatAnalyzer {

    fun calculateRank(accuracy: Float, missCount: Int, totalNotes: Int): String {
        if (totalNotes <= 0) return "-"
        return when {
            accuracy >= 99.5f && missCount == 0 -> "S+"
            accuracy >= 95.0f -> "S"
            accuracy >= 88.0f -> "A"
            accuracy >= 78.0f -> "B"
            accuracy >= 65.0f -> "C"
            else -> "D"
        }
    }

    fun rankPriority(rank: String): Int {
        return when (rank) {
            "S+" -> 6
            "S" -> 5
            "A" -> 4
            "B" -> 3
            "C" -> 2
            "D" -> 1
            else -> 0
        }
    }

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
    ): SavedSong {
        val songId = "${uri}_${title}".hashCode().toString()
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)

        prefs.edit().putString("notes_$songId", notesToJson(notes)).apply()

        val listJson = prefs.getString("song_list", "[]") ?: "[]"
        val array = JSONArray(listJson)
        val newArray = JSONArray()

        var existingHighScore = 0
        var existingBestAccuracy = 0f
        var existingBestRank = "-"

        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            if (item.getString("id") != songId) {
                newArray.put(item)
            } else {
                existingHighScore = item.optInt("highScore", 0)
                existingBestAccuracy = item.optDouble("bestAccuracy", 0.0).toFloat()
                existingBestRank = item.optString("bestRank", "-")
            }
        }

        val now = System.currentTimeMillis()
        val newEntry = JSONObject().apply {
            put("id", songId)
            put("title", title)
            put("uri", uri.toString())
            put("count", notes.size)
            put("created", now)
            put("highScore", existingHighScore)
            put("bestAccuracy", existingBestAccuracy.toDouble())
            put("bestRank", existingBestRank)
        }
        newArray.put(newEntry)

        prefs.edit().putString("song_list", newArray.toString()).apply()

        return SavedSong(
            id = songId,
            title = title,
            uriString = uri.toString(),
            noteCount = notes.size,
            createdAt = now,
            highScore = existingHighScore,
            bestAccuracy = existingBestAccuracy,
            bestRank = existingBestRank
        )
    }

    fun updateSongBestStats(
        context: Context,
        songId: String,
        newScore: Int,
        newAccuracy: Float,
        newRank: String
    ): Boolean {
        val prefs = context.getSharedPreferences("rhythm_library", Context.MODE_PRIVATE)
        val listJson = prefs.getString("song_list", "[]") ?: "[]"
        val array = JSONArray(listJson)
        val newArray = JSONArray()
        var isNewHighScore = false

        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            if (item.getString("id") == songId) {
                val oldHigh = item.optInt("highScore", 0)
                val oldAcc = item.optDouble("bestAccuracy", 0.0).toFloat()
                val oldRank = item.optString("bestRank", "-")

                if (newScore > oldHigh) {
                    isNewHighScore = true
                    item.put("highScore", newScore)
                }
                if (newAccuracy > oldAcc) {
                    item.put("bestAccuracy", newAccuracy.toDouble())
                }
                if (rankPriority(newRank) > rankPriority(oldRank)) {
                    item.put("bestRank", newRank)
                }
            }
            newArray.put(item)
        }

        prefs.edit().putString("song_list", newArray.toString()).apply()
        return isNewHighScore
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
                    createdAt = obj.optLong("created", 0L),
                    highScore = obj.optInt("highScore", 0),
                    bestAccuracy = obj.optDouble("bestAccuracy", 0.0).toFloat(),
                    bestRank = obj.optString("bestRank", "-")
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

    fun generateAutoBeats(
        context: Context,
        audioUri: Uri,
        difficulty: Difficulty,
        scanMode: ScanMode = ScanMode.RHYTHM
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

            val dt = 1.0 / sampleRate.toDouble()
            val rcLow = 1.0 / (2.0 * PI * 150.0)
            val alphaLow = dt / (rcLow + dt)

            val rcHigh = 1.0 / (2.0 * PI * 2500.0)
            val alphaHigh = rcHigh / (rcHigh + dt)

            val rcGuitarHp = 1.0 / (2.0 * PI * 250.0)
            val alphaGuitarHp = rcGuitarHp / (rcGuitarHp + dt)

            val rcGuitarLp = 1.0 / (2.0 * PI * 2200.0)
            val alphaGuitarLp = dt / (rcGuitarLp + dt)

            var prevLow = 0.0
            var prevHigh = 0.0
            var prevMono = 0.0
            var prevGuitarHp = 0.0
            var prevGuitarLp = 0.0

            var sumLowSq = 0.0
            var sumMidSq = 0.0
            var sumHighSq = 0.0
            var sumGuitarSq = 0.0
            var monoSampleCount = 0
            var totalMonoSamples = 0L

            val frameDurationMs = 20L
            val samplesPerFrame = (sampleRate * 0.02).toInt().coerceAtLeast(1)
            val guitarFrameBuffer = DoubleArray(samplesPerFrame)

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

                            val low = prevLow + alphaLow * (mono - prevLow)
                            prevLow = low

                            val high = alphaHigh * (prevHigh + mono - prevMono)
                            prevHigh = high

                            val mid = mono - low - high

                            val gHp = alphaGuitarHp * (prevGuitarHp + mono - prevMono)
                            prevGuitarHp = gHp
                            val gBand = prevGuitarLp + alphaGuitarLp * (gHp - prevGuitarLp)
                            prevGuitarLp = gBand

                            prevMono = mono

                            sumLowSq += low * low
                            sumMidSq += mid * mid
                            sumHighSq += high * high
                            sumGuitarSq += gBand * gBand

                            if (monoSampleCount < samplesPerFrame) {
                                guitarFrameBuffer[monoSampleCount] = gBand
                            }

                            monoSampleCount++
                            totalMonoSamples++

                            if (monoSampleCount >= samplesPerFrame) {
                                val timeMs = (totalMonoSamples * 1000L) / sampleRate
                                val gEnergy = sqrt(sumGuitarSq / monoSampleCount)

                                var pitchHz = 0.0
                                var clarity = 0.0
                                if (scanMode == ScanMode.MELODY && gEnergy > 0.012) {
                                    val pitchResult = estimatePitchAndClarity(
                                        guitarFrameBuffer,
                                        monoSampleCount,
                                        sampleRate
                                    )
                                    pitchHz = pitchResult.first
                                    clarity = pitchResult.second
                                }

                                frames.add(
                                    BandFrame(
                                        timeMs = timeMs,
                                        lowEnergy = sqrt(sumLowSq / monoSampleCount),
                                        midEnergy = sqrt(sumMidSq / monoSampleCount),
                                        highEnergy = sqrt(sumHighSq / monoSampleCount),
                                        guitarEnergy = gEnergy,
                                        pitchHz = pitchHz,
                                        clarity = clarity
                                    )
                                )
                                sumLowSq = 0.0
                                sumMidSq = 0.0
                                sumHighSq = 0.0
                                sumGuitarSq = 0.0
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

            return if (scanMode == ScanMode.MELODY) {
                buildMelodyGuitarNotes(frames, difficulty, frameDurationMs)
            } else {
                buildRhythmBeatNotes(frames, difficulty, frameDurationMs)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return notes
    }

    private fun estimatePitchAndClarity(
        samples: DoubleArray,
        length: Int,
        sampleRate: Int
    ): Pair<Double, Double> {
        var energy0 = 0.0
        for (i in 0 until length) {
            energy0 += samples[i] * samples[i]
        }
        if (energy0 <= 1e-8) return Pair(0.0, 0.0)

        val minLag = (sampleRate / 1050).coerceAtLeast(8)
        val maxLag = (sampleRate / 82).coerceAtMost(length / 2)
        if (maxLag <= minLag + 2) return Pair(0.0, 0.0)

        var bestLag = minLag
        var bestCorr = -1.0

        var lag = minLag
        while (lag <= maxLag) {
            var corr = 0.0
            val limit = length - lag
            for (i in 0 until limit) {
                corr += samples[i] * samples[i + lag]
            }
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = lag
            }
            lag += 2
        }

        val refineStart = (bestLag - 2).coerceAtLeast(minLag)
        val refineEnd = (bestLag + 2).coerceAtMost(maxLag)
        for (rLag in refineStart..refineEnd) {
            var corr = 0.0
            val limit = length - rLag
            for (i in 0 until limit) {
                corr += samples[i] * samples[i + rLag]
            }
            if (corr > bestCorr) {
                bestCorr = corr
                bestLag = rLag
            }
        }

        val clarity = (bestCorr / energy0).coerceIn(0.0, 1.0)
        val pitchHz = sampleRate.toDouble() / bestLag.toDouble()
        return Pair(pitchHz, clarity)
    }

    private fun buildMelodyGuitarNotes(
        frames: List<BandFrame>,
        difficulty: Difficulty,
        frameDurationMs: Long
    ): MutableList<NoteData> {
        val n = frames.size
        val guitarOnset = DoubleArray(n)
        for (i in 1 until n) {
            guitarOnset[i] = max(0.0, frames[i].guitarEnergy - frames[i - 1].guitarEnergy)
        }

        val candidates = mutableListOf<MelodyCandidate>()
        val windowSize = 35
        var lastCandidateTime = -1000L
        var lastPitchHz = 0.0

        val minClarity = when (difficulty) {
            Difficulty.EASY -> 0.48
            Difficulty.NORMAL -> 0.42
            Difficulty.HARD -> 0.36
        }

        for (i in windowSize until (n - 3)) {
            val f = frames[i]
            if (f.timeMs < 1200L) continue
            if (f.clarity < minClarity || f.pitchHz < 80.0) continue

            var sumOnset = 0.0
            var sumEnergy = 0.0
            for (j in (i - windowSize) until i) {
                sumOnset += guitarOnset[j]
                sumEnergy += frames[j].guitarEnergy
            }
            val avgOnset = sumOnset / windowSize
            val avgEnergy = sumEnergy / windowSize

            if (f.guitarEnergy < 0.018 || f.guitarEnergy < avgEnergy * 0.55) continue

            val isPluckPeak = guitarOnset[i] >= guitarOnset[i - 1] &&
                    guitarOnset[i] > guitarOnset[i + 1] &&
                    avgOnset > 1e-6 &&
                    (guitarOnset[i] / avgOnset) > (difficulty.onsetSensitivity * 0.92)

            val semitoneJump = if (lastPitchHz > 80.0) {
                abs(12.0 * ln(f.pitchHz / lastPitchHz) / ln(2.0))
            } else {
                12.0
            }
            val isPitchChange = f.clarity >= (minClarity + 0.08) &&
                    semitoneJump >= 1.5 &&
                    abs(frames[i + 1].pitchHz - f.pitchHz) < (f.pitchHz * 0.06)

            if (!isPluckPeak && !isPitchChange) continue
            if ((f.timeMs - lastCandidateTime) < difficulty.minGapMs) continue

            var sustainFrames = 0
            var k = i + 1
            val baseEnergy = f.guitarEnergy * 0.65
            while (k < n && sustainFrames < 50) {
                val fk = frames[k]
                val pitchDiffSemi = if (fk.pitchHz > 80.0) {
                    abs(12.0 * ln(fk.pitchHz / f.pitchHz) / ln(2.0))
                } else {
                    99.0
                }
                if (fk.guitarEnergy > baseEnergy &&
                    fk.clarity >= (minClarity - 0.06) &&
                    pitchDiffSemi <= 2.5 &&
                    guitarOnset[k] < guitarOnset[i] * 0.85
                ) {
                    sustainFrames++
                    k++
                } else {
                    break
                }
            }

            val durationMs = if (sustainFrames >= 16) (sustainFrames * frameDurationMs) else 0L
            candidates.add(MelodyCandidate(i, f.timeMs, f.pitchHz, durationMs))
            lastCandidateTime = f.timeMs + durationMs
            lastPitchHz = f.pitchHz
        }

        if (candidates.isEmpty()) return mutableListOf()

        val sortedPitches = candidates.map { it.pitchHz }.sorted()
        val p25 = sortedPitches[(sortedPitches.size * 0.25).toInt()]
        val p50 = sortedPitches[(sortedPitches.size * 0.50).toInt()]
        val p75 = sortedPitches[(sortedPitches.size * 0.75).toInt()]

        val notes = mutableListOf<NoteData>()
        var prevLane = -1
        var prevPitch = 0.0
        var sameLaneCount = 0

        for (cand in candidates) {
            var lane = when {
                cand.pitchHz <= p25 -> 0
                cand.pitchHz <= p50 -> 1
                cand.pitchHz <= p75 -> 2
                else -> 3
            }

            if (prevPitch > 0.0 && prevLane >= 0) {
                val semiDiff = 12.0 * ln(cand.pitchHz / prevPitch) / ln(2.0)
                if (semiDiff >= 1.2 && lane <= prevLane && prevLane < 3) {
                    lane = prevLane + 1
                } else if (semiDiff <= -1.2 && lane >= prevLane && prevLane > 0) {
                    lane = prevLane - 1
                }
            }

            if (lane == prevLane) {
                sameLaneCount++
                if (sameLaneCount >= 3) {
                    lane = if (lane < 3) lane + 1 else 2
                    sameLaneCount = 0
                }
            } else {
                sameLaneCount = 0
            }

            notes.add(NoteData(cand.timeMs, lane, cand.durationMs))
            prevLane = lane
            prevPitch = cand.pitchHz
        }

        return notes
    }

    private fun buildRhythmBeatNotes(
        frames: List<BandFrame>,
        difficulty: Difficulty,
        frameDurationMs: Long
    ): MutableList<NoteData> {
        val notes = mutableListOf<NoteData>()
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

        val minLag = (60.0 / (175.0 * 0.02)).toInt().coerceAtLeast(15)
        val maxLag = (60.0 / (75.0 * 0.02)).toInt().coerceAtMost(45)
        var bestLag = 25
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
        val gridStepMs = beatPeriodMs / 4.0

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

        val windowSize = 35
        var lastNoteEndTime = -1000L
        var lastPrimaryLane = -1
        var sameLaneStreak = 0

        for (i in windowSize until (n - 2)) {
            val timeMs = frames[i].timeMs
            if (timeMs < 1200L) continue

            val isLocalPeak = combinedOnset[i] >= combinedOnset[i - 1] &&
                    combinedOnset[i] > combinedOnset[i + 1]
            if (!isLocalPeak) continue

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

            val rawTime = timeMs.toDouble()
            val gridIndex = ((rawTime - bestPhaseMs) / gridStepMs).roundToLong()
            val nearestGridMs = bestPhaseMs + (gridIndex * gridStepMs)
            val snappedTimeMs = (rawTime + 0.75 * (nearestGridMs - rawTime)).roundToLong()

            if ((snappedTimeMs - lastNoteEndTime) < difficulty.minGapMs) continue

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

            if (primaryLane == lastPrimaryLane) {
                sameLaneStreak++
                if (sameLaneStreak >= 2) {
                    primaryLane = (primaryLane + 1) % 4
                    sameLaneStreak = 0
                }
            } else {
                sameLaneStreak = 0
            }

            var sustainFrames = 0
            var k = i + 1
            val baseSustainLevel = (frames[i].lowEnergy + frames[i].midEnergy) * 0.68
            while (k < n && sustainFrames < 45) {
                val e = frames[k].lowEnergy + frames[k].midEnergy
                if (e > baseSustainLevel && combinedOnset[k] < combinedOnset[i] * 0.85) {
                    sustainFrames++
                    k++
                } else {
                    break
                }
            }

            val durationMs = if (sustainFrames >= 16) (sustainFrames * frameDurationMs) else 0L
            notes.add(NoteData(snappedTimeMs, primaryLane, durationMs))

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

        return notes.sortedWith(compareBy({ it.timeMs }, { it.lane })).toMutableList()
    }
}
