package dev.piko.shots

import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.PixelBox
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerFiles
import dev.piko.shared.viewer.ViewerInbox
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.ui.theme.ThemeMode
import java.io.File

internal const val VIEWER_RULES = """{"version":1,"watermarks":["ad-site.com@"],"useless":["高清","合集"],"ad_file_words":["发布页"],"ad_file_ext":[".zip"],"ad_image_words":["二维码"],
"ad_video_words":["现场直播"],"junk_names":["thumbs.db"],"junk_ext":[".nfo",".txt",".torrent"],"junk_folders":["screens"],"person_aliases":[],"studio_aliases":{},"not_studios":[],
"uncensored":{"carib":"Carib"},"code_stop":["vol","part"],"trad":{"區":"区"},"names":{}}"""

private val PHONE_INDEX = Regex("/_片库/people-[0-9]{8}-[0-9]{6}-phone\\.json")
private const val MAGNET = "magnet:?xt=urn:btih:00000000000000000000000000000000000000aa&dn=task"

/** 看片版的导入整理、弹窗选、查重、新视频：真的点一遍，看假网盘最后成了什么样。截图在 build/viewer-import。 */
internal fun verifyViewerImport(unifiedPreview: Boolean = false, windowsOnly: Boolean = false) {
    val out = File("build/viewer-import").apply { mkdirs() }
    lateinit var importing: FakePikPak.Node
    lateinit var codes: FakePikPak.Node
    fun FakePikPak.library() {
        val people = addFolder("按人物")
        val a = addFolder("Person A", parentId = people.id)
        val old = addFile("Old clip.mp4", 900_000_000L, parentId = a.id, modified = "2026-11-01T10:00:00.000+08:00")
        val second = addFile("Same.mp4", 800_000_000L, parentId = a.id, modified = "2026-11-02T10:00:00.000+08:00").apply { hash = "S".repeat(40) }
        val jav = addFolder("日本番号")
        codes = addFolder("QXZA", parentId = jav.id)
        addFile("QXZA-557.mp4", 2_000_000_000L, parentId = codes.id, modified = "2026-11-01T10:00:00.000+08:00").hash = "O".repeat(40)
        addFolder("欧美片商")
        val other = addFolder("其他")
        addFile("Same copy.mp4", 800_000_000L, parentId = other.id, modified = "2026-11-03T10:00:00.000+08:00").hash = "S".repeat(40)
        addFolder("_待删除")
        importing = addFolder("_导入中")
        val library = addFolder("_片库")
        addFolder("改动", parentId = library.id)
        // 直接在 PikPak 里离线下载的，落在 My Pack，没人整理
        val pack = addFolder("My Pack")
        val yesterday = java.time.OffsetDateTime.now(java.time.ZoneOffset.ofHours(8)).minusDays(1)
        addFile("Pack clip.mp4", 500_000_000L, parentId = pack.id, modified = yesterday.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")))
        addFolder("封面", parentId = library.id)
        val text = """{"version":1,"updated":"20261201-100000","people":[{"id":"pa","name":"Person A","avatar":"","kinds":["person"],"latest":"2026-11-01","videos":["${old.id}"]}],"posters":{},"recent":[],"subtitled":[],"edits":[]}"""
        val fixture = if (unifiedPreview) text.dropLast(1) + ""","files":{"${old.id}":["Old clip.mp4",900000000,"2026-11-01",""],"${second.id}":["Same.mp4",800000000,"2026-10-31",""]}}""" else text
        addBlob("people-20261201-100000.json", fixture.encodeToByteArray(), parentId = library.id)
        addBlob("规则-20261201-100000.json", VIEWER_RULES.encodeToByteArray(), parentId = library.id)
    }
    ShotEnv("verify-viewer-import", localDownloads = false, extraSeed = { library() }).use { env ->
        val server = env.server
        ViewerMode.gate = ViewOnlyGate()
        val data = ViewerData(
            unifiedOnly = env.platform.windowsInput && unifiedPreview && windowsOnly,
            cache = FilePikoCacheStore(File(env.dir, "viewer-cache").path),
            kept = FilePikoCacheStore(File(env.dir, "viewer-kept").path),
            scope = env.scope,
            client = { env.services.clientManager.currentClient.value },
            repository = { env.services.driveRepository },
            web = object : ViewerWeb {
                override suspend fun page(url: String) = "nothing"
                override suspend fun part(url: String, start: Long, length: Int) = ByteArray(length)
                override suspend fun picture(url: String) = ByteArray(0)
                override suspend fun ask(url: String, key: String, body: String) = "{}"
            },
            tools = object : PictureTools {
                override val onWifi = true
                override suspend fun frame(url: String, fraction: Double): Picture = FakePicture
                override fun open(bytes: ByteArray): Picture? = null
            },
            // 手机“文件”里挑了一个种子、一个放着磁力的 txt
            files = object : ViewerFiles {
                override suspend fun pick(): List<String> = listOf(
                    File(env.dir, "picked.torrent").apply { writeBytes("d4:infod6:lengthi1e4:name5:a.mp412:piece lengthi16384e6:pieces20:${"a".repeat(20)}ee".encodeToByteArray()) }.path,
                    File(env.dir, "links.txt").apply { writeText("magnet:?xt=urn:btih:00000000000000000000000000000000000000cc&dn=picked") }.path,
                )

                override fun drop(paths: List<String>) = Unit
            },
        )
        ViewerMode.data = data
        try {
            if (unifiedPreview) {
                val preview = File("build/unified-preview").apply { mkdirs() }
                for ((width, height) in (if (windowsOnly) listOf(1280 to 850) else listOf(412 to 900, 1280 to 850))) {
                    AppScene.open(env, width, height, ThemeMode.LIGHT, mobile = width < 600, waitFor = "续播").use { scene ->
                        fun capture(name: String, expected: String) {
                            check(scene.pumpUntil(12000) { scene.hasText(expected) }) { "$name: ${scene.texts()}" }
                            scene.settle(500)
                            scene.save(File(preview, "$width-$name.png"))
                        }
                        capture("home", "续播")
                        if (width >= 600 && env.platform.windowsInput) {
                            check(scene.pumpUntil { scene.hasText("Ⅱ  1/3") }) { scene.texts() }
                            val bounds = scene.nodeBounds("Ⅱ  1/3")
                            val point = bounds.center + androidx.compose.ui.geometry.Offset(-180f, 120f)
                            scene.moveTo(point)
                            val before = scene.nodeBounds("Ⅱ  1/3").top
                            scene.wheel(point, 1f)
                            check(scene.hasText("Ⅱ  2/3")) { scene.texts() }
                            check(scene.nodeBounds("Ⅱ  2/3").top == before)
                            scene.wheel(point, 1f)
                            check(scene.hasText("Ⅱ  3/3")) { scene.texts() }
                            scene.wheel(point, 1f)
                            check(scene.hasText("Ⅱ  1/3")) { scene.texts() }
                            val end = point + androidx.compose.ui.geometry.Offset(100f, 0f)
                            scene.key("Right")
                            check(scene.hasText("Ⅱ  2/3")) { "Focused carousel: ${scene.texts()}" }
                            scene.key("Left")
                            check(scene.hasText("Ⅱ  1/3"))
                            scene.drag(point, end)
                            scene.release(end)
                            check(scene.pumpUntil { scene.hasText("Ⅱ  3/3") }) { scene.texts() }
                            scene.pump(400)
                            scene.semanticsClick("○")
                            check(scene.pumpUntil { scene.hasText("Ⅱ  1/3") }) { scene.texts() }
                            scene.pump(5300)
                            check(scene.hasText("Ⅱ  1/3")) { "Hover pause: ${scene.texts()}" }
                            scene.moveTo(androidx.compose.ui.geometry.Offset(100f, 55f))
                            check(scene.pumpUntil(6500) { scene.hasText("Ⅱ  2/3") }) { "Resume: ${scene.texts()}" }
                            scene.key("Ctrl+F")
                            scene.type("old")
                            check(scene.pumpUntil { data.libraryQuery.value == "old" }) { "Search: ${scene.texts()}" }
                            scene.key("Home")
                            scene.type("a")
                            check(data.libraryQuery.value == "aold") { data.libraryQuery.value }
                            scene.semanticsClick("清除")
                        }
                        scene.click("人物")
                        capture("people", "Person A")
                        scene.click("片库")
                        capture("library", "全部影片")
                        capture("videos", "Old clip.mp4")
                        if (width >= 600 && env.platform.windowsInput) {
                            scene.selectMovie(scene.nodeBounds("Old clip.mp4").center, shift = false)
                            check(scene.hasText("已选 1 部")) { scene.texts() }
                            scene.selectMovie(scene.nodeBounds("Same.mp4").center, shift = true)
                            check(scene.hasText("已选 2 部")) { scene.texts() }
                            scene.semanticsClick("取消选择")
                        }
                        if (width >= 600 && env.platform.windowsInput) {
                            scene.click("文件")
                            capture("files", "按人物")
                            scene.click("任务")
                            capture("transfers", "片库任务")
                            scene.click("片库任务")
                            capture("tasks", "进行中")
                            check(!scene.hasText("电脑任务"))
                            scene.click("我的")
                            capture("management", "片库管理")
                            check(!scene.hasText("统一界面"))
                            scene.semanticsClick("网盘管理")
                            capture("drive", "重复文件")
                            check(!scene.hasText("导入视频"))
                            scene.semanticsClick("播放与字幕")
                            capture("player", "允许在线搜索字幕")
                            scene.semanticsClick("应用设置")
                            capture("appearance", "黑夜模式")
                            scene.semanticsClick("布局与显示")
                            capture("carousel-settings", "鼠标悬停暂停")
                            scene.semanticsClick("8 秒")
                            check(scene.pumpUntil { data.settings.flow.value.details.carousel.seconds == 8 })
                            scene.semanticsClick("5 秒")
                            check(scene.pumpUntil { data.settings.flow.value.details.carousel.seconds == 5 })
                            scene.semanticsClick("片库管理")
                            capture("index", "人物索引")
                        } else {
                            scene.click("网盘管理")
                            capture("files", "按人物")
                            scene.click("任务")
                            capture("transfers", "片库与电脑任务")
                            scene.click("片库与电脑任务")
                            capture("tasks", "操作说明与最近一次结果")
                            check(scene.hasText("导入视频"))
                            scene.click("我的")
                            capture("management", "片库管理")
                            scene.click("索引管理")
                            capture("index", "人物索引")
                            scene.semanticsClick("关闭")
                            check(scene.pumpUntil(5000) { !scene.hasText("主动生成人物索引") })
                            scene.settle(500)
                            scene.semanticsClick("统一界面")
                            check(scene.pumpUntil(5000) { !data.settings.unifiedUi && scene.hasText("常用") })
                            scene.semanticsClick("统一界面")
                            check(scene.pumpUntil(5000) { data.settings.unifiedUi && scene.hasText("片库管理") })
                        }
                        scene.semanticsClick("片库")
                        capture("restored", "Old clip.mp4")
                        if (width >= 600) {
                            scene.click("人物")
                            capture("people-restored", "Person A")
                            scene.click("Person A")
                            capture("person", "改名、归类")
                            check(scene.hasText("Old clip.mp4")) { scene.texts() }
                            scene.click("Old clip.mp4", androidx.compose.ui.input.pointer.PointerButton.Secondary)
                            if (env.platform.windowsInput) {
                                check(scene.pumpUntil { scene.hasText("影片详情") && scene.hasText("更多操作") }) { scene.texts() }
                                scene.semanticsClick("更多操作")
                            }
                            capture("assignment", "归到另一个人")
                            check(!scene.hasText("移到待删除…")) { "只看模式不能移动原始文件" }
                        }
                    }
                }
                return
            }
            AppScene.open(env, 412, 900, ThemeMode.LIGHT, mobile = true, waitFor = "Person A").use { app ->
                fun shot(name: String) {
                    app.settle(2_000)
                    app.save(File(out, "$name.png"))
                }
                data.settings.change { it.copy(writes = dev.piko.shared.viewer.ViewerWrites.LIBRARY) }
                // 新视频：索引里没有、这几天来的
                val people = server.node("Person A")
                server.addFile("Brand new.mp4", 700_000_000L, parentId = people.id, modified = "2026-12-01T11:00:00.000+08:00").hash = "A".repeat(40)
                app.click("我的")
                check(app.pumpUntil { app.hasText("导入整理") }) { app.texts() }
                app.click("片库增量扫描")
                check(app.pumpUntil { app.hasText("每 6 小时") }) { app.texts() }
                app.semanticsClick("每 6 小时")
                check(app.pumpUntil { data.settings.flow.value.libraryScanHours == 6 }) { app.texts() }
                app.semanticsClick("立即扫描")
                check(app.pumpUntil { app.hasText("等待网盘目录同步完成") }) { app.texts() }
                app.semanticsClick("关闭自动扫描")
                app.semanticsClick("关闭")
                check(app.pumpUntil { !app.hasText("立即扫描") && data.settings.flow.value.libraryScanHours == 0 }) { app.texts() }
                shot("1-me")
                app.click("导入整理")
                check(app.pumpUntil { app.hasText("粘贴磁力或 ED2K 链接") }) { app.texts() }
                app.setText("", "看这个 $MAGNET")
                check(app.pumpUntil { app.hasText("提交 1 个") }) { app.texts() }
                shot("2-import")
                app.semanticsClick("提交 1 个")
                check(app.pumpUntil { server.offline.size == 1 }) { app.texts() }
                check(server.offline.single().let { it.first == MAGNET && it.second == importing.id }) { server.offline }
                check(app.pumpUntil { app.hasText("下载中 0%") }) { app.texts() }
                shot("3-downloading")

                // 选种子文件：可以多选，读出来放进框里，点了提交才交
                app.semanticsClick("选择种子或链接文本")
                check(app.pumpUntil { app.hasText("提交 2 个") }) { app.texts() }
                shot("3b-picked")
                check(server.offline.size == 1) { "选了文件就提交了" }

                // PikPak 下好了
                val task = server.addFolder("task", parentId = importing.id)
                server.addFile("ad-site.com@qxza-557-C.mp4", 3_000_000_000L, parentId = task.id, modified = "2026-12-01T12:00:00.000+08:00")
                server.addFile("Person A 高清 show.mp4", 600_000_000L, parentId = task.id, modified = "2026-12-01T12:00:00.000+08:00")
                server.addFile("QXZC-001.mp4", 1_600_000_000L, parentId = task.id, modified = "2026-12-01T12:00:00.000+08:00")
                server.addFile("readme.txt", 300, parentId = task.id)
                server.finishOffline(task)
                kotlinx.coroutines.runBlocking { data.work!!.imports.tick() }
                check(app.pumpUntil { app.hasText("QXZA-557 已经有了，留哪个？") }) { app.texts() }
                shot("4-ask")
                app.semanticsClick("留新的")
                check(app.pumpUntil(15_000) { server.children(codes.id).any { it.name == "QXZA-557-C.mp4" } }) { server.paths() }
                check(app.pumpUntil(15_000) { "/_待删除/导入/task" in server.paths() }) { server.paths() }
                val paths = server.paths()
                for (wanted in listOf("/日本番号/QXZA/QXZA-557-C.mp4", "/_待删除/导入/旧版本/QXZA/QXZA-557.mp4", "/按人物/Person A/Person A show.mp4", "/日本番号/QXZC/QXZC-001.mp4", "/_待删除/导入/task/readme.txt")) check(wanted in paths) { "$wanted 不在：$paths" }
                check(app.pumpUntil { app.hasText("放好 3") }) { app.texts() }
                shot("5-done")
                app.key("Esc")

                // 查重
                app.settle(1_000)
                if (app.hasText("粘贴磁力或 ED2K 链接")) app.click(androidx.compose.ui.geometry.Offset(200f, 20f))
                check(app.pumpUntil { app.hasText("查重") && !app.hasText("粘贴磁力或 ED2K 链接") }) { app.texts() }
                app.click("查重")
                check(app.pumpUntil(15_000) { app.texts().any { it.startsWith("把一样的 1 个移到待删除") } }) { app.texts() }
                shot("6-duplicates")
                app.semanticsClick(app.texts().first { it.startsWith("把一样的 1 个移到待删除") })
                check(app.pumpUntil(15_000) { "/_待删除/重复/其他/Same copy.mp4" in server.paths() }) { server.paths() }
                check(app.pumpUntil { app.hasText("已移走 1 个") }) { app.texts() }
                shot("7-moved")
                app.click("返回")

                // 新视频进了人物；索引外的旧视频（Same.mp4，电脑不开时挪进来的）也归到已有的人（1.5.2）
                app.settle(1_000)
                app.click("人物")
                check(app.pumpUntil(15_000) { app.hasText("Person A（4）") }) { app.texts() }
                // 电脑的索引一天多没更新、手机又有变化：手机写回一份
                check(app.pumpUntil(15_000) { server.paths().any { PHONE_INDEX.matches(it) } }) { server.paths() }
                shot("8-people")

                // 平时充电时才做；点一下现在做
                app.click("我的")
                check(app.pumpUntil { app.hasText("海报和大头照") }) { app.texts() }
                app.click("海报和大头照")
                // 海报传上去了，也告诉电脑了
                check(app.pumpUntil(20_000) { server.paths().count { it.startsWith("/_片库/改动/e1-") } >= 1 }) { server.paths() }
                check(server.paths().any { it.startsWith("/_片库/封面/") && it.endsWith(".jpg") }) { server.paths() }

                // 别的应用送来的磁力先问
                ViewerInbox.offer("magnet:?xt=urn:btih:00000000000000000000000000000000000000bb")
                check(app.pumpUntil { app.hasText("导入 1 个下载？") }) { app.texts() }
                shot("9-incoming")
                app.semanticsClick("取消")
                check(app.pumpUntil { !app.hasText("导入 1 个下载？") })
                check(server.offline.size == 1) { "没点导入也提交了" }

                app.click("导入整理")
                check(app.pumpUntil { app.hasText("粘贴磁力或 ED2K 链接") }) { app.texts() }
                val ed2k = "ed2k://|file|clip.mkv|123456|0123456789abcdef0123456789abcdef|/"
                app.setText("", ed2k)
                check(app.pumpUntil { app.hasText("提交 1 个") }) { app.texts() }
                app.semanticsClick("提交 1 个")
                check(app.pumpUntil { app.hasText("下载中 0%") && server.offline.size == 2 }) { app.texts() }
                check(server.offline.last() == (ed2k to importing.id))
                app.click("下载中 0%")
                check(app.pumpUntil { app.hasText("停止导入") }) { app.texts() }
                app.semanticsClick("停止导入")
                check(app.pumpUntil { app.hasText("已停止") && !app.hasText("下载中 0%") }) { app.texts() }
                check("/日本番号/QXZA/QXZA-557-C.mp4" in server.paths())
                app.click("已停止")
                check(app.pumpUntil { app.hasText("从列表去掉") }) { app.texts() }
                app.semanticsClick("从列表去掉")
                check(app.pumpUntil { !app.hasText("已停止") }) { app.texts() }
                app.key("Esc")
                if (app.hasText("粘贴磁力或 ED2K 链接")) app.click(androidx.compose.ui.geometry.Offset(200f, 20f))
                check(app.pumpUntil { app.hasText("磁力、ED2K 和种子，下载完成后自动整理") }) { app.texts() }

                // 最近添加：没通过 Piko 加的（My Pack 里的）也列，标“未整理”
                app.click("最近")
                check(app.pumpUntil(15_000) { app.hasText("未整理") }) { app.texts() }
                shot("10-recent")
            }
            println("看片版导入：提交、整理、弹窗选、查重、新视频、海报、外来磁力通过，截图在 ${out.absolutePath}")
        } finally {
            ViewerInbox.clear()
            ViewerMode.gate = null
            ViewerMode.data = null
        }
    }
}

private object FakePicture : Picture {
    override val width = 1920
    override val height = 1080
    override val light = 120.0
    override val faces = listOf(FaceBox(0.5, 0.3, 200.0, 0.9, 0.45, 0.2, 0.1, 0.2))
    override fun jpeg(box: PixelBox, maxWidth: Int): ByteArray = ByteArray(5_000) { (it * 7).toByte() }
    override fun close() = Unit
}
