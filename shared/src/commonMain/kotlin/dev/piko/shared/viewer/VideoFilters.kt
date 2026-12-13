package dev.piko.shared.viewer

import dev.piko.shared.media.player.detectChineseSubtitleVariant
import dev.piko.shared.viewer.imports.stemOf
import kotlinx.serialization.Serializable

enum class VideoFilter(val label: String) {
    ALL("全部"), UNCENSORED("无码"), SUBS("有字幕"), BOTH("无码中字"), NO_SUBS("无码 · 未发现字幕"), UNMARKED("未标记")
}

data class VideoMarks(val uncensored: Boolean, val chinese: Boolean, val subtitles: Boolean, val marked: Boolean) {
    fun matches(filter: VideoFilter) = when (filter) {
        VideoFilter.ALL -> true
        VideoFilter.UNCENSORED -> uncensored
        VideoFilter.SUBS -> subtitles
        VideoFilter.BOTH -> uncensored && chinese
        VideoFilter.NO_SUBS -> uncensored && !subtitles
        VideoFilter.UNMARKED -> !marked
    }
    val badge: String? get() = listOfNotNull("无码".takeIf { uncensored },
        if (chinese) "中字" else if (subtitles) "字幕" else null).joinToString(" · ").ifEmpty { null }
}

// 分段后缀单独识别。-C 始终保留给中文字幕，避免把 CD1 的 C 当成标记。
private val segment = Regex("""(?:[-_ .]*(?:cd|disc|disk|part|pt)[-_ .]*0?(?:[0-9]{1,2}|[a-d])|[-_ .](?:0?[1-9]|[abd]))$""", RegexOption.IGNORE_CASE)
private val version = Regex("""(?:-(?:UC|U|C))+$""", RegexOption.IGNORE_CASE)

fun videoMarks(name: String, external: Boolean = false, chineseExternal: Boolean = false): VideoMarks {
    val stem = stemOf(name).trimEnd().replace(segment, "")
    val suffix = version.find(stem)?.value.orEmpty()
    val chinese = chineseExternal || suffix.contains('C', ignoreCase = true)
    return VideoMarks(suffix.contains('U', ignoreCase = true), chinese, chinese || external, suffix.isNotEmpty())
}

fun PeopleIndex?.marks(id: String, name: String) = videoMarks(name, this?.subtitled?.contains(id) == true,
    this?.files?.get(id)?.chineseExternal == true)

internal fun Copy.hasChineseSubtitle() = subtitles.any { (sub, _) ->
    val language = stemOf(sub.name).drop(stemOf(row.name).length).trim('.', '-', '_', ' ')
    detectChineseSubtitleVariant(language = null, title = language, externalFilename = null) != null
}

@Serializable
data class LibraryFilters(
    val mark: VideoFilter = VideoFilter.ALL, val year: String = "", val resolution: Int = 0,
    val person: String = "", val unseen: Boolean = false, val saved: Boolean = false,
    val sort: VideoSort = VideoSort.NEW, val kind: String = "", val folder: String? = null,
)

val IndexedVideo.resolution: Int get() = when {
    height >= 2160 -> 2160
    height >= 1440 -> 1440
    height >= 1080 -> 1080
    height >= 720 -> 720
    height > 0 -> 480
    else -> 0
}

enum class FeaturedTheme(val label: String) {
    SYSTEM("跟随主题"), TONAL("柔和色调"), CINEMA("深色影院")
}

fun allowPortraitPair(enabled: Boolean, concealed: Boolean, widthDp: Float, fontScale: Float): Boolean =
    enabled && !concealed && fontScale <= 1.25f && widthDp >= 320f * fontScale.coerceAtLeast(1f)

enum class CoverLayout { UNKNOWN, WIDE, CENTER, PORTRAIT }
fun coverLayout(ratio: Float) = when {
    !ratio.isFinite() || ratio <= 0 -> CoverLayout.UNKNOWN
    ratio >= 1.40f -> CoverLayout.WIDE
    ratio >= .85f -> CoverLayout.CENTER
    else -> CoverLayout.PORTRAIT
}

/** Only a complete scan can establish that an old subtitle has actually been removed. */
internal class ScannedVideos(view: CatalogView) {
    private val linked = mutableSetOf<String>()
    private val files: Map<String, IndexedVideo>

    init {
        val copies = Copies(view)
        val paths = view.subtitles.mapTo(mutableSetOf()) { it.second.removeSuffix("/字幕") }
        paths.addAll(view.subtitles.map { it.second })
        files = view.videos.associate { (row, path) ->
            val copy = if (path in paths) copies.of(row, path) else null
            if (!copy?.subtitles.isNullOrEmpty()) linked += row.id
            row.id to IndexedVideo(row.name, row.size, row.created, row.hash, copy?.hasChineseSubtitle() == true, row.height)
        }
    }

    fun publishable(index: PeopleIndex) = index.changed(files = files, subtitled = linked)

    // Keep the cloud projection's membership and all metadata outside the scanned paths.
    fun display(index: PeopleIndex): PeopleIndex {
        val subtitles = index.subtitled.orEmpty().toMutableSet()
        val updated = index.files.mapValues { (id, old) ->
            val row = files[id] ?: return@mapValues old
            if (id in linked) subtitles += id else subtitles -= id
            IndexedVideo(row.name, row.size, row.created.ifEmpty { old.created }, row.hash.ifEmpty { old.hash },
                row.chineseExternal, row.height.takeIf { it > 0 } ?: old.height)
        }
        return index.changed(files = updated, subtitled = subtitles)
    }
}
