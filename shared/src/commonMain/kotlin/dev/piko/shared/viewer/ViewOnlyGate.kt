package dev.piko.shared.viewer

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

/** 看片版的总开关。只有 iOS 入口会设置 [gate]；没设置时各处照原样。 */
object ViewerMode {
    @Volatile
    var gate: ViewOnlyGate? = null

    val active: Boolean get() = gate != null

    /** 人物、观看记录这些看片版自己的数据，和 [gate] 一起在 iOS 入口里设。 */
    @Volatile
    var data: ViewerData? = null

    const val REFUSED = "只看模式：看片版不改网盘"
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
 * - [permittingOffline]：让 PikPak 下载这个磁力，存到这个文件夹。
 * - [permittingUpload]：往这个文件夹传这一张小图。海报、大头照用。
 *
 * 能对哪些文件、哪些文件夹做，由用的地方管（整理见 importMayPutInto）。永久删除、清空回收站、分享没有放行的办法。
 */
class ViewOnlyGate {
    private class Request(val method: String, val host: String, val path: String, val body: String?) {
        val json: JsonObject? get() = runCatching { Json.parseToJsonElement(body.orEmpty()) }.getOrNull() as? JsonObject
    }

    private val turn = Mutex()
    private val permit = MutableStateFlow<((Request) -> Boolean)?>(null)

    private suspend fun <T> permitting(allows: (Request) -> Boolean, block: suspend () -> T): T = turn.withLock {
        permit.value = allows
        try {
            block()
        } finally {
            permit.value = null
        }
    }

    /** [block] 里只许把 [ids] 这些文件移到 [folderId]，别的移动照样拦。 */
    suspend fun <T> permittingMove(ids: Set<String>, folderId: String, block: suspend () -> T): T {
        require(folderId.isNotBlank() && ids.isNotEmpty() && ids.none { it.isBlank() })
        return permitting({ it.drive(POST, MOVE_PATH) && moves(it.json, ids, folderId) }, block)
    }

    /** [block] 里只许在 [parentId] 里建名叫 [name] 的文件夹。[name] 只能是一条改动。 */
    suspend fun <T> permittingFolder(parentId: String, name: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && isEditFolderName(name))
        return permitting({ it.drive(POST, FILES_PATH) && newFolder(it.json, parentId, name) }, block)
    }

