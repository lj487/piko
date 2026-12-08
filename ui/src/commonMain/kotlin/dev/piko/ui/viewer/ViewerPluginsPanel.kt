package dev.piko.ui.viewer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.PluginPlan
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerWork
import dev.piko.shared.viewer.plugins.PluginHooks
import dev.piko.shared.viewer.plugins.PluginInfo
import dev.piko.shared.viewer.plugins.PluginKind
import dev.piko.shared.viewer.plugins.PluginPermission
import dev.piko.shared.viewer.plugins.ViewerPlugins
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import dev.piko.ui.components.PikoSheet
import kotlinx.coroutines.launch

/**
 * 有插件管 [hook] 时，把照现在的规则排好的 [base] 交给插件再排；没有插件、插件出错时就是 [base]。
 * 插件开了、关了、停下了（revision 变了）会重排。
 */
@Composable
internal fun <T> withPlugins(data: ViewerData, hook: String, base: List<T>, arrange: suspend ViewerPlugins.(List<T>) -> List<T>?): List<T> {
    val plugins = data.work?.plugins ?: return base
    val state by plugins.state.collectAsStateWithLifecycle()
    if (!plugins.has(hook)) return base
    val arranged by produceState(base, base, state.revision) { value = plugins.arrange(base) ?: base }
    return arranged
}

private fun hookLabel(hook: String): String = when (hook) {
    PluginHooks.PEOPLE -> tr("人物墙排序", "people order", "人物の並び", "인물 순서", "人物牆排序")
    PluginHooks.RECENT -> tr("最近添加", "recently added", "最近追加", "최근 추가", "最近新增")
    PluginHooks.VIDEOS -> tr("人物里的视频", "a person's videos", "人物の動画", "인물의 동영상", "人物裡的影片")
    PluginHooks.CLASSIFY -> tr("新视频归类", "sorting new videos", "新しい動画の分類", "새 동영상 분류", "新影片歸類")
    else -> hook
}

/** 「我的 → 插件」：网盘 /_片库/插件 里的设置和脚本，脚本的开关，从文件导入。 */
@Composable
internal fun PluginsPanel(work: ViewerWork, onDismiss: () -> Unit) {
    val services = LocalPikoServices.current
    val state by work.plugins.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf<PluginInfo?>(null) }
    val title = tr("插件", "Plugins", "プラグイン", "플러그인", "外掛")
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!sheet.isSideSheet) Text(title, style = MaterialTheme.typography.titleMedium)
            Note(
                tr(
                    "放在网盘 /_片库/插件。.json 是设置，放进去就生效；.js 是脚本，要在这里打开才跑。出错、超时的脚本会停下，那一处照原来的样子，原因写在下面。",
                    "Kept in /_片库/插件 on the drive. .json settings apply at once; .js scripts run only when turned on here. A script that fails stops and is explained below.",
                    "ドライブの /_片库/插件 に置きます。.json はすぐ反映、.js はここでオンにすると動きます。",
                    "드라이브의 /_片库/插件에 둡니다. .json은 바로 적용, .js는 여기서 켜야 실행됩니다.",
                    "放在網盤 /_片库/插件。.json 是設定，放進去就生效；.js 是腳本，要在這裡打開才跑。出錯、逾時的腳本會停下，那一處照原來的樣子，原因寫在下面。",
                ),
            )
            Note("脚本权限按账号和版本单独保存。新插件或更新后的插件默认关闭；文件移动、改名及待删除须单独授权并逐次确认。脚本不能联网、访问本机文件、上传任意文件或读取登录凭据。")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (work.canPickFiles) {
                    OutlinedButton(enabled = !importing, onClick = {
                        importing = true
                        work.detached {
                            try {
                                work.importPlugins()?.let { services.postAppNotice(it) }
                            } finally {
                                importing = false
                            }
                        }
                    }) { Text(tr("从文件导入", "Import from Files", "ファイルから読み込む", "파일에서 가져오기", "從檔案匯入")) }
                }
                OutlinedButton(onClick = { work.detached { work.plugins.refresh(force = true) } }) {
                    Text(tr("重新读取", "Read again", "再読み込み", "다시 읽기", "重新讀取"))
                }
            }
            state.problem?.let { Text(tr("网盘里的没读成：$it", "Could not read the drive: $it", "読み込めませんでした：$it", "읽지 못했습니다: $it", "網盤裡的沒讀成：$it"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (state.plugins.isEmpty()) Note(tr("还没有插件。", "No plugins yet.", "プラグインはまだありません。", "아직 플러그인이 없습니다.", "還沒有外掛。"))
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            items(state.plugins, key = { it.name }) { plugin ->
                PluginRow(plugin, onPermissions = { reviewing = plugin }) { on ->
                    if (on) reviewing = plugin
                    else scope.launch { work.plugins.setPermissions(plugin.name, plugin.identity, emptySet(), plugin.account) }
                }
            }
        }
    }
    reviewing?.let { plugin ->
        PermissionDialog(plugin, onDismiss = { reviewing = null }, onSave = { permissions ->
            reviewing = null
            work.detached { work.plugins.setPermissions(plugin.name, plugin.identity, permissions, plugin.account) }
        })
    }
}

