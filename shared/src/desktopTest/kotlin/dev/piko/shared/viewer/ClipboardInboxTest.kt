package dev.piko.shared.viewer

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipboardInboxTest {
    private fun magnet(n: Int) = "magnet:?xt=urn:btih:" + (9000 + n).toString().padStart(40, 'c')

    @AfterTest
    fun done() = ViewerInbox.clear()

    @Test
    fun `copied magnets are asked about once per session`() {
        ViewerInbox.clear()
        val text = "看这两个 ${magnet(1)} 和 ${magnet(2)}"
        assertEquals(2, ViewerInbox.offerCopied(text))
        assertEquals(listOf(magnet(1), magnet(2)), ViewerInbox.waiting.value)
        ViewerInbox.clear()
        // 取消了、又回到应用：同一份不再问
        assertEquals(0, ViewerInbox.offerCopied(text))
        assertTrue(ViewerInbox.waiting.value.isEmpty())
        // 没有磁力的文字不问
        assertEquals(0, ViewerInbox.offerCopied("一段普通的文字"))
    }

    @Test
    fun `reporting a bad torrent leaves valid links waiting for confirmation`() {
        val ed2k = "ed2k://|file|clip.mkv|123456|0123456789abcdef0123456789abcdef|/"
        for (link in listOf(magnet(3), ed2k)) {
            ViewerInbox.clear()
            ViewerInbox.offer(link)
            ViewerInbox.offerTorrent(byteArrayOf(0))
            ViewerInbox.dismissProblem(assertNotNull(ViewerInbox.problem.value))
            assertNull(ViewerInbox.problem.value)
            assertEquals(listOf(link), ViewerInbox.waiting.value)
        }
    }

    @Test
    fun `detecting copied links is on unless turned off`() {
        assertTrue(ViewerChoices().clipboard)
        assertEquals(false, parseChoices(choicesText(ViewerChoices(clipboard = false)))!!.clipboard)
        assertEquals(true, parseChoices("""{"version":1}""")!!.clipboard)
    }

    @Test
    fun `clipboard deduplicates ed2k file links by hash`() {
        val hash = "0123456789abcdef0123456789abcdef"
        val link = "ed2k://|file|clip 1.mkv|123456|$hash|/"
        val alias = "ed2k://%7Cfile%7Crenamed.mkv%7C123456%7C${hash.uppercase()}%7C/"
        assertEquals(1, ViewerInbox.offerCopied("$link\n$alias"))
        assertEquals(listOf(link), ViewerInbox.waiting.value)
        ViewerInbox.clear()
        assertEquals(0, ViewerInbox.offerCopied(alias))
    }
}
