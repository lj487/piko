package dev.piko.shared.viewer.plugins

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.KeptState
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.textDigest
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/*
 * 看片版的插件（用户 2026-12-03：小调整不编译、不重装；开放列表的筛选和排序、新视频归类和认人、「我的」里的脚本按钮）。
 *
 * 网盘 /_片库/插件 里的文件：*.json 是设置（见 ViewerConfig.kt），*.js 是脚本。手机读回来存一份，没网也能用。
 * 脚本新导入时是关着的，要人在「我的 → 插件」里打开才跑。脚本写普通的全局函数，进出都是 JSON：
 *   sortPeople(people)        人物墙：[{id, name, count, latest, favourite, kinds}]，返回 id 的数组（少了的不显示）
 *   recentAdded(items)        最近添加：[{id, name, path, created, size, unsorted}]，返回 id 的数组
 *   personVideos(input)       人物里的视频：{person: {id, name}, videos: [{id, name, created, size}]}，返回 id 的数组
 *   classify(videos)          新视频归类：[{id, name, path, created, size, code}]，返回 {id: [人名…]}，没写的照原来的规则
 *   actions()                 「我的」里的按钮：[{id, title, description}]
 *   run(input)                点了按钮：{action, videos: [{id, name, path, size, created, code}], folders: [路径…]}，
 *                             返回要做的事 [{op: "move", id, to}, {op: "rename", id, name}, {op: "pending", id}]，人确认了才做
 * 每次调用有时限，出错、超时、回的东西不对，这个插件这次就停下，那一处照没有插件的样子走，原因写在插件页上。
 * 几个插件都有同一个函数时，按文件名的顺序一个接一个：前一个的结果给后一个。
 */

/** 网盘里一个插件文件读回来的样子。 */
@Serializable
data class PluginFile(val name: String, val id: String = "", val hash: String = "", val text: String = "")

@Serializable
internal data class PluginsSaved(
    val files: List<PluginFile> = emptyList(),
    val on: Set<String> = emptySet(), // legacy name-only approval is intentionally not migrated
    val grants: Map<String, PluginGrant> = emptyMap(),
)

@Serializable
enum class PluginPermission(val label: String) {
    PEOPLE("读取人物列表并排序"),
    RECENT("读取最近添加并排序"),
    VIDEOS("读取人物视频并排序"),
    CLASSIFY("建议视频人物归类"),
    ACTION_READ("读取网盘文件信息并生成操作预览"),
    SUBTITLES("读取及整理配套字幕"),
    MOVE("移动文件与创建目标文件夹"),
    RENAME("修改文件名称"),
    PENDING("移入待删除目录"),
}

@Serializable
internal data class PluginGrant(val identity: String, val permissions: Set<PluginPermission>)

data class PluginAccess internal constructor(val account: String, val identity: String, val permissions: Set<PluginPermission>, val generation: Long)

internal fun PluginFile.identity(): String = textDigest(name + "\\n" + id + "\\n" + hash + "\\n" + text)

private fun permissionFor(hook: String): PluginPermission? = when (hook) {
    PluginHooks.PEOPLE -> PluginPermission.PEOPLE
    PluginHooks.RECENT -> PluginPermission.RECENT
    PluginHooks.VIDEOS -> PluginPermission.VIDEOS
    PluginHooks.CLASSIFY -> PluginPermission.CLASSIFY
    PluginHooks.ACTIONS, PluginHooks.RUN -> PluginPermission.ACTION_READ
    else -> null
}

internal fun validPluginPermissions(permissions: Set<PluginPermission>): Set<PluginPermission> =
    if (PluginPermission.ACTION_READ in permissions) permissions else permissions - setOf(PluginPermission.SUBTITLES, PluginPermission.MOVE, PluginPermission.RENAME, PluginPermission.PENDING)


enum class PluginKind { SETTINGS, SCRIPT }

data class PluginAction(val plugin: String, val id: String, val title: String, val description: String = "")

data class PluginInfo(
    val name: String,
    val kind: PluginKind,
    /** 设置文件一直算开着；脚本要人打开。 */
    val enabled: Boolean,
    /** 读不懂、出错、超时的原因；没问题为 null。 */
    val problem: String? = null,
    /** 设置文件里不对的项。 */
    val notes: List<String> = emptyList(),
    val hooks: Set<String> = emptySet(),
    val actions: List<PluginAction> = emptyList(),
    val identity: String = "",
    val permissions: Set<PluginPermission> = emptySet(),
    val account: String = "",
)

