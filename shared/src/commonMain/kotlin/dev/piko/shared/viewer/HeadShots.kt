package dev.piko.shared.viewer

import dev.piko.shared.viewer.faces.FaceBook
import dev.piko.shared.viewer.faces.FaceReader
import dev.piko.shared.viewer.faces.pixels
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/** 给人挑的一张大头照，裁好的 JPEG。[worth] 越大越清楚、越正；[front] 是正脸程度，0 到 1；[vector] 是认脸的向量，没有模型为 null。 */
class HeadShot(
    val bytes: ByteArray, val worth: Double, val front: Double = 1.0, val vector: FloatArray? = null,
    val face: FaceBox? = null, val source: ByteArray? = null, val framing: PortraitCrop? = null,
)

private const val SMALLEST = 56.0
private const val LEAST_FRONT = 0.2
private const val PER_PICTURE = 2

/** 一张图里的脸，大的正的先，最多两张。每张裁成大头照。 */
internal fun Picture.headShots(): List<HeadShot> = faces
    .filter { it.pixels >= SMALLEST && it.front >= LEAST_FRONT }
    .sortedByDescending { it.worthShowing() }
    .take(PER_PICTURE)
    .mapNotNull { face -> portrait(face)?.takeIf { it.size in HEAD_BYTES }?.let { HeadShot(it, face.worthShowing(), face.front, face = face) } }

private fun FaceBox.worthShowing() = min(pixels, 260.0) * (0.3 + min(front, 0.6))

internal val HEAD_BYTES = 2_000..2_000_000

/** 一张候选脸：[source] 是从哪部片来的（海报、截图、画面都算那部片），[vector] 是认脸用的。 */
internal class Candidate(val source: String, val vector: FloatArray, val shot: HeadShot)

/** 认脸找到的脸（横坐标 [left] 到 [right] 像素）裁成大头照。对不上图里的哪张脸、太小、太偏、裁不出来为 null。 */
internal fun Picture.faceShot(left: Double, right: Double): HeadShot? {
    val center = (left + right) / 2
    val face = faces.minByOrNull { abs(it.x * width - center) }?.takeIf { abs(it.x * width - center) <= (right - left) / 2 } ?: return null
    if (face.pixels < SMALLEST || face.front < LEAST_FRONT) return null
    val bytes = portrait(face)?.takeIf { it.size in HEAD_BYTES } ?: return null
    return HeadShot(bytes, face.worthShowing(), face.front, face = face)
}

/** 重新获取头像时要多像本人才列。有样脸时比样脸；没有样脸时是“同一张脸”的门槛（[same]）。 */
enum class FaceMatch(internal val same: Double) {
    STRICT(0.52),
    NORMAL(SAME_FACE),
    LOOSE(0.38),
}

/** 重新获取头像时要多正的脸才列。[least] 是正脸程度的下限。 */
enum class FaceAngle(internal val least: Double) {
    FRONT(0.55),
    SLIGHT(0.35),
    ANY(LEAST_FRONT),
}

/**
 * 和 [id] 的样脸比：[FaceMatch.STRICT] 很像（[FaceBook.sure]）又比别人像得多，[FaceMatch.NORMAL] 够像（[FaceBook.maybe]）又比别人像，
 * [FaceMatch.LOOSE] 差一点、但还是比别人像；都不算为 null。
 */
internal fun FaceBook.levelOf(id: String, vector: FloatArray): FaceMatch? {
    val mine = people.firstOrNull { it.id == id } ?: return null
    val like = dot(mine.vector, vector)
    val rival = people.filter { it.id != id }.maxOfOrNull { dot(it.vector, vector) } ?: -1.0
    return when {
        like >= sure && like - rival >= gap -> FaceMatch.STRICT
        like >= maybe && like > rival -> FaceMatch.NORMAL
        like >= maybe - LOOSER && like > rival -> FaceMatch.LOOSE
        else -> null
    }
}

