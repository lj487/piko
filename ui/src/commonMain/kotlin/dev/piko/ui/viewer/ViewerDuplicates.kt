@file:Suppress("DEPRECATION")

package dev.piko.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import dev.piko.shared.viewer.Copy
import dev.piko.shared.viewer.DuplicateProgress
import dev.piko.shared.viewer.DuplicateWork
import dev.piko.shared.viewer.SameCode
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWrites
import dev.piko.ui.theme.LocalAppearance
import dev.piko.ui.components.PikoDialog
import dev.piko.shared.viewer.imports.ImportOrganizer
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.components.PikoScaffold
import dev.piko.ui.components.PikoTopBar
import dev.piko.ui.components.ToTopOnTap
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val AlikeKind.label: String
    get() = when (this) {
        AlikeKind.SAME -> tr("同一个视频", "Same video", "同じ動画", "같은 동영상", "同一個影片")
        AlikeKind.PART -> tr("片段", "Part of another", "一部分", "일부", "片段")
        AlikeKind.LIVE -> tr("录像重叠", "Overlapping recordings", "録画の重なり", "녹화 겹침", "錄影重疊")
    }

private val SameCode.label: String
    get() = code + (if (part > 0) tr(" 第 $part 集", " part $part", " パート$part", " 파트 $part", " 第 $part 集") else "") + tr(" · ${copies.size} 份", " · ${copies.size} copies", " · ${copies.size} 件", " · ${copies.size}개", " · ${copies.size} 份")

private fun AlikeFile.asVideo() = video(id, name, size, hash)

private fun Copy.asVideo() = video(row.id, row.name, row.size, row.hash)

private fun video(id: String, name: String, size: Long, hash: String) = FileStat(
    kind = FileKind.FILE,
    id = id,
    name = name,
    size = size.toString(),
    mimeType = "video/mp4",
    thumbnailLink = if (hash.isNotBlank()) videoThumbnailUrlOf(hash, large = true) else "",
    hash = hash,
    phase = "PHASE_TYPE_COMPLETE",
)

