package com.jinbit.fastvideo.net

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import java.io.EOFException

/**
 * Media3 DataSource + HlsExtractorFactory that seamlessly handles:
 * 1. Full anti-hotlink headers (Referer, Origin, Cookie, User-Agent)
 * 2. HLS segments disguised with image extensions (.jpeg/.jpg/.png/.webp/.gif/.ico)
 * 3. Fake image header bytes prepended ahead of MPEG-TS 0x47 sync bytes
 */
@OptIn(UnstableApi::class)
object StreamingMediaSupport {

    private val DISGUISED_IMAGE_EXT = Regex("\\.(jpe?g|png|gif|bmp|webp|ico)(\\?.*)?$", RegexOption.IGNORE_CASE)

    fun buildDataSourceFactory(headers: Map<String, String>): DataSource.Factory {
        val okFactory = OkHttpDataSource.Factory(HttpClients.shared)
            .setUserAgent(headers["User-Agent"] ?: HttpClients.DEFAULT_UA)
            .setDefaultRequestProperties(headers.filterValues { it.isNotBlank() })

        return DataSource.Factory {
            TsSanitizingDataSource(okFactory.createDataSource())
        }
    }

    fun buildHlsExtractorFactory(): HlsExtractorFactory {
        val flags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
        val delegate = DefaultHlsExtractorFactory(flags, true)

        return object : HlsExtractorFactory {
            override fun createExtractor(
                uri: Uri,
                format: Format,
                muxedCaptionFormats: MutableList<Format>?,
                timestampAdjuster: TimestampAdjuster,
                responseHeaders: MutableMap<String, MutableList<String>>,
                sniffingExtractorInput: ExtractorInput,
                playerId: PlayerId
            ): HlsMediaChunkExtractor {
                val urlStr = uri.toString()
                val effectiveUri: Uri
                val effectiveHeaders: MutableMap<String, MutableList<String>>
                if (DISGUISED_IMAGE_EXT.containsMatchIn(urlStr)) {
                    effectiveUri = Uri.parse("$urlStr.ts")
                    effectiveHeaders = HashMap(responseHeaders)
                    effectiveHeaders["Content-Type"] = mutableListOf("video/mp2t")
                    effectiveHeaders.remove("content-type")
                } else {
                    effectiveUri = uri
                    effectiveHeaders = responseHeaders
                }
                return delegate.createExtractor(
                    effectiveUri,
                    format,
                    muxedCaptionFormats,
                    timestampAdjuster,
                    effectiveHeaders,
                    sniffingExtractorInput,
                    playerId
                )
            }
        }
    }

