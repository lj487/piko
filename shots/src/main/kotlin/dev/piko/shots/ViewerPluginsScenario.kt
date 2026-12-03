package dev.piko.shots

import androidx.compose.ui.geometry.Offset
import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerFiles
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.shared.viewer.plugins.RhinoScriptEngine
import dev.piko.shared.viewer.plugins.ViewerConfig
import dev.piko.shared.viewer.plugins.ViewerTuning
import dev.piko.ui.theme.ThemeMode
import java.io.File

/** 人物墙按名字倒着排，「我的」里一个按钮：把 My Pack 里认得出番号的放进日本番号。 */
private const val SORT_PLUGIN = """
function sortPeople(people) {
  return people.slice().sort(function (a, b) { return a.name < b.name ? 1 : -1; }).map(function (p) { return p.id; });
}
function actions() {
  return [{ id: 'pack', title: '整理 My Pack', description: '认得出番号的放进日本番号' }];
}
function run(input) {
  return input.videos.filter(function (v) { return v.path === '/My Pack' && v.code; })
    .map(function (v) { return { op: 'move', id: v.id, to: '/日本番号/' + v.code.split('-')[0] }; });
}
"""

/** 看片版的插件：设置文件、打开脚本、人物墙按插件排、插件按钮确认后照做、从文件导入。截图在 build/viewer-plugins。 */
internal fun verifyViewerPlugins() {
    val out = File("build/viewer-plugins").apply { mkdirs() }
    fun FakePikPak.library() {
        val people = addFolder("按人物")
        val a = addFolder("Person A", parentId = people.id)
        val b = addFolder("Person B", parentId = people.id)
        val clipA = addFile("A clip.mp4", 900_000_000L, parentId = a.id, modified = "2026-11-01T10:00:00.000+08:00")
        val clipB = addFile("B clip.mp4", 800_000_000L, parentId = b.id, modified = "2026-10-01T10:00:00.000+08:00")
        addFolder("日本番号")
        addFolder("欧美片商")
        addFolder("其他")
        addFolder("_待删除")
        addFolder("_导入中")
        val pack = addFolder("My Pack")
        addFile("QXZB-100.mp4", 1_200_000_000L, parentId = pack.id, modified = "2026-11-20T10:00:00.000+08:00")
        val library = addFolder("_片库")
        addFolder("改动", parentId = library.id)
        addFolder("封面", parentId = library.id)
        val plugins = addFolder("插件", parentId = library.id)
        addBlob("settings.json", """{"recentItems": 30}""".encodeToByteArray(), parentId = plugins.id)
        addBlob("sort.js", SORT_PLUGIN.encodeToByteArray(), parentId = plugins.id)
        val text = """{"version":1,"updated":"20261201-100000","people":[""" +
            """{"id":"pa","name":"Person A","avatar":"","kinds":["person"],"latest":"2026-11-01","videos":["${clipA.id}"]},""" +
            """{"id":"pb","name":"Person B","avatar":"","kinds":["person"],"latest":"2026-10-01","videos":["${clipB.id}"]}""" +
            """],"posters":{},"recent":[],"subtitled":[],"edits":[]}"""
        addBlob("people-20261201-100000.json", text.encodeToByteArray(), parentId = library.id)
        addBlob("规则-20261201-100000.json", VIEWER_RULES.encodeToByteArray(), parentId = library.id)
    }
    ShotEnv("verify-viewer-plugins", localDownloads = false, extraSeed = { library() }).use { env ->
        val server = env.server
        ViewerMode.gate = ViewOnlyGate()
        val extra = File(env.dir, "extra.json").apply { writeText("""{"unsortedDays": 14}""") }
        server.uploadContents["extra.json"] = extra.readBytes()
        val data = ViewerData(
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
                override val onWifi = false
                override suspend fun frame(url: String, fraction: Double): Picture = error("不做海报")
                override fun open(bytes: ByteArray): Picture? = null
            },
            files = object : ViewerFiles {
                override suspend fun pick(): List<String> = listOf(extra.path)
                override fun drop(paths: List<String>) = Unit
            },
            scripts = RhinoScriptEngine(),
        )
        ViewerMode.data = data
        try {
            AppScene.open(env, 412, 900, ThemeMode.LIGHT, mobile = true, waitFor = "Person A").use { app ->
                fun shot(name: String) {
                    app.settle(2_000)
                    app.save(File(out, "$name.png"))
                }
                fun before(first: String, second: String): Boolean {
                    val texts = app.texts()
                    val i = texts.indexOfFirst { it.startsWith(first) }
                    val j = texts.indexOfFirst { it.startsWith(second) }
                    return i >= 0 && j >= 0 && i < j
                }
                // 没开插件：最近更新的在前
                check(app.pumpUntil(10_000) { before("Person A", "Person B") }) { app.texts() }

                // 设置文件放进去就生效；脚本关着
                app.click("我的")
                check(app.pumpUntil(15_000) { app.texts().any { it.startsWith("设置 1 个，脚本开着 0 个") } }) { app.texts() }
                check(ViewerTuning.config.recentItems == 30) { ViewerTuning.config }
                app.semanticsClick("插件")
                check(app.pumpUntil { app.hasText("sort.js") && app.hasText("脚本，关着") }) { app.texts() }
                shot("1-plugins")

                // 打开脚本
                app.semanticsClick("sort.js")
                check(app.pumpUntil(10_000) { app.texts().any { it.startsWith("脚本，管：人物墙排序") && it.endsWith("1 个按钮") } }) { app.texts() }

                // 从文件导入：传到 /_片库/插件，马上生效
                app.semanticsClick("从文件导入")
                check(app.pumpUntil(15_000) { "/_片库/插件/extra.json" in server.paths() }) { server.paths() }
                check(app.pumpUntil(10_000) { app.hasText("extra.json") && ViewerTuning.config.unsortedDays == 14 }) { app.texts() }
                shot("2-imported")
                app.key("Esc")
                app.settle(1_000)
                if (app.hasText("从文件导入")) app.click(Offset(200f, 20f))

                // 插件的按钮：先给人看要做什么，点了照做才做
                check(app.pumpUntil(10_000) { app.hasText("整理 My Pack") }) { app.texts() }
                app.semanticsClick("整理 My Pack")
                check(app.pumpUntil(15_000) { app.texts().any { it.startsWith("要动 1 个") } }) { app.texts() }
                check("/日本番号/QXZB/QXZB-100.mp4" !in server.paths()) { "没点照做就动了" }
                shot("3-plan")
                app.semanticsClick("照做")
                check(app.pumpUntil(15_000) { "/日本番号/QXZB/QXZB-100.mp4" in server.paths() }) { server.paths() }

                // 人物墙按插件排：名字倒着
                app.click("人物")
                check(app.pumpUntil(10_000) { before("Person B", "Person A") }) { app.texts() }
                shot("4-people")
            }
            println("看片版插件：设置、开关、排序、按钮确认后照做、从文件导入通过，截图在 ${out.absolutePath}")
        } finally {
            ViewerMode.gate = null
            ViewerMode.data = null
            ViewerTuning.config = ViewerConfig()
        }
    }
}
