package dev.piko.shared.viewer

import dev.piko.shared.log.PikoLog
import dev.piko.shared.viewer.imports.ImportFolders
import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.viewer.imports.sha1
import dev.piko.shared.viewer.plugins.ViewerTuning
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
 * 电脑一天多没写新的人物索引、手机这边又补了东西（新视频、移走的视频、手机做的头像海报）时，
 * 把手机现在看到的写成 /_片库/people-<时间>-phone.json，格式和电脑写的一样，打开时谁新读谁。最多六小时写一次。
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

/** 这次该不该写：离上次手机写够六小时；网盘上最新的是手机自己写的，或者电脑的已经一天多没更新。 */
internal fun shouldWritePhoneIndex(now: Long, baseAt: Long, lastAt: Long, ours: Boolean): Boolean {
    // 几小时一次、电脑的多旧才写，设置文件能改（plugins/ViewerConfig.kt）
    val config = ViewerTuning.config
    return now - lastAt >= config.phoneIndexEveryHours * HOUR_MS && (ours || now - baseAt >= config.phoneIndexStaleHours * HOUR_MS)
}

private const val HOUR_MS = 3600L * 1000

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

    /** [plain] 是读到的那份（电脑或手机写的），[grown] 是加上手机补的，[base] 是读到的原文。 */
    suspend fun maybe(plain: PeopleIndex, grown: PeopleIndex, base: String?) = turn.withLock {
        if (base == null || plain.fromFolders) return@withLock
        val now = context.now()
        val ours = isPhoneIndex(base)
        val baseAt = stampMillis(plain.updated) ?: return@withLock
        val last = saved.value
        // 电脑写了比手机新的：以电脑的为准，手机写的收走
        if (!ours && last.ids.isNotEmpty() && baseAt > last.at) {
            tidy(last.ids)
            return@withLock
        }
        val digest = indexDigest(grown)
        if (digest == indexDigest(plain) || digest == last.digest) return@withLock
        if (!shouldWritePhoneIndex(now, baseAt, last.at, ours)) return@withLock
        val library = context.shelf.folder() ?: return@withLock
        val stamp = stampOf(now)
        val name = "people-$stamp$PHONE_INDEX_SUFFIX"
        val bytes = phoneIndexText(grown, base, stamp).encodeToByteArray()
        if (bytes.size > PHONE_INDEX_MAX) return@withLock
        val hash = gcidOf(bytes)
        val id = context.gate().permittingIndex(library, name, bytes.size.toLong(), hash) { context.repository().uploadBytes(library, name, bytes).getOrThrow() }
        saved.change { it.copy(at = now, ids = listOf(id), digest = digest) }
        PikoLog.i(TAG, "Phone index written: ${grown.people.size} people, ${bytes.size} bytes")
        tidy(last.ids)
    }

    /** 手机写过的这些移到 /_待删除/片库；只动还在 /_片库 里、名字对得上的。 */
    private suspend fun tidy(ids: List<String>) {
        if (ids.isEmpty()) return
        val drive = context.drive()
        val library = context.shelf.folder() ?: return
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
