package dev.piko.ui.viewer

import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material.icons.outlined.PlayCircleOutline
import dev.piko.shared.viewer.PluginPlan
import dev.piko.shared.viewer.plugins.PluginKind
import kotlinx.datetime.toLocalDateTime
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.HighQuality
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.PieChart
import androidx.compose.material.icons.outlined.QueuePlayNext
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.SwapVerticalCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.FaceWork
import dev.piko.shared.viewer.LIBRARY_SCAN_HOURS
import dev.piko.shared.viewer.LibraryScanPhase
import dev.piko.shared.viewer.LibraryScanStage
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.PersonConflictMember
import dev.piko.shared.viewer.QUALITIES
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWork
import dev.piko.shared.viewer.ViewerWrites
import dev.piko.shared.viewer.imports.JobState
import dev.piko.shared.viewer.player.OwnPlayer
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
    onSelectTab: (MainTab) -> Unit,
    onPlay: (FileStat, List<FileStat>) -> Unit,
    onOpenTransfers: () -> Unit,
    onOpenPane: (Screen) -> Unit,
) {
    val data = ViewerMode.data ?: return
    ResumeViewer(data)
    when (tab) {
        MainTab.PEOPLE -> PeopleTab(data, scrollToTop, onOpenPerson, onPlay)
        MainTab.LIBRARY -> PeopleTab(data, scrollToTop, onOpenPerson, onPlay, library = true, openFiles = { onSelectTab(MainTab.FILES) })
        MainTab.RECENT -> RecentTab(data, scrollToTop, onPlay, onOpenPerson, onSelectTab)
        MainTab.TRANSFERS -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            data.work?.let { WorkRows(data, it, onOpenPane, "tasks") } ?: ComputerTasksRow(data)
        }
        MainTab.SETTINGS -> if (MainTab.unified) ManagementHome(data, onOpenTransfers, onOpenPane)
            else MeRows(data, onOpenTransfers, onOpenPane)
        else -> Unit
    }
}

private fun accessDelayLabel(seconds: Int): String = when (seconds) {
    0 -> "每次从后台返回"
    15 -> "离开 15 秒"
    60 -> "离开 1 分钟"
    300 -> "离开 5 分钟"
    else -> "离开 15 秒"
}

