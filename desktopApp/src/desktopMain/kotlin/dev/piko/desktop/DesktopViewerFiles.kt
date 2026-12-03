package dev.piko.desktop

import dev.piko.shared.viewer.ViewerFiles
import java.awt.KeyboardFocusManager

/**
 * 看片版从电脑上挑种子、磁力文字文件或插件：系统的打开对话框，可以多选。
 * 给的是原文件的路径，不拷贝，所以 [drop] 什么也不删。
 */
internal object DesktopViewerFiles : ViewerFiles {
    override suspend fun pick(): List<String> {
        val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        return AwtDialogs.chooseFiles(owner, "").filter { it.isFile }.map { it.absolutePath }
    }

    override fun drop(paths: List<String>) = Unit
}
