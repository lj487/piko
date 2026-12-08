package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.CodeInfo
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.JAV_ROOT
import dev.piko.shared.viewer.imports.NO_CENSOR
import dev.piko.shared.viewer.imports.PERSON_ROOT
import dev.piko.shared.viewer.imports.stemOf

/** 查重时的一份：视频、所在的文件夹、自己的字幕。 */
class Copy(val row: CatalogRow, val path: String, val subtitles: List<Pair<CatalogRow, String>>) {
    val where: String get() = "$path/${row.name}"
}

/** 内容一样的几份：留 [keep]，其余移走。 */
class SameFiles(val keep: Copy, val extra: List<Copy>)

/** 同一集或整理后待确认的几份，分不出留哪个。 */
class SameCode(val code: String, val part: Int, val copies: List<Copy>, val organizationGroupId: String? = null) {
    val key: String get() = organizationGroupId?.let { "organized-$it" } ?: "code-$code-$part"
}

class DuplicateReport(val same: List<SameFiles>, val unclear: List<SameCode>) {
    val extraBytes: Long get() = same.sumOf { group -> group.extra.sumOf { it.row.size } }
}

/** 认一个视频自己的字幕：同文件夹和“字幕”里“视频名.”开头的，几个视频名都对得上时归名字最长的。 */
class Copies(catalog: CatalogView) {
    private val subs = catalog.subtitles.groupBy { it.second }
    private val stems = catalog.videos.groupBy({ it.second }, { stemOf(it.first.name).lowercase() }).mapValues { it.value.toSet() }

    fun of(row: CatalogRow, path: String): Copy {
        val stem = stemOf(row.name).lowercase()
        val longer = stems[path].orEmpty().filter { it.length > stem.length && it.startsWith("$stem.") }
        val mine = listOf(path, "$path/字幕").flatMap { subs[it].orEmpty() }.filter { (sub, _) ->
            val low = sub.name.lowercase()
            low.startsWith("$stem.") && longer.none { low.startsWith("$it.") }
        }
        return Copy(row, path, mine)
    }
}

private val ROOT_ORDER = mapOf("日本番号" to 0, "按人物" to 1, "欧美片商" to 2, "其他" to 3)
private val CHINESE = setOf("zh", "chs", "cht", "zh-cn", "zh-tw", "zh-hans", "zh-hant", "chi", "zho", "sc", "tc")

/**
 * 库里的重复。规则照电脑的 `pikpak_hub/people.py`：指纹和大小都一样才算一样，留字幕最全的，
 * 一样全就留番号文件夹里的、最早保存的。同一集内容不一样的列出来问人。
 */