/** “我的”里账号卡片下面的几行，换掉原来用不上的入口。 */
@Composable
internal fun MeRows(data: ViewerData, onOpenTransfers: () -> Unit, onOpenPane: (Screen) -> Unit, page: String = "classic", ios: Boolean = false) {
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
    var lockDelay by remember { mutableStateOf(lock?.delaySeconds ?: 15) }
    var lockDelayOpen by remember { mutableStateOf(false) }
    var changingLock by remember { mutableStateOf(false) }
    val lockLifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lockLifecycle, lock) {
        lockLifecycle.currentStateFlow.collect {
            if (it == Lifecycle.State.RESUMED) {
                locked = lock?.enabled == true
                lockDelay = lock?.delaySeconds ?: 15
            }
        }
    }
    var playbackOpen by rememberSaveable { mutableStateOf(false) }
    var advancedOpen by rememberSaveable { mutableStateOf(false) }
    val classic = page == "classic"
    Column {
        if (classic) {
            LayoutSwitch(data)
            SettingsGroup(tr("常用", "Essentials", "よく使う機能", "자주 쓰는 기능", "常用")) {
                SettingsNavigationRow(
                    icon = Icons.Outlined.SwapVerticalCircle,
                    title = tr("下载", "Downloads", "ダウンロード", "다운로드", "下載"),
                    supporting = tr("存到这台手机上的视频", "Videos saved to this phone", "この端末に保存した動画", "이 기기에 저장한 동영상", "存到這台手機上的影片"),
                    onClick = onOpenTransfers,
                )
                SettingsNavigationRow(
                    icon = Icons.Outlined.PieChart,
                    title = tr("存储空间", "Storage", "ストレージ", "저장 공간", "儲存空間"),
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
            data.work?.let { WorkRows(data, it, onOpenPane) }
            if (data.work == null) {
                SettingsGroup(tr("自动处理", "Automatic processing", "自動処理", "자동 처리", "自動處理")) {
                    ComputerTasksRow(data)
                }
            }
        }
        if (classic || page == "privacy" || page == "player") {
            SettingsGroup(if (ios) null else tr("偏好与隐私", "Preferences & privacy", "設定とプライバシー", "환경설정 및 개인정보", "偏好與隱私")) {
                if (classic || page == "privacy") {
                    val prefs = services.preferences
                    val concealed by prefs.spoilerBlurFlow.collectAsStateWithLifecycle(
                        initialValue = prefs.currentSnapshot.spoilerBlurEnabled,
                    )
                    SettingsSwitchRow(
                        icon = Icons.Outlined.VisibilityOff,
                        title = "隐藏封面",
                        supporting = "首页、片库和人物海报不显示图片，网盘沿用防剧透设置",
                        checked = concealed,
                        onCheckedChange = { value -> scope.launch { prefs.setSpoilerBlurEnabled(value) } },
                    )
                    if (lock != null) {
                        SettingsSwitchRow(
                            icon = Icons.Outlined.Lock,
                            title = "应用查看权限",
                            supporting = "Face ID、Touch ID 或设备密码验证；离开前台自动遮挡应用内容",
                            checked = locked,
                            onCheckedChange = { wanted ->
                                if (!changingLock) {
                                    changingLock = true
                                    lock.change(wanted) { now ->
                                        locked = now
                                        changingLock = false
                                        if (wanted != now) services.postAppNotice("未完成身份验证，原设置保留")
                                    }
                                }
                            },
                        )
                        if (locked && lock.supportsAccessOptions) {
                            SettingsNavigationRow(icon = Icons.Outlined.History, title = "重新验证时间",
                                supporting = accessDelayLabel(lockDelay),
                                onClick = { if (!changingLock) lockDelayOpen = true }, trailingIcon = null)
                            SettingsNavigationRow(icon = Icons.Outlined.Lock, title = "立即锁定应用",
                                supporting = "再次查看时需要身份验证",
                                onClick = { if (!changingLock) lock.lockNow() }, trailingIcon = null)
                        }
                        if (lockDelayOpen) PikoDialog(
                            onDismissRequest = { lockDelayOpen = false },
                            title = { Text("离开应用多久后需要验证？") },
                            text = {
                                Column {
                                    listOf(0, 15, 60, 300).forEach { seconds ->
                                        TextButton(enabled = !changingLock, onClick = {
                                            lockDelayOpen = false
                                            changingLock = true
                                            lock.changeDelay(seconds) { actual ->
                                                lockDelay = actual
                                                changingLock = false
                                                if (actual != seconds) services.postAppNotice("未完成身份验证，原时间保留")
                                            }
                                        }) { Text(accessDelayLabel(seconds) + if (seconds == lockDelay) " ✓" else "") }
                                    }
                                    Text("始终遮挡后台预览；该设置只影响返回前台时是否需要验证，不改变网盘操作权限。")
                                }
                            },
                            confirmButton = { TextButton(onClick = { lockDelayOpen = false }) { Text("关闭") } },
                        )
                    }
                    if (!ios) TaskNoticeRow(data)
                    if (!classic) WritesRow(choices.writes) { wanted -> data.settings.change { it.copy(writes = wanted, subtitles = if (wanted == ViewerWrites.ALL) it.subtitles else it.subtitles.copy(autoSave = false)) } }
                    if (ios) SettingsNavigationRow(
                        icon = Icons.Outlined.DeleteSweep,
                        title = tr("清空本机观看记录", "Clear watch history", "視聴履歴を消去", "시청 기록 지우기", "清空觀看記錄"),
                        supporting = tr("本机有 ${history.size} 条", "${history.size} on this device", "この端末に ${history.size} 件", "이 기기에 ${history.size}개", "本機有 ${history.size} 條"),
                        onClick = { clearing = true },
                        trailingIcon = null,
                        enabled = history.isNotEmpty(),
                    )
                }
                if (classic) ExpandableMeRow(
                    Icons.Outlined.SmartDisplay,
                    tr("播放设置", "Playback", "再生設定", "재생 설정", "播放設定"),
                    tr("清晰度、连续播放、播放器", "Quality, autoplay, player", "画質、連続再生、プレーヤー", "화질, 연속 재생, 플레이어", "清晰度、連續播放、播放器"),
                    playbackOpen,
                ) { playbackOpen = !playbackOpen }
                if (playbackOpen || page == "player") {
                    SettingsSwitchRow(
                        icon = Icons.Outlined.QueuePlayNext,
                        title = tr("连续播放", "Play next automatically", "連続再生", "연속 재생", "連續播放"),
                        supporting = if (platform.windowsInput) "播完后自动播放列表中的下一项" else tr("播完自动播放列表里的下一项，画中画中暂停自动换集", "Plays the next item automatically except in Picture in Picture", "次の項目を自動で再生します。ピクチャ・イン・ピクチャでは自動で切り替わりません", "목록의 다음 항목을 자동 재생합니다. 화면 속 화면에서는 자동으로 전환되지 않습니다", "播完自動播放清單裡的下一項，子母畫面中暫停自動切換"),
                        checked = choices.playNext,
                        onCheckedChange = { wanted -> data.settings.change { it.copy(playNext = wanted) } },
                    )
                    if (ios && !platform.windowsInput) {
                        LoadingModeRow(data, choices)
                    } else if (!platform.windowsInput) {
                        if (OwnPlayer.guard != null) SettingsSwitchRow(
                            icon = Icons.Outlined.Bolt,
                            title = tr("下载引擎高速播放", "High-speed streaming", "高速ストリーミング", "", "下載引擎高速播放"),
                            supporting = tr("下次播放时优先使用下载引擎预读，替代省电直放。可能增加流量消耗",
                                "Use the download engine for read-ahead instead of direct playback on the next video. May use more data.",
                                "次の再生からダウンロード機能で先読みします。通信量が増える場合があります", "",
                                "下次播放時優先使用下載引擎預讀，取代省電直放。可能增加流量消耗"),
                            checked = choices.fastPlayback,
                            onCheckedChange = { wanted -> data.settings.change { it.copy(fastPlayback = wanted) } },
                        )
                        if (!choices.fastPlayback || OwnPlayer.guard == null) SettingsSwitchRow(
                            icon = Icons.Outlined.BatterySaver,
                            title = tr("省电播放", "Low-power playback", "省電力再生", "저전력 재생", "省電播放"),
                            supporting = tr("系统直放支持的网盘视频，卡住时改由应用加载。指定默认清晰度时，先查询符合该设置的转码", "Streams supported videos directly, with an app fallback if playback stalls. A default quality setting gives matching transcodes priority", "対応する動画を直接再生し、停止時はアプリ経由に切り替えます。既定の画質を指定すると、条件に合う変換済み動画を優先します", "지원되는 영상을 바로 재생하고 재생이 멈추면 앱을 통해 불러옵니다. 기본 화질을 지정하면 조건에 맞는 변환 영상을 우선합니다", "系統直接播放支援的網盤影片，卡住時改由應用程式載入。指定預設畫質時，先查詢符合設定的轉檔"),
                            checked = choices.directPlay,
                            onCheckedChange = { wanted -> data.settings.change { it.copy(directPlay = wanted) } },
                        )
                    }
                    QualityRow(choices.quality) { wanted -> data.settings.change { it.copy(quality = wanted) } }
                    OwnPlayer.guard?.let { guard ->
                        val broken by guard.broken.collectAsStateWithLifecycle()
                        SettingsSwitchRow(
                            icon = Icons.Outlined.SmartDisplay,
                            title = tr("内置播放器", "Built-in player", "内蔵プレーヤー", "내장 플레이어", "內建播放器"),
                            supporting = if (broken != null && choices.ownPlayer) {
                                tr("上次播放时应用异常退出，已改回系统播放器。打开就再试", "The app quit while playing, so the system player is used. Turn on to try again", "再生中に終了したためシステムプレーヤーに戻しました。オンで再試行", "재생 중 종료되어 시스템 플레이어로 돌아갔습니다. 켜면 다시 시도합니다", "上次播放時應用異常結束，已改回系統播放器。打開就再試")
                            } else {
                                tr("有旋转、锁定、倍速、字幕和手势；关掉用系统播放器，放不了或出错也会自动换", "Rotate, lock, speed, subtitles and gestures. Off uses the system player, also used when something fails", "回転、ロック、速度、字幕、ジェスチャー。オフまたは失敗時はシステムプレーヤー", "회전, 잠금, 배속, 자막, 제스처. 끄거나 실패하면 시스템 플레이어", "有旋轉、鎖定、倍速、字幕和手勢；關掉用系統播放器，放不了或出錯也會自動換")
                            },
                            checked = choices.ownPlayer && broken == null,
                            onCheckedChange = { wanted ->
                                if (wanted) guard.forgive()
                                data.settings.change { it.copy(ownPlayer = wanted) }
                            },
                        )
                        val record = broken
                        if (record != null && choices.ownPlayer) {
                            SettingsNavigationRow(
                                icon = Icons.Outlined.BugReport,
                                title = tr("播放器记录", "Player record", "プレーヤー記録", "플레이어 기록", "播放器記錄"),
                                supporting = record,
                                onClick = { services.postAppNotice(record) },
                            )
                        }
                    }
                }
            }
        }
        if (classic || page == "sync" || page == "about") {
            SettingsGroup(if (ios) null else tr("更多", "More", "その他", "더 보기", "更多")) {
                if (classic || page == "sync") {
                    if (data.work == null) {
                        SettingsNavigationRow(
                            icon = Icons.Outlined.People,
                            title = tr("人物索引", "People index", "人物索引", "인물 색인", "人物索引"),
                            supporting = people.problem?.label ?: people.index?.let { index ->
                                tr("${index.people.size} 人，点击刷新", "${index.people.size} people, tap to refresh", "${index.people.size} 人、タップして更新", "${index.people.size}명, 눌러서 새로고침", "${index.people.size} 人，點擊重新整理")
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
                    }
                    val index = people.index
                    if (index?.editable == true) {
                        SettingsNavigationRow(
                            icon = Icons.Outlined.History,
                            title = if (ios) "片库修改记录" else tr("修改记录", "Change history", "変更履歴", "변경 기록", "修改記錄"),
                            supporting = if (pending.isEmpty()) {
                                tr("改过的名字和归类，可以撤回", "Renames and merges; can be undone", "名前と分類の変更。元に戻せます", "이름과 분류 변경. 되돌릴 수 있습니다", "改過的名字和歸類，可以撤回")
                            } else {
                                tr("${pending.size} 条等电脑读", "${pending.size} waiting for the computer", "${pending.size} 件待機中", "${pending.size}개 대기 중", "${pending.size} 條等電腦讀")
                            },
                            onClick = { editing = Editing.Log },
                            trailingIcon = null,
                        )
                    }
                }
                if (classic) ExpandableMeRow(
                    Icons.Outlined.Settings,
                    tr("高级设置", "Advanced settings", "詳細設定", "고급 설정", "進階設定"),
                    tr("网盘权限、后台运行、历史和诊断", "Drive permissions, background work, history, diagnostics", "ドライブ権限、バックグラウンド、履歴、診断", "드라이브 권한, 백그라운드, 기록, 진단", "網盤權限、後台執行、歷史和診斷"),
                    advancedOpen,
                ) { advancedOpen = !advancedOpen }
                if (advancedOpen || page == "about") {
                    if (classic) WritesRow(choices.writes) { wanted -> data.settings.change { it.copy(writes = wanted, subtitles = if (wanted == ViewerWrites.ALL) it.subtitles else it.subtitles.copy(autoSave = false)) } }
                    if (!ios) SettingsNavigationRow(
                        icon = Icons.Outlined.DeleteSweep,
                        title = tr("清空观看记录", "Clear watch history", "視聴履歴を消去", "시청 기록 지우기", "清空觀看記錄"),
                        supporting = tr("本机有 ${history.size} 条", "${history.size} on this device", "この端末に ${history.size} 件", "이 기기에 ${history.size}개", "本機有 ${history.size} 條"),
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

/** Keep rarely used controls on the same page, behind a clear expand/collapse affordance. */
@Composable
private fun ExpandableMeRow(icon: ImageVector, title: String, summary: String, expanded: Boolean, onClick: () -> Unit) {
    val action = if (expanded) tr("收起", "Collapse", "閉じる", "접기", "收起")
        else tr("展开", "Expand", "展開", "펼치기", "展開")
    SettingsNavigationRow(
        icon = icon, title = title, supporting = "$summary ($action)", onClick = onClick,
        trailingIcon = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
    )
}

internal fun qualityLabel(height: Int): String =
    if (height == 0) tr("原画", "Original", "オリジナル", "원본", "原畫") else tr("不超过 ${height}P", "Up to ${height}P", "${height}P まで", "${height}P 이하", "不超過 ${height}P")

@Composable
private fun QualityRow(quality: Int, onChange: (Int) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    SettingsNavigationRow(
        icon = Icons.Outlined.HighQuality,
        title = tr("默认清晰度", "Default quality", "既定の画質", "기본 화질", "預設清晰度"),
        supporting = qualityLabel(quality) + tr("；放的时候还可以换", ". You can change it while watching", "。再生中も変更できます", ". 재생 중에도 바꿀 수 있습니다", "；放的時候還可以換"),
        onClick = { choosing = true },
        trailingIcon = null,
    )
    if (choosing) {
        PikoDialog(
            onDismissRequest = { choosing = false },
            title = { Text(tr("默认清晰度", "Default quality", "既定の画質", "기본 화질", "預設清晰度")) },
            text = {
                Column {
                    QUALITIES.forEach { each ->
                        TextButton(
                            onClick = {
                                onChange(each)
                                choosing = false
                            },
                        ) { Text(qualityLabel(each) + if (each == quality) " ✓" else "") }
                    }
                    Text(tr("低清晰度用网盘转好的，没有就放原画", "Lower ones use the drive’s transcodes, else the original", "低画質は変換版、なければオリジナル", "낮은 화질은 변환본, 없으면 원본", "低清晰度用網盤轉好的，沒有就放原畫"))
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
        )
    }
}

internal fun writesLabel(writes: ViewerWrites): String = when (writes) {
    ViewerWrites.VIEW -> tr("安全模式", "Protected mode", "保護モード", "보호 모드", "安全模式")
    ViewerWrites.LIBRARY -> tr("允许片库操作", "Allow library changes", "ライブラリ変更を許可", "라이브러리 변경 허용", "允許片庫操作")
    ViewerWrites.ALL -> tr("完整权限", "Full access", "フルアクセス", "전체 권한", "完整權限")
}

private fun writesNote(writes: ViewerWrites): String = when (writes) {
    ViewerWrites.VIEW -> tr(
        "可更新片库索引、人物归类、封面和头像。不能改名、移动或删除原始资源。",
        "Update library indexes, assignments, covers and portraits. Original files cannot be renamed, moved or deleted.",
        "索引、人物の分類、カバー、顔写真を更新できます。元ファイルの名前変更・移動・削除はできません。",
        "",
        "可更新片庫索引、人物歸類、封面和頭像。不能重新命名、移動或刪除原始資源。",
    )
    ViewerWrites.LIBRARY -> tr(
        "看片版自己的功能做的时候不再逐字核对；文件页照样不能改，永久删除、清空回收站、分享照样拦",
        "The viewer’s own features are no longer checked word by word; the Files page still cannot change the drive, and permanent delete, emptying the trash and sharing stay blocked",
        "ビューアー自身の機能は厳密確認しません。ファイル画面は変更不可、完全削除・ごみ箱を空にする・共有は引き続きブロック",
        "뷰어 자체 기능은 엄격히 확인하지 않습니다. 파일 화면은 변경 불가, 영구 삭제·휴지통 비우기·공유는 계속 차단",
        "看片版自己的功能做的時候不再逐字核對；檔案頁照樣不能改，永久刪除、清空回收站、分享照樣攔",
    )
    ViewerWrites.ALL -> tr(
        "和原版一样：文件页也能改名、移动、上传、分享，什么都不拦。看片版里删除仍是移到 _待删除",
        "Like the original app: the Files page can rename, move, upload and share, nothing is blocked. Deleting in the viewer still moves to _待删除",
        "元のアプリと同じ：ファイル画面で名前変更・移動・アップロード・共有が可能。ビューアーの削除は _待删除 へ移動",
        "원래 앱과 같음: 파일 화면에서 이름 변경·이동·업로드·공유 가능. 뷰어의 삭제는 _待删除 로 이동",
        "和原版一樣：檔案頁也能改名、移動、上傳、分享，什麼都不攔。看片版裡刪除仍是移到 _待删除",
    )
}

/** 改网盘放开到哪一步：看片模式、放开看片版功能、完全放开。放开的两种要再点一次确定。 */
@Composable
private fun WritesRow(writes: ViewerWrites, onChange: (ViewerWrites) -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<ViewerWrites?>(null) }
    SettingsNavigationRow(
        icon = if (writes == ViewerWrites.VIEW) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
        title = tr("网盘权限", "Drive permissions", "ドライブ権限", "드라이브 권한", "網盤權限") + "：" + writesLabel(writes),
        supporting = tr("控制网盘修改权限，切换前会提示风险", "Controls drive changes; review risks before switching", "変更権限を管理。切替前にリスクを確認", "변경 권한 관리. 전환 전에 위험 확인", "控制網盤修改權限，切換前會提示風險"),
        onClick = { choosing = true },
        trailingIcon = null,
    )
    if (choosing) {
        PikoDialog(
            onDismissRequest = { choosing = false },
            title = { Text(tr("网盘权限", "Drive permissions", "ドライブ権限", "드라이브 권한", "網盤權限")) },
            text = {
                Column {
                    Text(writesNote(writes))
                    ViewerWrites.entries.forEach { each ->
                        TextButton(
                            onClick = {
                                choosing = false
                                if (each == writes) return@TextButton
                                if (each == ViewerWrites.VIEW) onChange(each) else asking = each
                            },
                        ) { Text(writesLabel(each) + if (each == writes) " ✓" else "") }
                    }
                    Text(tr("选了一直保持，直到再改", "Stays until you change it", "変更するまで維持されます", "다시 바꿀 때까지 유지됩니다", "選了一直保持，直到再改"))
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
        )
    }
    asking?.let { wanted ->
        PikoDialog(
            onDismissRequest = { asking = null },
            title = { Text(writesLabel(wanted) + "？") },
            text = { Text(writesNote(wanted)) },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    onChange(wanted)
                }) { Text(tr("确定", "OK", "OK", "확인", "確定")) }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
        )
    }
}

/** 模型不从网盘下，用手机里已经有的文件。 */
@Composable
private fun ModelRows(work: FaceWork) {
    val scope = rememberCoroutineScope()
    val links = LocalUriHandler.current
    var said by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    SettingsNavigationRow(
        icon = Icons.Outlined.FolderOpen,
        title = tr("从“文件”导入模型", "Import the model from Files", "「ファイル」からモデルを読み込む", "'파일'에서 모델 가져오기", "從「檔案」匯入模型"),
        supporting = when {
            busy -> tr("正在核对…", "Checking…", "確認中…", "확인 중…", "正在核對…")
            said.isNotEmpty() -> said
            else -> tr("选 find.net 和 face.net，可以一起选", "Choose find.net and face.net, together if you like", "find.net と face.net を選択（同時可）", "find.net과 face.net을 선택(함께 가능)", "選 find.net 和 face.net，可以一起選")
        },
        onClick = { if (!busy) scope.launch { work.installModels { busy = it }?.let { said = it } } },
        trailingIcon = null,
    )
    SettingsNavigationRow(
        icon = Icons.Outlined.CloudDownload,
        title = tr("去 GitHub 下载模型", "Get the model from GitHub", "GitHub からモデルを取得", "GitHub에서 모델 받기", "去 GitHub 下載模型"),
        supporting = tr("下到“文件”里，再用上面一行导入", "Save it to Files, then import it above", "「ファイル」に保存して上の行から読み込み", "'파일'에 저장한 뒤 위에서 가져오기", "下到「檔案」裡，再用上面一行匯入"),
        onClick = { links.openUri(MODEL_PAGE) },
        trailingIcon = null,
    )
}

private const val MODEL_PAGE = "https://github.com/lj487/piko/releases/tag/face-models-1"

@Composable
internal fun ComputerTasksRow(data: ViewerData) {
    var open by remember { mutableStateOf(false) }
    SettingsNavigationRow(
        icon = Icons.Outlined.HighQuality,
        title = tr("电脑任务", "Computer tasks", "PC の処理", "PC 작업", "電腦任務"),
        supporting = tr("查看进度、审核与暂停状态", "Progress, review and pause status", "進捗、確認、一時停止", "진행, 검토, 일시정지 상태", "查看進度、審核與暫停狀態"),
        onClick = { open = true },
        trailingIcon = null,
    )
    if (open) JasnaTasksDialog(data) { open = false }
}

/** 电脑不在时手机自己做的事。 */
@Composable
private fun WorkRows(data: ViewerData, work: ViewerWork, onOpenPane: (Screen) -> Unit, page: String = "classic") {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    var toolsOpen by rememberSaveable { mutableStateOf(false) }
    val classic = page == "classic"
    val tasks = page == "tasks"
    TaskCenter(data, page)
    if (classic || tasks || page == "library" || page == "index") {
        SettingsGroup(tr("片库管理", "Library", "ライブラリ", "라이브러리", "片庫管理")) {
            if (classic || tasks || page == "library") {
                DriveTools(work, onOpenPane, hideEmptyRecovery = false)
                BackgroundWorkRow(data)
            }
            if (classic || tasks || page == "library") LibraryScanRow(data, choices.libraryScanHours)
            if (classic || tasks || page == "index") PeopleIndexRow(data, work, choices.autoPeopleIndex)
        }
    }
    if (page != "library") {
        SettingsGroup(tr("自动处理", "Automatic processing", "自動処理", "자동 처리", "自動處理")) {
            if ((classic || tasks || page == "metadata") && work.faces.canRecognise) {
                FaceProcessingRow(work, choices.faces) { wanted -> data.settings.change { it.copy(faces = wanted) } }
            }
            if ((classic || tasks || page == "images" || page == "index") && work.pictures.canMake) {
                PictureProcessingRow(work)
            }
            if (classic || tasks || page in listOf("index", "images", "sync")) ProcessingRow(work)
            if (classic || tasks || page == "service") ComputerTasksRow(data)
            if (classic) ExpandableMeRow(
                Icons.Outlined.Extension,
                tr("更多工具", "More tools", "その他のツール", "추가 도구", "更多工具"),
                tr("下载链接、视频唤醒、识别模型和插件", "Links, video wake-up, models, plugins", "リンク、動画の復帰、モデル、プラグイン", "링크, 영상 깨우기, 모델, 플러그인", "下載連結、影片喚醒、識別模型和外掛"),
                toolsOpen,
            ) { toolsOpen = !toolsOpen }
            if (toolsOpen || page == "tools" || page == "metadata") {
                if (page != "metadata") {
                    LinkTools(data, work)
                    PluginRows(work)
                }
                if (page != "tools") MetadataTools(work)
            }
        }
    }
}

@Composable
internal fun PeopleIndexRow(data: ViewerData, work: ViewerWork, auto: Boolean, compact: Boolean = false) {
    val services = LocalPikoServices.current
    val scope = rememberCoroutineScope()
    val people by data.people.state.collectAsStateWithLifecycle()
    val progress by work.peopleIndexProgress.collectAsStateWithLifecycle()
    val scan by data.libraryScan.collectAsStateWithLifecycle()
    var refreshing by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    val draft = progress.preview
    val conflict = draft?.conflicts?.firstOrNull()
    var reviewOpen by remember { mutableStateOf(false) }
    var mergeTarget by remember(draft?.id) { mutableStateOf<String?>(null) }
    val busy = refreshing || progress.running || scan.phase == LibraryScanPhase.RUNNING
    val summary = when {
        progress.running -> progress.message
        conflict != null -> "有 ${draft?.conflicts?.size ?: 0} 对同名人物待审核"
        draft != null -> "已生成 ${draft.people} 人，等待上传确认"
        progress.message.isNotBlank() -> progress.message
        compact && people.availableIndex == null -> "索引未就绪，可读取或生成预览"
        else -> "${people.index?.people?.size ?: 0} 人 · " + if (auto) "定时自动生成并上传" else "手动生成、确认上传"
    }
    SettingsNavigationRow(icon = Icons.Outlined.People, title = if (compact) "人物索引" else "人物索引管理",
        supporting = if (compact) summary.replace(" · ", "，") else summary,
        onClick = { open = true }, trailingIcon = null)
    if (!compact) {
        SettingsNavigationRow(icon = Icons.Outlined.CloudDownload, title = "主动生成人物索引",
            supporting = if (busy) "正在执行索引任务" else "同步完整目录并生成预览，不上传",
            onClick = { open = true; if (!busy && draft == null) data.generatePeopleIndexNow() }, trailingIcon = null)
        if (conflict != null) SettingsNavigationRow(icon = Icons.Outlined.People, title = "同名人物审核",
            supporting = "剩余 ${draft?.conflicts?.size ?: 0} 对，审核完成才可上传",
            onClick = { reviewOpen = true }, trailingIcon = null)
        if (draft != null && conflict == null) SettingsNavigationRow(icon = Icons.Outlined.History, title = "上传已生成人物索引",
            supporting = "${draft.people} 人 · ${draft.videos} 个视频 · ${draft.bytes / 1024} KiB",
            onClick = { open = true; if (!busy) confirming = true }, trailingIcon = null)
    }
    if (open) PikoDialog(
        onDismissRequest = { open = false },
        title = { Text("人物索引管理") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text("当前云端：${people.fileName.ifBlank { "尚无索引" }}", style = MaterialTheme.typography.bodySmall)
                Text(summary)
                if (progress.message.isNotBlank() && progress.message != summary) Text(progress.message)
                if (busy) {
                    val fraction = if (progress.running) (progress.step / 5f).coerceIn(0f, 1f)
                        else (scan.completedStages.toFloat() / scan.stageTotal).coerceIn(0f, 1f)
                    LinearProgressIndicator(progress = { fraction })
                    Text("读取索引 → 同步目录 → 分类 → 核对 → 生成/上传", style = MaterialTheme.typography.bodySmall)
                }
                if (draft != null) {
                    Text("生成预览（尚未上传）")
                    if (conflict != null) TextButton(enabled = !busy, onClick = { open = false; reviewOpen = true }) {
                        Text("审核 ${draft.conflicts.size} 对同名人物")
                    }
                    Text("人物 ${draft.people} 人 · 视频 ${draft.videos} 个")
                    Text("已归属人物 ${draft.assigned} 个 · 尚未归属 ${draft.videos - draft.assigned} 个")
                    Text("含字幕 ${draft.subtitles} 个 · 海报记录 ${draft.posters} 条")
                    Text("索引文件 ${draft.bytes / 1024} KiB")
                    Text("基于：${draft.baseName ?: "首次生成"}", style = MaterialTheme.typography.bodySmall)
                    if (draft.unchanged) Text("与云端内容相同，确认后沿用现有索引，不重复上传。")
                    TextButton(enabled = !busy, onClick = { data.discardPeopleIndexNow(draft.id) }) { Text("放弃本次预览") }
                }
                Text("生成仅更新本机预览，不移动网盘视频；上传会检查云端变化，保留旧索引。手动草稿在退出进程后需重新生成。")
                TextButton(enabled = !busy, onClick = {
                    refreshing = true
                    scope.launch {
                        try {
                            data.refreshPeople(force = true)
                            services.postAppNotice(data.people.state.value.problem?.label ?: "云端索引已刷新")
                        } finally { refreshing = false }
                    }
                }) { Text("读取最新云端索引") }
                Text("自动模式：仅在已开启定时扫描时自动生成并上传；手动预览等待确认期间不会自动上传。")
                TextButton(enabled = !busy, onClick = { data.settings.change { it.copy(autoPeopleIndex = false) } }) {
                    Text("手动生成、确认上传" + if (!auto) " ✓" else "")
                }
                TextButton(enabled = !busy, onClick = { data.settings.change { it.copy(autoPeopleIndex = true) } }) {
                    Text("定时自动生成并上传" + if (auto) " ✓" else "")
                }
                if (draft != null) TextButton(enabled = !busy, onClick = data::generatePeopleIndexNow) { Text("重新生成预览") }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                if (draft == null) data.generatePeopleIndexNow() else if (conflict != null) { open = false; reviewOpen = true } else confirming = true
            }) { Text(if (draft == null) "立即生成预览" else if (conflict != null) "审核人物冲突" else "确认上传索引") }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("关闭") } },
    )
    if (reviewOpen && mergeTarget == null && draft != null && conflict != null) PikoDialog(
        onDismissRequest = { reviewOpen = false },
        title = { Text("同名人物审核 · 剩余 ${draft.conflicts.size} 对") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                ConflictMemberDetails("人物 A", conflict.first)
                ConflictMemberDetails("人物 B", conflict.second)
                Text("来源 ID：${if (conflict.sameSource) "有相同来源" else if (conflict.differentSources) "不同来源 ID，建议分开" else "资料不足"}")
                Text("原名/别名重合：${conflict.sharedSpellings.joinToString("、").ifBlank { "无" }}")
                Text("共同视频 ${conflict.sharedVideos} 个，历史归属重合 ${conflict.historicalOverlap} 个。共同视频本身不能证明是同一人。")
                Text("只有确认同一人时才合并；将保留选中的人物 ID 和头像，汇总双方视频与来源。")
                TextButton(enabled = !busy, onClick = { mergeTarget = conflict.first.id }) { Text("合并至人物 A") }
                TextButton(enabled = !busy, onClick = { mergeTarget = conflict.second.id }) { Text("合并至人物 B") }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { data.reviewPeopleConflictNow(draft.id, conflict.id, null) }) { Text("确认是不同人物") } },
        dismissButton = { TextButton(onClick = { reviewOpen = false }) { Text("稍后审核") } },
    )
    val target = mergeTarget
    if (target != null && draft != null && conflict != null) PikoDialog(
        onDismissRequest = { mergeTarget = null },
        title = { Text("确认合并这两个人物？") },
        text = { Text("仅修改本次索引预览。保留 ${if (target == conflict.first.id) "人物 A" else "人物 B"} 的 ID，并合并关联视频和来源；不会移动或删除网盘文件。") },
        confirmButton = { PikoDialogConfirm(label = "确认合并", enabled = !busy, onClick = {
            mergeTarget = null; data.reviewPeopleConflictNow(draft.id, conflict.id, target)
        }) },
        dismissButton = { TextButton(onClick = { mergeTarget = null }) { Text("取消") } },
    )
    if (confirming && draft != null && conflict == null) PikoDialog(
        onDismissRequest = { confirming = false },
        title = { Text("上传人物索引？") },
        text = { Text("将已生成的索引上传至 /_片库/people-时间-phone.json。旧索引保留；如目录或云端索引发生变化，将停止上传并要求重新生成。") },
        confirmButton = {
            PikoDialogConfirm(label = if (draft.unchanged) "确认沿用" else "上传并核验",
                enabled = !busy, onClick = { confirming = false; data.uploadPeopleIndexNow(draft.id) })
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
    )
}

@Composable
private fun ConflictMemberDetails(label: String, member: PersonConflictMember) {
    Text("$label：${member.name}", style = MaterialTheme.typography.titleSmall)
    Text("索引 ID：${member.id}")
    Text("原名/别名：${member.aliases.joinToString("、").ifBlank { "无" }}")
    Text("来源：${member.sources.joinToString("、").ifBlank { "未确认" }}")
    Text("视频 ${member.videos} 个，原索引 ${member.historicalVideos} 个")
    member.examples.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun LibraryOrganizationRow(work: ViewerWork, hideEmptyRecovery: Boolean, openDuplicates: () -> Unit) {
    val state by work.organization.progress.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf(false) }
    var keep by remember { mutableStateOf(false) }
    val plan = state.preview
    var page by remember(plan?.id) { mutableStateOf(0) }
    val title = "整理网盘"
    val lines = remember(plan) {
        if (plan == null) emptyList() else plan.changes.map { change ->
            (if (change.subtitle) "字幕" else "视频") + "  " + change.before + "\n→ " + change.after
        } + plan.skipped.map { "跳过：$it" }
    }
    val pages = ((lines.size + 7) / 8).coerceAtLeast(1)
    val summary = when {
        state.running -> state.message
        state.recoveryBlocked -> "恢复记录异常，已禁止继续整理"
        plan != null -> "待确认：${plan.changes.size} 项变更，${plan.skipped.size} 项跳过"
        state.hasRecovery -> "已保留恢复记录，可恢复 ${state.recoverable} 个文件"
        else -> state.message.ifBlank { "完整扫描后确认，未确认不移动或改名" }
    }
    SettingsNavigationRow(icon = Icons.Outlined.FolderOpen, title = title, supporting = summary, onClick = { open = true })
    if (!hideEmptyRecovery || state.hasRecovery) SettingsNavigationRow(
        icon = Icons.Outlined.History,
        title = "一键恢复整理前位置",
        supporting = if (state.hasRecovery) "恢复本批已尝试的 ${state.recoverable} 个文件（含字幕）" else "没有可恢复的本批记录",
        onClick = { if (state.hasRecovery && !state.running && !state.recoveryBlocked) restore = true },
    )
    if (open) PikoDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                Text(summary)
                Text("完整扫描仅生成计划。确认后才移动、改名；重名和不明确的文件跳过，不永久删除。")
                if (state.message.isNotBlank() && state.message != summary) Text(state.message)
                if (state.total > 0) {
                    Text("已处理 ${state.finished}/${state.total}，变更 ${state.changed}，失败 ${state.failed}")
                    if (state.running) LinearProgressIndicator(progress = { state.finished.toFloat() / state.total })
                } else if (state.running) LinearProgressIndicator()
                if (plan != null) {
                    Text("扫描范围：${plan.scanned} 个视频；视频变更 ${plan.changes.count { !it.subtitle }}，字幕变更 ${plan.changes.count { it.subtitle }}，待查重 ${plan.reviews.size} 组，跳过 ${plan.skipped.size} 项")
                    Text("整理清单 ${page + 1}/$pages")
                    lines.drop(page * 8).take(8).forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall)
                    }
                    Row {
                        TextButton(onClick = { page-- }, enabled = page > 0) { Text("上一页") }
                        TextButton(onClick = { page++ }, enabled = page + 1 < pages) { Text("下一页") }
                    }
                    Text("确认将严格执行上述计划；若文件发生变化则停止，不自动改用其他目标。")
                    TextButton(onClick = { work.organization.start() }, enabled = !state.running && !state.hasRecovery && !state.recoveryBlocked) { Text("重新扫描") }
                }
                if (state.hasRecovery && !state.recoveryBlocked) {
                    Text("恢复记录保存在本机应用私有目录；恢复完成或明确保留结果后才可开始下一批。")
                    TextButton(onClick = { open = false; restore = true }, enabled = !state.running) { Text("一键恢复") }
                    TextButton(onClick = { keep = true }, enabled = !state.running) { Text("保留结果并结束恢复保护") }
                }
                if (state.groups > 0) TextButton(onClick = { open = false; openDuplicates() }, enabled = !state.running) { Text("查看待查重分组") }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (plan == null) work.organization.start() else work.organization.confirm(plan.id)
                },
                enabled = !state.running && !state.hasRecovery && !state.recoveryBlocked &&
                    (plan == null || plan.changes.isNotEmpty() || plan.reviews.isNotEmpty()),
            ) { Text(if (plan == null) "扫描并预览" else "确认执行整理") }
        },
        dismissButton = { TextButton(onClick = { open = false }) { Text("关闭") } },
    )
    if (restore) PikoDialog(
        onDismissRequest = { restore = false },
        title = { Text("一键恢复") },
        text = { Text("将本批已尝试的 ${state.recoverable} 个文件恢复到原目录和原名称。找不到原文件或遇到冲突时保留恢复记录，不覆盖其他文件。") },
        confirmButton = {
            PikoDialogConfirm(label = "确认恢复", onClick = { restore = false; open = true; work.organization.restore() },
                enabled = state.hasRecovery && !state.running && !state.recoveryBlocked)
        },
        dismissButton = { TextButton(onClick = { restore = false }) { Text("取消") } },
    )
    if (keep) PikoDialog(
        onDismissRequest = { keep = false },
        title = { Text("结束恢复保护？") },
        text = { Text("保留本批整理后的文件位置和名称，并清除本批恢复记录。此操作不能撤销。") },
        confirmButton = {
            PikoDialogConfirm(label = "保留结果", onClick = { keep = false; work.organization.keepChanges() },
                enabled = state.hasRecovery && !state.running && !state.recoveryBlocked)
        },
        dismissButton = { TextButton(onClick = { keep = false }) { Text("取消") } },
    )
}

@Composable
internal fun LibraryScanRow(data: ViewerData, hours: Int) {
    val state by data.libraryScan.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val title = tr("更新片库", "Update library", "ライブラリ更新", "라이브러리 업데이트", "更新片庫")
    fun interval(value: Int) = if (value == 0) {
        tr("关闭自动扫描", "Auto scan off", "自動スキャンなし", "자동 스캔 끔", "關閉自動掃描")
    } else {
        tr("每 $value 小时", "Every $value hours", "$value 時間ごと", "$value 시간마다", "每 $value 小時")
    }
    val stage = when (state.stage) {
        LibraryScanStage.READ_INDEX -> tr("读取人物索引", "Reading people index", "人物索引を読込中", "인물 색인 읽는 중", "讀取人物索引")
        LibraryScanStage.SYNC_DIRECTORY -> tr("同步网盘目录", "Syncing drive directory", "ドライブ一覧を同期中", "드라이브 목록 동기화", "同步網盤目錄")
        LibraryScanStage.CLASSIFY -> tr("分析片库", "Analyzing library", "ライブラリを分析中", "라이브러리 분석 중", "分析片庫")
        LibraryScanStage.LOOKUP -> tr("核对分类信息", "Checking categories", "分類情報を確認中", "분류 정보 확인 중", "核對分類資訊")
        LibraryScanStage.WRITE_INDEX -> tr("保存人物索引", "Saving people index", "人物索引を保存中", "인물 색인 저장 중", "儲存人物索引")
    }
    val status = when (state.phase) {
        LibraryScanPhase.IDLE -> interval(hours)
        LibraryScanPhase.RUNNING -> "$stage (${state.stage.ordinal + 1}/${state.stageTotal})"
        LibraryScanPhase.WAITING_DIRECTORY -> tr("等待网盘目录同步完成", "Waiting for the drive index", "フォルダー一覧の同期を待機中", "드라이브 목록 동기화 대기 중", "等待網盤目錄同步完成")
        LibraryScanPhase.WAITING_INDEX -> tr("等待人物索引", "Waiting for the people index", "人物インデックスを待機中", "인물 인덱스 대기 중", "等待人物索引")
        LibraryScanPhase.COMPLETED -> tr("扫描完成", "Scan complete", "スキャン完了", "스캔 완료", "掃描完成")
        LibraryScanPhase.FAILED -> tr("扫描未完成", "Scan did not complete", "スキャン未完了", "스캔 미완료", "掃描未完成")
    }
    SettingsNavigationRow(icon = Icons.Outlined.FolderOpen, title = title, supporting = status, onClick = { open = true })
    if (state.phase == LibraryScanPhase.RUNNING && !open) {
        LinearProgressIndicator(
            progress = { state.completedStages.toFloat() / state.stageTotal },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (open) {
        val last = state.lastSuccess?.let { millis ->
            val time = kotlin.time.Instant.fromEpochMilliseconds(millis).toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
            "${time.date} ${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
        }
        PikoDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column {
                    if (state.phase != LibraryScanPhase.IDLE) Text(status)
                    if (state.phase == LibraryScanPhase.RUNNING) {
                        LinearProgressIndicator(
                            progress = { state.completedStages.toFloat() / state.stageTotal },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(tr("进度按已完成阶段计算", "Progress counts completed stages", "完了した段階の進捗", "완료된 단계 기준 진행률", "進度按已完成階段計算"), style = MaterialTheme.typography.bodySmall)
                    }
                    state.videoCount?.let { count ->
                        Text(tr("扫描范围：$count 个视频", "Scan scope: $count videos", "対象：$count 本の動画", "Scan scope: $count videos", "掃描範圍：$count 個影片"))
                    }
                    if (last != null) Text(tr("上次成功 $last", "Last successful scan $last", "前回の成功 $last", "최근 성공 $last", "上次成功 $last"))
                    Text(if (LocalPikoPlatform.current.closeToTray != null)
                        tr("App 运行时按设定间隔自动扫描，后台保持可让关窗后继续。", "Scans at the selected interval while the app runs, including in the tray.", "実行中は設定間隔でスキャンします。", "실행 중 설정 간격으로 스캔합니다.", "App 執行時按設定間隔自動掃描。")
                        else tr("后台扫描由 iOS 在到期后安排", "iOS schedules background scans after they are due", "予定時刻以降に iOS が実行します", "예정 시간 이후 iOS가 실행합니다", "到期後由 iOS 安排後台掃描"))
                    LIBRARY_SCAN_HOURS.forEach { each ->
                        TextButton(onClick = { data.settings.change { it.copy(libraryScanHours = each) } }) {
                            Text(interval(each) + if (each == hours) " ✓" else "")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = data::scanLibraryNow, enabled = state.phase != LibraryScanPhase.RUNNING) {
                    Text(tr("立即扫描", "Scan now", "今すぐスキャン", "지금 스캔", "立即掃描"))
                }
            },
            dismissButton = { TextButton(onClick = { open = false }) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
        )
    }
}


/** 唤醒长期没看的视频：一键把整个片库查一遍，显示进度和上一轮的结果。 */
@Composable
private fun WarmRow(work: ViewerWork) {
    val warm by work.warm.state.collectAsStateWithLifecycle()
    val record = warm.record
    SettingsNavigationRow(
        icon = Icons.Outlined.AcUnit,
        title = tr("唤醒视频", "Wake videos", "動画を復帰", "영상 깨우기", "喚醒影片"),
        supporting = when {
            warm.running || record.started > 0 -> tr(
                "查了 ${record.checked}/${record.total}，冷的 ${record.cold} 个已唤醒${if (warm.running) "；可以离开这一页" else "；没查完，点一下接着查"}",
                "${record.checked}/${record.total} checked, ${record.cold} cold ones woken",
                "${record.checked}/${record.total} 件確認、${record.cold} 件を起こしました",
                "${record.checked}/${record.total}개 확인, ${record.cold}개 깨움",
                "查了 ${record.checked}/${record.total}，冷的 ${record.cold} 個已喚醒",
            )
            record.finished > 0 -> tr(
                "上次 ${dayOf(record.finished)} 查了 ${record.lastChecked} 个，冷的 ${record.lastCold} 个已唤醒${if (record.lastFailed > 0) "，${record.lastFailed} 个没查成" else ""}；每周充电连 Wi-Fi 时自动查",
                "Last on ${dayOf(record.finished)}: ${record.lastChecked} checked, ${record.lastCold} woken. Checked weekly while charging on Wi-Fi; tap to check now",
                "前回 ${dayOf(record.finished)}：${record.lastChecked} 件、${record.lastCold} 件を起こしました",
                "지난번 ${dayOf(record.finished)}: ${record.lastChecked}개, ${record.lastCold}개 깨움",
                "上次 ${dayOf(record.finished)} 查了 ${record.lastChecked} 個，冷的 ${record.lastCold} 個已喚醒；每週充電連 Wi-Fi 時自動查",
            )
            else -> tr(
                "长期没看的会被转成冷存储，第一次放要等几分钟。点一下查整个片库，冷的提前唤醒",
                "PikPak archives videos not watched for long, so the first play waits minutes. Tap to check the library and wake cold ones; 1 byte each",
                "長く見ていない動画は保管庫に移され、初回再生に数分かかります。タップで確認して起こします",
                "오래 안 본 동영상은 보관 저장소로 옮겨져 첫 재생이 몇 분 걸립니다. 눌러서 확인하고 깨웁니다",
                "長期沒看的會被轉成冷儲存，第一次放要等幾分鐘。點一下查整個片庫，冷的提前喚醒",
            )
        },
        onClick = { if (!warm.running) work.detached { work.warm.all() } },
        trailingIcon = null,
    )
}

/** 毫秒 → `12-03`。 */
internal fun dayOf(millis: Long): String {
    val date = kotlin.time.Instant.fromEpochMilliseconds(millis).toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()).date
    return "${(date.month.ordinal + 1).toString().padStart(2, '0')}-${date.day.toString().padStart(2, '0')}"
}


/** 「我的 → 整理」里的插件：一行进插件页，开着的插件的按钮一个一行。 */
@Composable
internal fun PluginRows(work: ViewerWork) {
    val services = LocalPikoServices.current
    val state by work.plugins.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf<String?>(null) }
    var plan by remember { mutableStateOf<PluginPlan?>(null) }
    val running = state.plugins.count { it.kind == PluginKind.SCRIPT && it.enabled && it.problem == null }
    val settings = state.plugins.count { it.kind == PluginKind.SETTINGS }
    val broken = state.plugins.count { it.problem != null }
    SettingsNavigationRow(
        icon = Icons.Outlined.Extension,
        title = tr("插件", "Plugins", "プラグイン", "플러그인", "外掛"),
        supporting = if (state.plugins.isEmpty()) {
            tr("网盘 /_片库/插件 里的设置和脚本，小调整不用装新版", "Settings and scripts in /_片库/插件; small changes without a new build", "ドライブの設定とスクリプト", "드라이브의 설정과 스크립트", "網盤 /_片库/插件 裡的設定和腳本，小調整不用裝新版")
        } else {
            tr("设置 $settings 个，脚本开着 $running 个${if (broken > 0) "，$broken 个有问题" else ""}", "$settings settings, $running scripts on${if (broken > 0) ", $broken with problems" else ""}", "設定 $settings・スクリプト $running", "설정 $settings, 스크립트 $running", "設定 $settings 個，腳本開著 $running 個${if (broken > 0) "，$broken 個有問題" else ""}")
        },
        onClick = { open = true },
        trailingIcon = null,
    )
    for (action in state.actions) {
        SettingsNavigationRow(
            icon = Icons.Outlined.PlayCircleOutline,
            title = action.title,
            supporting = if (asking == action.id) tr("正在问插件…", "Asking the plugin…", "プラグインに確認中…", "플러그인에 묻는 중…", "正在問外掛…") else action.description.ifBlank { action.plugin },
            onClick = {
                if (asking != null) return@SettingsNavigationRow
                asking = action.id
                scope.launch {
                    try {
                        val got = work.planAction(action)
                        when {
                            got == null -> services.postAppNotice(tr("插件没回话，原因见插件页", "The plugin did not answer; see the plugins page", "プラグインが応答しません", "플러그인이 응답하지 않습니다", "外掛沒回話，原因見外掛頁"))
                            got.total == 0 -> services.postAppNotice(tr("没有要做的", "Nothing to do", "することはありません", "할 일이 없습니다", "沒有要做的") + got.skipped.firstOrNull()?.let { "：$it" }.orEmpty())
                            else -> plan = got
                        }
                    } finally {
                        asking = null
                    }
                }
            },
            trailingIcon = null,
        )
    }
    if (open) PluginsPanel(work) { open = false }
    plan?.let { shown ->
        PlanDialog(
            shown,
            onConfirm = {
                plan = null
                work.detached {
                    val done = work.applyPlan(shown)
                    services.postAppNotice(
                        if (done.failed == 0) {
                            tr("做好了 ${done.done} 个", "${done.done} done", "${done.done} 件完了", "${done.done}개 완료", "做好了 ${done.done} 個")
                        } else {
                            tr("做了 ${done.done} 个，${done.failed} 个没做成：${done.reason.orEmpty()}", "${done.done} done, ${done.failed} failed: ${done.reason.orEmpty()}", "${done.done} 件完了、${done.failed} 件失敗", "${done.done}개 완료, ${done.failed}개 실패", "做了 ${done.done} 個，${done.failed} 個沒做成：${done.reason.orEmpty()}")
                        },
                    )
                }
            },
            onDismiss = { plan = null },
        )
    }
}

@Composable
internal fun LayoutSwitch(data: ViewerData) {
    if (LocalPikoPlatform.current.windowsInput) return
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    SettingsSwitchRow(Icons.Outlined.Settings, tr("统一界面", "Unified layout", "統合画面", "", "統一介面"),
        tr("关闭后使用经典导航", "Turn off for classic navigation", "オフで従来の画面に戻ります", "", "關閉後使用經典導覽"),
        choices.unifiedUi, { enabled -> data.settings.change { it.copy(unifiedUi = enabled) } })
}

private data class ManagementPage(val id: String, val title: String, val hint: String, val icon: ImageVector)

@Composable
private fun ManagementHome(data: ViewerData, transfers: () -> Unit, openPane: (Screen) -> Unit) {
    val state by data.people.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf("") }
    val windows = LocalPikoPlatform.current.windowsInput
    val pages = listOfNotNull(
        if (windows) ManagementPage("appearance", "外观与交互", "首页轮播、鼠标操作与切换动画", Icons.Outlined.Settings) else null,
        ManagementPage("storage", tr("账号与容量", "Account and storage", "アカウントと容量", "", "帳號與容量"),
            tr("空间分布图与存储用量", "Storage map and usage", "容量の内訳と使用量", "", "空間分布圖與儲存用量"), Icons.Outlined.PieChart),
        ManagementPage("library", tr("片库管理", "Library management", "ライブラリ管理", "", "片庫管理"),
            tr("扫描、导入、整理、查重与恢复", "Scan, import, organize, deduplicate and restore", "スキャン・取込・整理・重複確認・復元", "", "掃描、匯入、整理、查重與恢復"), Icons.Outlined.FolderOpen),
        ManagementPage("index", tr("索引管理", "Index management", "インデックス管理", "", "索引管理"),
            tr("人物、影片、封面、头像与处理记录", "People, videos, covers, portraits and processing log", "人物・動画・カバー・顔写真・処理履歴", "", "人物、影片、封面、頭像與處理記錄"), Icons.Outlined.People),
        ManagementPage("images", tr("图片管理", "Images", "画像管理", "", "圖片管理"),
            tr("封面补全、头像候选与失败重试", "Missing covers, portraits and retries", "カバー補完・顔写真候補・再試行", "", "封面補全、頭像候選與失敗重試"), Icons.Outlined.HighQuality),
        ManagementPage("sync", tr("数据与同步", "Data and sync", "データと同期", "", "資料與同步"),
            tr("修改记录、撤回与云端同步", "Changes, undo and cloud sync", "変更履歴・取り消し・クラウド同期", "", "修改記錄、撤回與雲端同步"), Icons.Outlined.History),
        ManagementPage("metadata", tr("元数据与识别", "Metadata and recognition", "メタデータと認識", "", "中繼資料與辨識"),
            tr("人物资料、TPDB 与识别模型", "Profiles, TPDB and models", "人物情報・TPDB・認識モデル", "", "人物資料、TPDB 與辨識模型"), Icons.Outlined.Key),
        ManagementPage("tools", tr("自动化与插件", "Automation and plugins", "自動化とプラグイン", "", "自動化與外掛"),
            tr("剪贴板、视频唤醒与插件权限", "Clipboard, video wake-up and permissions", "クリップボード・動画の復帰・権限", "", "剪貼簿、影片喚醒與外掛權限"), Icons.Outlined.Extension),
        ManagementPage("service", tr("服务管理", "Services", "サービス管理", "", "服務管理"),
            tr("电脑审核、Jasna 任务与远程回执", "Desktop review, Jasna and remote results", "PC確認・Jasna・リモート結果", "", "電腦審核、Jasna 任務與遠端回執"), Icons.Outlined.CloudDownload),
        ManagementPage("player", tr("播放设置", "Playback", "再生設定", "", "播放設定"),
            tr("画质、连续播放与播放器", "Quality, autoplay and player", "画質・連続再生・プレーヤー", "", "畫質、連續播放與播放器"), Icons.Outlined.SmartDisplay),
        ManagementPage("details", "显示与交互", "任务详情、首页精选样式、模块顺序和海报墙", Icons.Outlined.Settings),
        ManagementPage("settings", tr("应用设置", "App settings", "アプリ設定", "", "應用程式設定"),
            tr("外观、语言、字幕、下载、网络与缓存", "Appearance, language, subtitles, downloads, network and cache", "外観・言語・字幕・ダウンロード・通信・キャッシュ", "", "外觀、語言、字幕、下載、網路與快取"), Icons.Outlined.Settings),
        ManagementPage("privacy", tr("安全与隐私", "Security and privacy", "セキュリティとプライバシー", "", "安全與隱私"),
            tr("应用锁、任务通知与网盘写入权限", "App lock, notifications and drive permissions", "アプリロック・通知・書き込み権限", "", "應用程式鎖、任務通知與網路硬碟寫入權限"), Icons.Outlined.Lock),
        ManagementPage("about", tr("关于与诊断", "About and diagnostics", "情報と診断", "", "關於與診斷"),
            tr("版本、观看记录与诊断导出", "Version, watch history and diagnostics", "バージョン・視聴履歴・診断", "", "版本、觀看記錄與診斷匯出"), Icons.Outlined.BugReport),
    )
    val index = state.index
    Column {
        OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(tr("搜索设置与管理", "Search settings", "設定を検索", "", "搜尋設定與管理")) })
        SettingsGroup(index?.let { "${it.people.size} 人，${it.files.size} 部影片" } ?: "片库与设置") {
            val results = pages.filter { it.title.contains(query.trim(), true) || it.hint.contains(query.trim(), true) }
            if (results.isEmpty()) Note(tr("未找到匹配的设置", "No matching settings", "該当する設定がありません", "", "未找到符合的設定"))
            results.forEach { item ->
                SettingsNavigationRow(icon = item.icon, title = item.title, supporting = item.hint, onClick = {
                    when (item.id) {
                        "settings" -> openPane(Screen.Settings)
                        "storage" -> openPane(Screen.SpaceMap())
                        else -> page = item.id
                    }
                })
            }
        }
        LayoutSwitch(data)
    }
    val current = pages.find { it.id == page } ?: return
    PikoDialog(onDismissRequest = { page = "" }, title = { Text(current.title) }, text = {
        Column(Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState())) {
            val work = data.work
            if (page == "appearance") CarouselOptions(data, data.settings.flow.collectAsStateWithLifecycle().value.details.carousel)
            if (page == "details") TaskOptions(data)
            if (page == "index") {
                val scope = rememberCoroutineScope()
                val pending by data.edits.pending.collectAsStateWithLifecycle()
                Note(state.fileName.ifBlank {
                    if (index?.fromFolders == true) "来源为网盘目录" else "尚未读取云端索引"
                })
                index?.let {
                    val portraits = remember(it) { it.people.count { person -> person.avatarHash.isNotBlank() } }
                    val missing = remember(it) { it.files.keys.count { id -> it.posters[id].isNullOrBlank() } }
                    Note("更新 ${it.updatedText.ifBlank { "未知" }}，人物 ${it.people.size}，影片 ${it.files.size}")
                    Note("封面映射 ${it.posters.size}，缺少封面映射 $missing，头像映射 $portraits")
                    Note("字幕记录 ${it.subtitled?.size ?: "未知"}，历史修改 ${it.edits?.size ?: "未知"}")
                }
                Note("待电脑读取 ${pending.size} 条" + if (state.checkedAt > 0) "，上次检查 ${dayOf(state.checkedAt)}" else "")
                TextButton(
                    enabled = !state.refreshing,
                    onClick = { scope.launch { data.refreshPeople(force = true) } },
                ) {
                    Text(if (state.refreshing) "正在读取…" else tr("读取最新索引", "Refresh index", "最新の索引を取得", "", "讀取最新索引"))
                }
                if (index?.editable == true) MeRows(data, transfers, openPane, "sync")
                state.problem?.let { Note(it.label) }
            }
            if (page in listOf("privacy", "player", "sync", "about")) MeRows(data, transfers, openPane, page)
            if (page == "about") Note("Piko ${LocalPikoPlatform.current.appVersion}")
            if (page in listOf("library", "index", "images", "metadata", "tools", "service", "sync")) {
                if (work != null) WorkRows(data, work, { page = ""; openPane(it) }, page)
                else if (page == "service") ComputerTasksRow(data)
                else Note("片库服务尚未就绪，请检查登录状态")
            }
        }
    }, confirmButton = { TextButton(onClick = { page = "" }) { Text(tr("关闭", "Close", "閉じる", "", "關閉")) } })
}

