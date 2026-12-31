package com.jinbit.fastvideo.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.jinbit.fastvideo.subtitle.SubtitleDownloader
import com.jinbit.fastvideo.subtitle.SubtitleParser
import com.jinbit.fastvideo.subtitle.SubtitleTrackSpec
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * Self-contained subtitle track & UI controller for [PlayerActivity]:
 * 1. Configures [PlayerView.subtitleView] for cinema-grade white text with dark outline and
 *    zero opaque black background box.
 * 2. Merges external online `.vtt`/`.srt`/`.ass`/HLS/inline-blob subtitle streams and local
 *    same-folder companion `.srt`/`.vtt`/`.ass` files alongside embedded MP4 `tx3g` tracks.
 * 3. Keeps the top-bar `字幕` button hidden (`View.GONE`) when a video has no subtitle tracks;
 *    auto-enables the preferred Chinese track on first load; single-tap toggles 1-track videos
 *    and opens an in-hierarchy dark translucent menu for multi-language videos.
 */
@OptIn(UnstableApi::class)
class PlayerSubtitleController(
    private val context: Context,
    private val playerView: PlayerView,
    private val onFlashHud: (String) -> Unit,
    private val onCancelAutoHide: () -> Unit,
    private val onScheduleAutoHide: () -> Unit
) {

    private data class DiscoveredTextTrack(
        val group: TrackGroup,
        val trackIndex: Int,
        val label: String,
        val chineseScore: Int,
        val isSelected: Boolean
    )

    val buttonView: TextView = TextView(context).apply {
        text = tr("字幕", "CC")
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setPadding(dp(11), dp(6), dp(11), dp(6))
        background = roundedStrokeBg("#B8101815", "#22E58A", 16f, dp(1))
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setOnClickListener { onSubtitleButtonClicked() }
    }

    val menuScrimView: FrameLayout
    private val menuColumn: LinearLayout

    private var boundPlayer: ExoPlayer? = null
    private var externalSpecs: List<SubtitleTrackSpec> = emptyList()
    private var discoveredTracks: List<DiscoveredTextTrack> = emptyList()
    private var subtitlesEnabled: Boolean = true
    private var didAutoSelectForCurrentItem: Boolean = false
    private var lastSelectedTrackKey: String? = null
    private var lastSelectedTrackLabel: String? = null
    private var needsSelectionRestoreOnNewPlayer: Boolean = false
    private val subtitleParserFactory = DefaultSubtitleParserFactory()

    init {
        configureSubtitleViewAppearance(context.resources.configuration.orientation)

        menuScrimView = FrameLayout(context).apply {
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                visibility = View.GONE
                onScheduleAutoHide()
            }
        }
        menuColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedStrokeBg("#F214191F", "#38FFFFFF", 12f, dp(1))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            isClickable = true
        }
        menuScrimView.addView(
            menuColumn,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(54)
                rightMargin = dp(96)
            }
        )
    }

    val isMenuVisible: Boolean
        get() = menuScrimView.visibility == View.VISIBLE

    fun hideMenu() {
        if (menuScrimView.visibility == View.VISIBLE) {
            menuScrimView.visibility = View.GONE
        }
    }

    fun configureSubtitleViewAppearance(orientation: Int) {
        val sv = playerView.subtitleView ?: return
        sv.setApplyEmbeddedStyles(false)
        sv.setApplyEmbeddedFontSizes(false)
        val style = CaptionStyleCompat(
            Color.WHITE,
            Color.TRANSPARENT,
            Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            0xEE000000.toInt(),
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        )
        sv.setStyle(style)
        val sp = if (orientation == Configuration.ORIENTATION_PORTRAIT) 16.5f else 19.5f
        sv.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        sv.setBottomPaddingFraction(if (orientation == Configuration.ORIENTATION_PORTRAIT) 0.10f else 0.075f)
        sv.setViewType(SubtitleView.VIEW_TYPE_CANVAS)
    }

    fun updateOrientationPadding(isPortrait: Boolean) {
        val padH = if (isPortrait) dp(9) else dp(11)
        buttonView.setPadding(padH, dp(6), padH, dp(6))
        configureSubtitleViewAppearance(
            if (isPortrait) Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
        )
    }

    fun setExternalOnlineSubtitles(specs: List<SubtitleTrackSpec>) {
        externalSpecs = SubtitleTrackSpec.sortPreferredFirst(specs)
    }

    fun resetForNewMediaItem(targetPlayer: ExoPlayer? = boundPlayer) {
        hideMenu()
        discoveredTracks = emptyList()
        didAutoSelectForCurrentItem = false
        subtitlesEnabled = true
        lastSelectedTrackKey = null
        lastSelectedTrackLabel = null
        needsSelectionRestoreOnNewPlayer = false
        buttonView.visibility = View.GONE
        if (targetPlayer != null) {
            targetPlayer.trackSelectionParameters = targetPlayer.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .build()
        }
    }

    /**
     * Attaches external online [SubtitleTrackSpec]s or local companion `.srt`/`.vtt`/`.ass` files
     * onto [baseMediaSource] using Media3 1.5.1 [SubtitleExtractor] + [MergingMediaSource].
     */
    fun attachSubtitlesToMediaSource(
        baseMediaSource: MediaSource,
        isLocalFile: Boolean,
        localFile: File?,
        onlineDataSourceFactory: DataSource.Factory?,
        isHlsBase: Boolean
    ): MediaSource {
        val extraSources = ArrayList<MediaSource>(4)

        if (isLocalFile) {
            if (localFile != null && localFile.exists()) {
                val localDsFactory = DefaultDataSource.Factory(context)
                val companions = findCompanionSubtitleFiles(localFile)
                val companionSpecs = companions.map { (origSub, _) ->
                    val label = inferLocalCompanionLabel(localFile, origSub)
                    val lang = inferLocalCompanionLang(localFile, origSub)
                    SubtitleTrackSpec(url = origSub.name, label = label, language = lang)
                }
                val preferredCompanionIdx = if (companionSpecs.isNotEmpty()) {
                    SubtitleTrackSpec.preferredTrackIndex(companionSpecs)
                } else -1
                companions.forEachIndexed { idx, (origSub, utf8File) ->
                    buildSubtitleExtractorSource(
                        uri = Uri.fromFile(utf8File),
                        mimeType = inferLocalSubtitleMimeType(origSub),
                        label = companionSpecs[idx].label,
                        language = companionSpecs[idx].language,
                        isDefault = (idx == preferredCompanionIdx),
                        dataSourceFactory = localDsFactory,
                        normalizeOnlinePayload = false
                    )?.let { extraSources.add(it) }
                }
            }
        } else if (onlineDataSourceFactory != null && externalSpecs.isNotEmpty()) {
            val preferredIdx = SubtitleTrackSpec.preferredTrackIndex(externalSpecs)
            val localDsFactory by lazy { DefaultDataSource.Factory(context) }

            externalSpecs.forEachIndexed { idx, spec ->
                // HLS master playlists already declare #EXT-X-MEDIA:TYPE=SUBTITLES inside HlsMediaSource;
                // only attach non-HLS external .vtt/.srt/blob tracks or standalone HLS subtitle playlists on MP4 streams.
                if (isHlsBase && spec.isHlsPlaylist) {
                    return@forEachIndexed
                }

                if (!spec.inlineText.isNullOrBlank()) {
                    val tempFile = writeInlineSubtitleTempFile(idx, spec.inlineText) ?: return@forEachIndexed
                    buildSubtitleExtractorSource(
                        uri = Uri.fromFile(tempFile),
                        mimeType = MimeTypes.APPLICATION_SUBRIP,
                        label = spec.displayLabel(),
                        language = spec.language.ifBlank { if (spec.isChinese) "zh" else "" },
                        isDefault = (idx == preferredIdx),
                        dataSourceFactory = localDsFactory,
                        normalizeOnlinePayload = false
                    )?.let { extraSources.add(it) }
                } else if (spec.url.startsWith("file:", true)) {
                    buildSubtitleExtractorSource(
                        uri = Uri.parse(spec.url),
                        mimeType = inferSubtitleMimeType(spec.url),
                        label = spec.displayLabel(),
                        language = spec.language.ifBlank { if (spec.isChinese) "zh" else "" },
                        isDefault = (idx == preferredIdx),
                        dataSourceFactory = localDsFactory,
                        normalizeOnlinePayload = false
                    )?.let { extraSources.add(it) }
                } else if (spec.url.startsWith("http://", true) || spec.url.startsWith("https://", true)) {
                    if (spec.isHlsPlaylist || spec.url.substringBefore('?').endsWith(".m3u8", true)) {
                        val safeHlsSubDsFactory = DataSource.Factory {
                            FaultTolerantHlsSubtitleDataSource(onlineDataSourceFactory.createDataSource())
                        }
                        val hlsSubSource = HlsMediaSource.Factory(safeHlsSubDsFactory)
                            .createMediaSource(MediaItem.fromUri(Uri.parse(spec.url)))
                        extraSources.add(hlsSubSource)
                    } else {
                        // Normalize all external HTTP subtitle files (.vtt/.srt/.ass/extensionless) into clean UTF-8 SubRip
                        // so format mismatches, GBK encoding, ASS drawings, or HTTP 404/403 never break video playback!
                        buildSubtitleExtractorSource(
                            uri = Uri.parse(spec.url),
                            mimeType = MimeTypes.APPLICATION_SUBRIP,
                            label = spec.displayLabel(),
                            language = spec.language.ifBlank { if (spec.isChinese) "zh" else "" },
                            isDefault = (idx == preferredIdx),
                            dataSourceFactory = onlineDataSourceFactory,
                            normalizeOnlinePayload = true
                        )?.let { extraSources.add(it) }
                    }
                }
            }
        }

        if (extraSources.isEmpty()) return baseMediaSource
        val all = ArrayList<MediaSource>(1 + extraSources.size)
        all.add(baseMediaSource)
        all.addAll(extraSources)
        return MergingMediaSource(*all.toTypedArray())
    }

    fun bindPlayer(player: ExoPlayer) {
        if (boundPlayer !== null && boundPlayer !== player && didAutoSelectForCurrentItem) {
            needsSelectionRestoreOnNewPlayer = true
        }
        boundPlayer = player
    }

    fun onTracksChanged(player: ExoPlayer, tracks: Tracks) {
        boundPlayer = player
        val list = ArrayList<DiscoveredTextTrack>()
        val seenLabelsCount = HashMap<String, Int>()

        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            val mediaGroup = group.mediaTrackGroup
            for (i in 0 until mediaGroup.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = mediaGroup.getFormat(i)
                // Ignore CEA-608/708 blank closed-caption placeholders inside TS streams that carry no language/label
                if (isImplicitEmptyCaptionPlaceholder(fmt)) continue

                val baseLabel = resolveFormatDisplayLabel(fmt, list.size)
                val count = (seenLabelsCount[baseLabel] ?: 0) + 1
                seenLabelsCount[baseLabel] = count
                val uniqueLabel = if (count == 1) baseLabel else "$baseLabel #$count"

                val score = scoreFormatChinesePriority(fmt, baseLabel)
                list.add(
                    DiscoveredTextTrack(
                        group = mediaGroup,
                        trackIndex = i,
                        label = uniqueLabel,
                        chineseScore = score,
                        isSelected = group.isTrackSelected(i)
                    )
                )
            }
        }

        discoveredTracks = list
        if (list.isEmpty()) {
            buttonView.visibility = View.GONE
            hideMenu()
            return
        }

        buttonView.visibility = View.VISIBLE

        if (!didAutoSelectForCurrentItem) {
            didAutoSelectForCurrentItem = true
            val bestIdx = list.indices.maxByOrNull { idx -> list[idx].chineseScore } ?: 0
            val best = list[bestIdx]
            subtitlesEnabled = true
            applySelectedTrack(player, best, showHud = false)
            return
        }

        if (needsSelectionRestoreOnNewPlayer) {
            needsSelectionRestoreOnNewPlayer = false
            if (!subtitlesEnabled) {
                disableSubtitles(player, showHud = false)
                return
            }
            val savedLabel = lastSelectedTrackLabel
            val restored = (if (savedLabel != null) list.firstOrNull { it.label == savedLabel } else null)
                ?: list.maxByOrNull { it.chineseScore }
            if (restored != null) {
                applySelectedTrack(player, restored, showHud = false)
                return
            }
        }

        val isDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val active = if (isDisabled) null else list.firstOrNull { it.isSelected }
        subtitlesEnabled = active != null
        if (active != null) {
            lastSelectedTrackKey = "${active.group.id}:${active.trackIndex}"
            lastSelectedTrackLabel = active.label
        }
        syncButtonUi(active)
    }

    private fun onSubtitleButtonClicked() {
        val player = boundPlayer ?: return
        val tracks = discoveredTracks
        if (tracks.isEmpty()) return

        if (tracks.size == 1) {
            hideMenu()
            val single = tracks[0]
            if (subtitlesEnabled) {
                disableSubtitles(player, showHud = true)
            } else {
                applySelectedTrack(player, single, showHud = true)
            }
            onScheduleAutoHide()
            return
        }

        if (isMenuVisible) {
            hideMenu()
            onScheduleAutoHide()
            return
        }

        onCancelAutoHide()
        rebuildMultiTrackMenu(player, tracks)
        menuScrimView.visibility = View.VISIBLE
    }

    private fun rebuildMultiTrackMenu(player: ExoPlayer, tracks: List<DiscoveredTextTrack>) {
        menuColumn.removeAllViews()
        val isDisabled = !subtitlesEnabled ||
            player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val selectedTrack = if (isDisabled) null else tracks.firstOrNull { it.isSelected }

        // Row 0: Turn Off Subtitles
        menuColumn.addView(
            buildMenuRow(
                title = tr("关闭字幕", "Subtitles Off"),
                isSelected = (selectedTrack == null)
            ) {
                disableSubtitles(player, showHud = true)
                hideMenu()
                onScheduleAutoHide()
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        )

        for (t in tracks) {
            val active = (selectedTrack != null &&
                selectedTrack.group == t.group &&
                selectedTrack.trackIndex == t.trackIndex)
            menuColumn.addView(
                buildMenuRow(
                    title = t.label,
                    isSelected = active
                ) {
                    applySelectedTrack(player, t, showHud = true)
                    hideMenu()
                    onScheduleAutoHide()
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            )
        }
    }

    private fun buildMenuRow(title: String, isSelected: Boolean, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = if (isSelected) "✓  $title" else "    $title"
            setTextColor(if (isSelected) Color.parseColor("#22E58A") else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setPadding(dp(16), dp(9), dp(18), dp(9))
            isClickable = true
            if (isSelected) {
                background = roundedBg("#2618B368", 8f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun applySelectedTrack(player: ExoPlayer, target: DiscoveredTextTrack, showHud: Boolean) {
        subtitlesEnabled = true
        lastSelectedTrackKey = "${target.group.id}:${target.trackIndex}"
        lastSelectedTrackLabel = target.label
        val nextParams = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setOverrideForType(TrackSelectionOverride(target.group, listOf(target.trackIndex)))
            .build()
        player.trackSelectionParameters = nextParams
        syncButtonUi(target)
        if (showHud) {
            onFlashHud(tr("CC 字幕：${target.label}", "CC: ${target.label}"))
        }
    }

    private fun disableSubtitles(player: ExoPlayer, showHud: Boolean) {
        subtitlesEnabled = false
        val nextParams = player.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        player.trackSelectionParameters = nextParams
        syncButtonUi(null)
        if (showHud) {
            onFlashHud(tr("CC 已关闭字幕", "CC Subtitles Off"))
        }
    }

    private fun syncButtonUi(activeTrack: DiscoveredTextTrack?) {
        if (activeTrack != null && subtitlesEnabled) {
            buttonView.text = tr("字幕", "CC")
            buttonView.setTextColor(Color.parseColor("#22E58A"))
            buttonView.background = roundedStrokeBg("#B8101815", "#22E58A", 16f, dp(1))
        } else {
            buttonView.text = tr("字幕 关", "CC Off")
            buttonView.setTextColor(Color.parseColor("#B8C0C8"))
            buttonView.background = roundedStrokeBg("#AA1A1F24", "#38FFFFFF", 16f, dp(1))
        }
    }

    private fun buildSubtitleExtractorSource(
        uri: Uri,
        mimeType: String,
        label: String,
        language: String,
        isDefault: Boolean,
        dataSourceFactory: DataSource.Factory,
        normalizeOnlinePayload: Boolean
    ): MediaSource? {
        return runCatching {
            val format = Format.Builder()
                .setSampleMimeType(mimeType)
                .setLabel(label)
                .setLanguage(language.ifBlank { null })
                .setSelectionFlags(if (isDefault) C.SELECTION_FLAG_DEFAULT else 0)
                .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
                .build()
            if (!subtitleParserFactory.supportsFormat(format)) return null
            val extractorsFactory = ExtractorsFactory {
                arrayOf(SubtitleExtractor(subtitleParserFactory.create(format), format))
            }
            val safeDsFactory = DataSource.Factory {
                FaultTolerantSubtitleDataSource(
                    upstream = dataSourceFactory.createDataSource(),
                    mimeType = mimeType,
                    normalizeToSrt = normalizeOnlinePayload
                )
            }
            ProgressiveMediaSource.Factory(safeDsFactory, extractorsFactory)
                .createMediaSource(MediaItem.fromUri(uri))
        }.getOrNull()
    }

    /**
     * Ensures a transient HTTP 404/403/timeout, GBK encoding, ASS vector drawing, or format mismatch
     * (e.g. WebVTT served from `.srt` URL) on an external subtitle URL degrades gracefully or
     * normalizes cleanly into UTF-8 SubRip rather than failing [MergingMediaSource] video playback.
     */
    private class FaultTolerantSubtitleDataSource(
        private val upstream: DataSource,
        mimeType: String,
        private val normalizeToSrt: Boolean
    ) : DataSource {
        private val emptyFallbackBytes: ByteArray = when (mimeType) {
            MimeTypes.TEXT_VTT -> "WEBVTT\n\n".toByteArray(Charsets.UTF_8)
            else -> ByteArray(0)
        }
        private var bufferedPayload: ByteArray? = null
        private var bufferedPos = 0
        private var lastUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            lastUri = dataSpec.uri
            bufferedPayload = null
            bufferedPos = 0
            if (!normalizeToSrt) {
                return try {
                    upstream.open(dataSpec)
                } catch (_: Exception) {
                    bufferedPayload = emptyFallbackBytes
                    emptyFallbackBytes.size.toLong()
                }
            }

            val normalized = try {
                upstream.open(dataSpec)
                val out = ByteArrayOutputStream(32 * 1024)
                val scratch = ByteArray(16 * 1024)
                val maxBytes = 4 * 1024 * 1024
                while (out.size() < maxBytes) {
                    val r = upstream.read(scratch, 0, minOf(scratch.size, maxBytes - out.size()))
                    if (r == C.RESULT_END_OF_INPUT || r < 0) break
                    if (r > 0) out.write(scratch, 0, r)
                }
                runCatching { upstream.close() }
                val rawBytes = out.toByteArray()
                if (rawBytes.isEmpty()) {
                    emptyFallbackBytes
                } else {
                    val decoded = SubtitleDownloader.decodeSubtitleCharset(rawBytes)
                    val cues = SubtitleParser.parseSubtitleText(decoded)
                    if (cues.isEmpty()) {
                        emptyFallbackBytes
                    } else {
                        SubtitleParser.formatAsSrt(cues).toByteArray(Charsets.UTF_8)
                    }
                }
            } catch (_: Exception) {
                runCatching { upstream.close() }
                emptyFallbackBytes
            }
            bufferedPayload = normalized
            return normalized.size.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val payload = bufferedPayload
            if (payload == null) {
                return try {
                    upstream.read(buffer, offset, length)
                } catch (_: Exception) {
                    bufferedPayload = emptyFallbackBytes
                    bufferedPos = emptyFallbackBytes.size
                    C.RESULT_END_OF_INPUT
                }
            }
            val rem = payload.size - bufferedPos
            if (rem <= 0) return C.RESULT_END_OF_INPUT
            val toCopy = minOf(length, rem)
            System.arraycopy(payload, bufferedPos, buffer, offset, toCopy)
            bufferedPos += toCopy
            return toCopy
        }

        override fun getUri(): Uri? = if (bufferedPayload != null) lastUri else upstream.uri

        override fun close() {
            bufferedPayload = null
            bufferedPos = 0
            runCatching { upstream.close() }
        }
    }

    /**
     * Prevents an unreachable external HLS subtitle `.m3u8` / `.vtt` segment from failing
     * a parent MP4 [MergingMediaSource].
     */
    private class FaultTolerantHlsSubtitleDataSource(
        private val upstream: DataSource
    ) : DataSource {
        private var fallbackBytes: ByteArray? = null
        private var fallbackPos = 0
        private var lastUri: Uri? = null

        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            lastUri = dataSpec.uri
            fallbackBytes = null
            fallbackPos = 0
            return try {
                upstream.open(dataSpec)
            } catch (_: Exception) {
                val path = dataSpec.uri.path?.lowercase(Locale.ROOT).orEmpty()
                val fb = if (path.endsWith(".m3u8")) {
                    "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-ENDLIST\n".toByteArray(Charsets.UTF_8)
                } else {
                    "WEBVTT\n\n".toByteArray(Charsets.UTF_8)
                }
                fallbackBytes = fb
                fb.size.toLong()
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val fb = fallbackBytes
            if (fb == null) {
                return try {
                    upstream.read(buffer, offset, length)
                } catch (_: Exception) {
                    C.RESULT_END_OF_INPUT
                }
            }
            val rem = fb.size - fallbackPos
            if (rem <= 0) return C.RESULT_END_OF_INPUT
            val toCopy = minOf(length, rem)
            System.arraycopy(fb, fallbackPos, buffer, offset, toCopy)
            fallbackPos += toCopy
            return toCopy
        }

        override fun getUri(): Uri? = if (fallbackBytes != null) lastUri else upstream.uri

        override fun close() {
            fallbackBytes = null
            fallbackPos = 0
            runCatching { upstream.close() }
        }
    }

    private fun writeInlineSubtitleTempFile(index: Int, rawInlineText: String): File? {
        return runCatching {
            val cues = SubtitleParser.parseSubtitleText(rawInlineText)
            if (cues.isEmpty()) return null
            val srtText = SubtitleParser.formatAsSrt(cues)
            if (srtText.isBlank()) return null
            val dir = File(context.cacheDir, "online_subs").apply { if (!exists()) mkdirs() }
            val file = File(dir, "inline_sub_$index.srt")
            file.writeText(srtText, Charsets.UTF_8)
            file
        }.getOrNull()
    }

    private fun findCompanionSubtitleFiles(videoFile: File): List<Pair<File, File>> {
        val parent = videoFile.parentFile ?: return emptyList()
        val base = videoFile.nameWithoutExtension
        val siblings = parent.listFiles() ?: return emptyList()
        val matched = siblings.filter { f ->
            if (!f.isFile || f.length() <= 0L) return@filter false
            val ext = f.extension.lowercase(Locale.ROOT)
            if (ext != "srt" && ext != "vtt" && ext != "ass" && ext != "ssa") return@filter false
            val subBase = f.nameWithoutExtension
            subBase.equals(base, ignoreCase = true) ||
                (subBase.startsWith(base, ignoreCase = true) &&
                    subBase.length > base.length &&
                    (subBase[base.length] == '.' || subBase[base.length] == '_'))
        }
        // Normalize any GBK/GB18030 legacy Chinese .srt to UTF-8 temp file while retaining original File for label/MIME
        return matched.map { originalFile ->
            originalFile to ensureUtf8SubtitleFile(originalFile)
        }
    }

    private fun ensureUtf8SubtitleFile(file: File): File {
        return runCatching {
            if (file.length() > 4 * 1024 * 1024) return file
            val bytes = file.readBytes()
            val rawUtf8 = String(bytes, Charsets.UTF_8)
            if (!rawUtf8.contains('\uFFFD')) return file
            val decoded = SubtitleDownloader.decodeSubtitleCharset(bytes)
            val dir = File(context.cacheDir, "online_subs").apply { if (!exists()) mkdirs() }
            val pathHash = file.absolutePath.hashCode().toUInt().toString(16)
            val out = File(dir, "utf8_${pathHash}_${file.name}")
            out.writeText(decoded, Charsets.UTF_8)
            out
        }.getOrDefault(file)
    }

    private fun extractCompanionSuffix(videoFile: File, originalSubFile: File): String {
        val vidBase = videoFile.nameWithoutExtension
        val subBase = originalSubFile.nameWithoutExtension
        val rawSuffix = if (subBase.startsWith(vidBase, ignoreCase = true)) {
            subBase.substring(vidBase.length)
        } else {
            subBase
        }
        return rawSuffix.trim('.', '_', '-', ' ')
    }

    private fun inferLocalCompanionLabel(videoFile: File, originalSubFile: File): String {
        val suffix = extractCompanionSuffix(videoFile, originalSubFile)
        return SubtitleTrackSpec(url = originalSubFile.name, label = suffix, language = suffix).displayLabel()
    }

    private fun inferLocalCompanionLang(videoFile: File, originalSubFile: File): String {
        val suffix = extractCompanionSuffix(videoFile, originalSubFile)
        val spec = SubtitleTrackSpec(url = originalSubFile.name, label = suffix, language = suffix)
        return if (spec.isChinese) "zh" else suffix
    }

    private fun inferLocalSubtitleMimeType(subFile: File): String {
        return when (subFile.extension.lowercase(Locale.ROOT)) {
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "ttml", "xml" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.TEXT_VTT
        }
    }

    private fun inferSubtitleMimeType(pathOrUrl: String): String {
        val lower = pathOrUrl.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            lower.endsWith(".ass") || lower.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            lower.endsWith(".ttml") || lower.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.TEXT_VTT
        }
    }

    private fun isImplicitEmptyCaptionPlaceholder(format: Format): Boolean {
        val mime = format.sampleMimeType.orEmpty()
        if (mime == MimeTypes.APPLICATION_CEA608 || mime == MimeTypes.APPLICATION_CEA708) {
            return format.language.isNullOrBlank() && format.label.isNullOrBlank()
        }
        return false
    }

    private fun resolveFormatDisplayLabel(format: Format, index: Int): String {
        val rawLabel = format.label?.trim().orEmpty()
        val rawLang = format.language?.trim().orEmpty()
        if (rawLabel.isNotEmpty() || rawLang.isNotEmpty()) {
            val spec = SubtitleTrackSpec(
                url = "",
                label = rawLabel,
                language = rawLang,
                isDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
            )
            // Distinguish "chi" vs "zho" when Mp4Tx3gMuxer packed both Simplified ("zho") and Traditional ("chi")
            if (rawLabel.isEmpty() && rawLang.equals("chi", ignoreCase = true)) {
                return tr("繁体中文", "Chinese (Trad)")
            }
            return spec.displayLabel(preferEnglishUi = tr("zh", "en") == "en")
        }
        return tr("字幕轨 ${index + 1}", "Track ${index + 1}")
    }

    private fun scoreFormatChinesePriority(format: Format, resolvedLabel: String): Int {
        val spec = SubtitleTrackSpec(
            url = "",
            label = "${format.label.orEmpty()} $resolvedLabel",
            language = format.language.orEmpty(),
            isDefault = (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0
        )
        return spec.chinesePriorityScore()
    }

    private fun roundedBg(hex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(radiusDp.toInt()).toFloat()
        }
    }

    private fun roundedStrokeBg(fillHex: String, strokeHex: String, radiusDp: Float, strokePx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setStroke(strokePx, Color.parseColor(strokeHex))
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
