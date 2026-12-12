package dev.piko.ui.navigation

import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.ViewerMode

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Navigation destinations modeling application screens.
 *
 * Implements [NavKey] to support Navigation 3 back stack persistence
 * across configuration changes and process death.
 *
 * Documentation References:
 * - Android Navigation 3: android-docs-mirror/pages/guide/navigation/navigation-3/basics.md
 * - Android Navigation 3 State: android-docs-mirror/pages/guide/navigation/navigation-3/save-state.md
 *   "Every key in the back stack must implement the NavKey interface and be marked @Serializable."
 */
sealed interface Screen : NavKey {
    /** 返回栈的栈底：导航栏与三个根页面。其余页面压在它上面，连同导航栏一起盖住。 */
    @Serializable
    data object Home : Screen

    @Serializable
    data object Settings : Screen

    /** 设置的下一级，压在设置上面。 */
    @Serializable
    data object WebDav : Screen

    @Serializable
    data object PlayerCustomization : Screen

    @Serializable
    data object DriveAppearanceCustomization : Screen

    @Serializable
    data object MyShares : Screen

    @Serializable
    data class SpaceMap(
        val rootFolderId: String = "",
        val rootFolderName: String = "",
    ) : Screen

    @Serializable
    data object OperationHistory : Screen

    @Serializable
    data class Library(val libraryId: String) : Screen

    /** 看片版：查重。 */
    @Serializable
    data object Duplicates : Screen

    /** 看片版：一个人的视频。 */
    @Serializable
    data class Person(val personId: String, val personName: String) : Screen

    @Serializable
    data class VideoPlayer(
        val fileId: String,
        val fileName: String,
        val localPath: String? = null,
        /** 从这里开播，不查续播记录。 */
        val startMillis: Long? = null,
    ) : Screen

    @Serializable
    data class DocumentReader(
        val fileId: String,
        val fileName: String,
        val parentFolderId: String? = null,
        val localPath: String? = null,
        val sizeBytes: Long = 0L,
    ) : Screen

    @Serializable
    data class HtmlViewer(
        val fileId: String,
        val fileName: String,
        val parentFolderId: String? = null,
        val localPath: String? = null,
    ) : Screen
}

enum class MainTab(private val titleText: () -> String) {
    /** 统一布局和经典布局的入口顺序见 [shown]。 */
    PEOPLE({ tr("人物", "People", "人物", "인물", "人物") }),
    RECENT({ tr("最近", "Recent", "最近", "최근", "最近") }),
    FILES({ tr("文件", "Files", "ファイル", "파일", "檔案") }),
    TRANSFERS({ tr("任务", "Tasks", "タスク", "작업", "任務") }),
    LIBRARY({ tr("片库", "Library", "ライブラリ", "", "片庫") }),
    SETTINGS({ tr("我的", "Me", "マイページ", "내 정보", "我的") }),
;

    val title: String get() = if (this == RECENT && unified)
        tr("首页", "Home", "ホーム", "", "首頁") else titleText()


    val inBar: MainTab get() = when {
        unified && this == FILES -> LIBRARY
        ViewerMode.active && !unified && this == TRANSFERS -> SETTINGS
        else -> this
    }

    companion object {
        val unified: Boolean get() = ViewerMode.active && ViewerMode.data?.settings?.unifiedUi != false
        val shown: List<MainTab> get() = when {
            unified -> listOf(RECENT, PEOPLE, LIBRARY, TRANSFERS, SETTINGS)
            ViewerMode.active -> listOf(PEOPLE, RECENT, FILES, SETTINGS)
            else -> listOf(FILES, TRANSFERS, SETTINGS)
        }
        val home: MainTab get() = if (unified) RECENT else if (ViewerMode.active) PEOPLE else FILES
    }
}
