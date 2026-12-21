package dev.piko.ui.viewer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.ViewerInbox
import dev.piko.shared.viewer.ViewerSettings
import dev.piko.shared.viewer.ViewerWork
import dev.piko.shared.viewer.ViewerWrites
import dev.piko.shared.viewer.imports.Answer
import dev.piko.shared.viewer.imports.CloudItem
import dev.piko.shared.viewer.imports.ImportJob
import dev.piko.shared.viewer.imports.ImportOrganizer
import dev.piko.shared.viewer.imports.ImportProblem
import dev.piko.shared.viewer.imports.JobState
import dev.piko.shared.viewer.imports.PickedLinks
import dev.piko.shared.viewer.imports.findImportLinks
import dev.piko.shared.viewer.imports.importLinkKey
import dev.piko.shared.viewer.imports.importLinkName
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.ClipboardLinkDetection
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoSheet
import dev.piko.ui.platform.LocalPikoPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TICK = 30_000L
private const val CLIPBOARD_TICK = 1_000L
private const val SHOWN = 6

/** 下载整理的进度、需确认的导入，以及前台剪贴板检测。 */
@Composable
internal fun WorkHost(
    work: ViewerWork,
    settings: ViewerSettings,
    account: String,
    onShareLink: (String) -> Unit,
    videoPlaying: () -> Boolean,
) {
    val services = LocalPikoServices.current
    val platform = LocalPikoPlatform.current
    val jobs by work.imports.flow.collectAsStateWithLifecycle()
    val incoming by ViewerInbox.waiting.collectAsStateWithLifecycle()
    val wrong by ViewerInbox.problem.collectAsStateWithLifecycle()
    val choices by settings.flow.collectAsStateWithLifecycle()
    val workspaceClipboard by services.preferences.autoDetectClipboardLinksFlow.collectAsStateWithLifecycle(initialValue = false)
    val ios = dev.piko.ui.theme.LocalAppearance.current.iosUnified
    val canImport = choices.writes != ViewerWrites.VIEW
    // 仅通知前台会话中看到的状态变化，避免重开应用时重复提示历史记录。
    if (ios) LaunchedEffect(work, account) {
        var previous = work.imports.flow.value.associate { it.id to it.state }
        work.imports.flow.collect { current ->
            val finished = current.filter { job ->
                job.id in previous && previous[job.id] != job.state &&
                    (job.state == JobState.DONE || job.state == JobState.FAILED)
            }
            previous = current.associate { it.id to it.state }
            if (finished.isNotEmpty() && services.clientManager.currentClient.value?.account == account) {
                services.postAppNotice(finished.joinToString("\n", limit = 3) { it.status })
            }
        }
    }
    val detectImports = choices.clipboard && canImport
    val detectShares = workspaceClipboard && choices.writes == ViewerWrites.ALL
    val isVideoPlaying by rememberUpdatedState(videoPlaying)
    val offerShareLink by rememberUpdatedState(onShareLink)
    // 原生播放器盖住主界面时，仍按 App 是否在前台和视频是否播放来决定。
    LaunchedEffect(platform, work, account, detectImports, detectShares) {
        if (!detectImports && !detectShares) return@LaunchedEffect
        if (detectImports) work.imports.open(account)
        while (true) {
            if (!isVideoPlaying()) {
                platform.changedClipboardText()?.let { text ->
                    if (detectImports) ViewerInbox.offerCopied(text)
                    if (detectShares) {
                        ClipboardLinkDetection.session.detect(text, sharesOnly = true)?.let(offerShareLink)
                    }
                }
            }
            delay(CLIPBOARD_TICK)
        }
    }
    LaunchedEffect(work) {
        while (true) {
            if (work.imports.waiting) work.detached { work.imports.tick() }
            delay(TICK)
        }
    }
    if (canImport) jobs.firstOrNull { it.state == JobState.ASKING && it.question != null }?.let { job ->
        AskDialog(job) { answer ->
            work.detached {
                work.imports.answer(job.id, answer)
                work.imports.tick()
            }
        }
    }
    if (incoming.isNotEmpty() && !canImport) {
        LaunchedEffect(incoming) {
            ViewerInbox.clear()
            services.postAppNotice("当前网盘权限不允许导入视频")
        }
    } else if (incoming.isNotEmpty()) {
        PikoDialog(
            onDismissRequest = { ViewerInbox.clear() },
            title = { Text(tr("导入 ${incoming.size} 个下载？", "Import ${incoming.size} downloads?", "${incoming.size} 件を取り込みますか？", "${incoming.size}개를 가져올까요?", "匯入 ${incoming.size} 個下載？")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val names = incoming.map { link -> importLinkName(link).ifEmpty { importLinkKey(link).take(24) } }
                    Text(names.take(SHOWN).joinToString("\n") + if (names.size > SHOWN) "\n…" else "", style = MaterialTheme.typography.bodySmall)
                    Text(tr("交给 PikPak 下载，手机关了也继续；下好以后打开应用会自动整理。", "PikPak downloads them, also when the phone is off. They are sorted when the app is opened.", "PikPak がダウンロードし、アプリを開くと整理します。", "PikPak이 내려받고 앱을 열면 정리합니다.", "交給 PikPak 下載，手機關了也繼續；下好以後打開應用會自動整理。"))
                }
            },
            confirmButton = {
                PikoDialogConfirm(tr("导入", "Import", "取り込む", "가져오기", "匯入"), onClick = {
                    ViewerInbox.clear()
                    work.detached {
                        val (failed, notice) = submit(work, incoming)
                        if (services.clientManager.currentClient.value?.account == account && failed.isNotEmpty()) {
                            ViewerInbox.offer(failed.joinToString("\n"))
                        }
                        services.postAppNotice(notice)
                    }
                })
            },
            dismissButton = { TextButton(onClick = { ViewerInbox.clear() }) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
        )
    }
    LaunchedEffect(wrong) {
        wrong?.let {
            services.postAppNotice(it)
            ViewerInbox.dismissProblem(it)
        }
    }
}

/** 交没交成，说给人听的话。 */
private suspend fun submit(work: ViewerWork, links: List<String>): Pair<List<String>, String> = try {
    val done = work.imports.submit(links)
    val failedCount = done.failed.size
    done.failed.map { it.link } to if (failedCount > 0) {
        val summary = tr("已提交到 PikPak ${done.added} 个，失败 $failedCount 个", "${done.added} submitted to PikPak, $failedCount failed", "PikPak に ${done.added} 件送信、失敗 $failedCount 件", "PikPak에 ${done.added}개 제출, ${failedCount}개 실패", "已提交到 PikPak ${done.added} 個，失敗 $failedCount 個")
        val reason = done.failed.firstNotNullOfOrNull {
            when (val error = it.error) {
                is ImportProblem -> error.message
                is dev.piko.shared.viewer.ViewOnlyException -> error.errorDescription
                else -> null
            }
        }
        listOfNotNull(summary, reason).joinToString("\n")
    } else {
        tr("已提交到 PikPak ${done.added} 个", "${done.added} submitted to PikPak", "PikPak に ${done.added} 件送信", "PikPak에 ${done.added}개 제출", "已提交到 PikPak ${done.added} 個")
    }
} catch (e: CancellationException) {
    throw e
} catch (e: ImportProblem) {
    links to e.message.orEmpty()
} catch (e: dev.piko.shared.viewer.ViewOnlyException) {
    links to (e.errorDescription ?: tr("没提交成", "Not submitted", "送信できませんでした", "제출하지 못했습니다", "沒提交成"))
} catch (_: Exception) {
    links to tr("没提交成，稍后再试", "Not submitted. Try again later", "送信できませんでした", "제출하지 못했습니다", "沒提交成，稍後再試")
}

/** 挑完文件说给人听的话。 */
private fun pickedText(got: PickedLinks): String {
    val bad = got.bad.take(3).joinToString("、") + if (got.bad.size > 3) "…" else ""
    return when {
        got.links.isEmpty() -> tr("选的文件里没有种子或下载链接：$bad", "No torrents or download links found: $bad", "トレントやダウンロードリンクがありません：$bad", "토렌트나 다운로드 링크가 없습니다: $bad", "選的檔案裡沒有種子或下載連結：$bad")
        got.bad.isEmpty() -> tr("读出 ${got.links.size} 个，点提交", "${got.links.size} found, tap Submit", "${got.links.size} 件、送信をタップ", "${got.links.size}개, 제출을 누르세요", "讀出 ${got.links.size} 個，點提交")
        else -> tr("读出 ${got.links.size} 个，${got.bad.size} 个读不出：$bad", "${got.links.size} found, ${got.bad.size} unreadable: $bad", "${got.links.size} 件、読めない ${got.bad.size} 件：$bad", "${got.links.size}개, 읽지 못함 ${got.bad.size}개: $bad", "讀出 ${got.links.size} 個，${got.bad.size} 個讀不出：$bad")
    }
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
    val jobs by work.imports.flow.collectAsStateWithLifecycle()
    var text by remember { mutableStateOf("") }
    var opened by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val links = remember(text) { findImportLinks(text) }
    val title = tr("导入视频", "Import videos", "動画を取り込む", "영상 가져오기", "匯入影片")
    LaunchedEffect(work) { work.detached { work.imports.tick() } }
    val sheetVisible = dev.piko.ui.LocalImportSheetVisible.current
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!sheet.isSideSheet) Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (sheetVisible != null) TextButton(onClick = onDismiss) {
                    Text(tr("关闭", "Close", "閉じる", "닫기", "關閉"))
                }
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(tr("粘贴磁力或 ED2K 链接", "Paste magnet or ED2K links", "マグネットまたは ED2K リンクを貼り付け", "마그넷 또는 ED2K 링크 붙여넣기", "貼上磁力或 ED2K 連結")) },
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = links.isNotEmpty(),
                onClick = {
                    val sending = links
                    text = ""
                    work.detached {
                        val (failed, said) = submit(work, sending)
                        if (failed.isNotEmpty()) {
                            val current = findImportLinks(text).mapTo(HashSet(), ::importLinkKey)
                            text = (listOf(text) + failed.filter { current.add(importLinkKey(it)) }).filter { it.isNotBlank() }.joinToString("\n")
                        }
                        services.postAppNotice(said)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (links.isEmpty()) tr("提交", "Submit", "送信", "제출", "提交") else tr("提交 ${links.size} 个", "Submit ${links.size}", "${links.size} 件を送信", "${links.size}개 제출", "提交 ${links.size} 個")) }
            if (work.canPickFiles) {
                OutlinedButton(
                    enabled = !picking,
                    onClick = {
                        picking = true
                        scope.launch {
                            try {
                                val got = work.pickLinks() ?: return@launch
                                if (got.links.isNotEmpty()) text = listOf(text.trim(), got.links.joinToString("\n")).filter { it.isNotEmpty() }.joinToString("\n")
                                services.postAppNotice(pickedText(got))
                            } finally {
                                picking = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text(tr("选择种子或链接文本", "Choose torrents or link text files", "トレントまたはリンクのテキストを選択", "토렌트 또는 링크 텍스트 선택", "選擇種子或連結文字檔"))
                }
            }
            Note(tr("可以粘贴多条链接，也可以选择 .torrent 或含链接的 .txt 文件。", "Paste multiple links, or choose .torrent or .txt files containing links.", "複数のリンクを貼り付けるか、.torrent やリンク入りの .txt を選べます。", "여러 링크를 붙여넣거나 .torrent 또는 링크가 담긴 .txt를 선택하세요.", "可以貼上多條連結，也可以選擇 .torrent 或含連結的 .txt 檔案。"))
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                items(jobs, key = { it.id }) { job -> JobRow(job) { opened = job.id } }
            }
            if (sheetVisible != null) {
                DisposableEffect(sheetVisible) {
                    sheetVisible.value = true
                    onDispose { sheetVisible.value = false }
                }
                androidx.compose.material3.SnackbarHost(
                    dev.piko.ui.LocalRootSnackbar.current, Modifier.align(androidx.compose.ui.Alignment.BottomCenter),
                )
            }
        }
    }
    jobs.firstOrNull { it.id == opened }?.let { job ->
        JobDialog(
            job = job,
            onDismiss = { opened = null },
            onRetry = {
                opened = null
                work.detached {
                    work.imports.retry(job.id)
                    work.imports.tick()
                }
            },
            onForget = {
                opened = null
                work.detached { work.imports.forget(job.id) }
            },
            onStop = {
                opened = null
                work.detached {
                    try {
                        work.imports.stop(job.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        services.postAppNotice(tr("停止导入失败，请重试", "Could not stop the import. Try again.", "取り込みを停止できませんでした", "가져오기를 중지하지 못했습니다", "停止匯入失敗，請重試"))
                    }
                }
            },
        )
    }
}

