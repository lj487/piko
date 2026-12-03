package dev.piko.shots

import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.PixelBox
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.ui.theme.ThemeMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64

private object TinyPicture : Picture {
    override val width = 320
    override val height = 180
    override val light = 120.0
    override val faces = emptyList<FaceBox>()
    override fun jpeg(box: PixelBox, maxWidth: Int) = ByteArray(2_000) { (it * 7).toByte() }
    override fun close() = Unit
}

/** 看片版查重：电脑比出来的几组，选了才移、变了的不动、不是重复告诉电脑。截图在 build/viewer-alike。 */
internal fun verifyViewerAlike() {
    val out = File("build/viewer-alike").apply { mkdirs() }
    lateinit var changes: FakePikPak.Node
    lateinit var moved: FakePikPak.Node
    val pairs = mutableListOf<Pair<FakePikPak.Node, FakePikPak.Node>>()
    fun FakePikPak.library() {
        val people = addFolder("按人物")
        val a = addFolder("Person A", parentId = people.id)
        val other = addFolder("其他")
        fun video(name: String, size: Long, mark: Char, parent: FakePikPak.Node) =
            addFile(name, size, parentId = parent.id, modified = "2026-11-01T10:00:00.000+08:00").also { it.hash = mark.toString().repeat(40) }
        pairs += video("Twin big.mp4", 3_000_000_000L, 'A', a) to video("Twin small.mkv", 1_000_000_000L, 'B', other)
        pairs += video("Other one.mp4", 900_000_000L, 'C', a) to video("Other two.mp4", 800_000_000L, 'D', a)
        pairs += video("Changed one.mp4", 900_000_000L, 'E', a) to video("Changed two.mp4", 800_000_000L, 'F', a)
        pairs += video("Whole.mp4", 2_000_000_000L, '1', a) to video("Piece.mp4", 500_000_000L, '2', a)
        pairs += video("Many one.mp4", 900_000_000L, '3', a) to video("Many one copy.mp4", 300_000_000L, '4', other)
        pairs += video("Many two.mp4", 900_000_000L, '5', a) to video("Many two copy.mp4", 200_000_000L, '6', other)
        addFile("Twin small.zh.srt", 4_000, parentId = other.id)
        moved = addFolder("B 2", parentId = people.id)
        for (name in listOf("日本番号", "欧美片商", "_待删除", "_导入中")) addFolder(name)
        val library = addFolder("_片库")
        changes = addFolder("改动", parentId = library.id)
        fun item(node: FakePikPak.Node, folder: String) = """{"id":"${node.id}","name":"${node.name}","folder":"$folder","size":${node.size},"hash":"${node.hash}","s":600.0,"w":1920,"h":1080,"subs":0}"""
        val (twin, two, changed, part) = pairs
        val many = pairs.drop(4)
        val groups = listOf(
            """{"k":"same","note":"画面 6/6","files":[${item(twin.first, "/按人物/Person A")},${item(twin.second, "/其他")}]}""",
            """{"k":"same","note":"画面 5/6","files":[${item(two.first, "/按人物/Person A")},${item(two.second, "/按人物/Person A")}]}""",
            """{"k":"same","note":"画面 6/6","files":[${item(changed.first, "/按人物/Person A")},${item(changed.second, "/按人物/Person A")}]}""",
            *many.map { """{"k":"same","note":"画面 6/6","files":[${item(it.first, "/按人物/Person A")},${item(it.second, "/其他")}]}""" }.toTypedArray(),
            """{"k":"part","note":"画面 6/6，开头对齐 0","at":0,"files":[${item(part.first, "/按人物/Person A")},${item(part.second, "/按人物/Person A")}]}""",
        )
        addBlob("查重-20261201-100000.json", """{"version":1,"updated":"20261201-100000","waiting":3,"groups":[${groups.joinToString(",")}]}""".encodeToByteArray(), parentId = library.id)
        val text = """{"version":1,"updated":"20261201-100000","people":[{"id":"pa","name":"Person A","avatar":"","kinds":["person"],"latest":"2026-11-01","videos":["${twin.first.id}"]}],"posters":{},"recent":[],"subtitled":[],"edits":[],"ops":["apart"]}"""
        addBlob("people-20261201-100000.json", text.encodeToByteArray(), parentId = library.id)
        addBlob("规则-20261201-100000.json", VIEWER_RULES.encodeToByteArray(), parentId = library.id)
    }
    ShotEnv("verify-viewer-alike", localDownloads = false, extraSeed = { library() }).use { env ->
        val server = env.server
        ViewerMode.gate = ViewOnlyGate()
        ViewerMode.data = ViewerData(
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
                override val resting = false
                override suspend fun frame(url: String, fraction: Double): Picture = TinyPicture
                override fun open(bytes: ByteArray): Picture? = null
            },
        )
        try {
            AppScene.open(env, 412, 900, ThemeMode.LIGHT, mobile = true, waitFor = "Person A").use { app ->
                fun shot(name: String) {
                    app.settle(2_000)
                    app.save(File(out, "$name.png"))
                }
                app.click("我的")
                check(app.pumpUntil { app.hasText("查重") }) { app.texts() }
                app.click("查重")
                check(app.pumpUntil(15_000) { app.hasText("同一个视频 5") && app.hasText("片段 1") }) { app.texts() }
                app.semanticsClick("同一个视频 5")
                check(app.pumpUntil { app.texts().any { it.startsWith("5 组，最多能省") && it.endsWith("还有 3 对没比") } }) { app.texts() }
                shot("1-list")

                // 点画面就放，关掉播放器还在原来的地方
                app.semanticsClick("播放")
                check(app.pumpUntil { !app.hasText("片段 1") }) { "没有放：${app.texts()}" }
                shot("1-playing")
                app.click("返回")
                check(app.pumpUntil { app.texts().any { it.startsWith("5 组，最多能省") } }) { "没有回到列表：${app.texts()}" }

                // 默认留第一份；看画面不动任何东西
                app.semanticsClick("Twin big.mp4")
                check(app.pumpUntil { app.hasText("移走 1 个（1.0 GB）") }) { app.texts() }
                app.semanticsClick("看画面")
                shot("2-frames")
                app.semanticsClick("播放")
                check(app.pumpUntil { !app.hasText("看画面") }) { "没有放：${app.texts()}" }
                app.click("返回")
                check(app.pumpUntil { app.hasText("移走 1 个（1.0 GB）") }) { "没有回到这一组：${app.texts()}" }
                app.click("返回")
                check(app.pumpUntil { app.hasText("同一个视频 5") && app.hasText("Other one.mp4") }) { "没有退回列表：${app.texts()}" }
                app.semanticsClick("Twin big.mp4")
                check(app.pumpUntil { app.hasText("移走 1 个（1.0 GB）") }) { app.texts() }
                check("/其他/Twin small.mkv" in server.paths()) { "还没选就动了" }
                app.semanticsClick("移走 1 个（1.0 GB）")
                check(app.pumpUntil(15_000) { "/_待删除/重复/其他/Twin small.mkv" in server.paths() && "/_待删除/重复/其他/Twin small.zh.srt" in server.paths() }) { server.paths() }
                check("/按人物/Person A/Twin big.mp4" in server.paths())
                check(app.pumpUntil(15_000) { app.hasText("已移走 1 个") && app.hasText("同一个视频 4") }) { app.texts() }

                // 不是重复：告诉电脑，不移
                app.semanticsClick("Other one.mp4")
                check(app.pumpUntil { app.hasText("不是重复") }) { app.texts() }
                app.semanticsClick("不是重复")
                check(app.pumpUntil(15_000) { server.children(changes.id).size == 1 }) { server.paths() }
                val sent = Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(server.children(changes.id).single().name.removePrefix("e1-")))).jsonObject
                check(sent["o"]?.jsonPrimitive?.content == "apart" && sent["v"]?.jsonPrimitive?.content == pairs[1].first.id && sent["w"]?.jsonPrimitive?.content == pairs[1].second.id) { sent }
                check(app.pumpUntil(15_000) { app.hasText("同一个视频 3") }) { app.texts() }

                // 变了的不动
                pairs[2].second.parentId = moved.id
                app.semanticsClick("Changed one.mp4")
                check(app.pumpUntil { app.hasText("移走 1 个（800.0 MB）") || app.texts().any { it.startsWith("移走 1 个") } }) { app.texts() }
                app.semanticsClick(app.texts().first { it.startsWith("移走 1 个") })
                check(app.pumpUntil(15_000) { app.hasText("有 1 个已经变了，没有动") }) { app.texts() }
                check("/按人物/B 2/Changed two.mp4" in server.paths()) { server.paths() }

                // 多选：好几组一次移，没选的不动；同一个文件夹的只发一次
                app.semanticsClick("多选")
                check(app.pumpUntil { app.hasText("选了 0 / 3 组，每组留第一份") }) { app.texts() }
                app.semanticsClick("全选")
                check(app.pumpUntil { app.hasText("选了 3 / 3 组，每组留第一份") && app.hasText("全不选") }) { app.texts() }
                app.semanticsClick("Changed one.mp4")
                check(app.pumpUntil { app.hasText("选了 2 / 3 组，每组留第一份") && app.hasText("移走 2 个（500 MB）") }) { app.texts() }
                shot("2-many")
                val before = server.moves
                app.semanticsClick("移走 2 个（500 MB）")
                check(app.pumpUntil(15_000) { "/_待删除/重复/其他/Many one copy.mp4" in server.paths() && "/_待删除/重复/其他/Many two copy.mp4" in server.paths() }) { server.paths() }
                check(server.moves == before + 1) { "发了 ${server.moves - before} 次" }
                check(app.pumpUntil(15_000) { app.hasText("已移走 3 个") && app.hasText("同一个视频 1") && app.hasText("多选") }) { app.texts() }
                check("/按人物/Person A/Many one.mp4" in server.paths() && "/按人物/B 2/Changed two.mp4" in server.paths()) { server.paths() }

                // 片段一开始都留着
                app.semanticsClick("片段 1")
                app.semanticsClick("Whole.mp4")
                check(app.pumpUntil { app.hasText("都留着，没有要移的") }) { app.texts() }
                shot("3-part")
            }
            println("看片版查重：看画面、选了才移、字幕跟着走、不是重复、变了的不动、多选一次移、片段先都留通过，截图在 ${out.absolutePath}")
        } finally {
            ViewerMode.gate = null
            ViewerMode.data = null
        }
    }
}