@Composable
internal fun TaskNoticeRow(data: ViewerData) {
    val services = LocalPikoServices.current
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    data.notices?.let { notices ->
        SettingsSwitchRow(
            icon = Icons.Outlined.Notifications,
            title = tr("任务通知", "Task notifications", "タスク通知", "작업 알림", "任務通知"),
            supporting = tr("不在应用里时，导入整理好了、要你选、没做成、查重移好了，在通知栏说一声；不写片名", "When you are away: imports done, a choice needed, a failure, duplicates moved. No titles are shown", "アプリ外で、取り込み完了・選択が必要・失敗・重複の移動を通知（題名は出しません）", "앱 밖에 있을 때 가져오기 완료, 선택 필요, 실패, 중복 이동을 알림(제목 없음)", "不在應用裡時，匯入整理好了、要你選、沒做成、查重移好了，在通知欄說一聲；不寫片名"),
            checked = choices.notify,
            onCheckedChange = { wanted ->
                if (!wanted) {
                    data.settings.change { it.copy(notify = false) }
                } else {
                    notices.ask { ok ->
                        data.settings.change { it.copy(notify = ok) }
                        if (!ok) services.postAppNotice(tr("系统没让发通知：到“设置 → 通知”里打开", "Notifications are off for this app in Settings", "設定で通知が許可されていません", "설정에서 알림이 꺼져 있습니다", "系統沒讓發通知：到「設定 → 通知」裡打開"))
                    }
                }
            },
        )
    }
}

