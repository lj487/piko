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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.AlikeGroup
import dev.piko.shared.viewer.AlikeKind
import dev.piko.shared.viewer.Copy
import dev.piko.shared.viewer.DuplicateProgress
import dev.piko.shared.viewer.SameCode
import dev.piko.shared.viewer.ViewerInbox
import dev.piko.shared.viewer.ViewerWork
import dev.piko.shared.viewer.imports.Answer
import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.ImportJob
import dev.piko.shared.viewer.imports.ImportOrganizer
import dev.piko.shared.viewer.imports.ImportProblem
import dev.piko.shared.viewer.imports.JobState
import dev.piko.shared.viewer.imports.findMagnets
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TICK = 30_000L

/** 应用开着时，下载的进度和整理隔一会儿看一次；要问的弹出来；别处送来的磁力问一句再提交。 */
@Composable
internal fun WorkHost(work: ViewerWork) {
    val services = LocalPikoServices.current
    val jobs by work.imports.flow.collectAsStateWithLifecycle()
    val incoming by ViewerInbox.waiting.collectAsStateWithLifecycle()
    val wrong by ViewerInbox.problem.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    LaunchedEffect(work) {
        while (true) {
            if (work.imports.waiting) work.imports.tick()
            delay(TICK)
        }
    }
    jobs.firstOrNull { it.state == JobState.ASKING && it.question != null }?.let { job ->
        AskDialog(job) { answer ->
            scope.launch {
                work.imports.answer(job.id, answer)
                work.imports.tick()
            }
        }
    }
    if (incoming.isNotEmpty()) {
        PikoDialog(
            onDismissRequest = { ViewerInbox.clear() },
            title = { Text(tr("导入 ${incoming.size} 个下载？", "Import ${incoming.size} downloads?", "${incoming.size} 件を取り込みますか？", "${incoming.size}개를 가져올까요?", "匯入 ${incoming.size} 個下載？")) },
            text = { Text(tr("交给 PikPak 下载，手机关了也继续；下好以后打开应用会自动整理。", "PikPak downloads them, also when the phone is off. They are sorted when the app is opened.", "PikPak がダウンロードし、アプリを開くと整理します。", "PikPak이 내려받고 앱을 열면 정리합니다.", "交給 PikPak 下載，手機關了也繼續；下好以後打開應用會自動整理。")) },
            confirmButton = {
                PikoDialogConfirm(tr("导入", "Import", "取り込む", "가져오기", "匯入"), onClick = {
                    ViewerInbox.clear()
                    scope.launch { services.postAppNotice(submit(work, incoming)) }
                })
            },
            dismissButton = { TextButton(onClick = { ViewerInbox.clear() }) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
        )
    }
    LaunchedEffect(wrong) {
        wrong?.let {
            services.postAppNotice(it)
            ViewerInbox.clear()
        }
    }
}

private suspend fun submit(work: ViewerWork, magnets: List<String>): String = try {
    val done = work.imports.submit(magnets)
    if (done.repeated == 0) {
        tr("已提交 ${done.added} 个", "${done.added} submitted", "${done.added} 件を送信", "${done.added}개 제출", "已提交 ${done.added} 個")
    } else {
        tr("已提交 ${done.added} 个，${done.repeated} 个以前交过", "${done.added} submitted, ${done.repeated} known", "${done.added} 件を送信、${done.repeated} 件は送信済み", "${done.added}개 제출, ${done.repeated}개는 이미 제출", "已提交 ${done.added} 個，${done.repeated} 個以前交過")
    }
} catch (e: CancellationException) {
    throw e
} catch (e: ImportProblem) {
    e.message.orEmpty()
} catch (e: dev.piko.shared.viewer.ViewOnlyException) {
    e.errorDescription ?: tr("没提交成", "Not submitted", "送信できませんでした", "제출하지 못했습니다", "沒提交成")
} catch (_: Exception) {
    tr("没提交成，稍后再试", "Not submitted. Try again later", "送信できませんでした", "제출하지 못했습니다", "沒提交成，稍後再試")
}

/** 时长、分辨率、大小，不知道的不写。 */
internal fun details(duration: Double, width: Int, height: Int, size: Long): String = listOfNotNull(
    ImportOrganizer.sizeText(size),
    if (width > 0 && height > 0) "${width}×$height" else null,
    if (duration > 0) clock(duration) else null,
).joinToString(" · ")

private fun clock(seconds: Double): String {
    val s = seconds.toLong()
    fun two(n: Long) = n.toString().padStart(2, '0')
    return "${s / 3600}:${two(s / 60 % 60)}:${two(s % 60)}"
}

private fun details(item: CloudItem) = details(item.duration, item.width, item.height, item.size)

/** 库里已有同一集、内容不一样：留哪个。不选不动。 */
@Composable
private fun AskDialog(job: ImportJob, onAnswer: (Answer) -> Unit) {
    val asked = job.question ?: return
    var hidden by remember(job.id, asked.videoId) { mutableStateOf(false) }
    if (hidden) return
    PikoDialog(
        onDismissRequest = { hidden = true },
        title = {
            Text(
                if (asked.code.isEmpty()) tr("库里好像已经有了，留哪个？", "This may already be in the library. Keep which?", "既にあるようです。どれを残しますか？", "이미 있는 것 같습니다. 무엇을 남길까요?", "庫裡好像已經有了，留哪個？")
                else tr("${asked.code} 已经有了，留哪个？", "${asked.code} is already there. Keep which?", "${asked.code} は既にあります。どれを残しますか？", "${asked.code}이(가) 이미 있습니다. 무엇을 남길까요?", "${asked.code} 已經有了，留哪個？"),
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Labelled(tr("新下的", "New", "新しい方", "새 파일", "新下的"), asked.video.name, details(asked.video))
                asked.existing.forEach { Labelled(tr("库里的", "In the library", "既存", "기존", "庫裡的"), "${it.path}/${it.item.name}", details(it.item)) }
                Note(tr("不留的移到 /_待删除，不永久删除。", "The other goes to /_待删除, nothing is deleted for good.", "残さない方は /_待删除 に移します。", "남기지 않는 것은 /_待删除로 옮깁니다.", "不留的移到 /_待删除，不永久刪除。"))
            }
        },
        confirmButton = { PikoDialogConfirm(tr("留新的", "Keep new", "新しい方", "새 파일", "留新的"), onClick = { onAnswer(Answer.NEW) }) },
        dismissButton = {
            Row {
                TextButton(onClick = { onAnswer(Answer.BOTH) }) { Text(tr("都留", "Both", "両方", "둘 다", "都留")) }
                TextButton(onClick = { onAnswer(Answer.OLD) }) { Text(tr("留旧的", "Keep old", "既存の方", "기존 파일", "留舊的")) }
            }
        },
    )
}

@Composable
private fun Labelled(label: String, name: String, more: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(name, style = MaterialTheme.typography.bodyMedium)
        Text(more, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ---- 导入整理 ----

@Composable
internal fun ImportPanel(work: ViewerWork, onDismiss: () -> Unit) {
    val services = LocalPikoServices.current
    val scope = rememberCoroutineScope()
    val jobs by work.imports.flow.collectAsStateWithLifecycle()
    var text by remember { mutableStateOf("") }
    var opened by remember { mutableStateOf<String?>(null) }
    val magnets = remember(text) { findMagnets(text) }
    val title = tr("导入整理", "Import", "取り込み", "가져오기", "匯入整理")
    LaunchedEffect(work) { work.imports.tick() }
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!sheet.isSideSheet) Text(title, style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(tr("粘贴磁力链接，可以好几条", "Paste magnet links", "マグネットリンクを貼り付け", "마그넷 링크 붙여넣기", "貼上磁力連結，可以好幾條")) },
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = magnets.isNotEmpty(),
                onClick = {
                    val sending = magnets
                    text = ""
                    scope.launch { services.postAppNotice(submit(work, sending)) }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (magnets.isEmpty()) tr("提交", "Submit", "送信", "제출", "提交") else tr("提交 ${magnets.size} 个", "Submit ${magnets.size}", "${magnets.size} 件を送信", "${magnets.size}개 제출", "提交 ${magnets.size} 個")) }
            Note(tr("浏览器里点磁力、在“文件”里用 Piko 打开 .torrent 也可以。", "You can also tap a magnet link in the browser, or open a .torrent with Piko.", "ブラウザーのマグネットや .torrent も開けます。", "브라우저의 마그넷이나 .torrent도 열 수 있습니다.", "瀏覽器裡點磁力、在「檔案」裡用 Piko 打開 .torrent 也可以。"))
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            items(jobs, key = { it.id }) { job -> JobRow(job) { opened = job.id } }
        }
    }
    jobs.firstOrNull { it.id == opened }?.let { job ->
        JobDialog(
            job = job,
            onDismiss = { opened = null },
            onRetry = {
                opened = null
                scope.launch {
                    work.imports.retry(job.id)
                    work.imports.tick()
                }
            },
            onForget = {
                opened = null
                scope.launch { work.imports.forget(job.id) }
            },
        )
    }
}

