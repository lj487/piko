package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** 查资料要用的网络，由入口给：不带网盘的登录。 */
interface ViewerWeb {
    /** 网页；不是 200 抛出来。 */
    suspend fun page(url: String): String

    /** 文件的一段；不是要的那段抛出来。 */
    suspend fun part(url: String, start: Long, length: Int): ByteArray

    /** 图片；不是 200、太大抛出来。 */
    suspend fun picture(url: String): ByteArray

    /** 发 JSON，返回 JSON。[key] 放在 ApiKey 头里，不跟着跳转。 */
    suspend fun ask(url: String, key: String, body: String): String
}

/** 只从这些地方取图。 */
fun pictureAllowed(url: String): Boolean {
    val match = Regex("https://([a-z0-9.-]+)/[^\\s]*").matchEntire(url) ?: return false
    val host = match.groupValues[1]
    val known = host in setOf("pics.dmm.co.jp", "awsimgsrc.dmm.co.jp", "sg-thumbnail-drive.mypikpak.com") || host.endsWith(".theporndb.net") || host.endsWith(".metadataapi.net")
    return known && listOf("now_printing", "noimage", "nowprinting").none { it in url.lowercase() }
}

@Serializable
data class AvbaseActor(val name: String, val talentId: String? = null)

@Serializable
data class CodeWork(
    val cover: String = "",
    val actors: List<String> = emptyList(),
    val at: Long = 0,
    val found: Boolean = false,
    val cast: List<AvbaseActor>? = null,
    val identityRetryAt: Long? = null,
)

/** avbase.net 上一个番号的主演和封面。结果存着，查不到的 7 天后再查。 */
class Avbase(private val cache: PikoCacheStore, private val web: ViewerWeb, private val now: () -> Long, private val gap: Long = 1_000) {
    private val turn = Mutex()
    private var works: MutableMap<String, CodeWork>? = null
    private var last = 0L

    private suspend fun load(): MutableMap<String, CodeWork> = works
        ?: (cache.read(FILE)?.let { runCatching { Json.decodeFromString(TABLE, it) }.getOrNull() }.orEmpty().toMutableMap()).also { works = it }

    /** 查过的；没查过、该再查的为 null。 */
    suspend fun known(code: String): CodeWork? = turn.withLock { load()[code]?.takeIf { it.found || now() - it.at < RETRY } }

    /** 去查。连不上为 null，不记。 */
    suspend fun needsIdentity(code: String): Boolean = known(code)?.needsIdentity() == true

    private fun CodeWork.needsIdentity(): Boolean = found && cast == null && actors.isNotEmpty() &&
        (identityRetryAt?.let { now() - it >= RETRY } != false)

    suspend fun work(code: String, refreshIdentity: Boolean = false): CodeWork? {
        return turn.withLock {
            val cached = load()[code]?.takeIf { it.found || now() - it.at < RETRY }
            if (cached != null && (!refreshIdentity || !cached.needsIdentity())) return@withLock cached
            val wait = gap - (now() - last)
            if (wait in 1..gap) delay(wait)
            last = now()
            val page = try {
                web.page("https://www.avbase.net/works?q=$code")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withLock null
            }
            val made = parseWork(page, code)?.copy(at = now())
                ?: cached?.copy(identityRetryAt = now()) ?: CodeWork(at = now())
            load()[code] = made
            try {
                cache.write(FILE, Json.encodeToString(TABLE, load()))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 存不下就下次再查
            }
            made
        }
    }

