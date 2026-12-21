package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put

/** Per-account settings. Consent and automatic saving are independent, opt-in decisions. */
@kotlinx.serialization.Serializable
data class ViewerSubtitleOptions(
    val enabled: Boolean = false,
    val mode: Int = 0,
    val allowMachine: Boolean = false,
    val autoSave: Boolean = false,
    val sources: dev.piko.shared.media.subtitle.OnlineSubtitlePrefs =
        dev.piko.shared.media.subtitle.OnlineSubtitlePrefs.DEFAULT,
) {
    val searchable: Boolean get() = enabled && (sources.xunleiEnabled || sources.subtitleCatEnabled)
}

/** 人物页的选择和收藏。 */
data class ViewerChoices(
    val peopleSort: PeopleSort = PeopleSort.LATEST,
    val videoSort: VideoSort = VideoSort.NEW,
    val favourites: Set<String> = emptySet(),
    val videoFavourites: Set<String> = emptySet(),
    val unifiedUi: Boolean = true,
    /** 放完一个接着放下一个。 */
    val playNext: Boolean = true,
    /** 系统能直接放的就让系统自己从网盘取，不在应用里转手，省电、不烫；卡住了自动改回去。 */
    val directPlay: Boolean = true,
    /** 新视频在手机上认脸。 */
    val faces: Boolean = true,
    /** 用自带的播放界面；关掉用系统的。 */
    val ownPlayer: Boolean = true,
    /** 拖进度时出预览小图，只在 Wi‑Fi 上。 */
    val scrubPreview: Boolean = true,
    /** 默认清晰度：画面高不超过多少，0 是原画。没有那么小的转码就放原画。 */
    val quality: Int = 0,
    /** 应用不在前台时，导入整理好了、要人选、查重移好了，在通知栏说一声。 */
    val notify: Boolean = false,
    /** 后台保活：离开应用、锁屏以后放没有声音的音频，不让系统挂起。耗电。 */
    val keepAlive: Boolean = false,
    /** 改网盘放开到哪一步。 */
    val writes: ViewerWrites = ViewerWrites.VIEW,
    /** 重新获取头像：要多像本人。 */
    val faceMatch: FaceMatch = FaceMatch.NORMAL,
    /** 重新获取头像：要多正的脸。 */
    val faceAngle: FaceAngle = FaceAngle.SLIGHT,
    /** 回到应用时看剪贴板里有没有新复制的磁力链接，有就问要不要下载。 */
    val clipboard: Boolean = true,
    /** 0 disables scheduled library scans. Manual scans remain available. */
    val libraryScanHours: Int = 0,
    val autoPeopleIndex: Boolean = false,
    val details: TaskPreferences = TaskPreferences(),
    val fastPlayback: Boolean = false,
    val subtitles: ViewerSubtitleOptions = ViewerSubtitleOptions(),
)

/** 默认清晰度可以选的。 */
val QUALITIES = listOf(0, 1080, 720, 480)
val LIBRARY_SCAN_HOURS = listOf(0, 1, 6, 12, 24, 48)

/** 存在应用私有目录的一个文件里，不上传、不同步。按账号分开。 */
class ViewerSettings(private val store: PikoCacheStore, private val scope: CoroutineScope, private val unifiedOnly: Boolean = false) {
    private val choices = MutableStateFlow(ViewerChoices())
    private val saving = Mutex()
    private val layout = androidx.compose.runtime.mutableStateOf(true)
    val unifiedUi: Boolean get() = layout.value
    private var account = ""

    val flow: StateFlow<ViewerChoices> = choices.asStateFlow()

    suspend fun open(account: String) {
        if (account == this.account) return
        val loaded = store.read(key(account))?.let(::parseChoices) ?: ViewerChoices()
        this.account = account
        choices.value = if (unifiedOnly) loaded.copy(unifiedUi = true) else loaded
        layout.value = choices.value.unifiedUi
    }

    fun change(block: (ViewerChoices) -> ViewerChoices) {
        choices.update { old ->
            val next = block(old)
            if (unifiedOnly && !next.unifiedUi) next.copy(unifiedUi = true) else next
        }
        layout.value = choices.value.unifiedUi
        val target = account
        if (target.isEmpty()) return
        scope.launch {
            saving.withLock {
                if (target != account) return@withLock
                try {
                    store.write(key(target), choicesText(choices.value))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 下次改动时再存
                }
            }
        }
    }

    internal fun reconcileFavourites(owner: String, previous: PeopleIndex?, current: PeopleIndex?) {
        if (owner != account || previous == null || current == null) return
        val old = choices.value
        val rebound = rebindFavourites(old.favourites, previous, current)
        if (rebound != old.favourites) change { it.copy(favourites = rebindFavourites(it.favourites, previous, current)) }
    }

    fun toggleFavourite(personId: String) = change {
        it.copy(favourites = if (personId in it.favourites) it.favourites - personId else it.favourites + personId)
    }

