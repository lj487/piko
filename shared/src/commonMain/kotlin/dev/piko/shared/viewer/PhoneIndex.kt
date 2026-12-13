package dev.piko.shared.viewer

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.viewer.imports.sha1
import io.github.nihildigit.pikpak.listFiles
import io.github.nihildigit.pikpak.batchTrash
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/*
 * 手机写的人物索引（用户 2026-12-03：电脑长期不开时手机也要能用，整理好的写回网盘，下次读它）。
 *
 * 完成片库扫描后生成草稿；手动模式须确认，自动模式显式开启后才上传到 /_片库/people-<时间>-phone.json。
 * 格式和电脑写的一样。内容与已发布的手机索引相同就继续使用那一份。
 * 还没交给电脑的手动改动不写进去：它们在手机上照样生效，撤回也不会被写死；电脑记的改动（edits、ops）原样带上。
 * 电脑写了比手机新的，就以电脑的为准：电脑重新整理时照样读得到手机的改动、头像和网盘里的变化。
 * 每次发布新版本文件，旧索引保留；上传前检查云端版本，上传后读回核验。
 */

internal const val PHONE_INDEX_SUFFIX = "-phone.json"
internal val PHONE_INDEX_NAME = Regex("people-[0-9]{8}-[0-9]{6}-phone\\.json")
internal const val PHONE_INDEX_MAX = 8L * 1024 * 1024

/** 手机写过的：最后一次什么时候、哪些文件、写的内容的指纹。 */
@Serializable
internal data class PhonePublished(val at: Long = 0, val ids: List<String> = emptyList(), val digest: String = "",
    val receipts: Map<String, IndexReceipt> = emptyMap())

@Serializable
internal data class IndexReceipt(val name: String, val size: Long, val hash: String, val retiredAt: Long = 0)

/** 索引原文是不是手机写的。 */
internal fun isPhoneIndex(text: String): Boolean =
    ((runCatching { Json.parseToJsonElement(text.trimStart('﻿')) }.getOrNull() as? JsonObject)?.get("by") as? JsonPrimitive)?.content == "phone"

/** 索引里的时间 `20261203-120000` 是本地时间，换成毫秒；不认得为 null。 */
internal fun stampMillis(stamp: String, zone: TimeZone = TimeZone.currentSystemDefault()): Long? {
    if (!Regex("[0-9]{8}-[0-9]{6}").matches(stamp)) return null
    return runCatching {
        LocalDateTime(
            stamp.substring(0, 4).toInt(), stamp.substring(4, 6).toInt(), stamp.substring(6, 8).toInt(),
            stamp.substring(9, 11).toInt(), stamp.substring(11, 13).toInt(), stamp.substring(13, 15).toInt(),
        ).toInstant(zone).toEpochMilliseconds()
    }.getOrNull()
}

/** 毫秒换成索引里的时间写法。 */
internal fun stampOf(millis: Long, zone: TimeZone = TimeZone.currentSystemDefault()): String {
    val t = Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone)
    fun two(n: Int) = n.toString().padStart(2, '0')
    return "${t.year}${two(t.month.ordinal + 1)}${two(t.day)}-${two(t.hour)}${two(t.minute)}${two(t.second)}"
}

/** 人物、视频、头像、海报、最近这些看得见的内容的指纹：一样就不用再写。 */
internal fun indexDigest(index: PeopleIndex): String =
    textDigest(phoneIndexText(index, "", "19700102-000000"))

