package dev.piko.ui.ios

import coil3.PlatformContext
import coil3.SingletonImageLoader
import dev.piko.shared.auth.createIosSessionStore
import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.data.IosPikoTreeDatabaseFactory
import dev.piko.shared.download.IosPikoSegmentDownloader
import dev.piko.shared.download.PikoDownloadCoordinator
import dev.piko.shared.download.createIosDownloadStorage
import dev.piko.shared.media.IosClipCache
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.auth.IosKeychainVault
import dev.piko.shared.network.createIosAuxiliaryHttpClient
import dev.piko.shared.network.createIosGatedClients
import dev.piko.shared.preferences.createIosPreferences
import dev.piko.shared.scrape.MetaTubeService
import dev.piko.shared.storage.IosAppDirectories
import dev.piko.shared.storage.SandboxPaths
import dev.piko.shared.sync.PortableSyncCipher
import dev.piko.shared.upload.createIosUploadSources
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.faces.AccelerateMath
import dev.piko.shared.viewer.faces.faceKit
import dev.piko.ui.PikoServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * iOS 入口拼一份 [PikoServices]，与桌面 `createServices` 同构：会话存 Keychain，切片缓存落
 * 应用私有 caches，下载目录固定在本应用沙箱里，刮削走 darwin 的 HTTP 客户端。
 *
 * 同步加密用 commonMain 的 [PortableSyncCipher]：iOS 没有 JDK 的 SecretKeyFactory，但 PBKDF2 与
 * AES-GCM 都是同一份可移植代码，密文格式与桌面的 JvmSyncCipher 逐字节一致（桌面侧有对拍测试）。
 * 片段截取与转封装由 [IosPikoSegmentDownloader] 走 AVFoundation 的直通导出，已接上。
 */
fun createIosServices(
    directories: IosAppDirectories,
    appScope: CoroutineScope,
    /** Keychain 的 service 名，包名变形，跨版本必须稳定，不然读不回已存的会话。 */
    keychainService: String,
): PikoServices {
    // 看片版：先立闸门，后面的偏好、网络与界面都照它来
    val gate = ViewOnlyGate().also { ViewerMode.gate = it }
    val preferences = createIosPreferences(directories, "$keychainService.preferences")
    val clientManager = PikoClientManager(createIosSessionStore(keychainService), appScope, gated = createIosGatedClients(gate))
    val clipCache = IosClipCache(SandboxPaths.resolveDirectory(directories.caches, "clip-cache"))
    val mediaRepository = PikoMediaRepository(
        clientManager,
        preferences,
        clipCache = clipCache,
    )
    val cacheStore: PikoCacheStore = FilePikoCacheStore(SandboxPaths.resolveDirectory(directories.caches, "cache"))
    val storyboardCache = dev.piko.shared.media.storyboard.FileStoryboardCache(
        SandboxPaths.resolveDirectory(directories.caches, "storyboards"),
    )
    val downloadManager = PikoDownloadCoordinator(
        clientManager,
        preferences,
        createIosDownloadStorage(directories),
        appScope,
        segmentDownloader = IosPikoSegmentDownloader(),
        mediaRepository = mediaRepository,
        cacheStore = cacheStore,
    )
    val initialCacheSnapshot = preferences.currentSnapshot
    val cacheManager = dev.piko.shared.media.cache.createIosCacheManager(
        scope = appScope,
        imageCacheDir = SandboxPaths.resolveDirectory(directories.caches, "image_cache"),
        fileCachePool = downloadManager.fileCachePool,
        storyboardCache = storyboardCache,
        clipCache = clipCache,
        treeIndexDir = SandboxPaths.resolveDirectory(directories.caches, "drive-tree"),
        initialPolicy = dev.piko.shared.media.cache.CachePolicy(
            maxTotalBytes = initialCacheSnapshot.cacheMaxBytes,
            maxAgeDays = initialCacheSnapshot.cacheMaxAgeDays,
        ),
        clearImageCache = {
            val loader = SingletonImageLoader.get(PlatformContext.INSTANCE)
            withContext(Dispatchers.Main) {
                loader.memoryCache?.clear()
            }
            val diskCache = loader.diskCache
            if (diskCache != null) {
                diskCache.clear()
                true
            } else {
                false
            }
        },
    )
    appScope.launch {
        combine(preferences.cacheMaxBytesFlow, preferences.cacheMaxAgeDaysFlow) { cap, days -> cap to days }
            .distinctUntilChanged()
            .drop(1)
            .collect { (cap, days) -> cacheManager.applyPolicy(cap, days) }
    }
    val services = PikoServices(
        platformPreferences = preferences,
        clientManager = clientManager,
        mediaRepository = mediaRepository,
        downloadManager = downloadManager,
        uploadSources = createIosUploadSources(directories),
        cacheStore = cacheStore,
        treeDatabaseFactory = IosPikoTreeDatabaseFactory(SandboxPaths.resolveDirectory(directories.caches, "drive-tree")),
        durableDatabaseFactory = IosPikoTreeDatabaseFactory(SandboxPaths.resolveDirectory(directories.support, "work")),
        storyboardCache = storyboardCache,
        cacheManager = cacheManager,
        syncCipher = PortableSyncCipher(),
        metaTube = MetaTubeService(preferences, cacheStore, appScope) { createIosAuxiliaryHttpClient() },
    )
    val viewer = ViewerData(
        iosUnified = true,
        cache = FilePikoCacheStore(SandboxPaths.resolveDirectory(directories.caches, "viewer")),
        kept = FilePikoCacheStore(SandboxPaths.resolveDirectory(directories.support, "viewer")),
        scope = appScope,
        client = { services.clientManager.currentClient.value },
        repository = { services.driveRepository },
        lock = IosViewerLock,
        web = IosViewerWeb(),
        tools = IosPictureTools { services.mediaRepository },
        secrets = IosViewerSecrets(IosKeychainVault("dev.piko.viewer")),
        faces = faceKit(SandboxPaths.resolveDirectory(directories.caches, "viewer-faces"), IosViewerWeb(), AccelerateMath),
        files = IosViewerFiles,
        scripts = dev.piko.shared.viewer.plugins.JscScriptEngine,
        notices = IosViewerNotices,
        canKeepAlive = true,
        preloadPeople = true,
    )
    ViewerMode.data = viewer
    appScope.launch {
        clientManager.currentClient.map { it?.account }.distinctUntilChanged().collect { account -> account?.let { viewer.open(it) } }
    }
    return services
}
