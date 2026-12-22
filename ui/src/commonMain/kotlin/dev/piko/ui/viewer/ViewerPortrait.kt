package dev.piko.ui.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.piko.shared.viewer.PORTRAIT_MATTE
import dev.piko.shared.viewer.PORTRAIT_RATIO
import dev.piko.shared.viewer.PictureWork
import dev.piko.shared.viewer.PortraitCrop
import dev.piko.ui.theme.LocalAppearance
import kotlinx.coroutines.launch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.TextButton
import dev.piko.ui.components.PikoDialog
import dev.piko.ui.components.PikoDialogConfirm
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.FaceAngle
import dev.piko.shared.viewer.FaceMatch
import dev.piko.shared.viewer.FaceOption
import dev.piko.shared.viewer.HeadShot
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.ShotCheck
import dev.piko.shared.viewer.ViewOnlyException
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.pickFaces
import dev.piko.ui.components.PikoSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap

/**
 * 重新获取头像：从这个人自己的海报、截图和视频里找本人的脸，一张张列出来，点选后预览确认。不用网站上的照片。
 * 「像不像」「角度」改了就在已经找到的里重挑，不用再找；选的记在设置里。
 */
@Composable
internal fun PortraitSheet(data: ViewerData, person: Person, onDismiss: () -> Unit, onNotice: (String) -> Unit) {
    val work = data.work?.pictures ?: return
    val ios = LocalAppearance.current.iosUnified
    var previous by remember(person.id, person.avatarHash) { mutableStateOf<HeadShot?>(null) }
    if (ios) LaunchedEffect(person, work) { previous = work.previousPortrait(person) }
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    var round by remember(person.id) { mutableIntStateOf(0) }
    val options = remember(person.id) { mutableStateListOf<FaceOption>() }
    val prepared = remember(person.id) { mutableStateListOf<HeadShot>() }
    var busy by remember(person.id) { mutableStateOf(true) }
    var problem by remember(person.id) { mutableStateOf<String?>(null) }
    var looked by remember(person.id) { mutableStateOf(0 to 0) }
    // 页面关了，认脸模型放掉
    DisposableEffect(work) { onDispose { work.doneWithFaces() } }
    LaunchedEffect(person.id, round) {
        busy = true
        problem = null
        looked = 0 to 0
        try {
            val count = if (round == 0) work.preparedHeads(person) { shot ->
                withContext(Dispatchers.Main) { prepared += shot }
            } else 0
            if (count == 0 || round > 0) work.faceOptions(
                person,
                round,
                onProgress = { done, total -> withContext(Dispatchers.Main) { looked = done to total } },
            ) { option -> withContext(Dispatchers.Main) { options += option } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ViewOnlyException) {
            problem = e.errorDescription
        } catch (e: Exception) {
            problem = data.failed(e).label
        }
        busy = false
    }
    val picked = remember(options.size, choices.faceMatch, choices.faceAngle) { pickFaces(options.toList(), choices.faceMatch, choices.faceAngle) }
    val shown = remember(prepared.size, picked.shots) { prepared.toList() + picked.shots }
    val title = tr("给「${person.name}」换头像", "New portrait for “${person.name}”", "「${person.name}」の顔写真", "'${person.name}' 프로필 사진", "給「${person.name}」換頭像")
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        var candidate by remember(person.id) { mutableStateOf<HeadShot?>(null) }
        candidate?.let { shot ->
            PortraitConfirmation(work, person, shot, ios, title, onCancel = { candidate = null }) { chosen ->
                candidate = null
                sheet.hideThen {
                    data.useHead(person.id, chosen) { failure ->
                        onNotice(failure ?: tr("换好了，已提交云端修改", "Changed. Cloud edit submitted", "変更をクラウドに送信しました", "클라우드에 변경 사항을 보냈습니다", "換好了，已提交雲端修改"))
                    }
                }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!sheet.isSideSheet) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, modifier = Modifier.weight(1f))
                    // 下拉要拉一段才关，给个按钮一点就关
                    IconButton(onClick = { sheet.hideThen {} }) {
                        Icon(Icons.Outlined.Close, contentDescription = tr("关闭", "Close", "閉じる", "닫기", "關閉"))
                    }
                }
            }
            previous?.let { saved ->
                TextButton(onClick = { candidate = saved }) {
                    Text(tr("重新调整当前头像", "Reframe current portrait", "現在の写真を再調整", "현재 사진 조정", "重新調整目前頭像"))
                }
            }
            val progress = if (busy && looked.second > 0) tr("（看了 ${looked.first}/${looked.second}）", " (${looked.first}/${looked.second} looked at)", "（${looked.first}/${looked.second}）", "(${looked.first}/${looked.second})", "（看了 ${looked.first}/${looked.second}）") else ""
            if (prepared.isNotEmpty()) Note(tr("前 ${prepared.size} 张为云端预处理候选（仅质量合格，身份未核实），点选前请确认本人。再找一批可实时搜索。", "First ${prepared.size} are cloud-prepared quality candidates (identity not verified). Confirm before selecting; Find more searches live.", "先頭 ${prepared.size} 枚は画質のみ確認済みです。本人か確認してください。", "처음 ${prepared.size}장은 품질만 확인된 후보입니다. 본인인지 확인하세요.", "前 ${prepared.size} 張為雲端預處理候選（僅品質合格，身分未核實），請先確認本人。"))
            Note(
                when {
                    problem != null -> problem.orEmpty()
                    !busy && prepared.isNotEmpty() && picked.shots.isEmpty() -> tr("已读取预处理候选，无需重新抽帧", "Prepared candidates loaded without video extraction", "候補を読み込みました", "후보를 불러왔습니다", "已讀取預處理候選，無需重新擷取")
                    !busy && picked.shots.isEmpty() && options.isNotEmpty() -> tr(
                        "找到 ${options.size} 张脸，按现在的「像不像」「角度」没有合适的；放宽一点，或者再找一批",
                        "${options.size} faces found, none fit the current match and angle. Loosen them or find more",
                        "${options.size} 件の顔が見つかりましたが、条件に合うものがありません",
                        "얼굴 ${options.size}개를 찾았지만 조건에 맞는 것이 없습니다",
                        "找到 ${options.size} 張臉，按現在的「像不像」「角度」沒有合適的；放寬一點，或者再找一批",
                    )
                    !busy && picked.shots.isEmpty() -> tr("没找到够清楚的本人的脸，再找一批看别的地方", "No clear face of this person found. Try another batch", "本人のはっきりした顔が見つかりません。もう一度お試しください", "본인의 또렷한 얼굴을 찾지 못했습니다. 다시 찾아보세요", "沒找到夠清楚的本人的臉，再找一批看別的地方")
                    picked.how == ShotCheck.SAMPLE -> tr("和电脑认过的本人的脸比过，只列本人的，点选后预览确认", "Compared with this person's known face; only theirs are shown. Tap to preview", "既知の顔と照合済み。本人のみ表示。タップで確認", "알려진 얼굴과 비교해 본인만 표시합니다. 눌러서 바꾸기", "和電腦認過的本人的臉比過，只列本人的，點選後預覽確認") + progress
                    picked.how == ShotCheck.MOST_SEEN -> tr("列的是在这个人最多片子里都出现的那张脸，点选后预览确认", "Showing the face seen in most of this person's videos. Tap to preview", "最も多くの動画に出てくる顔を表示。タップで確認", "가장 많은 동영상에 나오는 얼굴입니다. 눌러서 바꾸기", "列的是在這個人最多片子裡都出現的那張臉，點選後預覽確認") + progress
                    picked.how == ShotCheck.UNSURE -> tr("还分不出哪张是本人，可能有别人的脸；再找一批会看更多片子", "Cannot tell who is who yet; other people may be shown. Find more to look at other videos", "まだ本人を判別できず、他の人が含まれる可能性があります", "아직 본인을 구별하지 못해 다른 사람이 섞일 수 있습니다", "還分不出哪張是本人，可能有別人的臉；再找一批會看更多片子") + progress
                    picked.how == ShotCheck.NO_MODEL -> tr("手机上没有认脸模型，可能有别人的脸；在「我的」里装上模型就只列本人的", "No face model on this phone, so other people may be shown. Install it in Me to show only this person", "顔モデルがないため他の人が含まれる可能性があります", "얼굴 모델이 없어 다른 사람이 섞일 수 있습니다", "手機上沒有認臉模型，可能有別人的臉；在「我的」裡裝上模型就只列本人的") + progress
                    else -> tr("从自己的海报、截图和视频里找本人的脸…", "Looking for this person's face in their own posters and videos…", "本人のポスターと動画から探しています…", "본인의 포스터와 동영상에서 찾는 중…", "從自己的海報、截圖和影片裡找本人的臉…") + progress
                },
            )
            // 没有认脸模型时认不出像不像，只能挑角度
            if (picked.how != ShotCheck.NO_MODEL) {
                ChipRow {
                    Text(tr("像不像", "Match", "一致度", "일치도", "像不像"), style = MaterialTheme.typography.labelLarge)
                    FaceMatch.entries.forEach { each ->
                        Chip(matchLabel(each), selected = choices.faceMatch == each) { data.settings.change { it.copy(faceMatch = each) } }
                    }
                }
            }
            ChipRow {
                Text(tr("角度", "Angle", "角度", "각도", "角度"), style = MaterialTheme.typography.labelLarge)
                FaceAngle.entries.forEach { each ->
                    Chip(angleLabel(each), selected = choices.faceAngle == each) { data.settings.change { it.copy(faceAngle = each) } }
                }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(96.dp),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 160.dp),
        ) {
            items(shown) { shot ->
                val picture = remember(shot) { runCatching { shot.bytes.decodeToImageBitmap() }.getOrNull() } ?: return@items
                Image(
                    picture,
                    contentDescription = tr("用这一张", "Use this one", "この画像にする", "이 사진 사용", "用這一張"),
                    contentScale = if (ios) ContentScale.Fit else ContentScale.Crop,
                    modifier = Modifier.aspectRatio(PORTRAIT_RATIO).clip(RoundedCornerShape(if (ios) 14.dp else 8.dp)).clickable {
                        candidate = shot
                    },
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilledTonalButton(onClick = { round++ }, enabled = !busy, modifier = Modifier.weight(1f)) {
                Text(if (busy) tr("正在找…", "Searching…", "探しています…", "찾는 중…", "正在找…") else tr("再找一批", "Find more", "もっと探す", "더 찾기", "再找一批"))
            }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
    }
}

private fun matchLabel(match: FaceMatch): String = when (match) {
    FaceMatch.STRICT -> tr("严格", "Strict", "厳しめ", "엄격", "嚴格")
    FaceMatch.NORMAL -> tr("适中", "Normal", "普通", "보통", "適中")
    FaceMatch.LOOSE -> tr("宽松", "Loose", "ゆるめ", "느슨", "寬鬆")
}

private fun angleLabel(angle: FaceAngle): String = when (angle) {
    FaceAngle.FRONT -> tr("只要正脸", "Front only", "正面のみ", "정면만", "只要正臉")
    FaceAngle.SLIGHT -> tr("微侧也行", "Slightly turned", "少し横向きも", "살짝 옆도", "微側也行")
    FaceAngle.ANY -> tr("不限", "Any", "制限なし", "제한 없음", "不限")
}


@Composable
private fun PortraitConfirmation(
    work: PictureWork, person: Person, shot: HeadShot, editable: Boolean,
    title: String, onCancel: () -> Unit, onConfirm: (HeadShot) -> Unit,
) {
    val original = if (editable) shot.source ?: shot.bytes else shot.bytes
    val image = remember(original) { original.decodeToImageBitmap() }
    val fit = remember(image) { PortraitCrop.fit(image.width, image.height) }
    var face by remember(shot) { mutableStateOf(shot.face.takeIf { shot.source != null }) }
    if (editable && face == null) LaunchedEffect(original) { face = work.singleFace(original) }
    val automatic = remember(face, image) { face?.let { PortraitCrop.automatic(image.width, image.height, it) } }
    var crop by remember(shot) {
        mutableStateOf(shot.framing?.takeIf { it.validFor(image.width, image.height) } ?: automatic ?: fit)
    }
    var saving by remember(shot) { mutableStateOf(false) }
    var failed by remember(shot) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    PikoDialog(
        onDismissRequest = { if (!saving) onCancel() },
        title = { Text(title) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                if (editable) {
                    Canvas(
                        Modifier.heightIn(max = 222.dp).aspectRatio(PORTRAIT_RATIO)
                            .clip(RoundedCornerShape(14.dp)).background(Color(PORTRAIT_MATTE))
                            .semantics { contentDescription = person.name }
                            .pointerInput(image, saving) {
                                if (saving) return@pointerInput
                                detectTransformGestures { center, pan, zoom, _ ->
                                    crop = crop.transform(image.width, image.height,
                                        center.x.toDouble() / size.width, center.y.toDouble() / size.height,
                                        pan.x.toDouble() / size.width, pan.y.toDouble() / size.height, zoom.toDouble())
                                    failed = false
                                }
                            },
                    ) {
                        val frame = crop.box()
                        val factor = size.width / frame.width
                        withTransform({
                            translate(-frame.left * factor, -frame.top * factor)
                            scale(factor, factor, Offset.Zero)
                        }) { drawImage(image) }
                    }
                    Row {
                        TextButton(enabled = !saving, onClick = { crop = fit; failed = false }) {
                            Text(tr("显示全图", "Fit image", "全体表示", "전체 보기", "顯示全圖"))
                        }
                        automatic?.let { auto ->
                            TextButton(enabled = !saving, onClick = { crop = auto; failed = false }) {
                                Text(tr("智能取景", "Auto frame", "自動調整", "자동 맞춤", "智慧取景"))
                            }
                        }
                    }
                    Note(if (failed) tr("无法保存这个范围，请调整后重试", "Adjust the frame and try again", "範囲を調整してください", "범위를 조정해 주세요", "無法儲存這個範圍，請調整後重試")
                        else tr("拖动或双指缩放，核对本人后再提交云端。", "Drag or pinch to frame. Verify the person before uploading.", "ドラッグやピンチで調整し、本人を確認してから送信してください。", "드래그하거나 두 손가락으로 확대하여 인물을 확인한 후 업로드하세요.", "拖動或雙指縮放，核對本人後再提交雲端。"))
                } else {
                    Image(image, contentDescription = person.name, modifier = Modifier.heightIn(max = 240.dp))
                    Note(tr("画质合格不代表身份正确。请核对本人后再提交云端修改。",
                        "Image quality does not verify identity. Check the person before submitting the cloud edit.",
                        "画質だけでは本人と確認できません。送信前にご確認ください。", "",
                        "畫質合格不代表身分正確。請核對本人後再提交雲端修改。"))
                }
            }
        },
        confirmButton = {
            PikoDialogConfirm(tr("确认更换", "Change portrait", "変更する", "변경", "確認更換"), enabled = !saving, onClick = {
                if (!editable || (shot.source == null && crop == fit)) {
                    onConfirm(shot)
                } else {
                    saving = true
                    val selected = crop
                    scope.launch {
                        val adjusted = try { work.adjustedPortrait(shot, selected) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        if (adjusted == null) {
                            saving = false
                            failed = true
                        } else onConfirm(adjusted)
                    }
                }
            })
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onCancel) { Text(tr("取消", "Cancel", "キャンセル", "취소", "取消")) }
        },
    )
}
