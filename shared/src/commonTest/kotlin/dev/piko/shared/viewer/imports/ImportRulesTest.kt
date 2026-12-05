package dev.piko.shared.viewer.imports

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 手机上的规则和电脑上的一样：同样的名字，电脑算出什么，这里就要算出什么。 */
class ImportRulesTest {
    @Test
    fun `the phone gives the same answers as the computer`() {
        assertEquals(emptyList(), differences(IMPORT_RULES_FIXTURE).take(20))
    }

    @Test
    fun `rules that cannot be read are not used`() {
        for (text in listOf("", "[]", "{}", """{"version":2}""", """{"version":1}""", """{"version":1,"watermarks":["a"]}""")) assertNull(RuleData.parse(text), text)
    }

    @Test
    fun `a file that is not a torrent is refused`() {
        for (bytes in listOf("", "d", "i12e", "d4:infod6:lengthi1eee", "4:info", "d4:infoe", "l".repeat(200), "d4:info99:abce")) {
            assertFailsWith<BadTorrent>(bytes) { torrentToMagnet(bytes.encodeToByteArray()) }
        }
    }

    @Test
    fun `sha1 is sha1`() {
        fun hex(text: String) = sha1(text.encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        assertEquals("da39a3ee5e6b4b0d3255bfef95601890afd80709", hex(""))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", hex("abc"))
        assertEquals("84983e441c3bd26ebaae4aa1f95129e5e54670f1", hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"))
        assertEquals("34aa973cd4c4daa4f61eeb2bdbad27316534016f", hex("a".repeat(1_000_000)))
    }
}

/** 和电脑的答案对不上的地方。 */
internal fun differences(fixture: String): List<String> {
    val root = Json.parseToJsonElement(fixture).jsonObject
    val rules = ImportRules(assertNotNull(RuleData.parse(root.getValue("rules").toString())))
    val out = mutableListOf<String>()
    fun same(what: String, expected: Any?, actual: Any?) {
        if (expected != actual) out += "$what: 电脑 $expected，手机 $actual"
    }
    for (each in root.getValue("stems").jsonArray) {
        val item = each.jsonObject
        val text = item.getValue("in").text()!!
        same("clean $text", item.getValue("clean").text(), rules.cleanName(text))
        same("meaningless $text", item.getValue("meaningless").jsonPrimitive.boolean, rules.meaningless(text))
        same("simple $text", item.getValue("simple").text(), rules.simple(text))
        same("tokens $text", item.getValue("tokens").texts(), tokensOf(text))
        same("unc $text", item.getValue("unc").text(), rules.uncensoredCode(text))
        same("ext $text", item.getValue("ext").text(), extOf(text))
        same("stem $text", item.getValue("stem").text(), stemOf(text))
        same("bare $text", (item.getValue("bare") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.int, rules.barePart(text))
        same("sample $text", item.getValue("sample").jsonPrimitive.boolean, rules.isSample(text))
        val jav = rules.javName(text)
        val expected = (item.getValue("jav") as? JsonObject)?.let {
            CodeInfo(it.getValue("code").text()!!, it.getValue("part").jsonPrimitive.int, it.getValue("unc").jsonPrimitive.boolean, it.getValue("sub").jsonPrimitive.boolean, it.getValue("c").jsonPrimitive.boolean)
        }
        same("jav $text", expected, jav)
        same("suffix $text", item.getValue("suffix").text(), jav?.let(rules::nameSuffix))
    }
    for (each in root.getValue("junk").jsonArray) {
        val item = each.jsonObject
        val name = item.getValue("name").text()!!
        same("junk $name", item.getValue("out").text(), rules.junkReason(name, item.getValue("size").jsonPrimitive.long, item.getValue("folders").texts()))
        same("ext $name", item.getValue("ext").text(), extOf(name))
        same("stem $name", item.getValue("stem").text(), stemOf(name))
    }
    val aliases = root.getValue("aliases").jsonArray.associate { it.jsonArray[0].text()!! to it.jsonArray[1].texts() }
    same("aliases", aliases, rules.personAliases(aliases.keys.toList()))
    for (each in root.getValue("person").jsonArray) same("person ${each.jsonArray[0]}", each.jsonArray[1].text(), rules.matchPerson(each.jsonArray[0].text()!!, aliases))
    val studios = root.getValue("studios").texts()
    for (each in root.getValue("studio").jsonArray) same("studio ${each.jsonArray[0]}", each.jsonArray[1].text(), rules.matchStudio(each.jsonArray[0].text()!!, studios))
    for (each in root.getValue("subs").jsonArray) same("sub $each", each.jsonArray[2].text(), rules.subtitleLanguage(each.jsonArray[0].text()!!, each.jsonArray[1].text()!!))
    for (each in root.getValue("prefix").jsonArray) same("prefix $each", each.jsonArray[2].text(), rules.prefixed(each.jsonArray[0].text()!!, each.jsonArray[1].texts()))
    for (each in root.getValue("magnets").jsonArray) {
        val found = findImportLinks(each.jsonArray[0].text()!!)
        same("magnets $each", each.jsonArray[1].texts(), found)
        same("hash $each", each.jsonArray[2].texts(), found.map(::magnetHash))
    }
    for (each in root.getValue("torrents").jsonArray) {
        val bytes = each.jsonArray[0].text()!!.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        same("torrent", each.jsonArray[1].text(), torrentToMagnet(bytes))
    }
    for (each in root.getValue("parts").jsonArray) same("part $each", each.jsonArray[2].text(), rules.partLabel(each.jsonArray[0].jsonPrimitive.int, each.jsonArray[1].jsonPrimitive.int))
    for (each in root.getValue("label").jsonArray) same("label $each", each.jsonArray[1].jsonPrimitive.boolean, ImportRules.isLabel(each.jsonArray[0].text()!!))
    return out
}

private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private fun JsonElement.texts(): List<String> = (this as JsonArray).map { it.jsonPrimitive.content }

/** 对照答案里带的那份规则表。 */
internal val IMPORT_RULES_FIXTURE_FOR_TESTS: String get() = Json.parseToJsonElement(IMPORT_RULES_FIXTURE).jsonObject.getValue("rules").toString()
