package dev.piko.shared.viewer.plugins

import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Scriptable

/**
 * 电脑上测试插件用的 Rhino（看片版只在 iPhone 上跑插件，那边是 JavaScriptCore，见 JscScriptEngine）。
 * 解释执行，数着指令看时间：一次执行超过 [limitMillis] 就停下，免得测试里死循环的脚本一直占着 CPU。
 */
class RhinoScriptEngine(private val limitMillis: Long = 60_000) : ScriptEngine {
    override fun open(): ScriptRunner {
        val factory = Limited()
        val scope = factory.call { cx -> cx.initStandardObjects().also { cx.evaluateString(it, SCRIPT_PRELUDE, "prelude", 1, null) } } as Scriptable
        return ScriptRunner { code, budget ->
            try {
                factory.call { cx ->
                    (cx as Counted).deadline = System.nanoTime() + minOf(budget, limitMillis) * 1_000_000
                    val result = cx.evaluateString(scope, code, "plugin", 1, null)
                    if (result is CharSequence) result.toString() else null
                }
            } catch (_: BudgetExceeded) {
                throw ScriptTimeout()
            }
        }
    }

    // Rhino 只有收到 JVM Error 才会直接退出，不执行脚本自己的 finally。
    private class BudgetExceeded : Error()

    private class Counted(factory: ContextFactory) : Context(factory) {
        var deadline: Long? = null
    }

    private class Limited : ContextFactory() {
        override fun makeContext(): Context = Counted(this).apply {
            languageVersion = Context.VERSION_ES6
            @Suppress("DEPRECATION")
            optimizationLevel = -1
            instructionObserverThreshold = 10_000
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val deadline = (cx as Counted).deadline ?: return
            if (System.nanoTime() - deadline >= 0) throw BudgetExceeded()
        }
    }
}
