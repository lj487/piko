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
        val factory = Limited(limitMillis)
        val scope = factory.call { cx -> cx.initStandardObjects().also { cx.evaluateString(it, SCRIPT_PRELUDE, "prelude", 1, null) } } as Scriptable
        return ScriptRunner { code ->
            factory.call { cx ->
                (cx as Counted).deadline = System.currentTimeMillis() + limitMillis
                val result = cx.evaluateString(scope, code, "plugin", 1, null)
                if (result is CharSequence) result.toString() else null
            } as String?
        }
    }

    private class Counted(factory: ContextFactory) : Context(factory) {
        var deadline = Long.MAX_VALUE
    }

    private class Limited(private val limitMillis: Long) : ContextFactory() {
        override fun makeContext(): Context = Counted(this).apply {
            languageVersion = Context.VERSION_ES6
            @Suppress("DEPRECATION")
            optimizationLevel = -1
            instructionObserverThreshold = 10_000
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            if (System.currentTimeMillis() > (cx as Counted).deadline) throw Error("script ran longer than $limitMillis ms")
        }
    }
}
