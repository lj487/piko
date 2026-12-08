package dev.piko.ui.screens.drive

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.plugins.ReadOnlyPlugin
import dev.piko.ui.components.PikoDialog

@Composable
internal fun ReadOnlyPluginPreviewDialog(entries: List<ReadOnlyPlugin.Entry>, onDismiss: () -> Unit) {
    var source by remember { mutableStateOf("""function configure() { return {"extensions":["mp4"],"sort":"NAME_ASC"}; }""") }
    var result by remember { mutableStateOf<List<ReadOnlyPlugin.Entry>?>(null) }
    var error by remember { mutableStateOf(false) }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("只读插件预览", "Read-only plugin preview", "読み取り専用プラグイン", "읽기 전용 플러그인", "唯讀外掛預覽")) },
        text = {
            Column {
                Text(tr("仅支持 JSON 或返回 JSON 的 configure 函数。不执行脚本、不修改文件。", "JSON or a configure function returning JSON only. No script execution or file changes.", "JSON のみ。スクリプト実行やファイル変更は行いません。", "JSON만 지원합니다. 스크립트 실행 및 파일 변경 없음.", "僅支援 JSON 或回傳 JSON 的 configure 函式，不執行腳本或修改檔案。"))
                OutlinedTextField(value = source, onValueChange = {
                    if (it.length <= ReadOnlyPlugin.MAX_SOURCE_CHARS) { source = it; result = null; error = false }
                }, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8)
                if (error) Text(tr("配置无效或超限", "Invalid or oversized configuration", "無効または上限超過", "잘못된 구성 또는 한도 초과", "設定無效或超限"), color = MaterialTheme.colorScheme.error)
                result?.let { matches ->
                    Text(tr("匹配 ${matches.size} 项", "${matches.size} matches", "${matches.size} 件", "${matches.size}개", "符合 ${matches.size} 項"))
                    LazyColumn(Modifier.heightIn(max = 200.dp)) {
                        items(matches.take(100)) { Text(it.name, maxLines = 1) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val outcome = runCatching { ReadOnlyPlugin.preview(ReadOnlyPlugin.parse(source), entries) }
                result = outcome.getOrNull()
                error = outcome.isFailure
            }) { Text(tr("预览", "Preview", "プレビュー", "미리보기", "預覽")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
    )
}