internal fun textDigest(text: String): String =
    sha1(text.encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/** The actual indexed videos/subtitles and their paths, not unrelated cache revisions. */
internal fun indexCatalogDigest(view: CatalogView): String = textDigest(buildString {
    for ((row, path) in (view.videos + view.subtitles).sortedBy { it.first.id }) {
        append(kotlinx.serialization.json.buildJsonArray {
            listOf(row.id, row.parent, path, row.name, row.size.toString(), row.hash, row.created, row.height.toString()).forEach { add(it) }
        }.toString()).append('\n')
    }
})

/** 写成和电脑一样的格式；[base] 里电脑写的别的项（改动记录、会读哪些改动、以后加的）原样带上。 */
internal fun phoneIndexText(index: PeopleIndex, base: String, stamp: String): String {
    val root = runCatching { Json.parseToJsonElement(base.trimStart('﻿')) }.getOrNull() as? JsonObject ?: JsonObject(emptyMap())
    val ours = setOf("version", "updated", "by", "people", "posters", "recent", "subtitled", "files")
    return buildJsonObject {
        put("version", 1)
        put("updated", stamp)
        put("by", "phone")
        for ((key, value) in root) if (key !in ours) put(key, value)
        putJsonArray("people") {
            for (person in index.people) addJsonObject {
                put("id", person.id)
                put("name", person.name)
                put("avatar", person.avatarHash)
                putJsonArray("kinds") { (person.kinds - PersonKind.OTHER).map { it.wire }.sorted().forEach { add(it) } }
                put("latest", person.latest)
                putJsonArray("videos") { person.videoIds.forEach { add(it) } }
                if (person.also.isNotEmpty()) putJsonArray("also") { person.also.forEach { add(it) } }
                person.automaticNameSource?.let { put("automaticNameSource", it) }
                if (person.sourceIds.isNotEmpty()) putJsonArray("sourceIds") { person.sourceIds.sorted().forEach { add(it) } }
            }
        }
        putJsonObject("posters") { index.posters.entries.sortedBy { it.key }.forEach { (video, poster) -> put(video, poster) } }
        putJsonArray("recent") { index.recent.forEach { add(it) } }
        index.subtitled?.let { subtitled -> putJsonArray("subtitled") { subtitled.sorted().forEach { add(it) } } }
        putJsonObject("files") {
            index.files.entries.sortedBy { it.key }.forEach { (id, file) ->
                putJsonArray(id) {
                    add(file.name)
                    add(file.size)
                    add(file.created)
                    add(file.hash)
                    if (file.chineseExternal || file.height > 0) {
                        add(file.chineseExternal)
                        add(file.height)
                    }
                }
            }
        }
    }.toString()
}

/** Read the latest cloud generation by identity, even if a previous desktop index exists. */
internal data class PhoneIndexBase(val folder: String?, val file: String?, val name: String?, val raw: String?) {
    val index: PeopleIndex? get() = raw?.let(::parsePeopleIndex)
    val signature: String get() = textDigest(listOf(folder, file, name, raw?.let(::textDigest)).joinToString("\n"))
}

data class PhoneIndexPreview(
    val id: Long,
    val people: Int,
    val videos: Int,
    val assigned: Int,
    val subtitles: Int,
    val posters: Int,
    val bytes: Int,
    val baseName: String?,
    val unchanged: Boolean,
    val conflicts: List<PersonConflict> = emptyList(),
)

internal data class PhoneIndexDraft(
    val preview: PhoneIndexPreview,
    val owner: String,
    val base: PhoneIndexBase,
    val catalogDigest: String,
    val text: String,
    val pendingCommands: List<PeopleEdit> = emptyList(),
)

internal fun makePhoneIndexDraft(id: Long, owner: String, base: PhoneIndexBase, index: PeopleIndex, catalogDigest: String,
    reviewed: Set<String> = conflictReviews(base.raw)): PhoneIndexDraft {
    if (index.files.isEmpty() || (index.people.isEmpty() && CLOUD_COMMANDS !in cloudRoot(base.raw))) throw dev.piko.shared.viewer.imports.ImportProblem("没有可发布的完整人物索引，请核对片库范围和分类结果")
    val conflicts = personConflicts(index, base.index)
    val keptReviews = reviewed.intersect(conflicts.map { it.id }.toSet())
    val pending = conflicts.filterNot { it.id in keptReviews }
    val root = Json.parseToJsonElement(phoneIndexText(index, base.raw.orEmpty(), "19700102-000000")) as JsonObject
    val text = JsonObject(root + (CONFLICT_REVIEWS to kotlinx.serialization.json.JsonArray(keptReviews.sorted().map { JsonPrimitive(it) }))).toString()
    val bytes = text.encodeToByteArray().size
    if (bytes.toLong() > PHONE_INDEX_MAX) throw dev.piko.shared.viewer.imports.ImportProblem("人物索引超过 8 MiB，无法上传")
    val unchanged = base.index?.let { indexDigest(it) == indexDigest(index) } == true &&
        keptReviews == conflictReviews(base.raw)
    val assigned = index.people.flatMap { it.videoIds }.distinct().count { it in index.files }
    return PhoneIndexDraft(PhoneIndexPreview(id, index.people.size, index.files.size, assigned,
        index.subtitled.orEmpty().size, index.posters.size, bytes, base.name, unchanged, pending),
        owner, base, catalogDigest, text)
}

internal fun requireCurrentIndexDraft(draft: PhoneIndexDraft, owner: String, base: PhoneIndexBase, catalogDigest: String) {
    if (draft.owner != owner || draft.base.signature != base.signature || draft.catalogDigest != catalogDigest)
        throw dev.piko.shared.viewer.imports.ImportProblem("生成后网盘目录或云端索引已变化，请重新生成预览")
    if (draft.preview.conflicts.isNotEmpty()) throw dev.piko.shared.viewer.imports.ImportProblem("仍有同名人物冲突未审核，禁止上传")
}

/** Upload only the confirmed immutable draft; never remove a previous cloud index. */
internal class PhoneIndexWriter(private val context: WorkContext) {
    private val turn = Mutex()
    private val saved = KeptState(context.kept, PhonePublished.serializer(), PhonePublished(), "phone-index")

    suspend fun open(account: String) = saved.open(account)

    suspend fun readBase(owner: String): PhoneIndexBase {
        val drive = context.drive().takeIf { it.account == owner } ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val root = drive.listFiles("").filter { !it.trashed && it.name == LIBRARY_FOLDER }
        if (root.size > 1 || root.any { !it.isFolder }) throw dev.piko.shared.viewer.imports.ImportProblem("片库目录重名或类型冲突")
        val library = root.singleOrNull()?.id ?: return PhoneIndexBase(null, null, null, null)
        val files = drive.listFiles(library)
        val newest = selectPeopleGeneration(files) ?: return PhoneIndexBase(library, null, null, null)
        if (newest.sizeBytes !in 1..PHONE_INDEX_MAX)
            throw dev.piko.shared.viewer.imports.ImportProblem("最新云端索引重名或大小异常，禁止覆盖")
        val repository = context.repository()
        if (repository.currentAccount != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val raw = repository.readBytes(newest.id).getOrThrow().decodeToString()
        if (context.owner != owner || repository.currentAccount != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        if (parsePeopleIndex(raw) == null) throw dev.piko.shared.viewer.imports.ImportProblem("最新云端索引无法读取或版本过高，禁止覆盖")
        return PhoneIndexBase(library, newest.id, newest.name, raw)
    }

    suspend fun publish(owner: String, draft: PhoneIndexDraft, catalogDigest: String, manual: Boolean = false): String = turn.withLock {
        context.requireClientPublisher(owner)
        val base = readBase(owner)
        if (draft.base.signature != base.signature) throw CloudIndexConflict("云端索引已变化，请重新合并")
        requireCurrentIndexDraft(draft, owner, base, catalogDigest)
        if (draft.preview.unchanged) return@withLock "内容未变化，沿用云端索引"
        val drive = context.drive().takeIf { it.account == owner } ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val library = base.folder ?: throw dev.piko.shared.viewer.imports.ImportProblem("请先准备唯一的网盘 /$LIBRARY_FOLDER 目录")
        val lock = CloudPeoplePublicationLock(drive, context.gate(), context.repository(), library, context.now) { context.owner == owner && context.repository().currentAccount == owner }
        try {
        lock.acquire()
        // Recheck after winning the upload-only publication election.
        val checked = readBase(owner)
        if (checked.folder != library || checked.file != base.file || checked.name != base.name || checked.raw != base.raw)
            throw CloudIndexConflict("云端索引已更新，请重新生成")
        val last = saved.value
        val prior = base.name?.removePrefix("people-")?.removeSuffix(PHONE_INDEX_SUFFIX)?.removeSuffix(".json")?.let { stampMillis(it) } ?: 0L
        var millis = maxOf(context.now(), last.at + 1_000, prior + 1_000, (base.index?.updated?.let { stampMillis(it) } ?: 0L) + 1_000)
        // Jasna accepts second-resolution names only. Spread simultaneous writers over seconds.
        millis += kotlin.random.Random.nextLong(0L, 8L) * 1_000L
        val names = drive.listFiles(library).filter { !it.trashed }.mapTo(HashSet()) { it.name }
        var stamp = stampOf(millis)
        while ("people-$stamp$PHONE_INDEX_SUFFIX" in names) {
            millis += 1_000
            stamp = stampOf(millis)
        }
        val name = "people-$stamp$PHONE_INDEX_SUFFIX"
        val prepared = parsePeopleIndex(draft.text) ?: throw dev.piko.shared.viewer.imports.ImportProblem("预览文件无法读取")
        val root = Json.parseToJsonElement(draft.text) as JsonObject
        val publication = peoplePublication(base.raw, root, peopleIndexSource(), context.now(), if (manual) "manual" else "hourly", base.name)
        val bytes = JsonObject(root + ("updated" to JsonPrimitive(stamp)) + ("publication" to publication)).toString().encodeToByteArray()
        if (bytes.size.toLong() > PHONE_INDEX_MAX) throw dev.piko.shared.viewer.imports.ImportProblem("人物索引过大，无法上传")
        val repository = context.repository()
        if (context.owner != owner || repository.currentAccount != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val finalBase = readBase(owner)
        if (finalBase.signature != checked.signature) throw CloudIndexConflict("云端索引刚刚更新，请重新生成")
        lock.assertHeld()
        context.requireClientPublisher(owner)
        // Review commands become durable only after the user confirms the draft.
        for (command in draft.pendingCommands) drive.sendEdit(context.gate(), command, repository)
        if (readBase(owner).signature != checked.signature) throw CloudIndexConflict("云端索引已更新，请重新合并")
        lock.assertHeld()
        val hash = gcidOf(bytes)
        val id = try {
            context.gate().permittingIndex(library, name, bytes.size.toLong(), hash) { repository.uploadBytes(library, name, bytes).getOrThrow() }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            if (readBase(owner).signature != checked.signature) throw CloudIndexConflict("其他端已发布，重新合并")
            throw e
        }
        if (context.owner != owner || repository.currentAccount != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val listed = drive.listFiles(library).filter { !it.trashed && it.name == name }
        if (listed.none { it.id == id && !it.isFolder }) throw CloudIndexConflict("上传后索引尚不可见，重新合并")
        val actual = repository.readBytes(id).getOrThrow()
        if (!actual.contentEquals(bytes)) throw dev.piko.shared.viewer.imports.ImportProblem("上传后内容核验失败，旧索引已保留，请重新扫描")
        saved.changeForDurably(owner) { state ->
            val receipts = state.receipts.mapValues { (_, receipt) ->
                if (receipt.retiredAt == 0L) receipt.copy(retiredAt = context.now()) else receipt
            } + (id to IndexReceipt(name, bytes.size.toLong(), hash))
            state.copy(at = millis, ids = receipts.keys.toList(), digest = indexDigest(prepared), receipts = receipts)
        }
        lock.assertHeld()
        if (readBase(owner).file != id) throw CloudIndexConflict("其他端已经发布，重新合并云端指令")
        PikoLog.i("ViewerWork", "Phone index uploaded and verified: ${draft.preview.people} people, ${bytes.size} bytes")
        name
        } finally { lock.release() }
    }

    /** Retain an owned, verified generation for 168 hours after a verified successor.
     * Unknown legacy receipts are never guessed or deleted. No index rewrite is needed for cleanup. */
    suspend fun cleanup(owner: String) = turn.withLock {
        if (saved.value.receipts.isEmpty()) return@withLock
        val base = readBase(owner)
        val folder = base.folder ?: return@withLock
        val current = base.file ?: return@withLock
        val drive = context.drive().takeIf { it.account == owner } ?: return@withLock
        val rows = drive.listFiles(folder).filter { !it.trashed && !it.isFolder }.associateBy { it.id }
        if (selectPeopleGeneration(rows.values.toList())?.id != current) return@withLock
        val now = context.now()
        fun matches(id: String, receipt: IndexReceipt): Boolean {
            val row = rows[id] ?: return false
            return row.name == receipt.name && peopleGeneration(row.name) != null &&
                row.sizeBytes == receipt.size && row.hash.equals(receipt.hash, ignoreCase = true)
        }
        val receipts = saved.value.receipts.filter { (id, receipt) -> matches(id, receipt) }.mapValues { (id, receipt) ->
            when {
                id == current -> receipt.copy(retiredAt = 0)
                receipt.retiredAt == 0L -> receipt.copy(retiredAt = now)
                else -> receipt
            }
        }
        if (receipts != saved.value.receipts && !saved.changeForDurably(owner) { it.copy(receipts = receipts, ids = receipts.keys.toList()) })
            return@withLock
        val expired = receipts.filter { (id, receipt) ->
            id != current && receipt.retiredAt > 0 && now - receipt.retiredAt >= 7L * 24 * 60 * 60 * 1000
        }
        if (expired.isEmpty()) return@withLock
        val latest = readBase(owner)
        if (latest.signature != base.signature || context.owner != owner) return@withLock
        val fresh = drive.listFiles(folder).filter { !it.trashed && !it.isFolder }.associateBy { it.id }
        if (selectPeopleGeneration(fresh.values.toList())?.id != current) return@withLock
        val ids = expired.filter { (id, receipt) ->
            fresh[id]?.let { it.name == receipt.name && it.sizeBytes == receipt.size && it.hash.equals(receipt.hash, true) } == true
        }.keys
        if (ids.isEmpty()) return@withLock
        context.gate().permittingIndexTrash(ids) { drive.batchTrash(ids.toList()) }
        val remaining = drive.listFiles(folder).filter { !it.trashed }.mapTo(HashSet()) { it.id }
        saved.changeForDurably(owner) { state ->
            val kept = state.receipts.filterKeys { it !in ids || it in remaining }
            state.copy(receipts = kept, ids = kept.keys.toList())
        }
    }

    private companion object {
        val INDEX_NAME = Regex("people-[0-9]{8}-[0-9]{6}(-phone)?\\.json")
    }
}
