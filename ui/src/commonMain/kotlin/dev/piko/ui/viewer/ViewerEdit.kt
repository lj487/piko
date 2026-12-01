package dev.piko.ui.viewer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.MergeType
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.PersonRemove
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.DoneEdit
import dev.piko.shared.viewer.EditKind
import dev.piko.shared.viewer.PeopleEdit
import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.arrangePeople
import dev.piko.shared.viewer.cleanPersonName
import dev.piko.shared.viewer.folderName
import dev.piko.shared.viewer.isDraft
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.ItemDetailsSheet
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoSheet
import dev.piko.ui.components.PikoTextField
import dev.piko.ui.components.SheetAction
import io.github.nihildigit.pikpak.FileStat

/** 正在改什么。 */
internal sealed interface Editing {
    class Menu(val person: Person) : Editing
    class Rename(val person: Person) : Editing
    class Join(val person: Person) : Editing
    class JoinConfirm(val person: Person, val into: Person) : Editing

    /** 一个视频；[from] 是在谁的页上点的。 */
    class Video(val file: FileStat, val from: Person?) : Editing

    /** 归到谁；[move] 是从 [from] 那里拿掉。 */
    class Put(val file: FileStat, val from: Person?, val move: Boolean) : Editing
    data object Log : Editing
    class Undo(val edit: DoneEdit) : Editing
}

/** 电脑上的程序会读改动才能改。 */
internal val PeopleIndex.editable: Boolean get() = edits != null && !fromFolders

