package dev.piko.shared.viewer.plugins

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** 插件放在 /_片库 下面的这个文件夹。 */
const val PLUGIN_FOLDER = "插件"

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
