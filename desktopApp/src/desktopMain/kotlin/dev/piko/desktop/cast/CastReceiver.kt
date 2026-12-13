package dev.piko.desktop.cast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import dev.piko.data.repository.isPlayableMedia
import dev.piko.desktop.DesktopSettingsStore
import dev.piko.desktop.ui.player.PlayerWindowSlot
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.ui.PikoServices
import dev.piko.ui.VideoPlayerRequest
import dev.piko.ui.components.PikoDialog
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.getFile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal class CastReceiver(services: PikoServices, settings: DesktopSettingsStore, slots: MutableList<PlayerWindowSlot>) {
    val pairing = CastPairing(currentOwner = { services.clientManager.currentClient.value })
    val name = "Piko Windows (${(System.getenv("COMPUTERNAME") ?: "PC").take(40)})"
    val id = settings.get("cast.deviceId").ifBlank {
        UUID.randomUUID().toString().also { settings.set("cast.deviceId", it) }
    }
    var port by mutableStateOf<Int?>(null)
        private set
    var discoveryReady by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    val signedIn = { services.clientManager.currentClient.value != null }
    val player = DesktopCastPlayer(slots, resolve = { fileId, position ->
        val owner = services.clientManager.currentClient.value ?: throw CastFailure(409, "login_required")
        val detail = try {
            withContext(Dispatchers.IO) { owner.getFile(fileId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw CastFailure(422, "file_unavailable")
        }
        if (services.clientManager.currentClient.value !== owner) throw CastFailure(409, "account_changed")
        val file = FileStat(kind = detail.kind, id = detail.id, parentId = detail.parentId,
            name = detail.name, mimeType = detail.mimeType, params = detail.params)
        if (!file.isPlayableMedia()) throw CastFailure(422, "unsupported_media")
        // Empty playlist lets the existing window load siblings and subtitles from this account.
        VideoPlayerRequest(fileId, detail.name, localPath = null, startMillis = position)
    })

    suspend fun run() {
        var server: CastHttpServer? = null
        var discovery: CastDiscovery? = null
        try {
            withContext(Dispatchers.IO) {
                val running = CastHttpServer(name, id, pairing, player, signedIn)
                server = running
                discovery = CastDiscovery(name, id, running.port)
            }
            port = server!!.port
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                discoveryReady = withContext(Dispatchers.IO) { discovery!!.refresh() }
                delay(10_000)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failed = true
            PikoLog.w("Cast", "Receiver stopped", error)
        } finally {
            port = null
            discoveryReady = false
            withContext(NonCancellable + Dispatchers.IO) {
                server?.close()
                discovery?.close()
            }
        }
    }
}

@Composable
internal fun CastPairingDialog(receiver: CastReceiver, onDismiss: () -> Unit) {
    val challenge by receiver.pairing.challenge.collectAsState()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(challenge) {
        while (isActive) { now = System.currentTimeMillis(); delay(1000) }
    }
    val valid = challenge?.takeIf { it.expiresAt > now }
    val dismiss = { receiver.pairing.cancelChallenge(); onDismiss() }
    PikoDialog(
        onDismissRequest = dismiss,
        title = { Text(tr("投屏配对", "Pair for casting", "キャストのペアリング", "캐스트 페어링", "投放配對")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(receiver.name)
                Text(when {
                    receiver.failed -> tr("接收服务启动失败，请重启 Piko。", "Receiver failed. Restart Piko.", "受信に失敗しました。Pikoを再起動してください。", "수신 실패. Piko를 다시 시작하세요.", "接收服務啟動失敗，請重新啟動 Piko。")
                    !receiver.signedIn() -> tr("请先在 Windows 登录 PikPak。", "Sign in to PikPak on Windows first.", "WindowsでPikPakにログインしてください。", "먼저 Windows에서 PikPak에 로그인하세요.", "請先在 Windows 登入 PikPak。")
                    valid == null -> tr("配对码已失效，请关闭后重新配对。", "Code expired. Close and pair again.", "コードが失効しました。閉じて再試行してください。", "코드가 만료되었습니다. 닫고 다시 연결하세요.", "配對碼已失效，請關閉後重新配對。")
                    else -> tr("在 iPhone 上输入此码，允许它控制本机播放。", "Enter this code on iPhone to control playback here.", "iPhoneにコードを入力して再生を操作します。", "iPhone에 이 코드를 입력하여 재생을 제어하세요.", "在 iPhone 上輸入此碼，允許它控制本機播放。")
                })
                Text(valid?.code ?: "------", style = MaterialTheme.typography.headlineLarge)
                if (!receiver.discoveryReady && !receiver.failed) {
                    Text(tr("正在等待可用的局域网发现服务。", "Waiting for LAN discovery.", "LAN検出を待っています。", "LAN 검색 대기 중입니다.", "正在等待可用的區域網路探索服務。"))
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(tr("关闭", "Close", "閉じる", "닫기", "關閉")) } },
        dismissButton = {
            TextButton(onClick = { receiver.pairing.reset(); onDismiss() }) {
                Text(tr("断开遥控", "Disconnect remote", "リモコンを解除", "리모컨 연결 해제", "中斷遙控"))
            }
        },
    )
}
