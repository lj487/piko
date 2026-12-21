package dev.piko.desktop.ui.player

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.piko.shared.data.LocalLocation
import dev.piko.shared.i18n.PikoLocale
import dev.piko.shared.media.player.*
import dev.piko.shared.media.subtitle.*
import dev.piko.shared.viewer.*
import dev.piko.ui.PikoServices
import dev.piko.ui.components.PikoDialog
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first

/** mpv can reopen these files after a quality change. Retire only after its native handle closes. */
internal class SubtitleFiles {
    private val files = mutableListOf<File>()
    private var closed = false

    @Synchronized fun store(bytes: ByteArray, format: String): String {
        check(!closed)
        val file = File.createTempFile("piko-sub-", ".$format")
        files += file
        file.deleteOnExit()
        file.writeBytes(bytes)
        return file.absolutePath
    }

    @Synchronized fun close() {
        closed = true
        files.forEach { it.delete() }
        files.clear()
    }
}

internal data class MountedSubtitle(val title: String, val format: String, val language: String, val bytes: ByteArray)

internal fun subtitleLanguageTag(code: String?): String = when (code?.lowercase()) {
    "cht", "zh-tw", "zh-hant" -> "zh-Hant"
    "eng", "en" -> "en"
    "jpn", "ja" -> "ja"
    "kor", "ko" -> "ko"
    else -> if (isChineseSubtitle(code, null)) "zh" else "und"
}

