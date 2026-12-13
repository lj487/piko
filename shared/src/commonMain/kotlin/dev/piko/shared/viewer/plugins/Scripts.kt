package dev.piko.shared.viewer.plugins

import kotlinx.serialization.json.JsonPrimitive

/*
 * 跑插件脚本的引擎（用户 2026-12-03 要能加载插件、不编译）。iPhone 上是系统自带的 JavaScriptCore，电脑上测试用 Rhino。
 * 平台那边只要能“在一个独立的环境里执行一段 JavaScript、拿回字符串”；载入、调用、出错都在这里用同一套写法，
 * 两边行为一样。进出都是 JSON 字符串，不在两边之间传对象。
 */

/** 给每个插件开一个独立的环境。 */
fun interface ScriptEngine {
    fun open(): ScriptRunner
}

/** 一个独立的 JavaScript 环境。同一时间只有一个调用（见 Plugins.kt）。 */
fun interface ScriptRunner {
    /** 执行 [code]，超出 [limitMillis] 由引擎终止并抛出 [ScriptTimeout]。非字符串结果为 null。 */
    fun eval(code: String, limitMillis: Long): String?
}

class ScriptError(message: String) : Exception(message)
class ScriptTimeout : Exception()

/** 每个环境先放进去的：载入插件、问有没有某个函数、调用并把结果或错误包成 JSON。插件只用写普通的全局函数。 */
internal const val SCRIPT_PRELUDE = """
var __piko_global = this;
function __piko_error(e) {
  if (e && e.message) return String(e.message);
  return String(e);
}
function __piko_load(source) {
  try { (0, eval)(source); return JSON.stringify({ ok: true }); }
  catch (e) { return JSON.stringify({ error: __piko_error(e) }); }
}
function __piko_has(name) {
  return JSON.stringify({ ok: typeof __piko_global[name] === 'function' });
}
function __piko_call(name, input) {
  try {
    var f = __piko_global[name];
    if (typeof f !== 'function') return JSON.stringify({ missing: true });
    var out = f(JSON.parse(input));
    return JSON.stringify({ ok: (out === undefined) ? null : out });
  } catch (e) {
    return JSON.stringify({ error: __piko_error(e) });
  }
}
"""

/** 放进 JavaScript 源码里的字符串字面量。U+2028、U+2029 老的引擎不认，也转掉。 */
internal fun jsString(text: String): String = JsonPrimitive(text).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
