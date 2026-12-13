package dev.piko.shared.viewer

import io.github.nihildigit.pikpak.FileStat

enum class PeopleSort { LATEST, COUNT, NAME }

enum class VideoSort { NEW, OLD, LARGE, SMALL, NAME }

/** 人物墙上该有谁、什么顺序：收藏的排最前，里面再按 [sort]。[kind] 为 null 是全部。 */
fun arrangePeople(
    people: List<Person>,
    query: String = "",
    kind: PersonKind? = null,
    sort: PeopleSort = PeopleSort.LATEST,
    favourites: Set<String> = emptySet(),
): List<Person> {
    val wanted = plainName(query)
    val order = when (sort) {
        PeopleSort.LATEST -> compareByDescending<Person> { it.latest }.thenByDescending { it.videoIds.size }
        PeopleSort.COUNT -> compareByDescending<Person> { it.videoIds.size }
        PeopleSort.NAME -> compareBy<Person> { plainName(it.name) }
    }
    return people
        .filter { kind == null || kind in it.kinds }
        .filter { wanted.isEmpty() || wanted in plainName(it.name) || it.also.any { other -> wanted in plainName(other) } }
        .sortedWith(compareBy<Person> { it.id !in favourites }.then(order).thenBy { plainName(it.name) }.thenBy { it.id })
}

/** 一个人的视频怎么排、留哪些。[subtitled] 为 null 是不知道哪些有字幕，这时 [onlySubtitled] 不起作用。 */
fun arrangeVideos(
    videos: List<FileStat>,
    sort: VideoSort = VideoSort.NEW,
    onlyUnwatched: Boolean = false,
    onlySubtitled: Boolean = false,
    subtitled: Set<String>? = null,
    watched: (String) -> Boolean = { false },
): List<FileStat> {
    val order = when (sort) {
        // 移动、改名会改修改时间，按存进来的时间排才不乱跳
        VideoSort.NEW -> compareByDescending<FileStat> { it.savedTime }
        VideoSort.OLD -> compareBy<FileStat> { it.savedTime }
        VideoSort.LARGE -> compareByDescending<FileStat> { it.sizeBytes }
        VideoSort.SMALL -> compareBy<FileStat> { it.sizeBytes }
        VideoSort.NAME -> compareBy<FileStat> { it.name.lowercase() }
    }
    return videos
        .filter { !onlyUnwatched || !watched(it.id) }
        .filter { !onlySubtitled || subtitled == null || it.id in subtitled }
        .sortedWith(order.thenBy { it.name.lowercase() }.thenBy { it.id })
}

private val FileStat.savedTime: String get() = createdTime.ifEmpty { modifiedTime }

/** 找人时不分大小写、不管空格和中间的点。 */
internal fun plainName(name: String): String = name.lowercase().filterNot { it.isWhitespace() || it in "·・.-_" }
