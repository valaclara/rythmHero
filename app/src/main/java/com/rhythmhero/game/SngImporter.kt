package com.rhythmhero.game

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.roundToLong

data class SngParsedPackage(
    val title: String,
    val artist: String,
    val primaryAudioUri: Uri,
    val difficulties: Map<String, MutableList<NoteData>>
)

private data class SngEntry(
    val name: String,
    val size: Long,
    val offset: Long
)

private data class BpmEvent(
    val tick: Long,
    val bpmThousand: Long
)

private data class RawChartNote(
    val tick: Long,
    val fret: Int,
    val sustainTicks: Long
)

object SngImporter {

    private val AUDIO_EXTENSIONS = setOf("ogg", "opus", "mp3", "wav", "m4a")
    private const val MAX_CHART_BYTES = 25_000_000L

    fun parseAndExtractSng(context: Context, sngUri: Uri): SngParsedPackage? {
        val tempFile = File(context.cacheDir, "temp_import_${System.currentTimeMillis()}.sng")
        try {
            context.contentResolver.openInputStream(sngUri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output, bufferSize = 65536)
                }
            } ?: return null

            RandomAccessFile(tempFile, "r").use { raf ->
                val totalFileLen = raf.length()
                if (totalFileLen < 50L) return null

                val magicBytes = ByteArray(6)
                raf.readFully(magicBytes)
                val magic = String(magicBytes, StandardCharsets.US_ASCII)
                if (magic != "SNGPKG") return null

                // Version (4 byte LE)
                readUInt32LE(raf)

                // Kunci XOR 16-byte
                val xorMask = ByteArray(16)
                raf.readFully(xorMask)

                // 1. Baca Metadata Section (diawali 8-byte panjang blok metadata, lalu 8-byte jumlah pasangan)
                val metadata = mutableMapOf<String, String>()
                val metadataSectionLen = readInt64LE(raf)
                if (metadataSectionLen < 8L || metadataSectionLen > totalFileLen) return null
                val metadataSectionStart = raf.filePointer

                val metadataCount = readInt64LE(raf)
                if (metadataCount < 0L || metadataCount > 10_000L) return null

                for (i in 0 until metadataCount) {
                    val keyLen = readUInt32LE(raf).toInt()
                    if (keyLen < 0 || keyLen > 65_536) return null
                    val key = readUtf8(raf, keyLen).lowercase()

                    val valLen = readUInt32LE(raf).toInt()
                    if (valLen < 0 || valLen > 524_288) return null
                    val value = readUtf8(raf, valLen)
                    metadata[key] = value
                }
                raf.seek(metadataSectionStart + metadataSectionLen)

                // 2. Baca File Index Section (diawali 8-byte panjang blok index, lalu 8-byte jumlah file)
                val entries = mutableListOf<SngEntry>()
                val fileIndexSectionLen = readInt64LE(raf)
                if (fileIndexSectionLen < 8L || fileIndexSectionLen > totalFileLen) return null
                val fileIndexSectionStart = raf.filePointer

                val fileCount = readInt64LE(raf)
                if (fileCount <= 0L || fileCount > 10_000L) return null

                for (i in 0 until fileCount) {
                    val nameLen = raf.readUnsignedByte()
                    val fileName = readUtf8(raf, nameLen)
                    val fileSize = readInt64LE(raf)
                    val fileOffset = readInt64LE(raf)
                    if (fileSize < 0L || fileOffset < 0L || fileOffset + fileSize > totalFileLen) {
                        return null
                    }
                    entries.add(SngEntry(fileName, fileSize, fileOffset))
                }
                raf.seek(fileIndexSectionStart + fileIndexSectionLen)

                val songTitle = metadata["name"]?.takeIf { it.isNotBlank() } ?: "Lagu Clone Hero"
                val artistName = metadata["artist"]?.takeIf { it.isNotBlank() } ?: ""
                val displayTitle = if (artistName.isNotEmpty()) "$artistName - $songTitle" else songTitle

                // 3. Parse Chart (prioritas notes.chart, cadangan notes.mid)
                val chartEntry = entries.firstOrNull {
                    it.name.substringAfterLast('/').equals("notes.chart", ignoreCase = true)
                }
                val midEntry = entries.firstOrNull {
                    it.name.substringAfterLast('/').equals("notes.mid", ignoreCase = true)
                }

                val difficulties: Map<String, MutableList<NoteData>> = when {
                    chartEntry != null && chartEntry.size in 1L..MAX_CHART_BYTES -> {
                        val chartBytes = extractEntryToBytes(raf, chartEntry, xorMask)
                        val chartText = String(chartBytes, StandardCharsets.UTF_8).removePrefix("\uFEFF")
                        parseDotChartTo4Fret(chartText)
                    }
                    midEntry != null && midEntry.size in 1L..MAX_CHART_BYTES -> {
                        val midBytes = extractEntryToBytes(raf, midEntry, xorMask)
                        parseDotMidTo4Fret(midBytes)
                    }
                    else -> emptyMap()
                }

                if (difficulties.isEmpty()) return null

                // 4. Ekstrak semua file audio (kecuali preview) ke folder permanen aplikasi
                val audioEntries = entries.filter { entry ->
                    val fileNameOnly = entry.name.substringAfterLast('/').lowercase()
                    val ext = fileNameOnly.substringAfterLast('.', "")
                    entry.size > 0L && ext in AUDIO_EXTENSIONS && !fileNameOnly.startsWith("preview")
                }
                if (audioEntries.isEmpty()) return null

                val folderId = "${displayTitle}_${sngUri}".hashCode().toString()
                val songDir = File(context.filesDir, "sng_songs/$folderId")
                if (songDir.exists()) songDir.deleteRecursively()
                songDir.mkdirs()

                val extractedFiles = mutableListOf<File>()
                for (audioEntry in audioEntries) {
                    val cleanName = audioEntry.name.substringAfterLast('/')
                    val outFile = File(songDir, cleanName)
                    extractEntryToFile(raf, audioEntry, xorMask, outFile)
                    extractedFiles.add(outFile)
                }

                // Pilih file audio utama (prioritas song.* atau guitar.*)
                val primaryFile = extractedFiles.firstOrNull { it.name.startsWith("song.", ignoreCase = true) }
                    ?: extractedFiles.firstOrNull { it.name.startsWith("guitar.", ignoreCase = true) }
                    ?: extractedFiles.first()

                return SngParsedPackage(
                    title = displayTitle,
                    artist = artistName,
                    primaryAudioUri = Uri.fromFile(primaryFile),
                    difficulties = difficulties
                )
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            return null
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun extractEntryToBytes(
        raf: RandomAccessFile,
        entry: SngEntry,
        xorMask: ByteArray
    ): ByteArray {
        val size = entry.size.toInt()
        val data = ByteArray(size)
        raf.seek(entry.offset)
        raf.readFully(data)
        for (i in 0 until size) {
            val mask = (xorMask[i % 16].toInt() and 0xFF) xor (i and 0xFF)
            data[i] = (data[i].toInt() xor mask).toByte()
        }
        return data
    }

    private fun extractEntryToFile(
        raf: RandomAccessFile,
        entry: SngEntry,
        xorMask: ByteArray,
        outFile: File
    ) {
        raf.seek(entry.offset)
        val buffer = ByteArray(65536)
        var remaining = entry.size
        var filePos = 0L

        FileOutputStream(outFile).use { fos ->
            while (remaining > 0L) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val bytesRead = raf.read(buffer, 0, toRead)
                if (bytesRead <= 0) break

                for (i in 0 until bytesRead) {
                    val pos = filePos + i
                    val mask = (xorMask[(pos % 16L).toInt()].toInt() and 0xFF) xor (pos and 0xFFL).toInt()
                    buffer[i] = (buffer[i].toInt() xor mask).toByte()
                }

                fos.write(buffer, 0, bytesRead)
                filePos += bytesRead
                remaining -= bytesRead
            }
        }
    }