    companion object {
        internal fun key(account: String) = "choices-${accountKey(account)}.json"
    }
}

internal fun choicesText(choices: ViewerChoices): String = buildJsonObject {
    put("version", 1)
    put("peopleSort", choices.peopleSort.name)
    put("videoSort", choices.videoSort.name)
    put("playNext", choices.playNext)
    put("directPlay", choices.directPlay)
    put("fastPlayback", choices.fastPlayback)
    put("subtitles", Json.encodeToJsonElement(ViewerSubtitleOptions.serializer(), choices.subtitles))
    put("faces", choices.faces)
    put("player", if (choices.ownPlayer) "own" else "system")
    put("scrubPreview", choices.scrubPreview)
    put("quality", choices.quality)
    put("notify", choices.notify)
    put("keepAlive", choices.keepAlive)
    put("writes", choices.writes.name)
    put("faceMatch", choices.faceMatch.name)
    put("faceAngle", choices.faceAngle.name)
    put("clipboard", choices.clipboard)
    put("libraryScanHours", choices.libraryScanHours)
    put("autoPeopleIndex", choices.autoPeopleIndex)
    put("details", Json.encodeToJsonElement(TaskPreferences.serializer(), choices.details))
    put("unifiedUi", choices.unifiedUi)
    put("videoFavourites", buildJsonArray { choices.videoFavourites.forEach { add(it) } })
    put("favourites", buildJsonArray { choices.favourites.forEach { add(it) } })
}.toString()

internal fun parseChoices(text: String): ViewerChoices? {
    val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
    fun word(key: String) = (root[key] as? JsonPrimitive)?.content.orEmpty()
    val defaults = ViewerChoices()
    return ViewerChoices(
        peopleSort = PeopleSort.entries.firstOrNull { it.name == word("peopleSort") } ?: defaults.peopleSort,
        videoSort = VideoSort.entries.firstOrNull { it.name == word("videoSort") } ?: defaults.videoSort,
        details = root["details"]?.let { runCatching { Json.decodeFromJsonElement(TaskPreferences.serializer(), it) }.getOrNull() }?.let { saved ->
            saved.copy(modules = (saved.modules + defaults.details.modules).distinct())
        } ?: defaults.details,
        unifiedUi = word("unifiedUi").toBooleanStrictOrNull() ?: defaults.unifiedUi,
        videoFavourites = (root["videoFavourites"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }.toSet(),
        favourites = (root["favourites"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.filter { it.isNotBlank() }.toSet(),
        playNext = word("playNext").toBooleanStrictOrNull() ?: defaults.playNext,
        directPlay = word("directPlay").toBooleanStrictOrNull() ?: defaults.directPlay,
        subtitles = root["subtitles"]?.let { runCatching { Json.decodeFromJsonElement(ViewerSubtitleOptions.serializer(), it) }.getOrNull() } ?: defaults.subtitles,
        fastPlayback = word("fastPlayback").toBooleanStrictOrNull() ?: defaults.fastPlayback,
        faces = word("faces").toBooleanStrictOrNull() ?: defaults.faces,
        // 1.1 以前的 ownPlayer 是试用时的开关，不看它
        ownPlayer = when (word("player")) {
            "own" -> true
            "system" -> false
            else -> defaults.ownPlayer
        },
        scrubPreview = word("scrubPreview").toBooleanStrictOrNull() ?: defaults.scrubPreview,
        quality = word("quality").toIntOrNull()?.takeIf { it in QUALITIES } ?: defaults.quality,
        notify = word("notify").toBooleanStrictOrNull() ?: defaults.notify,
        keepAlive = word("keepAlive").toBooleanStrictOrNull() ?: defaults.keepAlive,
        writes = ViewerWrites.entries.firstOrNull { it.name == word("writes") } ?: defaults.writes,
        faceMatch = FaceMatch.entries.firstOrNull { it.name == word("faceMatch") } ?: defaults.faceMatch,
        faceAngle = FaceAngle.entries.firstOrNull { it.name == word("faceAngle") } ?: defaults.faceAngle,
        clipboard = word("clipboard").toBooleanStrictOrNull() ?: defaults.clipboard,
        libraryScanHours = word("libraryScanHours").toIntOrNull()?.takeIf { it in LIBRARY_SCAN_HOURS } ?: defaults.libraryScanHours,
        autoPeopleIndex = word("autoPeopleIndex").toBooleanStrictOrNull() ?: defaults.autoPeopleIndex,
    )
}

internal fun rebindFavourites(ids: Set<String>, previous: PeopleIndex, current: PeopleIndex): Set<String> {
    val bySource = current.people.flatMap { person -> person.sourceIds.map { it to person.id } }
        .groupBy({ it.first }, { it.second })
    return ids.mapTo(mutableSetOf()) { id ->
        if (current.person(id) != null) id else {
            previous.person(id)?.sourceIds.orEmpty().flatMap { bySource[it].orEmpty() }
                .distinct().singleOrNull() ?: id
        }
    }
}