fun findDuplicates(catalog: CatalogView, rules: ImportRules, infoOf: (String) -> CodeInfo? = { rules.javName(stemOf(it)) }): DuplicateReport {
    val copies = Copies(catalog)
    fun copyOf(row: CatalogRow, path: String): Copy = copies.of(row, path)

    fun rank(copy: Copy): List<Comparable<*>> {
        val stem = stemOf(copy.row.name)
        val languages = copy.subtitles.map { (sub, _) -> sub.name.lowercase().drop(stem.length + 1).substringBeforeLast('.', "").substringBefore('.') }.toSet()
        val root = copy.path.split('/')[1]
        return listOf(languages.none { it in CHINESE }, -languages.size, -copy.subtitles.size, root == "日本番号" && personOfFolder(copy.path) != null, ROOT_ORDER[root] ?: 9, copy.row.created, copy.path, copy.row.name)
    }

    val byRank = Comparator<Copy> { a, b ->
        val x = rank(a)
        val y = rank(b)
        for (i in x.indices) {
            @Suppress("UNCHECKED_CAST")
            val c = (x[i] as Comparable<Any>).compareTo(y[i] as Any)
            if (c != 0) return@Comparator c
        }
        0
    }
    val groups = catalog.videos.filter { it.first.hash.isNotBlank() && it.first.size > 0 }
        .groupBy { it.first.hash.uppercase() to it.first.size }.values
    val exact = groups.filter { it.size > 1 }.map { rows -> rows.map { copyOf(it.first, it.second) }.sortedWith(byRank) }
        .map { SameFiles(it.first(), it.drop(1)) }
    val exactIds = exact.flatMapTo(HashSet()) { group -> (listOf(group.keep) + group.extra).map { it.row.id } }
    // 不把只凭大小的文件算作重复。不同指纹必须有完整且相同的尺寸、大小及至多一秒时长差。
    // 已有精确重复组独立保留，避免一个文件同时被两个组当作保留项。
    val metadata = catalog.videos.filter { (row, _) ->
        row.id !in exactIds && row.hash.isNotBlank() && row.size > 0 &&
            row.width > 0 && row.height > 0 && row.duration.isFinite() && row.duration > 0
    }.groupBy { (row, _) ->
        // Matching technical metadata does not establish that distinct known episodes
        // are the same content. Keep code/part boundaries even when byte counts match.
        val code = infoOf(row.name)
        Triple(row.size, row.width, row.height) to code?.let { it.code to it.part }
    }.values.flatMap { rows ->
        val buckets = mutableListOf<MutableList<Pair<CatalogRow, String>>>()
        for (row in rows.sortedBy { it.first.duration }) {
            val last = buckets.lastOrNull()
            if (last == null || row.first.duration - last.first().first.duration > 1.0) buckets += mutableListOf(row)
            else last += row
        }
        buckets.filter { it.size > 1 && it.map { row -> row.first.hash.uppercase() }.distinct().size > 1 }.map { bucket ->
            val sorted = bucket.map { copyOf(it.first, it.second) }.sortedWith(byRank)
            SameFiles(sorted.first(), sorted.drop(1))
        }
    }
    val same = exact + metadata
    val gone = same.flatMapTo(HashSet()) { group -> group.extra.map { it.row.id } }
    val coded = catalog.videos.filter { it.first.id !in gone && it.second.startsWith("$JAV_ROOT/") && !it.second.startsWith("$JAV_ROOT/$NO_CENSOR") }
        .mapNotNull { (row, path) -> infoOf(row.name)?.let { Triple(it.code, it.part, row to path) } }
    val unclear = coded.groupBy { it.first to it.second }.filter { it.value.size > 1 }
        .map { (key, list) -> SameCode(key.first, key.second, list.map { copyOf(it.third.first, it.third.second) }.sortedWith(byRank)) }
        .filter { group -> group.copies.none { "多版本" in it.row.name } || group.copies.count { "多版本" !in it.row.name } > 1 }
    return DuplicateReport(same.sortedBy { it.keep.where }, unclear.sortedBy { it.code + it.part })
}

/**
 * 多余的一份和它自己的字幕要移到哪里：文件 ID → `/_待删除/重复/<原文件夹>`。字幕先移。
 * [stay] 是留下的那几份：它们也用的字幕（两份视频同名、只有扩展名不同）不移。
 */
fun movesOf(copy: Copy, stay: List<Copy> = emptyList()): List<Pair<String, String>> {
    val needed = stay.flatMapTo(HashSet()) { other -> other.subtitles.map { it.first.id } }
    return copy.subtitles.filter { it.first.id !in needed }.map { (sub, path) -> sub.id to "$DUPLICATE_TRASH$path" } + (copy.row.id to "$DUPLICATE_TRASH${copy.path}")
}

const val DUPLICATE_TRASH = "/_待删除/重复"

/** 查重只许移到这里面。 */
fun duplicateMayPutInto(path: String): Boolean =
    path.startsWith("$DUPLICATE_TRASH$PERSON_ROOT/") || path.startsWith("$DUPLICATE_TRASH$JAV_ROOT/") || path.startsWith("$DUPLICATE_TRASH/欧美片商/") || path.startsWith("$DUPLICATE_TRASH/其他")
