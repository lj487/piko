package dev.piko.shared.viewer.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 同一套写法在 iPhone 的 JavaScriptCore 上跑一遍（iOS Native validation 里的模拟器测试）。 */
class JscScriptEngineTest : ScriptEngineContract() {
    override fun engine(): ScriptEngine = JscScriptEngine

    @Test
    fun stopsAnOverBudgetEvaluation() {
        val runner = engine().open()
        assertFailsWith<ScriptTimeout> {
            runner.eval("var end = Date.now() + 2500; while (Date.now() < end) {} 'finished'", 100)
        }
        assertEquals("ok", engine().open().eval("'ok'", 5_000))
    }
}