    private class TsSanitizingDataSource(
        private val upstream: DataSource
    ) : DataSource {
        private var peekBuffer: ByteArray? = null
        private var peekPos = 0
        private var peekLimit = 0

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            peekBuffer = null
            peekPos = 0
            peekLimit = 0
            val len = upstream.open(dataSpec)
            val path = dataSpec.uri.path.orEmpty().lowercase()
            val shouldInspect = dataSpec.position == 0L &&
                !path.endsWith(".m3u8") &&
                !path.endsWith(".mpd") &&
                !path.endsWith(".key") &&
                !path.endsWith(".mp4") &&
                !path.endsWith(".m4s") &&
                !path.endsWith(".m4a") &&
                !path.endsWith(".m4v") &&
                !path.endsWith(".cmfv") &&
                !path.endsWith(".cmfa") &&
                !path.endsWith(".aac") &&
                !path.endsWith(".mp3")

            if (shouldInspect) {
                val buf = ByteArray(8192)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val r = upstream.read(buf, totalRead, buf.size - totalRead)
                    if (r == C.RESULT_END_OF_INPUT || r <= 0) break
                    totalRead += r
                    if (totalRead >= 188 * 4) break
                }
                if (totalRead > 0) {
                    val skip = MpegTsSanitizer.findTsStartOffset(buf, totalRead)
                    peekBuffer = buf
                    peekPos = skip
                    peekLimit = totalRead
                    if (len != C.LENGTH_UNSET.toLong() && skip > 0) {
                        return (len - skip).coerceAtLeast(0L)
                    }
                }
            }
            return len
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val pb = peekBuffer
            if (pb != null && peekPos < peekLimit) {
                val avail = minOf(length, peekLimit - peekPos)
                System.arraycopy(pb, peekPos, buffer, offset, avail)
                peekPos += avail
                if (peekPos >= peekLimit) {
                    peekBuffer = null
                }
                return avail
            }
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): MutableMap<String, MutableList<String>> = upstream.responseHeaders

        override fun close() {
            peekBuffer = null
            upstream.close()
        }
    }

    /**
     * Progressive [ExtractorsFactory] that plays standard MP4/MKV/WebM/FLV files at zero copy overhead
     * while transparently unpacking legacy MP4 `mp4a` samples that contain concatenated ADTS AAC frames.
     */
    fun buildProgressiveExtractorsFactory(): ExtractorsFactory {
        val delegate = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        return object : ExtractorsFactory {
            override fun createExtractors(): Array<Extractor> =
                wrapMp4Extractors(delegate.createExtractors())

            override fun createExtractors(
                uri: Uri,
                responseHeaders: Map<String, List<String>>
            ): Array<Extractor> =
                wrapMp4Extractors(delegate.createExtractors(uri, responseHeaders))
        }
    }

    private fun wrapMp4Extractors(raw: Array<Extractor>): Array<Extractor> =
        Array(raw.size) { idx ->
            val ext = raw[idx]
            if (ext is Mp4Extractor) AdtsSafeMp4Extractor(ext) else ext
        }

    private class AdtsSafeMp4Extractor(
        private val delegate: Mp4Extractor
    ) : Extractor {
        private val audioWrappers = ArrayList<AdtsUnpackingTrackOutput>(2)

        override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

        override fun init(output: ExtractorOutput) {
            audioWrappers.clear()
            delegate.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val downstream = output.track(id, type)
                    if (type != C.TRACK_TYPE_AUDIO) return downstream
                    return AdtsUnpackingTrackOutput(downstream).also { audioWrappers.add(it) }
                }

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
            })
        }

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
            delegate.read(input, seekPosition)

        override fun seek(position: Long, timeUs: Long) {
            for (w in audioWrappers) w.onSeek()
            delegate.seek(position, timeUs)
        }

        override fun release() {
            audioWrappers.clear()
            delegate.release()
        }
    }

    private class AdtsUnpackingTrackOutput(
        private val downstream: TrackOutput
    ) : TrackOutput {
        private enum class Mode { UNDECIDED, PASSTHROUGH, UNPACK_ADTS }

        private var mode = Mode.UNDECIDED
        private var pendingFormat: Format? = null
        private var formatDispatched = false
        private var buf = ByteArray(16 * 1024)
        private var bufLen = 0
        private val scratchPba = ParsableByteArray()

        fun onSeek() {
            if (mode != Mode.PASSTHROUGH) {
                bufLen = 0
            }
        }

        private fun ensureCapacity(extra: Int) {
            val needed = bufLen + extra
            if (needed <= buf.size) return
            var cap = buf.size * 2
            while (cap < needed) cap *= 2
            buf = buf.copyOf(cap)
        }

        override fun format(format: Format) {
            if (format.sampleMimeType != MimeTypes.AUDIO_AAC) {
                mode = Mode.PASSTHROUGH
                formatDispatched = true
                downstream.format(format)
                return
            }
            if (mode == Mode.PASSTHROUGH) {
                formatDispatched = true
                downstream.format(format)
            } else {
                pendingFormat = format
                formatDispatched = false
            }
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            if (mode == Mode.PASSTHROUGH) {
                return downstream.sampleData(input, length, allowEndOfInput, sampleDataPart)
            }
            ensureCapacity(length)
            val r = input.read(buf, bufLen, length)
            if (r == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            bufLen += r
            return r
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (mode == Mode.PASSTHROUGH) {
                downstream.sampleData(data, length, sampleDataPart)
                return
            }
            ensureCapacity(length)
            data.readBytes(buf, bufLen, length)
            bufLen += length
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {
            if (mode == Mode.PASSTHROUGH) {
                downstream.sampleMetadata(timeUs, flags, size, offset, cryptoData)
                return
            }
            if (size <= 0) {
                bufLen = offset.coerceIn(0, bufLen)
                return
            }

            val sampleStart = (bufLen - size - offset).coerceAtLeast(0)
            val safeSize = size.coerceAtMost(bufLen - sampleStart)
            val baseTimeUs = if (timeUs != C.TIME_UNSET && timeUs >= 0L) timeUs else 0L

            val split = if (cryptoData == null && safeSize >= 7) {
                AdtsAacSanitizer.splitAdtsFrames(buf, sampleStart, safeSize, baseTimeUs)
            } else null

            if (mode == Mode.UNDECIDED) {
                if (split != null) {
                    mode = Mode.UNPACK_ADTS
                } else {
                    mode = Mode.PASSTHROUGH
                    if (!formatDispatched) {
                        pendingFormat?.let { downstream.format(it) }
                        formatDispatched = true
                    }
                    if (safeSize > 0) {
                        scratchPba.reset(buf, sampleStart + safeSize)
                        scratchPba.position = sampleStart
                        downstream.sampleData(scratchPba, safeSize)
                    }
                    if (offset > 0 && sampleStart + safeSize + offset <= bufLen) {
                        val tailStart = sampleStart + safeSize
                        scratchPba.reset(buf, tailStart + offset)
                        scratchPba.position = tailStart
                        downstream.sampleData(scratchPba, offset)
                    }
                    bufLen = 0
                    downstream.sampleMetadata(timeUs, flags, safeSize, offset, cryptoData)
                    return
                }
            }

            if (split != null) {
                if (!formatDispatched) {
                    val baseFmt = pendingFormat ?: Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
                    val cleanFmt = baseFmt.buildUpon()
                        .setSampleMimeType(MimeTypes.AUDIO_AAC)
                        .setSampleRate(split.config.sampleRate)
                        .setChannelCount(split.config.channelCount)
                        .setInitializationData(listOf(split.config.csd0))
                        .build()
                    downstream.format(cleanFmt)
                    formatDispatched = true
                }
                for (frame in split.frames) {
                    scratchPba.reset(buf, frame.offset + frame.length)
                    scratchPba.position = frame.offset
                    downstream.sampleData(scratchPba, frame.length)
                    downstream.sampleMetadata(frame.ptsUs, C.BUFFER_FLAG_KEY_FRAME, frame.length, 0, null)
                }
            } else if (safeSize > 0) {
                if (!formatDispatched) {
                    pendingFormat?.let { downstream.format(it) }
                    formatDispatched = true
                }
                scratchPba.reset(buf, sampleStart + safeSize)
                scratchPba.position = sampleStart
                downstream.sampleData(scratchPba, safeSize)
                downstream.sampleMetadata(timeUs, flags, safeSize, 0, cryptoData)
            }

            if (offset > 0 && bufLen >= offset) {
                System.arraycopy(buf, bufLen - offset, buf, 0, offset)
                bufLen = offset
            } else {
                bufLen = 0
            }
        }
    }
}