/**
 * 查重，占一整页。点画面就放这个视频，关掉播放器还在原来的地方；点一组进去选留哪些，退出来列表也在原来的位置。
 * 移动排着队做，不用等。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ViewerDuplicatesScreen(onBack: () -> Unit, onPlay: (file: FileStat, playlist: List<FileStat>) -> Unit) {
    val data = ViewerMode.data ?: return
    val work = data.work?.copies ?: return
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val writable = !LocalAppearance.current.iosUnified || choices.writes != ViewerWrites.VIEW
    val state by work.duplicates.collectAsStateWithLifecycle()
    val alike by work.alike.collectAsStateWithLifecycle()
    var shown by rememberSaveable { mutableStateOf("") }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val kind = AlikeKind.entries.firstOrNull { it.name == shown }
    // 每一类各有各的位置
    val codes = rememberLazyListState()
    val lists = AlikeKind.entries.associateWith { rememberLazyListState() }
    LaunchedEffect(work) {
        if (work.duplicates.value.report == null) work.findDuplicates()
        work.loadAlike()
    }
    // 多选：一次把好几组里多余的移走
    var picking by rememberSaveable(writable) { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val group = opened?.let { key -> alike.groups.firstOrNull { it.key == key } }
    val code = opened?.let { key -> state.report?.unclear?.firstOrNull { it.key == key } }
    val close = { opened = null }
    BackHandler(enabled = opened != null || picking) { if (opened != null) close() else picking = false }
    val title = group?.kind?.label ?: code?.label ?: tr("重复文件", "Duplicates", "重複ファイル", "중복 파일", "重複檔案")
    PikoScaffold(topBar = { PikoTopBar(title = title, onBackClick = { if (group != null || code != null) close() else onBack() }) }) { padding ->
        when {
            group != null -> AlikePage(work, group, padding, onPlay, writable, close)
            code != null -> CodePage(work, code, padding, onPlay, writable, close)
            else -> Column(Modifier.padding(padding).fillMaxSize()) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChipRow {
                        Chip(tr("完全一样、同一集", "Identical, same code", "同一・同品番", "동일, 같은 품번", "完全一樣、同一集"), kind == null) {
                            shown = ""
                            picking = false
                        }
                        AlikeKind.entries.forEach { each ->
                            val count = alike.groups.count { it.kind == each }
                            Chip(if (count > 0) "${each.label} $count" else each.label, kind == each) {
                                shown = each.name
                                picking = false
                            }
                        }
                    }
                    if (kind == null) DuplicateHead(state, writable, onAgain = { work.findDuplicates(again = true) }, onMove = { work.moveSame() }) else AlikeHead(alike, kind) { work.loadAlike() }
                }
                if (kind == null) {
                    CodeList(state, codes, onPlay) { opened = it.key }
                } else {
                    val groups = alike.groups.filter { it.kind == kind }
                    val movable = groups.filter { it.spare.isNotEmpty() }
                    if (writable && movable.isNotEmpty()) {
                        PickBar(
                            picking = picking,
                            count = movable.count { it.key in picked },
                            total = movable.size,
                            onStart = {
                                picked = emptyList()
                                picking = true
                            },
                            onAll = { picked = if (movable.all { it.key in picked }) emptyList() else movable.map { it.key } },
                            onStop = { picking = false },
                        )
                    }
                    AlikeList(groups, lists.getValue(kind), onPlay, Modifier.weight(1f), if (picking) picked.toSet() else null) { each ->
                        if (!picking) opened = each.key else if (each.spare.isNotEmpty()) picked = if (each.key in picked) picked - each.key else picked + each.key
                    }
                    if (writable && picking) {
                        val chosen = movable.filter { it.key in picked }
                        MoveButton(
                            count = chosen.sumOf { it.spare.size },
                            enabled = chosen.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            onClick = {
                                work.settleAll(chosen.map { it to it.spare })
                                picking = false
                                picked = emptyList()
                            },
                        ) { Text(moveLabel(chosen.sumOf { it.spare.size }, chosen.sumOf { each -> each.spare.sumOf { it.size } })) }
                    }
                }
            }
        }
    }
}

// ---- 列表 ----

@Composable
private fun DuplicateHead(state: DuplicateProgress, writable: Boolean, onAgain: () -> Unit, onMove: () -> Unit) {
    val report = state.report
    state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    Moving(state.left, state.moved)
    when {
        state.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
        report == null -> TextButton(onClick = onAgain) { Text(tr("再查一遍", "Check again", "再確認", "다시 확인", "再查一遍")) }
        report.same.isEmpty() && report.unclear.isEmpty() -> Note(tr("没有重复", "No duplicates", "重複なし", "중복 없음", "沒有重複"))
        else -> {
            val exact = report.same.count { it.exactContent }
            val metadata = report.same.size - exact
            Note(tr("完全重复 $exact 组，元数据匹配 $metadata 组，待人工确认 ${report.unclear.size} 组", "$exact exact groups, $metadata metadata matches, ${report.unclear.size} to review", "完全重複 $exact 組、メタデータ一致 $metadata 組、要確認 ${report.unclear.size} 組", "완전 중복 $exact 그룹, 메타데이터 일치 $metadata 그룹, 확인 ${report.unclear.size} 그룹", "完全重複 $exact 組，元資料匹配 $metadata 組，待人工確認 ${report.unclear.size} 組"))
            val extra = report.same.sumOf { it.extra.size }
            if (writable && extra > 0) {
                MoveButton(count = extra, onClick = onMove, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("把判定重复的 $extra 个移到待删除（${ImportOrganizer.sizeText(report.extraBytes)}）", "Move $extra matched duplicates (${ImportOrganizer.sizeText(report.extraBytes)})", "重複と判定した $extra 件を移動（${ImportOrganizer.sizeText(report.extraBytes)}）", "중복으로 판정한 ${extra}개 이동(${ImportOrganizer.sizeText(report.extraBytes)})", "把判定重複的 $extra 個移到待刪除（${ImportOrganizer.sizeText(report.extraBytes)}）"))
                }
                Note(tr("指纹和大小一致，或不同指纹但大小、宽高一致且时长差不超过1秒。没有逐帧比较；确认后移到 /_待删除/重复。", "Same fingerprint and size, or same size and dimensions with duration within 1 second. No frame-by-frame comparison. Review before moving.", "指紋とサイズが一致、またはサイズと解像度が一致し長さの差が1秒以内。フレーム比較は未実施。移動前に確認してください。", "지문과 크기가 같거나 크기와 해상도가 같고 길이 차이가 1초 이내입니다. 프레임 비교는 하지 않았습니다. 이동 전 확인하세요.", "指紋和大小一致，或不同指紋但大小、寬高一致且時長差不超過1秒。沒有逐幀比較；確認後移到 /_待删除/重复。"))
            }
            if (report.unclear.isNotEmpty()) Note(tr("下面 ${report.unclear.size} 组同一集、内容不一样，点开选留哪些。", "${report.unclear.size} groups below differ. Tap to choose what to keep.", "下の ${report.unclear.size} 組は内容が異なります。タップして選択。", "아래 ${report.unclear.size}개 그룹은 내용이 다릅니다. 눌러서 선택하세요.", "下面 ${report.unclear.size} 組同一集、內容不一樣，點開選留哪些。"))
        }
    }
}

@Composable
private fun AlikeHead(state: AlikeProgress, kind: AlikeKind, onAgain: () -> Unit) {
    val groups = state.groups.filter { it.kind == kind }
    state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    Moving(state.working.size, state.moved, groups = true)
    val report = state.report
    when {
        state.busy && report == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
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
                    AlikeKind.SAME -> tr("电脑比过时长和画面。点画面看，点名字选，选了才移，移到 /_待删除/重复。", "Compared by length and frames. Tap a picture to watch, the name to choose.", "長さと画面を比較済み。画像で再生、名前で選択。", "길이와 화면을 비교했습니다. 그림은 재생, 이름은 선택.", "電腦比過時長和畫面。點畫面看，點名字選，選了才移，移到 /_待删除/重复。")
                    AlikeKind.PART -> tr("短的是长的里面的一段。一开始都留着，你来选。", "The short one is part of the long one. Both are kept unless you choose.", "短い方は長い方の一部です。", "짧은 것은 긴 것의 일부입니다.", "短的是長的裡面的一段。一開始都留著，你來選。")
                    AlikeKind.LIVE -> tr("只看名字里的录制时间，没比画面。直播保存记着的不能移。", "By recording time only. Files the recorder keeps cannot be moved.", "録画時間のみで判断。", "녹화 시간만으로 판단했습니다.", "只看名字裡的錄製時間，沒比畫面。直播保存記著的不能移。")
                },
            )
        }
    }
}

/** 排着队在做的，和做完的。 */
@Composable
private fun Moving(left: Int, moved: Int, groups: Boolean = false) {
    if (left > 0) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Note(
            if (groups) tr("正在处理 $left 组，可以接着选", "Working on $left groups. You can go on", "$left 組を処理中", "$left 개 그룹 처리 중", "正在處理 $left 組，可以接著選")
            else tr("正在移 $left 个，可以接着选", "Moving $left. You can go on", "$left 件を移動中", "$left 개 이동 중", "正在移 $left 個，可以接著選"),
        )
    }
    if (moved > 0) Note(tr("已移走 $moved 个", "$moved moved", "$moved 件を移動", "$moved 개 이동", "已移走 $moved 個"))
}

