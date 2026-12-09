package dev.piko.desktop

import dev.piko.shared.i18n.tr
import dev.piko.shared.state.OfflinePollPolicy

/** Only the desktop application opts in. Mobile callers use the unchanged default. */
internal object DesktopOfflinePollPolicy : OfflinePollPolicy {
    override fun authenticationFailureMessage(error: Throwable): String? =
        if (DownloadFailures.fromThrowable(error).category != "auth") null else tr(
            "登录或安全验证失败，请完成验证后手动刷新",
            "Sign-in or security verification failed; verify and refresh manually",
            "ログインまたは認証に失敗しました。認証後に手動更新してください",
            "로그인 또는 인증 실패. 인증 후 수동으로 새로 고침하세요",
            "登入或安全驗證失敗，請完成驗證後手動重新整理",
        )

    override fun delayMillis(intervalMs: Long, failures: Int, authBlocked: Boolean): Long {
        if (authBlocked) return 4_000L
        if (failures <= 0) return intervalMs
        return (intervalMs.coerceIn(1L, 120_000L) * (1L shl failures.coerceIn(0, 5))).coerceAtMost(120_000L)
    }
}
