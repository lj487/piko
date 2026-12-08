package dev.piko.desktop.viewer

import dev.piko.desktop.winrt.WinRTSupport
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * 电脑闲不闲：插着电（台式机总是插着），而且前台没有全屏游戏、全屏视频或演示。
 * 看片版在后台取画面、认脸只在闲着时做，开游戏就停（用户 2026-12-03 选的）。读不到时当作不闲。
 */
internal object DesktopPower {
    private val calls by lazy {
        runCatching {
            val linker = Linker.nativeLinker()
            val kernel = SymbolLookup.libraryLookup("kernel32", Arena.global())
            val shell = SymbolLookup.libraryLookup("shell32", Arena.global())
            linker.downcallHandle(kernel.find("GetSystemPowerStatus").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS)) to
                linker.downcallHandle(shell.find("SHQueryUserNotificationState").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS))
        }.getOrNull()
    }

    fun resting(): Boolean {
        if (!WinRTSupport.isWindows) return true
        val (power, notice) = calls ?: return false
        return try {
            Arena.ofConfined().use { arena ->
                // SYSTEM_POWER_STATUS：第一个字节是交流电，0 没插、1 插着、255 不知道
                val status = arena.allocate(12)
                val plugged = (power.invokeWithArguments(status) as Int) != 0 && status.get(JAVA_BYTE, 0).toInt() != 0
                val state = arena.allocate(JAVA_INT)
                // QUNS_BUSY 2：全屏程序；QUNS_RUNNING_D3D_FULL_SCREEN 3：全屏游戏；QUNS_PRESENTATION_MODE 4：演示
                val busy = (notice.invokeWithArguments(state) as Int) == 0 && state.get(JAVA_INT, 0) in 2..4
                plugged && !busy
            }
        } catch (_: Throwable) {
            false
        }
    }
}
