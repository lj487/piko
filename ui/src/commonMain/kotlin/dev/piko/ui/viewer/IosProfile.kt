package dev.piko.ui.viewer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.data.DriveLibrary
import dev.piko.shared.viewer.*
import dev.piko.shared.viewer.player.OwnPlayer
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.adaptive.readableWidth
import dev.piko.ui.components.*
import dev.piko.ui.navigation.Screen
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.screens.settings.*
import dev.piko.ui.viewer.ProfilePage.*

private val ProfilePage.symbol: ImageVector
    get() = when (this) {
        Starred -> Icons.Outlined.StarOutline
        History, Changes -> Icons.Outlined.History
        Downloads -> IosLines.download
        Transfer -> IosLines.transfer
        Trash -> Icons.Outlined.DeleteOutline
        Recent -> Icons.Outlined.Schedule
        Shares -> Icons.Outlined.FolderShared
        StorageMap -> Icons.Outlined.PieChart
        Account -> Icons.Outlined.Person
        Duplicates -> Icons.Outlined.ContentCopy
        Drive -> IosLines.drive
        Library -> IosLines.library
        Player -> IosLines.player
        PlayerLayout -> Icons.Outlined.SmartDisplay
        Browse -> Icons.Outlined.BookmarkBorder
        Privacy -> IosLines.privacy
        Modules -> Icons.Outlined.Dashboard
        Featured -> Icons.Outlined.ViewCarousel
        Display -> Icons.Outlined.GridView
        FileLayout -> Icons.Outlined.Folder
        Settings -> IosLines.settings
        Metadata -> Icons.Outlined.Key
        Plugins -> Icons.Outlined.Extension
        Background -> Icons.Outlined.PictureInPicture
        Jobs, TaskDisplay -> Icons.Outlined.List
        Computer -> Icons.Outlined.Computer
        Storage -> Icons.Outlined.Storage
        Network -> Icons.Outlined.Sync
        About -> Icons.Outlined.Info
        else -> Icons.Outlined.Settings
    }

