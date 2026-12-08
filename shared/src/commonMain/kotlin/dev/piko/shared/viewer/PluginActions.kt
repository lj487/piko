package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.plugins.PluginAction
import dev.piko.shared.viewer.plugins.PluginAccess
import dev.piko.shared.viewer.plugins.PluginPermission
import dev.piko.shared.viewer.imports.ImportProblem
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
    internal val access: PluginAccess? = null,
    internal val sourceDigest: String = "",
    internal val sourceIds: Set<String> = emptySet(),
    internal val sourceRows: Map<String, CatalogRow> = emptyMap(),
) {
    val total: Int get() = moves.values.sumOf { it.size } + renames.size + pending.size
}

class PluginDone(val done: Int, val failed: Int, val reason: String?)

internal const val PLUGIN_PENDING = "/$PENDING_DELETE_FOLDER/插件"
private val LIBRARY_ROOT_NAMES = setOf("按人物", "日本番号", "欧美片商", "其他")
private const val MOST_OPS = 2000
private const val MOST_VIDEOS = 20_000

/** Never expose or mutate app metadata, pending-delete, dot-hidden paths or files. */
private fun pluginVisible(path: String): Boolean {
    val parts = path.split('/').filter { it.isNotEmpty() }
    return parts.firstOrNull() !in setOf(PENDING_DELETE_FOLDER, LIBRARY_FOLDER) &&
        parts.none { it.startsWith(".") || (it.startsWith("_") && it != "_导入中") }
}

private fun pluginRows(view: CatalogView, subtitles: Boolean): List<Pair<CatalogRow, String>> =
    view.rows.values.asSequence().filter { it.isVideo || (subtitles && it.isSubtitle) }
        .filter { !it.name.startsWith(".") && !it.name.startsWith("_") }
        .mapNotNull { row -> view.pathOf(row.parent)?.takeIf(::pluginVisible)?.let { row to it } }
        .sortedBy { it.first.id }.take(MOST_VIDEOS).toList()

internal fun pluginSnapshot(view: CatalogView, rules: ImportRules?, subtitles: Boolean = false): JsonObject {
    val rows = pluginRows(view, subtitles)
    return buildJsonObject {
        putJsonArray("videos") {
            rows.filter { it.first.isVideo }.forEach { (row, path) ->
                addJsonObject {
                    put("id", row.id); put("name", row.name); put("path", path)
                    put("size", row.size); put("created", row.created)
                    put("code", rules?.javName(stemOf(row.name))?.code.orEmpty())
                }
            }
        }
        if (subtitles) putJsonArray("subtitles") {
            rows.filter { it.first.isSubtitle }.forEach { (row, path) ->
                addJsonObject {
                    put("id", row.id); put("name", row.name); put("path", path)
                    put("size", row.size); put("created", row.created)
                }
            }
        }
        putJsonArray("folders") {
            view.rows.values.filter { it.isFolder }.mapNotNull { view.pathOf(it.id)?.takeIf(::pluginVisible) }.sorted().take(MOST_VIDEOS).forEach { add(it) }
        }
    }
}

internal fun pluginSourceDigest(view: CatalogView, ids: Set<String>): String = textDigest(buildString {
    ids.sorted().forEach { id ->
        val row = view.rows[id]
        append(kotlinx.serialization.json.buildJsonArray {
            listOf(id, row?.parent.orEmpty(), row?.name.orEmpty(), row?.size?.toString().orEmpty(), row?.hash.orEmpty(),
                row?.created.orEmpty(), row?.let { view.pathOf(it.parent) }.orEmpty()).forEach { add(it) }
        }).append('\n')
    }
})

