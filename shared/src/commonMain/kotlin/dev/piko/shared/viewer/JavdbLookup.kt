package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Metadata-only adapter; selector reference: Ming0feng/metatube-sdk-go/provider/javdb (Apache-2.0).
 * Independent implementation; never attempts to bypass access controls. */
internal object JavdbPage {
    private val tags = Regex("<[^>]+>")
    private val options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    private val anchor = Regex("""<a\b([^>]*)>(.*?)</a\s*>""", options)
    private val href = Regex("""\bhref\s*=\s*["'](/v/[A-Za-z0-9]{1,64})["']""", RegexOption.IGNORE_CASE)
    private val strong = Regex("""<strong\b[^>]*>(.*?)</strong\s*>""", options)
    private val fields = Regex("""<strong\b[^>]*>([^<]{1,80})</strong\s*>\s*<span\b[^>]*\bclass\s*=\s*["'][^"']*\bvalue\b[^"']*["'][^>]*>(.*?)</span\s*>""", options)
    private val clipboard = Regex("""<a\b[^>]*\bdata-clipboard-text\s*=\s*["']([A-Za-z0-9-]{2,41})["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val valid = Regex("[A-Za-z0-9][A-Za-z0-9-]{1,40}")
    fun accepts(code: String) = valid.matches(code)
    private fun text(html: String) = tags.replace(html, "").replace("&nbsp;", " ").replace("&#39;", "'")
        .replace("&quot;", "\"").replace("&amp;", "&").trim()
    fun paths(html: String, code: String): List<String> {
        if (html.length > 2_000_000 || !accepts(code)) return emptyList()
        return anchor.findAll(html).mapNotNull { a ->
            val path = href.find(a.groupValues[1])?.groupValues?.get(1) ?: return@mapNotNull null
            path.takeIf { strong.findAll(a.groupValues[2]).any { s ->
                val n = text(s.groupValues[1])
                accepts(n) && metadataCode(n) == metadataCode(code)
            } }
        }.distinct().take(4).toList()
    }
    fun detail(html: String, code: String): MetadataEvidence? {
        if (html.length > 2_000_000 || !accepts(code)) return null
        val rows = fields.findAll(html).toList()
        fun field(labels: Set<String>) = rows.singleOrNull { text(it.groupValues[1]).trimEnd(':', '：') in labels }?.groupValues?.get(2)
        val numbers = listOfNotNull(field(setOf("番號", "番号", "ID", "Number"))?.let(::text)) +
            clipboard.findAll(html).map { it.groupValues[1] }.toList()
        if (numbers.isEmpty() || numbers.any { !accepts(it) || metadataCode(it) != metadataCode(code) }) return null
        val cast = field(setOf("演員", "演员", "Actor", "Actors")) ?: return null
        val names = anchor.findAll(cast).map { text(it.groupValues[2]) }.filter { it.isNotBlank() && it.length <= 120 }.distinct().toList()
        return if (names.isEmpty()) null else MetadataEvidence("javdb", metadataCode(code), names)
    }
}

internal class JavdbLookup(private val cache: PikoCacheStore, private val web: ViewerWeb, private val now: () -> Long) {
    private val mutex = Mutex()
    private val serializer = MapSerializer(String.serializer(), CodeWork.serializer())
    private var rows: MutableMap<String, CodeWork>? = null
    private val tried = mutableMapOf<String, Long>()
    private var retryAfter = 0L
    private suspend fun load() = rows ?: (cache.read("javdb-verified.json")?.let {
        runCatching { Json.decodeFromString(serializer, it) }.getOrNull()
    }.orEmpty().toMutableMap()).also { rows = it }
    suspend fun evidence(): Map<String, MetadataEvidence> = mutex.withLock {
        load().filterValues { it.found && it.actors.isNotEmpty() }.mapValues { (code, row) -> MetadataEvidence("javdb", code, row.actors) }
    }
    suspend fun lookup(codes: List<String>): Boolean = mutex.withLock {
        if (now() < retryAfter) return@withLock false
        val table = load()
        val todo = codes.filter(JavdbPage::accepts).distinctBy(::metadataCode).filter {
            val key = metadataCode(it)
            key !in table && (tried[key]?.let { time -> now() - time < 3600_000 } != true)
        }.take(5)
        var changed = false
        for (code in todo) {
            val key = metadataCode(code)
            tried[key] = now()
            try {
                val paths = JavdbPage.paths(web.page("https://javdb.com/search?q=$code&f=all"), code)
                val hits = mutableListOf<MetadataEvidence>()
                for (path in paths) {
                    delay(1000)
                    JavdbPage.detail(web.page("https://javdb.com$path"), code)?.let(hits::add)
                }
                if (hits.isNotEmpty() && hits.size == paths.size && hits.map { it.actors.toSet() }.distinct().size == 1) {
                    table[key] = CodeWork(actors = hits.first().actors, at = now(), found = true)
                    changed = true
                    cache.write("javdb-verified.json", Json.encodeToString(serializer, table))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { retryAfter = now() + 3600_000; break }
            delay(1000)
        }
        changed
    }
}
internal fun mergeOnlineEvidence(cloud: Map<String, MetadataEvidence>, local: Map<String, MetadataEvidence>): Map<String, MetadataEvidence> =
    (cloud.keys + local.keys).mapNotNull { key ->
        val a = cloud[key]
        val b = local[key]
        val chosen = when {
            a == null -> b
            b == null -> a
            a.source != "javdb" -> b
            a.actors.toSet() == b.actors.toSet() -> a
            else -> null
        }
        chosen?.let { key to it }
    }.toMap()
