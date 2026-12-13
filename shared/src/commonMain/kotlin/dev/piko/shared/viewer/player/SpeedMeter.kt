package dev.piko.shared.viewer.player

/** 加载时的实时速度：隔一会儿记一次一共收到多少，看最近 [span] 毫秒。 */
class SpeedMeter(private val span: Long = 3_000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    /** 返回每秒多少字节；刚开始、换了地方重新数时还不知道，为 null。 */
    fun add(now: Long, total: Long): Long? {
        if (samples.lastOrNull()?.let { total < it.second || now < it.first } == true) samples.clear()
        samples.addLast(now to total)
        while (samples.size > 2 && now - samples[1].first >= span) samples.removeFirst()
        val (since, before) = samples.first()
        return if (now - since < LEAST) null else (total - before) * 1_000 / (now - since)
    }

    fun reset() = samples.clear()

    companion object {
        private const val LEAST = 400L

        fun text(bytesPerSecond: Long): String {
            val kilo = bytesPerSecond / 1024
            return if (kilo < 1000) "$kilo KB/s" else "${bytesPerSecond / (1024 * 1024)}.${bytesPerSecond * 10 / (1024 * 1024) % 10} MB/s"
        }
    }
}