    /** [block] 里只许在 [parentId] 里建名叫 [name] 的文件夹。不许建在根目录。 */
    suspend fun <T> permittingNewFolder(parentId: String, name: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && name.isNotBlank() && '/' !in name && name.length <= 200)
        return permitting({ it.drive(POST, FILES_PATH) && newFolder(it.json, parentId, name) }, block)
    }

    /** [block] 里只许把 [id] 改名成 [name]。 */
    suspend fun <T> permittingRename(id: String, name: String, block: suspend () -> T): T {
        require(FILE_ID.matches(id) && name.isNotBlank() && '/' !in name)
        return permitting({ it.drive("PATCH", "$FILES_PATH/$id") && it.json.let { json -> json?.keys == setOf("name") && json["name"].text() == name } }, block)
    }

    /** [block] 里只许让 PikPak 下载 [magnet]，存到 [parentId]。 */
    suspend fun <T> permittingOffline(parentId: String, magnet: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && magnet.startsWith("magnet:?", ignoreCase = true))
        return permitting({ request ->
            val json = request.json
            request.drive(POST, FILES_PATH) && json?.keys == setOf("kind", "upload_type", "parent_id", "url") &&
                json["kind"].text() == "drive#file" && json["upload_type"].text() == "UPLOAD_TYPE_URL" && json["parent_id"].text() == parentId &&
                (json["url"] as? JsonObject).let { it?.keys == setOf("url") && it["url"].text() == magnet }
        }, block)
    }

    /** [block] 里只许往 [parentId] 传一个叫 [name]、这么大、指纹是 [hash] 的小图，和把它的内容送上去。 */
    suspend fun <T> permittingUpload(parentId: String, name: String, size: Long, hash: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && PICTURE_NAME.matches(name) && size in 1..MAX_PICTURE)
        return permitting({ request ->
            val json = request.json
            (request.drive(POST, FILES_PATH) && json != null && json["kind"].text() == "drive#file" && json["upload_type"].text() == "UPLOAD_TYPE_RESUMABLE" &&
                json["parent_id"].text() == parentId && json["name"].text() == name && json["size"].text() == size.toString() && json["hash"].text() == hash) ||
                ((request.method == POST || request.method == "PUT") && STORAGE_HOST.matches(request.host))
        }, block)
    }

    private fun Request.drive(method: String, path: String) = host in DRIVE_HOSTS && this.method == method && this.path == path

    /** 这个请求能不能发出去。[path] 不带查询串。 */
    fun allows(
        method: String,
        protocol: String,
        host: String,
        path: String,
        hasQuery: Boolean,
        body: String?,
    ): Boolean {
        // WebSocket 握手也是 GET，但它能往服务端送东西
        val scheme = protocol.lowercase()
        if (scheme != "https" && scheme != "http") return false
        val verb = method.uppercase()
        if (verb == "GET" || verb == "HEAD") return true
        if (scheme != "https") return false
        val cleanPath = path.replace("%3A", ":", ignoreCase = true)
        val cleanHost = host.lowercase()
        if (verb == POST && cleanHost in SIGN_IN_HOSTS && cleanPath in SIGN_IN_PATHS) return true
        if (verb == POST && cleanHost in CONFIG_HOSTS && cleanPath == CONFIG_PATH) return true
        // 网盘接口的写操作都不带查询串；送内容的那一台带
        if (hasQuery && cleanHost in DRIVE_HOSTS) return false
        return permit.value?.invoke(Request(verb, cleanHost, cleanPath, body)) == true
    }

    private fun moves(json: JsonObject?, wanted: Set<String>, folderId: String): Boolean {
        if (json?.keys != setOf("ids", "to")) return false
        val to = json["to"] as? JsonObject ?: return false
        if (to.keys != setOf("parent_id") || to["parent_id"].text() != folderId) return false
        val ids = json["ids"] as? JsonArray ?: return false
        return ids.isNotEmpty() && ids.all { it.text() in wanted }
    }

    private fun newFolder(json: JsonObject?, parentId: String, name: String): Boolean =
        json?.keys == setOf("kind", "parent_id", "name") && json["kind"].text() == "drive#folder" &&
            json["parent_id"].text() == parentId && json["name"].text() == name

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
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

        /** 新建、上传、离线下载都是它，所以请求的内容要一字不差。 */
        const val FILES_PATH = "/drive/v1/files"
        val FILE_ID = Regex("[A-Za-z0-9_-]{1,64}")
        val PICTURE_NAME = Regex("(?:[0-9A-F]{40}|p[0-9a-f]{16}(?:-[0-9a-f]{8})?)\\.jpg")
        const val MAX_PICTURE = 2_000_000L

        /** 收文件内容的那几台。 */
        val STORAGE_HOST = Regex("vip-lixian-[0-9]{1,4}\\.mypikpak\\.(?:com|net)")
    }
}

/** 装上 [gate]。以插件的方式装：SDK 用 config {} 派生的客户端会一并带上。 */
fun HttpClientConfig<*>.installViewOnlyGate(gate: ViewOnlyGate) {
    install(
        createClientPlugin("PikoViewOnlyGate") {
            on(Send) { request ->
                val content = request.body
                val allowed = gate.allows(
                    method = request.method.value,
                    protocol = request.url.protocol.name,
                    host = request.url.host,
                    path = request.url.build().encodedPath,
                    hasQuery = request.url.build().encodedQuery.isNotEmpty(),
                    body = when (content) {
                        is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
                        is String -> content
                        else -> null
                    },
                )
                if (!allowed) throw ViewOnlyException()
                proceed(request)
            }
        },
    )
}
