package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoClientManager
import dev.piko.shared.data.PikoDriveRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 入口建好服务之后叫一次：装上人物、观看记录这些数据，换账号时跟着换。闸门要在这之前就设好。 */
fun startViewerData(
    clientManager: PikoClientManager,
    repository: () -> PikoDriveRepository,
    cache: PikoCacheStore,
    kept: PikoCacheStore,
    scope: CoroutineScope,
    lock: ViewerLock? = null,
    web: ViewerWeb? = null,
    secrets: ViewerSecrets? = null,
    files: ViewerFiles? = null,
    scripts: dev.piko.shared.viewer.plugins.ScriptEngine? = null,
    tools: PictureTools? = null,
    faces: dev.piko.shared.viewer.faces.FaceKit? = null,
    desktopScan: Boolean = false,
): ViewerData {
    check(ViewerMode.active) { "看片版没有装闸门" }
    val viewer = ViewerData(
        cache = cache,
        kept = kept,
        scope = scope,
        client = { clientManager.currentClient.value },
        repository = repository,
        lock = lock,
        web = web,
        secrets = secrets,
        files = files,
        scripts = scripts,
        tools = tools,
        faces = faces,
        publishPhoneIndex = false,
    )
    ViewerMode.data = viewer
    scope.launch {
        clientManager.currentClient.map { it?.account }.distinctUntilChanged().collect { account -> account?.let { viewer.open(it) } }
    }
    if (desktopScan) scope.launch {
        combine(clientManager.currentClient.map { it?.account }.distinctUntilChanged(),
            viewer.settings.flow.map { it.libraryScanHours }.distinctUntilChanged()) { account, hours -> account to hours }
            .collectLatest { (account, hours) ->
                if (account == null || hours == 0) return@collectLatest
                while (true) {
                    viewer.scanLibrary()
                    delay(60_000)
                }
            }
    }
    return viewer
}
