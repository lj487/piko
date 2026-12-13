package dev.piko.shared.media.player

import dev.piko.shared.log.PikoLog
import dev.piko.shared.network.createIosAuxiliaryHttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/** 把一条外挂字幕读成能画的句子。地址是本机回环代理的 http 链接，或下载到本机的文件路径。 */
object IosSubtitleLoader {
    private val client by lazy { createIosAuxiliaryHttpClient() }

    suspend fun load(subtitle: ExternalSubtitle): SubtitleCueTrack? = withContext(Dispatchers.Default) {
        try {
            val bytes = if (subtitle.url.startsWith("http://") || subtitle.url.startsWith("https://")) {
                val response = client.get(subtitle.url)
                if (response.status.value in 200..299) response.bodyAsBytes() else null
            } else {
                SystemFileSystem.source(Path(subtitle.url)).buffered().use { it.readByteArray() }
            }
            if (bytes == null || bytes.size > MAX_BYTES) return@withContext null
            parseSubtitleCues(SubtitleEncoding.current.decodeToString(bytes)).takeIf { it.cues.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 字幕名与地址都不写进日志
            PikoLog.w(TAG, "Failed to load external subtitle: ${e::class.simpleName}")
            null
        }
    }

    private const val TAG = "IosPlayer"
    private const val MAX_BYTES = 8 * 1024 * 1024
}
