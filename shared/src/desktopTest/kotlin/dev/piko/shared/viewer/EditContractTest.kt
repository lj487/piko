package dev.piko.shared.viewer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 手机写、电脑读的改动，两边各自对着同一份样例测：这里测写出来一字不差，电脑那边（pikpak-hub 的 `tests/test_edit_contract.py`）测读得懂。
 * 加一种改动、改字段时两份样例一起换，校验值也一起换。
 */
class EditContractTest {
    private val text = assertNotNullResource("/viewer-contract/edits.jsonl")
    private val rows = text.decodeToString().trim().lines().map { Json.parseToJsonElement(it).jsonObject }

    private fun assertNotNullResource(path: String): ByteArray = checkNotNull(javaClass.getResourceAsStream(path)) { path }.readBytes()

    private fun JsonObject.word(key: String) = (this[key] as? JsonPrimitive)?.content.orEmpty()

    @Test
    fun `every edit is written exactly as the computer expects it`() {
        for (row in rows) {
            val op = row.getValue("op").jsonObject
            val edit = PeopleEdit(
                op.word("i"), op.word("t").toLong(), checkNotNull(EditKind.of(op.word("o"))),
                person = op.word("p"), into = op.word("q"), name = op.word("n"), video = op.word("v"), other = op.word("w"), undo = op.word("u"),
            )
            assertEquals(row.word("name"), folderName(edit), op.word("o"))
        }
    }

    @Test
    fun `every kind the phone can send is in the sample`() {
        assertEquals(EditKind.entries.filter { it != EditKind.SAME }.map { it.wire }.toSet(), rows.map { it.getValue("op").jsonObject.word("o") }.toSet())
    }

    @Test
    fun `both sides test against the same sample`() {
        assertEquals("0638872fe2a757bc2d4800b8860b08882bfbdeda79db19280fc6186ceed117cf", MessageDigest.getInstance("SHA-256").digest(text).joinToString("") { "%02x".format(it) })
    }
}
