package dev.piko.shared.viewer.imports

import dev.piko.shared.state.ED2K_FILE_LINK
import dev.piko.shared.state.normalizeEd2kUri
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

val VIDEO_EXT = setOf(
    ".mp4", ".mkv", ".avi", ".wmv", ".mov", ".ts", ".m4v", ".flv", ".webm", ".rmvb", ".rm", ".mpg", ".mpeg", ".m2ts", ".3gp", ".vob", ".f4v",
)
val SUB_EXT = setOf(".srt", ".ass", ".ssa", ".vtt")
val IMAGE_EXT = setOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic")

/**
 * 规则里的表：水印、广告词、人物别名这些。由电脑写在网盘的 `/_片库/规则-<时间>.json`，不放在代码里：
 * 电脑和手机用的是同一份，改了不用更新应用。
 */
class RuleData(root: JsonObject) {
    val watermarks = root.words("watermarks")
    val useless = root.words("useless")
    val adFileWords = root.words("ad_file_words")
    val adFileExt = root.words("ad_file_ext").toSet()
    val adImageWords = root.words("ad_image_words")
    val adVideoWords = root.words("ad_video_words")
    val junkNames = root.words("junk_names").toSet()
    val junkExt = root.words("junk_ext").toSet()
    val junkFolders = root.words("junk_folders").toSet()
    val personAliases = (root["person_aliases"] as? JsonArray).orEmpty().map { it.texts() }
    val studioAliases = root.table("studio_aliases")
    val notStudios = root.words("not_studios").toSet()
    val uncensored = root.table("uncensored")
    val codeStop = root.words("code_stop").toSet()
    val trad = root.table("trad").filter { it.key.length == 1 && it.value.length == 1 }.entries.associate { it.key[0] to it.value[0] }
    val names = root.table("names")

    companion object {
        /** 不是第 1 版、读不懂、缺了关键的表：返回 null，不整理。 */
        fun parse(text: String): RuleData? {
            val root = runCatching { Json.parseToJsonElement(text.trimStart('\uFEFF')) }.getOrNull() as? JsonObject ?: return null
            if ((root["version"] as? JsonPrimitive)?.content != "1") return null
            return RuleData(root).takeIf { it.watermarks.isNotEmpty() && it.useless.isNotEmpty() && it.junkExt.isNotEmpty() && it.codeStop.isNotEmpty() && it.uncensored.isNotEmpty() }
        }

        private fun JsonElement?.texts(): List<String> = (this as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        private fun JsonObject.words(key: String): List<String> = this[key].texts()
        private fun JsonObject.table(key: String): Map<String, String> =
            (this[key] as? JsonObject).orEmpty().mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { k to it.content } }.toMap()
    }
}

/** 番号片的信息。[part] 第几集，0 是不分集；[c] 是只写了 -C：也可能是三集里的第三集。 */
@Serializable
data class CodeInfo(
    val code: String,
    val part: Int = 0,
    val unc: Boolean = false,
    val sub: Boolean = false,
    val c: Boolean = false,
    /** 番号在自己的名字里，不是从文件夹名来的。 */
    val own: Boolean = false,
    /** 番号在文件夹名里，文件就叫 1、2 或 A、B。 */
    val bare: Boolean = false,
)

// Python 的 \s 认全角空格这些，Java 的不认
private const val SPACES = "\\s\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000"
private const val S = "[$SPACES]"
private const val NS = "[^$SPACES]"

fun extOf(name: String): String = splitName(name).second.lowercase()

fun stemOf(name: String): String = splitName(name).first

