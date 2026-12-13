package dev.piko.shared.viewer

import dev.piko.shared.viewer.imports.stemOf
import dev.piko.shared.viewer.imports.normalizeVersionSuffix
import dev.piko.shared.viewer.imports.normalizedVersionMark

internal data class VideoSearchKey(val code: String?, val part: String?, val tags: List<String>) {
    fun matches(term: String) = code?.contains(term, true) == true || tags.any { it.contains(term, true) }
}

private fun versionBase(name: String): String {
    val stem = normalizeVersionSuffix(stemOf(name))
    return stem.removeSuffix(normalizedVersionMark(stem)).trim().lowercase()
}

fun PeopleIndex.versionsOf(name: String): List<String> {
    val av = dev.piko.shared.naming.parseMediaName(name).av
    if (av != null) return searchKeys.filterValues { it.code == av.code && it.part == av.part }.keys.toList()
    val base = versionBase(name)
    if (base.isBlank()) return emptyList()
    return files.filterValues { versionBase(it.name) == base }.keys.toList()
}

private fun Person.matches(term: String) = name.contains(term, true) || also.any { it.contains(term, true) } ||
    kinds.any { it.wire.contains(term, true) || when (it) {
        PersonKind.CODE -> "番号主演"
        PersonKind.PERSON -> "人物"
        PersonKind.WESTERN -> "欧美"
        PersonKind.UNNAMED -> "未命名"
        PersonKind.OTHER -> "其他"
    }.contains(term) }

fun PeopleIndex.matchingPeople(query: String): List<Person> {
    val term = query.trim()
    if (term.isBlank()) return people
    val ids = files.filter { (id, file) -> file.name.contains(term, true) || searchKeys[id]?.matches(term) == true }.keys
    return people.filter { it.matches(term) || it.videoIds.any(ids::contains) }
}

/** Filter the current account's local index only. No directory scans or cloud calls. */
fun PeopleIndex.libraryVideoIds(
    query: String,
    favourites: Set<String>? = null,
    subtitledOnly: Boolean = false,
    watched: Set<String>? = null,
    unseenOnly: Boolean = false,
    filters: LibraryFilters = LibraryFilters(),
): List<String> {
    val term = query.trim()
    val matches = if (term.isEmpty()) emptySet() else people.asSequence()
        .filter { it.matches(term) }
        .flatMap { it.videoIds.asSequence() }.toHashSet()
    val selected = filters.person.takeIf { it.isNotEmpty() }?.let { person(it)?.videoIds.orEmpty().toHashSet() }
    val order = when (filters.sort) {
        VideoSort.NEW -> compareByDescending<Map.Entry<String, IndexedVideo>> { it.value.created }
        VideoSort.OLD -> compareBy { it.value.created }
        VideoSort.LARGE -> compareByDescending { it.value.size }
        VideoSort.SMALL -> compareBy { it.value.size }
        VideoSort.NAME -> compareBy { it.value.name.lowercase() }
    }
    return files.asSequence().filter { (id, file) ->
        (favourites == null || id in favourites) &&
            (selected == null || id in selected) &&
            (filters.year.isEmpty() || file.created.startsWith(filters.year)) &&
            (filters.resolution == 0 || file.resolution == filters.resolution) &&
            (!subtitledOnly || marks(id, file.name).subtitles) &&
            (filters.mark == VideoFilter.ALL || marks(id, file.name).matches(filters.mark)) &&
            (!unseenOnly || watched?.contains(id) != true) &&
            (term.isEmpty() || id in matches || file.name.contains(term, true) || id.contains(term, true) || searchKeys[id]?.matches(term) == true)
    }.sortedWith(order).map { it.key }.toList()
}
