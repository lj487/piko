package dev.piko.shots

import dev.piko.shared.data.FilePikoCacheStore
import dev.piko.shared.viewer.FaceBox
import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.PixelBox
import dev.piko.shared.viewer.ViewOnlyGate
import dev.piko.shared.viewer.ViewerData
import dev.piko.shared.viewer.ViewerFiles
import dev.piko.shared.viewer.ViewerMode
import dev.piko.shared.viewer.ViewerWeb
import dev.piko.shared.viewer.faces.PlainMath
import dev.piko.shared.viewer.faces.faceKit
import dev.piko.shared.viewer.player.OwnPlayer
import dev.piko.shared.viewer.player.PlayerGuard
import dev.piko.shared.viewer.player.PlayerMarks
import dev.piko.ui.theme.ThemeMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/** 假模型：头加半精度的权重，格式和电脑写的一样。 */
private fun netFile(header: String, vararg weights: Float): ByteArray = ByteArrayOutputStream().apply {
    val text = header.padEnd((header.length + 3) / 4 * 4).encodeToByteArray()
    write("PIKONET1".encodeToByteArray())
    for (shift in listOf(0, 8, 16, 24)) write(text.size shr shift)
    write(text)
    for (w in weights) {
        val half = java.lang.Float.floatToFloat16(w).toInt()
        write(half)
        write(half shr 8)
    }
}.toByteArray()

/** 哪里都有一张正脸的找脸网络：粗的一层都说有，别的都说没有。 */
private fun findNet(): ByteArray {
    val ops = mutableListOf<String>()
    val outputs = mutableListOf<String>()
    var last = 0
    var next = 1
    val weights = mutableListOf<Float>()
    for ((n, stride) in listOf(1 to 2, 2 to 4, 3 to 8, 4 to 16, 5 to 32)) {
        check(n > 0)
        ops += """{"op":"half","in":$last,"out":$next}"""
        last = next++
        if (stride < 8) continue
        val sure = if (stride == 32) 1f else 0f
        // 五点：左眼、右眼、鼻尖、左嘴角、右嘴角，正脸的样子；框是 32×e^1.6 见方
        val heads = mapOf("cls" to listOf(sure), "obj" to listOf(sure), "bbox" to listOf(0.5f, 0.5f, 1.6f, 1.6f), "kps" to listOf(-0.5f, -0.5f, 1.5f, -0.5f, 0.5f, 0.6f, -0.3f, 1.8f, 1.3f, 1.8f))
        for ((name, values) in heads) {
            val w = weights.size
            repeat(values.size * 3) { weights += 0f }
            val b = weights.size
            weights += values
            ops += """{"op":"conv","in":$last,"out":$next,"w":$w,"b":$b,"ci":3,"co":${values.size},"k":1,"s":1,"p":0,"g":1}"""
            outputs += """"${name}_$stride":$next"""
            next++
        }
    }
    return netFile("""{"input":[3,640,640],"tensors":$next,"ops":[${ops.joinToString(",")}],"outputs":{${outputs.joinToString(",")}}}""", *weights.toFloatArray())
}

/** 不管什么脸，特征都是第一个数为 1。 */
private fun faceNet(): ByteArray {
    val ops = (0 until 5).map { """{"op":"half","in":$it,"out":${it + 1}}""" } + """{"op":"full","in":5,"out":6,"w":0,"b":13824,"co":512,"ci":27}"""
    return netFile("""{"input":[3,112,112],"tensors":7,"ops":[${ops.joinToString(",")}],"outputs":{"face":6}}""", *FloatArray(13824 + 512) { if (it == 13824) 1f else 0f })
}

private fun gcid(bytes: ByteArray): String {
    val total = MessageDigest.getInstance("SHA-1")
    for (at in bytes.indices step 0x40000) total.update(MessageDigest.getInstance("SHA-1").digest(bytes.copyOfRange(at, minOf(bytes.size, at + 0x40000))))
    return total.digest().joinToString("") { "%02X".format(it) }
}

private class Still(private val give: Boolean) : Picture {
    override val width = 320
    override val height = 180
    override val light = 120.0
    override val faces = emptyList<FaceBox>()
    override fun rgb() = if (give) ByteArray(width * height * 3) { (it % 251).toByte() } else null
    override fun jpeg(box: PixelBox, maxWidth: Int) = null
    override fun close() = Unit
}

