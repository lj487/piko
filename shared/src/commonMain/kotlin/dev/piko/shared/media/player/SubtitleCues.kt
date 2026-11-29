package dev.piko.shared.media.player

/** 一句字幕，时间为毫秒，[endMillis] 不含。 */
data class SubtitleCue(val startMillis: Long, val endMillis: Long, val text: String)

/** 一条外挂字幕的全部内容，按开始时间排好，供画面叠层按播放位置取当前句。 */
class SubtitleCueTrack(cues: List<SubtitleCue>) {
    val cues: List<SubtitleCue> = cues.sortedBy { it.startMillis }

    // 到第 i 句为止最晚的结束时间：往回找重叠的句子时，早于它的不必再看
    private val latestEnd = LongArray(this.cues.size)

    init {
        var latest = Long.MIN_VALUE
        this.cues.forEachIndexed { index, cue ->
            latest = maxOf(latest, cue.endMillis)
            latestEnd[index] = latest
        }
    }

    /** [positionMillis] 这一刻该显示的文字，没有时为 null。同时有几句时按开始时间先后逐行排。 */
    fun textAt(positionMillis: Long): String? {
        var low = 0
        var high = cues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (cues[mid].startMillis <= positionMillis) low = mid + 1 else high = mid
        }
        val showing = ArrayList<String>(2)
        var index = low - 1
        while (index >= 0 && latestEnd[index] > positionMillis) {
            if (cues[index].endMillis > positionMillis) showing += cues[index].text
            index--
        }
        return showing.asReversed().distinct().joinToString("\n").takeIf { it.isNotBlank() }
    }
}

/** 读 srt、vtt、ass/ssa。ass 只取文字，不画特效和位置。认不出的内容返回空。 */
fun parseSubtitleCues(content: String): SubtitleCueTrack {
    val text = content.removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
    val cues = when {
        text.contains("[Events]", ignoreCase = true) && ASS_EVENT.containsMatchIn(text) -> parseAss(text)
        else -> parseTimedBlocks(text)
    }
    return SubtitleCueTrack(cues.filter { it.endMillis > it.startMillis && it.text.isNotBlank() })
}

/** 语言代码或名字是不是中文。 */
fun isChineseSubtitle(language: String?, title: String?): Boolean {
    val code = language.orEmpty().trim().lowercase()
    if (code in CHINESE_CODES || code.startsWith("zh-") || code.startsWith("zh_")) return true
    if (code.isNotEmpty() && code.all { it in 'a'..'z' || it == '-' || it == '_' }) return false
    return CHINESE_LABEL.containsMatchIn("$code ${title.orEmpty()}")
}

private val CHINESE_CODES = setOf("zh", "zho", "chi", "chs", "cht", "cn", "sc", "tc", "yue", "cmn")
private val CHINESE_LABEL = Regex("中文|简|繁|chinese|\\bzh\\b|\\bchs\\b|\\bcht\\b", RegexOption.IGNORE_CASE)

private val ASS_EVENT = Regex("^\\s*Dialogue\\s*:", RegexOption.MULTILINE)
private val ASS_DRAWING = Regex("\\\\p[1-9]")
private val TIMING = Regex("((?:[0-9]+:)?[0-9]{1,2}:[0-9]{1,2}[.,][0-9]{1,3})\\s*-->\\s*((?:[0-9]+:)?[0-9]{1,2}:[0-9]{1,2}[.,][0-9]{1,3})")
private val TAG = Regex("</?[A-Za-z][^<>\\n]*>|<[0-9][0-9:.]*>")
private val ASS_OVERRIDE = Regex("\\{[^{}]*\\}")

/** srt 与 vtt：一行时间，后面到空行为止是文字。序号行、vtt 的标识、NOTE、STYLE 都在时间行之前，自然略过。 */
private fun parseTimedBlocks(text: String): List<SubtitleCue> {
    val cues = ArrayList<SubtitleCue>()
    val lines = text.split('\n')
    var index = 0
    while (index < lines.size) {
        val timing = TIMING.find(lines[index])
        index++
        if (timing == null) continue
        val start = clockMillis(timing.groupValues[1])
        val end = clockMillis(timing.groupValues[2])
        val body = ArrayList<String>(2)
        while (index < lines.size && lines[index].isNotBlank()) {
            // 缺了空行的文件：下一句的时间行紧跟着来，前一行若是序号也不算文字
            if (TIMING.containsMatchIn(lines[index])) {
                if (body.lastOrNull()?.trim()?.toIntOrNull() != null) body.removeAt(body.lastIndex)
                break
            }
            body += lines[index]
            index++
        }
        if (start != null && end != null) cues += SubtitleCue(start, end, plainText(body.joinToString("\n")))
    }
    return cues
}

/** ass 的 [Events]：Format 行给出各列的先后，Text 总在最后，里面可以有逗号。 */
private fun parseAss(text: String): List<SubtitleCue> {
    val cues = ArrayList<SubtitleCue>()
    var columns = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
    var inEvents = false
    for (raw in text.split('\n')) {
        val line = raw.trim()
        if (line.startsWith("[")) {
            inEvents = line.equals("[Events]", ignoreCase = true)
            continue
        }
        val value = line.substringAfter(':', "").trim()
        if (inEvents && line.startsWith("Format", ignoreCase = true)) {
            columns = value.split(',').map { it.trim().lowercase() }
            continue
        }
        if (!line.startsWith("Dialogue", ignoreCase = true)) continue
        val parts = value.split(',', limit = columns.size)
        if (parts.size < columns.size) continue
        val start = parts.getOrNull(columns.indexOf("start"))?.let { clockMillis(it.trim()) } ?: continue
        val end = parts.getOrNull(columns.indexOf("end"))?.let { clockMillis(it.trim()) } ?: continue
        val body = parts.getOrNull(columns.indexOf("text")) ?: continue
        // 画图命令不是文字
        if (ASS_DRAWING.containsMatchIn(body)) continue
        val words = body.replace(ASS_OVERRIDE, "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
        cues += SubtitleCue(start, end, words.lines().joinToString("\n") { it.trim() }.trim())
    }
    return cues
}

private fun plainText(body: String): String = body
    .replace(ASS_OVERRIDE) { if (it.value.startsWith("{\\")) "" else it.value }
    .replace(TAG, "")
    .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
    .replace("&lrm;", "").replace("&rlm;", "").replace("&amp;", "&")
    .lines().joinToString("\n") { it.trim() }
    .trim()

/** “1:02:03,456”“02:03.4”→ 毫秒。小数是几分之几秒，不是毫秒数：“.5”是 500 毫秒。 */
private fun clockMillis(clock: String): Long? {
    val parts = clock.replace(',', '.').split(':')
    if (parts.size !in 2..3) return null
    val seconds = parts.last().substringBefore('.').toLongOrNull() ?: return null
    val fraction = parts.last().substringAfter('.', "").take(3).padEnd(3, '0').toLongOrNull() ?: return null
    val minutes = parts[parts.size - 2].toLongOrNull() ?: return null
    val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
    return ((hours * 60 + minutes) * 60 + seconds) * 1_000 + fraction
}
