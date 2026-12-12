package dev.piko.shared.viewer

/** Filter the current account's local index only. No directory scans or cloud calls. */
fun PeopleIndex.libraryVideoIds(
    query: String,
    favourites: Set<String>? = null,
    subtitledOnly: Boolean = false,
    watched: Set<String>? = null,
    unseenOnly: Boolean = false,
): List<String> {
    val term = query.trim()
    val matches = if (term.isEmpty()) emptySet() else people.asSequence()
        .filter { it.name.contains(term, true) || it.also.any { alias -> alias.contains(term, true) } }
        .flatMap { it.videoIds.asSequence() }.toHashSet()
    return files.asSequence().filter { (id, file) ->
        (favourites == null || id in favourites) &&
            (!subtitledOnly || subtitled?.contains(id) == true) &&
            (!unseenOnly || watched?.contains(id) != true) &&
            (term.isEmpty() || id in matches || file.name.contains(term, true) || id.contains(term, true))
    }.sortedByDescending { it.value.created }.map { it.key }.toList()
}
