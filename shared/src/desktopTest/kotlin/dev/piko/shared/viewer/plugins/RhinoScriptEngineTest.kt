package dev.piko.shared.viewer.plugins

class RhinoScriptEngineTest : ScriptEngineContract() {
    override fun engine(): ScriptEngine = RhinoScriptEngine(limitMillis = 5_000)
}
