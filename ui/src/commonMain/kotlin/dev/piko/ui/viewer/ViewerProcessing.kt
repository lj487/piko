package dev.piko.ui.viewer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.ViewerWork
import dev.piko.shared.viewer.ProcessingOverview
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.screens.settings.SettingsNavigationRow
import kotlinx.datetime.toLocalDateTime

private fun stamp(value: Long?): String = value?.let {
    val date = kotlin.time.Instant.fromEpochMilliseconds(it).toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
    "${date.date} ${date.hour.toString().padStart(2, '0')}:${date.minute.toString().padStart(2, '0')}"
} ?: tr("尚无记录", "Not recorded", "記録なし", "기록 없음", "尚無記錄")

@Composable
private fun Metric(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ErrorLine(value: String) {
    if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

private fun ProcessingOverview.label(): String = when {
    reading -> tr("正在读取云端记录", "Reading cloud receipts", "クラウド記録を読込中", "클라우드 기록 읽는 중", "正在讀取雲端記錄")
    writing -> tr("正在上传处理记录", "Uploading receipts", "記録をアップロード中", "기록 업로드 중", "正在上傳處理記錄")
    readError.isNotEmpty() || writeError.isNotEmpty() -> tr("同步未完成，保留本机结果", "Sync incomplete; local results kept", "同期未完了、端末の結果は保持", "동기화 미완료, 로컬 결과 유지", "同步未完成，保留本機結果")
    folderPresent == false -> tr("云端目录尚未建立", "Cloud folder not initialized", "クラウドフォルダー未作成", "클라우드 폴더 미생성", "雲端資料夾尚未建立")
    lastRead == null -> tr("尚未检查云端，显示历史记录", "Cloud not checked; showing saved history", "未同期、保存済み記録を表示", "미확인, 저장 기록 표시", "尚未檢查雲端，顯示歷史記錄")
    else -> tr("最近读取 ${stamp(lastRead)}", "Last read ${stamp(lastRead)}", "最終読込 ${stamp(lastRead)}", "최근 읽기 ${stamp(lastRead)}", "最近讀取 ${stamp(lastRead)}")
}

@Composable
internal fun ProcessingRow(work: ViewerWork, compact: Boolean = false) {
    val state by work.processingStatus.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val title = if (compact) "同步记录与重试" else tr("数据同步", "Data sync", "データ同期", "데이터 동기화", "資料同步")
    SettingsNavigationRow(icon = Icons.Outlined.CloudDownload, title = title, supporting = state.label(), onClick = { open = true }, trailingIcon = null)
    if (!open) return
    PikoDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Text(state.label(), style = MaterialTheme.typography.titleSmall)
                Text("/_片库/处理记录/", style = MaterialTheme.typography.bodySmall)
                Metric(tr("认脸已匹配", "Face matches", "顔一致", "얼굴 일치", "認臉已匹配"), state.facesMatched.toString())
                Metric(tr("认脸无匹配", "Face scans without match", "顔一致なし", "얼굴 미일치", "認臉無匹配"), state.facesUnmatched.toString())
                Metric(tr("视频海报", "Video posters", "ポスター", "포스터", "影片海報"), state.posters.toString())
                Metric(tr("人物头像", "Portraits", "人物写真", "인물 사진", "人物頭像"), state.heads.toString())
                Metric(tr("查询指纹", "Lookup fingerprints", "検索指紋", "조회 지문", "查詢指紋"), state.fingerprints.toString())
                Metric(tr("已验证记录文件", "Verified receipt files", "検証済み記録", "검증된 기록 파일", "已驗證記錄檔案"), state.batches.toString())
                Metric(tr("上次成功读取", "Last successful read", "最終読込成功", "최근 읽기 성공", "上次成功讀取"), stamp(state.lastRead))
                Metric(tr("上次确认上传", "Last confirmed upload", "最終送信成功", "최근 업로드 성공", "上次確認上傳"), stamp(state.lastWrite))
                if (state.invalidBatches > 0) Metric(tr("无效记录已忽略", "Invalid receipts ignored", "無効記録を除外", "잘못된 기록 제외", "無效記錄已忽略"), state.invalidBatches.toString())
                ErrorLine(state.readError)
                ErrorLine(state.writeError)
                Note(tr("按内容指纹或人物 ID 统计，不是文件总数。同一内容在多个人物页显示仍只算一份；本机和共享计数可能重叠。", "Counts are unique content hashes or person IDs, not total files. Local and shared counts may overlap.", "内容指紋または人物IDで集計。端末と共有の件数は重複する場合があります。", "콘텐츠 지문 또는 인물 ID 기준입니다. 로컬과 공유 수는 겹칠 수 있습니다.", "按內容指紋或人物 ID 統計，不是檔案總數。本機與共享數字可能重疊。"))
                Note(tr("只同步已有结果，不启动识别或生成图片。云端同步不是跨设备实时锁。", "Syncs existing results only; no recognition or image generation. Not a real-time device lock.", "既存結果のみ同期。認識や画像生成は行いません。", "기존 결과만 동기화합니다. 인식이나 이미지 생성은 시작하지 않습니다.", "只同步已有結果，不啟動識別或生成圖片。雲端同步不是跨裝置即時鎖。"))
            }
        },
        confirmButton = { TextButton(enabled = !state.busy, onClick = { work.syncProcessingNow() }) { Text(tr("立即同步", "Sync now", "今すぐ同期", "지금 동기화", "立即同步")) } },
        dismissButton = { TextButton(onClick = { open = false }) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
    )
}