private val ImportJob.title: String get() = name.ifEmpty { magnet.take(60) }

private val ImportJob.status: String
    get() = when (state) {
        JobState.DOWNLOADING -> tr("下载中 $progress%", "Downloading $progress%", "ダウンロード中 $progress%", "다운로드 중 $progress%", "下載中 $progress%")
        JobState.ORGANIZING -> if (stopRequested) {
            tr("正在停止整理…", "Stopping sorting…", "整理を停止中…", "정리 중지 중…", "正在停止整理…")
        } else message.ifEmpty { tr("等着整理", "Waiting to be sorted", "整理待ち", "정리 대기", "等著整理") }
        JobState.ASKING -> tr("要你选", "Needs your choice", "選択が必要", "선택 필요", "要你選")
        JobState.DONE -> summary()
        JobState.STOPPED -> tr("已停止", "Stopped", "停止済み", "중지됨", "已停止")
        JobState.FAILED -> message.ifEmpty { tr("失败", "Failed", "失敗", "실패", "失敗") }
    }

private fun ImportJob.summary(): String = listOfNotNull(
    if (report.placed.isEmpty()) tr("片库未新增文件", "No files added to library", "ライブラリへの追加はありません", "라이브러리에 추가된 파일이 없습니다", "片庫未新增檔案")
    else tr("已整理 ${report.placed.size} 个", "${report.placed.size} placed", "${report.placed.size} 件配置", "${report.placed.size}개 배치", "放好 ${report.placed.size}"),
    report.replaced.size.takeIf { it > 0 }?.let { tr("换掉 $it", "$it replaced", "$it 件置換", "$it 교체", "換掉 $it") },
    report.dups.size.takeIf { it > 0 }?.let { tr("完全重复 $it", "$it exact duplicates", "完全重複 $it", "완전 중복 $it", "完全重複 $it") },
    report.kept.size.takeIf { it > 0 }?.let { tr("保留旧版 $it", "$it existing versions kept", "既存版保持 $it", "기존 버전 유지 $it", "保留舊版 $it") },
    report.confirm.size.takeIf { it > 0 }?.let { tr("要看 $it", "$it to check", "要確認 $it", "확인 $it", "要看 $it") },
).joinToString(", ")

