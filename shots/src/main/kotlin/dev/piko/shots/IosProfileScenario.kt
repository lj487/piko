package dev.piko.shots

import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.IndexedVideo
import dev.piko.shared.viewer.PeopleIndex
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.ViewOnlyGate
import kotlinx.coroutines.runBlocking
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.shared.viewer.player.OwnPlayer
import dev.piko.shared.viewer.player.PlayerGuard
import dev.piko.shared.viewer.player.PlayerMarks
import dev.piko.ui.platform.PikoPlatform
import dev.piko.ui.theme.ThemeMode
import java.io.File

/** 在内存网盘上走共享界面的 iOS 分支。原生播放面板由回调替身记录。 */
internal fun verifyIosProfile() {
    val out = File("build/ios-profile").apply { mkdirs() }
    ShotEnv("ios-profile", localDownloads = false).use { env ->
        ViewerMode.gate = ViewOnlyGate()
        ViewerMode.data = ViewerData(
            cache = FilePikoCacheStore(File(env.dir, "viewer-cache").path),
            kept = FilePikoCacheStore(File(env.dir, "viewer-kept").path),
            scope = env.scope,
            client = { env.services.clientManager.currentClient.value },
            repository = { env.services.driveRepository },
            canKeepAlive = true,
            iosUnified = true,
            web = object : ViewerWeb {
                override suspend fun page(url: String) = ""
                override suspend fun part(url: String, start: Long, length: Int) = ByteArray(0)
                override suspend fun picture(url: String) = ByteArray(0)
                override suspend fun ask(url: String, key: String, body: String) = "{}"
            },
        )
        val previousGuard = OwnPlayer.guard
        try {
            OwnPlayer.guard = PlayerGuard(object : PlayerMarks {
                private val values = mutableMapOf<String, String>()
                override fun read(key: String) = values[key]
                override fun write(key: String, value: String?) {
                    if (value == null) values.remove(key) else values[key] = value
                }
            })
            var playbackOpened = false
            var savedMode: String? = null
            AppScene.open(env, 390, 844, ThemeMode.LIGHT, mobile = true, waitFor = "我的",
                wrapPlatform = { base -> object : PikoPlatform by base {
                    override val usesIosProfile = true
                    override fun readIosMode() = savedMode
                    override fun saveIosMode(mode: String) { savedMode = mode }
                    override val usesSharedPlayer = false
                    override val linkAssociation = null
                    override val openAppLinkSettings = null
                    override val playbackSettings = { playbackOpened = true }
                } },
            ).use { app ->
                fun expect(text: String) {
                    check(app.pumpUntil(8000) { app.hasText(text) }) { "Missing $text: ${app.texts()}" }
                }
                fun visit(item: String, expected: String) {
                    app.semanticsClick(item)
                    expect(expected)
                }
                fun save(name: String) {
                    app.settle(600)
                    app.save(File(out, "$name.png"))
                }
                fun checkNotice(message: String) {
                    env.services.postAppNotice(message)
                    expect(message)
                    app.settle(250)
                    check(app.exactTextCount(message) == 1) { app.texts() }
                }
                visit("我的", "播放与字幕")
                for (item in listOf("星标", "历史", "下载", "回收站", "网盘管理", "片库管理", "安全与隐私", "应用设置")) expect(item)
                check(!app.hasText("清除日志") && !app.hasText("添加账号"))
                fun checkManagementRows() {
                    val drive = app.nodeBounds("网盘管理")
                    val library = app.nodeBounds("片库管理")
                    val player = app.nodeBounds("播放与字幕")
                    check(drive.bottom <= library.top && library.bottom <= player.top)
                    check(drive.left == player.left && library.left == player.left)
                }
                save("home")
                checkManagementRows()
                app.resize(320, 568)
                save("home-xs")
                checkManagementRows()
                app.resize(390, 844)
                checkNotice("已选择 2 个文件")
                visit("Piko 演示账号", "添加账号")
                expect("退出登录")
                visit("返回", "播放与字幕")
                for (item in listOf("星标", "历史", "回收站")) {
                    app.semanticsClick(item)
                    check(app.pumpUntil(3000) { !app.hasText("播放与字幕") })
                    check(app.pumpUntil(5000) { app.hasText("返回") }) { app.texts() }
                    visit("返回", "播放与字幕")
                }
                visit("网盘管理", "重复文件")
                check(!app.hasText("一键恢复整理前位置"))
                check(!app.hasText("导入视频") && !app.hasText("自动识别下载链接"))
                check(!app.hasText("唤醒视频"))
                save("drive")
                ViewerMode.data!!.settings.change { it.copy(writes = dev.piko.shared.viewer.ViewerWrites.LIBRARY) }
                expect("导入视频")
                visit("导入视频", "提交")
                checkNotice("正在核对导入文件")
                save("notice-import")
                app.semanticsClick("关闭")
                check(app.pumpUntil(4000) { app.exactTextCount("提交") == 0 }) { app.texts() }
                ViewerMode.data!!.settings.change { it.copy(writes = dev.piko.shared.viewer.ViewerWrites.VIEW) }
                visit("返回", "播放与字幕")
                visit("片库管理", "人物索引")
                check(!app.hasText("主动生成人物索引"))
                check(!app.hasText("插件管理") && !app.hasText("同步记录与重试"))
                visit("数据同步", "同步记录与重试")
                visit("数据同步", "查看同步与修改记录")
                save("library")
                visit("查看索引详情", "字幕记录")
                visit("收起索引详情", "查看索引详情")
                visit("人物索引", "人物索引管理")
                app.semanticsClick("关闭")
                visit("返回", "播放与字幕")
                visit("播放与字幕", "视频加载方式")
                expect("内置播放器")
                save("player")
                app.semanticsClick("后台与画中画")
                check(playbackOpened)
                visit("视频加载方式", "默认加载")
                visit("高速预读", "视频加载方式")
                check(ViewerMode.data!!.settings.flow.value.fastPlayback)
                visit("视频加载方式", "默认加载")
                visit("省电直放", "视频加载方式")
                check(ViewerMode.data!!.settings.flow.value.let { it.directPlay && !it.fastPlayback })
                visit("返回", "安全与隐私")
                visit("安全与隐私", "清空本机观看记录")
                visit("返回", "应用设置")
                visit("应用设置", "关于 Piko")
                save("settings")
                check(!ViewerMode.locked || !app.hasText("保存与命名"))
                check(!app.hasText("灵动岛与实时活动"))
                visit("高级设置", "电脑任务")
                expect("扩展功能")
                save("advanced")
                visit("返回", "关于 Piko")
                expect("语言")
                check(!app.hasText("深色模式") && !app.hasText("主题色") && !app.hasText("水墨屏"))
                visit("黑夜模式", "正常模式")
                check(app.pumpUntil(3000) { savedMode == "DARK" })
                save("settings-dark")
                visit("返回", "播放与字幕")
                save("home-dark")
                checkManagementRows()
                visit("应用设置", "正常模式")
                visit("正常模式", "黑夜模式")
                check(app.pumpUntil(3000) { savedMode == "LIGHT" })
                visit("布局与显示", "首页模块")
                check(!app.hasText("统一界面"))
                expect("文件外观")
                save("layout")
                visit("首页模块", "下移精选")
                val before = ViewerMode.data!!.settings.flow.value.details
                app.semanticsClick("下移精选")
                check(ViewerMode.data!!.settings.flow.value.details.modules[1] == "精选")
                app.settle(300)
                app.semanticsClick("上移精选")
                check(ViewerMode.data!!.settings.flow.value.details == before)
                visit("返回", "首页模块")
                visit("精选样式", "深色影院")
                visit("返回", "海报列数")
                visit("海报列数", "3 列")
                visit("3 列", "文件外观")
                check(ViewerMode.data!!.settings.flow.value.details.columns == 3)
                visit("返回", "关于 Piko")
                visit("存储与缓存", "查看缓存明细")
                visit("查看缓存明细", "收起缓存明细")
                visit("返回", "关于 Piko")
                visit("下载与传输", "App 后台保持")
                visit("返回", "关于 Piko")
                visit("返回", "播放与字幕")
                visit("搜索设置与管理", "搜索")
                app.setText("", "查重")
                expect("重复文件")
                app.setText("查重", "锁屏")
                expect("后台与画中画")
                app.setText("锁屏", "主题色")
                expect("没有找到相关功能")
                app.setText("主题色", "主题")
                visit("应用设置", "黑夜模式")
                visit("返回", "搜索")
                app.setText("主题", "Jasna")
                visit("电脑任务", "查看进度、审核与暂停状态")
                save("computer")
                visit("返回", "搜索")
                visit("返回", "下载")
                visit("下载", "片库任务")
                checkNotice("正在等待云端下载")
                check(!app.hasText("查看进度、审核与暂停状态") && !app.hasText("电脑任务"))
                // 没有专用头像时，列表和详情都应取文件夹里的竖版封面。
                val folder = env.server.addFolder("示例人物")
                val video = env.server.addFile("旅行记录.mp4", 1024, folder.id)
                video.thumbnail = env.server.galleryCover(video.id, 320, 480, 0)
                val videoId = video.id
                val sample = PeopleIndex(
                    people = listOf(Person("p1", "示例人物", videoIds = listOf(videoId), folderId = folder.id)),
                    files = mapOf(videoId to IndexedVideo("旅行记录.mp4", 1024, "2026-01-01", "")),
                    recent = listOf(videoId),
                )
                runBlocking {
                    ViewerMode.data!!.people.grow(local = { sample }) { it }
                }
                visit("人物", "示例人物")
                expect("1 部作品")
                app.pump(500)
                save("people")
                visit("示例人物", "1 个视频")
                expect("连续播放")
                check(!app.hasText("示例人物（1）"))
                app.pump(500)
                save("person-detail")
                visit("返回", "1 部作品")
                checkNotice("文件已核对")
                check(app.pumpUntil(7000) { !app.hasText("文件已核对") })
                visit("常看", "没有匹配的人物")
                visit("全部", "示例人物")
                visit("片库", "1 部影片")
                save("movies")
                checkNotice("已保存 2 个文件")
                save("notice-library")
                visit("首页", "更多影片操作")
                check(app.exactTextCount("已保存 2 个文件") == 1)
                checkNotice("已提交云端保存")
                save("notice-home")
                check(app.pumpUntil(7000) { !app.hasText("已提交云端保存") })
                save("start")
                visit("更多影片操作", "影片详情")
                visit("影片详情", "相关人物")
                save("detail")
                visit("返回", "更多影片操作")
            }
            OwnPlayer.guard = previousGuard
            // 同一份模拟数据启用 Windows 输入，核对 Windows 分组入口与桌面设置。
            AppScene.open(env, 1100, 820, ThemeMode.DARK, mobile = false, waitFor = "我的",
                wrapPlatform = { base -> object : PikoPlatform by base {
                    override val windowsInput = true
                } },
            ).use { app ->
                app.semanticsClick("我的")
                check(app.pumpUntil(8000) { app.hasText("片库管理") }) { app.texts() }
                check(app.hasText("播放与字幕") && !app.hasText("统一界面"))
                app.semanticsClick("应用设置")
                check(app.pumpUntil(8000) { app.hasText("黑夜模式") })
                app.save(File(out, "windows-dark.png"))
                app.semanticsClick("人物")
                check(app.pumpUntil(8000) { app.hasText("示例人物") && app.hasText("1 部作品") }) { app.texts() }
                app.settle(800)
                app.save(File(out, "windows-people.png"))
                app.semanticsClick("示例人物")
                check(app.pumpUntil(8000) { app.hasText("1 个视频") && app.hasText("连续播放") }) { app.texts() }
                app.settle(800)
                check(!app.hasText("示例人物（1）"))
                app.save(File(out, "windows-person-detail.png"))
            }
        } finally {
            OwnPlayer.guard = previousGuard
            ViewerMode.data = null
            ViewerMode.gate = null
        }
    }
}