    companion object {
        private const val FILE = "avbase.json"
        private const val RETRY = 7L * 24 * 3600 * 1000
        private val TABLE = MapSerializer(String.serializer(), CodeWork.serializer())

        private fun norm(value: String): String {
            val plain = value.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
            return Regex("([a-z]+)0*([0-9]+)").matchEntire(plain)?.let { it.groupValues[1] + it.groupValues[2] } ?: plain
        }

        internal fun parseWork(page: String, code: String): CodeWork? {
            val start = page.indexOf("__NEXT_DATA__")
            if (start < 0) return null
            val from = page.indexOf('>', start) + 1
            val to = page.indexOf("</script>", from)
            if (from <= 0 || to < 0) return null
            val root = runCatching { Json.parseToJsonElement(page.substring(from, to)) }.getOrNull() as? JsonObject ?: return null
            val works = ((root["props"] as? JsonObject)?.get("pageProps") as? JsonObject)?.get("works") as? JsonArray ?: return null
            val work = works.mapNotNull { it as? JsonObject }.firstOrNull { norm(it["work_id"].text()) == norm(code) } ?: return null
            val cover = (work["products"] as? JsonArray).orEmpty().map { (it as? JsonObject)?.get("image_url").text() }.firstOrNull { pictureAllowed(it) }.orEmpty()
            val seen = mutableSetOf<String>()
            val cast = (work["actors"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { actor ->
                val name = actor["name"].text().trim()
                if (name.isEmpty()) return@mapNotNull null
                val talent = ((actor["talent"] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                    ?.takeIf { it.isNotEmpty() && it.length <= 32 && it.all { digit -> digit in '0'..'9' } }
                    ?.trimStart('0')?.ifEmpty { null }
                val key = talent?.let { "talent:$it" } ?: "name:$name"
                AvbaseActor(name, talent).takeIf { seen.add(key) }
            }
            return CodeWork(cover, cast.map { it.name }, found = true, cast = cast)
        }
    }
}

private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

class Performer(val name: String, val gender: String, val image: String, val sourceId: String? = null)

/**
 * 欧美片商的出演者：按文件指纹（oshash）查 ThePornDB。只发指纹；密钥由用户在手机上填，存在钥匙串。
 * 只读，不往对方写任何东西。照电脑的 `pikpak_hub/stashbox.py`。
 */
class Tpdb(private val web: ViewerWeb, private val key: () -> String?) {
    val ready: Boolean get() = !key().isNullOrBlank()

    /** 指纹 → 出演者。查不到、几个结果不一致的没有。 */
    suspend fun byHash(hashes: List<String>): Map<String, List<Performer>> {
        val secret = key()?.ifBlank { null } ?: return emptyMap()
        val wanted = hashes.filter(FINGERPRINT::matches).distinct().take(BATCH)
        if (wanted.isEmpty()) return emptyMap()
        val body = buildJsonObject {
            put("query", QUERY)
            putJsonObject("variables") {
                putJsonArray("f") {
                    wanted.forEach { hash -> add(buildJsonArray { add(buildJsonObject { put("hash", hash); put("algorithm", "OSHASH") }) }) }
                }
            }
        }
        val answer = Json.parseToJsonElement(web.ask(URL, secret, body.toString())) as? JsonObject
        val rows = (answer?.get("data") as? JsonObject)?.get("findScenesBySceneFingerprints") as? JsonArray ?: return emptyMap()
        if (rows.size != wanted.size) return emptyMap()
        return wanted.zip(rows).mapNotNull { (hash, scenes) ->
            val casts = (scenes as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::castOf) }.filter { it.isNotEmpty() }
            casts.firstOrNull()?.takeIf { casts.map { cast -> cast.map { p -> p.sourceId ?: p.name.lowercase() }.toSet() }.distinct().size == 1 }?.let { hash to it }
        }.toMap()
    }

    private fun castOf(scene: JsonObject): List<Performer> {
        val all = (scene["performers"] as? JsonArray).orEmpty().mapNotNull { ((it as? JsonObject)?.get("performer") as? JsonObject) }.mapNotNull { who ->
            val name = who["name"].text().trim().ifEmpty { return@mapNotNull null }
            val image = (who["images"] as? JsonArray).orEmpty().map { (it as? JsonObject)?.get("url").text() }.firstOrNull { pictureAllowed(it) }.orEmpty()
            Performer(name, who["gender"].text(), image, who["id"].text().takeIf { it.isNotBlank() })
        }
        return all.filter { it.gender != "MALE" }.ifEmpty { all }       // 有女演员或跨性别演员时不列男演员
    }

    companion object {
        internal const val HOST = "theporndb.net"
        internal const val PATH = "/graphql"
        internal const val URL = "https://$HOST$PATH"
        private const val BATCH = 40
        private val FINGERPRINT = Regex("[0-9a-f]{16}")
        private const val QUERY = "query Q(\$f: [[FingerprintQueryInput!]!]!) { findScenesBySceneFingerprints(fingerprints: \$f) " +
            "{ id title performers { as performer { id name disambiguation gender images { url } } } } }"
        const val CHUNK = 64 * 1024

        internal fun isReadOnlyLookup(body: JsonObject?): Boolean {
            if (body?.keys != setOf("query", "variables") || body["query"] != JsonPrimitive(QUERY)) return false
            val variables = body["variables"] as? JsonObject ?: return false
            if (variables.keys != setOf("f")) return false
            val batches = variables["f"] as? JsonArray ?: return false
            return batches.size in 1..BATCH && batches.all { batch ->
                val item = (batch as? JsonArray)?.singleOrNull() as? JsonObject
                val hash = item?.get("hash") as? JsonPrimitive
                item?.keys == setOf("hash", "algorithm") && item["algorithm"] == JsonPrimitive("OSHASH") &&
                    hash != null && hash.isString && FINGERPRINT.matches(hash.content)
            }
        }

        /** OpenSubtitles 的算法：大小 + 头尾各 64 KB 当 64 位小端整数相加。读不全为空串。 */
        fun oshash(size: Long, head: ByteArray, tail: ByteArray): String {
            if (size <= 8 || head.size != tail.size || head.isEmpty() || head.size % 8 != 0) return ""
            var total = size
            for (part in listOf(head, tail)) {
                for (i in part.indices step 8) {
                    var word = 0L
                    for (k in 7 downTo 0) word = (word shl 8) or (part[i + k].toLong() and 255)
                    total += word
                }
            }
            return total.toULong().toString(16).padStart(16, '0')
        }
    }
}
