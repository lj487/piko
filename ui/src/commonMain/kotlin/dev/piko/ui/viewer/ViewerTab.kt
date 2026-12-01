package dev.piko.ui.viewer

import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.PieChart
import androidx.compose.material.icons.outlined.QueuePlayNext
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapVerticalCircle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.navigation.MainTab
import dev.piko.ui.navigation.Screen
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.screens.settings.SettingsGroup
import dev.piko.ui.screens.settings.SettingsNavigationRow
import dev.piko.ui.screens.settings.SettingsSwitchRow
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.launch

/** 看片版自己的标签页。原来的壳只认这一个入口。 */
@Composable
fun ViewerTab(
    tab: MainTab,
    scrollToTop: Int,
    onOpenPerson: (Person) -> Unit,
    onPlay: (FileStat, List<FileStat>) -> Unit,
    onOpenTransfers: () -> Unit,
    onOpenPane: (Screen) -> Unit,
) {
    val data = ViewerMode.data ?: return
    when (tab) {
        MainTab.PEOPLE -> PeopleTab(data, scrollToTop, onOpenPerson)
        MainTab.RECENT -> RecentTab(data, scrollToTop, onPlay)
        MainTab.SETTINGS -> MeRows(data, onOpenTransfers, onOpenPane)
        else -> Unit
    }
}

