package dev.piko.shared.viewer.plugins

import dev.piko.shared.viewer.imports.ImportCloud
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** 插件放在 /_片库 下面的这个文件夹。 */
const val PLUGIN_FOLDER = "插件"
internal val PLUGIN_STAGE_NAME = Regex("piko-plugin-[0-9a-f]{32}\\.tmp")

/** 读手机上挑的一个文件；太大、不在为 null。 */
fun readPluginFile(path: String): ByteArray? {
    val file = Path(path)
    val size = SystemFileSystem.metadataOrNull(file)?.size ?: return null
    if (size !in 1..PLUGIN_MAX) return null
    return SystemFileSystem.source(file).buffered().use { it.readByteArray() }
}

/** 这个文件能不能当插件放进去：不能的原因；能为 null。脚本对不对等打开时再看。 */
fun pluginProblem(name: String, bytes: ByteArray?): String? = when {
    !PLUGIN_NAME.matches(name) -> "只认 .js 和 .json，名字不超过 80 个字"
    bytes == null || bytes.isEmpty() -> "是空的或太大（最多 1 MB）"
    pluginKind(name) == PluginKind.SETTINGS && runCatching { Json.parseToJsonElement(bytes.decodeToString().trimStart('\uFEFF')) }.getOrNull() !is JsonObject -> "不是 JSON 对象"
    else -> null
}

/** 确认暂存文件完整之后才换下旧版。切换结果不明确时，按文件 ID 核对，再决定是否还原。 */
internal suspend fun replacePlugin(
    cloud: ImportCloud,
    folder: String,
    name: String,
    archive: suspend () -> String,
    uploadVerified: suspend () -> String,
) {
    val staged = uploadVerified()
    val old = cloud.list(folder).filter { !it.isFolder && it.name == name }.map { it.id }
    val pending = if (old.isEmpty()) null else archive()
    try {
        if (pending != null) cloud.move(old, pending)
        cloud.rename(staged, name)
    } catch (error: Exception) {
        val activated = withContext(NonCancellable) {
            runCatching {
                val active = cloud.list(folder).filter { !it.isFolder && it.name == name }
                if (active.any { it.id == staged }) return@runCatching true
                if (pending != null) {
                    if (active.isEmpty()) {
                        val parked = cloud.list(pending).filter { it.id in old }.map { it.id }
                        if (parked.isNotEmpty()) cloud.move(parked, folder)
                    }
                    cloud.move(listOf(staged), pending)
                }
                false
            }.getOrElse {
                error.addSuppressed(it)
                false
            }
        }
        if (!activated || error is CancellationException) throw error
    }
}