    private fun parseDotChartTo4Fret(chartText: String): Map<String, MutableList<NoteData>> {
        var resolution = 192L
        var offsetMs = 0.0
        val bpmEvents = mutableListOf<BpmEvent>()
        val rawBySection = mutableMapOf<String, MutableList<RawChartNote>>()

        var currentSection = ""
        for (rawLine in chartText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line == "{" || line == "}") continue

            if (line.startsWith("[") && line.endsWith("]")) {
                currentSection = line.substring(1, line.length - 1)
                continue
            }

            val eqIdx = line.indexOf('=')
            if (eqIdx <= 0) continue

            val left = line.substring(0, eqIdx).trim()
            val right = line.substring(eqIdx + 1).trim()

            when (currentSection) {
                "Song" -> {
                    when {
                        left.equals("Resolution", ignoreCase = true) -> {
                            resolution = right.toLongOrNull()?.coerceAtLeast(1L) ?: 192L
                        }
                        left.equals("Offset", ignoreCase = true) -> {
                            offsetMs = (right.toDoubleOrNull() ?: 0.0) * 1000.0
                        }
                    }
                }
                "SyncTrack" -> {
                    val tick = left.toLongOrNull() ?: continue
                    val tokens = right.split(Regex("\\s+"))
                    if (tokens.size >= 2 && tokens[0] == "B") {
                        val bpmThousand = tokens[1].toLongOrNull() ?: continue
                        if (bpmThousand > 0L) {
                            bpmEvents.add(BpmEvent(tick, bpmThousand))
                        }
                    }
                }
                "ExpertSingle", "HardSingle", "MediumSingle", "EasySingle" -> {
                    val tick = left.toLongOrNull() ?: continue
                    val tokens = right.split(Regex("\\s+"))
                    if (tokens.size >= 3 && tokens[0] == "N") {
                        val fret = tokens[1].toIntOrNull() ?: continue
                        val sustain = tokens[2].toLongOrNull() ?: 0L
                        // Abaikan fret 5 (HOPO) & 6 (Tap modifier) agar tidak menggandakan not
                        if (fret in 0..4 || fret == 7) {
                            val normalizedFret = if (fret == 7) 0 else fret
                            rawBySection.getOrPut(currentSection) { mutableListOf() }
                                .add(RawChartNote(tick, normalizedFret, sustain))
                        }
                    }
                }
            }
        }