@Composable
internal fun FaceProcessingRow(work: ViewerWork, automatic: Boolean, onAutomaticChange: (Boolean) -> Unit) {
    val face by work.faces.state.collectAsStateWithLifecycle()
    val cloud by work.processingStatus.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val title = tr("人物识别", "Face recognition", "顔認識", "얼굴 인식", "人物識別")
    val status = when {
        face.running && face.model in 1..99 -> tr("模型下载 ${face.model}%", "Model download ${face.model}%", "モデル取得 ${face.model}%", "모델 다운로드 ${face.model}%", "模型下載 ${face.model}%")
        face.running -> tr("处理中，待处理 ${face.waiting}", "Working, ${face.waiting} waiting", "処理中、残り ${face.waiting}", "처리 중, 대기 ${face.waiting}", "處理中，待處理 ${face.waiting}")
        !automatic -> tr("人物识别已关闭", "Face recognition off", "顔認識オフ", "얼굴 인식 꺼짐", "人物識別已關閉")
        face.missing -> tr("缺少样脸或模型", "Face data or model missing", "顔データまたはモデルなし", "얼굴 데이터 또는 모델 없음", "缺少樣臉或模型")
        face.why.isNotBlank() -> tr("上次处理未完成", "Last run incomplete", "前回未完了", "최근 작업 미완료", "上次處理未完成")
        else -> tr("本机完成 ${face.checked}，共享完成 ${cloud.facesMatched + cloud.facesUnmatched}", "${face.checked} local, ${cloud.facesMatched + cloud.facesUnmatched} shared", "端末 ${face.checked}、共有 ${cloud.facesMatched + cloud.facesUnmatched}", "로컬 ${face.checked}, 공유 ${cloud.facesMatched + cloud.facesUnmatched}", "本機完成 ${face.checked}，共享完成 ${cloud.facesMatched + cloud.facesUnmatched}")
    }
    SettingsNavigationRow(icon = Icons.Outlined.Face, title = title, supporting = status, onClick = { open = true }, trailingIcon = null)
    if (!open) return
    PikoDialog(
        onDismissRequest = { open = false }, title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(status)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(tr("启用人物识别", "Enable face recognition", "顔認識を有効にする", "얼굴 인식 사용", "啟用人物識別"), modifier = Modifier.weight(1f))
                    Switch(checked = automatic, onCheckedChange = onAutomaticChange)
                }
                Metric(tr("模型就绪度", "Model readiness", "モデル準備", "모델 준비", "模型就緒度"), "${face.model}%")
                if (face.model < 100 && !face.running && work.faces.canPickModels) {
                    Note(tr("可在「更多工具」中安装识别模型。", "Install recognition models under More tools.", "その他のツールからモデルを導入できます。", "추가 도구에서 인식 모델을 설치할 수 있습니다.", "可在「更多工具」中安裝識別模型。"))
                }
                if (face.running && face.model in 1..99) LinearProgressIndicator(progress = { face.model / 100f }, modifier = Modifier.fillMaxWidth())
                Metric(tr("本机匹配", "Local matches", "端末一致", "로컬 일치", "本機匹配"), face.found.toString())
                Metric(tr("本机未匹配", "Local no match", "端末一致なし", "로컬 미일치", "本機未匹配"), face.unmatched.toString())
                Metric(tr("本机失败待重试", "Local failed scans", "再試行対象", "로컬 실패", "本機失敗待重試"), face.failed.toString())
                Metric(tr("共享完成", "Shared completed", "共有完了", "공유 완료", "共享完成"), (cloud.facesMatched + cloud.facesUnmatched).toString())
                Metric(tr("本次剩余候选", "Candidates remaining", "残り候補", "남은 후보", "本次剩餘候選"), face.waiting.toString())
                ErrorLine(face.why)
                Note(tr("未匹配也算完成；失败可重试。自动处理需要 Wi-Fi 和设备空闲，手动仍需要 Wi-Fi。", "No match is a completed scan; failures can retry. Auto runs on Wi-Fi while idle; manual requires Wi-Fi.", "一致なしも完了。失敗は再試行。自動はWi-Fiと端末の空き時間、手動もWi-Fiが必要。", "미일치도 완료입니다. 실패는 재시도할 수 있습니다. 자동은 Wi-Fi 및 유휴 상태, 수동도 Wi-Fi 필요.", "未匹配也算完成；失敗可重試。自動處理需 Wi-Fi 與裝置閒置，手動仍需 Wi-Fi。"))
            }
        },
        confirmButton = { TextButton(enabled = automatic && !face.running, onClick = { work.faces.now() }) { Text(tr("开始识别", "Recognise now", "今すぐ認識", "지금 인식", "開始識別")) } },
        dismissButton = { TextButton(onClick = { open = false }) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
    )
}

