package dev.piko.shared.viewer.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 马上就要落到盘上的几个小字段，应用崩了也在。 */
interface PlayerMarks {
    fun read(key: String): String?

    /** [value] 为 null 时去掉。 */
    fun write(key: String, value: String?)
}

/**
 * 看着自绘播放器有没有让应用崩掉：打开时记一笔，正常关掉就擦掉；下次启动还在，说明上次没有正常结束，
 * 这以后用系统播放器，直到用户自己再打开。离开应用时先擦掉：在后台被系统或用户关掉的不算。
 *
 * 记录里只有版本、文件类型和做到哪一步，没有片名和网址。
 */
class PlayerGuard(private val marks: PlayerMarks) {
    private val record = MutableStateFlow<String?>(null)
    private var now: String? = null
    private var step = ""
    private var away = false

    /** 上次没有正常结束的记录；没有为 null。 */
    val broken: StateFlow<String?> = record.asStateFlow()

    init {
        val left = marks.read(OPEN)
        if (left != null) {
            marks.write(BROKEN, left.take(MAX))
            marks.write(OPEN, null)
        }
        record.value = marks.read(BROKEN)
    }

    fun begin(about: String) {
        now = about
        away = false
        step("打开")
    }

    /** 做到哪一步了。 */
    fun step(word: String) {
        if (now == null) return
        step = word
        if (!away) save()
    }

    fun left() {
        if (now == null || away) return
        away = true
        marks.write(OPEN, null)
    }

    fun returned() {
        if (now == null || !away) return
        away = false
        save()
    }

    fun end() {
        if (now == null) return
        now = null
        marks.write(OPEN, null)
    }

    /** 用户又打开了自绘播放器，从头来。 */
    fun forgive() {
        marks.write(BROKEN, null)
        record.value = null
    }

    private fun save() = marks.write(OPEN, "$now · $step")

    private companion object {
        const val OPEN = "viewer.ownPlayer.open"
        const val BROKEN = "viewer.ownPlayer.broken"
        const val MAX = 400
    }
}

/** 自绘播放器的开关；没有自绘播放器的平台上 [guard] 为 null。 */
object OwnPlayer {
    var guard: PlayerGuard? = null
}
