package dev.piko.shared.viewer

import dev.piko.shared.viewer.plugins.PLUGIN_NAME
import dev.piko.shared.viewer.plugins.PLUGIN_MAX
import dev.piko.shared.viewer.plugins.PLUGIN_STAGED_NAME
import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.IMPORT_ROOT
import dev.piko.shared.viewer.imports.isImportLink
import io.github.nihildigit.pikpak.PikPakDomain
import io.github.nihildigit.pikpak.PikPakException
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.api.Send
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.Volatile

/** 看片版的总开关。iOS 与桌面 Viewer 入口会设置 [gate]；没设置时各处照原样。 */
object ViewerMode {
    @Volatile
    var gate: ViewOnlyGate? = null

    val active: Boolean get() = gate != null

    /** 文件页这些原版的改动要不要拦：看片版、又没有完全放开时拦。 */
    val locked: Boolean get() = gate?.let { it.writes != ViewerWrites.ALL } ?: false

    /** 人物、观看记录这些看片版自己的数据，和 [gate] 一起在 Viewer 入口里设。 */
    @Volatile
    var data: ViewerData? = null

    const val REFUSED = "只看模式：可更新片库，不能修改原始资源"
}

/** 看片版改网盘放开到哪一步。在「我的」里选，按账号存，一直保持到再改。 */
enum class ViewerWrites {
    /** 只看模式保护原始文件；允许片库元数据及图片的受限写入。 */
    VIEW,

    /** 放开看片版的功能：它们在做的时候不逐字核对；文件页照样不能改，永久删除、清空回收站、分享照样拦。 */
    LIBRARY,

    /** 完全放开：和原版一样，什么都不拦。 */
    ALL,
}

/**
 * 看片版拒绝了一个会改网盘的请求，请求没有发出去。
 *
 * 用 SDK 的异常类型：各处已有的失败处理照样接得住。httpStatus 取 403，调用方据此当作明确拒绝，不重试也不去核对。
 */
class ViewOnlyException(reason: String = ViewerMode.REFUSED) : PikPakException(
    errorCode = -1,
    errorMessage = "view_only",
    errorDescription = reason,
    httpStatus = 403,
)

/**
 * 网盘请求的总出口：只放行读取、登录和验证，其余一律拦下。
 *
 * 默认拒绝：SDK 以后多出的写接口不在放行表里，自然被拦。写操作要先在 permitting… 里说清楚做什么，
 * 期间只有内容一字不差的那一个请求放行：
 * - [permittingMove]：把这些文件移到这个文件夹。删除改成移到“_待删除”、整理、查重用。
 * - [permittingFolder]：在“改动”里建一个改动文件夹。
 * - [permittingNewFolder]：在这个文件夹里建这个名字的文件夹。整理用。
 * - [permittingRename]：把这个文件改成这个名字。整理用。
 * - [permittingOffline]：让 PikPak 下载这条磁力或 ED2K 链接，存到这个文件夹。
 * - [permittingUpload]：往这个文件夹传这一张小图。海报、大头照用。
 *
 * 能对哪些文件、哪些文件夹做，由用的地方管（整理见 importMayPutInto）。永久删除、清空回收站、分享没有放行的办法。
 */
class ViewOnlyGate {
    private class Request(val method: String, val host: String, val path: String, val hasQuery: Boolean, val body: String?, val query: Map<String, List<String>>) {
        val json: JsonObject? by lazy { runCatching { Json.parseToJsonElement(body.orEmpty()) }.getOrNull() as? JsonObject }
    }

    /** 一次放行：[what] 是做什么（写日志用），[allows] 放不放，[differs] 说没放时哪几项没对上，只说名字。 */
    private class Permit(val what: String, val allows: (Request) -> Boolean, val differs: (Request) -> List<String>)

    /** 放开到哪一步，设置里改。默认只看。 */
    @Volatile
    var writes: ViewerWrites = ViewerWrites.VIEW

    private val turn = Mutex()
    private val permit = MutableStateFlow<Permit?>(null)

