package dev.piko.ui.viewer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.JasnaTaskList
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.newEditId
import dev.piko.ui.components.PikoDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.time.Clock

@Composable
internal fun JasnaTasksDialog(data: ViewerData, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var result by remember(data) { mutableStateOf<JasnaTaskList?>(null) }
    var sending by remember(data) { mutableStateOf(false) }
    var notice by remember(data) { mutableStateOf("") }
    var pending by remember(data) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var failed by remember(data) { mutableStateOf(false) }
    var attempt by remember(data) { mutableIntStateOf(0) }
    var busy by remember(data) { mutableStateOf(true) }
    LaunchedEffect(data, attempt) {
        busy = true
        failed = false
        try { result = data.jasnaTasks() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
        finally { busy = false }
    }
    PikoDialog(
        onDismissRequest = close,
        title = { Text(tr("电脑任务", "Computer tasks", "PC の処理", "PC 작업", "電腦任務")) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                if (busy) Text(tr("正在读取…", "Loading…", "読み込み中…", "읽는 중…", "正在讀取…"))
                else if (failed) Text(tr("读取失败，请重试", "Could not load; retry", "読み込み失敗", "읽기 실패", "讀取失敗，請重試"))
                if (failed && result != null) Note("以下为上一次读取的记录，暂不可发送控制指令。")
                result?.let { list ->
                    val rows = list.snapshots.flatMap { it.rows }
                    Text(tr("最近 ${list.snapshots.size} 个批次 · ${rows.size} 条任务", "${list.snapshots.size} recent batches · ${rows.size} jobs", "${list.snapshots.size} バッチ · ${rows.size} 件", "${list.snapshots.size} 배치 · ${rows.size} 작업", "最近 ${list.snapshots.size} 個批次 · ${rows.size} 條任務"))
                    val done = rows.count { it.stage == "done" }
                    val active = rows.count { it.state == "active" }
                    Text(tr("完成 $done · 最近活动 $active", "Done $done · Last active $active", "完了 $done · 前回稼働 $active", "완료 $done · 최근 작업 $active", "完成 $done · 最近活動 $active"))
                    if (list.snapshots.isEmpty()) Text(tr("尚无电脑同步记录", "No synced PC records", "同期記録なし", "동기화 기록 없음", "尚無電腦同步記錄"))
                    for (snapshot in list.snapshots) {
                        val minutes = ((Clock.System.now().toEpochMilliseconds() - snapshot.updatedAt) / 60_000).coerceAtLeast(0)
                        val total = snapshot.rows.size
                        val finished = snapshot.rows.count { it.stage == "done" }
                        Text(tr("批次 ${snapshot.batch.take(6)}：$finished/$total · $minutes 分钟前", "Batch ${snapshot.batch.take(6)}: $finished/$total · ${minutes}m ago", "バッチ ${snapshot.batch.take(6)}: $finished/$total · $minutes 分前", "배치 ${snapshot.batch.take(6)}: $finished/$total · $minutes 분 전", "批次 ${snapshot.batch.take(6)}：$finished/$total · $minutes 分鐘前"))
                        if (snapshot.requestState == "review_pending") Text(tr("等待本机审核", "Awaiting PC review", "PC の確認待ち", "PC 검토 대기", "等待本機審核"))
                        else if (snapshot.requestState == "accepted") Text(tr("本机已审核", "Approved on PC", "PC で承認済み", "PC 승인 완료", "本機已審核"))
                        val down = snapshot.rows.count { it.stage == "download" }
                        val render = snapshot.rows.count { it.stage == "render" }
                        val upload = snapshot.rows.count { it.stage == "upload" }
                        val check = snapshot.rows.count { it.stage == "reconcile" }
                        Text(tr("下载 $down · 处理 $render · 上传 $upload · 核验 $check", "Download $down · Process $render · Upload $upload · Verify $check", "取得 $down · 処理 $render · 送信 $upload · 確認 $check", "다운로드 $down · 처리 $render · 업로드 $upload · 확인 $check", "下載 $down · 處理 $render · 上傳 $upload · 核驗 $check"))
                        val control = snapshot.control
                        val key = "${snapshot.account}:${snapshot.worker}:${snapshot.batch}:${control?.approval}"
                        val waiting = pending[key]?.let { order -> (control?.ack ?: "") < order } == true
                        if (control != null && control.paused) Text(tr("远程暂停已确认（本地暂停独立）", "Remote pause confirmed (local pause is separate)", "遠隔停止確認済み", "원격 일시정지 확인", "遠端暫停已確認"))
                        if (waiting) Text(tr("请求已发送，等待电脑回执", "Request sent; awaiting PC acknowledgement", "PC の応答待ち", "PC 응답 대기", "請求已發送，等待電腦回執"))
                        if (!busy && !failed && control?.enabled == true && minutes < 10 && finished < total) {
                            TextButton(enabled = !sending && !waiting, onClick = {
                                sending = true
                                notice = ""
                                scope.launch {
                                    try {
                                        val order = data.controlJasna(snapshot, !control.paused)
                                        pending = pending + (key to order)
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { notice = tr("操作未确认，请刷新后重试", "Not confirmed; refresh and retry", "未確認。更新して再試行", "미확인. 새로고침 후 재시도", "操作未確認，請重新整理後重試") }
                                    finally { sending = false }
                                }
                            }) { Text(if (control.paused) tr("恢复批次", "Resume batch", "再開", "재개", "恢復批次") else tr("暂停批次", "Pause batch", "一時停止", "일시 정지", "暫停批次")) }
                        }
                    }
                    if (notice.isNotEmpty()) Text(notice)
                    if (list.omitted + list.unreadable > 0) Text(tr("部分较旧或异常记录未显示", "Some older or unreadable records omitted", "古い・無効な記録は省略", "일부 기록 생략", "部分較舊或異常記錄未顯示"))
                    Text(tr("此处为最近同步快照，不代表电脑当前在线。", "Snapshots are not proof the computer is online.", "同期記録であり、PC の接続状態ではありません。", "현재 PC 접속 상태가 아닙니다.", "此處為最近同步快照，不代表電腦當前在線。"))
                }
            }
        },
        confirmButton = { TextButton(onClick = { attempt++ }, enabled = !busy) { Text(tr("刷新", "Refresh", "更新", "새로고침", "刷新")) } },
        dismissButton = { TextButton(onClick = close) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
    )
}

@Composable
internal fun JasnaRequestDialog(data: ViewerData, personId: String, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val request = remember(personId) { newEditId(Clock.System.now().toEpochMilliseconds()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var sent by remember { mutableStateOf(false) }
    PikoDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text(tr("交给电脑审核？", "Send for PC review?", "PC に確認を依頼？", "PC 검토 요청?", "交給電腦審核？")) },
        text = { Column {
            Text(tr("仅发送人物编号。电脑读取后仍需本地审核，不会自动处理。", "Only the person ID is sent. Local PC approval is required; processing does not start automatically.", "人物 ID のみ送信。PC で承認が必要です。", "인물 ID만 전송하며 PC에서 승인해야 합니다.", "僅發送人物編號。電腦讀取後仍需本地審核，不會自動處理。"))
            if (message.isNotEmpty()) Text(message)
        } },
        confirmButton = { TextButton(enabled = !busy && !sent, onClick = {
            busy = true
            scope.launch {
                try {
                    data.requestJasna(personId, request)
                    sent = true
                    message = tr("已发送，等待电脑读取", "Sent; awaiting PC", "送信済み", "전송 완료", "已發送，等待電腦讀取")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = tr("发送未确认，请检查电脑已启用同步后重试", "Not confirmed; enable PC sync and retry", "未確認。PC の同期を確認", "미확인. PC 동기화 확인", "發送未確認，請檢查電腦已啟用同步後重試") }
                finally { busy = false }
            }
        }) { Text(tr("发送", "Send", "送信", "전송", "發送")) } },
        dismissButton = { TextButton(enabled = !busy, onClick = close) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
    )
}