@Composable
internal fun PictureProcessingRow(work: ViewerWork) {
    val pictures by work.pictures.state.collectAsStateWithLifecycle()
    val cloud by work.processingStatus.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val title = tr("封面与头像", "Covers & portraits", "表紙と人物写真", "표지 및 인물 사진", "封面與頭像")
    val status = when {
        pictures.running -> tr("处理中，待处理 ${pictures.waiting}", "Working, ${pictures.waiting} waiting", "処理中、残り ${pictures.waiting}", "처리 중, 대기 ${pictures.waiting}", "處理中，待處理 ${pictures.waiting}")
        pictures.pendingUpload + pictures.pendingIndex > 0 -> tr("待上传 ${pictures.pendingUpload}，待同步 ${pictures.pendingIndex}", "${pictures.pendingUpload} to upload, ${pictures.pendingIndex} to sync", "送信待ち ${pictures.pendingUpload}、同期待ち ${pictures.pendingIndex}", "업로드 대기 ${pictures.pendingUpload}, 동기화 대기 ${pictures.pendingIndex}", "待上傳 ${pictures.pendingUpload}，待同步 ${pictures.pendingIndex}")
        else -> tr("本机海报 ${pictures.savedPosters}，头像 ${pictures.savedHeads}", "${pictures.savedPosters} local posters, ${pictures.savedHeads} portraits", "端末ポスター ${pictures.savedPosters}、人物写真 ${pictures.savedHeads}", "로컬 포스터 ${pictures.savedPosters}, 인물 사진 ${pictures.savedHeads}", "本機海報 ${pictures.savedPosters}，頭像 ${pictures.savedHeads}")
    }
    SettingsNavigationRow(icon = Icons.Outlined.Image, title = title, supporting = status, onClick = { open = true }, trailingIcon = null)
    if (!open) return
    PikoDialog(
        onDismissRequest = { open = false }, title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(status)
                Metric(tr("本机海报", "Local posters", "端末ポスター", "로컬 포스터", "本機海報"), pictures.savedPosters.toString())
                Metric(tr("本机头像", "Local portraits", "端末人物写真", "로컬 인물 사진", "本機頭像"), pictures.savedHeads.toString())
                Metric(tr("共享海报", "Shared posters", "共有ポスター", "공유 포스터", "共享海報"), cloud.posters.toString())
                Metric(tr("共享头像", "Shared portraits", "共有人物写真", "공유 인물 사진", "共享頭像"), cloud.heads.toString())
                Metric(tr("已生成待上传", "Generated, awaiting upload", "生成済み送信待ち", "생성 후 업로드 대기", "已生成待上傳"), pictures.pendingUpload.toString())
                Metric(tr("已上传待索引", "Uploaded, awaiting index", "送信済み索引待ち", "업로드 후 색인 대기", "已上傳待索引"), pictures.pendingIndex.toString())
                Metric(tr("延后重试", "Deferred retries", "再試行待ち", "지연 재시도", "延後重試"), pictures.retryLater.toString())
                Metric(tr("本次运行成功", "Run successes", "今回成功", "실행 성공", "本次執行成功"), pictures.made.toString())
                Metric(tr("运行失败次数", "Run failures", "実行失敗", "실행 실패", "執行失敗次數"), pictures.failed.toString())
                if (pictures.stage.isNotBlank()) Text("当前阶段：${pictures.stage}")
                Metric("本轮重新生成", pictures.generated.toString())
                Metric("复用云端已有图片", pictures.reused.toString())
                ErrorLine(pictures.why)
                TextButton(enabled = !pictures.running, onClick = { work.pictures.retryNow() }) { Text("仅重试上传与索引同步") }
                Note("主动处理会检查完整片库，包括历史缺图；现有图片及手选头像优先，同名冲突不覆盖。")
                Note(tr("已生成图片会保留，重试优先上传或同步现有结果。人工选定的头像不会被自动替换。", "Generated pictures are retained for upload or sync retries. Manual portraits take priority.", "生成済み画像は再送・同期に使います。手動の人物写真を優先します。", "생성된 이미지를 보존하여 업로드나 동기화를 재시도합니다. 수동 사진이 우선입니다.", "已生成圖片會保留，重試優先上傳或同步既有結果。人工選定的頭像優先。"))
            }
        },
        confirmButton = { TextButton(enabled = !pictures.running, onClick = { work.pictures.now() }) { Text("扫描全库缺图并生成上传") } },
        dismissButton = { TextButton(onClick = { open = false }) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
    )
}
