package dev.piko.shared.viewer.player

import dev.piko.shared.media.PlayableMediaInfo
import dev.piko.shared.media.qualityName

/** 网盘转好的一档。 */
class Transcode(val name: String, val height: Int)

/** 能换的几档，画面大的在前。 */
fun PlayableMediaInfo.transcodes(): List<Transcode> = availableVariants
    .filter { !it.isOrigin && it.video != null && it.link.url.isNotBlank() }
    .mapNotNull { variant -> variant.qualityName?.let { Transcode(it, variant.video?.height ?: 0) } }
    .distinctBy { it.name }
    .sortedByDescending { it.height }

/** 每次播放最多自动试两档。没有限制时，未知尺寸的档位放最后。 */
fun recoveryTranscodes(available: List<Transcode>, maxHeight: Int, failed: Set<String>, remaining: Int): List<String> =
    available.sortedByDescending { it.height }
        .filter { it.name.isNotBlank() && it.name !in failed && (maxHeight <= 0 || it.height in 1..maxHeight) }
        .map { it.name }
        .distinct()
        .take(remaining.coerceIn(0, 2))