private val ImportJob.title: String get() = name.ifEmpty { magnet.take(60) }

private val ImportJob.status: String
    get() = when (state) {
        JobState.DOWNLOADING -> tr("下载中 $progress%", "Downloading $progress%", "ダウンロード中 $progress%", "다운로드 중 $progress%", "下載中 $progress%")
        JobState.ORGANIZING -> message.ifEmpty { tr("等着整理", "Waiting to be sorted", "整理待ち", "정리 대기", "等著整理") }
        JobState.ASKING -> tr("要你选", "Needs your choice", "選択が必要", "선택 필요", "要你選")
        JobState.DONE -> summary()
        JobState.FAILED -> message.ifEmpty { tr("失败", "Failed", "失敗", "실패", "失敗") }
    }

private fun ImportJob.summary(): String = listOfNotNull(
    tr("放好 ${report.placed.size}", "${report.placed.size} placed", "${report.placed.size} 件配置", "${report.placed.size}개 배치", "放好 ${report.placed.size}"),
    report.replaced.size.takeIf { it > 0 }?.let { tr("换掉 $it", "$it replaced", "$it 件置換", "$it 교체", "換掉 $it") },
    (report.dups.size + report.kept.size).takeIf { it > 0 }?.let { tr("已有 $it", "$it already there", "$it 件は既存", "$it 이미 있음", "已有 $it") },
    report.confirm.size.takeIf { it > 0 }?.let { tr("要看 $it", "$it to check", "要確認 $it", "확인 $it", "要看 $it") },
).joinToString(" · ")

