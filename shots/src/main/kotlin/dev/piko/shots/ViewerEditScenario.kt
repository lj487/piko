package dev.piko.shots

import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.ui.theme.ThemeMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64

/** 看片版手动改人物：真的点一遍，看假网盘收到了什么、手机上马上怎么显示。截图在 build/viewer-edit。 */
internal fun verifyViewerEdit() {
    val out = File("build/viewer-edit").apply { mkdirs() }
    lateinit var changes: FakePikPak.Node
    fun FakePikPak.library() {
        val people = addFolder("按人物")
        val ids = (1..3).map { addFile("Clip $it.mp4", 900_000_000L + it, parentId = people.id) }
        val movie = addFile("Unsorted movie.mp4", 1_000_000_000L, parentId = people.id)
        val library = addFolder("_片库")
        changes = addFolder("改动", parentId = library.id)
        fun person(id: String, name: String, kind: String, vararg videos: FakePikPak.Node): String {
            val list = videos.joinToString(",") { "\"${it.id}\"" }
            return """{"id":"$id","name":"$name","avatar":"","kinds":["$kind"],"latest":"2026-11-01","videos":[$list]}"""
        }
        val all = listOf(person("pa", "Person A", "person", ids[0], ids[1]), person("pb", "Person B", "person", ids[2]), person("pu", "Unnamed 3", "unnamed", ids[2]))
        val text = """{"version":1,"updated":"20261201-100000","people":$all,"posters":{},"recent":["${movie.id}"],"subtitled":[],"edits":[]}"""
        addBlob("people-20261201-100000.json", text.encodeToByteArray(), parentId = library.id)
    }
    ShotEnv("verify-viewer-edit", localDownloads = false, extraSeed = { library() }).use { env ->
        ViewerMode.gate = ViewOnlyGate()
        ViewerMode.data = ViewerData(
            cache = FilePikoCacheStore(File(env.dir, "viewer-cache").path),
            kept = FilePikoCacheStore(File(env.dir, "viewer-kept").path),
            scope = env.scope,
            client = { env.services.clientManager.currentClient.value },
            repository = { env.services.driveRepository },
        )
        fun sent(): List<JsonObject> = env.server.children(changes.id).map {
            Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(it.name.removePrefix("e1-")))).jsonObject
        }
        fun JsonObject.says(vararg wanted: Pair<String, String>) = wanted.all { (key, value) -> this[key]?.jsonPrimitive?.content == value }
        try {
            AppScene.open(env, 412, 900, ThemeMode.LIGHT, mobile = true, waitFor = "Person A").use { app ->
                fun shot(name: String) {
                    app.settle(2_000)
                    app.save(File(out, "$name.png"))
                }
                shot("1-people")
                app.click("Person A")
                check(app.pumpUntil { app.hasText("Clip 1") }) { app.texts() }
                app.click("改名、归类")
                check(app.pumpUntil { app.hasText("并到另一个人") }) { app.texts() }
                shot("2-menu")
                app.click("改名", topmost = true)
                check(app.pumpUntil { app.hasText("只改显示，不动网盘里的文件夹") }) { app.texts() }
                shot("3-rename")
                app.setText("Person A", "Person Z")
                app.semanticsClick("保存")
                check(app.pumpUntil { sent().size == 1 }) { "改名没有发出去：${app.texts()}" }
                check(sent()[0].says("o" to "name", "p" to "pa", "n" to "Person Z")) { sent() }
                check(app.pumpUntil { app.hasText("Person Z") }) { "手机上没有马上变" }
                shot("4-renamed")

                app.longPress("Clip 1")
                check(app.pumpUntil { app.hasText("归到另一个人") }) { app.texts() }
                shot("5-video")
                app.click("归到另一个人", topmost = true)
                check(app.pumpUntil { app.hasText("归到谁") }) { app.texts() }
                shot("6-pick")
                app.click("Person B", topmost = true)
                check(app.pumpUntil { sent().size == 2 }) { app.texts() }
                check(sent()[1].says("o" to "put", "p" to "pa", "q" to "pb")) { sent() }
                check(app.pumpUntil { !app.hasText("Clip 1") }) { "归走的视频还列着" }

                app.longPress("Clip 2")
                check(app.pumpUntil { app.hasText("从「Person Z」拿掉") }) { app.texts() }
                app.click("也算到另一个人", topmost = true)
                check(app.pumpUntil { app.hasText("也算到谁") }) { app.texts() }
                app.setText("", "Someone New")
                check(app.pumpUntil { app.hasText("新人物「Someone New」") }) { app.texts() }
                shot("7-new")
                app.click("新人物「Someone New」", topmost = true)
                check(app.pumpUntil { sent().size == 3 }) { app.texts() }
                check(sent()[2].says("o" to "put", "n" to "Someone New") && "p" !in sent()[2]) { sent() }
                check(app.hasText("Clip 2")) { "也算到别人那里的不该从这里拿掉" }

                app.click("改名、归类")
                check(app.pumpUntil { app.hasText("并到另一个人") }) { app.texts() }
                app.click("并到另一个人", topmost = true)
                check(app.pumpUntil { app.hasText("把「Person Z」并到") }) { app.texts() }
                app.click("Person B", topmost = true)
                check(app.pumpUntil { app.hasText("并到「Person B」？") }) { app.texts() }
                shot("8-join")
                app.semanticsClick("并到一起")
                check(app.pumpUntil { sent().size == 4 }) { app.texts() }
                check(sent()[3].says("o" to "join", "p" to "pa", "q" to "pb")) { sent() }
                check(app.pumpUntil { app.hasText("找人物") && !app.hasText("Person Z") }) { "没有回到人物墙：${app.texts()}" }
                check(app.hasText("Someone New")) { "新人物没有出现" }
                shot("9-after")

                app.click("我的")
                check(app.pumpUntil { app.hasText("4 条等电脑读") }) { app.texts() }
                app.click("改动记录")
                check(app.pumpUntil { app.hasText("合并：Person Z → Person B") && app.hasText("改名：Person A → Person Z") }) { app.texts() }
                shot("10-log")
            }
            println("看片版改人物：改名、归到、也算到、新人物、合并、记录通过，截图在 ${out.absolutePath}")
        } finally {
            ViewerMode.gate = null
            ViewerMode.data = null
        }
    }
}
