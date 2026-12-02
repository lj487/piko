package dev.piko.shared.viewer

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClipboardInboxTest {
    private fun magnet(n: Int) = "magnet:?xt=urn:btih:" + (9000 + n).toString().padStart(40, 'c')

    @AfterTest
    fun done() = ViewerInbox.clear()

    @Test
    fun `copied magnets are asked about once, and not at all when already submitted`() {
        ViewerInbox.clear()
        val text = "看这两个 ${magnet(1)} 和 ${magnet(2)}"
        val known = setOf(magnet(2).substringAfterLast(':').lowercase())
        assertEquals(1, ViewerInbox.offerCopied(text, known))
        assertEquals(listOf(magnet(1)), ViewerInbox.waiting.value)
        ViewerInbox.clear()
        // 取消了、又回到应用：同一份不再问
        assertEquals(0, ViewerInbox.offerCopied(text, known))
        assertTrue(ViewerInbox.waiting.value.isEmpty())
        // 没有磁力的文字不问
        assertEquals(0, ViewerInbox.offerCopied("一段普通的文字", emptySet()))
    }

    @Test
    fun `detecting copied links is on unless turned off`() {
        assertTrue(ViewerChoices().clipboard)
        assertEquals(false, parseChoices(choicesText(ViewerChoices(clipboard = false)))!!.clipboard)
        assertEquals(true, parseChoices("""{"version":1}""")!!.clipboard)
    }
}
