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
