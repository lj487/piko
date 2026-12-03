package dev.piko.shared.viewer.plugins

import platform.JavaScriptCore.JSContext

/**
 * iPhone 自带的 JavaScriptCore：每个插件一个 JSContext。没有 JIT 时照样能跑（解释执行），不加载任何原生代码。
 * 出错都由 [SCRIPT_PRELUDE] 里的函数接住、包成 JSON 回来；这里只拿回字符串。
 * 跑不完的脚本停不下来，时限在 Plugins.kt 里按超时处理，这个插件就不再用了。
 */
object JscScriptEngine : ScriptEngine {
    override fun open(): ScriptRunner {
        val context = JSContext()
        context.evaluateScript(SCRIPT_PRELUDE)
        return ScriptRunner { code -> context.evaluateScript(code)?.toObject() as? String }
    }
}
