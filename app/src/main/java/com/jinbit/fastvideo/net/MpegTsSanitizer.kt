package com.jinbit.fastvideo.net

/**
 * Utilities for handling disguised HLS MPEG-TS segments (such as `.jpeg`/`.png` extensions
 * or fake image headers prepended before the first 0x47 MPEG-TS sync byte) and reading
 * exact 90kHz PES presentation timestamps to guarantee zero A/V sync drift during MP4 muxing.
 */
object MpegTsSanitizer {

    const val TS_PACKET_SIZE = 188
    private const val SYNC_BYTE: Byte = 0x47

    /**
     * Returns the byte offset where valid 188-byte MPEG-TS packets start.
     * Returns 0 if already aligned at 0 or if data is not MPEG-TS (e.g., fMP4 / MP4 / M3U8).
     */
    fun findTsStartOffset(data: ByteArray, length: Int = data.size): Int {
        val cap = minOf(length, data.size)
        if (cap < TS_PACKET_SIZE * 2) return 0
        // Do not strip #EXTM3U playlists or MP4/fMP4 ('ftyp' / 'styp' / 'moof' at offset 4)
        if (data[0] == '#'.code.toByte()) return 0
        if (cap >= 8) {
            val box = String(data, 4, 4, Charsets.ISO_8859_1)
            if (box == "ftyp" || box == "styp" || box == "moof" || box == "mdat" ||
                box == "sidx" || box == "emsg" || box == "moov" || box == "free"
            ) {
                return 0
            }
        }
        // Guard against disguised GIF headers ("GIF87a" / "GIF89a") whose leading 'G' == 0x47 == SYNC_BYTE!
        val startsWithGifHeader = cap >= 6 &&
            data[0] == 'G'.code.toByte() &&
            data[1] == 'I'.code.toByte() &&
            data[2] == 'F'.code.toByte() &&
            data[3] == '8'.code.toByte() &&
            (data[4] == '7'.code.toByte() || data[4] == '9'.code.toByte()) &&
            data[5] == 'a'.code.toByte()

        if (!startsWithGifHeader &&
            data[0] == SYNC_BYTE &&
            data[TS_PACKET_SIZE] == SYNC_BYTE &&
            (cap < TS_PACKET_SIZE * 3 || data[TS_PACKET_SIZE * 2] == SYNC_BYTE)
        ) {
            return 0
        }

        if (cap >= TS_PACKET_SIZE * 3) {
            val maxScan3 = minOf(cap - TS_PACKET_SIZE * 3, 8192)
            for (i in 1..maxScan3) {
                if (data[i] == SYNC_BYTE &&
                    data[i + TS_PACKET_SIZE] == SYNC_BYTE &&
                    data[i + TS_PACKET_SIZE * 2] == SYNC_BYTE
                ) {
                    return i
                }
            }
        }
        val maxScan2 = minOf(cap - TS_PACKET_SIZE * 2, 8192)
        if (maxScan2 >= 1) {
            for (i in 1..maxScan2) {
                if (data[i] == SYNC_BYTE && data[i + TS_PACKET_SIZE] == SYNC_BYTE) {
                    return i
                }
            }
        }
        return 0
    }

    /**
     * Trims any trailing `< 188`-byte partial packet or disguised tail padding on verified MPEG-TS
     * payloads so concatenated 64-segment `.pack` runs and memory slices never lose 188-byte sync.
     */
    fun alignedSegmentLength(
        data: ByteArray,
        offset: Int,
        rawLength: Int = data.size - offset,
        isFmp4: Boolean = false,
        isAudioOnly: Boolean = false
    ): Int {
        val avail = minOf(rawLength, data.size - offset).coerceAtLeast(0)
        if (isFmp4 || isAudioOnly || avail < TS_PACKET_SIZE * 2) return avail
        if (data[offset] == SYNC_BYTE && data[offset + TS_PACKET_SIZE] == SYNC_BYTE) {
            val aligned = (avail / TS_PACKET_SIZE) * TS_PACKET_SIZE
            if (aligned >= TS_PACKET_SIZE) return aligned
        }
        return avail
    }