/** 和 Python 的 os.path.splitext 一样：开头的点不算扩展名。 */
private fun splitName(name: String): Pair<String, String> {
    val start = maxOf(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1
    val dot = name.lastIndexOf('.')
    if (dot <= start || name.substring(start, dot).all { it == '.' }) return name to ""
    return name.substring(0, dot) to name.substring(dot)
}

fun tokensOf(text: String): List<String> = TOKEN.findAll(text.lowercase()).map { it.value }.toList()

private val TOKEN = Regex("[a-z0-9]+")
private val CJK = Regex("[\u4e00-\u9fff]")
private val SPACED_CJK = Regex("^(?:[\u4e00-\u9fff]$S+){3,}[\u4e00-\u9fff]")
private val JAV = Regex("(?<![a-z0-9])([a-z]{2,6})[-_ ]?0*([0-9]{3,5})(?![0-9])", RegexOption.IGNORE_CASE)
private val MARK = Regex("[-_ .]?(ltx|uc|u|ch|c)(?![a-z0-9])(?!$S+[a-z]{2})", RegexOption.IGNORE_CASE)
private val VERSION_MARKS = Regex("(?:-(?:LTX|UC|U|C))+$", RegexOption.IGNORE_CASE)

internal fun normalizeVersionSuffix(stem: String): String {
    val match = VERSION_MARKS.find(stem) ?: return stem
    val marks = match.value.uppercase().split('-')
    val remastered = "LTX" in marks || "U" in marks || "UC" in marks
    val subtitled = "C" in marks || "UC" in marks
    val suffix = if (remastered && subtitled) "-UC" else if (remastered) "-U" else "-C"
    return stem.substring(0, match.range.first) + suffix
}

internal fun beforeVersionSuffix(stem: String, extra: String): String {
    val suffix = VERSION_MARKS.find(stem) ?: return stem + extra
    return stem.substring(0, suffix.range.first) + extra + suffix.value
}

internal fun normalizedVersionMark(stem: String): String = VERSION_MARKS.find(normalizeVersionSuffix(stem))?.value.orEmpty()
private val PART = Regex(
    "[-_ .]*(?:cd|disc|disk|part|pt)[-_ .]*0?([0-9]{1,2}|[a-d])(?![a-z0-9])" +
        "|[-_]?([a-d])(?![a-z0-9])(?!$S+[a-z]{2})" +
        "|[-_]0?([1-9])(?![a-z0-9.])" +
        "|$S(0?[1-9]|[a-d])$",
    RegexOption.IGNORE_CASE,
)
private val PART_ONLY = Regex("(?:cd|disc|disk|part|pt)?[-_ .]*0?([1-9]|[a-d])", RegexOption.IGNORE_CASE)
private val UNCENSORED_WORDS = Regex("无码|無碼|破解版|(?<![a-z])uncen(?:sored)?(?![a-z])", RegexOption.IGNORE_CASE)
private val SUB_WORDS = Regex("中文字幕|中字")
private val SAMPLE_WORDS = Regex("(?<![a-z])(?:trailer|sample|preview)(?![a-z])|预告|預告|样片|樣片|试看|試看", RegexOption.IGNORE_CASE)
private val HEYDOUGA = Regex("heydouga[-_ ]*([0-9]{4})[-_ ]*([0-9]{3,6})", RegexOption.IGNORE_CASE)
private val SITE_PREFIX = Regex("^[a-z0-9-]+\\.(?:com|net|org|xyz|la|me|vip|cc|tv|top|info)@", RegexOption.IGNORE_CASE)
private val MEANINGLESS = Regex(
    "(?:v[0-9]+|[0-9]+(?: ?\\([0-9]+\\))?|document_[0-9]+.*|[0-9a-f]{16,}|video_?[0-9]*|vid_?[0-9]+|img_?[0-9]+|mmexport[0-9]+)",
    RegexOption.IGNORE_CASE,
)
private val VOLUME = Regex("(?:vol\\.?$S*[0-9]+|[0-9]{1,4}|[0-9]+$S*-$S*[0-9]+|cd$S*[0-9]+|part$S*[0-9]+|disc$S*[0-9]+)", RegexOption.IGNORE_CASE)
private val EMPTY_BRACKETS = Regex("【$S*】|\\[$S*]|\\($S*\\)|（$S*）")
private val BLANKS = Regex("$S+")
private val VIP = Regex("(?<![A-Za-z])VIP(?![A-Za-z])")
private val ENGLISH = Regex("[A-Za-z0-9][A-Za-z0-9 _.\\-]*[A-Za-z0-9]|[A-Za-z0-9]")
private val LABEL = Regex("[A-Z0-9]+")
private const val ENDS = " -_.,;:·|~、，。"


/** 照电脑上 `pikpak_hub/cloudimport.py` 的函数逐个搬的，用电脑生成的答案对照过（ImportRulesTest）。改一边要改另一边。 */
class ImportRules(val data: RuleData) {
    private val uselessWords = data.useless.joinToString("|") { Regex.escape(it) }
    private val uselessBracket = Regex("【[^】]*(?:$uselessWords|VIP)[^】]*】")
    private val uselessTag = Regex("#$NS*(?:$uselessWords|VIP)$NS*")
    private val uncensored = Regex(
        "(?<![a-z0-9])(" + data.uncensored.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) } +
            ")[-_ ]*(?:ppv[-_ ]*)?([0-9]{6})[-_]([0-9]{2,3})(?![0-9])",
        RegexOption.IGNORE_CASE,
    )

    /** 比对用：去空格、繁体按简体。 */
    fun simple(text: String): String = buildString { text.forEach { if (!it.isWhitespace()) append(data.trad[it] ?: it) } }

    // ---- 改名 ----

    /** 去站点水印、无用词（含这些词的【】段和 #话题整段去掉），整理空白和首尾符号。 */
    fun cleanName(stem: String): String {
        var text = SITE_PREFIX.replaceFirst(stem, "")
        for (mark in data.watermarks) {
            while (true) {
                val at = text.lowercase().indexOf(mark)
                if (at < 0) break
                text = text.substring(0, at) + text.substring(at + mark.length)
            }
        }
        text = uselessBracket.replace(text, " ")
        text = uselessTag.replace(text, " ")
        for (word in data.useless) text = text.replace(word, " ")
        text = VIP.replace(text, " ")
        text = EMPTY_BRACKETS.replace(text, " ")
        return BLANKS.replace(text, " ").trim { it in ENDS }
    }

    fun meaningless(stem: String): Boolean {
        val text = stem.trim()
        return stem.isEmpty() || MEANINGLESS.matches(text) || text.all { !it.isLetterOrDigit() }
    }

    private fun partNumber(value: String): Int = value.toIntOrNull() ?: (value[0].lowercaseChar().code - 96)

    /** 番号片的信息；不是番号返回 null。不要带扩展名。 */
    fun javName(raw: String): CodeInfo? {
        val text = cleanName(raw)                   // 先去掉水印，免得把站名当番号
        for (m in JAV.findAll(text)) {
            val letters = m.groupValues[1].lowercase()
            if (letters in data.codeStop) continue
            val marks = mutableSetOf<String>()
            var part = 0
            var pos = m.range.last + 1
            while (true) {
                val mark = MARK.matchAt(text, pos)
                if (mark != null) {
                    marks += mark.groupValues[1].lowercase()
                    pos = mark.range.last + 1
                    continue
                }
                val hit = (if (part == 0) PART.matchAt(text, pos) else null) ?: break
                part = partNumber(hit.groupValues.drop(1).first { it.isNotEmpty() })
                pos = hit.range.last + 1
            }
            val chinese = SUB_WORDS.containsMatchIn(raw)
            normalizedVersionMark(text).takeIf { it.isNotEmpty() }?.drop(1)?.lowercase()?.let(marks::add)
            return CodeInfo(
                code = letters.uppercase() + "-" + m.groupValues[2].toInt().toString().padStart(3, '0'),
                part = part,
                unc = "u" in marks || "uc" in marks || "ltx" in marks || UNCENSORED_WORDS.containsMatchIn(raw),
                sub = "c" in marks || "ch" in marks || "uc" in marks || chinese,
                c = marks == setOf("c") && !chinese,
            )
        }
        return null
    }

    /** -UC 无码又带中文字幕、-U 无码、-C 中文字幕。 */
    fun nameSuffix(info: CodeInfo): String = when {
        info.unc && info.sub -> "-UC"
        info.unc -> "-U"
        info.sub -> "-C"
        else -> ""
    }

    /** 分集写法：两集 -A / -B；三集以上 -CD1、-CD2…（不用 -C，免得和中文字幕版混淆）。 */
    fun partLabel(part: Int, total: Int = 0): String = when {
        part == 0 -> ""
        part <= 2 && total <= 2 -> "-" + "AB"[part - 1]
        else -> "-CD$part"
    }

    fun uncensoredCode(text: String): String? {
        uncensored.find(text)?.let { m ->
            val site = data.uncensored[m.groupValues[1].lowercase()] ?: return@let
            return "$site-${m.groupValues[2]}-${m.groupValues[3]}"
        }
        return HEYDOUGA.find(text)?.let { "Heydouga-${it.groupValues[1]}-${it.groupValues[2]}" }
    }

    /** 名字没意义时加最近一级有意义的文件夹名（遇到卷号再多带一级）；都没有就保留原名。 */
    fun prefixed(stem: String, folders: List<String>): String {
        val parts = ArrayDeque<String>()
        for (folder in folders.asReversed()) {
            val name = cleanName(folder)
            if (name.isEmpty()) continue
            if (VOLUME.matches(name)) {
                parts.addFirst(name)
                continue
            }
            if (!meaningless(name)) {
                parts.addFirst(name)
                break
            }
        }
        return if (parts.isEmpty()) stem else (parts + stem).joinToString(" ").trim()
    }

    /** 字幕语言：看视频名后面那一段；字幕名和视频名不一样时（[videoStem] 为空）看整个名字。 */
    fun subtitleLanguage(name: String, videoStem: String): String {
        val rest = stemOf(name).drop(videoStem.length).lowercase().trim { it in " ._-" }
        if (rest.isEmpty()) return ""
        val chinese = if (videoStem.isNotEmpty()) "中|简|繁" else "中文|中字|[简簡繁][体體中]"
        return when {
            Regex("(?:^|[._\\- ])(?:zh|chs|cht|chi|chn|zho|sc|tc|gb|big5|cn)(?:$|[._\\- ])|$chinese").containsMatchIn(rest) -> "zh"
            Regex("(?:^|[._\\- ])(?:en|eng|english)(?:$|[._\\- ])").containsMatchIn(rest) -> "en"
            Regex("(?:^|[._\\- ])(?:ja|jp|jpn|japanese)(?:$|[._\\- ])|日").containsMatchIn(rest) -> "ja"
            else -> "other"
        }
    }

    // ---- 去广告 ----

    /** 杂项、广告的原因；正常内容返回 null。 */
    fun junkReason(name: String, size: Long, folders: List<String>): String? {
        val key = simple(name)
        val lower = key.lowercase()
        val ext = extOf(name)
        if (name.lowercase() in data.junkNames) return "系统文件"
        if (folders.any { simple(it).lowercase() in data.junkFolders }) return "预览截图或宣传文件夹"
        if (ext in data.adFileExt && size < 30_000_000 && data.adFileWords.any { it.lowercase() in lower }) return "地址发布器、宣传文件"
        if (ext in IMAGE_EXT && size < 1_500_000 && (name.startsWith("_") || data.adImageWords.any { it.lowercase() in lower })) return "广告图片"
        if (ext in VIDEO_EXT && size < 60_000_000 && (data.adVideoWords.any { it in key } || SPACED_CJK.containsMatchIn(stemOf(name)))) return "广告短视频"
        return if (ext in data.junkExt) "种子、说明等无内容文件" else null
    }

    fun isSample(name: String): Boolean = SAMPLE_WORDS.containsMatchIn(name)

    /** 文件就叫 1、2 或 A、B 时是第几集；不是这样返回 null。 */
    fun barePart(stem: String): Int? = PART_ONLY.matchEntire(stem)?.let { partNumber(it.groupValues[1]) }

    // ---- 认人物、片商 ----

    /** 文件夹名 → 别名：文件夹名里的整段英文名、整段中文名，加上已知别名。 */
    fun personAliases(folders: List<String>): Map<String, List<String>> = folders.associateWith { folder ->
        val english = ENGLISH.findAll(folder).joinToString(" ") { it.value }.trim()
        val chinese = CJK.findAll(folder).joinToString("") { it.value }
        val names = listOf(english, chinese).filter { it.isNotEmpty() }.toMutableList()
        for (group in data.personAliases) {
            if (names.any { n -> group.any { simple(n).lowercase() == simple(it).lowercase() } }) names += group.filter { it !in names }
        }
        names
    }

    private fun aliasHit(alias: String, tokens: List<String>, plain: String, first: String): Int {
        if (CJK.containsMatchIn(alias)) {
            val key = simple(alias)
            return if (key.length >= 2 && key in plain) key.length * 3 else 0
        }
        val words = tokensOf(alias)
        if (words.isEmpty()) return 0
        val joined = words.joinToString("")
        if (words.size > 1 && tokens.windowed(words.size).any { it == words }) return joined.length
        if (joined.length >= 6 && joined in tokens) return joined.length
        return if (words.size == 1 && first == joined) joined.length else 0      // 短的单词名只认开头
    }

    /** 标题里认出的人物文件夹；认不出或有两个人一样像时返回 null。 */
    fun matchPerson(text: String, folders: Map<String, List<String>>): String? {
        val tokens = tokensOf(text)
        val plain = simple(text)
        val first = tokens.firstOrNull().orEmpty()
        var best: String? = null
        var score = 0
        var tie = false
        for ((folder, aliases) in folders) {
            val hit = aliases.maxOfOrNull { aliasHit(it, tokens, plain, first) } ?: 0
            if (hit > score) {
                best = folder
                score = hit
                tie = false
            } else if (hit > 0 && hit == score && folder != best) {
                tie = true
            }
        }
        return if (tie) null else best
    }

    /** 欧美片商：多个词的名字整段出现；一个词的名字要在开头、或者后面跟着 .com。 */
    fun matchStudio(text: String, folders: List<String>): String? {
        val tokens = tokensOf(text)
        val candidates = folders.filter { it !in data.notStudios }.associateWith { mutableListOf(it) }
        for ((alias, folder) in data.studioAliases) candidates[folder]?.add(alias)
        var best: String? = null
        var score = 0
        for ((folder, names) in candidates) {
            for (name in names) {
                val words = tokensOf(name)
                if (words.isEmpty()) continue
                val joined = words.joinToString("")
                var hit = if (words.size > 1 && tokens.windowed(words.size).any { it == words }) joined.length else 0
                tokens.forEachIndexed { i, token ->
                    if (token == joined && (i == 0 || tokens.getOrNull(i + 1) == "com" || joined.length >= 8)) hit = maxOf(hit, joined.length)
                }
                if (hit > score) {
                    best = folder
                    score = hit
                }
            }
        }
        return best
    }

    // ---- 归类 ----

    /** 文件名是不是这个番号（的这一集）。[part] 为 null 是哪一集都算。 */
    fun sameCode(name: String, uncensored: Boolean, code: String, part: Int? = null): Boolean {
        if (extOf(name) !in VIDEO_EXT) return false
        if (uncensored) return uncensoredCode(stemOf(name)) == code
        val info = javName(stemOf(name)) ?: return false
        return info.code == code && (part == null || part == info.part)
    }

    companion object {
        /** 是厂牌文件夹（大写字母、数字），不是主演文件夹。 */
        fun isLabel(path: String): Boolean = LABEL.matches(path.substringAfterLast('/'))
    }
}