/** 手动改人物的各个面板。只改索引里显示的，不动网盘里的视频和文件夹。[onJoined] 是这个人已经并到别人那里。 */
@Composable
internal fun EditPanels(data: ViewerData, index: PeopleIndex, editing: Editing?, onChange: (Editing?) -> Unit, onJoined: () -> Unit = {}) {
    val services = LocalPikoServices.current
    val close = { onChange(null) }
    fun send(kind: EditKind, person: String = "", into: String = "", name: String = "", video: String = "", undo: String = "") {
        data.change(kind, person, into, name, video, undo) { problem -> services.postAppNotice(problem ?: sentNotice()) }
    }
    when (editing) {
        null -> Unit
        is Editing.Menu -> ItemDetailsSheet(
            title = editing.person.name,
            headerIcon = { Icon(Icons.Outlined.Person, contentDescription = null, modifier = Modifier.padding(8.dp)) },
            metaParts = listOf(tr("${editing.person.videoIds.size} 个视频", "${editing.person.videoIds.size} videos", "動画 ${editing.person.videoIds.size} 件", "동영상 ${editing.person.videoIds.size}개", "${editing.person.videoIds.size} 個影片")),
            actions = listOf(
                SheetAction(Icons.Outlined.Edit, tr("改名", "Rename", "名前を変更", "이름 변경", "改名"), { onChange(Editing.Rename(editing.person)) }),
                SheetAction(Icons.Outlined.MergeType, tr("并到另一个人", "Merge into someone else", "別の人物に統合", "다른 인물에 합치기", "併到另一個人"), { onChange(Editing.Join(editing.person)) }),
                SheetAction(Icons.Outlined.History, tr("改动记录", "Change log", "変更履歴", "변경 기록", "改動記錄"), { onChange(Editing.Log) }),
            ),
            onDismiss = close,
        )
        is Editing.Rename -> RenameDialog(index, editing.person, close) { name ->
            close()
            if (index.people.any { it.name == name && it.id != editing.person.id }) onJoined()
            send(EditKind.NAME, person = editing.person.id, name = name)
        }
        is Editing.Join -> PersonPicker(
            title = tr("把「${editing.person.name}」并到", "Merge “${editing.person.name}” into", "「${editing.person.name}」の統合先", "'${editing.person.name}'을(를) 합칠 인물", "把「${editing.person.name}」併到"),
            people = index.people.filter { it.id != editing.person.id && !it.isDraft },
            allowNew = false,
            onDismiss = close,
        ) { into, _ -> if (into != null) onChange(Editing.JoinConfirm(editing.person, into)) }
        is Editing.JoinConfirm -> PikoDialog(
            onDismissRequest = close,
            title = { Text(tr("并到「${editing.into.name}」？", "Merge into “${editing.into.name}”?", "「${editing.into.name}」に統合しますか？", "'${editing.into.name}'에 합칠까요?", "併到「${editing.into.name}」？")) },
            text = {
                Text(
                    tr(
                        "「${editing.person.name}」的 ${editing.person.videoIds.size} 个视频，还有以后新来的，都列在「${editing.into.name}」下面。网盘里的文件不动，可以在改动记录里撤回。",
                        "All videos of “${editing.person.name}”, also new ones, are listed under “${editing.into.name}”. Files stay where they are. You can undo this in the change log.",
                        "「${editing.person.name}」の動画は今後の分も「${editing.into.name}」に表示されます。ファイルは移動しません。変更履歴から元に戻せます。",
                        "'${editing.person.name}'의 동영상은 앞으로 추가되는 것까지 '${editing.into.name}' 아래에 표시됩니다. 파일은 그대로이며 변경 기록에서 되돌릴 수 있습니다.",
                        "「${editing.person.name}」的 ${editing.person.videoIds.size} 個影片，還有以後新來的，都列在「${editing.into.name}」下面。網盤裡的檔案不動，可以在改動記錄裡撤回。",
                    ),
                )
            },
            confirmButton = {
                PikoDialogConfirm(tr("并到一起", "Merge", "統合", "합치기", "併到一起"), onClick = {
                    close()
                    onJoined()
                    send(EditKind.JOIN, person = editing.person.id, into = editing.into.id)
                })
            },
            dismissButton = { Cancel(close) },
        )
        is Editing.Video -> ItemDetailsSheet(
            title = editing.file.name,
            headerIcon = { Icon(Icons.Outlined.Videocam, contentDescription = null, modifier = Modifier.padding(8.dp)) },
            actions = buildList {
                val from = editing.from
                add(SheetAction(Icons.Outlined.DriveFileMove, tr("归到另一个人", "Move to another person", "別の人物に移す", "다른 인물로 옮기기", "歸到另一個人"), { onChange(Editing.Put(editing.file, from, move = true)) }))
                if (from != null) {
                    add(SheetAction(Icons.Outlined.PersonAdd, tr("也算到另一个人", "Also list under another person", "別の人物にも追加", "다른 인물에도 추가", "也算到另一個人"), { onChange(Editing.Put(editing.file, from, move = false)) }))
                    add(SheetAction(Icons.Outlined.PersonRemove, tr("从「${from.name}」拿掉", "Remove from “${from.name}”", "「${from.name}」から外す", "'${from.name}'에서 빼기", "從「${from.name}」拿掉"), {
                        send(EditKind.TAKE, person = from.id, video = editing.file.id)
                    }))
                }
            },
            onDismiss = close,
        )
        is Editing.Put -> PersonPicker(
            title = if (editing.move) tr("归到谁", "Move to", "移す先", "옮길 인물", "歸到誰") else tr("也算到谁", "Also list under", "追加先", "추가할 인물", "也算到誰"),
            people = index.people.filter { it.id != editing.from?.id },
            allowNew = true,
            onDismiss = close,
        ) { into, name ->
            // 刚新建的人电脑还不认得编号，按名字归
            val known = into?.takeIf { !it.isDraft }
            send(EditKind.PUT, person = if (editing.move) editing.from?.id.orEmpty() else "", into = known?.id.orEmpty(), name = if (known == null) name else "", video = editing.file.id)
        }
        Editing.Log -> EditLog(data, index, close) { onChange(Editing.Undo(it)) }
        is Editing.Undo -> PikoDialog(
            onDismissRequest = close,
            title = { Text(tr("撤回这条？", "Undo this change?", "この変更を元に戻しますか？", "이 변경을 되돌릴까요?", "撤回這條？")) },
            text = { Text(tr("${describe(editing.edit)}。电脑读到以后变回去，后来的改动不受影响。", "${describe(editing.edit)}. It is undone once the computer reads it; later changes stay.", "${describe(editing.edit)}。パソコンが読み取ると元に戻ります。後の変更は残ります。", "${describe(editing.edit)}. 컴퓨터가 읽으면 되돌아가며 이후 변경은 유지됩니다.", "${describe(editing.edit)}。電腦讀到以後變回去，後來的改動不受影響。")) },
            confirmButton = {
                PikoDialogConfirm(tr("撤回", "Undo", "元に戻す", "되돌리기", "撤回"), onClick = {
                    close()
                    send(EditKind.UNDO, undo = editing.edit.id)
                })
            },
            dismissButton = { Cancel(close) },
        )
    }
}

