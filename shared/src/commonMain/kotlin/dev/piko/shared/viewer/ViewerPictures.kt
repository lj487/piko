package dev.piko.shared.viewer

import dev.piko.shared.data.DriveAppearancePrefs
import dev.piko.shared.data.ThumbnailClarity

/**
 * 看片版的封面用网盘最大的那一档缩略图（720 宽）。
 *
 * 原版的“标准”取 240 宽，横的画面裁成竖版海报只剩 90×135 像素，放大以后很糊。网盘只有 240 和 720 两档，没有更大的。
 * 设置里选了“省流”的照旧。
 */
fun DriveAppearancePrefs.forViewer(): DriveAppearancePrefs =
    if (ViewerMode.active && thumbnailClarity == ThumbnailClarity.STANDARD) copy(thumbnailClarity = ThumbnailClarity.HIGH) else this
