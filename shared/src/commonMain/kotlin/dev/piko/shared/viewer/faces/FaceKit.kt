package dev.piko.shared.viewer.faces

import dev.piko.shared.viewer.Picture
import dev.piko.shared.viewer.PictureTools
import dev.piko.shared.viewer.ViewerWeb
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** `/_片库` 里放认脸用的东西的文件夹，由电脑写。 */
const val FACES_FOLDER = "认脸"

/** 网盘上认脸要用的：样脸和两个模型。 */
class FaceFiles(val book: FileStat, val find: FileStat, val face: FileStat) {
    val models: List<FileStat> get() = listOf(find, face)

    companion object {
        private val BOOK = Regex("人脸-[0-9]{8}-[0-9]{6}\\.json")
        private const val MAX_BOOK = 4_000_000L
        private const val MAX_MODEL = 200_000_000L

        /** 列出来的文件里挑：样脸取最新的；缺哪样都为 null。 */
        fun of(files: List<FileStat>): FaceFiles? {
            val there = files.filter { !it.isFolder && !it.trashed }
            fun model(name: String) = there.singleOrNull { it.name == name && it.sizeBytes in 1..MAX_MODEL && it.hash.length == 40 }
            val book = there.filter { BOOK.matches(it.name) && it.sizeBytes in 1..MAX_BOOK }.maxByOrNull { it.name } ?: return null
            return FaceFiles(book, model("find.net") ?: return null, model("face.net") ?: return null)
        }
    }
}

/** 模型存在手机上的 [dir]（缓存目录，系统清掉就重新下）。文件名里带指纹，换了模型自然重新下。 */
class FaceKit(private val dir: Path, private val web: ViewerWeb, private val math: FaceMath) {
    private fun path(file: FileStat) = Path(dir, "${file.hash.lowercase()}.net")

    private fun size(path: Path): Long = SystemFileSystem.metadataOrNull(path)?.size ?: 0

    fun has(file: FileStat): Boolean = size(path(file)) == file.sizeBytes

    fun has(files: FaceFiles): Boolean = files.models.all(::has)

    /**
     * 下载一个模型，断了从断的地方接着下，下完核对指纹。[url] 每次现取；[go] 说能不能接着下。
     * 返回下完了没有；核对不上的扔掉，抛出来。
     */
    suspend fun download(file: FileStat, url: suspend () -> String?, go: () -> Boolean, onProgress: (Long) -> Unit): Boolean {
        val target = path(file)
        if (has(file)) return true
        SystemFileSystem.createDirectories(dir)
        val part = Path(dir, "${file.hash.lowercase()}.part")
        if (size(part) > file.sizeBytes) SystemFileSystem.delete(part, mustExist = false)
        val link = url() ?: return false
        while (size(part) < file.sizeBytes) {
            currentCoroutineContext().ensureActive()
            if (!go()) return false
            val at = size(part)
            val length = minOf(CHUNK.toLong(), file.sizeBytes - at).toInt()
            val bytes = web.part(link, at, length)
            // 不写入空响应或不完整的 Range 数据，保留已校验长度的断点。
            if (bytes.size != length) throw BadNet("range length")
            SystemFileSystem.sink(part, append = true).buffered().use { it.write(bytes) }
            onProgress(size(part))
        }
        val hash = SystemFileSystem.source(part).buffered().use { PikPakHash.fromSource(it, file.sizeBytes) }
        if (!hash.equals(file.hash, ignoreCase = true)) {
            SystemFileSystem.delete(part, mustExist = false)
            throw BadNet("hash")
        }
        SystemFileSystem.atomicMove(part, target)
        return true
    }

    /** [from] 是手机上的一个文件，大小和指纹对得上哪个模型就装成哪个；都对不上为 null。 */
    fun install(from: String, files: FaceFiles): FileStat? {
        val source = Path(from)
        val length = size(source)
        val candidates = files.models.filter { it.sizeBytes == length }
        if (candidates.isEmpty()) return null
        val hash = SystemFileSystem.source(source).buffered().use { PikPakHash.fromSource(it, length) }
        val file = candidates.firstOrNull { hash.equals(it.hash, ignoreCase = true) } ?: return null
        if (has(file)) return file
        SystemFileSystem.createDirectories(dir)
        val part = Path(dir, "${file.hash.lowercase()}.part")
        SystemFileSystem.sink(part).buffered().use { out -> SystemFileSystem.source(source).buffered().use { it.transferTo(out) } }
        if (size(part) != file.sizeBytes) {
            SystemFileSystem.delete(part, mustExist = false)
            return null
        }
        SystemFileSystem.atomicMove(part, path(file))
        return file
    }

    /** 不是现在这两个模型的都删掉。 */
    fun tidy(files: FaceFiles) {
        val keep = files.models.mapTo(mutableSetOf()) { path(it).name }
        val parts = files.models.mapTo(mutableSetOf()) { "${it.hash.lowercase()}.part" }
        if (!SystemFileSystem.exists(dir)) return
        for (file in SystemFileSystem.list(dir)) if (file.name !in keep && file.name !in parts) SystemFileSystem.delete(file, mustExist = false)
    }

    /** 读进内存（130 MB）。用完就放手，不要一直留着。 */
    fun open(files: FaceFiles): FaceReader = FaceReader(net(files.find), net(files.face), math)

    private fun net(file: FileStat): Net = SystemFileSystem.source(path(file)).buffered().use { Net.read(it, file.sizeBytes) }

    private companion object {
        const val CHUNK = 2 * 1024 * 1024
    }
}

/** [directory] 放模型，缓存目录就行。 */
fun faceKit(directory: String, web: ViewerWeb, math: FaceMath): FaceKit = FaceKit(Path(directory), web, math)

/** 在片子的哪些地方取画面认人。 */
val FACE_MOMENTS = listOf(0.06, 0.15, 0.28, 0.42, 0.58, 0.75)

/** 一部片里认出的人；一张画面都取不到为 null。[go] 说能不能接着做，不能就当没看完，也为 null。 */
suspend fun PictureTools.peopleIn(url: String, reader: FaceReader, book: FaceBook, go: () -> Boolean = { true }): List<KnownFace>? {
    val hits = mutableListOf<Pair<KnownFace, Double>>()
    var pictures = 0
    for (moment in FACE_MOMENTS) {
        currentCoroutineContext().ensureActive()
        if (!go()) return null
        val picture = frame(url, moment) ?: continue
        try {
            val pixels = picture.pixels() ?: continue
            pictures++
            for (read in reader.read(pixels)) book.recognise(read.vector)?.let { hits += it }
        } catch (e: CancellationException) {
            throw e
        } finally {
            picture.close()
        }
        // 看过三张、已经定得下来就够了
        if (pictures >= 3 && book.decide(hits).isNotEmpty()) break
    }
    return if (pictures == 0) null else book.decide(hits)
}

internal fun Picture.pixels(): Pixels? = rgb()?.let { Pixels(width, height, it) }
