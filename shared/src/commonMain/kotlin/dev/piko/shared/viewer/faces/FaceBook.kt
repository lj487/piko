package dev.piko.shared.viewer.faces

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

/** 已知的一个人。[id] 是人物索引里的编号。 */
class KnownFace(val id: String, val name: String, val vector: FloatArray)

/**
 * 电脑写的样脸：`{"version":1,"since":"2026-12-01","sure":0.62,"maybe":0.54,"gap":0.06,"people":[{"id","name","emb"}]}`，
 * emb 是 512 个半精度数的 base64。[since] 以前的视频电脑已经认过，手机只认之后的。
 */
class FaceBook(val since: String, val sure: Double, val maybe: Double, val gap: Double, val people: List<KnownFace>) {
    /** 这张脸是谁、多像；谁都不够像、或前两名分不开为 null。 */
    fun recognise(vector: FloatArray): Pair<KnownFace, Double>? {
        var best = -1.0
        var second = -1.0
        var who: KnownFace? = null
        for (person in people) {
            var dot = 0.0
            for (i in vector.indices) dot += vector[i] * person.vector[i].toDouble()
            if (dot > best) {
                second = best
                best = dot
                who = person
            } else if (dot > second) {
                second = dot
            }
        }
        return who?.takeIf { best >= maybe && best - second >= gap }?.let { it to best }
    }

    /** 加上手机上自己选的样脸（[extra]：人物 id → 名字、向量）；电脑已经有这个人的用电脑的。 */
    fun withSamples(extra: Map<String, Pair<String, FloatArray>>): FaceBook {
        val known = people.mapTo(HashSet()) { it.id }
        val more = extra.filterKeys { it !in known }.map { (id, sample) -> KnownFace(id, sample.first, sample.second) }
        return if (more.isEmpty()) this else FaceBook(since, sure, maybe, gap, people + more)
    }

    /** 有没有这个人的样脸。 */
    fun knows(id: String): Boolean = people.any { it.id == id }

    /** 这张脸是不是 [id] 这个人：和他的样脸够像（[maybe]），又没有别人比他更像。 */
    fun belongsTo(id: String, vector: FloatArray): Boolean {
        val mine = people.firstOrNull { it.id == id } ?: return false
        val like = dotOf(mine.vector, vector)
        return like >= maybe && people.none { it.id != id && dotOf(it.vector, vector) > like }
    }

    private fun dotOf(a: FloatArray, b: FloatArray): Double {
        var sum = 0.0
        for (i in a.indices) sum += a[i] * b[i].toDouble()
        return sum
    }

    /** 一部片里认出的脸合起来是哪些人：有一张很像的，或者有两张都像的。 */
    fun decide(hits: List<Pair<KnownFace, Double>>): List<KnownFace> = hits.groupBy { it.first.id }.values
        .filter { mine -> mine.any { it.second >= sure } || mine.size >= 2 }.map { it.first().first }

    companion object {
        private const val SIZE = 512

        fun parse(text: String): FaceBook? {
            val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
            if ((root["version"] as? JsonPrimitive)?.content != "1") return null
            fun number(key: String) = (root[key] as? JsonPrimitive)?.content?.toDoubleOrNull()
            fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val people = (root["people"] as? JsonArray)?.mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val id = item["id"].text()
                val name = item["name"].text()
                val vector = runCatching { vectorOf(item["emb"].text()) }.getOrNull()
                if (id.isEmpty() || name.isEmpty() || vector == null) null else KnownFace(id, name, vector)
            } ?: return null
            val since = root["since"].text()
            val sure = number("sure") ?: return null
            val maybe = number("maybe") ?: return null
            val gap = number("gap") ?: return null
            // 太松的门槛不用：宁可不认
            if (!Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(since) || maybe < 0.45 || sure < maybe || gap < 0.03) return null
            return FaceBook(since, sure, maybe, gap, people)
        }

        private fun vectorOf(text: String): FloatArray? {
            val bytes = Base64.decode(text)
            if (bytes.size != SIZE * 2) return null
            return FaceSteps.unit(FloatArray(SIZE) { halfToFloat((bytes[it * 2].toInt() and 255) or (bytes[it * 2 + 1].toInt() and 255 shl 8)) })
        }
    }
}
