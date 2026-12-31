package com.jinbit.fastvideo.subtitle

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile

data class ResolvedSubtitleTrack(
    val spec: SubtitleTrackSpec,
    val cues: List<SubtitleCue>
)

/**
 * Pure-Kotlin lossless ISO-14496-12 / 3GPP TS 26.245 (`tx3g` / `mov_text`) MP4 soft-subtitle injector.
 *
 * Key performance & safety invariants:
 * 1. Zero video/audio re-encoding and zero copy of the multi-GB `mdat` video payload:
 *    - When `moov` is the trailing box (all Android `MediaMuxer` outputs), overwrites from `moovOffset`
 *      with `[subtitle mdat (~50 KB)] + [updated moov]` and rolls back cleanly on any I/O failure.
 *    - When `moov` precedes `mdat` (`faststart` direct web MP4s), appends `[subtitle mdat] + [updated moov]`
 *      at EOF, `fsync`s, and atomically flips the old head `moov` 4CC to `"free"` so existing `stco`/`co64`
 *      offsets remain 100% valid without shifting 1 byte of `mdat`.
 * 2. Exact 53-byte `"Sans-serif"` `tx3g` SampleEntry initialization payload matching Media3 `Tx3gParser`,
 *    FFmpeg `mov_text`, VLC, MX Player, PotPlayer, and QuickTime/AVPlayer.
 */
object Mp4Tx3gMuxer {

    internal data class Mp4SubtitleTrackSummary(
        val trackId: Int,
        val handlerType: String,
        val sampleEntryType: String,
        val languageIso639_2: String,
        val trackName: String,
        val isEnabledDefault: Boolean,
        val sampleCount: Int,
        val firstChunkOffset: Long
    )

    private data class TopLevelBox(
        val offset: Long,
        val headerSize: Int,
        val size: Long,
        val rawSizeField: Long,
        val type: String
    )

    private data class ChildBox(
        val offsetInParent: Int,
        val headerSize: Int,
        val size: Int,
        val type: String
    )

    private data class EncodedTx3gPayload(
        val chunkBytes: ByteArray,
        val sampleSizes: IntArray,
        val sampleDeltasMs: LongArray,
        val totalDurationMs: Long
    )

    private const val SUBTITLE_TIMESCALE = 1000L // 1 tick = 1 ms
    private const val MAX_SAFE_MOOV_BYTES = 64L * 1024L * 1024L
    private const val MAX_TX3G_SAMPLE_TEXT_BYTES = 65_500