data class PluginsState(
    val plugins: List<PluginInfo> = emptyList(),
    /** 跑不了脚本（这个入口没有引擎）。 */
    val noEngine: Boolean = false,
    /** 读网盘没读成的原因。 */
    val problem: String? = null,
    /** 插件换了就加一，列表据此重排。 */
    val revision: Int = 0,
) {
    val actions: List<PluginAction> get() = plugins.filter { it.enabled && it.problem == null }.flatMap { it.actions }
}

/** 插件文件从哪来：网盘 /_片库/插件（没有这个文件夹为空），和读一个文件的正文。 */
internal interface PluginSource {
    suspend fun list(): List<FileStat>
    suspend fun read(file: FileStat): String
}

/** 能放进插件文件夹的名字：`名字.js`、`名字.json`，不带路径。 */
val PLUGIN_NAME = Regex("[^/\\\\]{1,80}\\.(js|json)", RegexOption.IGNORE_CASE)
const val PLUGIN_MAX = 1_000_000L

fun pluginKind(name: String): PluginKind = if (name.endsWith(".json", ignoreCase = true)) PluginKind.SETTINGS else PluginKind.SCRIPT

object PluginHooks {
    const val PEOPLE = "sortPeople"
    const val RECENT = "recentAdded"
    const val VIDEOS = "personVideos"
    const val CLASSIFY = "classify"
    const val ACTIONS = "actions"
    const val RUN = "run"
    val ALL = listOf(PEOPLE, RECENT, VIDEOS, CLASSIFY, ACTIONS, RUN)
}

