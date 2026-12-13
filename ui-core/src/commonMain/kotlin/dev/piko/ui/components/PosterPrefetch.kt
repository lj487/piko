package dev.piko.ui.components

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.decode.BlackholeDecoder
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import dev.piko.shared.memory.MemoryPolicy
import dev.piko.ui.LocalPikoServices
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.platform.resolveCoilModel
import dev.piko.ui.screens.drive.LocalDriveAppearancePrefs
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** One header precedes the cards. Cache only compressed images beyond the visible rows. */
@OptIn(coil3.annotation.ExperimentalCoilApi::class)
@Composable
fun PrefetchPosterPage(grid: LazyGridState, source: Any, count: Int, card: (Int) -> FileStat?) {
    val services = LocalPikoServices.current
    val concealed by services.preferences.spoilerBlurFlow.collectAsState(
        initial = services.preferences.currentSnapshot.spoilerBlurEnabled,
    )
    if (concealed) return
    val memory by services.memoryGovernor.policy.collectAsState()
    val budget by services.workloadGovernor.budget.collectAsState()
    val parallel = budget.coverPrefetchConcurrency.coerceAtMost(2)
    val clarity = LocalDriveAppearancePrefs.current.thumbnailClarity
    val context = LocalPlatformContext.current
    val platform = LocalPikoPlatform.current
    val current by rememberUpdatedState(card)
    LaunchedEffect(grid, source, count, memory, parallel, clarity) {
        if (memory != MemoryPolicy.Normal || parallel <= 0 || count == 0) return@LaunchedEffect
        val loader = SingletonImageLoader.get(context)
        val permits = Semaphore(parallel)
        snapshotFlow {
            if (grid.isScrollInProgress) 0 to 0 else {
                val items = grid.layoutInfo.visibleItemsInfo
                (items.lastOrNull()?.index ?: 0) to items.size
            }
        }.collectLatest { (next, visible) ->
            if (visible == 0 || next >= count) return@collectLatest
            delay(180)
            coroutineScope {
                for (i in next until minOf(count, next + visible)) {
                    val file = current(i) ?: continue
                    val url = file.thumbnailLink
                    if (!url.startsWith("https://", ignoreCase = true)) continue
                    val stable = file.hash.takeIf { it.isNotBlank() } ?: file.id.takeUnless { file.isFolder }
                    val key = thumbnailDiskCacheKey(url, clarity, stableId = stable) ?: continue
                    launch {
                        permits.withPermit {
                            val request = ImageRequest.Builder(context)
                                .data(platform.resolveCoilModel(resolveThumbnailModelForClarity(url, clarity)))
                                .diskCacheKey(key)
                                .memoryCacheKey(thumbnailMemoryCacheKey(url, clarity, stableId = stable))
                                .memoryCachePolicy(CachePolicy.READ_ONLY)
                                .decoderFactory(BlackholeDecoder.Factory())
                                .build()
                            loader.execute(request)
                        }
                    }
                }
            }
        }
    }
}
