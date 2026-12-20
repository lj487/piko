@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.piko.ui.ios

import dev.piko.shared.media.player.SubtitleCueTrack
import dev.piko.shared.media.player.isChineseSubtitle
import dev.piko.shared.media.player.parseSubtitleCues
import dev.piko.shared.media.subtitle.*
import dev.piko.shared.network.createIosAuxiliaryHttpClient
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWrites
import dev.piko.ui.PikoServices
import io.github.nihildigit.pikpak.PikPakClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import platform.Foundation.NSUserDefaults

/** Stable, main-thread interface for the Swift sheet. Never export source URLs. */
interface IosOnlineSubtitles {
    val keyword: String
    val statusText: String
    val resultCount: Int
    val canSave: Boolean
    val needsCopy: Boolean
    fun resultTitle(index: Int): String
    fun resultDetail(index: Int): String
    fun resultSource(index: Int): Int
    fun search(terms: String, reply: IosPlayerReply)
    fun loadResult(index: Int, reply: IosPlayerReply)
    fun save(copy: Boolean, reply: IosPlayerReply)
    fun clearResults()
}

internal class IosOnlineSubtitleCoordinator(
    private val services: PikoServices,
    private val client: PikPakClient?,
    private val fileId: String,
    private val name: String,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val duration: () -> Long,
    private val available: () -> Int,
    private val mount: (String, SubtitleCueTrack) -> Unit,
    private val selected: () -> SubtitleCueTrack?,
    private val tell: (String) -> Unit,
) : IosOnlineSubtitles {
    private val defaults get() = NSUserDefaults.standardUserDefaults
    private fun flag(key: String) = defaults.boolForKey("subtitles." + key)
    private fun option(key: String) = defaults.integerForKey("subtitles." + key).toInt()
    private val mode get() = if (flag("enabled")) option("mode") else 0
    private fun settings() = OnlineSubtitlePrefs(
        xunleiEnabled = !flag("noXunlei"),
        subtitleCatEnabled = !flag("noCat"),
        preferredChinese = OnlineSubtitleLanguagePref.entries.getOrNull(option("language")) ?: OnlineSubtitleLanguagePref.AUTO,
        requestTimeoutMillis = (option("timeout").takeIf { it in 5..15 } ?: 6) * 1000L,
    )

    private val service = lazy {
        OnlineSubtitleService(transcode = ::iosSubtitleUtf8) { createIosAuxiliaryHttpClient() }
    }
    private val suggestedQuery: ExtractedSubtitleKeyword = OnlineSubtitleMatch.keyword(name)
    override val keyword: String get() = suggestedQuery.keyword
    override var statusText = ""
        private set
    private var rows: List<OnlineSubtitleCandidate> = emptyList()
    private var closed = false
    private var job: Job? = null
    private var saving: Job? = null
    private var revision = 0L
    private var picked = false
    private var active: Loaded? = null
    private var hash: String? = null
    private val accountJob: Job = scope.launch(Dispatchers.Main) {
        services.clientManager.currentClient.first { it !== client }
        dispose()
    }

    private class Loaded(val cues: SubtitleCueTrack, val data: DownloadedSubtitle, val format: String, val language: String)
    override val resultCount get() = rows.size
    private fun valid() = !closed && current() && client === services.clientManager.currentClient.value
    override val canSave get() = valid() && client != null && fileId.isNotBlank() &&
        ViewerMode.gate?.writes == ViewerWrites.ALL && active?.let { it.cues === selected() } == true
    override var needsCopy = false
        private set

    override fun resultTitle(index: Int) = rows.getOrNull(index)?.title.orEmpty().take(160)
    override fun resultSource(index: Int) = rows.getOrNull(index)?.source?.ordinal ?: -1
    override fun resultDetail(index: Int) = rows.getOrNull(index)?.let { item ->
        listOfNotNull(item.source.displayName(), item.languageTag, item.format.uppercase(),
            if (item.matchedByGcid) "指纹匹配" else if (item.durationMatched) "时长匹配" else null,
            if (item.isMachineTranslated) "机器翻译" else null).joinToString("  ")
    }.orEmpty()

    fun userChoice() {
        picked = true
        revision++
        job?.cancel()
    }

    val userSelected get() = picked

    private fun wanted(): Boolean {
        val kind = available()
        return kind >= 0 && OnlineSubtitleMatch.shouldSearch(mode, kind > 0, kind == 2, picked)
    }

    fun start(siblings: Job?) {
        if (mode == 0 || !valid() || picked) return
        val ticket = ++revision
        job = scope.launch(Dispatchers.Main) {
            // Wait for folder matching and real tracks. Never infer "none" from a late network response.
            siblings?.join()
            if (!valid()) return@launch
            withTimeoutOrNull(30_000L) {
                while (valid() && available() < 0) delay(250)
            }
            delay(1300)
            if (!valid() || !wanted()) return@launch
            guarded {
                withTimeoutOrNull(12_000L) {
                    val query = find(keyword, ticket) ?: return@withTimeoutOrNull false
                    val candidates = OnlineSubtitleMatch.automatic(query, rows, flag("machine"))
                    for (row in candidates) {
                        if (!valid() || !wanted() || ticket != revision) break
                        if (install(row, ticket, true)) return@withTimeoutOrNull true
                    }
                    false
                } == true
            }
        }
    }

    private suspend fun find(terms: String, ticket: Long): OnlineSubtitleQuery? {
        if (!valid() || !flag("enabled")) return null
        val prefs = settings()
        if (!prefs.xunleiEnabled && !prefs.subtitleCatEnabled) {
            statusText = "请至少开启一个字幕源"
            return null
        }
        val original = terms == keyword
        if (original && prefs.xunleiEnabled && fileId.isNotBlank() && hash == null) {
            hash = withTimeoutOrNull(1500L) {
                services.driveRepository.getFileDetail(fileId).getOrNull()?.hash?.takeIf { it.isNotBlank() }
            }
        }
        if (!valid() || ticket != revision || !flag("enabled")) return null
        val q = OnlineSubtitleQuery(name, terms.trim().take(160),
            if (original) suggestedQuery.extractedCode else OnlineSubtitleKeywordExtractor.extract(terms).extractedCode,
            gcid = hash.takeIf { original }, durationMillis = duration())
        val update = withContext(Dispatchers.Default) {
            service.value.search(q, ticket, prefs).first { it.isComplete }
        }
        if (!valid() || ticket != revision || !flag("enabled")) return null
        rows = update.candidates.take(100)
        statusText = when {
            rows.isNotEmpty() -> "找到 " + rows.size + " 条字幕"
            update.sourceStatuses.values.any { it is SourceSearchStatus.Failed } -> "部分字幕源不可用，请重试或修改关键词"
            else -> "没有找到匹配的字幕，请修改关键词"
        }
        return q
    }

    private suspend fun install(item: OnlineSubtitleCandidate, ticket: Long, automatic: Boolean): Boolean {
        if (!valid() || !flag("enabled")) return false
        val prefs = settings()
        if (item.source == OnlineSubtitleSource.XUNLEI && !prefs.xunleiEnabled ||
            item.source == OnlineSubtitleSource.SUBTITLECAT && !prefs.subtitleCatEnabled) return false
        val loaded = withContext(Dispatchers.Default) {
            val result = service.value.downloadAndValidate(item, prefs) as? OnlineSubtitleDownloadResult.Success
                ?: return@withContext null
            val data = result.subtitle
            val language = data.detectedLanguage ?: item.languageTag
            if (automatic && !isChineseSubtitle(language, null)) return@withContext null
            val text = data.utf8Bytes.decodeToString()
            val cues = parseSubtitleCues(text)
            if (cues.cues.isEmpty()) return@withContext null
            val format = when {
                text.trimStart().startsWith("WEBVTT") -> "vtt"
                text.contains("[Events]", true) -> if (item.format == "ssa") "ssa" else "ass"
                else -> "srt"
            }
            val tag = when (language) {
                "cht", "zh-TW", "zh-Hant" -> "zh-Hant"
                "eng", "en" -> "en"
                "jpn", "ja" -> "ja"
                "kor", "ko" -> "ko"
                else -> if (isChineseSubtitle(language, null)) "zh" else "und"
            }
            Loaded(cues, data, format, tag)
        }
        if (!valid() || !flag("enabled") || ticket != revision || automatic && !wanted()) return false
        if (loaded == null) {
            statusText = "字幕不可用，请换一条"
            return false
        }
        active = loaded
        needsCopy = false
        mount("在线字幕 " + loaded.language + "  " + item.source.displayName(), loaded.cues)
        statusText = "已加载在线字幕"
        tell(statusText)
        if (canSave && flag("autoSave")) persist(false, null)
        return true
    }

    private suspend fun guarded(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        statusText = "操作失败，请稍后重试"
        false
    }

    private fun manual(reply: IosPlayerReply, block: suspend (Long) -> Boolean) {
        userChoice()
        val ticket = revision
        if (!valid()) { reply.done(false); return }
        job = scope.launch(Dispatchers.Main) {
            var ok = false
            try { ok = guarded { block(ticket) } } finally { reply.done(ok) }
        }
    }

    override fun search(terms: String, reply: IosPlayerReply) = manual(reply) {
        rows = emptyList()
        find(terms, it) != null
    }

    override fun loadResult(index: Int, reply: IosPlayerReply) = manual(reply) { ticket ->
        rows.getOrNull(index)?.let { install(it, ticket, false) } ?: false
    }

    override fun save(copy: Boolean, reply: IosPlayerReply) = persist(copy, reply)

    private fun persist(copy: Boolean, reply: IosPlayerReply?) {
        val item = active
        val owner = client
        if (item == null || owner == null || !canSave || saving?.isActive == true) { reply?.done(false); return }
        saving = scope.launch(Dispatchers.Main) {
            var ok = false
            try {
                ok = guarded {
                    if (!canSave || item !== active) return@guarded false
                    val name = services.driveRepository.saveOnlineSubtitle(owner, fileId, item.language,
                        item.format, item.data.utf8Bytes, copy)
                    if (valid() && item === active) {
                        needsCopy = name == null
                        statusText = if (name == null) "已有同名字幕，可以另存为副本" else "已保存 " + name
                        tell(statusText)
                    }
                    name != null
                }
            } finally { reply?.done(ok) }
        }
    }

    override fun clearResults() {
        userChoice()
        rows = emptyList()
        statusText = ""
        if (service.isInitialized()) scope.launch { service.value.clearCache() }
    }

    fun dispose() {
        if (closed) return
        closed = true
        job?.cancel()
        saving?.cancel()
        accountJob.cancel()
        rows = emptyList()
        active = null
        if (service.isInitialized()) service.value.close()
    }
}