/** 一张候选脸，连同认它的结果：界面上改「像不像」「角度」时就在这些里重挑，不用再找。 */
class FaceOption internal constructor(
    val shot: HeadShot,
    /** 从哪部片来的。 */
    internal val source: String,
    /** 认脸的向量；手机上没有模型为 null。 */
    internal val vector: FloatArray?,
    /** 和样脸比的结果，[sampled] 时才有用。 */
    internal val level: FaceMatch?,
    /** 这个人有样脸。 */
    internal val sampled: Boolean,
)

/** 一张图里的候选脸。有模型就认（太小、太偏的不认），这个人有样脸就和它比；没有模型就照大小和正不正挑两张。 */
internal fun Picture.optionsIn(source: String, read: FaceReader?, book: FaceBook?, person: String): List<FaceOption> {
    // One bounded source per frame, shared by every face. Never used as the upload payload.
    val original by lazy { portraitSource() }
    fun HeadShot.editable(embedding: FloatArray? = null) = HeadShot(bytes, worth, front, embedding, face, original)
    if (read == null) return headShots().map { FaceOption(it.editable(), source, null, null, sampled = false) }
    return pixels()?.let { read.read(it, smallest = SMALLEST, front = LEAST_FRONT, most = MOST_READ) }.orEmpty().mapNotNull { face ->
        val shot = faceShot(face.face.left, face.face.right) ?: return@mapNotNull null
        FaceOption(shot.editable(face.vector), source, face.vector, book?.levelOf(person, face.vector), sampled = book != null)
    }
}

/** 按「像不像」「角度」挑出来要列的，和是怎么挑的；还没有候选为 null。 */
class PickedFaces(val shots: List<HeadShot>, val how: ShotCheck?)

fun pickFaces(options: List<FaceOption>, match: FaceMatch, angle: FaceAngle): PickedFaces {
    if (options.isEmpty()) return PickedFaces(emptyList(), null)
    fun List<FaceOption>.shown() = filter { it.shot.front >= angle.least }.map { it.shot }
    if (options.any { it.vector == null }) return PickedFaces(options.shown(), ShotCheck.NO_MODEL)
    if (options.first().sampled) return PickedFaces(options.filter { option -> option.level?.let { it <= match } == true }.shown(), ShotCheck.SAMPLE)
    // 先按长相分组再看角度：侧脸也能帮着认出谁是本人
    val mine = mostSeen(options.map { Candidate(it.source, it.vector!!, it.shot) }, match.same)
        ?: return PickedFaces(options.shown(), ShotCheck.UNSURE)
    val chosen = mine.mapTo(HashSet()) { it.shot }
    return PickedFaces(options.filter { it.shot in chosen }.shown(), ShotCheck.MOST_SEEN)
}

/**
 * 不知道本人长什么样时：同一张脸分成一组，出现在最多不同片子里的那一组是本人（别人只在合演的那几部里）。
 * 最多的那组只在一部片里、或者和第二组一样多，分不出来，为 null。
 */
internal fun mostSeen(found: List<Candidate>, same: Double = SAME_FACE): List<Candidate>? {
    val groups = mutableListOf<MutableList<Candidate>>()
    for (each in found.sortedByDescending { it.shot.worth }) {
        val group = groups.maxByOrNull { dot(it.first().vector, each.vector) }?.takeIf { dot(it.first().vector, each.vector) >= same }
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
    val bytes = portrait(face)?.takeIf { it.size in HEAD_BYTES } ?: return null
    return LikeFace(like, vector, HeadShot(bytes, face.worthShowing(), face.front))
}

/** 门槛和电脑上的一样（tools/make_portraits.py 的 closed）：够像、又比片子里别的脸像得多，才算是本人；本人的脸里挑最清楚的。 */
internal fun bestLike(seen: List<LikeFace>): HeadShot? {
    val best = seen.maxByOrNull { it.like } ?: return null
    val (mine, others) = seen.partition { dot(it.vector, best.vector) >= SAME_FACE }
    if (best.like < LIKE || best.like - (others.maxOfOrNull { it.like } ?: 0.0) < LIKE_GAP) return null
    return mine.maxByOrNull { it.shot.worth }?.shot
}

private const val SOMEWHAT = 0.10
private const val LOOSER = 0.08

/** 一张图最多认几张脸：认一张要算一阵，合照里小的那些多半也不是要的。 */
private const val MOST_READ = 3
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
