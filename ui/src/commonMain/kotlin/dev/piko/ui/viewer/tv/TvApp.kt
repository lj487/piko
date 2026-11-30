package dev.piko.ui.viewer.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key as byKey
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.PikoLocale
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.forViewer
import dev.piko.ui.LocalAppLanguage
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.PikoServices
import dev.piko.ui.components.FullScreenLoading
import dev.piko.ui.components.LocalPointerSource
import dev.piko.ui.components.PointerSource
import dev.piko.ui.navigation.Screen
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.screens.drive.LocalDriveAppearancePrefs
import dev.piko.ui.theme.Appearance
import dev.piko.ui.theme.PikoTheme
import io.github.nihildigit.pikpak.FileStat

/** 画二维码要的：边长和每一格黑不黑。 */
class TvQr(val size: Int, val dark: (x: Int, y: Int) -> Boolean)

internal fun tv(zh: String, en: String): String = dev.piko.shared.i18n.tr(zh, en, en, en, zh)

/** 电视上从人物、文件夹往里走的一层。 */
internal sealed interface TvPage {
    data class Person(val id: String, val name: String) : TvPage

    data class Folder(val id: String, val name: String) : TvPage
}

internal enum class TvTab(private val zh: String, private val en: String) {
    PEOPLE("人物", "People"),
    RECENT("最近", "Recent"),
    FILES("文件", "Files"),
    ME("我的", "Me"),
    ;

    val title: String get() = tv(zh, en)
}

/**
 * 看片版的电视界面，全部用遥控器：打开就是人物海报，左边一列切四页。
 * 这里没有任何改网盘的入口，连“移到待删除”也没有。
 */
@Composable
fun TvApp(
    services: PikoServices,
    platform: PikoPlatform,
    appearance: Appearance,
    qr: (String) -> TvQr?,
    player: @Composable (Screen.VideoPlayer, onClose: () -> Unit) -> Unit,
) {
    check(ViewerMode.active) { "看片版没有装闸门" }
    val language by services.preferences.appLanguageFlow.collectAsStateWithLifecycle(initialValue = PikoLocale.preference)
    PikoLocale.apply(language)
    val effective by PikoLocale.effectiveLanguageState
    val drive by services.preferences.driveAppearancePrefsFlow.collectAsStateWithLifecycle(
        initialValue = services.preferences.currentSnapshot.driveAppearance,
    )
    val pointer = remember { PointerSource(initialTouchLike = false) }
    platform.ProvideLocalizedEnvironment(effective) {
        CompositionLocalProvider(
            LocalAppLanguage provides effective,
            LocalPikoServices provides services,
            LocalPikoPlatform provides platform,
            LocalPointerSource provides pointer,
            LocalDriveAppearancePrefs provides drive.forViewer(),
        ) {
            PikoTheme(appearance = appearance) {
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).tvArrows()) {
                        val client by services.clientManager.currentClient.collectAsStateWithLifecycle()
                        val starting by services.clientManager.isInitializing.collectAsStateWithLifecycle()
                        val account = client?.account
                        when {
                            starting -> FullScreenLoading()
                            account == null -> TvLogin(qr)
                            else -> byKey(account) { TvHome(player) }
                        }
                    }
                }
            }
        }
    }
}

/** 方向键移动焦点；谁也没用掉的才到这里。 */
@Composable
private fun Modifier.tvArrows(): Modifier {
    val focus = LocalFocusManager.current
    return onKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
        when (event.key) {
            Key.DirectionLeft -> focus.moveFocus(FocusDirection.Left)
            Key.DirectionRight -> focus.moveFocus(FocusDirection.Right)
            Key.DirectionUp -> focus.moveFocus(FocusDirection.Up)
            Key.DirectionDown -> focus.moveFocus(FocusDirection.Down)
            else -> false
        }
    }
}

/** 每一页上次停在哪一张，回来时还停在那。 */
internal class TvFocusMemory {
    private val keys = mutableStateMapOf<String, String>()

    operator fun get(page: String): String? = keys[page]

    operator fun set(page: String, key: String) {
        keys[page] = key
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvHome(player: @Composable (Screen.VideoPlayer, onClose: () -> Unit) -> Unit) {
    val data = ViewerMode.data ?: return
    var tab by remember { mutableStateOf(TvTab.PEOPLE) }
    val pages = remember { mutableStateListOf<TvPage>() }
    var playing by remember { mutableStateOf<Screen.VideoPlayer?>(null) }
    // 刚打开、或从里面一层、从播放器回来时，焦点直接落在海报上；在左边一列换页时留在左边
    var focusContent by remember { mutableStateOf(true) }
    val memory = remember { TvFocusMemory() }
    val states = rememberSaveableStateHolder()
    val play: (FileStat, List<FileStat>) -> Unit = { file, queue ->
        data.queue = queue
        focusContent = true
        playing = Screen.VideoPlayer(file.id, file.name)
    }
    playing?.let { now ->
        player(now) { playing = null }
        return
    }
    val open: (TvPage) -> Unit = {
        focusContent = true
        pages += it
    }
    BackHandler(enabled = pages.isNotEmpty() || tab != TvTab.PEOPLE) {
        focusContent = true
        if (pages.isNotEmpty()) pages.removeAt(pages.lastIndex) else tab = TvTab.PEOPLE
    }
    when (val page = pages.lastOrNull()) {
        is TvPage.Person -> states.SaveableStateProvider("person-${page.id}") { TvPerson(data, page, memory, play) }
        is TvPage.Folder -> states.SaveableStateProvider("folder-${page.id}") {
            Column(Modifier.fillMaxSize().padding(horizontal = 48.dp)) { TvFolder(page.id, page.name, memory, focus = true, open, play) }
        }
        null -> Row(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxHeight().width(168.dp).padding(start = 32.dp, top = 40.dp, end = 12.dp)) {
                Text("Piko", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(24.dp))
                TvTab.entries.forEach { each ->
                    TvAction(each.title, Modifier.fillMaxWidth(), selected = each == tab) {
                        focusContent = false
                        tab = each
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
            Box(Modifier.weight(1f).fillMaxHeight().padding(end = 32.dp)) {
                states.SaveableStateProvider(tab.name) {
                    when (tab) {
                        TvTab.PEOPLE -> TvPeople(data, memory, focusContent, open)
                        TvTab.RECENT -> TvRecent(data, memory, focusContent, play)
                        TvTab.FILES -> TvFolder("", TvTab.FILES.title, memory, focusContent, open, play)
                        TvTab.ME -> TvMe(data)
                    }
                }
            }
        }
    }
}