private fun sentNotice(): String = tr("已改，电脑一两分钟内读到", "Changed. The computer reads it within a minute or two", "変更しました。パソコンが1～2分で読み取ります", "변경했습니다. 컴퓨터가 1~2분 안에 읽습니다", "已改，電腦一兩分鐘內讀到")

@Composable
private fun Cancel(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) }
}

@Composable
private fun RenameDialog(index: PeopleIndex, person: Person, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var text by remember { mutableStateOf(person.name) }
    val name = cleanPersonName(text)
    val fits = name != null && folderName(PeopleEdit("0".repeat(12), 1_800_000_000, EditKind.NAME, person = person.id, name = name)) != null
    val taken = index.people.any { it.id != person.id && it.name == name }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("改名", "Rename", "名前を変更", "이름 변경", "改名")) },
        text = {
            PikoTextField(
                value = text,
                onValueChange = { text = it },
                label = tr("名字", "Name", "名前", "이름", "名字"),
                isError = text.isNotBlank() && !fits,
                supportingText = when {
                    text.isNotBlank() && !fits -> tr("太长了", "Too long", "長すぎます", "너무 깁니다", "太長了")
                    taken -> tr("已有这个人，会并到一起", "This person exists; they will be merged", "同名の人物に統合されます", "같은 인물이 있어 합쳐집니다", "已有這個人，會併到一起")
                    else -> tr("只改显示，不动网盘里的文件夹", "Only the display changes, not the drive", "表示だけが変わります", "표시만 바뀝니다", "只改顯示，不動網盤裡的資料夾")
                },
            )
        },
        confirmButton = {
            PikoDialogConfirm(tr("保存", "Save", "保存", "저장", "儲存"), onClick = { name?.let(onRename) }, enabled = fits && name != person.name)
        },
        dismissButton = { Cancel(onDismiss) },
    )
}

/** 选一个人。[allowNew] 时没有这个名字可以新建；选中的是新建时第一个参数是 null。 */
@Composable
private fun PersonPicker(title: String, people: List<Person>, allowNew: Boolean, onDismiss: () -> Unit, onPick: (Person?, String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = remember(people, query) { arrangePeople(people, query) }
    val name = cleanPersonName(query)
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!sheet.isSideSheet) Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2)
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                label = { Text(if (allowNew) tr("找人物，或写一个新名字", "Find, or type a new name", "検索または新しい名前", "찾기 또는 새 이름", "找人物，或寫一個新名字") else tr("找人物", "Find a person", "人物を検索", "인물 찾기", "找人物")) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            val new = name?.takeIf { allowNew && people.none { person -> person.name == it } }
            if (new != null) {
                item(key = "new") {
                    PickRow(Icons.Outlined.PersonAdd, tr("新人物「$new」", "New person “$new”", "新しい人物「$new」", "새 인물 '$new'", "新人物「$new」"), "") { sheet.hideThen { onPick(null, new) } }
                }
            }
            items(shown, key = { it.id }) { person ->
                PickRow(Icons.Outlined.Person, person.name, "${person.videoIds.size}") { sheet.hideThen { onPick(person, person.name) } }
            }
        }
    }
}

