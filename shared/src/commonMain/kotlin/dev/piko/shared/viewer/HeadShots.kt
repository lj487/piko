package dev.piko.shared.viewer

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/** 给人挑的一张大头照，裁好的 JPEG。[worth] 越大越清楚、越正。 */
class HeadShot(val bytes: ByteArray, val worth: Double)

private const val SMALLEST = 56.0
private const val LEAST_FRONT = 0.2
private const val PER_PICTURE = 2

/** 一张图里的脸，大的正的先，最多两张。每张裁成大头照。 */
internal fun Picture.headShots(): List<HeadShot> = faces
    .filter { it.pixels >= SMALLEST && it.front >= LEAST_FRONT }
    .sortedByDescending { it.worthShowing() }
    .take(PER_PICTURE)
    .mapNotNull { face -> jpeg(headBox(width, height, face), POSTER_WIDTH)?.takeIf { it.size in HEAD_BYTES }?.let { HeadShot(it, face.worthShowing()) } }

private fun FaceBox.worthShowing() = min(pixels, 260.0) * (0.3 + min(front, 0.6))

internal val HEAD_BYTES = 2_000..2_000_000

/** 一张候选脸：[source] 是从哪部片来的（海报、截图、画面都算那部片），[vector] 是认脸用的。 */
internal class Candidate(val source: String, val vector: FloatArray, val shot: HeadShot)

/** 认脸找到的脸（横坐标 [left] 到 [right] 像素）裁成大头照。对不上图里的哪张脸、太小、太偏、裁不出来为 null。 */
internal fun Picture.faceShot(left: Double, right: Double): HeadShot? {
    val center = (left + right) / 2
    val face = faces.minByOrNull { abs(it.x * width - center) }?.takeIf { abs(it.x * width - center) <= (right - left) / 2 } ?: return null
    if (face.pixels < SMALLEST || face.front < LEAST_FRONT) return null
    val bytes = jpeg(headBox(width, height, face), POSTER_WIDTH)?.takeIf { it.size in HEAD_BYTES } ?: return null
    return HeadShot(bytes, face.worthShowing())
}

/**
 * 不知道本人长什么样时：同一张脸分成一组，出现在最多不同片子里的那一组是本人（别人只在合演的那几部里）。
 * 最多的那组只在一部片里、或者和第二组一样多，分不出来，为 null。
 */
internal fun mostSeen(found: List<Candidate>): List<Candidate>? {
    val groups = mutableListOf<MutableList<Candidate>>()
    for (each in found.sortedByDescending { it.shot.worth }) {
        val group = groups.maxByOrNull { dot(it.first().vector, each.vector) }?.takeIf { dot(it.first().vector, each.vector) >= SAME_FACE }
        if (group != null) group += each else groups += mutableListOf(each)
    }
    val ranked = groups.map { it to it.mapTo(HashSet()) { candidate -> candidate.source }.size }.sortedByDescending { it.second }
    val (top, films) = ranked.firstOrNull() ?: return null
    val next = ranked.getOrNull(1)?.second ?: 0
    return top.takeIf { films >= 2 && films > next }
}

/** 和照片比过的一张脸。 */
internal class LikeFace(val like: Double, val vector: FloatArray, val shot: HeadShot)

internal fun dot(a: FloatArray, b: FloatArray): Double {
    var sum = 0.0
    for (i in a.indices) sum += a[i] * b[i].toDouble()
    return sum
}

/** 横坐标在 [left] 到 [right]（像素）的那张脸，和照片多像。太不像的不要。 */
internal fun Picture.likeFace(wanted: FloatArray, vector: FloatArray, left: Double, right: Double): LikeFace? {
    val like = dot(wanted, vector)
    if (like < SOMEWHAT) return null
    val face = faces.minByOrNull { abs(it.x * width - (left + right) / 2) } ?: return null
    val bytes = jpeg(headBox(width, height, face), POSTER_WIDTH)?.takeIf { it.size in HEAD_BYTES } ?: return null
    return LikeFace(like, vector, HeadShot(bytes, face.worthShowing()))
}

/** 门槛和电脑上的一样（tools/make_portraits.py 的 closed）：够像、又比片子里别的脸像得多，才算是本人；本人的脸里挑最清楚的。 */
internal fun bestLike(seen: List<LikeFace>): HeadShot? {
    val best = seen.maxByOrNull { it.like } ?: return null
    val (mine, others) = seen.partition { dot(it.vector, best.vector) >= SAME_FACE }
    if (best.like < LIKE || best.like - (others.maxOfOrNull { it.like } ?: 0.0) < LIKE_GAP) return null
    return mine.maxByOrNull { it.shot.worth }?.shot
}

private const val SOMEWHAT = 0.10
private const val LIKE = 0.26
private const val LIKE_GAP = 0.10
private const val SAME_FACE = 0.45

/** 用完就关。 */
internal inline fun <T> Picture.using(block: (Picture) -> T): T = try {
    block(this)
} finally {
    close()
}

/** 第 [round] 次看片子的哪些地方：每次都不一样，片头片尾不看。 */
fun headMoments(round: Int, count: Int = 6): List<Double> = List(count) {
    val at = (it + 0.5) / count + round * 0.0771
    0.04 + 0.9 * (at - floor(at))
}

/** 第 [round] 次看哪几个：[ids] 里挨着往后取 [count] 个，到头再从头来。 */
internal fun <T> turnOf(ids: List<T>, round: Int, count: Int): List<T> =
    if (ids.isEmpty()) emptyList() else List(min(count, ids.size)) { ids[(round * count + it) % ids.size] }.distinct()

/** 一个人的视频，先给只有这个人的：别人的脸少。 */
internal fun PeopleIndex.ownFirst(person: Person): List<String> {
    val shared = HashMap<String, Int>()
    for (each in people) for (id in each.videoIds) shared[id] = (shared[id] ?: 0) + 1
    return person.videoIds.sortedBy { if ((shared[it] ?: 1) > 1) 1 else 0 }
}