    private suspend fun <T> permitting(what: String, allows: (Request) -> Boolean, differs: (Request) -> List<String>, block: suspend () -> T): T = turn.withLock {
        if (writes == ViewerWrites.VIEW && what in RESOURCE_CHANGES) throw ViewOnlyException()
        permit.value = Permit(what, allows, differs)
        try {
            block()
        } finally {
            permit.value = null
        }
    }

    /** [block] 里只许把 [ids] 这些文件移到 [folderId]，别的移动照样拦。 */
    suspend fun <T> permittingMove(ids: Set<String>, folderId: String, block: suspend () -> T): T {
        require(folderId.isNotBlank() && ids.isNotEmpty() && ids.none { it.isBlank() })
        return permitting("move", { it.drive(POST, MOVE_PATH) && moves(it.json, ids, folderId) }, { request ->
            val json = request.json
            val to = json?.get("to") as? JsonObject
            request.where(POST, MOVE_PATH) + listOfNotNull(
                "keys".takeIf { json?.keys != setOf("ids", "to") },
                "to".takeIf { to?.keys != setOf("parent_id") || to["parent_id"].text() != folderId },
                "ids".takeIf { (json?.get("ids") as? JsonArray).let { list -> list.isNullOrEmpty() || list.any { it.text() !in ids } } },
            )
        }, block)
    }

    /** Narrow permission for retention cleanup of pre-verified index IDs only. */
    internal suspend fun <T> permittingIndexTrash(ids: Set<String>, block: suspend () -> T): T {
        require(ids.isNotEmpty() && ids.none { it.isBlank() })
        return permitting("index-trash", { request ->
            val body = request.json
            val array = body?.get("ids") as? JsonArray
            val requested = array?.mapNotNull { it.text() }
            request.drive(POST, "/drive/v1/files:batchTrash") && body?.keys == setOf("ids") &&
                array != null && !requested.isNullOrEmpty() && requested.size == array.size &&
                requested.distinct().size == requested.size && requested.all { it in ids }
        }, { request -> request.where(POST, "/drive/v1/files:batchTrash") + "ids" }, block)
    }