    data class SegmentFirstPts(
        val firstVideoPtsUs: Long?,
        val firstAudioPtsUs: Long?
    )

    /**
     * Parses raw 188-byte MPEG-TS packets starting at [offset] to extract the first Video PES PTS
     * and first Audio PES PTS in microseconds (from 33-bit 90kHz PTS).
     */
    fun extractFirstPtsUs(data: ByteArray, offset: Int = 0, limit: Int = data.size): SegmentFirstPts {
        var pmtPid = -1
        val videoPids = HashSet<Int>()
        val audioPids = HashSet<Int>()
        var firstVideoPtsUs: Long? = null
        var firstAudioPtsUs: Long? = null

        var pos = offset.coerceAtLeast(0)
        val end = minOf(limit, data.size) - TS_PACKET_SIZE
        while (pos <= end) {
            if (data[pos] != SYNC_BYTE) {
                // Re-sync if needed
                pos++
                continue
            }
            val b1 = data[pos + 1].toInt() and 0xFF
            val b2 = data[pos + 2].toInt() and 0xFF
            val b3 = data[pos + 3].toInt() and 0xFF

            val pusi = (b1 and 0x40) != 0
            val pid = ((b1 and 0x1F) shl 8) or b2
            val adaptationCtrl = (b3 ushr 4) and 0x03
            val hasPayload = (adaptationCtrl and 0x01) != 0
            if (!hasPayload) {
                pos += TS_PACKET_SIZE
                continue
            }

            var payloadPos = pos + 4
            if ((adaptationCtrl and 0x02) != 0) {
                val adaptLen = data[payloadPos].toInt() and 0xFF
                payloadPos += 1 + adaptLen
            }
            if (payloadPos >= pos + TS_PACKET_SIZE) {
                pos += TS_PACKET_SIZE
                continue
            }

            if (pid == 0 && pusi) {
                // PAT
                val pointer = data[payloadPos].toInt() and 0xFF
                val secPos = payloadPos + 1 + pointer
                if (secPos + 12 <= pos + TS_PACKET_SIZE && (data[secPos].toInt() and 0xFF) == 0x00) {
                    val secLen = ((data[secPos + 1].toInt() and 0x0F) shl 8) or (data[secPos + 2].toInt() and 0xFF)
                    val progEnd = minOf(secPos + 3 + secLen - 4, pos + TS_PACKET_SIZE)
                    var p = secPos + 8
                    while (p + 4 <= progEnd) {
                        val progNum = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
                        val progPid = ((data[p + 2].toInt() and 0x1F) shl 8) or (data[p + 3].toInt() and 0xFF)
                        if (progNum != 0) {
                            pmtPid = progPid
                            break
                        }
                        p += 4
                    }
                }
            } else if (pid == pmtPid && pmtPid > 0 && pusi) {
                // PMT
                val pointer = data[payloadPos].toInt() and 0xFF
                val secPos = payloadPos + 1 + pointer
                if (secPos + 12 <= pos + TS_PACKET_SIZE && (data[secPos].toInt() and 0xFF) == 0x02) {
                    val secLen = ((data[secPos + 1].toInt() and 0x0F) shl 8) or (data[secPos + 2].toInt() and 0xFF)
                    val progInfoLen = ((data[secPos + 10].toInt() and 0x0F) shl 8) or (data[secPos + 11].toInt() and 0xFF)
                    val esEnd = minOf(secPos + 3 + secLen - 4, pos + TS_PACKET_SIZE)
                    var p = secPos + 12 + progInfoLen
                    while (p + 5 <= esEnd) {
                        val streamType = data[p].toInt() and 0xFF
                        val esPid = ((data[p + 1].toInt() and 0x1F) shl 8) or (data[p + 2].toInt() and 0xFF)
                        val esInfoLen = ((data[p + 3].toInt() and 0x0F) shl 8) or (data[p + 4].toInt() and 0xFF)
                        when (streamType) {
                            0x1B, 0x24, 0x02, 0x10 -> videoPids.add(esPid) // H.264, HEVC, MPEG2, MPEG4
                            0x0F, 0x11, 0x03, 0x04, 0x81 -> audioPids.add(esPid) // AAC, LATM, MP3, AC3
                        }
                        p += 5 + esInfoLen
                    }
                }
            } else if (pusi && payloadPos + 14 <= pos + TS_PACKET_SIZE) {
                // PES start code 00 00 01 + MPEG-2 PES optional header validation ('10' marker & header_data_length >= 5)
                if (data[payloadPos] == 0.toByte() &&
                    data[payloadPos + 1] == 0.toByte() &&
                    data[payloadPos + 2] == 1.toByte()
                ) {
                    val streamId = data[payloadPos + 3].toInt() and 0xFF
                    val hasOptionalPesHeader = streamId != 0xBC && streamId != 0xBE && streamId != 0xBF &&
                        streamId !in 0xF0..0xF2 && streamId != 0xF8 && streamId != 0xFF
                    val flags1 = data[payloadPos + 6].toInt() and 0xFF
                    val flags2 = data[payloadPos + 7].toInt() and 0xFF
                    val pesHdrLen = data[payloadPos + 8].toInt() and 0xFF
                    val ptsFlag = hasOptionalPesHeader && ((flags1 and 0xC0) == 0x80) && ((flags2 and 0x80) != 0) && pesHdrLen >= 5
                    if (ptsFlag) {
                        val pts90k = parsePts33(data, payloadPos + 9)
                        val ptsUs = (pts90k * 1_000_000L) / 90_000L
                        val isVideo = pid in videoPids || (videoPids.isEmpty() && (streamId in 0xE0..0xEF))
                        val isAudio = pid in audioPids || (audioPids.isEmpty() && (streamId in 0xC0..0xDF))
                        if (isVideo && firstVideoPtsUs == null) {
                            firstVideoPtsUs = ptsUs
                        } else if (isAudio && firstAudioPtsUs == null) {
                            firstAudioPtsUs = ptsUs
                        }
                        if (firstVideoPtsUs != null && firstAudioPtsUs != null) {
                            return SegmentFirstPts(firstVideoPtsUs, firstAudioPtsUs)
                        }
                    }
                }
            }
            pos += TS_PACKET_SIZE
        }
        return SegmentFirstPts(firstVideoPtsUs, firstAudioPtsUs)
    }