@Composable
private fun PickRow(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, end: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(end, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 等电脑读的在前，然后是电脑读到过的。已生效的点一下可以撤回。 */
@Composable
private fun EditLog(data: ViewerData, index: PeopleIndex, onDismiss: () -> Unit, onUndo: (DoneEdit) -> Unit) {
    val pending by data.edits.pending.collectAsStateWithLifecycle()
    val done = index.edits.orEmpty()
    val known = remember(done) { done.mapTo(mutableSetOf()) { it.id } }
    val waiting = pending.filter { it.id !in known }.reversed()
    val title = tr("改动记录", "Change log", "変更履歴", "변경 기록", "改動記錄")
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp)) {
            if (!sheet.isSideSheet) Text(title, style = MaterialTheme.typography.titleMedium)
            Note(
                if (waiting.isEmpty() && done.isEmpty()) tr("还没有改过", "No changes yet", "変更はありません", "변경 없음", "還沒有改過")
                else tr("已生效的点一下可以撤回；只记最近 100 条", "Tap an applied change to undo it. The last 100 are kept", "適用済みをタップで元に戻せます（最近 100 件）", "적용된 항목을 눌러 되돌릴 수 있습니다(최근 100개)", "已生效的點一下可以撤回；只記最近 100 條"),
            )
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(vertical = 8.dp)) {
            items(waiting, key = { it.id }) { edit ->
                PickRow(Icons.Outlined.History, describe(edit), tr("等电脑读", "Waiting", "待機中", "대기 중", "等電腦讀")) {}
            }
            items(done.filter { it.kind != EditKind.UNDO && it.id !in waiting.map { w -> w.id } }, key = { "done-${it.id}" }) { edit ->
                PickRow(Icons.Outlined.Edit, describe(edit), edit.state.label) { if (edit.canUndo) sheet.hideThen { onUndo(edit) } }
            }
        }
    }
}

private val DoneEdit.State.label: String
    get() = when (this) {
        DoneEdit.State.OK -> tr("已生效", "Applied", "適用済み", "적용됨", "已生效")
        DoneEdit.State.FAILED -> tr("没对上", "No match", "該当なし", "일치 없음", "沒對上")
        DoneEdit.State.UNDONE -> tr("已撤回", "Undone", "取り消し済み", "되돌림", "已撤回")
    }

private fun describe(edit: DoneEdit): String = describe(edit.kind, edit.from, edit.to)

private fun describe(edit: PeopleEdit): String = describe(edit.kind, edit.from, edit.to)

private fun describe(kind: EditKind, from: String, to: String): String = when (kind) {
    EditKind.NAME -> tr("改名：$from → $to", "Renamed: $from → $to", "名前変更：$from → $to", "이름 변경: $from → $to", "改名：$from → $to")
    EditKind.JOIN -> tr("合并：$from → $to", "Merged: $from → $to", "統合：$from → $to", "합침: $from → $to", "合併：$from → $to")
    EditKind.PUT -> when {
        from.isEmpty() -> tr("视频归到 $to", "Video listed under $to", "動画を $to に追加", "동영상을 $to 에 추가", "影片歸到 $to")
        else -> tr("视频：$from → $to", "Video: $from → $to", "動画：$from → $to", "동영상: $from → $to", "影片：$from → $to")
    }
    EditKind.TAKE -> tr("视频从 $from 拿掉", "Video removed from $from", "動画を $from から外す", "동영상을 $from 에서 뺌", "影片從 $from 拿掉")
    EditKind.PICTURE -> tr("海报", "Picture", "画像", "이미지", "海報")
    EditKind.UNDO -> tr("撤回一条", "Undo", "元に戻す", "되돌리기", "撤回一條")
}
