@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.shared.viewer.plugins

import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.alloc
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value
import platform.JavaScriptCore.*
import platform.posix.RTLD_LAZY
import platform.posix.dlopen
import platform.posix.dlsym

/** 每个插件用独立的 JavaScriptCore 上下文，执行上限由引擎自己执行。 */
object JscScriptEngine : ScriptEngine {
    override fun open(): ScriptRunner {
        val limits = timeLimits ?: throw ScriptError("系统没有提供 JavaScript 执行时限")
        val context = JSContext()
        val group = checkNotNull(JSContextGetGroup(context.JSGlobalContextRef()))
        return ScriptRunner { code, limitMillis ->
            memScoped {
                val expired = alloc<BooleanVar>()
                expired.value = false
                limits.set(group, limitMillis / 1000.0, terminate, expired.ptr)
                try {
                    val result = context.evaluateScript(code)
                    if (expired.value) throw ScriptTimeout()
                    result?.takeIf { it.isString }?.toObject() as? String
                } finally {
                    limits.clear(group)
                }
            }
        }.also { it.eval(SCRIPT_PRELUDE, 5_000) }
    }

    private val terminate = staticCFunction { _: COpaquePointer?, flag: COpaquePointer? ->
        flag?.reinterpret<BooleanVar>()?.pointed?.value = true
        true
    }

    // JavaScriptCore 的 watchdog 是 SPI。系统缺少任一符号时不执行脚本。
    private val timeLimits: TimeLimits? by lazy {
        val library = dlopen("/System/Library/Frameworks/JavaScriptCore.framework/JavaScriptCore", RTLD_LAZY)
            ?: return@lazy null
        val set = dlsym(library, "JSContextGroupSetExecutionTimeLimit") ?: return@lazy null
        val clear = dlsym(library, "JSContextGroupClearExecutionTimeLimit") ?: return@lazy null
        TimeLimits(set.reinterpret(), clear.reinterpret())
    }

    private class TimeLimits(
        val set: CPointer<CFunction<(COpaquePointer, Double, TerminateCallback, COpaquePointer) -> Unit>>,
        val clear: CPointer<CFunction<(COpaquePointer) -> Unit>>,
    )
}

private typealias TerminateCallback = CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Boolean>>
