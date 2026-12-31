package com.jinbit.fastvideo.subtitle

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class SubtitleTrackSpec(
    val url: String,
    val label: String = "",
    val language: String = "",
    val isDefault: Boolean = false,
    val isHlsPlaylist: Boolean = false,
    val inlineText: String? = null
) {
    val canonicalKey: String
        get() {
            if (!inlineText.isNullOrBlank() && (url.isBlank() || url.startsWith("blob:", true) || url.startsWith("inline:", true))) {
                return "inline:${label.trim().lowercase(Locale.ROOT)}:${language.trim().lowercase(Locale.ROOT)}:${inlineText.length}"
            }
            return buildCanonicalSubtitleUrlKey(url)
        }

    private fun combinedLanguageTokens(): String {
        val noFrag = url.substringBefore('#')
        val filePart = noFrag.substringBefore('?').substringAfterLast('/')
        val queryLang = extractLangQueryHint(noFrag)
        return "${label.trim()} ${language.trim()} $queryLang $filePart".lowercase(Locale.ROOT)
    }

    fun chinesePriorityScore(): Int {
        val combined = combinedLanguageTokens()
        if (TRADITIONAL_ZH_REGEX.containsMatchIn(combined)) {
            return 2
        }
        if (SIMPLIFIED_OR_GENERAL_ZH_REGEX.containsMatchIn(combined)) {
            return 3
        }
        return if (isDefault) 1 else 0
    }

    val isChinese: Boolean
        get() = chinesePriorityScore() >= 2

    fun displayLabel(preferEnglishUi: Boolean = false): String {
        val cleanLabel = label.trim()
        if (cleanLabel.isNotEmpty() && !GENERIC_TRACK_LABEL_REGEX.matches(cleanLabel)) {
            return cleanLabel
        }
        val combined = combinedLanguageTokens()
        return when {
            TRADITIONAL_ZH_REGEX.containsMatchIn(combined) ->
                if (preferEnglishUi) "Chinese (Trad)" else "繁体中文"
            SIMPLIFIED_ZH_EXPLICIT_REGEX.containsMatchIn(combined) ->
                if (preferEnglishUi) "Chinese (Simp)" else "简体中文"
            SIMPLIFIED_OR_GENERAL_ZH_REGEX.containsMatchIn(combined) ->
                if (preferEnglishUi) "Chinese" else "中文字幕"
            LANG_EN_REGEX.containsMatchIn(combined) -> "English"
            LANG_JA_REGEX.containsMatchIn(combined) -> "日本語"
            LANG_KO_REGEX.containsMatchIn(combined) -> "한국어"
            LANG_FR_REGEX.containsMatchIn(combined) -> "Français"
            LANG_DE_REGEX.containsMatchIn(combined) -> "Deutsch"
            LANG_ES_REGEX.containsMatchIn(combined) -> "Español"
            LANG_RU_REGEX.containsMatchIn(combined) -> "Русский"
            LANG_VI_REGEX.containsMatchIn(combined) -> "Tiếng Việt"
            LANG_TH_REGEX.containsMatchIn(combined) -> "ไทย"
            LANG_ID_REGEX.containsMatchIn(combined) -> "Indonesia"
            cleanLabel.isNotEmpty() -> cleanLabel
            language.isNotBlank() -> language.trim()
            else -> if (preferEnglishUi) "Subtitles" else "外挂字幕"
        }
    }

    fun iso639_2Code(usedCodes: Set<String> = emptySet()): String {
        val combined = combinedLanguageTokens()
        return when {
            TRADITIONAL_ZH_REGEX.containsMatchIn(combined) ->
                if ("zho" in usedCodes) "chi" else "zho"
            SIMPLIFIED_OR_GENERAL_ZH_REGEX.containsMatchIn(combined) ->
                if ("zho" in usedCodes && "chi" !in usedCodes) "chi" else "zho"
            LANG_EN_REGEX.containsMatchIn(combined) -> "eng"
            LANG_JA_REGEX.containsMatchIn(combined) -> "jpn"
            LANG_KO_REGEX.containsMatchIn(combined) -> "kor"
            LANG_FR_REGEX.containsMatchIn(combined) -> "fra"
            LANG_DE_REGEX.containsMatchIn(combined) -> "deu"
            LANG_ES_REGEX.containsMatchIn(combined) -> "spa"
            LANG_RU_REGEX.containsMatchIn(combined) -> "rus"
            LANG_VI_REGEX.containsMatchIn(combined) -> "vie"
            LANG_TH_REGEX.containsMatchIn(combined) -> "tha"
            LANG_ID_REGEX.containsMatchIn(combined) -> "ind"
            else -> {
                val raw = language.trim().lowercase(Locale.ROOT)
                if (raw.length == 3 && raw.all { it in 'a'..'z' }) raw else "und"
            }
        }
    }

    fun toJson(): JSONObject {
        return JSONObject()
            .put("url", url)
            .put("label", label)
            .put("language", language)
            .put("isDefault", isDefault)
            .put("isHlsPlaylist", isHlsPlaylist)
            .apply {
                if (!inlineText.isNullOrBlank()) {
                    put("inlineText", inlineText)
                }
            }
    }

    companion object {
        private val GENERIC_TRACK_LABEL_REGEX =
            Regex("^(captions?|subtitles?|track\\s*\\d*|cc|default|auto)$", RegexOption.IGNORE_CASE)
        private val TRADITIONAL_ZH_REGEX =
            Regex("(zh[_\\-](?:tw|hk|mo|hant)|\\bcht\\b|\\bhant\\b|(?<![a-z])tc(?![a-z])|繁體|繁体|繁中|正體)", RegexOption.IGNORE_CASE)
        private val SIMPLIFIED_ZH_EXPLICIT_REGEX =
            Regex("(zh[_\\-](?:cn|sg|hans)|\\bchs\\b|\\bhans\\b|简体|简中)", RegexOption.IGNORE_CASE)
        private val SIMPLIFIED_OR_GENERAL_ZH_REGEX =
            Regex("(\\bzh\\b|zh[_\\-]|\\bzho\\b|\\bchi\\b|\\bchs\\b|\\bcn\\b|_[cC][nN]\\.|\\.cn\\.|中文|中字|国语|汉语|简体|简中)", RegexOption.IGNORE_CASE)
        private val LANG_EN_REGEX = Regex("(\\ben\\b|en[_\\-]|\\beng\\b|english|英文|英语)", RegexOption.IGNORE_CASE)
        private val LANG_JA_REGEX = Regex("(\\bja\\b|ja[_\\-]|\\bjpn\\b|\\bjp\\b|japanese|日本|日语|日文)", RegexOption.IGNORE_CASE)
        private val LANG_KO_REGEX = Regex("(\\bko\\b|ko[_\\-]|\\bkor\\b|\\bkr\\b|korean|한국|韩语|韩文)", RegexOption.IGNORE_CASE)
        private val LANG_FR_REGEX = Regex("(\\bfr\\b|fr[_\\-]|\\bfra\\b|\\bfre\\b|french|français)", RegexOption.IGNORE_CASE)
        private val LANG_DE_REGEX = Regex("(\\bde\\b|de[_\\-]|\\bdeu\\b|\\bger\\b|german|deutsch)", RegexOption.IGNORE_CASE)
        private val LANG_ES_REGEX = Regex("(\\bes\\b|es[_\\-]|\\bspa\\b|spanish|español)", RegexOption.IGNORE_CASE)
        private val LANG_RU_REGEX = Regex("(\\bru\\b|ru[_\\-]|\\brus\\b|russian|русский)", RegexOption.IGNORE_CASE)
        private val LANG_VI_REGEX = Regex("(\\bvi\\b|vi[_\\-]|\\bvie\\b|vietnamese|tiếng việt)", RegexOption.IGNORE_CASE)
        private val LANG_TH_REGEX = Regex("(\\bth\\b|th[_\\-]|\\btha\\b|thai|ไทย)", RegexOption.IGNORE_CASE)
        private val LANG_ID_REGEX = Regex("(\\bid\\b|id[_\\-]|\\bind\\b|indonesian|bahasa)", RegexOption.IGNORE_CASE)
        private val VOLATILE_QUERY_KEYS = hashSetOf(
            "token", "sig", "signature", "sign", "wssecret", "wstime",
            "expires", "expire", "exp", "hdnts", "policy", "key-pair-id",
            "auth", "auth_key", "authkey", "_", "t", "ts", "timestamp", "rnd", "nonce"
        )
        private val LANG_QUERY_KEYS = hashSetOf("lang", "language", "locale", "srclang", "hl", "sub_lang")

        internal fun buildCanonicalSubtitleUrlKey(rawUrl: String): String {
            val noFrag = rawUrl.substringBefore('#').trim()
            val qIdx = noFrag.indexOf('?')
            if (qIdx < 0 || qIdx == noFrag.lastIndex) return noFrag
            val basePath = noFrag.substring(0, qIdx)
            val query = noFrag.substring(qIdx + 1)
            val keptParams = query.split('&')
                .mapNotNull { pair ->
                    if (pair.isBlank()) return@mapNotNull null
                    val eq = pair.indexOf('=')
                    val key = (if (eq >= 0) pair.substring(0, eq) else pair).trim().lowercase(Locale.ROOT)
                    if (key.isEmpty() || key in VOLATILE_QUERY_KEYS || key.startsWith("utm_")) {
                        null
                    } else {
                        pair.trim()
                    }
                }
                .sorted()
            return if (keptParams.isEmpty()) basePath else "$basePath?${keptParams.joinToString("&")}"
        }

        private fun extractLangQueryHint(noFragUrl: String): String {
            val qIdx = noFragUrl.indexOf('?')
            if (qIdx < 0 || qIdx == noFragUrl.lastIndex) return ""
            return noFragUrl.substring(qIdx + 1)
                .split('&')
                .mapNotNull { pair ->
                    val eq = pair.indexOf('=')
                    if (eq <= 0 || eq == pair.lastIndex) return@mapNotNull null
                    val k = pair.substring(0, eq).trim().lowercase(Locale.ROOT)
                    if (k in LANG_QUERY_KEYS) pair.substring(eq + 1).trim() else null
                }
                .joinToString(" ")
        }

        fun fromJson(obj: JSONObject?): SubtitleTrackSpec? {
            if (obj == null) return null
            val url = obj.optString("url", "").trim()
            val inlineText = obj.optString("inlineText", "").takeIf { it.isNotBlank() }
            if (url.isEmpty() && inlineText == null) return null
            return SubtitleTrackSpec(
                url = url,
                label = obj.optString("label", ""),
                language = obj.optString("language", ""),
                isDefault = obj.optBoolean("isDefault", false),
                isHlsPlaylist = obj.optBoolean("isHlsPlaylist", false),
                inlineText = inlineText
            )
        }

        fun toJsonArray(list: List<SubtitleTrackSpec>): JSONArray {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr
        }

        fun fromJsonArray(arr: JSONArray?): List<SubtitleTrackSpec> {
            if (arr == null || arr.length() == 0) return emptyList()
            val out = ArrayList<SubtitleTrackSpec>(arr.length())
            for (i in 0 until arr.length()) {
                fromJson(arr.optJSONObject(i))?.let { out.add(it) }
            }
            return out
        }

        fun toJsonArrayString(list: List<SubtitleTrackSpec>): String =
            if (list.isEmpty()) "" else toJsonArray(list).toString()

        fun fromJsonArrayString(raw: String?): List<SubtitleTrackSpec> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching { fromJsonArray(JSONArray(raw)) }.getOrDefault(emptyList())
        }

        fun preferredTrackIndex(tracks: List<SubtitleTrackSpec>): Int {
            if (tracks.isEmpty()) return -1
            var bestIdx = 0
            var bestScore = tracks[0].chinesePriorityScore()
            for (i in 1 until tracks.size) {
                val score = tracks[i].chinesePriorityScore()
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            return bestIdx
        }

        fun sortPreferredFirst(tracks: List<SubtitleTrackSpec>): List<SubtitleTrackSpec> {
            return tracks.sortedWith(
                compareByDescending<SubtitleTrackSpec> { it.chinesePriorityScore() }
                    .thenByDescending { it.isDefault }
            )
        }
    }
}

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SubtitleParser {

    private val NON_DIALOGUE_SUB_PATH_REGEX = Regex(
        "(?:^|[/_.-])(thumbs?|thumbnails?|sprites?|storyboards?|previews?|seek|scrub|bif|vtt[_-]?thumb|chapters?)(?:[/_.-]|\\.(?:vtt|srt|ass|ssa)|$)",
        RegexOption.IGNORE_CASE
    )
    private val HLS_SEGMENT_VTT_PATH_REGEX = Regex(
        "(?:^|/)(?:seg|segment|chunk|frag|part|sequence)[_-]?\\d+\\.(?:vtt|webvtt)$",
        RegexOption.IGNORE_CASE
    )
    private val TIMING_ARROW_REGEX = Regex(
        "^\\s*((?:\\d{1,3}:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})\\s*-->\\s*((?:\\d{1,3}:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})"
    )
    private val PURE_INDEX_LINE_REGEX = Regex("^\\d+$")
    private val HTML_BR_TAG_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("</?[A-Za-z0-9_.#:-]+(?:\\s[^>]*)?>")
    private val VTT_INLINE_TIMESTAMP_TAG_REGEX = Regex("<\\d{1,2}:\\d{2}(?::\\d{2})?[.,]\\d{1,3}>")
    private val ASS_DRAWING_TAG_REGEX = Regex("\\{\\\\[^}]*\\\\p[1-9]\\d*(?:\\\\|\\})")
    private val ASS_OVERRIDE_REGEX = Regex("\\{\\\\[^}]*\\}")
    private val VTT_METADATA_BLOCK_HEADER_REGEX =
        Regex("^(?:NOTE(?:\\s.*)?|STYLE|REGION(?:\\s.*)?)$", RegexOption.IGNORE_CASE)
    private val SPRITE_CUE_TEXT_REGEX = Regex(
        "^(?:https?://\\S+|[^\\s#]+\\.(?:jpe?g|png|webp|gif|avif))(?:\\?[^#\\s]*)?(?:#xywh=\\d+,\\d+,\\d+,\\d+)?$|^#?xywh=\\d+,\\d+,\\d+,\\d+$",
        RegexOption.IGNORE_CASE
    )
    private val X_TIMESTAMP_MAP_MPEGTS_REGEX = Regex("MPEGTS:(\\d+)", RegexOption.IGNORE_CASE)
    private val X_TIMESTAMP_MAP_LOCAL_REGEX = Regex("LOCAL:((?:\\d{1,3}:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})", RegexOption.IGNORE_CASE)

    fun isLikelyNonDialogueSubtitleUrl(url: String, label: String = "", kind: String = ""): Boolean {
        val k = kind.trim().lowercase(Locale.ROOT)
        if (k == "metadata" || k == "chapters") return true
        val l = label.trim().lowercase(Locale.ROOT)
        if (l.contains("thumbnail") || l.contains("sprite") || l.contains("preview") || l == "chapters") {
            return true
        }
        val cleanPath = url.substringBefore('#').substringBefore('?')
        if (NON_DIALOGUE_SUB_PATH_REGEX.containsMatchIn(cleanPath)) return true
        if (HLS_SEGMENT_VTT_PATH_REGEX.containsMatchIn(cleanPath)) return true
        return false
    }

    /**
     * Parses `X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000` inside HLS WebVTT segments,
     * returning `(mpegts90k / 90) - localMs` when present, or `null` if absent.
     */
    fun parseHlsTimestampMapOffsetMs(vttText: String): Long? {
        for (rawLine in vttText.lineSequence().take(12)) {
            val line = rawLine.trim()
            if (line.isEmpty() && !rawLine.startsWith("WEBVTT")) continue
            if (line.startsWith("X-TIMESTAMP-MAP", ignoreCase = true)) {
                val mpegts = X_TIMESTAMP_MAP_MPEGTS_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
                    ?: return null
                val localStr = X_TIMESTAMP_MAP_LOCAL_REGEX.find(line)?.groupValues?.get(1)
                val localMs = if (localStr != null) parseTimestampMs(localStr) ?: 0L else 0L
                return (mpegts / 90L) - localMs
            }
        }
        return null
    }

    fun parseSubtitleText(rawText: String, timestampOffsetMs: Long = 0L): List<SubtitleCue> {
        if (rawText.isBlank()) return emptyList()
        val cleaned = rawText
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val trimmedStart = cleaned.trimStart()
        if (trimmedStart.startsWith("<!DOCTYPE", ignoreCase = true) ||
            trimmedStart.startsWith("<html", ignoreCase = true)
        ) {
            return emptyList()
        }

        val rawCues = if (cleaned.contains("[Events]", ignoreCase = true) &&
            cleaned.contains("Dialogue:", ignoreCase = true)
        ) {
            parseAssOrSsaCues(cleaned, timestampOffsetMs)
        } else {
            parseVttOrSrtCues(cleaned, timestampOffsetMs)
        }
        return normalizeCuesForTimeline(rawCues)
    }

    private fun parseVttOrSrtCues(text: String, offsetMs: Long): List<SubtitleCue> {
        val lines = text.split('\n')
        val cues = ArrayList<SubtitleCue>()
        var spriteCueCount = 0
        var totalTimedBlocks = 0

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty() ||
                line.startsWith("WEBVTT", ignoreCase = true) ||
                line.startsWith("X-TIMESTAMP-MAP", ignoreCase = true) ||
                line.startsWith("Kind:", ignoreCase = true) ||
                line.startsWith("Language:", ignoreCase = true)
            ) {
                i++
                continue
            }
            if (VTT_METADATA_BLOCK_HEADER_REGEX.matches(line)) {
                i++
                while (i < lines.size && lines[i].trim().isNotEmpty()) {
                    i++
                }
                continue
            }

            val arrowMatch = TIMING_ARROW_REGEX.find(line)
            if (arrowMatch == null) {
                i++
                continue
            }
            val startRaw = parseTimestampMs(arrowMatch.groupValues[1])
            val endRaw = parseTimestampMs(arrowMatch.groupValues[2])
            i++

            val payloadLines = ArrayList<String>(3)
            while (i < lines.size) {
                val cur = lines[i]
                val curTrim = cur.trim()
                if (curTrim.isEmpty()) {
                    i++
                    break
                }
                // Guard against malformed SRT files missing blank lines before next numbered cue
                if (PURE_INDEX_LINE_REGEX.matches(curTrim) &&
                    i + 1 < lines.size &&
                    TIMING_ARROW_REGEX.containsMatchIn(lines[i + 1])
                ) {
                    break
                }
                if (TIMING_ARROW_REGEX.containsMatchIn(curTrim)) {
                    break
                }
                payloadLines.add(curTrim)
                i++
            }

            if (startRaw == null || endRaw == null) continue
            val startMs = (startRaw + offsetMs).coerceAtLeast(0L)
            val endMs = (endRaw + offsetMs).coerceAtLeast(startMs)
            if (endMs <= startMs) continue

            totalTimedBlocks++
            val rawJoined = payloadLines.joinToString("\n").trim()
            if (rawJoined.isEmpty()) continue
            if (payloadLines.all { SPRITE_CUE_TEXT_REGEX.matches(it) }) {
                spriteCueCount++
                continue
            }
            val cleanText = cleanCueMarkup(rawJoined)
            if (cleanText.isNotEmpty() && !SPRITE_CUE_TEXT_REGEX.matches(cleanText)) {
                cues.add(SubtitleCue(startMs, endMs, cleanText))
            }
        }

        // If >50% of timed cues were seekbar sprite image coordinates, reject the entire file
        if (totalTimedBlocks > 0 && spriteCueCount * 2 >= totalTimedBlocks && cues.size <= 2) {
            return emptyList()
        }
        return cues
    }

    private fun parseAssOrSsaCues(text: String, offsetMs: Long): List<SubtitleCue> {
        val lines = text.split('\n')
        var inEvents = false
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        var fieldCount = 10
        val out = ArrayList<SubtitleCue>()

        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                val s = cols.indexOf("start")
                val e = cols.indexOf("end")
                val t = cols.indexOf("text")
                if (s >= 0 && e >= 0 && t >= 0) {
                    startIdx = s
                    endIdx = e
                    textIdx = t
                    fieldCount = cols.size
                }
            } else if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val body = line.substringAfter(':')
                val parts = body.split(',', limit = fieldCount)
                if (parts.size <= maxOf(startIdx, endIdx, textIdx)) continue
                val startRaw = parseAssTimestampMs(parts[startIdx].trim()) ?: continue
                val endRaw = parseAssTimestampMs(parts[endIdx].trim()) ?: continue
                val startMs = (startRaw + offsetMs).coerceAtLeast(0L)
                val endMs = (endRaw + offsetMs).coerceAtLeast(startMs)
                if (endMs <= startMs) continue
                val rawDialogueText = parts[textIdx]
                // Skip ASS vector drawing shapes ({\p1}...m 0 0 l 200 0...) so polygon coordinates never appear as text
                if (ASS_DRAWING_TAG_REGEX.containsMatchIn(rawDialogueText)) continue
                val cleaned = cleanCueMarkup(
                    rawDialogueText
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace("\\h", " ")
                )
                if (cleaned.isNotEmpty()) {
                    out.add(SubtitleCue(startMs, endMs, cleaned))
                }
            }
        }
        return out
    }

    internal fun cleanCueMarkup(raw: String): String {
        val stripped = raw
            .replace(ASS_OVERRIDE_REGEX, "")
            .replace(VTT_INLINE_TIMESTAMP_TAG_REGEX, "")
            .replace(HTML_BR_TAG_REGEX, "\n")
            .replace(HTML_TAG_REGEX, "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
        return stripped
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    /**
     * Produces a strictly sorted, non-overlapping, deduplicated cue sequence suitable for
     * ISO-14496-12 `stts` contiguous sample delta encoding and clean SRT output.
     */
    fun normalizeCuesForTimeline(rawCues: List<SubtitleCue>): List<SubtitleCue> {
        if (rawCues.isEmpty()) return emptyList()
        val sorted = rawCues
            .filter { it.text.isNotBlank() && it.endMs > it.startMs }
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        if (sorted.isEmpty()) return emptyList()

        val out = ArrayList<SubtitleCue>(sorted.size)
        for (cue in sorted) {
            if (out.isEmpty()) {
                out.add(cue)
                continue
            }
            val last = out.last()
            // 1. Deduplicate identical cues (common across HLS WebVTT segment boundaries)
            if (last.text == cue.text && cue.startMs <= last.endMs + 120L) {
                if (cue.endMs > last.endMs) {
                    out[out.lastIndex] = last.copy(endMs = cue.endMs)
                }
                continue
            }
            // 2. Non-overlapping cue -> append directly
            if (cue.startMs >= last.endMs) {
                out.add(cue)
                continue
            }
            // 3. Simultaneous multi-line cues (e.g. bilingual or speaker A + B at virtually same start)
            if (cue.startMs - last.startMs <= 180L) {
                val mergedText = if (last.text.contains(cue.text)) last.text else "${last.text}\n${cue.text}"
                out[out.lastIndex] = last.copy(
                    endMs = maxOf(last.endMs, cue.endMs),
                    text = mergedText
                )
                continue
            }
            // 4. Partial overlap: trim previous cue's endMs to cue.startMs so both remain cleanly visible
            val trimmedPrevEnd = cue.startMs
            if (trimmedPrevEnd - last.startMs >= 40L) {
                out[out.lastIndex] = last.copy(endMs = trimmedPrevEnd)
                out.add(cue)
            } else {
                out[out.lastIndex] = cue
            }
        }
        return out
    }

    fun formatAsSrt(cues: List<SubtitleCue>): String {
        val normalized = normalizeCuesForTimeline(cues)
        if (normalized.isEmpty()) return ""
        val sb = StringBuilder(normalized.size * 64)
        normalized.forEachIndexed { idx, cue ->
            if (idx > 0) sb.append('\n')
            sb.append(idx + 1).append('\n')
            sb.append(formatSrtTimestamp(cue.startMs))
                .append(" --> ")
                .append(formatSrtTimestamp(cue.endMs))
                .append('\n')
            sb.append(cue.text).append('\n')
        }
        return sb.toString()
    }

    internal fun parseTimestampMs(raw: String): Long? {
        val clean = raw.trim().replace(',', '.')
        val parts = clean.split(':')
        if (parts.size !in 2..3) return null
        val hours: Long
        val mins: Long
        val secPart: String
        if (parts.size == 3) {
            hours = parts[0].toLongOrNull() ?: return null
            mins = parts[1].toLongOrNull() ?: return null
            secPart = parts[2]
        } else {
            hours = 0L
            mins = parts[0].toLongOrNull() ?: return null
            secPart = parts[1]
        }
        val secSplit = secPart.split('.')
        val secs = secSplit[0].toLongOrNull() ?: return null
        val fracStr = secSplit.getOrElse(1) { "0" }
        val millis = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: return null) * 100L
            2 -> (fracStr.toLongOrNull() ?: return null) * 10L
            else -> fracStr.take(3).toLongOrNull() ?: return null
        }
        return ((hours * 3600L + mins * 60L + secs) * 1000L) + millis
    }

    private fun parseAssTimestampMs(raw: String): Long? {
        val parts = raw.split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val secParts = parts[2].replace(',', '.').split('.')
        val s = secParts[0].toLongOrNull() ?: return null
        val csStr = secParts.getOrElse(1) { "0" }
        val ms = when (csStr.length) {
            0 -> 0L
            1 -> (csStr.toLongOrNull() ?: return null) * 100L
            2 -> (csStr.toLongOrNull() ?: return null) * 10L
            else -> csStr.take(3).toLongOrNull() ?: return null
        }
        return ((h * 3600L + m * 60L + s) * 1000L) + ms
    }

    private fun formatSrtTimestamp(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val h = clamped / 3_600_000L
        val m = (clamped % 3_600_000L) / 60_000L
        val s = (clamped % 60_000L) / 1_000L
        val millis = clamped % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, millis)
    }
}