// ---- 磁力链接、种子 ----

private val MAGNET = Regex("magnet:\\?[^$SPACES<>\"']+", RegexOption.IGNORE_CASE)
private val BTIH = Regex("xt=urn:btih:([0-9a-z]{32,40})", RegexOption.IGNORE_CASE)

/** 找显式写出的磁力和 ED2K 文件链接，按原文顺序去重。 */
fun findImportLinks(text: String): List<String> =
    (MAGNET.findAll(text) + ED2K_FILE_LINK.findAll(text))
        .sortedBy { it.range.first }
        .map { match -> if (match.value.startsWith("ed2k://", ignoreCase = true)) normalizeEd2kUri(match.value) else match.value }
        .distinctBy(::importLinkKey)
        .toList()

internal fun isImportLink(link: String): Boolean =
    link.startsWith("magnet:?", ignoreCase = true) || ED2K_FILE_LINK.matches(link)

fun importLinkKey(link: String): String {
    if (link.startsWith("ed2k://", ignoreCase = true)) {
        val hash = link.split('|', limit = 6).getOrNull(4)
        if (!hash.isNullOrEmpty()) return "ed2k:${hash.lowercase()}"
    }
    return magnetHash(link).ifEmpty { link }
}

/** 磁力里的 info hash，40 位小写；没有为空串。 */
fun magnetHash(link: String): String {
    val value = BTIH.find(link)?.groupValues?.get(1)?.lowercase() ?: return ""
    return if (value.length == 32) base32Hex(value) ?: value else value
}