@Composable
internal fun BackgroundWorkRow(data: ViewerData) {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    if (data.canKeepAlive) {
        SettingsSwitchRow(
            icon = Icons.Outlined.Bolt,
            title = tr("App 后台保持", "Keep app running in background", "バックグラウンドで維持", "앱 백그라운드 유지", "App 後台保持"),
            supporting = tr("锁屏或切换 App 后尽量继续任务。使用静音音频，较耗电，系统仍可能停止。", "Attempts to continue after locking or switching apps using silent audio. Uses battery; the system may stop it.", "無音再生でロック後も処理を継続します。電池を消費し、OSが停止する場合があります。", "무음 재생으로 잠금 후에도 작업을 계속합니다. 배터리를 사용하며 시스템이 중지할 수 있습니다.", "鎖定或切換 App 後盡量繼續任務。使用靜音音訊，較耗電，系統仍可能停止。"),
            checked = choices.keepAlive,
            onCheckedChange = { wanted -> data.settings.change { it.copy(keepAlive = wanted) } },
        )
    }
}

@Composable
internal fun DriveTools(work: ViewerWork, onOpenPane: (Screen) -> Unit, hideEmptyRecovery: Boolean) {
    val jobs by work.imports.flow.collectAsStateWithLifecycle()
    var importing by remember { mutableStateOf(false) }
    val active = jobs.count { it.state == JobState.DOWNLOADING || it.state == JobState.ORGANIZING }
    val asking = jobs.count { it.state == JobState.ASKING }
    val failed = jobs.count { it.state == JobState.FAILED }
    SettingsNavigationRow(
        icon = Icons.Outlined.CloudDownload,
        title = tr("导入视频", "Import videos", "動画を取り込む", "영상 가져오기", "匯入影片"),
        supporting = if (active + asking + failed > 0) {
            tr("进行中 $active，待确认 $asking，失败 $failed", "$active active, $asking need review, $failed failed", "進行中 $active、要確認 $asking、失敗 $failed", "진행 $active, 확인 $asking, 실패 $failed", "進行中 $active，待確認 $asking，失敗 $failed")
        } else {
            tr("磁力、ED2K 和种子，下载完成后自动整理", "Magnet, ED2K and torrents. Sorts completed downloads", "マグネット、ED2K、トレント。ダウンロード完了後に整理", "마그넷, ED2K, 토렌트. 다운로드 완료 후 정리", "磁力、ED2K 和種子，下載完成後自動整理")
        },
        onClick = { importing = true },
        trailingIcon = null,
    )
    LibraryOrganizationRow(work, hideEmptyRecovery) { onOpenPane(Screen.Duplicates) }
    SettingsNavigationRow(
        icon = Icons.Outlined.ContentCopy,
        title = tr("重复文件", "Duplicates", "重複ファイル", "중복 파일", "重複檔案"),
        supporting = tr("检查重复内容，确认后移动", "Find duplicates and review before moving", "重複を確認してから移動", "중복을 확인한 후 이동", "檢查重複內容，確認後移動"),
        onClick = { onOpenPane(Screen.Duplicates) },
        trailingIcon = null,
    )
    if (importing) ImportPanel(work) { importing = false }
}