@Composable
internal fun IosProfile(
    data: ViewerData,
    onLogout: () -> Unit,
    openPane: (Screen) -> Unit,
    openLibrary: (DriveLibrary) -> Unit,
    playCached: (String, String) -> Unit,
    openTasks: (String, Operation?) -> Unit,
) {
    ResumeViewer(data)
    val account = rememberAccountSummary()
    val platform = LocalPikoPlatform.current
    val states = rememberSaveableStateHolder()
    var path by rememberSaveable(account.saved?.account) { mutableStateOf(Home.name) }
    val page = ProfilePage.valueOf(path.substringAfterLast('/'))
    val back: () -> Unit = { path = path.substringBeforeLast('/', Home.name) }
    BackHandler(enabled = page != Home, onBack = back)
    fun go(target: ProfilePage) {
        when (target) {
            StorageMap -> openPane(Screen.SpaceMap())
            Recent -> openLibrary(DriveLibrary.RECENT)
            Starred -> openLibrary(DriveLibrary.STARRED)
            History -> openLibrary(DriveLibrary.HISTORY)
            Trash -> openLibrary(DriveLibrary.TRASH)
            Shares -> openPane(Screen.MyShares)
            Changes -> openPane(Screen.OperationHistory)
            PlayerLayout -> openPane(Screen.PlayerCustomization)
            FileLayout -> openPane(Screen.DriveAppearanceCustomization)
            Downloads -> openTasks("transfers", null)
            Jobs -> openTasks("library", null)
            Background -> platform.playbackSettings?.invoke()
            Duplicates -> openPane(Screen.Duplicates)
            else -> if (page != target) path += "/" + target.name
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    val split = platform.windowsInput && maxWidth >= 840.dp && LocalDensity.current.fontScale <= 1.4f
    Row(Modifier.fillMaxSize()) {
    if (split) {
        Column(Modifier.width(340.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            IosHeader(Home.title) {
                IconButton(onClick = { go(Search) }) { Icon(Icons.Outlined.Search, "搜索设置与管理") }
            }
            ProfileOverview(data, account, platform.appVersion) { target ->
                if (target != page) {
                    path = Home.name
                    go(target)
                }
            }
        }
        VerticalDivider()
    }
    PikoScaffold(
        modifier = Modifier.weight(1f).fillMaxHeight().then(if (page == Home || platform.windowsInput) Modifier else Modifier.pointerInput(path) {
            var fromEdge = false
            var travelled = 0f
            detectHorizontalDragGestures(
                onDragStart = { start -> fromEdge = start.x < 32.dp.toPx(); travelled = 0f },
                onDragEnd = { if (fromEdge && travelled > 64.dp.toPx()) back() },
            ) { change, dx ->
                if (fromEdge) {
                    travelled += dx
                    change.consume()
                }
            }
        }),
        topBar = {
            IosHeader(if (split && page == Home) "账号与容量" else page.title, back = if (page == Home) null else back) {
                if (!split && page == Home) IconButton(onClick = { go(Search) },
                    modifier = Modifier.size(44.dp).background(MaterialTheme.colorScheme.surfaceContainer, CircleShape)) {
                    Icon(Icons.Outlined.Search, "搜索设置与管理")
                }
            }
        },
    ) { padding ->
        states.SaveableStateProvider(path) {
            Column(
                Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 24.dp).readableWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val group = page.settings
                val transfers = { go(Downloads) }
                when (page) {
                    Home -> if (split) {
                        AccountCard(account, showRefresh = true, onOpenSpaceMap = { go(StorageMap) })
                        AccountSwitcher(onLoggedOut = onLogout)
                    } else ProfileOverview(data, account, platform.appVersion, ::go)
                    Search -> ProfileSearch(data, ::go, openPane, playCached)
                    Account -> {
                        Text(account.saved?.displayName.orEmpty(), style = MaterialTheme.typography.titleLarge)
                        AccountCard(account, showRefresh = true, onOpenSpaceMap = { go(StorageMap) })
                        AccountSwitcher(onLoggedOut = onLogout)
                    }
                    Drive -> DrivePage(account, data, ::go, openPane) { openTasks("library", it) }
                    Library -> LibraryPage(data, ::go, transfers, openPane) { openTasks("library", it) }
                    Advanced -> {
                        SettingsGroup("电脑协作") { Link(Computer, ::go, "Jasna 服务与任务记录") }
                        data.work?.let { work ->
                            SettingsGroup("片库工具") {
                                if (work.hasMetadataTools) Link(Metadata, ::go, "TPDB 与模型管理")
                                Link(Plugins, ::go, "插件导入与权限")
                            }
                        }
                    }
                    Computer -> {
                        SettingsGroup(null) { ComputerTasksRow(data) }
                        val history by data.tasks.runs.collectAsStateWithLifecycle(initialValue = data.tasks.current())
                        if (history[Operation.JASNA] != null) {
                            SettingsGroup(null) {
                                SettingsNavigationRow(Icons.Outlined.List, "查看任务记录", null, onClick = { openTasks("computer", null) })
                            }
                        }
                    }
                    Metadata -> data.work?.let { work ->
                        val faces by work.faces.state.collectAsStateWithLifecycle()
                        if (work.faces.canRecognise && faces.model >= 100) Note("识别模型已安装")
                        SettingsGroup(null) { MetadataTools(work) }
                    }
                    Plugins -> data.work?.let { work -> SettingsGroup(null) { PluginRows(work) } }
                    Player -> {
                        MeRows(data, transfers, openPane, "player", ios = true)
                        SettingsGroup(null) {
                            if (platform.playbackSettings != null) Link(Background, ::go, "锁屏音频、媒体面板和快进快退")
                            Link(PlayerLayout, ::go)
                            if (!ViewerMode.locked) Link(Browse, ::go, "保存视频时附带字幕")
                        }
                        if (platform.windowsInput) DesktopSubtitlePreferences(data) else Note("播放时可在播放器内选择字幕和调整偏移。使用内置播放器时，可在播放界面切换 VLC 兼容播放。")
                    }
                    Privacy -> MeRows(data, transfers, openPane, "privacy", ios = true)
                    Settings -> {
                        IosModePicker()
                        if (platform.windowsInput) SettingsGroup("Windows") {
                            @Composable fun toggle(option: dev.piko.ui.platform.PlatformToggle?, title: String, icon: ImageVector) {
                                if (option == null) return
                                val checked by option.enabled.collectAsStateWithLifecycle()
                                SettingsSwitchRow(icon = icon, title = title, supporting = null, checked = checked, onCheckedChange = option::set)
                            }
                            toggle(platform.closeToTray, "关闭主窗口时最小化到托盘", Icons.Outlined.Remove)
                            toggle(platform.compactTitleBar, "紧凑标题栏", Icons.Outlined.DesktopWindows)
                            toggle(platform.replacePlayerWindow, "复用播放窗口", Icons.Outlined.SmartDisplay)
                        }
                        SettingsGroup("界面") {
                            Link(Display, ::go)
                            IosLanguageRow()
                        }
                        SettingsGroup("使用偏好") {
                            Link(Browse, ::go)
                            Link(Transfer, ::go)
                            Link(Storage, ::go)
                            Link(Network, ::go)
                        }
                        SettingsGroup("其他") {
                            Link(Advanced, ::go)
                            Link(About, ::go, platform.appVersion)
                        }
                    }
                    Display -> {
                        SettingsGroup("首页") {
                            Link(Modules, ::go)
                            Link(Featured, ::go)
                        }
                        IosPosters(data)
                        if (platform.windowsInput) CarouselOptions(data, data.settings.flow.collectAsStateWithLifecycle().value.details.carousel)
                        SettingsGroup("文件") { Link(FileLayout, ::go) }
                    }
                    Modules -> IosModules(data)
                    Featured -> IosFeaturedOptions(data)
                    TaskDisplay -> TaskOptions(data, showLayout = false)
                    else -> if (group != null) {
                        if (page == Transfer) SettingsGroup(null) {
                            TaskNoticeRow(data)
                            BackgroundWorkRow(data)
                            Link(TaskDisplay, ::go)
                        }
                        IosProfileSettings(group, openPane, playCached)
                        if (page == About) MeRows(data, transfers, openPane, "about", ios = true)
                    }
                }
            }
        }
    }
    }
    }
}

@Composable
private fun DesktopSubtitlePreferences(data: ViewerData) {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val prefs = choices.subtitles
    val sources = prefs.sources
    fun save(next: ViewerSubtitleOptions) = data.settings.change { it.copy(subtitles = next) }
    SettingsGroup("在线字幕") {
        @Composable fun option(title: String, value: Boolean, change: (Boolean) -> Unit) {
            SettingsSwitchRow(icon = Icons.Outlined.Subtitles, title = title, supporting = null, checked = value, onCheckedChange = change)
        }
        option("允许在线搜索字幕", prefs.enabled) { save(prefs.copy(enabled = it, autoSave = it && prefs.autoSave)) }
        Note("开启后，所选字幕源会收到搜索关键词，迅雷还会收到可用的视频指纹。")
        if (prefs.enabled) {
            option("迅雷字幕", sources.xunleiEnabled) { save(prefs.copy(sources = sources.copy(xunleiEnabled = it))) }
            option("SubtitleCat", sources.subtitleCatEnabled) { save(prefs.copy(sources = sources.copy(subtitleCatEnabled = it))) }
            Text("搜索时机（下次播放生效）")
            listOf("仅手动搜索", "没有字幕时", "没有中文字幕时").forEachIndexed { index, label ->
                Row(Modifier.fillMaxWidth().selectable(prefs.mode == index) { save(prefs.copy(mode = index)) }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(prefs.mode == index, null)
                    Text(label, Modifier.padding(start = 10.dp))
                }
            }
            SettingsNavigationRow(Icons.Outlined.Language, "中文偏好", sources.preferredChinese.label(), onClick = {
                val values = dev.piko.shared.media.subtitle.OnlineSubtitleLanguagePref.entries
                save(prefs.copy(sources = sources.copy(preferredChinese = values[(sources.preferredChinese.ordinal + 1) % values.size])))
            })
            SettingsNavigationRow(Icons.Outlined.Schedule, "请求超时", "${sources.requestTimeoutMillis / 1000} 秒", onClick = {
                val next = (sources.requestTimeoutMillis + 1000L).takeIf { it <= 15000L } ?: 5000L
                save(prefs.copy(sources = sources.copy(requestTimeoutMillis = next)))
            })
            option("自动匹配时允许机器翻译", prefs.allowMachine) { save(prefs.copy(allowMachine = it)) }
            if (choices.writes == ViewerWrites.ALL) option("自动保存到视频所在的网盘目录", prefs.autoSave) {
                save(prefs.copy(autoSave = it))
            }
        }
    }
    Note("在播放器的字幕面板中搜索、切换字幕或调整偏移。iPhone 投屏配对请按 Ctrl+Shift+C。")
}

@Composable
private fun Link(page: ProfilePage, go: (ProfilePage) -> Unit, hint: String? = null) {
    SettingsNavigationRow(page.symbol, page.title, hint, onClick = { go(page) }, trailingIcon = IosLines.next)
}

@Composable
private fun ProfileOverview(data: ViewerData, account: AccountSummary, version: String, go: (ProfilePage) -> Unit) {
    val people by data.people.state.collectAsStateWithLifecycle()
    val scale = LocalDensity.current.fontScale
    IosProfileAccount(account, openAccount = { go(Account) }, openStorage = { go(StorageMap) })
    SettingsCard {
        Column {
            profileShortcuts.chunked(if (scale > 1.35f) 2 else 4).forEach { items ->
                Row(Modifier.padding(horizontal = 4.dp)) {
                    items.forEach { item ->
                        Column(
                            Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = item.title) { go(item) }
                                .padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(item.symbol, contentDescription = null, modifier = Modifier.size(24.dp))
                            Text(if (item == History) "历史" else item.title, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
    val films = people.availableIndex?.files?.size?.let {
        if (people.problem != null) "缓存中有 $it 部影片" else "$it 部影片"
    } ?: "索引未就绪"
    SettingsGroup(null) {
        profileMain.forEach { page ->
            val summary = if (page == Drive) account.remainingSpace() else films
            if (scale > 1.15f || summary.length > 12) {
                Link(page, go, summary)
            } else {
                SettingsRow(
                    title = page.title,
                    icon = page.symbol,
                    onClick = { go(page) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Icon(IosLines.next, contentDescription = null)
                        }
                    },
                )
            }
        }
    }
    SettingsGroup(null) { profilePreferences.forEach { Link(it, go) } }
    Text("Piko $version", modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal val PeopleState.availableIndex: PeopleIndex?
    get() = index?.takeUnless { it.files.isEmpty() && it.people.isEmpty() && (problem != null || refreshing || it.fromFolders) }

private val ViewerWork.hasMetadataTools: Boolean
    get() = canKeepKey || (faces.canRecognise && faces.canPickModels)

@Composable
private fun ProfileSearch(data: ViewerData, go: (ProfilePage) -> Unit, openPane: (Screen) -> Unit, playCached: (String, String) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    OutlinedTextField(
        value = input, onValueChange = { input = it }, singleLine = true,
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        label = { Text("搜索设置与管理") },
        trailingIcon = if (input.isBlank()) null else ({
            IconButton(onClick = { input = "" }) { Icon(Icons.Outlined.Close, "清空搜索") }
        }),
    )
    LaunchedEffect(Unit) { if (input.isEmpty()) focus.requestFocus() }
    val query = input.trim()
    if (query.isEmpty()) {
        Note("可搜索功能、旧名称或关键词，例如锁屏、索引、查重、TPDB。")
        return
    }
    val platform = LocalPikoPlatform.current
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val hits = ProfilePage.entries.filter { item ->
        item.matches(query, choices.writes != ViewerWrites.VIEW, !ViewerMode.locked) && item != Home && item != Search &&
            (item != Background || platform.playbackSettings != null) &&
            (item !in listOf(Plugins, Duplicates) || data.work != null) &&
            (item != Metadata || data.work?.hasMetadataTools == true)
    }
    if (hits.isNotEmpty()) SettingsGroup(null) {
        hits.forEach { item -> Link(item, go) }
    }
    // 常规设置沿用已有的匹配器，直接呈现匹配的控件，保留原来的条件和授权检查。
    var found = hits.isNotEmpty()
    for (group in IosSettingsGroup.entries) {
        if (group != IosSettingsGroup.About && hits.none { it.settings == group } && group.matches(query)) {
            found = true
            IosProfileSettings(group, openPane, playCached, query)
        }
    }
    if (!found) Note("没有找到相关功能，请换个关键词。")
}

@Composable
private fun DrivePage(account: AccountSummary, data: ViewerData, go: (ProfilePage) -> Unit, openPane: (Screen) -> Unit, task: (Operation) -> Unit) {
    val journal by LocalPikoServices.current.driveRepository.changes.state.collectAsStateWithLifecycle()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    IosDriveCapacity(account, IosLines.drive) { go(StorageMap) }
    SettingsGroup("文件") {
        Link(Recent, go)
        Link(Shares, go)
        Link(Changes, go, journal.available.size.takeIf { it > 0 }?.let { "本次会话有 $it 项可撤销操作" })
    }
    val work = data.work
    if (work == null) {
        Note("片库服务尚未就绪，请检查登录状态。")
        return
    }
    val writable = choices.writes != ViewerWrites.VIEW
    SettingsGroup("文件整理") {
        if (writable) DriveTools(work, openPane, hideEmptyRecovery = true)
        else Link(Duplicates, go)
    }
    if (writable) SettingsGroup("链接与自动化") { LinkTools(data, work, writable) }
    TaskStatusLinks(data, drive = true, task)
}

@Composable
private fun LibraryPage(
    data: ViewerData,
    go: (ProfilePage) -> Unit,
    transfers: () -> Unit,
    openPane: (Screen) -> Unit,
    task: (Operation) -> Unit,
) {
    val people by data.people.state.collectAsStateWithLifecycle()
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val scan by data.libraryScan.collectAsStateWithLifecycle()
    val index = people.availableIndex
    val scope = rememberCoroutineScope()
    val pending by data.edits.pending.collectAsStateWithLifecycle()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val work = data.work
    SettingsGroup(null) {
        SettingsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(index?.let { "${it.files.size} 部影片，${it.people.size} 人" } ?: "尚未读取云端索引",
                    style = MaterialTheme.typography.titleLarge)
                scan.lastSuccess?.let { Note("上次扫描 " + dayOf(it)) }
                if (pending.isNotEmpty()) Note("待电脑读取 " + pending.size + " 条")
                people.problem?.let {
                    Note(if (index != null) "当前显示本地索引，" + it.label else it.label)
                    TextButton(enabled = !people.refreshing, onClick = { scope.launch { data.refreshPeople(force = true) } }) {
                        Text(if (people.refreshing) "刷新中" else "重试")
                    }
                }
                if (expanded && index != null && index.updatedText.isNotBlank()) Note("索引更新 " + index.updatedText)
                val raw = people.index
                if (expanded && raw != null) {
                    val index = raw
                    Note(people.fileName.ifBlank { if (index.fromFolders) "来源为网盘目录" else "尚未读取云端索引" })
                    val missing = remember(index) { index.files.keys.count { index.posters[it].isNullOrBlank() } }
                    val portraits = remember(index) { index.people.count { it.avatarHash.isNotBlank() } }
                    Note("封面 ${index.posters.size}，缺少 $missing，头像 $portraits")
                    Note("字幕记录 ${index.subtitled?.size ?: "未知"}，历史修改 ${index.edits?.size ?: "未知"}")
                }
                if (expanded && people.checkedAt > 0) Note("上次检查 " + dayOf(people.checkedAt))
                if (raw != null || people.checkedAt > 0) {
                    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (expanded) "收起索引详情" else "查看索引详情")
                        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                    }
                }
            }
        }
        if (work != null) LibraryScanRow(data, choices.libraryScanHours)
    }
    if (work != null) {
        SettingsGroup("片库维护") {
            PeopleIndexRow(data, work, choices.autoPeopleIndex, compact = true)
            if (work.pictures.canMake) PictureProcessingRow(work)
            if (work.faces.canRecognise) FaceProcessingRow(work, choices.faces) { enabled ->
                data.settings.change { it.copy(faces = enabled) }
            }
        }
    } else Note("片库服务尚未就绪，请检查登录状态。")
    var syncExpanded by rememberSaveable { mutableStateOf(false) }
    val sync = work?.processingStatus?.collectAsStateWithLifecycle()?.value
    val needsAttention = sync != null && (sync.readError.isNotBlank() || sync.writeError.isNotBlank() || sync.invalidBatches > 0)
    SettingsGroup(null) {
        SettingsNavigationRow(Icons.Outlined.Sync, "数据同步", when {
            needsAttention -> "同步异常，点此查看详情"
            sync?.busy == true -> "正在同步"
            syncExpanded -> "收起同步详情"
            else -> "查看同步与修改记录"
        }, onClick = { syncExpanded = !syncExpanded })
        if (syncExpanded && work != null) ProcessingRow(work, compact = true)
    }
    if (syncExpanded && (work == null || people.index?.editable == true)) {
        MeRows(data, transfers, openPane, "sync", ios = true)
    }
    TaskStatusLinks(data, drive = false, task)
}

@Composable
private fun TaskStatusLinks(data: ViewerData, drive: Boolean, task: (Operation) -> Unit) {
    val runs by data.tasks.runs.collectAsStateWithLifecycle(initialValue = data.tasks.current())
    val visible = runs.filter { (op, run) ->
        val fileTask = op in listOf(Operation.IMPORT, Operation.ORGANIZE, Operation.DUPLICATES, Operation.WARM)
        op != Operation.JASNA && fileTask == drive &&
            run.header.summary.state in listOf(StepState.ACTIVE, StepState.WAIT, StepState.FAILED, StepState.PARTIAL)
    }
    if (visible.isNotEmpty()) SettingsGroup("任务状态") {
        visible.forEach { (op, run) ->
            SettingsNavigationRow(Icons.Outlined.List, op.title, run.header.summary.state.label, onClick = { task(op) })
        }
    }
}

@Composable
internal fun IosTasks(data: ViewerData, computer: Boolean, focus: String, clearFocus: () -> Unit) {
    ResumeViewer(data)
    val runs by data.tasks.runs.collectAsStateWithLifecycle(initialValue = data.tasks.current())
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val ops = profileTaskGroup(computer)
    val selected = ops.find { it.name == focus }
    var filter by rememberSaveable(computer, focus) { mutableStateOf("全部") }
    BackHandler(enabled = selected != null, onBack = clearFocus)
    Column(Modifier.fillMaxSize().verticalScroll(key(computer, focus, filter) { rememberScrollState() })
        .padding(horizontal = 16.dp).padding(bottom = 24.dp).readableWidth()) {
        if (computer) SettingsGroup(null) { ComputerTasksRow(data) }
        if (selected != null) TextButton(onClick = clearFocus) { Text("查看全部片库任务") }
        else if (!computer) ChipRow {
            listOf("全部", "进行中", "等待", "失败", "完成").forEach { item ->
                Chip(item, filter == item) { filter = item }
            }
        }
        val visible = ops.filter { op ->
            val h = runs[op]?.header ?: return@filter false
            when {
                selected != null -> selected == op
                filter == "进行中" -> h.summary.state == StepState.ACTIVE
                filter == "等待" -> h.summary.state == StepState.WAIT
                filter == "失败" -> h.failures.isNotEmpty() || h.summary.state in listOf(StepState.FAILED, StepState.PARTIAL)
                filter == "完成" -> h.summary.state == StepState.DONE
                else -> true
            }
        }
        if (visible.isEmpty()) Note("没有符合条件的任务")
        visible.forEach { op -> key(op) { TaskCard(data, op, runs[op], choices.details) } }
    }
}

@Composable
internal fun LoadingModeRow(data: ViewerData, choices: ViewerChoices) {
    val supportsFast = OwnPlayer.guard != null
    val selected = LoadingMode.current(choices, supportsFast)
    var open by remember { mutableStateOf(false) }
    SettingsNavigationRow(Icons.Outlined.Bolt, "视频加载方式", selected.label, onClick = { open = true })
    if (open) PikoDialog(
        onDismissRequest = { open = false },
        title = { Text("视频加载方式") },
        text = {
            Column(Modifier.selectableGroup()) {
                LoadingMode.entries.filter { supportsFast || it != LoadingMode.Fast }.forEach { mode ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = selected == mode, role = Role.RadioButton,
                            onClick = {
                                data.settings.change { mode.applyTo(it) }
                                open = false
                            },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = selected == mode, onClick = null)
                        Text(mode.label, Modifier.padding(start = 12.dp))
                    }
                }
                Note("下次播放时生效。省电直放会在卡顿时回退到应用加载。高速预读使用下载引擎，可能增加流量消耗。")
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("取消") } },
    )
}