private fun base32Hex(text: String): String? {
    var bits = 0L
    var count = 0
    val out = StringBuilder()
    for (c in text) {
        val v = "abcdefghijklmnopqrstuvwxyz234567".indexOf(c)
        if (v < 0) return null
        bits = (bits shl 5) or v.toLong()
        count += 5
        while (count >= 4) {
            count -= 4
            out.append("0123456789abcdef"[((bits shr count) and 15).toInt()])
            bits = bits and ((1L shl count) - 1)
        }
    }
    return out.toString()
}

class BadTorrent(message: String) : Exception(message)

/** .torrent 的内容 → 磁力链接（v1 info hash，带名字和 tracker）。 */
fun torrentToMagnet(data: ByteArray): String {
    if (data.size > 20_000_000) throw BadTorrent("种子文件太大")
    val meta = try {
        Bencode(data).value() as? Map<*, *>
    } catch (e: BadTorrent) {
        throw e
    } catch (_: Exception) {
        null
    } ?: throw BadTorrent("不是有效的种子文件")
    val info = meta["info"] as? Map<*, *> ?: throw BadTorrent("种子文件里没有 info")
    if ("pieces" !in info) throw BadTorrent("只支持普通（v1）种子")
    val span = (meta[Bencode.SPANS] as Map<*, *>)["info"] as IntRange
    val hash = sha1(data.copyOfRange(span.first, span.last + 1)).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    val name = (info["name.utf-8"] ?: info["name"]) as? ByteArray
    val params = mutableListOf("xt=urn:btih:$hash")
    if (name != null && name.isNotEmpty()) params += "dn=" + percent(name, keep = "/")
    val trackers = mutableListOf<ByteArray>()
    (meta["announce"] as? ByteArray)?.let { trackers += it }
    (meta["announce-list"] as? List<*>).orEmpty().forEach { tier -> (tier as? List<*>).orEmpty().forEach { (it as? ByteArray)?.let(trackers::add) } }
    trackers.map { it.decodeToString() }.distinct().take(20).forEach { params += "tr=" + percent(it.encodeToByteArray(), keep = "") }
    return "magnet:?" + params.joinToString("&")
}