    fun injectSubtitles(mp4File: File, tracks: List<ResolvedSubtitleTrack>): Boolean {
        if (!mp4File.exists() || !mp4File.isFile || mp4File.length() < 32L) return false
        val validTracks = tracks
            .map { it.copy(cues = SubtitleParser.normalizeCuesForTimeline(it.cues)) }
            .filter { it.cues.isNotEmpty() }
        if (validTracks.isEmpty()) return false

        RandomAccessFile(mp4File, "rw").use { raf ->
            val origFileLen = raf.length()
            val topBoxes = scanTopLevelBoxes(raf, origFileLen) ?: return false
            if (topBoxes.none { it.type == "mdat" }) return false
            if (topBoxes.any { it.type == "moof" }) return false // Fragmented MP4 unsupported in-place

            val moovBox = topBoxes.lastOrNull { it.type == "moov" } ?: return false
            val moovBodyLen = moovBox.size - moovBox.headerSize
            if (moovBodyLen < 16L || moovBox.size > MAX_SAFE_MOOV_BYTES) return false

            val origMoovBytes = ByteArray(moovBox.size.toInt())
            raf.seek(moovBox.offset)
            raf.readFully(origMoovBytes)

            val meta = inspectMoovChildren(origMoovBytes, moovBox.headerSize) ?: return false
            val preferredDefaultIdx = SubtitleTrackSpec.preferredTrackIndex(validTracks.map { it.spec })
                .coerceAtLeast(0)

            val encodedPayloads = validTracks.map { encodeTx3gSamples(it.cues) }
            val totalSubPayloadBytes = encodedPayloads.sumOf { it.chunkBytes.size.toLong() }
            val subMdatSize = 8L + totalSubPayloadBytes
            if (subMdatSize > Int.MAX_VALUE) return false

            val moovIsLastBox = (moovBox.offset + moovBox.size == origFileLen)
            val tailBoxBeforeAppend = if (!moovIsLastBox) topBoxes.last() else null
            if (tailBoxBeforeAppend != null && tailBoxBeforeAppend.rawSizeField == 0L) {
                // ISO-14496-12 size==0 means "extends to EOF"; can only append new boxes after it if its
                // actual byte length fits into its existing 32-bit size header without shifting mdat offsets.
                if (tailBoxBeforeAppend.headerSize != 8 || tailBoxBeforeAppend.size > 0xFFFFFFFFL) {
                    return false
                }
            }
            val subMdatStartOffset = if (moovIsLastBox) moovBox.offset else origFileLen
            val subMdatDataStart = subMdatStartOffset + 8L

            val usedLangCodes = LinkedHashSet<String>()
            val newTrakBoxes = ArrayList<ByteArray>(validTracks.size)
            var runningPayloadOffset = subMdatDataStart

            for (idx in validTracks.indices) {
                val track = validTracks[idx]
                val payload = encodedPayloads[idx]
                val newTrackId = meta.maxTrackId + idx + 1
                val isDefaultEnabled = (idx == preferredDefaultIdx)
                val langCode = track.spec.iso639_2Code(usedLangCodes)
                usedLangCodes.add(langCode)
                val label = track.spec.displayLabel(preferEnglishUi = false)

                val mvhdDurForTrack = if (meta.movieTimescale > 0L) {
                    val movieTicksFromSub = (payload.totalDurationMs * meta.movieTimescale) / SUBTITLE_TIMESCALE
                    maxOf(meta.movieDurationTicks, movieTicksFromSub)
                } else {
                    payload.totalDurationMs
                }

                val subHeightFixed1616 = if (meta.videoHeightFixed1616 > 0L) {
                    val px = (meta.videoHeightFixed1616 ushr 16)
                    ((px * 15L / 100L).coerceAtLeast(48L)) shl 16
                } else {
                    0L
                }

                newTrakBoxes.add(
                    buildSubtitleTrakBox(
                        trackId = newTrackId,
                        isDefaultEnabled = isDefaultEnabled,
                        tkhdDurationMovieTicks = mvhdDurForTrack,
                        widthFixed1616 = meta.videoWidthFixed1616,
                        heightFixed1616 = subHeightFixed1616,
                        languageIso639_2 = langCode,
                        trackLabel = label,
                        payload = payload,
                        chunkOffset = runningPayloadOffset
                    )
                )
                runningPayloadOffset += payload.chunkBytes.size
            }

            val updatedMoovBytes = rebuildMoovWithNewTraks(
                origMoovBytes = origMoovBytes,
                moovHeaderSize = moovBox.headerSize,
                children = meta.children,
                nextTrackId = meta.maxTrackId + validTracks.size + 1,
                newTrakBoxes = newTrakBoxes
            ) ?: return false

            var patchedZeroSizedTailBox = false
            return try {
                raf.seek(subMdatStartOffset)
                raf.writeInt(subMdatSize.toInt())
                raf.write("mdat".toByteArray(Charsets.ISO_8859_1))
                for (p in encodedPayloads) {
                    raf.write(p.chunkBytes)
                }
                raf.write(updatedMoovBytes)
                val finalEnd = raf.filePointer
                raf.setLength(finalEnd)
                runCatching { raf.fd.sync() }

                if (!moovIsLastBox) {
                    if (tailBoxBeforeAppend != null && tailBoxBeforeAppend.rawSizeField == 0L) {
                        raf.seek(tailBoxBeforeAppend.offset)
                        raf.writeInt(tailBoxBeforeAppend.size.toInt())
                        patchedZeroSizedTailBox = true
                        runCatching { raf.fd.sync() }
                    }
                    // Atomically convert old head `moov` into a `free` skip box AFTER new tail moov is synced
                    raf.seek(moovBox.offset + 4L)
                    raf.write("free".toByteArray(Charsets.ISO_8859_1))
                    runCatching { raf.fd.sync() }
                }
                true
            } catch (_: Throwable) {
                runCatching {
                    if (moovIsLastBox) {
                        raf.seek(moovBox.offset)
                        raf.write(origMoovBytes)
                    } else if (patchedZeroSizedTailBox && tailBoxBeforeAppend != null) {
                        raf.seek(tailBoxBeforeAppend.offset)
                        raf.writeInt(0)
                    }
                    raf.setLength(origFileLen)
                }
                false
            }
        }
    }

