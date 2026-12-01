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
 * 默认拒绝：SDK 以后多出的写接口不在放行表里，自然被拦。放行的写操作只有两种：[permittingMove] 期间、
 * 目标与文件都对得上的移动，用来把删除改成移到“_待删除”；[permittingFolder] 期间、在指定的文件夹里建那一个名字的
 * 空文件夹，用来记手动改的人物（[CHANGES_FOLDER]）。
 */
class ViewOnlyGate {
    private class MovePermit(val ids: Set<String>, val folderId: String)

    private class FolderPermit(val parentId: String, val name: String)

    private val turn = Mutex()
    private val permit = MutableStateFlow<MovePermit?>(null)
    private val folderPermit = MutableStateFlow<FolderPermit?>(null)

    /** [block] 里只许在 [parentId] 里建名叫 [name] 的文件夹。[name] 只能是一条改动。 */
    suspend fun <T> permittingFolder(parentId: String, name: String, block: suspend () -> T): T {
        require(parentId.isNotBlank() && isEditFolderName(name))
        return turn.withLock {
            folderPermit.value = FolderPermit(parentId, name)
            try {
                block()
            } finally {
                folderPermit.value = null
            }
        }
    }

    /** [block] 里只许把 [ids] 这些文件移到 [folderId]，别的移动照样拦。 */
    suspend fun <T> permittingMove(ids: Set<String>, folderId: String, block: suspend () -> T): T {
        require(folderId.isNotBlank() && ids.isNotEmpty() && ids.none { it.isBlank() })
        return turn.withLock {
            permit.value = MovePermit(ids, folderId)
            try {
                block()
            } finally {
                permit.value = null
            }
        }
    }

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
        when (method.uppercase()) {
            "GET", "HEAD" -> return true
            "POST" -> Unit
            else -> return false
        }
        if (scheme != "https") return false
        val cleanPath = path.replace("%3A", ":", ignoreCase = true)
        return when (val cleanHost = host.lowercase()) {
            in SIGN_IN_HOSTS -> cleanPath in SIGN_IN_PATHS
            in DRIVE_HOSTS -> !hasQuery && ((cleanPath == MOVE_PATH && allowsMove(body)) || (cleanPath == FILES_PATH && allowsFolder(body)))
            else -> cleanHost in CONFIG_HOSTS && cleanPath == CONFIG_PATH
        }
    }

    private fun allowsMove(body: String?): Boolean {
        val granted = permit.value ?: return false
        val json = runCatching { Json.parseToJsonElement(body.orEmpty()) }.getOrNull() as? JsonObject ?: return false
        if (json.keys != setOf("ids", "to")) return false
        val to = json["to"] as? JsonObject ?: return false
        if (to.keys != setOf("parent_id") || to["parent_id"].text() != granted.folderId) return false
        val ids = json["ids"] as? JsonArray ?: return false
        return ids.isNotEmpty() && ids.all { it.text() in granted.ids }
    }

    private fun allowsFolder(body: String?): Boolean {
        val granted = folderPermit.value ?: return false
        val json = runCatching { Json.parseToJsonElement(body.orEmpty()) }.getOrNull() as? JsonObject ?: return false
        return json.keys == setOf("kind", "parent_id", "name") && json["kind"].text() == "drive#folder" &&
            json["parent_id"].text() == granted.parentId && json["name"].text() == granted.name
    }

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

        const val MOVE_PATH = "/drive/v1/files:batchMove"

        /** 新建、上传、离线下载都是它，所以请求的内容要一字不差。 */
        const val FILES_PATH = "/drive/v1/files"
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