    enum class PayloadVerdict {
        VALID,
        FAKE_TEXT_OR_WAF,
        CORRUPT_BINARY
    }

    /**
     * Validates decrypted media segment bytes before persisting or packing into a 64-segment volume.
     * Catches HTTP-200 HTML/JSON anti-leech pages (`FAKE_TEXT_OR_WAF`) and truncated/corrupt payloads (`CORRUPT_BINARY`).
     */
    fun inspectSegmentPayload(
        data: ByteArray,
        offset: Int = 0,
        isFmp4: Boolean = false,
        isAudioOnly: Boolean = false
    ): PayloadVerdict {
        val len = data.size - offset
        if (len <= 0) return PayloadVerdict.CORRUPT_BINARY

        if (looksLikeTextOrWafPage(data, offset, len)) {
            return PayloadVerdict.FAKE_TEXT_OR_WAF
        }

        if (isFmp4) {
            if (len < 16) return PayloadVerdict.CORRUPT_BINARY
            return if (hasValidIsoBmffBoxHeader(data, offset, len)) {
                PayloadVerdict.VALID
            } else {
                PayloadVerdict.CORRUPT_BINARY
            }
        }

        if (isAudioOnly) {
            if (len < 16) return PayloadVerdict.CORRUPT_BINARY
            // Accept MPEG-TS, ID3v2-tagged AAC/MP3, raw ADTS AAC, AC-3, or fMP4 audio
            if (len >= TS_PACKET_SIZE && data[offset] == SYNC_BYTE &&
                (len < TS_PACKET_SIZE * 2 || data[offset + TS_PACKET_SIZE] == SYNC_BYTE)
            ) {
                return PayloadVerdict.VALID
            }
            val b0 = data[offset].toInt() and 0xFF
            val b1 = data[offset + 1].toInt() and 0xFF
            val b2 = data[offset + 2].toInt() and 0xFF
            if (b0 == 'I'.code && b1 == 'D'.code && b2 == '3'.code) return PayloadVerdict.VALID
            if (b0 == 0xFF && (b1 and 0xF0) == 0xF0) return PayloadVerdict.VALID
            if (b0 == 0x0B && b1 == 0x77) return PayloadVerdict.VALID
            if (hasValidIsoBmffBoxHeader(data, offset, len)) return PayloadVerdict.VALID
            return PayloadVerdict.CORRUPT_BINARY
        }

        // Standard video / muxed MPEG-TS (also accept self-initializing MP4/fMP4 boxes)
        if (len >= TS_PACKET_SIZE && data[offset] == SYNC_BYTE) {
            if (len < TS_PACKET_SIZE * 2 || data[offset + TS_PACKET_SIZE] == SYNC_BYTE) {
                if (len < TS_PACKET_SIZE * 3 || data[offset + TS_PACKET_SIZE * 2] == SYNC_BYTE) {
                    return PayloadVerdict.VALID
                }
            }
        }
        if (len >= 16 && hasValidIsoBmffBoxHeader(data, offset, len)) {
            return PayloadVerdict.VALID
        }
        return PayloadVerdict.CORRUPT_BINARY
    }