    internal fun inspectMp4SubtitleTracks(mp4File: File): List<Mp4SubtitleTrackSummary> {
        if (!mp4File.exists() || mp4File.length() < 32L) return emptyList()
        RandomAccessFile(mp4File, "r").use { raf ->
            val len = raf.length()
            val topBoxes = scanTopLevelBoxes(raf, len) ?: return emptyList()
            val moov = topBoxes.lastOrNull { it.type == "moov" } ?: return emptyList()
            if (moov.size > MAX_SAFE_MOOV_BYTES) return emptyList()
            val moovBytes = ByteArray(moov.size.toInt())
            raf.seek(moov.offset)
            raf.readFully(moovBytes)

            val children = parseChildBoxes(moovBytes, moov.headerSize, moovBytes.size) ?: return emptyList()
            val out = ArrayList<Mp4SubtitleTrackSummary>()
            for (c in children) {
                if (c.type != "trak") continue
                val trakEnd = c.offsetInParent + c.size
                val trakChildren = parseChildBoxes(moovBytes, c.offsetInParent + c.headerSize, trakEnd) ?: continue

                var trackId = 0
                var enabledDefault = false
                val tkhd = trakChildren.firstOrNull { it.type == "tkhd" }
                if (tkhd != null) {
                    val body = tkhd.offsetInParent + tkhd.headerSize
                    val ver = moovBytes[body].toInt() and 0xFF
                    val flags = ((moovBytes[body + 1].toInt() and 0xFF) shl 16) or
                        ((moovBytes[body + 2].toInt() and 0xFF) shl 8) or
                        (moovBytes[body + 3].toInt() and 0xFF)
                    enabledDefault = (flags and 0x000001) != 0
                    trackId = if (ver == 1) readU32(moovBytes, body + 20).toInt() else readU32(moovBytes, body + 12).toInt()
                }

                var trackName = ""
                val udta = trakChildren.firstOrNull { it.type == "udta" }
                if (udta != null) {
                    val udtaChildren = parseChildBoxes(
                        moovBytes,
                        udta.offsetInParent + udta.headerSize,
                        udta.offsetInParent + udta.size
                    ).orEmpty()
                    val nameBox = udtaChildren.firstOrNull { it.type == "name" }
                    if (nameBox != null) {
                        val nbStart = nameBox.offsetInParent + nameBox.headerSize
                        val nbLen = (nameBox.size - nameBox.headerSize).coerceAtLeast(0)
                        trackName = String(moovBytes, nbStart, nbLen, Charsets.UTF_8)
                    }
                }

                val mdia = trakChildren.firstOrNull { it.type == "mdia" } ?: continue
                val mdiaChildren = parseChildBoxes(
                    moovBytes,
                    mdia.offsetInParent + mdia.headerSize,
                    mdia.offsetInParent + mdia.size
                ) ?: continue

                val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" } ?: continue
                val hdlrBody = hdlr.offsetInParent + hdlr.headerSize
                if (hdlrBody + 12 > hdlr.offsetInParent + hdlr.size) continue
                val handlerType = String(moovBytes, hdlrBody + 8, 4, Charsets.ISO_8859_1)
                if (handlerType != "sbtl" && handlerType != "text") continue

                var langCode = "und"
                val mdhd = mdiaChildren.firstOrNull { it.type == "mdhd" }
                if (mdhd != null) {
                    val mBody = mdhd.offsetInParent + mdhd.headerSize
                    val mVer = moovBytes[mBody].toInt() and 0xFF
                    val langOff = if (mVer == 1) mBody + 32 else mBody + 20
                    if (langOff + 2 <= mdhd.offsetInParent + mdhd.size) {
                        val packed = ((moovBytes[langOff].toInt() and 0xFF) shl 8) or
                            (moovBytes[langOff + 1].toInt() and 0xFF)
                        langCode = unpackIso639_2(packed)
                    }
                }

                val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: continue
                val minfChildren = parseChildBoxes(
                    moovBytes,
                    minf.offsetInParent + minf.headerSize,
                    minf.offsetInParent + minf.size
                ) ?: continue
                val stbl = minfChildren.firstOrNull { it.type == "stbl" } ?: continue
                val stblChildren = parseChildBoxes(
                    moovBytes,
                    stbl.offsetInParent + stbl.headerSize,
                    stbl.offsetInParent + stbl.size
                ) ?: continue

                var sampleEntryType = ""
                val stsd = stblChildren.firstOrNull { it.type == "stsd" }
                if (stsd != null) {
                    val entryOff = stsd.offsetInParent + stsd.headerSize + 8
                    if (entryOff + 8 <= stsd.offsetInParent + stsd.size) {
                        sampleEntryType = String(moovBytes, entryOff + 4, 4, Charsets.ISO_8859_1)
                    }
                }

                var sampleCount = 0
                val stsz = stblChildren.firstOrNull { it.type == "stsz" }
                if (stsz != null) {
                    val szBody = stsz.offsetInParent + stsz.headerSize
                    if (szBody + 12 <= stsz.offsetInParent + stsz.size) {
                        sampleCount = readU32(moovBytes, szBody + 8).toInt()
                    }
                }

                var firstChunkOffset = 0L
                val co64 = stblChildren.firstOrNull { it.type == "co64" }
                val stco = stblChildren.firstOrNull { it.type == "stco" }
                if (co64 != null) {
                    val cBody = co64.offsetInParent + co64.headerSize
                    if (cBody + 16 <= co64.offsetInParent + co64.size) {
                        firstChunkOffset = readU64(moovBytes, cBody + 8)
                    }
                } else if (stco != null) {
                    val cBody = stco.offsetInParent + stco.headerSize
                    if (cBody + 12 <= stco.offsetInParent + stco.size) {
                        firstChunkOffset = readU32(moovBytes, cBody + 8)
                    }
                }

                out.add(
                    Mp4SubtitleTrackSummary(
                        trackId = trackId,
                        handlerType = handlerType,
                        sampleEntryType = sampleEntryType,
                        languageIso639_2 = langCode,
                        trackName = trackName,
                        isEnabledDefault = enabledDefault,
                        sampleCount = sampleCount,
                        firstChunkOffset = firstChunkOffset
                    )
                )
            }
            return out
        }
    }

