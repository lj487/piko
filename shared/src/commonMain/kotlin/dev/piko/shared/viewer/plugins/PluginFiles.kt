package dev.piko.shared.viewer.plugins

import dev.piko.shared.viewer.PLUGIN_PENDING
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.ImportProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** 插件放在 /_片库 下面的这个文件夹。 */
const val PLUGIN_FOLDER = "插件"
internal val PLUGIN_STAGED_NAME = Regex("""\.piko-plugin-upload-[0-9a-f]{32}\.tmp""")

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

/** 先存好新版，再换正式名字。网盘可能自动改同名上传的文件名，所以新版先用独立的临时名。 */
@OptIn(ExperimentalUuidApi::class)
internal suspend fun installPluginFile(
    cloud: ImportCloud,
    folders: ImportFolders,
    folder: String,
    name: String,
    upload: suspend (String) -> String,
) {
    val old = cloud.list(folder).filter { !it.isFolder && it.name == name }.map { it.id }
    if (old.isEmpty()) {
        upload(name)
        return
    }

    val stagedName = ".piko-plugin-upload-${Uuid.random().toHexString()}.tmp"
    val staged = upload(stagedName)
    if (cloud.list(folder).none { it.id == staged && it.name == stagedName }) {
        throw ImportProblem("新版插件还没出现在网盘，旧版已保留")
    }
    val pending = folders.ensure(PLUGIN_PENDING)
    try {
        cloud.move(old, pending)
        cloud.rename(staged, name)
    } catch (failure: Exception) {
        withContext(NonCancellable) {
            try {
                // 请求可能已经生效。只有新版还没发布时才移回已归档的旧文件。
                if (cloud.list(folder).none { it.id == staged && it.name == name }) {
                    val archived = cloud.list(pending).map { it.id }.filter { it in old }
                    if (archived.isNotEmpty()) cloud.move(archived, folder)
                }
            } catch (rollback: Exception) {
                if (failure is CancellationException) {
                    failure.addSuppressed(rollback)
                    return@withContext
                }
                throw ImportProblem("插件未能完成替换，也未能确认旧版已还原，请检查 $PLUGIN_PENDING").also {
                    it.addSuppressed(failure)
                    it.addSuppressed(rollback)
                }
            }
        }
        throw failure
    }
}