/** “我的”里账号卡片下面的几行，换掉原来用不上的入口。 */
@Composable
private fun MeRows(data: ViewerData, onOpenTransfers: () -> Unit, onOpenPane: (Screen) -> Unit) {
    val services = LocalPikoServices.current
    val platform = LocalPikoPlatform.current
    val scope = rememberCoroutineScope()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val history by data.history.flow.collectAsStateWithLifecycle()
    val people by data.people.state.collectAsStateWithLifecycle()
    var clearing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Editing?>(null) }
    val pending by data.edits.pending.collectAsStateWithLifecycle()
    val lock = data.lock
    var locked by remember { mutableStateOf(lock?.enabled == true) }
    Column {
        SettingsGroup(null) {
            SettingsNavigationRow(
                icon = Icons.Outlined.SwapVerticalCircle,
                title = tr("下载任务", "Downloads", "ダウンロード", "다운로드", "下載任務"),
                supporting = tr("存到这台手机上的视频", "Videos saved to this phone", "この端末に保存した動画", "이 기기에 저장한 동영상", "存到這台手機上的影片"),
                onClick = onOpenTransfers,
            )
            SettingsNavigationRow(
                icon = Icons.Outlined.PieChart,
                title = tr("空间分布", "Space usage", "ストレージ内訳", "공간 분포", "空間分佈"),
                supporting = null,
                onClick = { onOpenPane(Screen.SpaceMap()) },
            )
            SettingsNavigationRow(
                icon = Icons.Outlined.Settings,
                title = tr("设置", "Settings", "設定", "설정", "設定"),
                supporting = tr("外观、字幕与下载", "Appearance, subtitles and downloads", "外観、字幕、ダウンロード", "모양, 자막 및 다운로드", "外觀、字幕與下載"),
                onClick = { onOpenPane(Screen.Settings) },
            )
        }
        SettingsGroup(tr("看片版", "Viewer", "ビューアー", "뷰어", "看片版")) {
            if (lock != null) {
                SettingsSwitchRow(
                    icon = Icons.Outlined.Lock,
                    title = tr("打开时验证", "Lock on open", "起動時にロック", "열 때 잠금", "開啟時驗證"),
                    supporting = tr("用面容、指纹或锁屏密码；离开应用时遮住画面", "Face ID, Touch ID or passcode; covers the screen when you leave", "Face ID、Touch ID、パスコード。離れると画面を隠します", "Face ID, Touch ID 또는 암호. 앱을 나가면 화면을 가립니다", "用臉部、指紋或鎖定密碼；離開應用時遮住畫面"),
                    checked = locked,
                    onCheckedChange = { wanted ->
                        lock.change(wanted) { now ->
                            locked = now
                            if (wanted && !now) {
                                services.postAppNotice(tr("手机没有设锁屏密码，打不开", "This phone has no passcode", "パスコードが設定されていません", "이 기기에 암호가 없습니다", "手機沒有設鎖定密碼，打不開"))
                            }
                        }
                    },
                )
            }
            SettingsSwitchRow(
                icon = Icons.Outlined.QueuePlayNext,
                title = tr("连续播放", "Play next automatically", "連続再生", "연속 재생", "連續播放"),
                supporting = tr("放完一个接着放列表里的下一个", "Starts the next one in the list", "リストの次を再生します", "목록의 다음을 재생합니다", "放完一個接著放清單裡的下一個"),
                checked = choices.playNext,
                onCheckedChange = { wanted -> data.settings.change { it.copy(playNext = wanted) } },
            )
            SettingsNavigationRow(
                icon = Icons.Outlined.People,
                title = tr("人物索引", "People index", "人物索引", "인물 색인", "人物索引"),
                supporting = people.problem?.label ?: people.index?.let { index ->
                    tr("${index.people.size} 人 · 点一下去网盘核对", "${index.people.size} people · tap to check the drive", "${index.people.size} 人 · タップして確認", "${index.people.size}명 · 눌러서 확인", "${index.people.size} 人 · 點一下去網盤核對")
                } ?: tr("点一下去网盘核对", "Tap to check the drive", "タップして確認", "눌러서 확인", "點一下去網盤核對"),
                onClick = {
                    scope.launch {
                        data.refreshPeople(force = true)
                        services.postAppNotice(
                            data.people.state.value.problem?.label ?: tr("人物索引已是最新", "The index is up to date", "索引は最新です", "색인이 최신입니다", "人物索引已是最新"),
                        )
                    }
                },
                trailingIcon = null,
            )
            val index = people.index
            if (index?.editable == true) {
                SettingsNavigationRow(
                    icon = Icons.Outlined.History,
                    title = tr("改动记录", "Change log", "変更履歴", "변경 기록", "改動記錄"),
                    supporting = if (pending.isEmpty()) {
                        tr("改过的名字和归类，可以撤回", "Renames and merges; can be undone", "名前と分類の変更。元に戻せます", "이름과 분류 변경. 되돌릴 수 있습니다", "改過的名字和歸類，可以撤回")
                    } else {
                        tr("${pending.size} 条等电脑读", "${pending.size} waiting for the computer", "${pending.size} 件待機中", "${pending.size}개 대기 중", "${pending.size} 條等電腦讀")
                    },
                    onClick = { editing = Editing.Log },
                    trailingIcon = null,
                )
            }
            SettingsNavigationRow(
                icon = Icons.Outlined.DeleteSweep,
                title = tr("清空观看记录", "Clear watch history", "視聴履歴を消去", "시청 기록 지우기", "清空觀看記錄"),
                supporting = tr("这台手机上有 ${history.size} 条", "${history.size} on this phone", "この端末に ${history.size} 件", "이 기기에 ${history.size}개", "這台手機上有 ${history.size} 條"),
                onClick = { clearing = true },
                trailingIcon = null,
                enabled = history.isNotEmpty(),
            )
            SettingsNavigationRow(
                icon = Icons.Outlined.BugReport,
                title = tr("导出诊断", "Export diagnostics", "診断をエクスポート", "진단 내보내기", "匯出診斷"),
                supporting = tr("只有数目和出错代码，没有片名、人名和账号", "Counts and error codes only; no titles, names or account", "件数とエラーコードのみ。題名、人名、アカウントは含みません", "개수와 오류 코드만 포함. 제목, 이름, 계정 없음", "只有數目和出錯代碼，沒有片名、人名和帳號"),
                onClick = {
                    scope.launch {
                        if (!platform.exportLog("piko-viewer-diagnostics.txt", data.report(platform.appVersion, platform.deviceSummary))) {
                            services.postAppNotice(tr("导出失败", "Export failed", "エクスポートに失敗しました", "내보내지 못했습니다", "匯出失敗"))
                        }
                    }
                },
                trailingIcon = null,
            )
        }
    }
    people.index?.let { EditPanels(data, it, editing, onChange = { next -> editing = next }) }
    if (clearing) {
        PikoDialog(
            onDismissRequest = { clearing = false },
            title = { Text(tr("清空观看记录？", "Clear watch history?", "視聴履歴を消去しますか？", "시청 기록을 지울까요?", "清空觀看記錄？")) },
            text = { Text(tr("“最近”里的记录和封面上的进度会没有，不动网盘里的视频。", "The Recent list and the progress on covers are removed. Videos stay in the drive.", "「最近」と進行状況が消えます。動画は残ります。", "'최근' 목록과 진행 표시가 사라집니다. 동영상은 그대로입니다.", "「最近」裡的記錄和封面上的進度會沒有，不動網盤裡的影片。")) },
            confirmButton = {
                PikoDialogConfirm(tr("清空", "Clear", "消去", "지우기", "清空"), onClick = {
                    data.history.clear()
                    clearing = false
                }, destructive = true)
            },
            dismissButton = { TextButton(onClick = { clearing = false }) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
        )
    }
}