    /** [block] 里只许在 [parentId] 里建名叫 [name] 的文件夹。[name] 只能是一条改动。 */
    suspend fun <T> permittingFolder(parentId: String, name: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && isEditFolderName(name))
        return folderPermit("edit", parentId, name, block)
    }

    /** [block] 里只许在 [parentId] 里建名叫 [name] 的文件夹。根目录仅允许应用的片库和整理目录。 */
    suspend fun <T> permittingNewFolder(parentId: String, name: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() || (parentId.isEmpty() && name in WORK_ROOTS))
        require(name.isNotBlank() && '/' !in name && name.length <= 200)
        return folderPermit("folder", parentId, name, block)
    }

    private suspend fun <T> folderPermit(what: String, parentId: String, name: String, block: suspend () -> T): T {
        val wanted = buildMap {
            put("kind", "drive#folder")
            put("name", name)
            if (parentId.isNotEmpty()) put("parent_id", parentId)
        }
        return permitting(what, { it.drive(POST, FILES_PATH) && it.fields(wanted, exact = true).isEmpty() }, { it.where(POST, FILES_PATH) + it.fields(wanted, exact = true) }, block)
    }

    /** [block] 里只许把 [id] 改名成 [name]。 */
    suspend fun <T> permittingRename(id: String, name: String, block: suspend () -> T): T {
        require(FILE_ID.matches(id) && name.isNotBlank() && '/' !in name)
        val wanted = mapOf("name" to name)
        return permitting("rename", { it.drive("PATCH", "$FILES_PATH/$id") && it.json.let { json -> json?.keys == setOf("name") && json["name"].text() == name } }, {
            it.where("PATCH", "$FILES_PATH/$id") + it.fields(wanted, exact = true)
        }, block)
    }

    /** [block] 里只许让 PikPak 下载 [link]，存到 [parentId]。 */
    suspend fun <T> permittingOffline(parentId: String, link: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && isImportLink(link))
        val wanted = mapOf("kind" to "drive#file", "upload_type" to "UPLOAD_TYPE_URL", "parent_id" to parentId)
        return permitting("offline", { request ->
            val json = request.json
            request.drive(POST, FILES_PATH) && json?.keys == setOf("kind", "upload_type", "parent_id", "url") &&
                json["kind"].text() == "drive#file" && json["upload_type"].text() == "UPLOAD_TYPE_URL" && json["parent_id"].text() == parentId &&
                (json["url"] as? JsonObject).let { it?.keys == setOf("url") && it["url"].text() == link }
        }, { request ->
            val url = request.json?.get("url") as? JsonObject
            request.where(POST, FILES_PATH) + request.fields(wanted, exact = false) +
                listOfNotNull("url".takeIf { url?.keys != setOf("url") || url["url"].text() != link })
        }, block)
    }

    /** Stop one offline task while retaining its files. */
    suspend fun <T> permittingOfflineStop(taskId: String, block: suspend () -> T): T {
        require(taskId.isNotBlank())
        val query = mapOf("task_ids" to listOf(taskId), "delete_files" to listOf("false"))
        return permitting(OFFLINE_STOP, { it.drive("DELETE", TASKS_PATH) && it.hasQuery && it.query == query && it.body.isNullOrBlank() }, {
            it.where("DELETE", TASKS_PATH).filterNot { field -> field == "query" } +
                listOfNotNull("query".takeIf { _ -> it.query != query }, "body".takeIf { _ -> !it.body.isNullOrBlank() })
        }, block)
    }

    /** [block] 里只许往 [parentId] 传一个叫 [name]、这么大、指纹是 [hash] 的小图，和把它的内容送上去。 */
    suspend fun <T> permittingUpload(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && PICTURE_NAME.matches(name) && size in 1..MAX_PICTURE)
        return uploadPermit("upload", parentId, name, size, hash, block)
    }

    /** [block] 里只许往 [parentId] 传一份手机写的人物索引（`people-<时间>-phone.json`，名字、大小、指纹都对得上），和把它的内容送上去。 */
    suspend fun <T> permittingIndex(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && PHONE_INDEX_NAME.matches(name) && size in 1..PHONE_INDEX_MAX)
        return uploadPermit("index", parentId, name, size, hash, block)
    }

    /** All new people edit commands use an immutable JSON upload. */
    internal suspend fun <T> permittingEditCommand(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && CLOUD_EDIT_FILE.matches(name) && size in 1..CLOUD_EDIT_MAX)
        return uploadPermit("edit-command", parentId, name, size, hash, block)
    }

    /** Publication claims and completion receipts are small immutable uploads only. */
    internal suspend fun <T> permittingIndexCoordination(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && INDEX_COORDINATION_NAME.matches(name) && size in 1..4096L)
        return uploadPermit("index-coordination", parentId, name, size, hash, block)
    }

    /** 共享处理记录：只放行内容寻址的小型 JSON 文件。目录由 ProcessingSync 核实。 */
    internal suspend fun <T> permittingProcessing(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && processingFileName(hash) == name && processedVideoKey(hash) == hash && size in 1..PROCESSING_MAX.toLong())
        return uploadPermit("processing", parentId, name, size, hash, block)
    }

    /** [block] 里只许往 [parentId] 传指定的插件文件或替换用的临时文件。 */
    suspend fun <T> permittingPlugin(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && (PLUGIN_NAME.matches(name) || PLUGIN_STAGED_NAME.matches(name)) && size in 1..PLUGIN_MAX)
        return uploadPermit("plugin", parentId, name, size, hash, block)
    }

    private suspend fun <T> uploadPermit(what: String, parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        val wanted = mapOf("kind" to "drive#file", "upload_type" to "UPLOAD_TYPE_RESUMABLE", "parent_id" to parentId, "name" to name, "size" to size.toString(), "hash" to hash)
        return permitting(what, { request ->
            val json = request.json
            (request.drive(POST, FILES_PATH) && json != null && json["kind"].text() == "drive#file" && json["upload_type"].text() == "UPLOAD_TYPE_RESUMABLE" &&
                json["parent_id"].text() == parentId && json["name"].text() == name && json["size"].text() == size.toString() && json["hash"].text() == hash) ||
                ((request.method == POST || request.method == "PUT") && request.isUploadTarget())
        }, { request ->
            if (request.host !in DRIVE_HOSTS && !request.isUploadTarget()) listOf("host") else request.where(POST, FILES_PATH) + request.fields(wanted, exact = false)
        }, block)
    }

    private fun Request.isUploadTarget(): Boolean {
        if (STORAGE_HOST.matches(host)) return true
        // The resumable SDK also uses regional temporary object storage.
        return TEMP_UPLOAD_HOST.matches(host) && path.startsWith("/upload_tmp/") &&
            path.length > "/upload_tmp/".length && path.split('/').none { it == "." || it == ".." } &&
            !path.contains("%2e", ignoreCase = true) && !path.contains("%2f", ignoreCase = true)
    }

    private fun Request.drive(method: String, path: String) = host in DRIVE_HOSTS && this.method == method && this.path == path

    /** 没对上的是请求的哪一部分：域名、方法、路径、查询串。 */
    private fun Request.where(method: String, path: String): List<String> = listOfNotNull(
        "host".takeIf { host !in DRIVE_HOSTS },
        "method".takeIf { this.method != method },
        "path".takeIf { this.path != path },
        "query".takeIf { hasQuery },
    )

    /** 内容里哪几项和 [wanted] 不一样；[exact] 时多出来的也算。只说名字。 */
    private fun Request.fields(wanted: Map<String, String>, exact: Boolean): List<String> {
        val json = json ?: return listOf(if (body == null) "body" else "json")
        val extra = if (exact) (json.keys - wanted.keys).map { "+$it" } else emptyList()
        return wanted.filter { (key, value) -> json[key].text() != value }.keys.toList() + extra
    }

    /** 这个请求能不能发出去。[path] 不带查询串。 */
    fun allows(
        method: String,
        protocol: String,
        host: String,
        path: String,
        hasQuery: Boolean,
        body: String?,
        query: Map<String, List<String>> = emptyMap(),
    ): Boolean {
        // WebSocket 握手也是 GET，但它能往服务端送东西
        val scheme = protocol.lowercase()
        if (scheme != "https" && scheme != "http") return false
        val verb = method.uppercase()
        if (writes == ViewerWrites.ALL) return true
        if (verb == "GET" || verb == "HEAD") return true
        if (scheme != "https") return false
        val cleanPath = path.replace("%3A", ":", ignoreCase = true)
        val cleanHost = host.lowercase()
        if (verb == POST && cleanHost in SIGN_IN_HOSTS && cleanPath in SIGN_IN_PATHS) return true
        if (verb == POST && cleanHost in CONFIG_HOSTS && cleanPath == CONFIG_PATH) return true
        val current = permit.value
        // 放开看片版的功能：它在做的时候不逐字核对，只拦删了回不来的和分享
        val stopTask = verb == "DELETE" && cleanPath == TASKS_PATH
        if (current != null && current.what in RESOURCE_CHANGES && writes == ViewerWrites.VIEW) return false
        if (current != null && current.what !in RESOURCE_CHANGES && current.what != OFFLINE_STOP && writes == ViewerWrites.LIBRARY && !stopTask && !lasting(cleanPath)) return true
        val request = Request(verb, cleanHost, cleanPath, hasQuery, body, query)
        val allowed = (!hasQuery || cleanHost !in DRIVE_HOSTS || (stopTask && current?.what == OFFLINE_STOP)) &&
            current?.allows?.invoke(request) == true
        if (!allowed) note(current, request)
        return allowed
    }

    /** 删了就回不来、进回收站、或者把东西给别人的：放开看片版功能时也拦。看片版删东西是移到“_待删除”。 */
    private fun lasting(path: String): Boolean =
        path.endsWith(":batchDelete") || path.endsWith(":batchTrash") || path.contains("trash:empty") || path.startsWith("/drive/v1/share")

    @Volatile
    private var notes = 0

    /** 拦下了：写进日志，说是在做什么的时候、哪几项没对上。只有域名、路径和项目名，没有文件名和内容。 */
    private fun note(current: Permit?, request: Request) {
        if (notes >= MAX_NOTES) return
        notes++
        val head = "${request.method} ${request.host}${request.path}"
        if (current == null) {
            PikoLog.w(TAG, "Refused (no permit): $head")
        } else {
            val differs = runCatching { current.differs(request) }.getOrDefault(listOf("?"))
            PikoLog.w(TAG, "Refused during ${current.what}: $head; differs=${differs.joinToString(",").ifEmpty { "-" }}; keys=${request.json?.keys?.sorted()?.joinToString(",") ?: "-"}")
        }
    }

    private fun moves(json: JsonObject?, wanted: Set<String>, folderId: String): Boolean {
        if (json?.keys != setOf("ids", "to")) return false
        val to = json["to"] as? JsonObject ?: return false
        if (to.keys != setOf("parent_id") || to["parent_id"].text() != folderId) return false
        val ids = json["ids"] as? JsonArray ?: return false
        return ids.isNotEmpty() && ids.all { it.text() in wanted }
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        val RESOURCE_CHANGES = setOf("move", "rename")
        val WORK_ROOTS = setOf(IMPORT_ROOT.removePrefix("/"), LIBRARY_FOLDER, "按人物", "日本番号", "欧美片商", "其他", PENDING_DELETE_FOLDER)
        const val TAG = "ViewOnly"
        const val MAX_NOTES = 40
        val SIGN_IN_HOSTS = PikPakDomain.entries.map { "user.${it.root}" }.toSet()
        val DRIVE_HOSTS = PikPakDomain.entries.map { "api-drive.${it.root}" }.toSet()

        /** 登录、刷新令牌、Google 登录的设备码、人机验证。 */
        val SIGN_IN_PATHS = setOf(
            "/v1/auth/signin",
            "/v1/auth/token",
            "/v1/auth/device/code",
            "/v1/shield/captcha/init",
        )

        /** SDK 取备用域名表，用 POST 发一个空对象。 */
        val CONFIG_HOSTS = setOf("dl.pikpak.io", "config.mypikpak.com", "config.mypikpak.net", "config.pikpak.me")
        const val CONFIG_PATH = "/config/v1/high_availability"

        const val POST = "POST"
        const val MOVE_PATH = "/drive/v1/files:batchMove"
        const val TASKS_PATH = "/drive/v1/tasks"
        const val OFFLINE_STOP = "offline-stop"

        /** 新建、上传、离线下载都是它，所以请求的内容要一字不差。 */
        const val FILES_PATH = "/drive/v1/files"
        val FILE_ID = Regex("[A-Za-z0-9_-]{1,64}")
        val PICTURE_NAME = Regex("(?:[0-9A-F]{40}|p[0-9a-f]{16}(?:-[0-9a-f]{8})?)\\.jpg")
        const val MAX_PICTURE = 2_000_000L

        /** 收文件内容的那几台。 */
        val TEMP_UPLOAD_HOST = Regex("""upload-[a-z0-9]{1,12}\.mypikpak\.(?:com|net)""")
        val STORAGE_HOST = Regex("vip-lixian-[0-9]{1,4}\\.mypikpak\\.(?:com|net)")
    }
}

/** 装上 [gate]。以插件的方式装：SDK 用 config {} 派生的客户端会一并带上。 */
fun HttpClientConfig<*>.installViewOnlyGate(gate: ViewOnlyGate) {
    install(
        createClientPlugin("PikoViewOnlyGate") {
            on(Send) { request ->
                val content = request.body
                val url = request.url.build()
                val allowed = gate.allows(
                    method = request.method.value,
                    protocol = request.url.protocol.name,
                    host = request.url.host,
                    path = url.encodedPath,
                    hasQuery = url.encodedQuery.isNotEmpty(),
                    body = when (content) {
                        is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
                        is String -> content
                        else -> null
                    },
                    query = if (request.method.value == "DELETE") url.parameters.entries().associate { it.key to it.value } else emptyMap(),
                )
                if (!allowed) throw ViewOnlyException()
                proceed(request)
            }
        },
    )
}
