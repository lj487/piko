package dev.piko.shared.viewer

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.faces.FaceBook
import dev.piko.shared.viewer.faces.FaceReader
import dev.piko.shared.viewer.faces.pixels
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.ImportProblem
import io.github.nihildigit.pikpak.FileStat
import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.viewer.imports.stemOf
import io.github.nihildigit.pikpak.imageThumbnailUrlOf
import io.github.nihildigit.pikpak.listFiles
import io.github.nihildigit.pikpak.videoThumbnailUrlOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

/** 海报、大头照做到哪了。 */
data class PictureProgress(
    val waiting: Int = 0, val made: Int = 0, val failed: Int = 0, val running: Boolean = false, val why: String = "",
    val savedPosters: Int = 0, val savedHeads: Int = 0, val pendingUpload: Int = 0, val pendingIndex: Int = 0,
    val retryLater: Int = 0,
    val reused: Int = 0, val generated: Int = 0, val stage: String = "",
)

@Serializable
private data class SavedPictures(
    /** 视频指纹 → 海报的指纹。 */
    val posters: Map<String, String> = emptyMap(),
    /** 人物 id → 大头照的指纹。 */
    val heads: Map<String, String> = emptyMap(),
    /** 人物 id → 自己挑的大头照的指纹，电脑写进索引以前先在手机上显示。 */
    val chosen: Map<String, String> = emptyMap(),
    /** 做不成的，到什么时候再试（秒）。 */
    val later: Map<String, Long> = emptyMap(),
    /** 2：1.2 起换了打开视频的办法，以前没做成的都再试。 */
    val version: Int = 1,
    /** 已生成、尚未完成上传的图片指纹。图片字节另存，避免每次重试重新抽帧。 */
    val staged: Map<String, String> = emptyMap(),
    /** 已上传、尚未同步索引的图片；重试只提交索引。 */
    val unsent: Map<String, String> = emptyMap(),
    val verified: Set<String> = emptySet(),
    val receipts: Map<String, PictureReceipt> = emptyMap(),
)

@Serializable
private data class PictureReceipt(val id: String, val at: Long)

