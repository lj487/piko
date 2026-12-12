package dev.piko.shared.viewer

import dev.piko.shared.i18n.tr
import io.github.nihildigit.pikpak.PikPakException
import kotlinx.io.IOException

/** 没读到的原因。[code] 写在界面和诊断里，不含片名和人名。 */
enum class LoadProblem(val code: String) {
    NOT_SIGNED_IN("P1"),
    OFFLINE("P2"),
    BUSY("P3"),
    REFUSED("P4"),
    SERVER("P5"),
    NO_INDEX("P6"),
    BAD_INDEX("P7"),
    NEWER_INDEX("P8"),
    GONE("P9"),
    UNKNOWN("P0"),
    ;

    val retryIndexRead: Boolean get() = this == OFFLINE || this == SERVER || this == UNKNOWN

    val text: String
        get() = when (this) {
            NOT_SIGNED_IN -> tr("没有登录", "Not signed in", "ログインしていません", "로그인되지 않음", "沒有登入")
            OFFLINE -> tr("网络连接失败或请求超时", "Connection failed or timed out", "接続できません", "연결할 수 없음", "連不上網")
            BUSY -> tr("网盘要求停一停，过几分钟再试", "The drive is busy. Try again in a few minutes", "しばらく待ってから再試行してください", "잠시 후 다시 시도해 주세요", "網盤要求停一停，過幾分鐘再試")
            REFUSED -> tr("网盘拒绝了，可能要重新登录", "The drive refused. You may need to sign in again", "拒否されました。再ログインが必要かもしれません", "거부됨. 다시 로그인해야 할 수 있습니다", "網盤拒絕了，可能要重新登入")
            SERVER -> tr("网盘出错了，过会儿再试", "The drive had an error. Try again later", "ドライブのエラーです。後でお試しください", "드라이브 오류입니다. 나중에 다시 시도해 주세요", "網盤出錯了，過會兒再試")
            NO_INDEX -> tr("网盘里还没有人物索引", "No people index in the drive yet", "人物索引がまだありません", "아직 인물 색인이 없습니다", "網盤裡還沒有人物索引")
            BAD_INDEX -> tr("人物索引读不懂", "The people index cannot be read", "人物索引を読み取れません", "인물 색인을 읽을 수 없습니다", "人物索引讀不懂")
            NEWER_INDEX -> tr("人物索引是新格式，要更新应用", "The index is newer than this app", "索引が新しい形式です。アプリを更新してください", "색인이 새 형식입니다. 앱을 업데이트하세요", "人物索引是新格式，要更新應用")
            GONE -> tr("这个人物已经不在索引里", "This person is no longer in the index", "この人物は索引にありません", "이 인물은 색인에 없습니다", "這個人物已經不在索引裡")
            UNKNOWN -> tr("没读到，原因不明", "Could not load", "読み込めませんでした", "불러오지 못했습니다", "沒讀到，原因不明")
        }

    val label: String get() = "$text（$code）"
}

class LoadFailure(val problem: LoadProblem) : Exception(problem.name)

fun problemOf(error: Throwable): LoadProblem {
    // SDK errors may wrap a transport error without carrying its HTTP status.
    var offline = false
    for (cause in generateSequence(error) { it.cause }.take(6)) {
        if (cause is LoadFailure) return cause.problem
        val status = (cause as? PikPakException)?.httpStatus
        when {
            status == 408 -> return LoadProblem.OFFLINE
            status == 429 -> return LoadProblem.BUSY
            status == 401 || status == 403 -> return LoadProblem.REFUSED
            status != null && status in 500..599 -> return LoadProblem.SERVER
            cause is IOException || cause::class.simpleName.orEmpty().contains("Timeout") -> offline = true
        }
    }
    return if (offline) LoadProblem.OFFLINE else LoadProblem.UNKNOWN
}