/** 脚本回的单子 → 核对过的 [PluginPlan]。 */
internal fun pluginPlan(action: PluginAction, reply: JsonElement?, view: CatalogView,
    permissions: Set<PluginPermission>, access: PluginAccess? = null): PluginPlan {
    val allowedIds = if (PluginPermission.ACTION_READ in permissions)
        pluginRows(view, PluginPermission.SUBTITLES in permissions).mapTo(HashSet()) { it.first.id } else emptySet()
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
        val row = view.rows[id]?.takeIf { id in allowedIds && !it.isFolder }
        val from = row?.let { view.pathOf(it.parent) }
        if (row == null || from == null || !pluginVisible(from)) {
            skipped += "不认得的文件 ${id.take(30)}"
            continue
        }
        val required = when (op) {
            "move" -> PluginPermission.MOVE
            "rename" -> PluginPermission.RENAME
            "pending" -> PluginPermission.PENDING
            else -> null
        }
        if (required != null && required !in permissions) {
            skipped += "${row.name}：未授权 ${required.label}"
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
    val ids = (moves.values.flatten() + renames.keys + pending).toSet()
    return PluginPlan(action, moves.mapValues { it.value.toList() }.toMap(), renames.toMap(), pending.toList(),
        skipped.toList(), examples.toList(), access, pluginSourceDigest(view, ids), ids, view.rows.filterKeys { it in ids })
}

/** 照单子做。每一步都过只看闸门；拦下了就停，说是哪里。 */
internal suspend fun applyPluginPlan(context: WorkContext, plan: PluginPlan, owner: String, authorized: () -> Boolean): PluginDone {
    if (!authorized() || context.owner != owner) return PluginDone(0, plan.total, "插件权限已变化，请重新预览")
    val cloud = context.importCloud(owner) ?: return PluginDone(0, plan.total, "没登录")
    fun guard() {
        if (context.owner != owner || !authorized()) throw ImportProblem("插件权限已撤销或账号已变化")
    }
    val expected = plan.sourceRows.toMutableMap()
    fun matches(id: String, located: dev.piko.shared.viewer.imports.Located): Boolean {
        val row = expected[id] ?: return false
        return !located.item.isFolder && row.parent == located.parent && row.name == located.item.name &&
            row.size == located.item.size && row.hash.equals(located.item.hash, ignoreCase = true)
    }
    fun updateExpected(id: String, parent: String? = null, name: String? = null) {
        val row = expected.getValue(id)
        expected[id] = CatalogRow(row.id, parent ?: row.parent, name ?: row.name, false, row.size, row.hash, row.created)
    }
    try {
        for (ids in plan.sourceIds.toList().chunked(100)) {
            guard()
            val current = cloud.locate(ids) ?: throw ImportProblem("无法核验源文件")
            if (ids.any { id -> current[id]?.let { matches(id, it) } != true }) throw ImportProblem("源文件已变化，请重新预览")
        }
    } catch (e: CancellationException) { throw e } catch (e: Exception) {
        return PluginDone(0, plan.total, context.reason(e))
    }
    suspend fun exactFolder(path: String): String {
        var parent = ""
        for (name in path.split('/').filter { it.isNotEmpty() }) {
            guard()
            val same = cloud.list(parent).filter { it.name.equals(name, ignoreCase = true) }
            if (same.size > 1 || same.any { !it.isFolder || it.name != name }) throw ImportProblem("目标目录重名或类型冲突")
            parent = same.singleOrNull()?.id ?: run {
                guard()
                val id = cloud.mkdir(parent, name)
                val confirmed = cloud.list(parent).filter { it.name.equals(name, ignoreCase = true) }
                if (confirmed.singleOrNull()?.let { it.id == id && it.isFolder && it.name == name } != true)
                    throw ImportProblem("目标目录创建核验失败")
                id
            }
        }
        return parent
    }
    suspend fun moveChecked(ids: List<String>, target: String) {
        guard()
        val located = cloud.locate(ids) ?: throw ImportProblem("无法核验源文件")
        if (ids.any { id -> located[id]?.let { matches(id, it) } != true }) throw ImportProblem("源文件已变化")
        val existing = cloud.list(target).map { it.name.lowercase() }.toSet()
        val names = ids.map { located.getValue(it).item.name.lowercase() }
        if (names.distinct().size != names.size || names.any { it in existing }) throw ImportProblem("目标文件重名，未覆盖")
        guard()
        cloud.move(ids, target)
        ids.forEach { updateExpected(it, parent = target) }
    }
    suspend fun renameChecked(id: String, name: String) {
        guard()
        val from = cloud.locate(listOf(id))?.get(id)?.takeIf { matches(id, it) } ?: throw ImportProblem("源文件已变化")
        if (cloud.list(from.parent).any { it.id != id && it.name.equals(name, ignoreCase = true) }) throw ImportProblem("目标名称冲突，未覆盖")
        guard()
        cloud.rename(id, name)
        updateExpected(id, name = name)
    }
    var done = 0
    var failed = 0
    var reason: String? = null
    suspend fun step(count: Int, block: suspend () -> Unit) {
        if (reason != null) {
            failed += count
            return
        }
        try {
            guard()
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
        step(0) { target = exactFolder(path) }
        val folder = target
        for (chunk in ids.chunked(100)) step(chunk.size) { moveChecked(chunk, folder ?: throw IllegalStateException("没建成 $path")) }
    }
    for ((id, name) in plan.renames) step(1) { renameChecked(id, name) }
    if (plan.pending.isNotEmpty()) {
        var target: String? = null
        step(0) { target = exactFolder(PLUGIN_PENDING) }
        val folder = target
        for (chunk in plan.pending.chunked(100)) step(chunk.size) { moveChecked(chunk, folder ?: throw IllegalStateException("没建成待删除")) }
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

private fun folderName(name: String) = name.isNotEmpty() && name.length <= 100 && !name.startsWith("_") && !name.startsWith(".") && name.none { it.code < 32 || it.code == 127 } && '\\' !in name && '/' !in name

private fun fileName(name: String) = name.isNotEmpty() && name.length <= 200 && !name.startsWith(".") && !name.startsWith("_") && name.none { it.code < 32 || it.code == 127 } && '/' !in name && '\\' !in name

private fun extOf(name: String) = name.substringAfterLast('.', "").lowercase()

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