private val dev.piko.shared.viewer.SameFiles.exactContent: Boolean get() =
    keep.row.hash.isNotBlank() && keep.row.size > 0 && extra.all {
        it.row.hash.equals(keep.row.hash, ignoreCase = true) && it.row.size == keep.row.size
    }

@Composable
private fun CodeList(state: DuplicateProgress, list: LazyListState, onPlay: (FileStat, List<FileStat>) -> Unit, onOpen: (SameCode) -> Unit) {
    ToTopOnTap(list)
    LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp), state = list) {
        val report = state.report
        items(report?.same.orEmpty(), key = { "s-${it.keep.row.id}" }) { group ->
            val videos = (listOf(group.keep) + group.extra).map { it.asVideo() }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Shot(videos.first().thumbnailLink, Modifier.width(104.dp), onPlay = { onPlay(videos.first(), videos) })
                Column(Modifier.weight(1f)) {
                    Note(if (group.exactContent) tr("指纹与大小一致", "Same fingerprint and size", "指紋とサイズ一致", "지문과 크기 일치", "指紋與大小一致")
                        else tr("元数据匹配，未逐帧验证", "Metadata match, frames not verified", "メタデータ一致、フレーム未検証", "메타데이터 일치, 프레임 미검증", "元資料匹配，未逐幀驗證"))
                    Text(tr("留 ", "Keep ", "残す ", "유지 ", "留 ") + group.keep.where, style = MaterialTheme.typography.bodyMedium)
                    group.extra.forEach { Note(tr("移 ", "Move ", "移動 ", "이동 ", "移 ") + it.where) }
                }
            }
        }
        items(report?.unclear.orEmpty(), key = { it.key }) { group ->
            val videos = group.copies.map { it.asVideo() }
            Row(Modifier.fillMaxWidth().clickable { onOpen(group) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Shot(videos.first().thumbnailLink, Modifier.width(104.dp), onPlay = { onPlay(videos.first(), videos) })
                Text(group.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Icon(Icons.Outlined.HelpOutline, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(tr("要你选", "Your choice", "選択", "선택", "要你選"), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** 照建议留的话要移走的。 */
private val AlikeGroup.spare: List<AlikeFile> get() = kept.let { stay -> files.filter { it.id !in stay && !it.locked } }

@Composable
private fun PickBar(picking: Boolean, count: Int, total: Int, onStart: () -> Unit, onAll: () -> Unit, onStop: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!picking) {
            TextButton(onClick = onStart) { Text(tr("多选", "Select", "複数選択", "여러 개 선택", "多選")) }
        } else {
            Text(tr("选了 $count / $total 组，每组留第一份", "$count of $total, the first of each stays", "$count / $total 組、最初の1件を残す", "$count / $total 그룹, 첫 번째를 남김", "選了 $count / $total 組，每組留第一份"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onAll) { Text(if (count == total) tr("全不选", "None", "選択解除", "선택 해제", "全不選") else tr("全选", "All", "すべて", "모두", "全選")) }
            TextButton(onClick = onStop) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) }
        }
    }
}

/** [picked] 不为空引用时是在多选。 */
@Composable
private fun AlikeList(groups: List<AlikeGroup>, list: LazyListState, onPlay: (FileStat, List<FileStat>) -> Unit, modifier: Modifier, picked: Set<String>?, onOpen: (AlikeGroup) -> Unit) {
    ToTopOnTap(list)
    LazyColumn(modifier.fillMaxWidth().padding(top = 8.dp), state = list) {
        items(groups, key = { it.key }) { group ->
            val videos = remember(group) { group.files.map { it.asVideo() } }
            Row(
                Modifier.fillMaxWidth().clickable { onOpen(group) }.padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (picked != null) Checkbox(checked = group.key in picked, enabled = group.spare.isNotEmpty(), onCheckedChange = { onOpen(group) })
                videos.take(2).forEach { each -> Shot(each.thumbnailLink, Modifier.width(if (picked == null) 84.dp else 72.dp), onPlay = { onPlay(each, videos) }) }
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
}

/** 一张画面；[onPlay] 不为空时点它就放。 */
@Composable
private fun Shot(model: Any, modifier: Modifier, onPlay: (() -> Unit)? = null) {
    val preferences = LocalPikoServices.current.preferences
    val blurred by preferences.spoilerBlurFlow.collectAsStateWithLifecycle(initialValue = preferences.currentSnapshot.spoilerBlurEnabled)
    val play = tr("播放", "Play", "再生", "재생", "播放")
    Box(
        modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .then(if (onPlay != null) Modifier.clickable(onClickLabel = play, onClick = onPlay) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (!blurred) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        if (onPlay != null) {
            Icon(
                Icons.Filled.PlayArrow,
                contentDescription = play,
                tint = Color.White,
                modifier = Modifier.size(24.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape).padding(3.dp),
            )
        }
    }
}

// ---- 一组里留哪些 ----

@Composable
private fun AlikePage(work: DuplicateWork, group: AlikeGroup, padding: PaddingValues, onPlay: (FileStat, List<FileStat>) -> Unit, writable: Boolean, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var kept by rememberSaveable(group.key) { mutableStateOf(group.kept.toList()) }
    val frames = remember(group.key) { mutableStateMapOf<String, List<ByteArray>>() }
    var looking by remember(group.key) { mutableStateOf(false) }
    var failed by remember(group.key) { mutableStateOf(false) }
    val gone = group.files.filter { it.id !in kept && !it.locked }
    val videos = remember(group) { group.files.map { it.asVideo() } }
    Column(Modifier.padding(padding).fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (group.note.isNotEmpty()) Note(group.note)
            if (writable) Note(tr("点画面看。勾上的留着，没勾的移到 /_待删除/重复，字幕跟着走。", "Tap a picture to watch. Ticked ones stay, the rest go to /_待删除/重复 with their subtitles.", "画像をタップで再生。チェックした方を残します。", "그림을 누르면 재생. 선택한 것을 남깁니다.", "點畫面看。勾上的留著，沒勾的移到 /_待删除/重复，字幕跟著走。"))
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            items(group.files, key = { it.id }) { file ->
                AlikeRow(file, writable, file.locked || file.id in kept, frames[file.id].orEmpty(), onPlay = { onPlay(videos.first { it.id == file.id }, videos) }) { on -> kept = if (on) kept + file.id else kept - file.id }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (looking) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failed) Note(tr("有的画面没取到，点画面直接看", "Some frames could not be read. Tap a picture to watch", "取得できない画面があります", "일부 화면을 가져오지 못했습니다", "有的畫面沒取到，點畫面直接看"))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = !looking && work.canCompare, onClick = {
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
                if (writable) TextButton(onClick = {
                    work.apart(group)
                    onDone()
                }) { Text(tr("不是重复", "Not duplicates", "重複ではない", "중복 아님", "不是重複")) }
            }
            if (writable) MoveButton(
                count = gone.size, enabled = gone.isNotEmpty() && gone.size < group.files.size,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    work.settle(group, gone)
                    onDone()
                },
            ) { Text(moveLabel(gone.size, gone.sumOf { it.size })) }
        }
    }
}

private fun moveLabel(count: Int, bytes: Long): String =
    if (count == 0) tr("都留着，没有要移的", "Nothing to move", "移動なし", "옮길 것 없음", "都留著，沒有要移的")
    else tr("移走 $count 个（${ImportOrganizer.sizeText(bytes)}）", "Move $count away (${ImportOrganizer.sizeText(bytes)})", "$count 件を移動（${ImportOrganizer.sizeText(bytes)}）", "${count}개 옮기기(${ImportOrganizer.sizeText(bytes)})", "移走 $count 個（${ImportOrganizer.sizeText(bytes)}）")

@Composable
private fun AlikeRow(file: AlikeFile, writable: Boolean, on: Boolean, frames: List<ByteArray>, onPlay: () -> Unit, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(enabled = writable && !file.locked) { onChange(!on) }.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (writable) Checkbox(checked = on, enabled = !file.locked, onCheckedChange = onChange)
            Shot(videoThumbnailUrlOf(file.hash, large = true), Modifier.width(120.dp), onPlay)
            Column(Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.bodySmall)
                Note(file.folder)
                Note(
                    details(file.seconds, file.width, file.height, file.size) + subtitleText(file.subtitles) +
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

private fun subtitleText(count: Int): String = if (count > 0) tr(" · 字幕 $count", " · $count subtitles", " · 字幕 $count", " · 자막 $count", " · 字幕 $count") else ""

@Composable
private fun CodePage(work: DuplicateWork, group: SameCode, padding: PaddingValues, onPlay: (FileStat, List<FileStat>) -> Unit, writable: Boolean, onDone: () -> Unit) {
    var kept by rememberSaveable(group.key) { mutableStateOf(group.copies.map { it.row.id }) }
    val gone = group.copies.filter { it.row.id !in kept }
    val videos = remember(group) { group.copies.map { it.asVideo() } }
    Column(Modifier.padding(padding).fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            if (writable) Note(tr("点画面看。勾上的留着，没勾的移到 /_待删除/重复。", "Tap a picture to watch. Ticked ones stay, the rest go to /_待删除/重复.", "画像をタップで再生。チェックした方を残します。", "그림을 누르면 재생. 선택한 것을 남깁니다.", "點畫面看。勾上的留著，沒勾的移到 /_待删除/重复。"))
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
            items(group.copies, key = { it.row.id }) { copy ->
                val on = copy.row.id in kept
                val change = { kept = if (on) kept - copy.row.id else kept + copy.row.id }
                Row(Modifier.fillMaxWidth().clickable(enabled = writable) { change() }.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (writable) Checkbox(checked = on, onCheckedChange = { change() })
                    Shot(videos.first { it.id == copy.row.id }.thumbnailLink, Modifier.width(120.dp), onPlay = { onPlay(videos.first { it.id == copy.row.id }, videos) })
                    Column(Modifier.weight(1f)) {
                        Text(copy.where, style = MaterialTheme.typography.bodySmall)
                        Note(details(copy.row.duration, copy.row.width, copy.row.height, copy.row.size) + subtitleText(copy.subtitles.size))
                    }
                }
            }
        }
        if (writable) Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            MoveButton(
                count = gone.size, enabled = kept.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    work.settle(group, gone)
                    onDone()
                },
            ) { Text(moveLabel(gone.size, gone.sumOf { it.row.size })) }
        }
    }
}

@Composable
private fun MoveButton(count: Int, onClick: () -> Unit, modifier: Modifier, enabled: Boolean = true,
                       content: @Composable () -> Unit) {
    val ios = LocalAppearance.current.iosUnified
    var confirm by remember(count) { mutableStateOf(false) }
    Button(enabled = enabled && (!ios || count > 0), modifier = modifier,
        onClick = { if (ios) confirm = true else onClick() }) { content() }
    if (ios && enabled && confirm) PikoDialog(
        onDismissRequest = { confirm = false },
        title = { Text("确认移动 $count 个重复文件？") },
        text = { Text("所选文件将移至 /_待删除/重复。请核对保留的文件和移动范围。") },
        confirmButton = {
            TextButton(onClick = {
                if (confirm && ViewerMode.gate?.writes in listOf(ViewerWrites.LIBRARY, ViewerWrites.ALL)) {
                    confirm = false
                    onClick()
                }
            }) { Text("确认移动") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}

private const val MOST_FRAMES = 6
