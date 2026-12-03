package dev.piko.ui.ios

import dev.piko.shared.viewer.ViewerFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerMode
import platform.UIKit.UIDocumentPickerViewController
import platform.darwin.NSObject
import kotlin.coroutines.resume

/** 系统的“文件”选择器。用导入模式：系统把选中的拷一份到应用的临时目录，不用管授权。 */
internal object IosViewerFiles : ViewerFiles {
    private class Delegate(val done: (List<String>) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
        override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) =
            done(didPickDocumentsAtURLs.mapNotNull { (it as? NSURL)?.path })

        override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = done(emptyList())
    }

    // 选择器不留着它的代理
    private var delegate: Delegate? = null

    override suspend fun pick(): List<String> = withContext(Dispatchers.Main) {
        val host = IosHostBridge.topViewController() ?: return@withContext emptyList()
        suspendCancellableCoroutine { next ->
            val mine = Delegate { paths ->
                delegate = null
                if (next.isActive) next.resume(paths) else drop(paths)
            }
            delegate = mine
            val picker = UIDocumentPickerViewController(documentTypes = listOf("public.data"), inMode = UIDocumentPickerMode.UIDocumentPickerModeImport)
            picker.allowsMultipleSelection = true
            picker.delegate = mine
            host.presentViewController(picker, animated = true, completion = null)
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    override fun drop(paths: List<String>) {
        val temporary = NSTemporaryDirectory().trimEnd('/')
        for (path in paths) if ("/tmp/" in path || path.startsWith(temporary)) NSFileManager.defaultManager.removeItemAtPath(path, error = null)
    }
}
