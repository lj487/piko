package dev.piko.ui.viewer.tv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.piko.shared.state.BrowserAuthState
import dev.piko.shared.state.LoginState
import dev.piko.ui.LocalPikoServices
import kotlinx.coroutines.delay

/** 电视登录：手机扫二维码，或用遥控器输账号密码。都走闸门放行的登录接口。 */
@Composable
internal fun TvLogin(qr: (String) -> TvQr?) {
    val manager = LocalPikoServices.current.clientManager
    val scope = rememberCoroutineScope()
    val state = remember { LoginState(manager, scope, manager.expiredPrefill) }
    val first = remember { FocusRequester() }
    DisposableEffect(state) { onDispose { state.cancelGoogleLogin() } }
    LaunchedEffect(Unit) {
        delay(100)
        runCatching { first.requestFocus() }
    }
    Row(Modifier.fillMaxSize().padding(64.dp), horizontalArrangement = Arrangement.spacedBy(64.dp)) {
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(tv("扫码登录", "Sign in with a phone"), style = MaterialTheme.typography.headlineSmall)
            when (val auth = state.browserAuth) {
                BrowserAuthState.Idle -> TvAction(tv("显示二维码", "Show QR code"), Modifier.focusRequester(first)) { state.startGoogleLogin(openUrl = {}) }
                BrowserAuthState.Starting -> CircularProgressIndicator()
                is BrowserAuthState.AwaitingConfirmation -> {
                    val code = remember(auth.qrLoginUrl) { qr(auth.qrLoginUrl) }
                    if (code != null) QrCode(code)
                    Text(tv("用手机扫码，在打开的网页上确认", "Scan, then confirm on the page that opens"))
                    Text(tv("确认码 ${auth.userCode}", "Code ${auth.userCode}"), style = MaterialTheme.typography.titleMedium)
                    TvAction(tv("取消", "Cancel")) { state.cancelGoogleLogin() }
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            Text(tv("账号密码", "Account and password"), style = MaterialTheme.typography.headlineSmall)
            Field(tv("邮箱", "Email"), state.account, password = false, last = false, state::updateAccount) {}
            Field(tv("密码", "Password"), state.password, password = true, last = true, state::updatePassword) { state.login() }
            TvAction(if (state.isLoggingIn) tv("正在登录…", "Signing in…") else tv("登录", "Sign in"), enabled = state.canSubmit) { state.login() }
            state.errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** 遥控器上下能走出输入框，确认键弹出屏幕键盘。 */
@Composable
private fun Field(label: String, value: String, password: Boolean, last: Boolean, onChange: (String) -> Unit, onDone: () -> Unit) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else KeyboardType.Email,
            imeAction = if (last) ImeAction.Done else ImeAction.Next,
        ),
        keyboardActions = KeyboardActions(
            onNext = { focus.moveFocus(FocusDirection.Down) },
            onDone = {
                keyboard?.hide()
                onDone()
            },
        ),
        modifier = Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when (event.key) {
                Key.DirectionDown -> focus.moveFocus(FocusDirection.Down)
                Key.DirectionUp -> focus.moveFocus(FocusDirection.Up)
                Key.DirectionCenter -> {
                    keyboard?.show()
                    true
                }
                else -> false
            }
        },
    )
}

@Composable
private fun QrCode(code: TvQr) {
    Box(Modifier.background(Color.White).padding(16.dp)) {
        Canvas(Modifier.size(280.dp).width(280.dp)) {
            val cell = size.width / code.size
            for (y in 0 until code.size) for (x in 0 until code.size) {
                if (code.dark(x, y)) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
            }
        }
    }
}