/** 上次放着时没有正常结束。 */
private class BrokenMarks : PlayerMarks {
    private val kept = mutableMapOf("viewer.ownPlayer.open" to "17 · mp4 · 打开")
    override fun read(key: String) = kept[key]
    override fun write(key: String, value: String?) {
        if (value == null) kept -= key else kept[key] = value
    }
}

/** 看片版认脸：从网盘下模型、认一个不知道是谁的新视频、告诉电脑。模型是假的，流程是真的。截图在 build/viewer-faces。 */
internal fun verifyViewerFaces() {
    val out = File("build/viewer-faces").apply { mkdirs() }
    val blobs = mutableMapOf<String, ByteArray>()
    lateinit var changes: FakePikPak.Node
    lateinit var stranger: FakePikPak.Node
    lateinit var unreadable: FakePikPak.Node
    fun FakePikPak.library() {
        val people = addFolder("按人物")
        val a = addFolder("Person A", parentId = people.id)
        val old = addFile("Old clip.mp4", 900_000_000L, parentId = a.id, modified = "2026-11-01T10:00:00.000+08:00")
        for (name in listOf("日本番号", "欧美片商", "_待删除", "_导入中")) addFolder(name)
        val other = addFolder("其他")
        stranger = addFile("Stranger.mp4", 700_000_000L, parentId = other.id, modified = "2026-12-02T10:00:00.000+08:00").also { it.hash = "A".repeat(40) }
        unreadable = addFile("Unreadable.mp4", 600_000_000L, parentId = other.id, modified = "2026-12-02T09:00:00.000+08:00").also { it.hash = "B".repeat(40) }
        addFile("Before.mp4", 500_000_000L, parentId = other.id, modified = "2026-11-20T09:00:00.000+08:00").hash = "C".repeat(40)
        val library = addFolder("_片库")
        changes = addFolder("改动", parentId = library.id)
        val faces = addFolder("认脸", parentId = library.id)
        fun put(name: String, bytes: ByteArray) = addBlob(name, bytes, parentId = faces.id).also {
            it.hash = gcid(bytes)
            blobs[it.id] = bytes
        }
        val emb = ByteArray(1024).also { it[1] = 0x3c }
        put("find.net", findNet())
        put("face.net", faceNet())
        put("人脸-20261201-100000.json", """{"version":1,"since":"2026-12-01","sure":0.62,"maybe":0.54,"gap":0.06,"people":[{"id":"pa","name":"Person A","emb":"${Base64.getEncoder().encodeToString(emb)}"}]}""".encodeToByteArray())
        val text = """{"version":1,"updated":"20261201-100000","people":[{"id":"pa","name":"Person A","avatar":"","kinds":["person"],"latest":"2026-11-01","videos":["${old.id}"]}],"posters":{},"recent":[],"subtitled":[],"edits":[],"ops":["face"],"files":{"${old.id}":["Old clip.mp4",900000000,"2026-11-01T10:00:00",""]}}"""
        addBlob("people-20261201-100000.json", text.encodeToByteArray(), parentId = library.id)
        addBlob("规则-20261201-100000.json", VIEWER_RULES.encodeToByteArray(), parentId = library.id)
    }
    ShotEnv("verify-viewer-faces", localDownloads = false, extraSeed = { library() }).use { env ->
        ViewerMode.gate = ViewOnlyGate()
        OwnPlayer.guard = PlayerGuard(BrokenMarks())
        val downloaded = mutableListOf<Int>()
        val web = object : ViewerWeb {
            override suspend fun page(url: String) = "nothing"
            override suspend fun part(url: String, start: Long, length: Int) = blobs.entries.first { it.key in url }.value.also { downloaded += it.size }.copyOfRange(start.toInt(), start.toInt() + length)
            override suspend fun picture(url: String) = ByteArray(0)
            override suspend fun ask(url: String, key: String, body: String) = "{}"
        }
        // “文件”里先挑了个不对的，再挑了一个对的
        val wrong = File(env.dir, "wrong.net").also { it.writeBytes(ByteArray(100)) }
        val right = File(env.dir, "face (1).net").also { it.writeBytes(faceNet()) }
        val picks = ArrayDeque(listOf(emptyList(), listOf(wrong.path), listOf(right.path)))
        val dropped = mutableListOf<String>()
        ViewerMode.data = ViewerData(
            cache = FilePikoCacheStore(File(env.dir, "viewer-cache").path),
            kept = FilePikoCacheStore(File(env.dir, "viewer-kept").path),
            scope = env.scope,
            client = { env.services.clientManager.currentClient.value },
            repository = { env.services.driveRepository },
            web = web,
            tools = object : PictureTools {
                override val onWifi = true
                override val resting = false
                override suspend fun frame(url: String, fraction: Double): Picture? = if (unreadable.id in url) null else Still(true)
                override fun open(bytes: ByteArray): Picture? = null
            },
            faces = faceKit(File(env.dir, "viewer-faces").path, web, PlainMath),
            files = object : ViewerFiles {
                override suspend fun pick(): List<String> = picks.removeFirst()
                override fun drop(paths: List<String>) {
                    dropped += paths
                }
            },
        )
        try {
            AppScene.open(env, 412, 900, ThemeMode.LIGHT, mobile = true, waitFor = "Person A").use { app ->
                fun shot(name: String) {
                    app.settle(2_000)
                    app.save(File(out, "$name.png"))
                }
                app.click("我的")
                check(app.pumpUntil { app.hasText("要下载模型，130 MB") }) { app.texts() }
                shot("1-me")
                // 自带播放器默认开着；异常退出过就显示成关着，再打开从头来
                val settings = ViewerMode.data!!.settings
                check(app.hasText("自带播放器")) { app.texts() }
                check(app.pumpUntil { app.hasText("播放器记录") && app.hasText("17 · mp4 · 打开") }) { app.texts() }
                shot("1-player")
                app.click("自带播放器")
                check(app.pumpUntil { !app.hasText("播放器记录") }) { app.texts() }
                check(settings.flow.value.ownPlayer && OwnPlayer.guard?.broken?.value == null) { "没有从头来" }
                app.click("自带播放器")
                check(app.pumpUntil { !settings.flow.value.ownPlayer }) { "没关掉" }
                app.settle(1_500)
                check(env.server.children(changes.id).isEmpty() && File(env.dir, "viewer-faces").list().orEmpty().isEmpty()) { "没充电就自己做了" }
                // 从“文件”导入：没挑不说话，不对的不装，对的装上，剩下的还能从网盘下
                app.semanticsClick("从“文件”导入模型")
                app.settle(500)
                check(app.hasText("选 find.net 和 face.net，可以一起选")) { app.texts() }
                app.semanticsClick("从“文件”导入模型")
                check(app.pumpUntil(15_000) { app.hasText("不是要的文件：要 find.net、face.net，内容也要一样") }) { app.texts() }
                app.semanticsClick("从“文件”导入模型")
                check(app.pumpUntil(15_000) { app.hasText("装了 face.net，还差 find.net") }) { app.texts() }
                check(dropped == listOf(wrong.path, right.path) && downloaded.isEmpty()) { "$dropped $downloaded" }
                shot("1-import")
                app.semanticsClick("要下载模型，130 MB")
                check(app.pumpUntil(30_000) { app.hasText("看过 2 个，认出 1 个，还有 0 个") }) { app.texts() }
                shot("2-done")
                check(File(env.dir, "viewer-faces").list().orEmpty().size == 2) { "模型没有存下" }
                check(downloaded.all { it == findNet().size }) { "已经装了的又下了：$downloaded" }
                check(!app.hasText("从“文件”导入模型")) { app.texts() }
                val sent = env.server.children(changes.id).map { Json.parseToJsonElement(String(Base64.getUrlDecoder().decode(it.name.removePrefix("e1-")))).jsonObject }
                check(sent.size == 1) { sent }
                check(sent[0]["o"]?.jsonPrimitive?.content == "face" && sent[0]["p"]?.jsonPrimitive?.content == "pa" && sent[0]["v"]?.jsonPrimitive?.content == stranger.id) { sent }
                app.exactTextBounds("人物").maxBy { it.top }.let { app.click(it.center) }
                check(app.pumpUntil(15_000) { app.hasText("Person A（2）") }) { app.texts() }
                shot("3-people")
                // 再点一下不重做、不重发
                app.click("我的")
                check(app.pumpUntil { app.hasText("看过 2 个，认出 1 个，还有 0 个") }) { app.texts() }
                app.click("看过 2 个，认出 1 个，还有 0 个")
                app.settle(2_000)
                check(env.server.children(changes.id).size == 1) { "重发了" }
            }
            println("看片版认脸：下模型、认人、告诉电脑、不重做通过，截图在 ${out.absolutePath}")
        } finally {
            ViewerMode.gate = null
            ViewerMode.data = null
            OwnPlayer.guard = null
        }
    }
}