@Composable
private fun JobRow(job: ImportJob, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val icon = when (job.state) {
            JobState.DONE -> if (job.report.placed.isEmpty()) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle
            JobState.FAILED -> Icons.Outlined.ErrorOutline
            JobState.ASKING -> Icons.AutoMirrored.Outlined.HelpOutline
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
private fun JobDialog(job: ImportJob, onDismiss: () -> Unit, onRetry: () -> Unit, onForget: () -> Unit, onStop: () -> Unit) {
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(job.status, maxLines = 3) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(job.title, style = MaterialTheme.typography.bodySmall)
                val r = job.report
                if (job.state != JobState.DONE && job.report.placed.isNotEmpty()) {
                    Text(job.summary(), style = MaterialTheme.typography.titleSmall)
                }
                if (job.state == JobState.ORGANIZING || job.state == JobState.ASKING) {
                    Note(tr("待执行步骤 ${job.pending.size}，已记录的步骤可在重启后续做。", "${job.pending.size} pending steps; recorded steps can resume after restart.", "未実行 ${job.pending.size} 件。再起動後に再開できます。", "대기 단계 ${job.pending.size}개. 재시작 후 이어서 진행합니다.", "待執行步驟 ${job.pending.size}，已記錄的步驟可在重啟後續做。"))
                }
                Note(tr("番号按厂牌存放，人物只由索引显示。移出的文件进入待删除目录。", "Code videos are stored by label, people are index-only. Removed files go to the holding folder.", "品番はメーカー別、人物は索引のみ。移動先は保留フォルダー。", "번호 영상은 제작사별로 저장하고 인물은 색인만 사용합니다. 이동 파일은 보류 폴더에 둡니다.", "番號按廠牌存放，人物只由索引顯示。移出的檔案進入待刪除資料夾。"))
                r.placed.forEach { Note("→ ${it.dest}/${it.name}") }
                r.replaced.forEach {
                    Note(tr("新版本：${it.new}", "New version: ${it.new}", "新バージョン：${it.new}", "새 버전: ${it.new}", "新版本：${it.new}"))
                    Note(tr("换下：${it.old.joinToString()}", "Replaced: ${it.old.joinToString()}", "置換：${it.old.joinToString()}", "교체: ${it.old.joinToString()}", "換下：${it.old.joinToString()}"))
                }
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
            when (job.state) {
                JobState.DOWNLOADING, JobState.ORGANIZING, JobState.ASKING -> TextButton(enabled = !job.stopRequested, onClick = onStop) {
                    Text(tr("停止导入", "Stop import", "取り込みを停止", "가져오기 중지", "停止匯入"))
                }
                JobState.DONE, JobState.FAILED, JobState.STOPPED -> TextButton(onClick = onForget) {
                    Text(tr("从列表去掉", "Remove from list", "一覧から削除", "목록에서 제거", "從列表去掉"))
                }
            }
        },
    )
}