    private fun looksLikeTextOrWafPage(data: ByteArray, offset: Int, len: Int): Boolean {
        var p = offset
        val limit = offset + minOf(len, 96)
        while (p < limit && (data[p] == ' '.code.toByte() || data[p] == '\t'.code.toByte() ||
                data[p] == '\r'.code.toByte() || data[p] == '\n'.code.toByte() ||
                (p + 2 < limit && (data[p].toInt() and 0xFF) == 0xEF &&
                    (data[p + 1].toInt() and 0xFF) == 0xBB && (data[p + 2].toInt() and 0xFF) == 0xBF))
        ) {
            if ((data[p].toInt() and 0xFF) == 0xEF) p += 3 else p++
        }
        val rem = (offset + len) - p
        if (rem <= 0) return false
        val head = String(data, p, minOf(rem, 64), Charsets.ISO_8859_1).lowercase()
        return head.startsWith("<!doctype") ||
            head.startsWith("<html") ||
            head.startsWith("<head") ||
            head.startsWith("<body") ||
            head.startsWith("<script") ||
            head.startsWith("<?xml") ||
            head.startsWith("<error") ||
            head.startsWith("{\"error") ||
            head.startsWith("{\"code") ||
            head.startsWith("{\"status") ||
            head.startsWith("{\"msg") ||
            head.startsWith("access denied") ||
            head.startsWith("403 forbidden") ||
            head.startsWith("#extm3u")
    }

    private fun hasValidIsoBmffBoxHeader(data: ByteArray, offset: Int, len: Int): Boolean {
        if (len < 8) return false
        for (i in 4..7) {
            val c = data[offset + i].toInt() and 0xFF
            if (c !in 0x20..0x7E) return false
        }
        val box = String(data, offset + 4, 4, Charsets.ISO_8859_1)
        return box == "ftyp" || box == "styp" || box == "moof" || box == "mdat" ||
            box == "sidx" || box == "emsg" || box == "moov" || box == "free" ||
            box == "prft" || box == "uuid" || box == "skip"
    }

    private fun parsePts33(b: ByteArray, off: Int): Long {
        val p0 = (b[off].toLong() ushr 1) and 0x07L
        val p1 = b[off + 1].toLong() and 0xFFL
        val p2 = (b[off + 2].toLong() ushr 1) and 0x7FL
        val p3 = b[off + 3].toLong() and 0xFFL
        val p4 = (b[off + 4].toLong() ushr 1) and 0x7FL
        return (p0 shl 30) or (p1 shl 22) or (p2 shl 15) or (p3 shl 7) or p4
    }
}
