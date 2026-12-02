package dev.piko.ui.viewer

import androidx.compose.foundation.Image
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.HeadShot
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ShotCheck
import dev.piko.shared.viewer.ViewOnlyException
import dev.piko.ui.components.PikoSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.decodeToImageBitmap

/** 重新获取头像：从这个人自己的海报、截图和视频里找脸，一张张列出来，点一张就换。不用网站上的照片。 */
@Composable
internal fun PortraitSheet(data: ViewerData, person: Person, onDismiss: () -> Unit, onNotice: (String) -> Unit) {
    val work = data.work?.pictures ?: return
    var round by remember(person.id) { mutableIntStateOf(0) }
    val shots = remember(person.id) { mutableStateListOf<HeadShot>() }
    var busy by remember(person.id) { mutableStateOf(true) }
    var problem by remember(person.id) { mutableStateOf<String?>(null) }
    var check by remember(person.id) { mutableStateOf<ShotCheck?>(null) }
    LaunchedEffect(person.id, round) {
        busy = true
        problem = null
        try {
            check = work.headShots(person, round) { shot -> withContext(Dispatchers.Main) { shots += shot } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ViewOnlyException) {
            problem = e.errorDescription
        } catch (e: Exception) {
            problem = data.failed(e).label
        }
        busy = false
    }
    val title = tr("给「${person.name}」换头像", "New portrait for “${person.name}”", "「${person.name}」の顔写真", "'${person.name}' 프로필 사진", "給「${person.name}」換頭像")
    PikoSheet(onDismissRequest = onDismiss, sideSheetTitle = title, maxHeightFraction = 0.9f) {
        val sheet = this
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!sheet.isSideSheet) Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2)
            Note(
                when {
                    problem != null -> problem.orEmpty()
                    !busy && shots.isEmpty() -> tr("没找到够清楚的本人的脸，再找一批看别的地方", "No clear face of this person found. Try another batch", "本人のはっきりした顔が見つかりません。もう一度お試しください", "본인의 또렷한 얼굴을 찾지 못했습니다. 다시 찾아보세요", "沒找到夠清楚的本人的臉，再找一批看別的地方")
                    check == ShotCheck.SAMPLE -> tr("和电脑认过的本人的脸比过，只列本人的，点一张就换", "Compared with this person's known face; only theirs are shown. Tap one to use it", "既知の顔と照合済み。本人のみ表示。タップで変更", "알려진 얼굴과 비교해 본인만 표시합니다. 눌러서 바꾸기", "和電腦認過的本人的臉比過，只列本人的，點一張就換")
                    check == ShotCheck.MOST_SEEN -> tr("列的是在这个人最多片子里都出现的那张脸，点一张就换", "Showing the face seen in most of this person's videos. Tap one to use it", "最も多くの動画に出てくる顔を表示。タップで変更", "가장 많은 동영상에 나오는 얼굴입니다. 눌러서 바꾸기", "列的是在這個人最多片子裡都出現的那張臉，點一張就換")
                    check == ShotCheck.UNSURE -> tr("这一批分不出哪张是本人，可能有别人的脸；再找一批会看更多片子", "Could not tell who is who in this batch; other people may be shown. Find more to look at other videos", "このバッチでは本人を判別できず、他の人が含まれる可能性があります", "이번에는 본인을 구별하지 못해 다른 사람이 섞일 수 있습니다", "這一批分不出哪張是本人，可能有別人的臉；再找一批會看更多片子")
                    check == ShotCheck.NO_MODEL -> tr("手机上没有认脸模型，可能有别人的脸；在「我的」里装上模型就只列本人的", "No face model on this phone, so other people may be shown. Install it in Me to show only this person", "顔モデルがないため他の人が含まれる可能性があります", "얼굴 모델이 없어 다른 사람이 섞일 수 있습니다", "手機上沒有認臉模型，可能有別人的臉；在「我的」裡裝上模型就只列本人的")
                    else -> tr("从自己的海报、截图和视频里找本人的脸…", "Looking for this person's face in their own posters and videos…", "本人のポスターと動画から探しています…", "본인의 포스터와 동영상에서 찾는 중…", "從自己的海報、截圖和影片裡找本人的臉…")
                },
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(96.dp),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 160.dp),
        ) {
            items(shots) { shot ->
                val picture = remember(shot) { runCatching { shot.bytes.decodeToImageBitmap() }.getOrNull() } ?: return@items
                Image(
                    picture,
                    contentDescription = tr("用这一张", "Use this one", "この画像にする", "이 사진 사용", "用這一張"),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp)).clickable {
                        sheet.hideThen {
                            data.useHead(person.id, shot) { failure ->
                                onNotice(failure ?: tr("换好了，电脑一两分钟内读到", "Changed. The computer reads it within a minute or two", "変更しました。パソコンが1～2分で読み取ります", "바꿨습니다. 컴퓨터가 1~2분 안에 읽습니다", "換好了，電腦一兩分鐘內讀到"))
                            }
                        }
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
