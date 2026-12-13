package dev.piko.shared.viewer

import dev.piko.shared.search.nfkcNormalize
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

internal data class MetadataEvidence(val source: String, val code: String, val actors: List<String>)
private fun metadataName(raw: String) = nfkcNormalize(raw).trim().lowercase()
internal fun metadataCode(raw: String): String {
    val plain = metadataName(raw).filter { it in 'a'..'z' || it in '0'..'9' }
    return Regex("([a-z]+)0*([0-9]+)").matchEntire(plain)?.let { it.groupValues[1] + it.groupValues[2] } ?: plain
}

/** Exact work-code evidence; ambiguous highest-weight records are excluded, never guessed. */
internal fun parseMetadataEvidence(raw: String): Map<String, MetadataEvidence>? {
    val root = runCatching { Json.parseToJsonElement(raw.trimStart('\uFEFF')) as? JsonObject }.getOrNull() ?: return null
    if ((root["version"] as? JsonPrimitive)?.intOrNull != 1) return null
    val rows = root["works"] as? JsonArray ?: return null
    val candidates = rows.mapNotNull { value ->
        val row = value as? JsonObject ?: return@mapNotNull null
        fun field(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val code = metadataCode(field("code"))
        val source = field("source").lowercase()
        if (code.isEmpty() || source !in setOf("javdb", "avbase")) return@mapNotNull null
        val actors = (row["actors"] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { n -> n.isNotEmpty() && n.length <= 120 }
        }?.distinctBy(::metadataName).orEmpty()
        if (actors.isEmpty()) null else MetadataEvidence(source, code, actors)
    }
    fun weight(row: MetadataEvidence) = if (row.source == "javdb") 100 else 80
    return candidates.groupBy { it.code }.mapNotNull { (code, evidence) ->
        val max = evidence.maxOf(::weight)
        val best = evidence.filter { weight(it) == max }
        if (best.map { row -> row.actors.map(::metadataName).toSet() }.distinct().size == 1) code to best.first() else null
    }.toMap()
}

/** Preserve existing AVBase identity only where the high-weight cast has the exact same name. */
internal fun weightedWork(code: String, cached: CodeWork?, evidence: Map<String, MetadataEvidence>): CodeWork? {
    val row = evidence[metadataCode(code)] ?: return cached
    if (row.source != "javdb" && cached?.found == true && cached.actors.isNotEmpty()) return cached
    val known = cached?.cast.orEmpty().groupBy { metadataName(it.name) }
    val cast = row.actors.map { name -> AvbaseActor(name, known[metadataName(name)].orEmpty().singleOrNull()?.talentId) }
    return CodeWork(cached?.cover.orEmpty(), row.actors, cached?.at ?: 0L, true, cast)
}

internal const val PEOPLE_PUBLISHER_FILE = "people-publisher.json"

/** Explicit cloud publisher selection. Absence preserves legacy client mode, not a distributed lock. */
internal suspend fun WorkContext.clientIsPublisher(owner: String): Boolean {
    val drive = drive()
    check(drive.account == owner && this.owner == owner)
    val roots = drive.listFiles("").filter { !it.trashed && it.name == LIBRARY_FOLDER }
    check(roots.size <= 1 && roots.all { it.isFolder }) { "片库目录冲突" }
    val root = roots.singleOrNull() ?: return true
    val matches = drive.listFiles(root.id).filter { !it.trashed && it.name == PEOPLE_PUBLISHER_FILE }
    if (matches.isEmpty()) return true
    check(matches.size == 1 && !matches[0].isFolder && matches[0].sizeBytes in 1L..4096L) { "索引发布策略异常" }
    val repo = repository()
    check(repo.currentAccount == owner)
    val bytes = repo.readBytes(matches[0].id).getOrThrow()
    check(this.owner == owner && repo.currentAccount == owner && bytes.size.toLong() == matches[0].sizeBytes)
    val policy = Json.parseToJsonElement(bytes.decodeToString().trimStart('\uFEFF')) as? JsonObject
    val authority = (policy?.get("authority") as? JsonPrimitive)?.contentOrNull
    check((policy?.get("version") as? JsonPrimitive)?.intOrNull == 1 && authority in setOf("piko", "hub")) { "索引发布策略无效" }
    return authority == "piko"
}

internal suspend fun WorkContext.requireClientPublisher(owner: String) {
    check(clientIsPublisher(owner)) { "云端已指定 Hub 发布索引" }
}

internal class CloudMetadata(private val context: WorkContext) {
    suspend fun read(): Map<String, MetadataEvidence> {
        val owner = context.owner ?: return emptyMap()
        return try {
            val file = context.shelf.newest("metadata", 8L * 1024 * 1024) ?: return emptyMap()
            val repo = context.repository()
            check(repo.currentAccount == owner)
            val bytes = repo.readBytes(file.id).getOrThrow()
            check(context.owner == owner && repo.currentAccount == owner && bytes.size.toLong() == file.sizeBytes)
            parseMetadataEvidence(bytes.decodeToString()).orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
            emptyMap()
        }
    }
}
