package dev.piko.shared.viewer

/** Only a complete content fingerprint is safe as a persistent identity, never a filename or path. */
internal fun processedVideoKey(hash: String): String? =
    hash.uppercase().takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'A'..'F' } }

internal fun <T> normalizeProcessedKeys(records: Map<String, T>, merge: (T, T) -> T): Map<String, T> {
    val result = linkedMapOf<String, T>()
    for ((hash, value) in records) {
        val key = processedVideoKey(hash) ?: continue
        val old = result[key]
        result[key] = if (old == null) value else merge(old, value)
    }
    return result
}

/** A successful scan with no match is still a completed scan. Only a technical failure is retried. */
internal fun shouldProcessFace(record: SavedFace?, now: Long, retry: Long): Boolean =
    record == null || (record.failed && now - record.at >= retry)

internal fun pendingFacePeople(record: SavedFace, fileId: String): List<String> =
    if (record.failed) emptyList() else record.people.distinct().filterNot { it in record.delivered[fileId].orEmpty() }
