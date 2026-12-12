package dev.piko.shared.plugins

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Initial safe configuration subset, not a general-purpose JavaScript runtime.
 * A .js file may contain only: function configure() { return <JSON object>; }
 * The same JSON object can be used directly. No eval, loops, calls or host bindings.
 */
object ReadOnlyPlugin {
    const val MAX_SOURCE_CHARS = 16_384
    const val MAX_FILES = 5_000
    private val wrapper = Regex("""^\s*function\s+configure\s*\(\s*\)\s*\{\s*return\s+(\{[\s\S]*\})\s*;\s*\}\s*$""")
    private val json = Json { ignoreUnknownKeys = false }

    @Serializable
    data class Rules(
        val contains: String = "",
        val extensions: List<String> = emptyList(),
        val minimumBytes: Long = 0L,
        val sort: Sort = Sort.NAME_ASC,
    )

    @Serializable
    enum class Sort { NAME_ASC, NAME_DESC, SIZE_ASC, SIZE_DESC }

    data class Entry(val name: String, val sizeBytes: Long)

    fun parse(source: String): Rules {
        require(source.length <= MAX_SOURCE_CHARS)
        val trimmed = source.trim()
        val literal = if (trimmed.startsWith("{")) trimmed else
            requireNotNull(wrapper.matchEntire(trimmed)) { "Unsupported script syntax" }.groupValues[1]
        return json.decodeFromString<Rules>(literal).also { rules ->
            require(rules.contains.length <= 256 && rules.minimumBytes >= 0)
            require(rules.extensions.size <= 32 && rules.extensions.all {
                it.length in 1..16 && it.all { c -> c.isLetterOrDigit() }
            })
        }
    }

    fun preview(rules: Rules, entries: List<Entry>): List<Entry> {
        require(entries.size <= MAX_FILES)
        val extensions = rules.extensions.map { it.lowercase() }.toSet()
        val matches = entries.filter { entry ->
            entry.sizeBytes >= rules.minimumBytes &&
                entry.name.contains(rules.contains, ignoreCase = true) &&
                (extensions.isEmpty() || entry.name.substringAfterLast('.', "").lowercase() in extensions)
        }
        return when (rules.sort) {
            Sort.NAME_ASC -> matches.sortedBy { it.name.lowercase() }
            Sort.NAME_DESC -> matches.sortedByDescending { it.name.lowercase() }
            Sort.SIZE_ASC -> matches.sortedBy { it.sizeBytes }
            Sort.SIZE_DESC -> matches.sortedByDescending { it.sizeBytes }
        }
    }
}
