package dev.piko.shared.viewer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class AlikeKind(val wire: String) {
    /** 同一个视频的几份：换过编码、画质、名字。 */
    SAME("same"),

    /** 短的在长的里面；第一个是长的。 */
    PART("part"),

    /** 直播录像，录制时间有重叠。 */
    LIVE("live"),
}

class AlikeFile(
    val id: String,
    val name: String,
    val folder: String,
    val size: Long,
    val hash: String,
    val seconds: Double,
    val width: Int,
    val height: Int,
    val subtitles: Int,
    /** 直播保存记着的，不能移走。 */
    val locked: Boolean,
) {
    val where: String get() = "$folder/$name"
}

/** 电脑比出来的一组。[files] 排好了，第一个建议留；[at] 是短的从长的第几秒开始。 */
class AlikeGroup(val kind: AlikeKind, val note: String, val at: Double, val files: List<AlikeFile>) {
    val key: String = kind.wire + files.map { it.id }.sorted().joinToString("-", prefix = "-")

    /** 一开始勾上（留着）的。片段和录像不替人决定，全留。 */
    val kept: Set<String> get() = if (kind == AlikeKind.SAME) files.filterIndexed { i, file -> i == 0 || file.locked }.mapTo(mutableSetOf()) { it.id } else files.mapTo(mutableSetOf()) { it.id }

    /** 照建议留的话能省多少；片段是短的那个，录像不算。 */
    val extra: Long get() = if (kind == AlikeKind.LIVE) 0 else files.drop(1).filter { !it.locked }.sumOf { it.size }
}

/** 照现在的目录：已经不在原处（移走、删掉、改过）的文件不列，剩不到两个的组不列。 */
internal fun AlikeReport.present(view: CatalogView): AlikeReport {
    fun here(file: AlikeFile) = view.rows[file.id]?.let { it.name == file.name && it.size == file.size && it.hash.uppercase() == file.hash && view.pathOf(it.parent) == file.folder } == true
    val shown = groups.mapNotNull { group ->
        val files = group.files.filter(::here)
        when {
            files.size == group.files.size -> group
            files.size >= 2 -> AlikeGroup(group.kind, group.note, group.at, files)
            else -> null
        }
    }
    return AlikeReport(updated, waiting, shown)
}

/** `/_片库/查重-<时间>.json`。[waiting] 是电脑还没比完的对数。 */
class AlikeReport(val updated: String, val waiting: Int, val groups: List<AlikeGroup>) {
    companion object {
        private val HASH = Regex("[0-9A-F]{40}")

        /** 读不懂、版本不认识为 null；单个读不懂的跳过。 */
        fun parse(text: String): AlikeReport? {
            val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
            if (root.word("version") != "1") return null
            val groups = (root["groups"] as? JsonArray ?: return null).mapNotNull { each ->
                val group = each as? JsonObject ?: return@mapNotNull null
                val kind = AlikeKind.entries.firstOrNull { it.wire == group.word("k") } ?: return@mapNotNull null
                val files = (group["files"] as? JsonArray).orEmpty().mapNotNull { fileOf(it as? JsonObject ?: return@mapNotNull null) }.distinctBy { it.id }
                AlikeGroup(kind, group.word("note"), group.word("at").toDoubleOrNull() ?: 0.0, files).takeIf { files.size >= 2 }
            }
            return AlikeReport(root.word("updated"), root.word("waiting").toIntOrNull() ?: 0, groups.distinctBy { it.key })
        }

        private fun JsonObject.word(key: String): String = (this[key] as? JsonPrimitive)?.content.orEmpty()

        private fun fileOf(item: JsonObject): AlikeFile? {
            val id = item.word("id")
            val name = item.word("name")
            val folder = item.word("folder")
            val size = item.word("size").toLongOrNull() ?: return null
            val hash = item.word("hash")
            // 只认片库四个文件夹里的
            if (id.isEmpty() || name.isEmpty() || size <= 0 || !HASH.matches(hash) || !duplicateMayPutInto(DUPLICATE_TRASH + folder)) return null
            return AlikeFile(
                id, name, folder, size, hash, item.word("s").toDoubleOrNull() ?: 0.0, item.word("w").toIntOrNull() ?: 0, item.word("h").toIntOrNull() ?: 0,
                item.word("subs").toIntOrNull() ?: 0, item.word("lock") == "1",
            )
        }
    }
}

/** 看画面时取哪些地方（0 到 1）。 */
val ALIKE_MOMENTS = listOf(0.2, 0.5, 0.8)

/** 这一组里 [file] 该取哪些地方，看的是同样的内容。 */
fun AlikeGroup.momentsOf(file: AlikeFile): List<Double> {
    val short = files.lastOrNull { it.seconds > 0 } ?: return ALIKE_MOMENTS
    if (kind != AlikeKind.PART || file.id == short.id || file.seconds <= 0) return ALIKE_MOMENTS
    return ALIKE_MOMENTS.map { ((at + short.seconds * it) / file.seconds).coerceIn(0.0, 0.99) }
}

/** 这一组两两不是重复，要告诉电脑的：最多 [most] 对。 */
fun AlikeGroup.pairs(most: Int = 45): List<Pair<String, String>> =
    files.flatMapIndexed { i, one -> files.drop(i + 1).map { one.id to it.id } }.take(most)
