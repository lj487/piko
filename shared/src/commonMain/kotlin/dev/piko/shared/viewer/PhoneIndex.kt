package dev.piko.shared.viewer

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.viewer.imports.sha1
import io.github.nihildigit.pikpak.listFiles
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
 * 完成片库扫描后，按用户选的自动模式或手动操作写入 /_片库/people-<时间>-phone.json。
 * 格式和电脑写的一样。内容与已发布的手机索引相同就继续使用那一份。
 * 还没交给电脑的手动改动不写进去：它们在手机上照样生效，撤回也不会被写死；电脑记的改动（edits、ops）原样带上。
 * 电脑写了比手机新的，就以电脑的为准：电脑重新整理时照样读得到手机的改动、头像和网盘里的变化。
 * 手机写过的旧文件移到 /_待删除/片库，只动自己写的。
 */

internal const val PHONE_INDEX_SUFFIX = "-phone.json"
internal val PHONE_INDEX_NAME = Regex("people-[0-9]{8}-[0-9]{6}-phone\\.json")
internal const val PHONE_INDEX_MAX = 8L * 1024 * 1024
private const val OLD_PHONE_INDEX = "/$PENDING_DELETE_FOLDER/$LIBRARY_FOLDER"

/** 手机写过的：最后一次什么时候、哪些文件、写的内容的指纹。 */
@Serializable
internal data class PhonePublished(val at: Long = 0, val ids: List<String> = emptyList(), val digest: String = "")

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
internal fun indexDigest(index: PeopleIndex): String {
    val text = buildString {
        for (person in index.people.sortedBy { it.id }) {
            append(person.id).append('|').append(person.name).append('|').append(person.avatarHash).append('|').append(person.videoIds.joinToString(","))
            if (person.sourceIds.isNotEmpty()) append('|').append(person.sourceIds.sorted().joinToString(","))
            append('\n')
        }
        for ((video, poster) in index.posters.entries.sortedBy { it.key }) append(video).append('=').append(poster).append('\n')
        append(index.recent.joinToString(","))
        for ((id, file) in index.files.entries.sortedBy { it.key }) {
            append('\n').append(id).append('|').append(file.name).append('|').append(file.size).append('|').append(file.hash)
        }
        append('\n').append(index.subtitled.orEmpty().sorted().joinToString(","))
    }
    return sha1(text.encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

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
                }
            }
        }
    }.toString()
}

/** 把手机整理好的人物索引写回网盘（见文件头）。 */
internal class PhoneIndexWriter(private val context: WorkContext) {
    private val saved = KeptState(context.kept, PhonePublished.serializer(), PhonePublished(), "phone-index")
    private val turn = Mutex()

    suspend fun open(account: String) = saved.open(account)

    suspend fun write(owner: String, plain: PeopleIndex?, grown: PeopleIndex, base: String?, force: Boolean) = turn.withLock {
        val drive = context.drive().takeIf { it.account == owner } ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val now = context.now()
        val ours = base?.let(::isPhoneIndex) == true
        val last = saved.value
        val digest = indexDigest(grown)
        if (ours && plain != null && digest == indexDigest(plain)) return@withLock
        if (!force && plain != null && digest == indexDigest(plain)) return@withLock
        val cloud = PikPakImportCloud(drive, context.gate())
        val library = ImportFolders(cloud).ensure("/$LIBRARY_FOLDER")
        if (last.digest == digest && drive.listFiles(library).any { !it.trashed && it.id in last.ids }) return@withLock
        val stamp = stampOf(maxOf(now, last.at + 1_000, (plain?.updated?.let { stampMillis(it) } ?: 0L) + 1_000))
        val name = "people-$stamp$PHONE_INDEX_SUFFIX"
        val bytes = phoneIndexText(grown, base.orEmpty(), stamp).encodeToByteArray()
        if (bytes.size > PHONE_INDEX_MAX) throw dev.piko.shared.viewer.imports.ImportProblem("人物索引过大，无法写入网盘")
        val hash = gcidOf(bytes)
        val repository = context.repository()
        if (repository.currentAccount != owner) throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
        val id = context.gate().permittingIndex(library, name, bytes.size.toLong(), hash) { repository.uploadBytes(library, name, bytes).getOrThrow() }
        saved.change { it.copy(at = now, ids = (last.ids + id).distinct(), digest = digest) }
        PikoLog.i(TAG, "Phone index written: ${grown.people.size} people, ${bytes.size} bytes")
        tidy(drive, library, last.ids - id)
    }

    /** 手机写过的这些移到 /_待删除/片库；只动还在 /_片库 里、名字对得上的。 */
    private suspend fun tidy(drive: io.github.nihildigit.pikpak.PikPakClient, library: String, ids: List<String>) {
        if (ids.isEmpty()) return
        val mine = drive.listFiles(library).filter { !it.trashed && it.id in ids && PHONE_INDEX_NAME.matches(it.name) }.map { it.id }
        if (mine.isNotEmpty()) {
            val cloud = PikPakImportCloud(drive, context.gate())
            cloud.move(mine, ImportFolders(cloud).ensure(OLD_PHONE_INDEX))
        }
        val dropped = ids.toSet()
        saved.change { it.copy(ids = it.ids - dropped) }
    }

    private companion object {
        const val TAG = "ViewerWork"
    }
}