private fun percent(data: ByteArray, keep: String): String = buildString {
    for (b in data.decodeToString().encodeToByteArray()) {
        val c = (b.toInt() and 255).toChar()
        if (c.code < 128 && (c.isLetterOrDigit() || c in "_.-~" || c in keep)) append(c) else append('%').append((b.toInt() and 255).toString(16).uppercase().padStart(2, '0'))
    }
}

/** 最小的 bencode 解析。字典另外记下每个键对应值的字节范围，算 info hash 用。 */
private class Bencode(private val data: ByteArray) {
    private var at = 0

    fun value(depth: Int = 0): Any {
        if (depth > 64) throw BadTorrent("不是有效的种子文件")
        when (val c = data[at].toInt().toChar()) {
            'i' -> {
                val end = find('e')
                return data.decodeToString(at + 1, end).toLong().also { at = end + 1 }
            }
            'l' -> {
                at++
                val out = mutableListOf<Any>()
                while (data[at].toInt().toChar() != 'e') out += value(depth + 1)
                at++
                return out
            }
            'd' -> {
                at++
                val out = mutableMapOf<String, Any>()
                val spans = mutableMapOf<String, IntRange>()
                while (data[at].toInt().toChar() != 'e') {
                    val key = (value(depth + 1) as ByteArray).decodeToString()
                    val start = at
                    out[key] = value(depth + 1)
                    spans[key] = start until at
                }
                at++
                out[SPANS] = spans
                return out
            }
            in '0'..'9' -> {
                val colon = find(':')
                val size = data.decodeToString(at, colon).toInt()
                val start = colon + 1
                if (size < 0 || start + size > data.size) throw BadTorrent("不是有效的种子文件")
                at = start + size
                return data.copyOfRange(start, at)
            }
            else -> throw BadTorrent("不是有效的种子文件：$c")
        }
    }

