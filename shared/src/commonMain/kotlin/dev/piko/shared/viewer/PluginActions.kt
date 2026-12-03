package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.plugins.PluginAction
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/*
 * 插件的按钮（见 plugins/Plugins.kt）：给脚本网盘目录，它回一张要做的事，这里逐项核对，人确认了再做。
 * 只许：移到片库四个文件夹下面的文件夹（没有就建）、改名（扩展名不变）、移到 /_待删除/插件。不永久删除。
 * 做的时候每一步照样过只看闸门（PikPakImportCloud 的移动、改名、建文件夹都是一字不差的放行）。
 */

/** 核对过的一张单子。 */
class PluginPlan(
    val action: PluginAction,
    /** 目标文件夹路径 → 要移进去的文件 id。 */
    val moves: Map<String, List<String>>,
    /** id → 新名字。 */
    val renames: Map<String, String>,
    /** 移到待删除的。 */
    val pending: List<String>,
    /** 不做的，和原因。 */
    val skipped: List<String>,
    /** 给人看的几行例子。 */
    val examples: List<String>,
) {
    val total: Int get() = moves.values.sumOf { it.size } + renames.size + pending.size
}

class PluginDone(val done: Int, val failed: Int, val reason: String?)

internal const val PLUGIN_PENDING = "/$PENDING_DELETE_FOLDER/插件"
private val LIBRARY_ROOT_NAMES = setOf("按人物", "日本番号", "欧美片商", "其他")
private const val MOST_OPS = 2000
private const val MOST_VIDEOS = 20_000

/** 给脚本的网盘目录：视频（不含待删除、片库自己的、隐藏的）和文件夹的路径。 */
internal fun pluginSnapshot(view: CatalogView, rules: ImportRules?): JsonObject {
    fun shown(path: String) = path.split('/').drop(1).none { it.startsWith(".") } && !path.startsWith("/$PENDING_DELETE_FOLDER") && !path.startsWith("/$LIBRARY_FOLDER")
    return buildJsonObject {
        putJsonArray("videos") {
            view.rows.values.asSequence().filter { it.isVideo }.mapNotNull { row -> view.pathOf(row.parent)?.takeIf(::shown)?.let { row to it } }
                .take(MOST_VIDEOS).forEach { (row, path) ->
                    addJsonObject {
                        put("id", row.id)
                        put("name", row.name)
                        put("path", path)
                        put("size", row.size)
                        put("created", row.created)
                        put("code", rules?.javName(stemOf(row.name))?.code.orEmpty())
                    }
                }
        }
        putJsonArray("folders") {
            view.rows.values.filter { it.isFolder }.mapNotNull { view.pathOf(it.id)?.takeIf(::shown) }.sorted().forEach { add(it) }
        }
    }
}

/** 脚本回的单子 → 核对过的 [PluginPlan]。 */
internal fun pluginPlan(action: PluginAction, reply: JsonElement?, view: CatalogView): PluginPlan {
    val skipped = mutableListOf<String>()
    val ops = (reply as? JsonArray) ?: run {
        skipped += "插件回的不是一张单子"
        JsonArray(emptyList())
    }
    if (ops.size > MOST_OPS) skipped += "一次最多 $MOST_OPS 项，多的没要"
    val moves = LinkedHashMap<String, MutableList<String>>()
    val renames = LinkedHashMap<String, String>()
    val pending = mutableListOf<String>()
    val placed = HashSet<String>()
    val examples = mutableListOf<String>()
    for (item in ops.take(MOST_OPS)) {
        val o = item as? JsonObject
        val op = o?.text("op").orEmpty()
        val id = o?.text("id").orEmpty()
        val row = view.rows[id]?.takeIf { !it.isFolder }
        val from = row?.let { view.pathOf(it.parent) }
        if (row == null || from == null || from.startsWith("/$PENDING_DELETE_FOLDER") || from.startsWith("/$LIBRARY_FOLDER")) {
            skipped += "不认得的文件 ${id.take(30)}"
            continue
        }
        when (op) {
            "move" -> {
                val to = libraryPath(o?.text("to").orEmpty())
                when {
                    to == null -> skipped += "${row.name}：只能移到片库四个文件夹下面"
                    to == from -> skipped += "${row.name}：已经在那里"
                    !placed.add(id) -> skipped += "${row.name}：同一个文件只能挪一次"
                    else -> {
                        moves.getOrPut(to) { mutableListOf() } += id
                        if (examples.size < 6) examples += "${row.name} → $to"
                    }
                }
            }
            "rename" -> {
                val name = o?.text("name").orEmpty().trim()
                when {
                    !fileName(name) -> skipped += "${row.name}：新名字不能用"
                    extOf(name) != extOf(row.name) -> skipped += "${row.name}：不能改扩展名"
                    name == row.name -> skipped += "${row.name}：名字没变"
                    id in renames -> skipped += "${row.name}：同一个文件只能改一次名"
                    else -> {
                        renames[id] = name
                        if (examples.size < 6) examples += "${row.name} 改名为 $name"
                    }
                }
            }
            "pending" -> if (!placed.add(id)) {
                skipped += "${row.name}：同一个文件只能挪一次"
            } else {
                pending += id
                if (examples.size < 6) examples += "${row.name} 移到待删除"
            }
            else -> skipped += "不认得的操作 ${op.take(20)}"
        }
    }
    return PluginPlan(action, moves, renames, pending, skipped, examples)
}

/** 照单子做。每一步都过只看闸门；拦下了就停，说是哪里。 */
internal suspend fun applyPluginPlan(context: WorkContext, plan: PluginPlan): PluginDone {
    val cloud = context.importCloud() ?: return PluginDone(0, plan.total, "没登录")
    val folders = ImportFolders(cloud)
    var done = 0
    var failed = 0
    var reason: String? = null
    suspend fun step(count: Int, block: suspend () -> Unit) {
        if (reason != null) {
            failed += count
            return
        }
        try {
            block()
            done += count
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed += count
            reason = context.reason(e)
        }
    }
    for ((path, ids) in plan.moves) {
        var target: String? = null
        step(0) { target = folders.ensure(path) }
        val folder = target
        for (chunk in ids.chunked(100)) step(chunk.size) { cloud.move(chunk, folder ?: throw IllegalStateException("没建成 $path")) }
    }
    for ((id, name) in plan.renames) step(1) { cloud.rename(id, name) }
    if (plan.pending.isNotEmpty()) {
        var target: String? = null
        step(0) { target = folders.ensure(PLUGIN_PENDING) }
        val folder = target
        for (chunk in plan.pending.chunked(100)) step(chunk.size) { cloud.move(chunk, folder ?: throw IllegalStateException("没建成待删除")) }
    }
    return PluginDone(done, failed, reason)
}

/** 片库四个文件夹下面的路径，规整成 `/日本番号/ABC`；别处为 null。 */
private fun libraryPath(path: String): String? {
    val parts = path.trim().trim('/').split('/').map { it.trim() }
    if (parts.isEmpty() || parts[0] !in LIBRARY_ROOT_NAMES || parts.size > 6) return null
    if (parts.any { !folderName(it) }) return null
    return "/" + parts.joinToString("/")
}

private fun folderName(name: String) = name.isNotEmpty() && name.length <= 100 && !name.startsWith("_") && !name.startsWith(".") && '\\' !in name && '/' !in name

private fun fileName(name: String) = name.isNotEmpty() && name.length <= 200 && !name.startsWith(".") && '/' !in name && '\\' !in name

private fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