class ViewerPlugins internal constructor(
    kept: PikoCacheStore,
    private val engine: ScriptEngine?,
    private val source: PluginSource,
    private val now: () -> Long,
    private val limits: Limits = Limits(),
) {
    internal class Limits(val load: Long = 5_000, val hook: Long = 3_000, val run: Long = 30_000)

    private class Loaded(val name: String, val runner: ScriptRunner, val thread: CoroutineDispatcher, val access: PluginAccess) {
        @kotlin.concurrent.Volatile
        var broken: String? = null
        var hooks: Set<String> = emptySet()
        var actions: List<PluginAction> = emptyList()
    }

    private val saved = KeptState(kept, PluginsSaved.serializer(), PluginsSaved(), "plugins")
    private val states = MutableStateFlow(PluginsState(noEngine = engine == null))
    val state: StateFlow<PluginsState> = states.asStateFlow()
    private val turn = Mutex()
    private var checkedAt = 0L
    private var account = ""
    private var generation = 0L

    @kotlin.concurrent.Volatile
    private var loaded: List<Loaded> = emptyList()

    suspend fun open(account: String) = turn.withLock {
        loaded = emptyList()
        this.account = account
        saved.open(account) { it.copy(on = emptySet()) }
        checkedAt = 0
        apply()
    }

    /** 再去网盘看一眼插件文件夹；[force] 以外十分钟内看过的不再看。没读成照旧用存着的。 */
    suspend fun refresh(force: Boolean = false, verifyContent: Boolean = false) = turn.withLock {
        if (!force && checkedAt > 0 && now() - checkedAt < FRESH) return@withLock
        checkedAt = now()
        try {
            val listed = source.list().filter { !it.isFolder && !it.trashed && PLUGIN_NAME.matches(it.name) && it.sizeBytes in 1..PLUGIN_MAX }
            // Ambiguous names never inherit a grant or execute.
            val grouped = listed.groupBy { it.name.lowercase() }
            val duplicates = grouped.values.filter { it.size > 1 }.flatten().map { it.name }
            val newest = grouped.values.mapNotNull { it.singleOrNull() }
            val old = saved.value.files.associateBy { it.name }
            val files = newest.map { file ->
                old[file.name]?.takeIf { !verifyContent && file.hash.isNotBlank() && it.id == file.id && it.hash == file.hash } ?: PluginFile(file.name, file.id, file.hash, source.read(file))
            }.sortedBy { it.name }
            if (files != saved.value.files) {
                val names = files.mapTo(HashSet()) { it.name }
                loaded = emptyList()
                check(saved.changeForDurably(account) { old -> old.copy(files = files, on = emptySet(),
                    grants = old.grants.filter { (name, grant) -> name in names && files.first { it.name == name }.identity() == grant.identity }) }) { "插件授权保存失败" }
                apply()
            }
            states.update { it.copy(problem = duplicates.takeIf { it.isNotEmpty() }?.joinToString("、", prefix = "同名插件已停用：")) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PikoLog.w(TAG, "Plugins not read: ${e::class.simpleName}")
            states.update { it.copy(problem = e.message ?: "没读成") }
        }
    }

    /** 打开、关上一个脚本。 */
    /** Writes require a successful fresh cloud read; cached scripts may only serve offline UI hooks. */
    suspend fun refreshForAction(): Boolean {
        refresh(force = true, verifyContent = true)
        return state.value.problem == null
    }

    /** Compatibility entry point grants only metadata hooks and action preview, never file writes. */
    suspend fun enable(name: String, on: Boolean) {
        val file = state.value.plugins.firstOrNull { it.name == name } ?: return
        setPermissions(name, file.identity, if (on) setOf(PluginPermission.PEOPLE, PluginPermission.RECENT,
            PluginPermission.VIDEOS, PluginPermission.CLASSIFY, PluginPermission.ACTION_READ) else emptySet(), file.account)
    }

    /** The permission dialog is tied to the exact bytes/version the user reviewed. */
    suspend fun setPermissions(name: String, identity: String, permissions: Set<PluginPermission>, expectedAccount: String = account) = turn.withLock {
        if (expectedAccount != account) return@withLock
        val file = saved.value.files.singleOrNull { it.name == name && pluginKind(it.name) == PluginKind.SCRIPT } ?: return@withLock
        if (file.identity() != identity) return@withLock
        val accepted = validPluginPermissions(permissions)
        loaded = emptyList()
        try {
            if (!saved.changeForDurably(account) { old ->
                old.copy(on = emptySet(), grants = if (accepted.isEmpty()) old.grants - name else old.grants + (name to PluginGrant(identity, accepted)))
            }) return@withLock
            apply()
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            states.update { it.copy(problem = "授权保存失败：${e.message.orEmpty()}") }
        }
    }

    fun access(action: PluginAction): PluginAccess? = loaded.firstOrNull {
        it.name == action.plugin && it.broken == null && PluginPermission.ACTION_READ in it.access.permissions &&
            it.actions.any { candidate -> candidate.id == action.id }
    }?.access

    fun authorized(action: PluginAction, grant: PluginAccess): Boolean = access(action) == grant


    /** 按存着的文件重新来一遍：设置合起来换上，开着的脚本重新载入。 */
    private suspend fun apply() {
        val files = saved.value.files.sortedBy { it.name }
        var config = ViewerConfig()
        val settings = mutableMapOf<String, PluginInfo>()
        for (file in files.filter { pluginKind(it.name) == PluginKind.SETTINGS }) {
            val (next, wrong) = readConfig(file.text, config)
            config = next
            settings[file.name] = PluginInfo(file.name, PluginKind.SETTINGS, true, problem = wrong.singleOrNull()?.takeIf { it == "不是 JSON 对象" }, notes = wrong)
        }
        ViewerTuning.config = config
        loaded = emptyList()
        generation++
        val scripts = files.filter { pluginKind(it.name) == PluginKind.SCRIPT && saved.value.grants[it.name]?.let { g -> g.identity == it.identity() && g.permissions.isNotEmpty() } == true }
        loaded = if (engine == null) emptyList() else scripts.map { file ->
            val grant = saved.value.grants.getValue(file.name)
            load(file, PluginAccess(account, grant.identity, grant.permissions, generation))
        }
        publish(files, settings)
        val running = loaded.filter { it.broken == null }
        if (files.isNotEmpty()) PikoLog.i(TAG, "Plugins: ${settings.size} settings, ${running.size}/${scripts.size} scripts running")
    }

    private var lastFiles: List<PluginFile> = emptyList()
    private var lastSettings: Map<String, PluginInfo> = emptyMap()

    private fun publish(files: List<PluginFile> = lastFiles, settings: Map<String, PluginInfo> = lastSettings) {
        lastFiles = files
        lastSettings = settings
        val byName = loaded.associateBy { it.name }
        val grants = saved.value.grants
        val infos = files.map { file ->
            settings[file.name] ?: run {
                val running = byName[file.name]
                val identity = file.identity()
                val grant = grants[file.name]?.takeIf { it.identity == identity }
                PluginInfo(
                    name = file.name,
                    kind = PluginKind.SCRIPT,
                    enabled = grant != null && grant.permissions.isNotEmpty(),
                    problem = if (grant != null && engine == null) "这个版本跑不了脚本" else running?.broken,
                    hooks = running?.hooks.orEmpty(),
                    actions = running?.actions.orEmpty(),
                    identity = identity,
                    permissions = grant?.permissions.orEmpty(),
                    account = account,
                )
            }
        }
        states.update { it.copy(plugins = infos, revision = it.revision + 1) }
    }

    private suspend fun load(file: PluginFile, access: PluginAccess): Loaded {
        @OptIn(ExperimentalCoroutinesApi::class)
        val thread = Dispatchers.Default.limitedParallelism(1)
        val runner = try {
            withContext(thread) { engine!!.open() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Loaded(file.name, ScriptRunner { _, _ -> null }, thread, access).apply {
                broken = "载入出错：${e.message ?: e::class.simpleName}"
            }
        }
        val plugin = Loaded(file.name, runner, thread, access)
        val reply = plugin.exec("__piko_load(${jsString(file.text)})", limits.load)
        if (reply != null) {
            (reply["error"] as? JsonPrimitive)?.let { plugin.broken = "载入出错：${it.content}" }
        }
        if (plugin.broken != null) return plugin
        plugin.hooks = PluginHooks.ALL.filterTo(HashSet()) { hook -> permissionFor(hook)?.let { it in access.permissions } == true && plugin.exec("__piko_has(${jsString(hook)})", limits.load)?.get("ok") == JsonPrimitive(true) }
        if (PluginHooks.ACTIONS in plugin.hooks && PluginHooks.RUN in plugin.hooks) {
            val listed = plugin.call(PluginHooks.ACTIONS, JsonNull, limits.hook) as? JsonArray
            plugin.actions = listed.orEmpty().mapNotNull { item ->
                val o = item as? JsonObject ?: return@mapNotNull null
                val id = o.text("id").takeIf { it.isNotBlank() && it.length <= 100 } ?: return@mapNotNull null
                PluginAction(file.name, id, o.text("title").ifBlank { id }.take(60), o.text("description").take(200))
            }.distinctBy { it.id }.take(20)
        }
        return plugin
    }

    /** 跑一段代码，回的 JSON 对象；超时、引擎出错时这个插件停下，给 null。 */
    private suspend fun Loaded.exec(code: String, limit: Long): JsonObject? = withContext(thread) {
        if (broken != null) return@withContext null
        val text = try {
            runner.eval(code, limit)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ScriptTimeout) {
            stop("超时（${limit / 1000.0} 秒内没做完）")
            return@withContext null
        } catch (e: Exception) {
            stop("脚本出错：${e.message ?: e::class.simpleName}")
            return@withContext null
        }
        val reply = text?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
        if (reply == null) stop("脚本没有回话")
        reply
    }

    /** 调一个函数：回的是函数的返回值；没有这个函数、出错、超时为 null（出错、超时这个插件就停下）。 */
    private suspend fun Loaded.call(function: String, input: JsonElement, limit: Long): JsonElement? {
        val reply = exec("__piko_call(${jsString(function)}, ${jsString(input.toString())})", limit) ?: return null
        (reply["error"] as? JsonPrimitive)?.let {
            stop("$function 出错：${it.content}")
            return null
        }
        return reply["ok"]
    }

    private fun Loaded.stop(why: String) {
        if (broken != null) return
        broken = why
        PikoLog.w(TAG, "Plugin stopped: $why")
        if (this in loaded) publish()
    }

    /** 有没有开着、没停下的插件管 [hook]。 */
    fun has(hook: String): Boolean = loaded.any { hook in it.hooks && it.broken == null }

    /** 一个接一个地问有 [hook] 的插件，前一个的结果给后一个。没有插件要管为 null。 */
    private suspend fun <T> chain(hook: String, start: T, input: (T) -> JsonElement, output: (JsonElement, T) -> T?): T? {
        val takers = loaded.filter { hook in it.hooks && it.broken == null }
        if (takers.isEmpty()) return null
        var current = start
        for (plugin in takers) {
            if (plugin !in loaded || permissionFor(hook)?.let { it in plugin.access.permissions } != true) continue
            val reply = plugin.call(hook, input(current), limits.hook) ?: continue
            if (plugin !in loaded) continue
            val next = output(reply, current)
            if (next == null) plugin.stop("$hook 回的格式不对") else current = next
        }
        return current
    }

    /** 人物墙；[people] 是照现在的排序、筛选排好的。 */
    suspend fun sortPeople(people: List<Person>, favourites: Set<String>): List<Person>? =
        chain(PluginHooks.PEOPLE, people, { list ->
            buildJsonArray {
                for (p in list) addJsonObject {
                    put("id", p.id)
                    put("name", p.name)
                    put("count", p.videoIds.size)
                    put("latest", p.latest)
                    put("favourite", p.id in favourites)
                    putJsonArray("kinds") { p.kinds.forEach { add(it.wire) } }
                }
            }
        }) { reply, list -> pick(reply, list) { it.id } }

    /** 最近添加。 */
    suspend fun recentAdded(items: List<RecentItem>): List<RecentItem>? =
        chain(PluginHooks.RECENT, items, { list ->
            buildJsonArray {
                for (v in list) addJsonObject {
                    put("id", v.id)
                    put("name", v.name)
                    put("path", v.path)
                    put("created", v.created)
                    put("size", v.size)
                    put("unsorted", v.unsorted)
                }
            }
        }) { reply, list -> pick(reply, list) { it.id } }

    /** 一个人的视频；[videos] 是照现在的排序、筛选排好的。 */
    suspend fun personVideos(person: Person, videos: List<FileStat>): List<FileStat>? =
        chain(PluginHooks.VIDEOS, videos, { list ->
            buildJsonObject {
                putJsonObject("person") {
                    put("id", person.id)
                    put("name", person.name)
                }
                putJsonArray("videos") {
                    for (v in list) addJsonObject {
                        put("id", v.id)
                        put("name", v.name)
                        put("created", v.createdTime)
                        put("size", v.sizeBytes)
                    }
                }
            }
        }) { reply, list -> pick(reply, list) { it.id } }

    /** 新视频归给谁：视频 id → 人名。插件没写的不在里面，照原来的规则。 */
    suspend fun classify(videos: List<ClassifyItem>): Map<String, List<String>> {
        if (videos.isEmpty()) return emptyMap()
        val known = videos.mapTo(HashSet()) { it.id }
        return chain(PluginHooks.CLASSIFY, emptyMap<String, List<String>>(), { _ ->
            buildJsonArray {
                for (v in videos) addJsonObject {
                    put("id", v.id)
                    put("name", v.name)
                    put("path", v.path)
                    put("created", v.created)
                    put("size", v.size)
                    put("code", v.code)
                }
            }
        }) { reply, before ->
            val o = reply as? JsonObject ?: return@chain null
            val got = o.mapNotNull { (id, names) ->
                if (id !in known) return@mapNotNull null
                val list = (names as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim() } ?: return@chain null
                id to list.filterNotNull().filter { it.isNotEmpty() && it.length <= 80 && '/' !in it }.distinct()
            }
            before + got
        }.orEmpty()
    }

    /** 点了插件的按钮：把 [input] 给它，拿回要做的事（还没核对，见 PluginActions）。没回话为 null。 */
    suspend fun run(action: PluginAction, input: JsonObject): JsonElement? {
        val access = access(action) ?: return null
        val plugin = loaded.firstOrNull { it.name == action.plugin && it.access == access } ?: return null
        val full = JsonObject(input + ("action" to JsonPrimitive(action.id)))
        val reply = plugin.call(PluginHooks.RUN, full, limits.run)
        return reply.takeIf { authorized(action, access) }
    }

    /** 插件回的 id 数组 → 原来的东西；不认得的 id 不要。不是数组为 null。 */
    private fun <T> pick(reply: JsonElement, list: List<T>, id: (T) -> String): List<T>? {
        val ids = (reply as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: return null } ?: return null
        val byId = list.associateBy(id)
        return ids.distinct().mapNotNull { byId[it] }
    }

    private companion object {
        const val TAG = "ViewerPlugins"
        const val FRESH = 10 * 60_000L
    }
}

/** 最近添加里的一项。 */
data class RecentItem(val id: String, val name: String, val path: String, val created: String, val size: Long, val unsorted: Boolean)

/** 等着归类的新视频。 */
data class ClassifyItem(val id: String, val name: String, val path: String, val created: String, val size: Long, val code: String)

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
