package dev.piko.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.AlikeFile
import dev.piko.shared.viewer.AlikeGroup
import dev.piko.shared.viewer.AlikeKind
import dev.piko.shared.viewer.AlikeProgress
import dev.piko.shared.viewer.ViewerWork
import dev.piko.shared.viewer.imports.ImportOrganizer
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoSheet
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 电脑比出来的重复：换过编码、画质、名字的同一个视频，短的在长的里面，重叠的录像。 */
internal val AlikeKind.label: String
    get() = when (this) {
        AlikeKind.SAME -> tr("同一个视频", "Same video", "同じ動画", "같은 동영상", "同一個影片")
        AlikeKind.PART -> tr("片段", "Part of another", "一部分", "일부", "片段")
        AlikeKind.LIVE -> tr("录像重叠", "Overlapping recordings", "録画の重なり", "녹화 겹침", "錄影重疊")
    }

@Composable
internal fun AlikeHead(state: AlikeProgress, kind: AlikeKind, onAgain: () -> Unit) {
    val groups = state.groups.filter { it.kind == kind }
    state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (state.moved > 0) Note(tr("已移走 ${state.moved} 个", "${state.moved} moved", "${state.moved} 件を移動", "${state.moved}개 이동", "已移走 ${state.moved} 個"))
    val report = state.report
    when {
        state.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
        state.missing -> Note(tr("电脑还没写查重结果，要先更新电脑上的程序", "The computer has not written results yet", "結果がまだありません", "아직 결과가 없습니다", "電腦還沒寫查重結果，要先更新電腦上的程式"))
        report == null -> TextButton(onClick = onAgain) { Text(tr("再取一遍", "Try again", "再取得", "다시 가져오기", "再取一遍")) }
        else -> {
            val extra = groups.sumOf { it.extra }
            val waiting = if (report.waiting > 0) tr("，还有 ${report.waiting} 对没比", ", ${report.waiting} pairs to go", "、残り ${report.waiting} 組", ", ${report.waiting}쌍 남음", "，還有 ${report.waiting} 對沒比") else ""
            Note(
                if (groups.isEmpty()) tr("没有$waiting", "None$waiting", "なし$waiting", "없음$waiting", "沒有$waiting")
                else tr("${groups.size} 组", "${groups.size} groups", "${groups.size} 組", "${groups.size}개 그룹", "${groups.size} 組") +
                    (if (extra > 0) tr("，最多能省 ${ImportOrganizer.sizeText(extra)}", ", up to ${ImportOrganizer.sizeText(extra)}", "、最大 ${ImportOrganizer.sizeText(extra)}", ", 최대 ${ImportOrganizer.sizeText(extra)}", "，最多能省 ${ImportOrganizer.sizeText(extra)}") else "") + waiting,
            )
            Note(
                when (kind) {
                    AlikeKind.SAME -> tr("电脑比过时长和画面。点开看，选了才移，移到 /_待删除/重复。", "Compared by length and frames. Nothing moves until you choose.", "長さと画面を比較済み。選ぶまで移動しません。", "길이와 화면을 비교했습니다. 선택해야 옮깁니다.", "電腦比過時長和畫面。點開看，選了才移，移到 /_待删除/重复。")
                    AlikeKind.PART -> tr("短的是长的里面的一段。一开始都留着，你来选。", "The short one is part of the long one. Both are kept unless you choose.", "短い方は長い方の一部です。", "짧은 것은 긴 것의 일부입니다.", "短的是長的裡面的一段。一開始都留著，你來選。")
                    AlikeKind.LIVE -> tr("只看名字里的录制时间，没比画面。直播保存记着的不能移。", "By recording time only. Files the recorder keeps cannot be moved.", "録画時間のみで判断。", "녹화 시간만으로 판단했습니다.", "只看名字裡的錄製時間，沒比畫面。直播保存記著的不能移。")
                },
            )
        }
    }
}

internal fun LazyListScope.alikeRows(groups: List<AlikeGroup>, onOpen: (AlikeGroup) -> Unit) {
    items(groups, key = { it.key }) { group ->
        Row(
            Modifier.fillMaxWidth().clickable { onOpen(group) }.padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            group.files.take(2).forEach { Shot(videoThumbnailUrlOf(it.hash, large = true), Modifier.width(84.dp)) }
            Column(Modifier.weight(1f)) {
                Text(group.files.first().name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Note(
                    listOfNotNull(
                        tr("${group.files.size} 份", "${group.files.size} files", "${group.files.size} 件", "${group.files.size}개", "${group.files.size} 份"),
                        group.extra.takeIf { it > 0 }?.let { ImportOrganizer.sizeText(it) },
                        group.note.ifEmpty { null },
                    ).joinToString(" · "),
                )
            }
        }
    }
}

@Composable
private fun Shot(model: Any, modifier: Modifier) {
    val preferences = LocalPikoServices.current.preferences
    val blurred by preferences.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.spoilerBlurEnabled)
    AsyncImage(
        model = model,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).then(if (blurred) Modifier.blur(12.dp) else Modifier),
    )
}

