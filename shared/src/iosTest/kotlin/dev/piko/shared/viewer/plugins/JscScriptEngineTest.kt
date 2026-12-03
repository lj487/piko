package dev.piko.shared.viewer.plugins

/** 同一套写法在 iPhone 的 JavaScriptCore 上跑一遍（iOS Native validation 里的模拟器测试）。 */
class JscScriptEngineTest : ScriptEngineContract() {
    override fun engine(): ScriptEngine = JscScriptEngine
}
