package dev.piko.shared.viewer

import dev.piko.shared.viewer.faces.FaceBook
import dev.piko.shared.viewer.faces.KnownFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeadShotsTest {
    private class Shot(override val faces: List<FaceBox>, private val size: Int = 5_000) : Picture {
        override val width = 1920
        override val height = 1080
        override val light = 120.0
        val cut = mutableListOf<PixelBox>()
        var closed = false
        override fun jpeg(box: PixelBox, maxWidth: Int): ByteArray {
            cut += box
            return ByteArray(size)
        }

        override fun close() {
            closed = true
        }
    }

    private fun face(x: Double, pixels: Double, front: Double = 0.8) = FaceBox(x, 0.4, pixels, front, x - 0.05, 0.3, 0.1, 0.2)

    @Test
    fun `the biggest and straightest faces are offered`() {
        val shot = Shot(listOf(face(0.2, 60.0), face(0.5, 240.0), face(0.8, 200.0), face(0.9, 40.0), face(0.4, 300.0, front = 0.1)))
        val offered = shot.headShots()
        assertEquals(2, offered.size)
        assertTrue(offered[0].worth > offered[1].worth)
        assertTrue(shot.cut[0].let { 960 in it.left..it.right }, "脸在裁出来的中间")
        assertEquals(emptyList(), Shot(listOf(face(0.5, 30.0))).headShots())
        assertEquals(emptyList(), Shot(listOf(face(0.5, 200.0)), size = 100).headShots(), "裁不出来的不给")
    }

    private fun vector(vararg at: Int): FloatArray = FloatArray(8).also { v -> at.forEach { v[it] = 1f / kotlin.math.sqrt(at.size.toFloat()) } }

    private fun candidate(source: String, vararg at: Int, worth: Double = 1.0) = Candidate(source, vector(*at), HeadShot(ByteArray(10), worth))

    @Test
    fun `the face in the most videos is the person, others are not shown`() {
        // 本人在三部片里，合演的人只在一部里出现两次
        val mine = listOf(candidate("v1", 0), candidate("v2", 0), candidate("v3", 0, 1))
        val other = listOf(candidate("v1", 5), candidate("v1", 5, worth = 3.0), candidate("v2", 6))
        val chosen = mostSeen(mine + other)
        assertEquals(mine.toSet(), chosen?.toSet())
        // 分不出来：最多的只在一部片里，或者和第二组一样多
        assertNull(mostSeen(listOf(candidate("v1", 0), candidate("v1", 0), candidate("v1", 5))))
        assertNull(mostSeen(listOf(candidate("v1", 0), candidate("v2", 0), candidate("v1", 5), candidate("v2", 5))))
        assertNull(mostSeen(emptyList()))
    }

    @Test
    fun `a known face says whose face it is, not a neighbour's`() {
        val book = FaceBook("2026-12-01", sure = 0.62, maybe = 0.54, gap = 0.06, people = listOf(KnownFace("pa", "A", vector(0)), KnownFace("pb", "B", vector(0, 1))))
        assertTrue(book.knows("pa") && !book.knows("px"))
        assertTrue(book.belongsTo("pa", vector(0)))
        // 和 B 也够像，但 A 更像：不算 B 的
        assertFalse(book.belongsTo("pb", vector(0)))
        assertFalse(book.belongsTo("pa", vector(5)))
        assertFalse(book.belongsTo("px", vector(0)))
    }

    @Test
    fun `a recognised face is cut from the face under it, never a neighbour`() {
        val shot = Shot(listOf(face(0.2, 200.0), face(0.7, 200.0), face(0.9, 30.0)))
        assertNotEquals(null, shot.faceShot(1_300.0, 1_400.0))
        assertTrue(shot.cut.last().let { 1_344 in it.left..it.right })
        // 认出来的位置下面没有对得上的脸：不拿旁边的
        assertNull(shot.faceShot(900.0, 1_000.0))
        // 太小的不要
        assertNull(shot.faceShot(1_700.0, 1_760.0))
    }

    @Test
    fun `every round looks somewhere else`() {
        val all = (0 until 5).map { headMoments(it) }
        assertTrue(all.flatten().all { it in 0.04..0.94 })
        assertEquals(30, all.flatten().map { (it * 1000).toInt() }.distinct().size)
        assertEquals(listOf("a", "b", "c"), turnOf(listOf("a", "b", "c", "d", "e"), 0, 3))
        assertEquals(listOf("d", "e", "a"), turnOf(listOf("a", "b", "c", "d", "e"), 1, 3))
        assertEquals(listOf("a", "b"), turnOf(listOf("a", "b"), 7, 3).sorted())
        assertEquals(emptyList(), turnOf(emptyList<String>(), 3, 3))
    }

    @Test
    fun `videos of their own come first`() {
        val index = PeopleIndex(listOf(Person("p1", "A", videoIds = listOf("x", "y", "z")), Person("p2", "B", videoIds = listOf("x", "w"))))
        assertEquals(listOf("y", "z", "x"), index.ownFirst(index.people[0]))
    }

    private fun vec(vararg at: Pair<Int, Float>) = FloatArray(8).also { v ->
        at.forEach { (k, x) -> v[k] = x }
        val size = kotlin.math.sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        for (i in v.indices) v[i] /= size
    }

    private fun like(like: Double, at: Int, worth: Double) = LikeFace(like, vec(at to 1f), HeadShot(ByteArray(3_000), worth))

    @Test
    fun `the face like the photo is taken and the clearest one of it`() {
        val best = bestLike(listOf(like(0.34, 1, 50.0), like(0.28, 1, 90.0), like(0.12, 2, 200.0)))
        assertEquals(90.0, best?.worth)
        assertNull(bestLike(listOf(like(0.24, 1, 50.0))), "不够像")
        assertNull(bestLike(listOf(like(0.34, 1, 50.0), like(0.29, 2, 50.0))), "分不开")
        assertNull(bestLike(emptyList()))
    }

    @Test
    fun `a face far from the photo is not even cut`() {
        val shot = Shot(listOf(face(0.2, 200.0), face(0.7, 200.0)))
        assertNull(shot.likeFace(vec(1 to 1f), vec(2 to 1f), 300.0, 500.0))
        assertEquals(emptyList(), shot.cut)
        val hit = shot.likeFace(vec(1 to 1f), vec(1 to 1f, 2 to 1f), 1250.0, 1440.0)
        assertTrue(hit != null && hit.like > 0.7 && shot.cut.single().let { 1344 in it.left..it.right }, "是那张脸，不是别人的")
        val used = Shot(emptyList())
        assertEquals(1920, used.using { it.width })
        assertTrue(used.closed)
    }

    @Test
    fun `a chosen portrait is shown at once and stays until the index has it`() {
        val index = PeopleIndex(listOf(Person("p1", "A", "OLD", listOf("x")), Person("p2", "B", "", listOf("y"))))
        val shown = index.decorated(emptyMap(), mapOf("p1" to "AUTO", "p2" to "AUTO"), mapOf("p1" to "MINE"))
        assertEquals(listOf("MINE", "AUTO"), shown.people.map { it.avatarHash })
        assertNotEquals(index.people[0].avatarHash, shown.people[0].avatarHash)
        assertEquals(index.people, index.decorated(emptyMap(), emptyMap()).people)
    }
}