/** 一组里留哪些。 */
@Composable
internal fun AlikeSheet(work: ViewerWork, group: AlikeGroup, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val kept = remember(group.key) { mutableStateListOf<String>().also { it += group.kept } }
    val frames = remember(group.key) { mutableStateMapOf<String, List<ByteArray>>() }
    var looking by remember(group.key) { mutableStateOf(false) }
    var failed by remember(group.key) { mutableStateOf(false) }
    val gone = group.files.filter { it.id !in kept && !it.locked }
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = group.kind.label, maxHeightFraction = 0.95f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!sheet.isSideSheet) Text(group.kind.label, style = MaterialTheme.typography.titleMedium)
            if (group.note.isNotEmpty()) Note(group.note)
            Note(tr("勾上的留着，没勾的移到 /_待删除/重复，字幕跟着走。", "Ticked ones stay, the rest go to /_待删除/重复 with their subtitles.", "チェックした方を残します。", "선택한 것을 남깁니다.", "勾上的留著，沒勾的移到 /_待删除/重复，字幕跟著走。"))
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            items(group.files, key = { it.id }) { file ->
                AlikeRow(file, file.locked || file.id in kept, frames[file.id].orEmpty()) { on -> if (on) kept += file.id else kept -= file.id }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (looking) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failed) Note(tr("有的画面没取到", "Some frames could not be read", "取得できない画面があります", "일부 화면을 가져오지 못했습니다", "有的畫面沒取到"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = !looking && work.canMakePictures, onClick = {
                    looking = true
                    failed = false
                    scope.launch {
                        for (file in group.files.take(MOST_FRAMES)) {
                            val got = try {
                                work.framesOf(group, file)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (got.isEmpty()) failed = true
                            frames[file.id] = got
                        }
                        looking = false
                    }
                }) { Text(tr("看画面", "Compare frames", "画面を見る", "화면 보기", "看畫面")) }
                TextButton(onClick = {
                    work.apart(group)
                    onDismiss()
                }) { Text(tr("不是重复", "Not duplicates", "重複ではない", "중복 아님", "不是重複")) }
            }
            Button(
                enabled = gone.isNotEmpty() && gone.size < group.files.size,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    work.settle(group, gone)
                    onDismiss()
                },
            ) {
                Text(
                    if (gone.isEmpty()) tr("都留着，没有要移的", "Nothing to move", "移動なし", "옮길 것 없음", "都留著，沒有要移的")
                    else tr("移走 ${gone.size} 个（${ImportOrganizer.sizeText(gone.sumOf { it.size })}）", "Move ${gone.size} away (${ImportOrganizer.sizeText(gone.sumOf { it.size })})", "${gone.size} 件を移動（${ImportOrganizer.sizeText(gone.sumOf { it.size })}）", "${gone.size}개 옮기기(${ImportOrganizer.sizeText(gone.sumOf { it.size })})", "移走 ${gone.size} 個（${ImportOrganizer.sizeText(gone.sumOf { it.size })}）"),
                )
            }
        }
    }
}

@Composable
private fun AlikeRow(file: AlikeFile, on: Boolean, frames: List<ByteArray>, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(enabled = !file.locked) { onChange(!on) }.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Checkbox(checked = on, enabled = !file.locked, onCheckedChange = onChange)
            Shot(videoThumbnailUrlOf(file.hash, large = true), Modifier.width(104.dp))
            Column(Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.bodySmall)
                Note(file.folder)
                Note(
                    details(file.seconds, file.width, file.height, file.size) +
                        (if (file.subtitles > 0) tr(" · 字幕 ${file.subtitles}", " · ${file.subtitles} subtitles", " · 字幕 ${file.subtitles}", " · 자막 ${file.subtitles}", " · 字幕 ${file.subtitles}") else "") +
                        (if (file.locked) tr(" · 直播保存记着，不能移", " · kept by the recorder", " · 録画側で使用中", " · 녹화에서 사용 중", " · 直播保存記著，不能移") else ""),
                )
            }
        }
        if (frames.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                frames.forEach { Shot(it, Modifier.weight(1f)) }
            }
        }
    }
}

private const val MOST_FRAMES = 6
