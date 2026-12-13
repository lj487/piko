package dev.piko.shots

import androidx.compose.ui.geometry.Offset
import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.PixelBox
import dev.piko.shared.viewer.SearchTerms
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.ui.theme.ThemeMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/** 画出来的一张图，里面一张脸；裁出来是真的 JPEG，每张颜色不一样。 */
private class Drawn(private val number: Int) : Picture {
    override val width = 1280
    override val height = 720
    override val light = 120.0
    override val faces = listOf(FaceBox(0.4, 0.4, 180.0, 0.8, 0.33, 0.25, 0.14, 0.3))
    override fun jpeg(box: PixelBox, maxWidth: Int): ByteArray {
        val image = BufferedImage(box.width, box.height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.paint = GradientPaint(0f, 0f, Color.getHSBColor(number * 0.13f, 0.5f, 0.9f), 0f, box.height.toFloat(), Color.getHSBColor(number * 0.13f + 0.3f, 0.6f, 0.5f))
        g.fillRect(0, 0, box.width, box.height)
        g.color = Color.WHITE
        g.fillOval(box.width / 4, box.height / 5, box.width / 2, box.height / 2)
        g.color = Color.DARK_GRAY
        g.drawString("$number", box.width / 2, box.height * 9 / 10)
        // 有点杂色，免得压得太小
        for (n in 0 until 600) image.setRGB((n * 37) % box.width, (n * 53) % box.height, n * 7919)
        g.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    override fun close() = Unit
}

/** 看片版：重新获取头像、搜过的、点最上面回到顶。截图在 build/viewer-portrait。 */
internal fun verifyViewerPortrait() {
    val out = File("build/viewer-portrait").apply { mkdirs() }
    val someone = "p0123456789abcdef"
    lateinit var changes: FakePikPak.Node
    lateinit var covers: FakePikPak.Node
    fun FakePikPak.library() {
        val people = addFolder("按人物")
        for (name in listOf("日本番号", "欧美片商", "其他", "_待删除", "_导入中")) addFolder(name)
        val library = addFolder("_片库")
        changes = addFolder("改动", parentId = library.id)
        covers = addFolder("封面", parentId = library.id)
        val rows = mutableListOf<String>()
        val files = mutableListOf<String>()
        fun person(id: String, name: String, also: String, vararg videos: FakePikPak.Node) {
            rows += """{"id":"$id","name":"$name","avatar":"","kinds":["person"],"latest":"2026-11-01","videos":[${videos.joinToString(",") { "\"${it.id}\"" }}],"also":[$also]}"""
            videos.forEach { files += "\"${it.id}\":[\"${it.name}\",${it.size},\"2026-11-01T00:00:00\",\"${it.hash}\"]" }
        }
        val mine = (1..3).map { n -> addFile("Mine $n.mp4", 900_000_000L + n, parentId = people.id).also { it.hash = "$n".repeat(40) } }
        person(someone, "Someone", "\"othername\"", *mine.toTypedArray())
        for (n in 10..45) person("p${n.toString().padStart(16, '0')}", "Person $n", "", addFile("Clip $n.mp4", 1_000_000_000L + n, parentId = people.id).also { it.hash = n.toString().repeat(20) })
        val text = """{"version":1,"updated":"20261202-100000","people":[${rows.joinToString(",")}],"posters":{},"recent":[],"subtitled":[],"edits":[{"i":"auto0123456789ab","t":1800000000,"o":"same","a":"someone1","b":"Someone","v":"","s":"ok"}],"ops":["name","join","undo","look"],"files":{${files.joinToString(",")}}}"""
        addBlob("people-20261202-100000.json", text.encodeToByteArray(), parentId = library.id)
        addBlob("规则-20261202-100000.json", VIEWER_RULES.encodeToByteArray(), parentId = library.id)
    }
    ShotEnv("verify-viewer-portrait", localDownloads = false, extraSeed = { library() }).use { env ->
        ViewerMode.gate = ViewOnlyGate()
        SearchTerms.people.clear()
        val drawn = AtomicInteger()
        val asked = mutableListOf<String>()
        ViewerMode.data = ViewerData(
            cache = FilePikoCacheStore(File(env.dir, "viewer-cache").path),
            kept = FilePikoCacheStore(File(env.dir, "viewer-kept").path),
            scope = env.scope,
            client = { env.services.clientManager.currentClient.value },
            repository = { env.services.driveRepository },
            web = object : ViewerWeb {
                override suspend fun page(url: String) = "nothing"
                override suspend fun part(url: String, start: Long, length: Int) = ByteArray(0)
                override suspend fun picture(url: String) = ByteArray(1).also { synchronized(asked) { asked += url } }
                override suspend fun ask(url: String, key: String, body: String) = "{}"
            },
            tools = object : PictureTools {
                override val onWifi = false
                override val resting = false
                override suspend fun frame(url: String, fraction: Double): Picture = Drawn(drawn.incrementAndGet())
                override fun open(bytes: ByteArray): Picture = Drawn(drawn.incrementAndGet())
            },
        )
        fun sent(): List<JsonObject> = env.server.children(changes.id).map {
            Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(it.name.removePrefix("e1-")))).jsonObject
        }
        fun JsonObject.word(key: String) = this[key]?.jsonPrimitive?.content.orEmpty()
        try {
            AppScene.open(env, 412, 900, ThemeMode.LIGHT, mobile = true, waitFor = "Person 10").use { app ->
                fun shot(name: String) {
                    app.settle(2_000)
                    app.save(File(out, "$name.png"))
                }
                // 点标题栏的空白处回到最上面
                repeat(3) { app.swipe(Offset(200f, 700f), Offset(200f, 150f)) }
                app.settle(1_500)
                check(!app.hasText("找人物")) { "没有滚下去：${app.texts()}" }
                shot("1-down")
                app.click(Offset(250f, 60f))
                check(app.pumpUntil { app.hasText("找人物") }) { "没有回到最上面：${app.texts()}" }

                // 别的叫法也搜得到；搜过的记着
                app.setText("", "othername")
                check(app.pumpUntil { app.hasText("Someone（3）") && !app.hasText("Person 10（1）") }) { app.texts() }
                app.click("Someone（3）")
                check(app.pumpUntil { app.hasText("Mine 1") }) { app.texts() }
                check(SearchTerms.people.flow.value == listOf("othername")) { SearchTerms.people.flow.value }

                // 换头像
                app.click("重新获取头像")
                check(app.pumpUntil(20_000) { app.hasText("用这一张") && app.hasText("再找一批") }) { app.texts() }
                shot("2-portraits")
                check(asked.isNotEmpty() && asked.all { "thumbnail" in it }) { "取了别处的图：$asked" }
                val first = drawn.get()
                app.click("再找一批", topmost = true)
                check(app.pumpUntil(20_000) { drawn.get() > first && app.hasText("再找一批") }) { app.texts() }
                app.click("用这一张", topmost = true)
                check(app.pumpUntil(20_000) { sent().size == 1 }) { "没有告诉电脑：${app.texts()}" }
                val told = sent().single()
                check(told.word("o") == "look" && told.word("p") == someone && told.word("v").length == 40) { told }
                val heads = env.server.children(env.server.children(covers.id).single { it.name == "头像" }.id)
                check(heads.single().let { it.name == "$someone-${told.word("v").take(8).lowercase()}.jpg" && it.hash.equals(told.word("v"), ignoreCase = true) }) { heads.map { it.name } }
                check(app.pumpUntil { ViewerMode.data!!.people.state.value.index?.person(someone)?.avatarHash == told.word("v") }) { "手机上没有马上换" }
                // 网盘还没生成缩略图时，人物墙用手机上存的那份
                val kept = ViewerMode.data!!.work!!.pictures.localHeads.value[told.word("v").uppercase()]
                check(kept != null && java.io.File(kept).length() > 0) { "手机上没有存那张：$kept" }
                shot("3-changed")

                // 同名归一在记录里，能撤回
                app.click("改名、归类")
                check(app.pumpUntil { app.hasText("改动记录") }) { app.texts() }
                check(app.hasText("重新获取头像")) { app.texts() }
                app.click("改动记录", topmost = true)
                check(app.pumpUntil { app.hasText("同名归一：文件名 someone1 开头的 → Someone") }) { app.texts() }
                shot("4-log")
                app.click("同名归一：文件名 someone1 开头的 → Someone", topmost = true)
                check(app.pumpUntil { app.hasText("撤回这条？") }) { app.texts() }
                app.semanticsClick("撤回")
                check(app.pumpUntil { sent().size == 2 }) { app.texts() }
                check(sent().any { it.word("o") == "undo" && it.word("u") == "auto0123456789ab" }) { sent() }

                // 搜过的一排
                app.click("返回")
                check(app.pumpUntil { app.hasText("找人物") }) { app.texts() }
                app.click("清除")
                check(app.pumpUntil { app.hasText("Person 10（1）") }) { app.texts() }
                app.clickEditableText("")
                check(app.pumpUntil { app.hasText("othername") && app.hasText("清空") }) { app.texts() }
                shot("5-history")
                app.click("othername")
                check(app.pumpUntil { !app.hasText("Person 10（1）") && app.hasText("Someone（3）") }) { app.texts() }
            }
            println("看片版头像：找脸、再找一批、换上、告诉电脑、同名归一撤回、搜过的、回到最上面通过，截图在 ${out.absolutePath}")
        } finally {
            ViewerMode.gate = null
            ViewerMode.data = null
            SearchTerms.people.clear()
        }
    }
}
