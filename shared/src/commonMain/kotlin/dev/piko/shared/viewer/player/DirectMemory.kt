package dev.piko.shared.viewer.player

enum class NetKind { WIFI, OTHER }

/**
 * 记着系统直接从网盘放顺不顺：在这种网络上连着卡过两次，就先用本机地址放一阵，过后再试一次。
 * 直接放省电，但只有一条连接，远的线路上可能不够快；本机地址能几条一起取。
 */
class DirectMemory(private val marks: PlayerMarks, private val now: () -> Long) {
    private class Record(val stalls: Int, val at: Long)

    fun allows(net: NetKind): Boolean {
        val record = read(net)
        if (record.stalls < TRIES) return true
        val rest = if (record.stalls == TRIES) REST else LONG_REST
        // 时间往回拨过的不算，免得一直不放
        return now() - record.at !in 0 until rest
    }

    /** 直接放着好好的放了一阵。 */
    fun worked(net: NetKind) = marks.write(key(net), null)

    /** 直接放卡住、放不了，改用了本机地址。 */
    fun stalled(net: NetKind) = marks.write(key(net), "${(read(net).stalls + 1).coerceAtMost(TRIES + 1)},${now()}")

    private fun read(net: NetKind): Record {
        val (stalls, at) = marks.read(key(net))?.split(',')?.takeIf { it.size == 2 } ?: return Record(0, 0)
        return Record(stalls.toIntOrNull() ?: 0, at.toLongOrNull() ?: 0)
    }

    private fun key(net: NetKind) = "viewer.direct.${net.name.lowercase()}"

    companion object {
        private const val TRIES = 2
        const val REST = 2 * 3_600_000L
        const val LONG_REST = 12 * 3_600_000L
    }
}