/** 海报和大头照：电脑还没做的手机做，传到 `/_片库/封面`；自己挑大头照也在这里。 */
class PictureWork internal constructor(
    private val context: WorkContext,
    private val avbase: Avbase,
    private val javdb: JavdbLookup,
    private val previews: dev.piko.shared.data.PikoCacheStore?,
    /** 新来的视频。 */
    private val fresh: () -> List<FreshVideo>,
    /** TPDB 上这个人的照片地址。 */
    private val photoOf: suspend (name: String) -> String?,
    private val faceReader: suspend () -> FaceReader?,
    /** 电脑写的样脸。 */
    private val faceBook: suspend () -> FaceBook? = { null },
    /** 做好了新的。 */
    private val onMade: suspend () -> Unit,
) {
    private val pictureState = MutableStateFlow(PictureProgress())
    private val making = Mutex()
    private val candidateAttempts = mutableMapOf<String, Long>()
    private val candidateCache = Mutex()
    val state: StateFlow<PictureProgress> = pictureState.asStateFlow()
    val canMake: Boolean get() = context.tools != null
    /** 这一轮做大头照用的认脸模型（130 MB）：要用时读一次，这一轮做完放掉。 */
    private var reader: FaceReader? = null
    private var readerAsked = false

    private val saved = KeptState(context.kept, SavedPictures.serializer(), SavedPictures(version = SAVED_VERSION), "pictures") { it.copy(later = it.later.filterValues { until -> until > context.now() / 1000 }) }

    /** 自己挑的大头照在手机上的那份：指纹 → 文件路径。网盘那头要过一阵才有缩略图，人物墙先用这份。 */
    private val localState = MutableStateFlow<Map<String, String>>(emptyMap())
    val localHeads: StateFlow<Map<String, String>> = localState.asStateFlow()

    private fun headKey(hash: String) = "head-${hash.uppercase()}.jpg"

    /** 返回是不是从旧的一份升上来的。 */
    internal suspend fun open(account: String): Boolean {
        var old = false
        saved.open(account) {
            old = it.version < 2 // only the original v2 migration upgrades FaceWork
            val migrated = it.copy(posters = normalizeProcessedKeys(it.posters) { a, _ -> a })
            if (it.version < SAVED_VERSION) migrated.copy(later = emptyMap(), version = SAVED_VERSION) else migrated
        }
        candidateAttempts.clear()
        pictureState.value = PictureProgress()
        recount()
        localState.value = saved.value.chosen.values.mapNotNull { hash -> context.kept.pathOf(headKey(hash))?.let { hash to it } }.toMap()
        return old
    }

    /** 照着换上手机做好的、自己挑的。电脑已经写进索引的自己挑的不用再记。 */
    internal suspend fun dressing(index: PeopleIndex, view: CatalogView): (PeopleIndex) -> PeopleIndex {
        if (saved.value.chosen.any { (id, hash) -> index.person(id)?.avatarHash == hash }) {
            saved.change { it.copy(chosen = it.chosen.filter { (id, hash) -> index.person(id)?.avatarHash != hash }) }
        }
        recount()
        val now = saved.value
        val byHash = view.videos.mapNotNull { (row, _) ->
            processedVideoKey(row.hash)?.let { key -> now.posters[key] ?: context.processing.get("poster", key)?.values?.singleOrNull() }?.let { row.id to it }
        }.toMap() + reuseIndexedPosters(index, view)
        return { plain ->
            val heads = plain.people.mapNotNull { person -> context.processing.get("head", person.id)?.values?.singleOrNull()?.let { person.id to it } }.toMap() + now.heads
            plain.decorated(byHash, heads, now.chosen)
        }
    }

    /** Automatic pictures only fill gaps. A verified LOOK in the cloud command log wins on replay. */
    internal fun cloudArtwork(index: PeopleIndex): PeopleIndex {
        val posters = index.files.mapNotNull { (id, file) ->
            processedVideoKey(file.hash)?.let { context.processing.get("poster", it)?.values?.singleOrNull() }?.let { id to it }
        }.toMap()
        val heads = index.people.mapNotNull { person ->
            context.processing.get("head", person.id)?.values?.singleOrNull()?.let { person.id to it }
        }.toMap()
        return index.decorated(posters, heads)
    }

    private fun recount() {
        val records = saved.value
        val now = context.now() / 1000
        pictureState.update { it.copy(
            savedPosters = records.posters.size,
            savedHeads = records.heads.size,
            pendingUpload = records.staged.size,
            pendingIndex = records.unsent.size,
            retryLater = records.later.count { (_, until) -> until > now },
        ) }
    }

    internal fun processingRecords(): List<ProcessingRecord> =
        saved.value.let { known ->
            known.posters.filterKeys { it in known.verified && it !in known.unsent }.map { (key, hash) -> ProcessingRecord("poster", key, listOf(hash)) } +
                known.heads.filterKeys { it in known.verified && it !in known.unsent }.map { (key, hash) -> ProcessingRecord("head", key, listOf(hash)) }
        }

    private class PictureTask(val key: String, val make: suspend () -> ByteArray?)

    /** 现在就做，不等充电。 */
    fun now() {
        context.scope.launch { ViewerBusy.holding { make(asked = true) } }
    }

    /** 仅续传已有图片和索引，不读取视频、不生成新图片。 */
    fun retryNow() { context.scope.launch { ViewerBusy.holding { make(asked = true, retryOnly = true) } } }

    /** 连着 Wi-Fi、在充电、手机不烫时做几张。[most] 是这次最多几张；[asked] 是人点的，不等充电。 */
    suspend fun make(most: Int = 20, asked: Boolean = false, retryOnly: Boolean = false) {
        val tools = context.tools ?: return
        val owner = context.owner ?: return
        if (!tools.onWifi || (!asked && !tools.resting)) {
            if (asked) pictureState.update { it.copy(why = "需要连接 Wi-Fi 才能处理图片") }
            return
        }
        if (!making.tryLock()) return
        var madeThisRound = false
        pictureState.update { it.copy(running = true, why = "", made = 0, failed = 0, reused = 0, generated = 0, waiting = 0, stage = "核对云端记录") }
        try {
            if (!context.processing.refresh(owner, force = asked)) {
                pictureState.update { it.copy(why = "云端处理记录读取失败，暂停生成") }
                return
            }
            context.processing.publish(owner, processingRecords())
            // 先补发已上传的记录，再续传已生成的图片；成功的任务不再读视频。
            pictureState.update { it.copy(stage = "恢复待上传、待同步任务") }
            madeThisRound = resumePictures(owner, asked)
            recount()
            pictureState.update { it.copy(stage = "扫描缺少海报和头像的文件") }
            val todo = if (retryOnly) emptyList() else wanted(tools, asked)
            pictureState.update { it.copy(waiting = todo.size) }
            if (context.owner != owner || !tools.onWifi) return
            var done = 0
            for (task in todo.take(most)) {
                if (context.owner != owner || !tools.onWifi || !(asked || tools.resting)) break
                // 没做成的原因：取不到画面，还是传不上去。日志里也记，没有片名
                var why = ""
                try {
                    pictureState.update { it.copy(stage = "核对已有云端图片") }
                    val existing = existingPicture(owner, task.key)
                    if (existing != null) {
                        registerUploaded(owner, task.key, existing)
                        syncPicture(owner, task.key, existing, verifiedThisRun = true)
                        pictureState.update { it.copy(reused = it.reused + 1) }
                    } else {
                    pictureState.update { it.copy(stage = "生成并校验图片") }
                    val bytes = task.make()
                    if (context.owner != owner) break
                    if (bytes != null && validArtworkUpload(tools, bytes)) {
                        pictureState.update { it.copy(generated = it.generated + 1, stage = "上传并核验文件") }
                        stageAndUpload(owner, task.key, bytes, uploadNow = tools.onWifi && (asked || tools.resting))
                        if (!tools.onWifi || (!asked && !tools.resting)) break
                    } else {
                        if (!tools.onWifi || (!asked && !tools.resting)) break
                        why = if (bytes == null) "取不到合适画面" else "图片解码、尺寸或亮度不合格"
                    }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ViewOnlyException) {
                    PikoLog.w(TAG, "Picture refused: ${e.errorDescription}")
                    pictureState.update { it.copy(why = e.errorDescription.orEmpty()) }
                    throw e
                } catch (e: Exception) {
                    context.note(e)
                    why = context.reason(e)
                    PikoLog.w(TAG, "Picture not made: ${e::class.simpleName}")
                }
                if (context.owner != owner) break
                val pending = task.key in saved.value.staged || task.key in saved.value.unsent
                val ok = why.isEmpty() && !pending && task.key in saved.value.verified
                madeThisRound = madeThisRound || ok || task.key in saved.value.unsent
                if (!ok && !pending) {
                    val retry = if (why == "取不到合适画面" || why == "图片解码、尺寸或亮度不合格") PICTURE_RETRY else TRANSIENT_RETRY
                    saved.changeFor(owner) { it.copy(later = it.later + (task.key to context.now() / 1000 + retry)) }
                }
                done++
                recount()
                pictureState.update { it.copy(waiting = todo.size - done, made = it.made + if (ok) 1 else 0, failed = it.failed + if (why.isNotEmpty()) 1 else 0, why = why.ifEmpty { it.why }) }
            }
            if (!retryOnly && context.owner == owner && tools.onWifi && (asked || tools.resting)) backfillCandidates(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            context.note(e)
            pictureState.update { it.copy(why = context.reason(e)) }
        } finally {
            reader = null
            readerAsked = false
            recount()
            pictureState.update { it.copy(running = false, stage = "") }
            making.unlock()
        }
        if (madeThisRound && context.owner == owner) onMade()
    }

    /** Full, complete library snapshot; no age cut-off on missing artwork. */
    private suspend fun wanted(tools: PictureTools, asked: Boolean): List<PictureTask> {
        val owner = context.owner ?: return emptyList()
        val index = context.people.state.value.plain?.takeIf { !it.fromFolders } ?: return emptyList()
        val grown = context.people.grown() ?: index
        val rules = context.rules()?.let(context::bookOf)
        val time = context.now() / 1000
        val known = saved.value
        fun due(key: String) = key !in known.staged && key !in known.unsent && (known.later[key] ?: 0) <= time
        var view = context.catalog.completeTreeView(owner)
        if (view == null && asked) {
            val repo = context.repository()
            if (repo.currentAccount != owner) return emptyList()
            repo.probeRemoteChanges(force = true, incrementalOnly = false).getOrThrow()
            view = context.catalog.completeTreeView(owner)
        }
        val complete = view ?: throw ImportProblem("完整目录尚未同步，暂停生成")
        if (context.owner != owner) return emptyList()
        val posters = missingPosterRows(index, complete) { key ->
            (key in known.posters && key in known.verified) || context.processing.get("poster", key) != null || !due(key)
        }.mapNotNull { (row, path) -> processedVideoKey(row.hash)?.let { key -> PictureTask(key) { posterFor(tools, rules, row, path) } } }
        val freshNamed = fresh().flatMap { video ->
            video.people.map { Triple(personIdOf(it), it, false) to video } +
                video.identifiedPeople.map { Triple(it.id, it.name, true) to video }
        }.groupBy { it.first.first }
        val rows = complete.videos.associateBy { it.first.id }
        val ownerCounts = grown.people.flatMap { it.videoIds.distinct() }.groupingBy { it }.eachCount()
        val heads = grown.people.filter { person ->
            PERSON_PICTURE_KEY.matches(person.id) && !person.isDraft && index.person(person.id)?.avatarHash.isNullOrBlank() && person.id !in known.chosen &&
                (person.id !in known.heads || person.id !in known.verified) && context.processing.get("head", person.id) == null && due(person.id)
        }.mapNotNull { person ->
            val named = freshNamed[person.id].orEmpty()
            // For established people, use their indexed videos only; do not guess an identity.
            val indexed = person.videoIds.mapNotNull { id ->
                val (row, path) = rows[id] ?: return@mapNotNull null
                val kind = if (path.startsWith("/日本番号/")) PersonKind.CODE else if (PersonKind.WESTERN in person.kinds) PersonKind.WESTERN else PersonKind.PERSON
                val single = ownerCounts[id] == 1
                FreshVideo(row, path, if (single) listOf(person.name) else emptyList(), kind, false)
            }
            val videos = (named.map { it.second } + indexed).distinctBy { it.row.id }
            if (videos.isEmpty()) null else PictureTask(person.id) {
                headFor(tools, rules, person.name, videos, named.any { it.first.third })
            }
        }
        return interleavePictures(heads, posters)
    }

    private suspend fun posterFor(tools: PictureTools, rules: ImportRules?, row: CatalogRow, path: String): ByteArray? {
        val code = if (path.startsWith("/日本番号/")) rules?.javName(stemOf(row.name))?.code else null
        return coverOrFrame(
            cover = {
                val cover = code?.let { avbase.work(it) }?.cover.orEmpty()
                if (cover.isEmpty()) null else tools.open(context.web.picture(cover))?.using { picture ->
                    picture.front().takeIf { it != null && validPicture(tools, it) }
                }
            },
            frame = { tools.opened(row.id, { context.link(row.id) }) { url -> tools.posterOf(url) } },
        )
    }
    private suspend fun crop(tools: PictureTools, url: String?, front: Boolean): ByteArray? {
        if (url.isNullOrBlank()) return null
        return try {
            tools.open(context.web.picture(url))?.using { it.head(rightHalf = front, smallest = if (front) 75.0 else 56.0) }
                ?.takeIf { validPicture(tools, it) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    private val previewLock = Mutex()
    private val previewMisses = mutableMapOf<String, Long>()

    private fun eligibleForPreview(person: Person): Boolean {
        val record = saved.value
        val hash = person.avatarHash
        // After cloud acknowledgement chosen is removed, but the local manual JPEG remains.
        if (hash.isNotBlank() && context.kept.pathOf(headKey(hash)) != null) return false
        val generated = record.heads[person.id] ?: context.processing.get("head", person.id)?.values?.singleOrNull()
        return canPreviewPortrait(hash, record.chosen[person.id], generated)
    }

    /** 只在界面看得到时调用。本机预览不改人物索引，也不进入云端上传队列。 */
    suspend fun preview(person: Person): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        val cache = previews ?: return@withContext null
        val owner = context.owner ?: return@withContext null
        val tools = context.tools ?: return@withContext null
        val index = context.people.indexFor(owner) ?: return@withContext null
        if (index.person(person.id) !== person || !eligibleForPreview(person)) return@withContext null
        val codes = if (PersonKind.CODE in person.kinds) person.videoIds.asSequence()
            .mapNotNull { index.files[it]?.name }
            .mapNotNull { dev.piko.shared.naming.parseMediaName(it).av?.code }
            .distinct().take(2).toList() else emptyList()
        val posters = index.portraitPosters(person)
        if (codes.isEmpty() && posters.isEmpty()) return@withContext null
        val version = accountKey(listOf("framed-v2", person.id, person.avatarHash, person.name, codes, posters).joinToString("|"))
        val key = "portrait-" + accountKey(owner) + "-$version.jpg"
        fun current() = context.owner == owner && context.people.indexFor(owner)?.person(person.id) === person
        // A cached portrait must not queue behind another person's remote lookup.
        cache.pathOf(key)?.let { return@withContext it.takeIf { current() } }
        previewLock.withLock {
            if (!current() || !eligibleForPreview(person)) return@withLock null
            cache.pathOf(key)?.let { return@withLock it }
            if (!tools.onWifi || (previewMisses[key] ?: 0L) > context.now()) return@withLock null
            try {
                val bytes = codes.firstNotNullOfOrNull { number ->
                    if (!current() || !tools.onWifi) return@withLock null
                    val url = javdb.portrait(number, person.name)
                    if (!current() || !tools.onWifi) return@withLock null
                    crop(tools, url, false)
                } ?: posters.firstNotNullOfOrNull { hash ->
                    if (!current() || !tools.onWifi) return@withLock null
                    crop(tools, imageThumbnailUrlOf(hash, large = true), true)
                }
                if (!current() || !eligibleForPreview(person)) return@withLock null
                if (bytes == null) {
                    if (previewMisses.size >= 256) previewMisses.remove(previewMisses.keys.first())
                    previewMisses[key] = context.now() + 300_000
                    return@withLock null
                }
                cache.writeStream(key) { it.write(bytes) }
                cache.pathOf(key).takeIf { current() }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
    }

    /** 按已核实的演员资料取头像。找不到时只裁剪单人作品，避免把同片其他人设为头像。 */
    private suspend fun headFor(tools: PictureTools, rules: ImportRules?, name: String, videos: List<FreshVideo>, identified: Boolean): ByteArray? {
        fun code(video: FreshVideo): String? = if (video.kind != PersonKind.CODE) null else
            rules?.javName(stemOf(video.row.name))?.code ?: dev.piko.shared.naming.parseMediaName(video.row.name).av?.code
        val workCodes = videos.asSequence().mapNotNull(::code).distinct().take(2)
        if (previews != null) for (number in workCodes) {
            crop(tools, javdb.portrait(number, name), false)?.let { return it }
        }
        val index = context.people.state.value.index
        val single = videos.filter {
            (it.people == listOf(name) && it.identifiedPeople.isEmpty()) ||
                (it.people.isEmpty() && it.identifiedPeople.singleOrNull()?.name == name)
        }
        for (video in single.take(3)) {
            val hash = index?.posters?.get(video.row.id)?.takeIf { it.isNotBlank() }
            if (previews != null && hash != null) crop(tools, imageThumbnailUrlOf(hash, large = true), true)?.let { return it }
            val number = code(video) ?: continue
            val work = avbase.known(number)
            if (work?.actors?.singleOrNull()?.let { plainName(it) == plainName(name) } == true) {
                crop(tools, work.cover, true)?.let { return it }
            }
        }
        if (identified) return null
        val image = photoOf(name) ?: return null
        return tools.open(context.web.picture(image))?.using { photo ->
            if (photo.faces.count { it.pixels >= 40.0 } != 1) null else headLike(tools, photo, videos) ?: photo.head()
        }
    }

    /** 片子里和 [photo] 最像的一张脸。没有模型、不够像、分不出是谁都为 null。 */
    private suspend fun headLike(tools: PictureTools, photo: Picture, videos: List<FreshVideo>): ByteArray? {
        if (!readerAsked) {
            readerAsked = true
            reader = faceReader()
        }
        val reader = reader ?: return null
        val wanted = photo.pixels()?.let { reader.read(it) }?.firstOrNull()?.vector ?: return null
        val seen = mutableListOf<LikeFace>()
        for (video in videos.take(HEAD_VIDEOS)) {
            tools.opened(video.row.id, { context.link(video.row.id) }) { url ->
                for (moment in headMoments(0)) {
                    tools.frame(url, moment)?.using { picture ->
                        picture.pixels()?.let { reader.read(it) }.orEmpty().forEach { read -> picture.likeFace(wanted, read.vector, read.face.left, read.face.right)?.let { seen += it } }
                    }
                }
            }
        }
        return bestLike(seen)?.bytes
    }

    /** 换头像用的认脸模型（130 MB）：页面开着时留着，几批都用这一个；关了（[doneWithFaces]）就放掉。 */
    @Volatile
    private var shotReader: FaceReader? = null
    private val shotReading = Mutex()

    private suspend fun shotReader(): FaceReader? = reader ?: shotReading.withLock { shotReader ?: faceReader().also { shotReader = it } }

    /** 换头像的页面关了：模型放掉。 */
    fun doneWithFaces() {
        shotReader = null
    }

    /**
     * 重新获取头像的候选脸：从这个人自己的海报、截图和片子里找，每次 [round] 看别的片子、别的地方，找到一张给一张。
     * 每张脸都认一下、和样脸比一下，留着结果，要列哪些由 [pickFaces] 按「像不像」「角度」挑。
     * 取图和认脸同时做：下一张在网上取的时候，这一张在认。和样脸比时很像的够多了就不再往下看。[onProgress] 是看了几张、一共几张。
     */
    suspend fun faceOptions(
        person: Person,
        round: Int,
        onProgress: suspend (looked: Int, total: Int) -> Unit = { _, _ -> },
        onFound: suspend (FaceOption) -> Unit,
    ) = withContext(Dispatchers.Default) {
        val tools = context.tools ?: return@withContext
        val index = context.people.state.value.index ?: return@withContext
        val ids = index.ownFirst(person)
        val clock = TimeSource.Monotonic.markNow()
        val read = shotReader()
        val loading = clock.elapsedNow().inWholeMilliseconds
        val book = if (read == null) null else faceBook()?.takeIf { it.knows(person.id) }
        // 海报、截图按指纹取，不占网盘流量，先看
        val posters = turnOf(ids, round, SHOT_POSTERS).mapNotNull { id ->
            (index.posters[id]?.let { imageThumbnailUrlOf(it, large = true) } ?: index.files[id]?.hash?.takeIf { it.isNotBlank() }?.let { videoThumbnailUrlOf(it, large = true) })?.let { id to it }
        }
        val videos = turnOf(ids, round, SHOT_VIDEOS)
        val moments = headMoments(round)
        val total = posters.size + videos.size * moments.size
        var problem: Exception? = null
        var looked = 0
        var faces = 0
        var sure = 0
        var reading = 0L
        val pictures = Channel<Pair<String, Picture?>>(AHEAD) { it.second?.close() }
        try {
            coroutineScope {
                val fetching = launch {
                    suspend fun fetch(id: String, open: suspend () -> Picture?) {
                        val picture = try {
                            open()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            problem = e
                            null
                        }
                        pictures.send(id to picture)
                    }
                    for ((id, link) in posters) fetch(id) { tools.open(context.web.picture(link)) }
                    for (id in videos) {
                        var sent = 0
                        try {
                            tools.opened(id, { context.link(id) }) { url ->
                                for (moment in moments) {
                                    fetch(id) { tools.frame(url, moment) }
                                    sent++
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            problem = e
                        }
                        repeat(moments.size - sent) { pictures.send(id to null) }
                    }
                    pictures.close()
                }
                for ((id, picture) in pictures) {
                    looked++
                    if (picture != null) {
                        val started = clock.elapsedNow()
                        val found = try {
                            picture.using { it.optionsIn(id, read, book, person.id) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            problem = e
                            emptyList()
                        }
                        reading += (clock.elapsedNow() - started).inWholeMilliseconds
                        for (option in found) {
                            faces++
                            if (option.level == FaceMatch.STRICT) sure++
                            onFound(option)
                        }
                    }
                    onProgress(looked, total)
                    if (book != null && sure >= ENOUGH_SURE) {
                        fetching.cancel()
                        break
                    }
                }
            }
        } finally {
            // 没来得及认的图关掉
            pictures.cancel()
        }
        val how = if (read == null) "no model" else if (book == null) "grouped" else "sample"
        PikoLog.i(TAG, "Head shots: $how, model ${loading}ms, pictures $looked/$total, faces $faces, sure $sure, reading ${reading}ms, all ${clock.elapsedNow().inWholeMilliseconds}ms")
        if (faces == 0) problem?.let { throw it }
    }

    private fun sourceKey(owner: String, hash: String) = "portrait-source-${accountKey(owner)}-${hash.uppercase()}.jpg"

    /** Only edited portraits have a local original. Never send the uncropped image to the drive. */
    suspend fun previousPortrait(person: Person): HeadShot? = withContext(Dispatchers.Default) {
        val owner = context.owner ?: return@withContext null
        val hash = person.avatarHash.takeIf { it.isNotBlank() } ?: return@withContext null
        try {
            val bytes = context.kept.readStream(headKey(hash)) { it.readByteArray() } ?: return@withContext null
            if (!jpegSignature(bytes) || !gcidOf(bytes).equals(hash, ignoreCase = true)) return@withContext null
            val key = sourceKey(owner, hash)
            val original = previews?.readStream(key) { it.readByteArray() }?.takeIf(::jpegSignature)
            val frame = if (original == null) null else previews?.read("$key.json")?.let { text ->
                runCatching { Json.decodeFromString(PortraitCrop.serializer(), text) }.getOrNull()
            }
            if (context.owner != owner) return@withContext null
            HeadShot(bytes, 1.0, source = original, framing = frame)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    suspend fun singleFace(bytes: ByteArray): FaceBox? = withContext(Dispatchers.Default) {
        context.tools?.open(bytes)?.using { it.faces.filter { face -> face.pixels >= 40 }.singleOrNull() }
    }

    suspend fun adjustedPortrait(shot: HeadShot, crop: PortraitCrop): HeadShot? = withContext(Dispatchers.Default) {
        val tools = context.tools ?: return@withContext null
        val original = shot.source ?: shot.bytes
        var unchanged = false
        val bytes = tools.open(original)?.using {
            unchanged = shot.source != null && shot.face?.let { face -> PortraitCrop.automatic(it.width, it.height, face) } == crop
            if (crop.validFor(it.width, it.height)) it.jpeg(crop.box(), POSTER_WIDTH) else null
        } ?: return@withContext null
        if (!validArtworkUpload(tools, bytes)) return@withContext null
        // A manual pan can move to another person. Only keep the embedding for the original face.
        val vector = shot.vector.takeIf { unchanged }
        HeadShot(bytes, shot.worth, shot.front, vector, source = original, framing = crop)
    }

    /**
     * 用 [bytes] 当 [person] 的大头照：手机上马上换（图先存在手机上），再传上去、告诉电脑。
     * 没传上去、没告诉成就换回原来的，把原因抛出去。
     */
    suspend fun useHead(person: String, bytes: ByteArray, original: ByteArray? = null, framing: PortraitCrop? = null) = withContext(Dispatchers.Default) {
        val owner = context.owner ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val tools = context.tools ?: throw ImportProblem("没有图片解码工具")
        require(PERSON_PICTURE_KEY.matches(person) && validArtworkUpload(tools, bytes))
        requireOwner(owner)
        val hash = gcidOf(bytes)
        val before = saved.value.chosen[person]
        try {
            context.kept.writeStream(headKey(hash)) { it.write(bytes) }
            requireOwner(owner)
            context.kept.pathOf(headKey(hash))?.let { path -> localState.update { it + (hash to path) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            requireOwner(owner)
            PikoLog.w(TAG, "Portrait not kept on the phone: ${e::class.simpleName}")
        }
        if (!saved.changeForDurably(owner) { it.copy(chosen = it.chosen + (person to hash)) }) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        context.scope.launch { if (context.owner == owner) onMade() }
        try {
            put(HEADS_FOLDER, "$person-${hash.take(8).lowercase()}.jpg", bytes, hash, owner)
            requireOwner(owner)
            context.send(PeopleEdit(context.editId(), context.now() / 1000, EditKind.LOOK, person = person, video = hash))
            requireOwner(owner)
            context.scope.launch { if (context.owner == owner) onMade() }
        } catch (e: CancellationException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                saved.changeFor(owner) { record ->
                    if (record.chosen[person] != hash) record else if (before == null) record.copy(chosen = record.chosen - person) else record.copy(chosen = record.chosen + (person to before))
                }
            }
            throw e
        } catch (e: Exception) {
            saved.changeFor(owner) { record ->
                if (record.chosen[person] != hash) record else if (before == null) record.copy(chosen = record.chosen - person) else record.copy(chosen = record.chosen + (person to before))
            }
            context.scope.launch { if (context.owner == owner) onMade() }
            throw e
        }
        // Cache writes must never roll back an acknowledged cloud edit.
        if (original != null && jpegSignature(original) && previews != null) {
            try {
                val key = sourceKey(owner, hash)
                previews.writeStream(key) { it.write(original) }
                if (framing != null) previews.write("$key.json", Json.encodeToString(PortraitCrop.serializer(), framing))
            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* optional local copy */ }
        }
    }

    private fun prepareCandidate(bytes: ByteArray): ByteArray? {
        val tools = context.tools ?: return null
        return try {
            tools.open(bytes)?.using { it.candidateHead() }?.takeIf { validArtworkUpload(tools, it) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    }

    private suspend fun publishCandidate(owner: String, source: String, bytes: ByteArray) {
        try {
            requireOwner(owner)
            if (context.processing.get(CANDIDATE_KIND, source) != null) return
            val hash = gcidOf(bytes)
            put("$CANDIDATE_FOLDER/${hash.take(2)}", "$hash.jpg", bytes, hash, owner)
            context.processing.publish(owner, listOf(ProcessingRecord(CANDIDATE_KIND, source, listOf(hash))))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { context.note(e) }
    }

    /** Bounded migration of existing posters without video extraction. */
    private suspend fun backfillCandidates(owner: String) {
        val index = context.people.state.value.index ?: return
        val now = context.now()
        val sources = index.posters.entries.mapNotNull { (id, raw) ->
            val mark = processedVideoKey(raw) ?: return@mapNotNull null
            val video = index.files[id]?.hash?.let(::processedVideoKey) ?: return@mapNotNull null
            mark to video
        }.distinctBy { it.first }.filter { (mark, _) ->
            context.processing.get(CANDIDATE_KIND, mark) == null &&
                (candidateAttempts[mark] ?: Long.MIN_VALUE) < now - 86_400_000L
        }.take(4)
        for ((mark, video) in sources) {
            requireOwner(owner)
            if (context.tools?.onWifi != true) return
            candidateAttempts[mark] = now
            try {
                val parent = pictureDirectory(owner, listOf(LIBRARY_FOLDER, COVERS_FOLDER, video.take(2)), false) ?: continue
                val file = pictureFile(context.drive().listFiles(parent), "$video.jpg") ?: continue
                if (file.hash.uppercase() != mark || file.sizeBytes !in 2_000L..2_000_000L) continue
                val bytes = context.repository().readBytes(file.id).getOrThrow()
                requireOwner(owner)
                if (bytes.size.toLong() != file.sizeBytes || gcidOf(bytes) != mark) continue
                prepareCandidate(bytes)?.let { publishCandidate(owner, mark, it) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) { context.note(e) }
        }
    }

    /** Pre-cropped quality candidates; their identity has NOT been verified. */
    suspend fun preparedHeads(person: Person, onFound: suspend (HeadShot) -> Unit): Int = withContext(Dispatchers.Default) {
        val owner = context.owner ?: return@withContext 0
        val tools = context.tools ?: return@withContext 0
        val index = context.people.state.value.index ?: return@withContext 0
        fun marks() = index.ownFirst(person).mapNotNull { id -> index.posters[id]?.let(::processedVideoKey) }
            .distinct().mapNotNull { context.processing.get(CANDIDATE_KIND, it)?.values?.singleOrNull() }.distinct().take(12)
        var hashes = marks()
        if (hashes.isEmpty()) {
            context.processing.refresh(owner)
            hashes = marks()
        }
        var shown = 0
        for (hash in hashes) {
            requireOwner(owner)
            try {
                val cacheKey = "portrait-candidate-${accountKey(owner)}-$hash.b64"
                val bytes = candidateCache.withLock {
                    requireOwner(owner)
                    val cached = context.kept.read(cacheKey)?.let { runCatching { Base64.decode(it) }.getOrNull() }
                    if (cached != null && gcidOf(cached) == hash && validArtworkUpload(tools, cached)) return@withLock cached
                    val parent = pictureDirectory(owner, listOf(LIBRARY_FOLDER, COVERS_FOLDER, CANDIDATE_FOLDER, hash.take(2)), false) ?: return@withLock null
                    val file = pictureFile(context.drive().listFiles(parent), "$hash.jpg") ?: return@withLock null
                    if (file.hash.uppercase() != hash || file.sizeBytes !in 2_000L..2_000_000L) return@withLock null
                    val fresh = context.repository().readBytes(file.id).getOrThrow()
                    requireOwner(owner)
                    if (fresh.size.toLong() != file.sizeBytes || gcidOf(fresh) != hash || !validArtworkUpload(tools, fresh)) return@withLock null
                    // Cache is an optimization, not authority. A disk error cannot prevent display.
                    try { context.kept.write(cacheKey, Base64.encode(fresh)) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { }
                    fresh
                } ?: continue
                requireOwner(owner)
                onFound(HeadShot(bytes, 1.0, 0.55))
                shown++
            } catch (e: CancellationException) { throw e } catch (e: Exception) { context.note(e) }
        }
        shown
    }

    private fun stagedKey(owner: String, key: String) = "picture-stage-${accountKey(owner)}-$key.b64"

    private fun requireOwner(owner: String) {
        if (context.owner != owner || context.repository().currentAccount != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
    }

    /** Persist and read back the exact image before any cloud write. */
    private suspend fun stageAndUpload(owner: String, key: String, bytes: ByteArray, uploadNow: Boolean = true) {
        requireOwner(owner)
        require(validArtworkUpload(context.tools ?: throw ImportProblem("没有图片解码工具"), bytes))
        val hash = gcidOf(bytes)
        val encoded = Base64.encode(bytes)
        context.kept.write(stagedKey(owner, key), encoded)
        if (context.kept.read(stagedKey(owner, key)) != encoded) throw ImportProblem("图片暂存核验失败")
        if (!saved.changeForDurably(owner) { it.copy(staged = it.staged + (key to hash)) }) return
        if (uploadNow) uploadStaged(owner, key, hash, bytes)
    }

    private suspend fun registerUploaded(owner: String, key: String, hash: String) {
        requireOwner(owner)
        if (!saved.changeForDurably(owner) {
            val updated = if (key.startsWith("p")) it.copy(heads = it.heads + (key to hash)) else it.copy(posters = it.posters + (key to hash))
            updated.copy(staged = updated.staged - key, unsent = updated.unsent + (key to hash),
                verified = updated.verified + key, later = updated.later - key)
        }) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        context.kept.delete(stagedKey(owner, key))
    }

    private suspend fun uploadStaged(owner: String, key: String, hash: String, bytes: ByteArray) {
        requireOwner(owner)
        // Another device may have uploaded this exact managed key while the phone was offline.
        val existing = existingPicture(owner, key)
        if (existing != null) {
            registerUploaded(owner, key, existing)
        } else {
            val candidate = if (!key.startsWith("p")) prepareCandidate(bytes) else null
            put(pictureFolder(key), "$key.jpg", bytes, hash, owner)
            registerUploaded(owner, key, hash)
            if (candidate != null) publishCandidate(owner, hash, candidate)
        }
        syncPicture(owner, key, saved.value.unsent[key] ?: throw ImportProblem("待同步记录丢失"), verifiedThisRun = true)
    }

    private suspend fun syncPicture(owner: String, key: String, hash: String, verifiedThisRun: Boolean = false) {
        requireOwner(owner)
        pictureState.update { it.copy(stage = "核验云端图片并同步索引") }
        if (!verifiedThisRun && existingPicture(owner, key) != hash) throw ImportProblem("已上传图片缺失或发生变化，暂不写入索引")
        val kind = if (key.startsWith("p")) "head" else "poster"
        context.processing.publish(owner, listOf(ProcessingRecord(kind, key, listOf(hash))))
        if (context.processing.get(kind, key)?.values?.singleOrNull() != hash)
            throw ImportProblem("共享图片记录尚未同步或发生冲突")
        val receipt = saved.value.receipts[key] ?: PictureReceipt(context.editId(), context.now() / 1000).also { fresh ->
            if (!saved.changeForDurably(owner) { it.copy(receipts = it.receipts + (key to fresh)) }) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        }
        val edit = PeopleEdit(receipt.id, receipt.at, EditKind.PICTURE, person = key, video = hash)
        // sendEdit now verifies the immutable JSON receipt in /_片库 itself.
        context.send(edit)
        requireOwner(owner)
        if (!saved.changeForDurably(owner) { it.copy(unsent = it.unsent - key, receipts = it.receipts - key) })
            throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
    }

    private suspend fun resumePictures(owner: String, asked: Boolean): Boolean {
        var changed = false
        fun allowed() = context.owner == owner && context.tools?.onWifi == true && (asked || context.tools?.resting == true)
        suspend fun attempt(block: suspend () -> Unit) {
            try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                context.note(e)
                pictureState.update { it.copy(why = context.reason(e)) }
            }
        }
        for ((key, hash) in saved.value.unsent.entries.take(20)) {
            if (!allowed()) return changed
            attempt { syncPicture(owner, key, hash); changed = true }
        }
        for ((key, hash) in saved.value.staged.entries.take(20)) {
            if (!allowed()) return changed
            attempt {
                val bytes = context.kept.read(stagedKey(owner, key))?.let { runCatching { Base64.decode(it) }.getOrNull() }
                val tools = context.tools ?: return@attempt
                if (bytes == null || !validArtworkUpload(tools, bytes) || gcidOf(bytes) != hash) {
                    saved.changeForDurably(owner) { it.copy(staged = it.staged - key) }
                    context.kept.delete(stagedKey(owner, key))
                } else {
                    uploadStaged(owner, key, hash, bytes)
                    changed = true
                }
            }
        }
        return changed
    }

    /** Exact directory identity; never select the first duplicate or upload into an ambiguous folder. */
    private suspend fun pictureDirectory(owner: String, parts: List<String>, create: Boolean): String? {
        requireOwner(owner)
        val drive = context.drive()
        var parent = ""
        for (name in parts) {
            requireOwner(owner)
            val entries = drive.listFiles(parent).filter { !it.trashed && it.name.equals(name, ignoreCase = true) }
            if (entries.size > 1 || entries.any { !it.isFolder || it.name != name }) throw ImportProblem("图片目录重名或类型冲突：$name")
            parent = entries.singleOrNull()?.id ?: if (!create) return null else {
                val id = PikPakImportCloud(drive, context.gate()).mkdir(parent, name)
                val check = drive.listFiles(parent).filter { !it.trashed && it.name.equals(name, ignoreCase = true) }
                if (check.singleOrNull()?.let { it.id == id && it.isFolder && it.name == name } != true)
                    throw ImportProblem("图片目录创建核验失败：$name")
                id
            }
        }
        requireOwner(owner)
        return parent
    }

    private suspend fun existingPicture(owner: String, key: String): String? {
        val parent = pictureDirectory(owner, listOf(LIBRARY_FOLDER, COVERS_FOLDER, pictureFolder(key)), false) ?: return null
        val name = "$key.jpg"
        val item = pictureFile(context.drive().listFiles(parent), name) ?: return null
        val hash = processedVideoKey(item.hash) ?: throw ImportProblem("云端图片指纹无效")
        val tools = context.tools ?: throw ImportProblem("没有图片解码工具")
        if (item.sizeBytes !in HEAD_BYTES.first.toLong()..HEAD_BYTES.last.toLong()) throw ImportProblem("云端同名图片大小无效")
        requireOwner(owner)
        val bytes = context.repository().readBytes(item.id).getOrThrow()
        requireOwner(owner)
        if (bytes.size.toLong() != item.sizeBytes || gcidOf(bytes) != hash || !validPicture(tools, bytes))
            throw ImportProblem("云端同名图片核验失败，未覆盖")
        return hash
    }

    /** Upload only to a verified directory; verify the returned file ID, name, byte length and GCID. */
    private suspend fun put(folder: String, file: String, bytes: ByteArray, hash: String, owner: String = context.owner ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)) {
        requireOwner(owner)
        val drive = context.drive()
        val gate = context.gate()
        require(validArtworkUpload(context.tools ?: throw ImportProblem("没有图片解码工具"), bytes))
        val there = pictureDirectory(owner, listOf(LIBRARY_FOLDER, COVERS_FOLDER) + folder.split("/"), true) ?: throw ImportProblem("封面目录不可用")
        val existing = pictureFile(drive.listFiles(there), file)
        val id = if (existing != null) {
            requirePictureMatch(existing, hash, bytes.size.toLong())
            existing.id
        } else {
            requireOwner(owner)
            gate.permittingUpload(there, file, bytes.size.toLong(), hash) { context.repository().uploadBytes(there, file, bytes).getOrThrow() }
        }
        requireOwner(owner)
        val checked = pictureFile(drive.listFiles(there), file) ?: throw ImportProblem("上传后图片未找到")
        if (checked.id != id) throw ImportProblem("上传后图片 ID 不一致")
        requirePictureMatch(checked, hash, bytes.size.toLong())
        val actual = context.repository().readBytes(id).getOrThrow()
        requireOwner(owner)
        if (!actual.contentEquals(bytes)) throw ImportProblem("上传后图片内容核验失败")
    }

    private companion object {
        val PERSON_PICTURE_KEY = Regex("p[0-9a-f]{16}")
        const val PICTURE_RETRY = 24L * 3600
        const val TRANSIENT_RETRY = 15L * 60
        const val SAVED_VERSION = 3
        const val TAG = "ViewerWork"
        const val HEAD_VIDEOS = 3
        const val SHOT_POSTERS = 8
        const val SHOT_VIDEOS = 3

        /** 和样脸比时，很像的找到这么多张就不再往下看。 */
        const val ENOUGH_SURE = 10

        /** 认脸的时候先取好几张图。 */
        const val AHEAD = 2
    }
}

internal fun pictureFolder(key: String): String = if (key.startsWith("p")) HEADS_FOLDER else key.take(2)

internal fun pictureFile(files: List<FileStat>, name: String): FileStat? {
    val matches = files.filter { !it.trashed && it.name.equals(name, ignoreCase = true) }
    if (matches.size > 1 || matches.any { it.isFolder || it.name != name })
        throw ImportProblem("图片文件重名或类型冲突：$name")
    return matches.singleOrNull()
}

internal fun requirePictureMatch(file: FileStat, hash: String, size: Long) {
    if (file.hash.uppercase() != hash || file.sizeBytes != size) throw ImportProblem("同名图片内容不同，未覆盖")
}

internal fun missingPosterRows(index: PeopleIndex, view: CatalogView, blocked: (String) -> Boolean): List<Pair<CatalogRow, String>> {
    val reused = reuseIndexedPosters(index, view)
    return view.videos.filter { (row, _) ->
        val key = processedVideoKey(row.hash) ?: return@filter false
        row.id !in index.posters && row.id !in reused && !blocked(key) && !isTall(row.width, row.height)
    }.sortedByDescending { it.first.created }.distinctBy { processedVideoKey(it.first.hash) }
}

internal fun <T> interleavePictures(heads: List<T>, posters: List<T>): List<T> = buildList {
    for (i in 0 until maxOf(heads.size, posters.size)) {
        heads.getOrNull(i)?.let { add(it) }
        posters.getOrNull(i)?.let { add(it) }
    }
}

/** 相同视频指纹可以复用索引中已有海报；没有指纹或已有独立海报的不改。 */
internal fun indexedPostersByHash(index: PeopleIndex, view: CatalogView): Map<String, String> =
    view.videos.mapNotNull { (row, _) ->
        val key = processedVideoKey(row.hash) ?: return@mapNotNull null
        index.posters[row.id]?.takeIf { it.isNotBlank() }?.let { key to it }
    }.groupBy({ it.first }, { it.second }).mapNotNull { (hash, covers) ->
        covers.distinct().singleOrNull()?.let { hash to it }
    }.toMap()

internal fun reuseIndexedPosters(index: PeopleIndex, view: CatalogView): Map<String, String> {
    val byHash = indexedPostersByHash(index, view)
    return view.videos.mapNotNull { (row, _) ->
        if (row.id in index.posters) null
        else processedVideoKey(row.hash)?.let { byHash[it] }?.let { row.id to it }
    }.toMap()
}

const val COVERS_FOLDER = "封面"
const val HEADS_FOLDER = "头像"

/** PikPak 的文件指纹，大写。 */
internal suspend fun gcidOf(bytes: ByteArray): String =
    io.github.nihildigit.pikpak.PikPakHash.fromSource(kotlinx.io.Buffer().apply { write(bytes) }, bytes.size.toLong()).uppercase()

/** 重新获取头像时脸是怎么挑的。 */
enum class ShotCheck {
    /** 和电脑写的样脸比过，只给本人的。 */
    SAMPLE,

    /** 没有样脸，给的是出现在最多片子里的那张脸。 */
    MOST_SEEN,

    /** 分不出谁是本人，都给了，可能有别人。 */
    UNSURE,

    /** 手机上没有认脸模型，都给了，可能有别人。 */
    NO_MODEL,
}

/** 换上手机刚做好、电脑还没写进索引的海报和大头照。索引里已经有的不换；自己挑的（[chosen]）总是换。 */
internal fun PeopleIndex.decorated(made: Map<String, String>, heads: Map<String, String>, chosen: Map<String, String> = emptyMap()): PeopleIndex {
    if (made.isEmpty() && heads.isEmpty() && chosen.isEmpty()) return this
    val shown = people.map { person ->
        val head = chosen[person.id] ?: heads[person.id].takeIf { person.avatarHash.isBlank() }
        if (head == null) person else person.changed(avatarHash = head)
    }
    return changed(people = shown, posters = made + posters)
}