@Composable
private fun JobRow(job: ImportJob, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = when (job.state) {
            JobState.DONE -> Icons.Outlined.CheckCircle
            JobState.FAILED -> Icons.Outlined.ErrorOutline
            JobState.ASKING -> Icons.Outlined.HelpOutline
            else -> Icons.Outlined.CloudDownload
        }
        Icon(icon, contentDescription = null, tint = if (job.state == JobState.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(job.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
            Text(job.status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
            if (job.state == JobState.DOWNLOADING) LinearProgressIndicator(progress = { job.progress / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
    }
}

@Composable
private fun JobDialog(job: ImportJob, onDismiss: () -> Unit, onRetry: () -> Unit, onForget: () -> Unit) {
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(job.status, maxLines = 3) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(job.title, style = MaterialTheme.typography.bodySmall)
                val r = job.report
                r.placed.forEach { Note("→ ${it.dest}/${it.name}") }
                r.replaced.forEach { Note(tr("换下：${it.old.joinToString()}", "Replaced: ${it.old.joinToString()}", "置換：${it.old.joinToString()}", "교체: ${it.old.joinToString()}", "換下：${it.old.joinToString()}")) }
                r.dups.forEach { Note(tr("已有一样的：${it.where}", "Already there: ${it.where}", "既存：${it.where}", "이미 있음: ${it.where}", "已有一樣的：${it.where}")) }
                r.kept.forEach { Note(tr("留了旧的：${it.where}", "Kept the old one: ${it.where}", "既存を保持：${it.where}", "기존 유지: ${it.where}", "留了舊的：${it.where}")) }
                r.extras.forEach { Note(tr("没放（太小或样片）：${it.name}", "Not placed (small or sample): ${it.name}", "未配置：${it.name}", "배치 안 함: ${it.name}", "沒放（太小或樣片）：${it.name}")) }
                r.confirm.forEach { Note("· $it") }
                if (r.created.isNotEmpty()) Note(tr("新建文件夹：${r.created.joinToString()}", "New folders: ${r.created.joinToString()}", "新規フォルダー：${r.created.joinToString()}", "새 폴더: ${r.created.joinToString()}", "新建資料夾：${r.created.joinToString()}"))
                if (r.junk > 0) Note(tr("广告和杂项 ${r.junk} 个，在 /_待删除/导入", "${r.junk} junk files in /_待删除/导入", "不要ファイル ${r.junk} 件は /_待删除/导入", "불필요 파일 ${r.junk}개는 /_待删除/导入", "廣告和雜項 ${r.junk} 個，在 /_待删除/导入"))
            }
        },
        confirmButton = {
            if (job.state == JobState.FAILED) PikoDialogConfirm(tr("重试", "Retry", "再試行", "다시 시도", "重試"), onClick = onRetry) else PikoDialogConfirm(tr("好", "OK", "OK", "확인", "好"), onClick = onDismiss)
        },
        dismissButton = {
            if (job.state == JobState.DONE || job.state == JobState.FAILED) TextButton(onClick = onForget) { Text(tr("从列表去掉", "Remove from list", "一覧から削除", "목록에서 제거", "從列表去掉")) }
        },
    )
}

// ---- 查重 ----

@Composable
internal fun DuplicatePanel(work: ViewerWork, onDismiss: () -> Unit) {
    val state by work.duplicates.collectAsStateWithLifecycle()
    val alike by work.alike.collectAsStateWithLifecycle()
    var asking by remember { mutableStateOf<SameCode?>(null) }
    var kind by remember { mutableStateOf<AlikeKind?>(null) }
    var opened by remember { mutableStateOf<AlikeGroup?>(null) }
    val title = tr("查重", "Duplicates", "重複", "중복", "查重")
    LaunchedEffect(work) {
        if (work.duplicates.value.report == null) work.findDuplicates()
        work.loadAlike()
    }
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!sheet.isSideSheet) Text(title, style = MaterialTheme.typography.titleMedium)
            ChipRow {
                Chip(tr("完全一样、同一集", "Identical, same code", "同一・同品番", "동일, 같은 품번", "完全一樣、同一集"), kind == null) { kind = null }
                AlikeKind.entries.forEach { each ->
                    val count = alike.groups.count { it.kind == each }
                    Chip(if (count > 0) "${each.label} $count" else each.label, kind == each) { kind = each }
                }
            }
            kind.let { shown ->
                if (shown == null) DuplicateHead(state, onAgain = { work.findDuplicates() }, onMove = { work.moveSame() }) else AlikeHead(alike, shown) { work.loadAlike() }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            val shown = kind
            if (shown != null) {
                alikeRows(alike.groups.filter { it.kind == shown }) { opened = it }
                return@LazyColumn
            }
            val report = state.report
            items(report?.same.orEmpty(), key = { "s-${it.keep.row.id}" }) { group ->
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(tr("留 ", "Keep ", "残す ", "유지 ", "留 ") + group.keep.where, style = MaterialTheme.typography.bodyMedium)
                    group.extra.forEach { Note(tr("移 ", "Move ", "移動 ", "이동 ", "移 ") + it.where) }
                }
            }
            items(report?.unclear.orEmpty(), key = { "u-${it.code}-${it.part}" }) { group ->
                Row(Modifier.fillMaxWidth().clickable { asking = group }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Outlined.HelpOutline, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(group.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Text(tr("要你选", "Your choice", "選択", "선택", "要你選"), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    opened?.let { group -> AlikeSheet(work, group) { opened = null } }
    asking?.let { group ->
        KeepDialog(group, onDismiss = { asking = null }) { gone ->
            asking = null
            work.settle(group, gone)
        }
    }
}

private val SameCode.label: String
    get() = code + (if (part > 0) tr(" 第 $part 集", " part $part", " パート$part", " 파트 $part", " 第 $part 集") else "") + tr(" · ${copies.size} 份", " · ${copies.size} copies", " · ${copies.size} 件", " · ${copies.size}개", " · ${copies.size} 份")

@Composable
private fun DuplicateHead(state: DuplicateProgress, onAgain: () -> Unit, onMove: () -> Unit) {
    val report = state.report
    state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (state.moved > 0) Note(tr("已移走 ${state.moved} 个", "${state.moved} moved", "${state.moved} 件を移動", "${state.moved}개 이동", "已移走 ${state.moved} 個"))
    when {
        state.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
        report == null -> TextButton(onClick = onAgain) { Text(tr("再查一遍", "Check again", "再確認", "다시 확인", "再查一遍")) }
        report.same.isEmpty() && report.unclear.isEmpty() -> Note(tr("没有重复", "No duplicates", "重複なし", "중복 없음", "沒有重複"))
        else -> {
            val extra = report.same.sumOf { it.extra.size }
            if (extra > 0) {
                Button(onClick = onMove, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("把一样的 $extra 个移到待删除（${ImportOrganizer.sizeText(report.extraBytes)}）", "Move $extra identical files away (${ImportOrganizer.sizeText(report.extraBytes)})", "同一の $extra 件を移動（${ImportOrganizer.sizeText(report.extraBytes)}）", "동일한 ${extra}개 이동(${ImportOrganizer.sizeText(report.extraBytes)})", "把一樣的 $extra 個移到待刪除（${ImportOrganizer.sizeText(report.extraBytes)}）"))
                }
                Note(tr("指纹和大小都一样；留字幕全的、早存的，移到 /_待删除/重复。", "Same fingerprint and size. The one with more subtitles, then the older one, stays.", "指紋とサイズが同じ。字幕の多い方、古い方を残します。", "지문과 크기가 같음. 자막이 많은 것, 오래된 것을 남깁니다.", "指紋和大小都一樣；留字幕全的、早存的，移到 /_待删除/重复。"))
            }
            if (report.unclear.isNotEmpty()) Note(tr("下面 ${report.unclear.size} 组同一集、内容不一样，点开选留哪些。", "${report.unclear.size} groups below differ. Tap to choose what to keep.", "下の ${report.unclear.size} 組は内容が異なります。タップして選択。", "아래 ${report.unclear.size}개 그룹은 내용이 다릅니다. 눌러서 선택하세요.", "下面 ${report.unclear.size} 組同一集、內容不一樣，點開選留哪些。"))
        }
    }
}

@Composable
private fun KeepDialog(group: SameCode, onDismiss: () -> Unit, onDone: (List<Copy>) -> Unit) {
    val kept = remember(group) { mutableStateListOf<String>().also { list -> list += group.copies.map { it.row.id } } }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(group.label) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Note(tr("勾上的留着，没勾的移到 /_待删除/重复。", "Ticked ones stay, the rest go to /_待删除/重复.", "チェックした方を残します。", "선택한 것을 남깁니다.", "勾上的留著，沒勾的移到 /_待删除/重复。"))
                group.copies.forEach { copy ->
                    val on = copy.row.id in kept
                    Row(Modifier.fillMaxWidth().clickable { if (on) kept -= copy.row.id else kept += copy.row.id }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = on, onCheckedChange = { if (on) kept -= copy.row.id else kept += copy.row.id })
                        Column(Modifier.weight(1f)) {
                            Text(copy.where, style = MaterialTheme.typography.bodySmall)
                            Note(details(copy.row.duration, copy.row.width, copy.row.height, copy.row.size) + if (copy.subtitles.isEmpty()) "" else tr(" · 字幕 ${copy.subtitles.size}", " · ${copy.subtitles.size} subtitles", " · 字幕 ${copy.subtitles.size}", " · 자막 ${copy.subtitles.size}", " · 字幕 ${copy.subtitles.size}"))
                        }
                    }
                }
            }
        },
        confirmButton = { PikoDialogConfirm(tr("确定", "OK", "OK", "확인", "確定"), onClick = { onDone(group.copies.filter { it.row.id !in kept }) }, enabled = kept.isNotEmpty()) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
    )
}

// ---- TPDB 密钥 ----

@Composable
internal fun TpdbDialog(work: ViewerWork, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("TPDB 密钥", "TPDB key", "TPDB キー", "TPDB 키", "TPDB 密鑰")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Note(tr("填了才会给新的欧美片查出演者。只存在这台手机的钥匙串里；留空保存就是去掉。", "Needed to look up performers of new Western videos. Kept in this phone's keychain only. Save it empty to remove it.", "新しい欧米作品の出演者を調べるために使います。この端末のキーチェーンにのみ保存します。", "새 서양 동영상의 출연자를 찾는 데 씁니다. 이 기기의 키체인에만 저장됩니다.", "填了才會給新的歐美片查出演者。只存在這台手機的鑰匙圈裡；留空儲存就是去掉。"))
                OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(), label = { Text(tr("密钥", "Key", "キー", "키", "密鑰")) }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            PikoDialogConfirm(tr("保存", "Save", "保存", "저장", "儲存"), onClick = {
                work.setTpdbKey(text)
                onDismiss()
            })
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
    )
}
