package dev.piko.shared.viewer.plugins

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 两个引擎（电脑上的 Rhino、iPhone 上的 JavaScriptCore）对同一套写法要一样：电脑上测过的插件到手机上照样跑。
 * 电脑上由 RhinoScriptEngineTest 跑，iOS 模拟器上由 JscScriptEngineTest 跑。测试名不带逗号（苹果那边编不过）。
 */
abstract class ScriptEngineContract {
    abstract fun engine(): ScriptEngine

    private fun ScriptRunner.reply(code: String): JsonObject = Json.parseToJsonElement(assertNotNull(eval(code, 5_000), code)).jsonObject

    private fun ScriptRunner.load(source: String) = reply("__piko_load(${jsString(source)})")

    private fun ScriptRunner.call(name: String, input: String) = reply("__piko_call(${jsString(name)}, ${jsString(input)})")

    @Test
    fun loadsAPluginAndCallsItsFunctionsWithJson() {
        val runner = engine().open()
        assertEquals(JsonPrimitive(true), runner.load("function sortPeople(people) { return people.map(function (p) { return p.id; }).reverse(); }")["ok"])
        assertEquals(JsonPrimitive(true), runner.reply("__piko_has(\"sortPeople\")")["ok"])
        assertEquals(JsonPrimitive(false), runner.reply("__piko_has(\"classify\")")["ok"])
        val out = runner.call("sortPeople", """[{"id":"a"},{"id":"b"},{"id":"c"}]""")["ok"]!!.jsonArray
        assertEquals(listOf("c", "b", "a"), out.map { it.jsonPrimitive.content })
        assertEquals(JsonPrimitive(true), runner.call("classify", "[]")["missing"])
    }

    @Test
    fun errorsComeBackAsTextInsteadOfThrowing() {
        val runner = engine().open()
        val broken = runner.load("function oops( {")
        assertTrue(broken["error"]?.jsonPrimitive?.content.orEmpty().isNotEmpty(), broken.toString())
        runner.load("function boom() { throw new Error('坏了'); } function nothing() { }")
        assertEquals("坏了", runner.call("boom", "null")["error"]?.jsonPrimitive?.content)
        assertTrue(runner.call("nothing", "null").containsKey("ok"))
    }

    @Test
    fun textSurvivesTheTripBothWays() {
        val runner = engine().open()
        runner.load("function echo(x) { return { same: x, joined: x.join('|') }; }")
        val words = listOf("中文 名字", "emoji 😀", "line sep ", "quote \" and \\ back", "日本語・カナ")
        val input = JsonArray(words.map { JsonPrimitive(it) }).toString()
        val out = runner.call("echo", input)["ok"]!!.jsonObject
        assertEquals(words, out["same"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(words.joinToString("|"), out["joined"]!!.jsonPrimitive.content)
    }

    @Test
    fun eachPluginHasItsOwnGlobals() {
        val one = engine().open()
        val two = engine().open()
        one.load("var shared = 1; function get() { return typeof other === 'undefined' ? shared : -1; }")
        two.load("var other = 2; function get() { return typeof shared === 'undefined' ? other : -1; }")
        assertEquals(1, one.call("get", "null")["ok"]!!.jsonPrimitive.content.toDouble().toInt())
        assertEquals(2, two.call("get", "null")["ok"]!!.jsonPrimitive.content.toDouble().toInt())
    }

    @Test
    fun aLargeListIsHandledQuickly() {
        val runner = engine().open()
        runner.load("function recentAdded(items) { return items.filter(function (v) { return v.size > 500; }).map(function (v) { return v.id; }); }")
        val input = JsonArray((1..8000).map { i -> JsonObject(mapOf("id" to JsonPrimitive("v$i"), "size" to JsonPrimitive(i))) }).toString()
        val out = runner.call("recentAdded", input)["ok"]!!.jsonArray
        assertEquals(7500, out.size)
        assertEquals("v501", out.first().jsonPrimitive.content)
    }
}
