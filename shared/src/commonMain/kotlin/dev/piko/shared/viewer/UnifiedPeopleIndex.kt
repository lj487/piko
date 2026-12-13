package dev.piko.shared.viewer

import io.github.nihildigit.pikpak.FileStat
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.*
import kotlin.time.Instant

/** Shared cloud index naming and audit contract. Legacy -phone names remain readable by Jasna. */
private val generationName = Regex("people-([0-9]{8}-[0-9]{6})(?:-phone)?\\.json", RegexOption.IGNORE_CASE)

internal fun peopleGeneration(name: String): String? =
    generationName.matchEntire(name)?.groupValues?.get(1)?.takeIf { stampMillis(it, TimeZone.UTC) != null }

// Pending cloud rows have no readable body. They become eligible on the next listing.
internal val FileStat.isPendingUpload: Boolean get() = phase == io.github.nihildigit.pikpak.TaskPhase.PENDING

/** Identical primary generation and tie-break ordering to the existing Jasna reader. */
internal fun selectPeopleGeneration(files: List<FileStat>): FileStat? =
    files.asSequence().filter { !it.isFolder && !it.trashed && !it.isPendingUpload && it.id.isNotBlank() && peopleGeneration(it.name) != null }
        .maxWithOrNull(compareBy<FileStat> { peopleGeneration(it.name).orEmpty() }
            .thenBy { it.modifiedTime.ifBlank { it.createdTime } }.thenBy { it.name }.thenBy { it.id })

internal expect fun peopleIndexSource(): String

private fun auditObject(raw: String?): JsonObject =
    raw?.let { runCatching { Json.parseToJsonElement(it.trimStart('\uFEFF')) as? JsonObject }.getOrNull() } ?: JsonObject(emptyMap())

private fun personRows(root: JsonObject): Map<String, JsonElement> =
    (root["people"] as? JsonArray).orEmpty().mapNotNull { value ->
        val id = ((value as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
        id?.let { it to value }
    }.toMap()

/** The audit describes the actual published content, not local scan attempts.
 * Large changes retain exact counts and the first 100 IDs, with an explicit truncation indicator.
 * Previous audit records remain in previous cloud generations. */
internal fun peoplePublication(beforeRaw: String?, after: JsonObject, source: String, now: Long, method: String, base: String?): JsonObject {
    val before = auditObject(beforeRaw)
    fun changes(old: Map<String, JsonElement>, new: Map<String, JsonElement>): JsonObject = buildJsonObject {
        val added = (new.keys - old.keys).sorted()
        val removed = (old.keys - new.keys).sorted()
        val updated = (old.keys intersect new.keys).filter { old[it] != new[it] }.sorted()
        for ((key, ids) in listOf("added" to added, "removed" to removed, "updated" to updated)) {
            put(key + "Count", ids.size)
            putJsonArray(key) { ids.take(100).forEach { add(it) } }
        }
        put("truncated", listOf(added, removed, updated).any { it.size > 100 })
    }
    return buildJsonObject {
        put("source", source)
        put("at", Instant.fromEpochMilliseconds(now).toString())
        put("method", method)
        base?.let { put("base", it) }
        val oldPeople = personRows(before)
        val newPeople = personRows(after)
        put("people", changes(oldPeople, newPeople))
        putJsonArray("peopleDetails") {
            (oldPeople.keys + newPeople.keys).distinct().sorted()
                .filter { oldPeople[it] != newPeople[it] }.take(100).forEach { id ->
                    val old = oldPeople[id] as? JsonObject
                    val new = newPeople[id] as? JsonObject
                    addJsonObject {
                        put("id", id)
                        old?.get("name")?.let { put("beforeName", it) }
                        new?.get("name")?.let { put("afterName", it) }
                        putJsonArray("fields") {
                            (old.orEmpty().keys + new.orEmpty().keys).distinct().sorted()
                                .filter { old?.get(it) != new?.get(it) }.forEach { add(it) }
                        }
                    }
                }
        }
        for (key in listOf("files", "posters")) {
            put(key, changes((before[key] as? JsonObject).orEmpty(), (after[key] as? JsonObject).orEmpty()))
        }
        putJsonArray("changedFields") {
            (before.keys + after.keys).distinct().sorted().filter {
                it !in setOf("updated", "by", "publication") && before[it] != after[it]
            }.forEach { add(it) }
        }
    }
}