    private fun find(c: Char): Int {
        var i = at
        while (data[i].toInt().toChar() != c) i++
        return i
    }

    companion object {
        const val SPANS = "\u0000spans"
    }
}

/** 只给种子的 info hash 用，不做安全用途。 */
internal fun sha1(data: ByteArray): ByteArray {
    val h = intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())
    val padded = ByteArray(((data.size + 8) / 64 + 1) * 64)
    data.copyInto(padded)
    padded[data.size] = 0x80.toByte()
    val bits = data.size.toLong() * 8
    for (i in 0 until 8) padded[padded.size - 1 - i] = (bits ushr (8 * i)).toByte()
    val w = IntArray(80)
    for (block in padded.indices step 64) {
        for (i in 0 until 16) {
            val p = block + i * 4
            w[i] = ((padded[p].toInt() and 255) shl 24) or ((padded[p + 1].toInt() and 255) shl 16) or ((padded[p + 2].toInt() and 255) shl 8) or (padded[p + 3].toInt() and 255)
        }
        for (i in 16 until 80) w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
        var (a, b, c, d, e) = h
        for (i in 0 until 80) {
            val (f, k) = when {
                i < 20 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                i < 40 -> (b xor c xor d) to 0x6ED9EBA1
                i < 60 -> ((b and c) or (b and d) or (c and d)) to 0x8F1BBCDC.toInt()
                else -> (b xor c xor d) to 0xCA62C1D6.toInt()
            }
            val t = a.rotateLeft(5) + f + e + k + w[i]
            e = d
            d = c
            c = b.rotateLeft(30)
            b = a
            a = t
        }
        h[0] += a
        h[1] += b
        h[2] += c
        h[3] += d
        h[4] += e
    }
    return ByteArray(20) { (h[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
}