@Composable
private fun PermissionDialog(plugin: PluginInfo, onDismiss: () -> Unit, onSave: (Set<PluginPermission>) -> Unit) {
    var selected by remember(plugin.name, plugin.identity) { mutableStateOf(plugin.permissions) }
    val write = setOf(PluginPermission.SUBTITLES, PluginPermission.MOVE, PluginPermission.RENAME, PluginPermission.PENDING)
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text("插件授权：${plugin.name}") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Note("版本指纹：${plugin.identity.take(16)}。仅授权所需功能。取消不会保存；全部取消即停用。")
                for (permission in PluginPermission.entries) {
                    val enabled = permission !in write || PluginPermission.ACTION_READ in selected
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = permission in selected, enabled = enabled, onCheckedChange = { checked ->
                            selected = if (checked) selected + permission else {
                                val next = selected - permission
                                if (permission == PluginPermission.ACTION_READ) next - write else next
                            }
                        })
                        Text(permission.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Note("移动、改名和移到待删除仍必须确认具体操作预览。禁止永久删除、分享、访问密码和任意网络请求。")
            }
        },
        confirmButton = { PikoDialogConfirm(label = if (selected.isEmpty()) "撤销全部权限" else "保存授权", onClick = { onSave(selected) }) },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun PluginRow(plugin: PluginInfo, onPermissions: () -> Unit, onToggle: (Boolean) -> Unit) {
    Row(
        // 脚本整行都能点开关（读屏也读得到是开关）
        modifier = Modifier.fillMaxWidth()
            .then(if (plugin.kind == PluginKind.SCRIPT) Modifier.toggleable(value = plugin.enabled, role = Role.Switch, onValueChange = onToggle) else Modifier)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(plugin.name, style = MaterialTheme.typography.bodyMedium)
            val detail = when {
                plugin.kind == PluginKind.SETTINGS && plugin.problem != null -> null
                plugin.kind == PluginKind.SETTINGS -> if (plugin.notes.isEmpty()) {
                    tr("设置，已生效", "Settings, applied", "設定、反映済み", "설정, 적용됨", "設定，已生效")
                } else {
                    tr("设置；没用上的：", "Settings; not used: ", "設定；未使用：", "설정; 사용 안 함: ", "設定；沒用上的：") + plugin.notes.joinToString("；")
                }
                !plugin.enabled -> tr("脚本，关着", "Script, off", "スクリプト、オフ", "스크립트, 꺼짐", "腳本，關著")
                plugin.problem != null -> null
                else -> {
                    val parts = plugin.hooks.filter { it != PluginHooks.ACTIONS && it != PluginHooks.RUN }.map(::hookLabel) +
                        listOfNotNull(plugin.actions.size.takeIf { it > 0 }?.let { tr("$it 个按钮", "$it buttons", "ボタン $it 個", "버튼 ${it}개", "$it 個按鈕") })
                    tr("脚本，管：", "Script for: ", "スクリプト：", "스크립트: ", "腳本，管：") + parts.ifEmpty { listOf(tr("没有认得的函数", "no known functions", "既知の関数なし", "알려진 함수 없음", "沒有認得的函式")) }.joinToString("、")
                }
            }
            detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            plugin.problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            if (plugin.kind == PluginKind.SCRIPT) {
                Text("已授权 ${plugin.permissions.size} 项 · ${plugin.identity.take(12)}", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onPermissions) { Text("权限管理") }
            }
        }
        if (plugin.kind == PluginKind.SCRIPT) Switch(checked = plugin.enabled, onCheckedChange = null)
    }
}

/** 插件要做的事，人看了点“照做”才做。 */
@Composable
internal fun PlanDialog(plan: PluginPlan, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val moves = plan.moves.values.sumOf { it.size }
    PikoDialog(
        onDismissRequest = onDismiss,
        title = { Text(plan.action.title) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    tr(
                        "要动 ${plan.total} 个：移动 $moves、改名 ${plan.renames.size}、移到待删除 ${plan.pending.size}",
                        "${plan.total} to change: $moves moved, ${plan.renames.size} renamed, ${plan.pending.size} to pending delete",
                        "${plan.total} 件：移動 $moves・名前変更 ${plan.renames.size}・削除待ち ${plan.pending.size}",
                        "${plan.total}개: 이동 $moves, 이름 변경 ${plan.renames.size}, 삭제 대기 ${plan.pending.size}",
                        "要動 ${plan.total} 個：移動 $moves、改名 ${plan.renames.size}、移到待刪除 ${plan.pending.size}",
                    ),
                )
                plan.examples.forEach { Note(it) }
                if (plan.total > plan.examples.size) Note("…")
                if (plan.skipped.isNotEmpty()) {
                    Text(tr("不做的 ${plan.skipped.size} 项：", "${plan.skipped.size} skipped:", "${plan.skipped.size} 件は行いません：", "${plan.skipped.size}개 건너뜀:", "不做的 ${plan.skipped.size} 項："), style = MaterialTheme.typography.labelMedium)
                    plan.skipped.take(5).forEach { Note(it) }
                }
                Note(tr("移到待删除的不会永久删除；每一步照样逐项核对。", "Nothing is deleted for good; every step is still checked.", "完全には削除しません。", "영구 삭제하지 않습니다.", "移到待刪除的不會永久刪除；每一步照樣逐項核對。"))
            }
        },
        confirmButton = { if (plan.total > 0) PikoDialogConfirm(tr("照做", "Do it", "実行", "실행", "照做"), onClick = onConfirm) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) } },
    )
}