    private fun encodeTx3gSamples(cues: List<SubtitleCue>): EncodedTx3gPayload {
        val sampleBytesOut = ByteArrayOutputStream(cues.size * 48 + 16)
        val sizes = ArrayList<Int>(cues.size * 2 + 2)
        val deltas = ArrayList<Long>(cues.size * 2 + 2)
        var cursorMs = 0L

        fun appendEmptyGapSample(durationMs: Long) {
            if (durationMs <= 0L) return
            sampleBytesOut.write(0)
            sampleBytesOut.write(0)
            sizes.add(2)
            deltas.add(durationMs)
        }

        for (cue in cues) {
            if (cue.startMs > cursorMs) {
                appendEmptyGapSample(cue.startMs - cursorMs)
                cursorMs = cue.startMs
            }
            val durMs = (cue.endMs - cursorMs).coerceAtLeast(1L)
            val utf8 = truncateUtf8Safely(cue.text, MAX_TX3G_SAMPLE_TEXT_BYTES)
            sampleBytesOut.write((utf8.size ushr 8) and 0xFF)
            sampleBytesOut.write(utf8.size and 0xFF)
            sampleBytesOut.write(utf8)
            sizes.add(2 + utf8.size)
            deltas.add(durMs)
            cursorMs += durMs
        }

        // Trailing 1 ms empty sample clears the last subtitle line cleanly when speech ends
        appendEmptyGapSample(1L)
        cursorMs += 1L

        return EncodedTx3gPayload(
            chunkBytes = sampleBytesOut.toByteArray(),
            sampleSizes = sizes.toIntArray(),
            sampleDeltasMs = deltas.toLongArray(),
            totalDurationMs = cursorMs
        )
    }