// ---- TPDB 密钥 ----

@Composable
internal fun TpdbDialog(work: ViewerWork, onDismiss: () -> Unit) {
    val services = LocalPikoServices.current
    val key = rememberTextFieldState()
    fun query() {
        onDismiss()
        services.postAppNotice(tr("正在查询 TPDB 出演者", "Looking up performers on TPDB", "TPDB で出演者を検索中", "TPDB 출연자 검색 중", "正在查詢 TPDB 出演者"))
        work.detached { services.postAppNotice(work.queryTpdb()) }
    }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("TPDB 密钥", "TPDB key", "TPDB キー", "TPDB 키", "TPDB 密鑰")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Note(tr("查询「欧美片商」目录中尚未归到人物的视频。密钥存在本机钥匙串，留空保存会移除。", "Looks up unassigned videos in the Western studios folder. The key stays in this device's keychain. Save an empty key to remove it.", "欧米スタジオの未分類作品を検索します。キーはこの端末のキーチェーンに保存され、空欄で保存すると削除されます。", "서양 제작사 폴더의 미분류 동영상을 검색합니다. 키는 이 기기의 키체인에 저장되며 비워 저장하면 삭제됩니다.", "查詢「歐美片商」目錄中尚未歸到人物的影片。密鑰存在本機鑰匙圈，留空儲存會移除。"))
                OutlinedSecureTextField(state = key, label = { Text(tr("密钥", "Key", "キー", "키", "密鑰")) }, modifier = Modifier.fillMaxWidth())
                if (work.tpdb.ready) {
                    TextButton(onClick = ::query) {
                        Text(tr("用已保存的密钥查询", "Look up with saved key", "保存済みのキーで検索", "저장된 키로 검색", "用已儲存的密鑰查詢"))
                    }
                }
            }
        },
        confirmButton = {
            PikoDialogConfirm(tr("保存", "Save", "保存", "저장", "儲存"), onClick = {
                val value = key.text.toString().trim()
                if (!work.setTpdbKey(value)) {
                    services.postAppNotice(tr("没有保存 TPDB 密钥，请检查钥匙串", "Could not save the TPDB key to the keychain", "TPDB キーをキーチェーンに保存できませんでした", "TPDB 키를 키체인에 저장하지 못했습니다", "未能將 TPDB 密鑰儲存到鑰匙圈"))
                } else if (value.isEmpty()) {
                    onDismiss()
                } else {
                    query()
                }
            })
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
    )
}