@Composable
internal fun LinkTools(data: ViewerData, work: ViewerWork, writable: Boolean = true) {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    if (writable) SettingsSwitchRow(
        icon = Icons.Outlined.ContentPaste,
        title = tr("自动识别下载链接", "Detect download links", "ダウンロードリンクを検出", "다운로드 링크 감지", "自動識別下載連結"),
        supporting = tr(
            "应用在前台且视频未播放时，识别剪贴板里的磁力和 ED2K，提交前先确认",
            "Checks copied magnet and ED2K links in the foreground while video isn't playing, then asks before submitting",
            "前面で動画を再生していないときにマグネットと ED2K を検出し、送信前に確認します",
            "앱이 전면에 있고 동영상을 재생하지 않을 때 마그넷과 ED2K를 감지하고 제출 전에 확인합니다",
            "應用在前台且影片未播放時，識別剪貼簿裡的磁力和 ED2K，提交前先確認",
        ),
        checked = choices.clipboard,
        onCheckedChange = { wanted -> data.settings.change { it.copy(clipboard = wanted) } },
    )
    if (!dev.piko.ui.theme.LocalAppearance.current.iosUnified || LocalPikoPlatform.current.windowsInput) WarmRow(work)
}

@Composable
internal fun MetadataTools(work: ViewerWork) {
    val faces by work.faces.state.collectAsStateWithLifecycle()
    var keying by remember { mutableStateOf(false) }
    if (work.faces.canRecognise && work.faces.canPickModels && faces.model < 100) {
        if (dev.piko.ui.theme.LocalAppearance.current.iosUnified) SectionTitle("模型管理")
        ModelRows(work.faces)
    }
    if (work.canKeepKey) {
        SettingsNavigationRow(
            icon = Icons.Outlined.Key,
            title = tr("人物资料服务", "Performer lookup", "出演者情報サービス", "출연자 정보 서비스", "人物資料服務"),
            supporting = if (work.tpdb.ready) tr("TPDB 已配置", "TPDB configured", "TPDB 設定済み", "TPDB 설정됨", "TPDB 已設定") else tr("未配置 TPDB，无法自动查询", "TPDB not configured", "TPDB 未設定", "TPDB 설정 안 됨", "未設定 TPDB，無法自動查詢"),
            onClick = { keying = true },
            trailingIcon = null,
        )
    }
    if (keying) TpdbDialog(work) { keying = false }
}

@Composable
internal fun ResumeViewer(data: ViewerData) {
    // 回到应用就对一下目录：在 PikPak 那边新加的、导入好的马上显示
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, data) {
        lifecycle.currentStateFlow.collect { if (it == Lifecycle.State.RESUMED) data.resumed() }
    }
}