    private fun truncateUtf8Safely(text: String, maxBytes: Int): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        var end = maxBytes
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return raw.copyOf(end)
    }

    private fun buildSubtitleTrakBox(
        trackId: Int,
        isDefaultEnabled: Boolean,
        tkhdDurationMovieTicks: Long,
        widthFixed1616: Long,
        heightFixed1616: Long,
        languageIso639_2: String,
        trackLabel: String,
        payload: EncodedTx3gPayload,
        chunkOffset: Long
    ): ByteArray {
        // 1. tkhd (version 0 or 1 depending on movie ticks)
        val useV1Tkhd = tkhdDurationMovieTicks > 0xFFFFFFFFL
        val tkhdFlags = if (isDefaultEnabled) 0x000003 else 0x000002
        val tkhdBox = buildBox("tkhd") { dos ->
            dos.writeInt(((if (useV1Tkhd) 1 else 0) shl 24) or tkhdFlags)
            if (useV1Tkhd) {
                dos.writeLong(0L) // creation_time
                dos.writeLong(0L) // modification_time
                dos.writeInt(trackId)
                dos.writeInt(0)
                dos.writeLong(tkhdDurationMovieTicks)
            } else {
                dos.writeInt(0) // creation_time
                dos.writeInt(0) // modification_time
                dos.writeInt(trackId)
                dos.writeInt(0)
                dos.writeInt(tkhdDurationMovieTicks.toInt())
            }
            dos.writeInt(0) // reserved[0]
            dos.writeInt(0) // reserved[1]
            dos.writeShort(-1) // layer = -1 (above video)
            dos.writeShort(2) // alternate_group = 2 (mutually exclusive subtitle group)
            dos.writeShort(0) // volume = 0
            dos.writeShort(0) // reserved
            // Identity 3x3 matrix
            dos.writeInt(0x00010000)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(0x00010000)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(0)
            dos.writeInt(0x40000000)
            dos.writeInt(widthFixed1616.toInt())
            dos.writeInt(heightFixed1616.toInt())
        }

        // 2. mdia -> mdhd + hdlr + minf
        val useV1Mdhd = payload.totalDurationMs > 0xFFFFFFFFL
        val mdhdBox = buildBox("mdhd") { dos ->
            dos.writeInt((if (useV1Mdhd) 1 else 0) shl 24)
            if (useV1Mdhd) {
                dos.writeLong(0L)
                dos.writeLong(0L)
                dos.writeInt(SUBTITLE_TIMESCALE.toInt())
                dos.writeLong(payload.totalDurationMs)
            } else {
                dos.writeInt(0)
                dos.writeInt(0)
                dos.writeInt(SUBTITLE_TIMESCALE.toInt())
                dos.writeInt(payload.totalDurationMs.toInt())
            }
            dos.writeShort(packIso639_2(languageIso639_2))
            dos.writeShort(0)
        }

        val labelBytes = trackLabel.toByteArray(Charsets.UTF_8)
        val hdlrBox = buildBox("hdlr") { dos ->
            dos.writeInt(0) // version & flags
            dos.writeInt(0) // pre_defined
            dos.write("sbtl".toByteArray(Charsets.ISO_8859_1))
            dos.writeInt(0) // reserved[0]
            dos.writeInt(0) // reserved[1]
            dos.writeInt(0) // reserved[2]
            dos.write(labelBytes)
            dos.writeByte(0) // null-terminated UTF-8 string
        }

        val nmhdBox = buildBox("nmhd") { dos ->
            dos.writeInt(0) // version & flags
        }

        val urlSelfBox = buildBox("url ") { dos ->
            dos.writeInt(0x00000001) // flags = 1 (self-contained media)
        }
        val drefBox = buildBox("dref") { dos ->
            dos.writeInt(0) // version & flags
            dos.writeInt(1) // entry_count = 1
            dos.write(urlSelfBox)
        }
        val dinfBox = buildBox("dinf") { dos ->
            dos.write(drefBox)
        }

        // Exact 53-byte tx3g SampleEntry body ("Sans-serif") matching Media3 Tx3gParser & 3GPP TS 26.245
        val fontNameBytes = "Sans-serif".toByteArray(Charsets.ISO_8859_1) // 10 bytes -> 30 + 13 + 10 = 53 bytes
        val ftabBox = buildBox("ftab") { dos ->
            dos.writeShort(1) // entry_count = 1
            dos.writeShort(1) // font_ID = 1
            dos.writeByte(fontNameBytes.size)
            dos.write(fontNameBytes)
        }
        val tx3gEntryBox = buildBox("tx3g") { dos ->
            // SampleEntry 8-byte header
            dos.writeInt(0)
            dos.writeShort(0)
            dos.writeShort(1) // data_reference_index = 1
            // 30-byte tx3g payload + 23-byte ftab = 53 bytes
            dos.writeInt(0) // displayFlags = 0
            dos.writeByte(1) // horizontal_justification = 1 (center)
            dos.writeByte(-1) // vertical_justification = -1 (bottom)
            dos.writeInt(0x00000000) // background_color_rgba = transparent
            // default_text_box (top, left, bottom, right = 0)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)
            dos.writeShort(0)
            // default_style (12 bytes)
            dos.writeShort(0) // startChar
            dos.writeShort(0) // endChar
            dos.writeShort(1) // font_ID = 1
            dos.writeByte(0) // face_style_flags = normal
            dos.writeByte(24) // font_size = 24
            dos.writeInt(0xFFFFFFFF.toInt()) // text_color_rgba = opaque white
            dos.write(ftabBox)
        }
        val stsdBox = buildBox("stsd") { dos ->
            dos.writeInt(0) // version & flags
            dos.writeInt(1) // entry_count = 1
            dos.write(tx3gEntryBox)
        }

        // Run-length compress stts entries (splitting any > Int.MAX_VALUE delta safely)
        val sttsRuns = ArrayList<Pair<Int, Int>>()
        for (rawDelta in payload.sampleDeltasMs) {
            val clampedDelta = rawDelta.coerceIn(0L, 0x7FFFFFFFL).toInt()
            val prev = sttsRuns.lastOrNull()
            if (prev != null && prev.second == clampedDelta) {
                sttsRuns[sttsRuns.lastIndex] = (prev.first + 1) to clampedDelta
            } else {
                sttsRuns.add(1 to clampedDelta)
            }
        }
        val sttsBox = buildBox("stts") { dos ->
            dos.writeInt(0)
            dos.writeInt(sttsRuns.size)
            for ((count, delta) in sttsRuns) {
                dos.writeInt(count)
                dos.writeInt(delta)
            }
        }

        val stscBox = buildBox("stsc") { dos ->
            dos.writeInt(0)
            dos.writeInt(1) // entry_count = 1 (all samples of this subtitle track live in 1 contiguous chunk)
            dos.writeInt(1) // first_chunk = 1
            dos.writeInt(payload.sampleSizes.size) // samples_per_chunk
            dos.writeInt(1) // sample_description_index = 1
        }

        val stszBox = buildBox("stsz") { dos ->
            dos.writeInt(0)
            dos.writeInt(0) // sample_size = 0 (variable per-sample sizes)
            dos.writeInt(payload.sampleSizes.size)
            for (sz in payload.sampleSizes) {
                dos.writeInt(sz)
            }
        }

        val co64Box = buildBox("co64") { dos ->
            dos.writeInt(0)
            dos.writeInt(1) // entry_count = 1
            dos.writeLong(chunkOffset)
        }

        val stblBox = buildBox("stbl") { dos ->
            dos.write(stsdBox)
            dos.write(sttsBox)
            dos.write(stscBox)
            dos.write(stszBox)
            dos.write(co64Box)
        }

        val minfBox = buildBox("minf") { dos ->
            dos.write(nmhdBox)
            dos.write(dinfBox)
            dos.write(stblBox)
        }

        val mdiaBox = buildBox("mdia") { dos ->
            dos.write(mdhdBox)
            dos.write(hdlrBox)
            dos.write(minfBox)
        }

        val nameBox = buildBox("name") { dos ->
            dos.write(labelBytes)
        }
        val udtaBox = buildBox("udta") { dos ->
            dos.write(nameBox)
        }

        return buildBox("trak") { dos ->
            dos.write(tkhdBox)
            dos.write(mdiaBox)
            dos.write(udtaBox)
        }
    }

    private class MoovMeta(
        val children: List<ChildBox>,
        val maxTrackId: Int,
        val movieTimescale: Long,
        val movieDurationTicks: Long,
        val videoWidthFixed1616: Long,
        val videoHeightFixed1616: Long
    )

    private fun inspectMoovChildren(moovBytes: ByteArray, moovHeaderSize: Int): MoovMeta? {
        val children = parseChildBoxes(moovBytes, moovHeaderSize, moovBytes.size) ?: return null
        if (children.none { it.type == "mvhd" } || children.none { it.type == "trak" }) return null

        var movieTimescale = 1000L
        var movieDuration = 0L
        var maxTrackId = 0
        var videoWFixed = 0L
        var videoHFixed = 0L

        for (c in children) {
            if (c.type == "mvhd") {
                val body = c.offsetInParent + c.headerSize
                if (body + 20 > c.offsetInParent + c.size) return null
                val ver = moovBytes[body].toInt() and 0xFF
                if (ver == 1) {
                    if (body + 32 > c.offsetInParent + c.size) return null
                    movieTimescale = readU32(moovBytes, body + 20)
                    movieDuration = readU64(moovBytes, body + 24)
                    val nextId = if (body + 112 <= c.offsetInParent + c.size) {
                        readU32(moovBytes, body + 108).toInt()
                    } else 0
                    if (nextId - 1 > maxTrackId) maxTrackId = nextId - 1
                } else {
                    movieTimescale = readU32(moovBytes, body + 12)
                    movieDuration = readU32(moovBytes, body + 16)
                    val nextId = if (body + 100 <= c.offsetInParent + c.size) readU32(moovBytes, body + 96).toInt() else 0
                    if (nextId - 1 > maxTrackId) maxTrackId = nextId - 1
                }
            } else if (c.type == "trak") {
                val tChildren = parseChildBoxes(moovBytes, c.offsetInParent + c.headerSize, c.offsetInParent + c.size)
                    ?: continue
                val tkhd = tChildren.firstOrNull { it.type == "tkhd" } ?: continue
                val body = tkhd.offsetInParent + tkhd.headerSize
                val tkEnd = tkhd.offsetInParent + tkhd.size
                if (body + 24 > tkEnd) continue
                val ver = moovBytes[body].toInt() and 0xFF
                val tid = if (ver == 1) readU32(moovBytes, body + 20).toInt() else readU32(moovBytes, body + 12).toInt()
                if (tid > maxTrackId) maxTrackId = tid
                val whOff = if (ver == 1) body + 88 else body + 76
                if (whOff + 8 <= tkEnd) {
                    val w = readU32(moovBytes, whOff)
                    val h = readU32(moovBytes, whOff + 4)
                    if (w > 0L && h > 0L && videoWFixed == 0L) {
                        videoWFixed = w
                        videoHFixed = h
                    }
                }
            }
        }
        if (maxTrackId <= 0) maxTrackId = children.count { it.type == "trak" }
        return MoovMeta(
            children = children,
            maxTrackId = maxTrackId,
            movieTimescale = movieTimescale,
            movieDurationTicks = movieDuration,
            videoWidthFixed1616 = videoWFixed,
            videoHeightFixed1616 = videoHFixed
        )
    }

    private fun rebuildMoovWithNewTraks(
        origMoovBytes: ByteArray,
        moovHeaderSize: Int,
        children: List<ChildBox>,
        nextTrackId: Int,
        newTrakBoxes: List<ByteArray>
    ): ByteArray? {
        val bodyLen = (origMoovBytes.size - moovHeaderSize) + newTrakBoxes.sumOf { it.size }
        val totalLen = 8L + bodyLen
        if (totalLen > Int.MAX_VALUE) return null

        val out = ByteArrayOutputStream(totalLen.toInt())
        val dos = DataOutputStream(out)
        dos.writeInt(totalLen.toInt())
        dos.write("moov".toByteArray(Charsets.ISO_8859_1))

        var insertedNewTraks = false
        val lastTrakIdx = children.indexOfLast { it.type == "trak" }

        for ((idx, child) in children.withIndex()) {
            val childBytes = origMoovBytes.copyOfRange(child.offsetInParent, child.offsetInParent + child.size)
            if (child.type == "mvhd") {
                val body = child.headerSize
                val ver = childBytes[body].toInt() and 0xFF
                val nextTrackOff = if (ver == 1) body + 108 else body + 96
                if (nextTrackOff + 4 <= childBytes.size) {
                    writeU32(childBytes, nextTrackOff, nextTrackId.toLong())
                }
            }
            dos.write(childBytes)
            if (idx == lastTrakIdx) {
                for (tb in newTrakBoxes) dos.write(tb)
                insertedNewTraks = true
            }
        }
        if (!insertedNewTraks) {
            for (tb in newTrakBoxes) dos.write(tb)
        }
        dos.flush()
        return out.toByteArray()
    }

    private fun scanTopLevelBoxes(raf: RandomAccessFile, fileLen: Long): List<TopLevelBox>? {
        val hdr = ByteArray(16)
        val out = ArrayList<TopLevelBox>(8)
        var pos = 0L
        while (pos + 8L <= fileLen) {
            raf.seek(pos)
            raf.readFully(hdr, 0, 8)
            val rawSize = readU32(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            if (type.any { it.code !in 0x20..0x7E }) return null

            val headerSize: Int
            val boxSize: Long
            when (rawSize) {
                1L -> {
                    if (pos + 16L > fileLen) return null
                    raf.readFully(hdr, 8, 8)
                    headerSize = 16
                    boxSize = readU64(hdr, 8)
                }
                0L -> {
                    headerSize = 8
                    boxSize = fileLen - pos
                }
                else -> {
                    headerSize = 8
                    boxSize = rawSize
                }
            }
            if (boxSize < headerSize || boxSize > fileLen - pos) return null
            out.add(TopLevelBox(pos, headerSize, boxSize, rawSize, type))
            pos += boxSize
        }
        return if (pos == fileLen && out.isNotEmpty()) out else null
    }

    private fun parseChildBoxes(buf: ByteArray, start: Int, end: Int): List<ChildBox>? {
        val out = ArrayList<ChildBox>()
        var pos = start
        while (pos + 8 <= end) {
            val rawSize = readU32(buf, pos)
            val type = String(buf, pos + 4, 4, Charsets.ISO_8859_1)
            val hdrSize: Int
            val boxSize: Long
            when (rawSize) {
                1L -> {
                    if (pos + 16 > end) return null
                    hdrSize = 16
                    boxSize = readU64(buf, pos + 8)
                }
                0L -> {
                    hdrSize = 8
                    boxSize = (end - pos).toLong()
                }
                else -> {
                    hdrSize = 8
                    boxSize = rawSize
                }
            }
            if (boxSize < hdrSize || boxSize > (end - pos).toLong() || boxSize > Int.MAX_VALUE) return null
            out.add(ChildBox(pos, hdrSize, boxSize.toInt(), type))
            pos += boxSize.toInt()
        }
        return if (pos == end) out else null
    }

    private inline fun buildBox(type: String, block: (DataOutputStream) -> Unit): ByteArray {
        val bodyBaos = ByteArrayOutputStream(128)
        val bodyDos = DataOutputStream(bodyBaos)
        block(bodyDos)
        bodyDos.flush()
        val body = bodyBaos.toByteArray()
        val out = ByteArrayOutputStream(8 + body.size)
        val dos = DataOutputStream(out)
        dos.writeInt(8 + body.size)
        dos.write(type.toByteArray(Charsets.ISO_8859_1))
        dos.write(body)
        dos.flush()
        return out.toByteArray()
    }

    internal fun packIso639_2(code: String): Int {
        val norm = code.trim().lowercase().let {
            if (it.length == 3 && it.all { ch -> ch in 'a'..'z' }) it else "und"
        }
        val c1 = (norm[0].code - 0x60) and 0x1F
        val c2 = (norm[1].code - 0x60) and 0x1F
        val c3 = (norm[2].code - 0x60) and 0x1F
        return (c1 shl 10) or (c2 shl 5) or c3
    }

    internal fun unpackIso639_2(packed: Int): String {
        val c1 = ((packed ushr 10) and 0x1F) + 0x60
        val c2 = ((packed ushr 5) and 0x1F) + 0x60
        val c3 = (packed and 0x1F) + 0x60
        if (c1 !in 'a'.code..'z'.code || c2 !in 'a'.code..'z'.code || c3 !in 'a'.code..'z'.code) {
            return "und"
        }
        return charArrayOf(c1.toChar(), c2.toChar(), c3.toChar()).concatToString()
    }

    private fun readU32(buf: ByteArray, off: Int): Long {
        return ((buf[off].toLong() and 0xFFL) shl 24) or
            ((buf[off + 1].toLong() and 0xFFL) shl 16) or
            ((buf[off + 2].toLong() and 0xFFL) shl 8) or
            (buf[off + 3].toLong() and 0xFFL)
    }

    private fun readU64(buf: ByteArray, off: Int): Long {
        return (readU32(buf, off) shl 32) or readU32(buf, off + 4)
    }

    private fun writeU32(buf: ByteArray, off: Int, value: Long) {
        buf[off] = ((value ushr 24) and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 3] = (value and 0xFFL).toByte()
    }
}