        val sortedBpms = prepareBpmTimeline(bpmEvents)
        val orderedSections = listOf(
            "ExpertSingle" to "Expert",
            "HardSingle" to "Hard",
            "MediumSingle" to "Medium",
            "EasySingle" to "Easy"
        )

        val result = linkedMapOf<String, MutableList<NoteData>>()
        for ((sectionKey, label) in orderedSections) {
            val rawNotes = rawBySection[sectionKey] ?: continue
            if (rawNotes.isEmpty()) continue
            val converted = convertRawNotesTo4Fret(rawNotes, sortedBpms, resolution, offsetMs)
            if (converted.isNotEmpty()) {
                result[label] = converted
            }
        }
        return result
    }

    private fun parseDotMidTo4Fret(midBytes: ByteArray): Map<String, MutableList<NoteData>> {
        val buf = ByteBuffer.wrap(midBytes).order(ByteOrder.BIG_ENDIAN)
        if (buf.remaining() < 14) return emptyMap()

        val headerMagic = ByteArray(4).also { buf.get(it) }
        if (String(headerMagic, StandardCharsets.US_ASCII) != "MThd") return emptyMap()

        val headerLen = buf.int
        buf.short // format
        val trackCount = buf.short.toInt() and 0xFFFF
        val division = buf.short.toInt() and 0xFFFF
        if (headerLen > 6) buf.position(buf.position() + (headerLen - 6))

        val resolution = if ((division and 0x8000) == 0) (division and 0x7FFF).toLong().coerceAtLeast(1L) else 480L
        val bpmEvents = mutableListOf<BpmEvent>()
        val rawByDiff = mutableMapOf<String, MutableList<RawChartNote>>()

        for (t in 0 until trackCount) {
            if (buf.remaining() < 8) break
            val trkMagic = ByteArray(4).also { buf.get(it) }
            val trkLen = buf.int
            val trkEnd = (buf.position() + trkLen).coerceAtMost(buf.limit())
            if (String(trkMagic, StandardCharsets.US_ASCII) != "MTrk") {
                buf.position(trkEnd)
                continue
            }

            var currentTick = 0L
            var runningStatus = 0
            var trackName = ""
            val activeStarts = mutableMapOf<Int, Long>()

            while (buf.position() < trkEnd) {
                val delta = readMidiVlq(buf)
                currentTick += delta
                if (buf.position() >= trkEnd) break

                var status = buf.get().toInt() and 0xFF
                if (status < 0x80) {
                    buf.position(buf.position() - 1)
                    status = runningStatus
                } else if (status < 0xF0) {
                    runningStatus = status
                }

                when {
                    status == 0xFF -> {
                        if (buf.position() >= trkEnd) break
                        val metaType = buf.get().toInt() and 0xFF
                        val metaLen = readMidiVlq(buf)
                        val nextPos = (buf.position() + metaLen).coerceAtMost(trkEnd)
                        if (metaType == 0x51 && metaLen == 3 && buf.remaining() >= 3) {
                            val b0 = buf.get().toInt() and 0xFF
                            val b1 = buf.get().toInt() and 0xFF
                            val b2 = buf.get().toInt() and 0xFF
                            val micros = (b0 shl 16) or (b1 shl 8) or b2
                            if (micros > 0) {
                                bpmEvents.add(BpmEvent(currentTick, 60_000_000_000L / micros))
                            }
                        } else if (metaType == 0x03 && metaLen > 0 && buf.remaining() >= metaLen) {
                            val nameBytes = ByteArray(metaLen).also { buf.get(it) }
                            trackName = String(nameBytes, StandardCharsets.UTF_8).trim()
                        }
                        buf.position(nextPos)
                    }
                    status == 0xF0 || status == 0xF7 -> {
                        val sysLen = readMidiVlq(buf)
                        buf.position((buf.position() + sysLen).coerceAtMost(trkEnd))
                    }
                    else -> {
                        val cmd = status and 0xF0
                        if (cmd == 0xC0 || cmd == 0xD0) {
                            if (buf.position() < trkEnd) buf.get()
                        } else {
                            if (buf.position() + 1 >= trkEnd) break
                            val pitch = buf.get().toInt() and 0xFF
                            val vel = buf.get().toInt() and 0xFF
                            val isGuitarTrack = trackName.equals("PART GUITAR", ignoreCase = true) ||
                                    trackName.equals("T1 GEMS", ignoreCase = true) ||
                                    trackName.isEmpty()

                            if (isGuitarTrack) {
                                if (cmd == 0x90 && vel > 0) {
                                    activeStarts[pitch] = currentTick
                                } else if (cmd == 0x80 || (cmd == 0x90 && vel == 0)) {
                                    val startTick = activeStarts.remove(pitch) ?: continue
                                    val sustain = (currentTick - startTick).coerceAtLeast(0L)
                                    val mapped = when (pitch) {
                                        in 96..100 -> "Expert" to (pitch - 96)
                                        in 84..88 -> "Hard" to (pitch - 84)
                                        in 72..76 -> "Medium" to (pitch - 72)
                                        in 60..64 -> "Easy" to (pitch - 60)
                                        else -> null
                                    }
                                    if (mapped != null) {
                                        rawByDiff.getOrPut(mapped.first) { mutableListOf() }
                                            .add(RawChartNote(startTick, mapped.second, sustain))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            buf.position(trkEnd)
        }

        val sortedBpms = prepareBpmTimeline(bpmEvents)
        val result = linkedMapOf<String, MutableList<NoteData>>()
        for (diff in listOf("Expert", "Hard", "Medium", "Easy")) {
            val list = rawByDiff[diff] ?: continue
            val converted = convertRawNotesTo4Fret(list, sortedBpms, resolution, 0.0)
            if (converted.isNotEmpty()) result[diff] = converted
        }
        return result
    }

    private fun prepareBpmTimeline(rawEvents: List<BpmEvent>): List<BpmEvent> {
        val sorted = rawEvents.sortedBy { it.tick }.toMutableList()
        if (sorted.isEmpty() || sorted.first().tick > 0L) {
            sorted.add(0, BpmEvent(0L, 120_000L))
        }
        return sorted
    }

    private fun tickToMs(
        targetTick: Long,
        bpmTimeline: List<BpmEvent>,
        resolution: Long,
        offsetMs: Double
    ): Long {
        var accMs = offsetMs
        for (i in bpmTimeline.indices) {
            val current = bpmTimeline[i]
            val nextTick = if (i + 1 < bpmTimeline.size) bpmTimeline[i + 1].tick else Long.MAX_VALUE
            if (targetTick <= current.tick) break

            val segEnd = minOf(targetTick, nextTick)
            val deltaTicks = segEnd - current.tick
            val bpm = current.bpmThousand / 1000.0
            val msPerTick = 60_000.0 / (bpm * resolution.toDouble())
            accMs += deltaTicks * msPerTick

            if (targetTick <= nextTick) break
        }
        return accMs.roundToLong().coerceAtLeast(0L)
    }

    /**
     * Mengonversi 5 fret Clone Hero (0=Hijau, 1=Merah, 2=Kuning, 3=Biru, 4=Oranye)
     * menjadi 4 jalur Rhythm Hero (0..3) tanpa tabrakan chord.
     */
    private fun convertRawNotesTo4Fret(
        rawNotes: List<RawChartNote>,
        bpmTimeline: List<BpmEvent>,
        resolution: Long,
        offsetMs: Double
    ): MutableList<NoteData> {
        val groupedByTick = rawNotes.groupBy { it.tick }.toSortedMap()
        val result = mutableListOf<NoteData>()

        for ((tick, notesAtTick) in groupedByTick) {
            val distinctSorted = notesAtTick
                .groupBy { it.fret }
                .map { (_, group) -> group.maxByOrNull { it.sustainTicks }!! }
                .sortedBy { it.fret }

            val startMs = tickToMs(tick, bpmTimeline, resolution, offsetMs)

            // Pemetaan dasar 5 -> 4 fret
            val mappedLanes = distinctSorted.map { note ->
                val lane = when (note.fret) {
                    0 -> 0
                    1 -> 1
                    2 -> 2
                    else -> 3 // Fret 3 (Biru) & 4 (Oranye) masuk jalur 3
                }
                lane to note
            }.toMutableList()

            // Geser ke kiri jika terjadi tabrakan chord (misal Biru + Oranye pada ketukan yang sama)
            for (i in mappedLanes.size - 2 downTo 0) {
                if (mappedLanes[i].first >= mappedLanes[i + 1].first) {
                    val shifted = (mappedLanes[i + 1].first - 1).coerceAtLeast(0)
                    mappedLanes[i] = shifted to mappedLanes[i].second
                }
            }

            val usedLanes = mutableSetOf<Int>()
            for ((lane, raw) in mappedLanes) {
                if (lane !in usedLanes) {
                    usedLanes.add(lane)
                    val endMs = if (raw.sustainTicks > 0L) {
                        tickToMs(tick + raw.sustainTicks, bpmTimeline, resolution, offsetMs)
                    } else {
                        startMs
                    }
                    val rawDuration = (endMs - startMs).coerceAtLeast(0L)
                    // Sustain pendek (<140ms) dijadikan tap note biasa agar nyaman di layar sentuh
                    val finalDuration = if (rawDuration >= 140L) rawDuration else 0L
                    result.add(NoteData(startMs, lane, finalDuration))
                }
            }
        }

        return result.sortedWith(compareBy({ it.timeMs }, { it.lane })).toMutableList()
    }

    private fun readUInt32LE(raf: RandomAccessFile): Long {
        val b = ByteArray(4)
        raf.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    private fun readInt64LE(raf: RandomAccessFile): Long {
        val b = ByteArray(8)
        raf.readFully(b)
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private fun readUtf8(raf: RandomAccessFile, length: Int): String {
        if (length <= 0) return ""
        val b = ByteArray(length)
        raf.readFully(b)
        return String(b, StandardCharsets.UTF_8)
    }

    private fun readMidiVlq(buf: ByteBuffer): Int {
        var value = 0
        while (buf.hasRemaining()) {
            val b = buf.get().toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F)
            if ((b and 0x80) == 0) break
        }
        return value
    }
}