internal class WindowsSubtitles(
    private val services: PikoServices,
    private val settings: ViewerSettings,
    private val player: PlayerScreenState,
    private val backend: MediampPlaybackBackend,
    private val files: SubtitleFiles,
    private val scope: CoroutineScope,
) {
    private val owner = services.clientManager.currentClient.value
    private val id = player.fileId
    private val name = player.title
    private val suggested = OnlineSubtitleMatch.keyword(name)
    private val prefs get() = settings.flow.value.subtitles
    private val service = lazy {
        OnlineSubtitleService(transcode = { bytes, _ ->
            JvmSubtitleTextTranscoder.normalizeToUtf8(bytes, PikoLocale.effectiveLanguage, PikoLocale.systemLanguage)
        }) { HttpClient(OkHttp) }
    }
    private var active = true
    private var task: Job? = null
    private var saving: Job? = null
    private var version = 0
    private var mounted by mutableStateOf<Map<String, MountedSubtitle>>(emptyMap())
    var open by mutableStateOf(false)
    private var terms by mutableStateOf(suggested.keyword)
    var rows by mutableStateOf<List<OnlineSubtitleCandidate>>(emptyList())
    var message by mutableStateOf("")
    var busy by mutableStateOf(false)
    var conflict by mutableStateOf<String?>(null)
    var delayMs by mutableIntStateOf(0)
    private fun current() = active && id == player.fileId && owner === services.clientManager.currentClient.value
    private val selected get() = player.subtitleTracks.firstOrNull { it.id == player.selectedSubtitleTrackId && it.isExternal }
        ?.title?.let(mounted::get)
    val canSave get() = current() && owner != null && id.isNotBlank() && !LocalLocation.isLocal(id) &&
        ViewerMode.gate?.writes == ViewerWrites.ALL && selected != null

    fun offset(value: Int) {
        delayMs = value.coerceIn(-60_000, 60_000)
        backend.subtitleDelay(delayMs)
    }

    private fun changeTerms(input: String) {
        val next = input.take(160)
        if (next == terms) return
        terms = next
        // A late automatic result must not mount a subtitle after the user starts a different search.
        resetSearch()
    }

    private fun resetSearch() {
        version++
        task?.cancel()
        rows = emptyList()
        busy = false
        message = ""
    }

    fun preferencesChanged() {
        resetSearch()
        conflict = null
        if (!prefs.enabled || !current()) saving?.cancel()
    }

    fun close() {
        active = false
        preferencesChanged()
        saving?.cancel()
        if (service.isInitialized()) service.value.close()
    }

    private fun wanted(options: ViewerSubtitleOptions): Boolean {
        val tracks = player.subtitleTracks
        val other = player.originalSubtitleHints
        return current() && prefs == options && options.searchable && player.isFirstFrameReady &&
            !player.isPreparing && !player.isRecovering && !player.isImage && !player.isAudioFile &&
            OnlineSubtitleMatch.shouldSearch(options.mode, tracks.isNotEmpty() || other.isNotEmpty(),
                tracks.any { it.chineseVariant != null } || other.any { isChineseSubtitle(it.language, it.title) },
                player.subtitleChoiceRevision != 0L)
    }

    private fun run(action: suspend (Int, ViewerSubtitleOptions) -> Unit) {
        val options = prefs
        if (!current() || !options.searchable) return
        val ticket = ++version
        task?.cancel()
        task = scope.launch {
            try {
                action(ticket, options)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current() && ticket == version) message = "字幕请求失败，请重试"
            } finally {
                if (ticket == version) busy = false
            }
        }
    }

    fun search(auto: Boolean) {
        if (auto && prefs.mode == 0) return
        val text = terms.trim().take(160)
        run { ticket, options ->
            if (auto) {
                if (withTimeoutOrNull(30_000L) { player.awaitSubtitleInventory() } != true) return@run
                delay(1300)
                if (!wanted(options)) return@run
            }
            busy = true
            rows = emptyList()
            message = "正在搜索字幕…"
            val original = text == suggested.keyword
            val hash = if (original && options.sources.xunleiEnabled && id.isNotBlank() && !LocalLocation.isLocal(id)) {
                withTimeoutOrNull(1500L) { services.driveRepository.getFileDetail(id).getOrNull()?.hash }
            } else null
            if (!current() || options != prefs || ticket != version || (auto && !wanted(options))) return@run
            if (text.isBlank() && hash.isNullOrBlank()) {
                message = "请输入片名或编号"
                return@run
            }
            val query = OnlineSubtitleQuery(name, text, if (original) suggested.extractedCode else
                OnlineSubtitleKeywordExtractor.extract(text).extractedCode, gcid = hash, durationMillis = player.durationMillis)
            val result = withContext(Dispatchers.Default) {
                service.value.search(query, ticket.toLong(), options.sources).first { it.isComplete }
            }
            if (!current() || options != prefs || ticket != version) return@run
            rows = result.candidates.take(100)
            message = when {
                rows.isNotEmpty() -> "找到 ${rows.size} 条字幕"
                result.sourceStatuses.values.any { it is SourceSearchStatus.Failed } -> "字幕源暂时不可用，请重试"
                else -> "没有匹配结果，请修改关键词"
            }
            if (auto && wanted(options)) {
                for (candidate in OnlineSubtitleMatch.automatic(query, rows, options.allowMachine)) {
                    if (!wanted(options) || ticket != version || install(candidate, ticket, options, true)) break
                }
            }
        }
    }

    fun choose(row: OnlineSubtitleCandidate) = run { ticket, options ->
        busy = true
        message = "正在加载…"
        if (!install(row, ticket, options, false) && current() && ticket == version) message = "字幕未加载，请尝试其他候选"
    }

    private suspend fun install(row: OnlineSubtitleCandidate, ticket: Int, options: ViewerSubtitleOptions, auto: Boolean): Boolean {
        if (row !in rows || options != prefs || !current()) return false
        val choice = player.subtitleChoiceRevision
        fun allowed() = current() && ticket == version && options == prefs &&
            choice == player.subtitleChoiceRevision && (!auto || wanted(options))
        val loaded = withContext(Dispatchers.IO) {
            val result = service.value.downloadAndValidate(row, options.sources) as? OnlineSubtitleDownloadResult.Success
                ?: return@withContext null
            val bytes = result.subtitle.utf8Bytes
            val code = result.subtitle.detectedLanguage ?: row.languageTag
            if (auto && !isChineseSubtitle(code, null)) return@withContext null
            val text = bytes.decodeToString()
            if (parseSubtitleCues(text).cues.isEmpty()) return@withContext null
            val format = when {
                text.trimStart().startsWith("WEBVTT") -> "vtt"
                text.contains("[Events]", true) -> if (row.format == "ssa") "ssa" else "ass"
                else -> "srt"
            }
            val lang = subtitleLanguageTag(code)
            val title = "${row.source.displayName()} ${UUID.randomUUID().toString().take(6)}.$lang.$format"
            MountedSubtitle(title, format, lang, bytes) to files.store(bytes, format)
        } ?: return false
        if (!allowed()) return false
        val (item, path) = loaded
        player.addLocalSubtitle(id, path, item.title)
        val confirmed = withTimeoutOrNull(5000L) {
            snapshotFlow { player.subtitleTracks.any { it.title == item.title && it.id == player.selectedSubtitleTrackId } }.first { it }
        }
        if (confirmed != true || !current() || options != prefs || version != ticket) return false
        mounted = (mounted + (item.title to item)).entries.toList().takeLast(4).associate { it.toPair() }
        message = "已加载在线字幕"
        conflict = null
        if (options.autoSave && canSave) save(false)
        return true
    }

    fun save(copy: Boolean) {
        val client = owner ?: return
        val item = selected ?: return
        if (!canSave || saving?.isActive == true || (copy && conflict != item.title)) return
        conflict = null
        saving = scope.launch {
            message = "正在保存…"
            try {
                if (!canSave || item !== selected) return@launch
                val saved = services.driveRepository.saveOnlineSubtitle(client, id, item.language, item.format, item.bytes, copy)
                if (current() && item === selected) {
                    if (saved == null) conflict = item.title
                    message = if (saved == null) "同名字幕内容不同，可另存副本" else "字幕已保存到网盘"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) message = "未能确认保存，字幕仍可播放"
            }
        }
    }

    @Composable
    fun Dialog() {
        val choices by settings.flow.collectAsState()
        val options = choices.subtitles
        var filter by remember { mutableStateOf<OnlineSubtitleSource?>(null) }
        PikoDialog(
            onDismissRequest = { open = false },
            title = { Text("在线字幕") },
            confirmButton = { TextButton(onClick = { open = false }) { Text("完成") } },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("字幕偏移 ${delayMs} ms", Modifier.weight(1f))
                        TextButton(onClick = { offset(delayMs - 500) }) { Text("−0.5 s") }
                        TextButton(onClick = { offset(0) }) { Text("归零") }
                        TextButton(onClick = { offset(delayMs + 500) }) { Text("+0.5 s") }
                    }
                    if (!options.enabled) {
                        Text("字幕源会收到搜索关键词，迅雷还会收到可用的视频指纹。可在「我的 → 播放与字幕」管理来源和自动搜索。")
                        Button(onClick = { settings.change { it.copy(subtitles = it.subtitles.copy(enabled = true)) } }) {
                            Text("允许在线搜索字幕")
                        }
                    } else if (!options.searchable) {
                        Text("请在「我的 → 播放与字幕」开启至少一个字幕源。")
                    } else {
                        OutlinedTextField(terms, ::changeTerms, singleLine = true, label = { Text("片名或编号") })
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Button(onClick = { filter = null; search(false) }, enabled = !busy) { Text("搜索") }
                            TextButton(onClick = { filter = null }) { Text("全部") }
                            OnlineSubtitleSource.entries.forEach { source ->
                                TextButton(onClick = { filter = source }) { Text((if (filter == source) "✓ " else "") + source.displayName()) }
                            }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (message.isNotEmpty()) Text(message)
                        if (choices.writes == ViewerWrites.ALL && canSave) {
                            val copy = conflict != null && conflict == selected?.title
                            OutlinedButton(onClick = { save(copy) }) { Text(if (copy) "另存副本" else "保存到网盘") }
                        }
                        rows.filter { filter == null || it.source == filter }.forEach { item ->
                            TextButton(onClick = { choose(item) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(item.title.take(160), maxLines = 2)
                                    Text(listOfNotNull(item.source.displayName(), item.languageTag, item.format,
                                        if (item.isMachineTranslated) "机器翻译" else null).joinToString(" / "), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
        )
    }
}
