package dev.piko.shared.viewer

import io.github.nihildigit.pikpak.PikPakClient
import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.listFiles
import kotlinx.serialization.json.*
import dev.piko.shared.viewer.imports.ImportProblem

/** The cloud queue is immutable. Never acknowledge it by deleting a command.
 * A complete projection and its unedited baseline travel together in each V1 snapshot. */
internal const val CLOUD_COMMANDS = "cloudEditCommands"
internal const val CLOUD_BASE = "cloudEditBasePeople"
internal const val CLOUD_LEGACY = "cloudLegacyEdits"
internal val cloudKinds = setOf(EditKind.NAME, EditKind.JOIN, EditKind.PUT, EditKind.TAKE, EditKind.HIDE, EditKind.UNDO, EditKind.LOOK)

internal fun cloudRoot(raw: String?): JsonObject = raw?.let {
    Json.parseToJsonElement(it.trimStart('\uFEFF')) as? JsonObject ?: throw ImportProblem("云端人物索引格式错误")
} ?: JsonObject(emptyMap())

private fun JsonElement?.word(): String = (this as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun JsonObject.rows(key: String): JsonArray = (this[key] as? JsonArray) ?: JsonArray(emptyList())

internal fun cloudCommands(raw: String?): List<PeopleEdit> {
    val root = cloudRoot(raw)
    if (CLOUD_COMMANDS !in root) return emptyList()
    val parsed = parseEdits(root[CLOUD_COMMANDS].toString()) ?: throw ImportProblem("云端人物操作日志损坏")
    if (parsed.size != root.rows(CLOUD_COMMANDS).size || parsed.any { it.kind !in cloudKinds })
        throw ImportProblem("云端人物操作日志含未知指令")
    return parsed
}

internal fun uneditedPeople(base: PhoneIndexBase): PeopleIndex? {
    val root = cloudRoot(base.raw)
    if (CLOUD_COMMANDS !in root) return base.index
    val people = root[CLOUD_BASE] as? JsonArray ?: throw ImportProblem("人物修改基线缺失，禁止覆盖")
    return parsePeopleIndex(JsonObject(root + ("people" to people)).toString())
        ?: throw ImportProblem("人物修改基线损坏")
}

internal suspend fun PikPakClient.cloudPeopleCommands(library: String?, repository: PikoDriveRepository, verifiedIds: Set<String> = emptySet()): List<PeopleEdit> {
    if (library == null) return emptyList()
    val root = listFiles(library).filter { !it.trashed }
    val folders = root.filter { it.name == CHANGES_FOLDER }
    if (folders.size > 1 || folders.any { !it.isFolder }) throw ImportProblem("网盘改动目录重名或类型冲突")
    val legacy = folders.singleOrNull()?.let { listFiles(it.id).filter { row -> !row.trashed } }.orEmpty()
    val foldersOps = legacy.filter { it.isFolder }.mapNotNull { parseCloudEditFolder(it.name) }.filter { it.kind in cloudKinds }
    // A retry or migration may have the same command in both locations. Read every copy
    // and let combinedCloudCommands reject differing payloads for the same ID.
    val filesOps = (root + legacy).filter { !it.isFolder && !it.isPendingUpload && CLOUD_EDIT_FILE.matches(it.name) }.map { row ->
        if (row.sizeBytes !in 1..CLOUD_EDIT_MAX)
            throw ImportProblem("人物改动文件重名或大小异常")
        check(repository.currentAccount == account)
        val bytes = repository.readBytes(row.id).getOrThrow()
        check(repository.currentAccount == account)
        if (bytes.size.toLong() != row.sizeBytes || (row.hash.isNotBlank() && !gcidOf(bytes).equals(row.hash, true)))
            throw ImportProblem("人物改动文件内容核验失败")
        val op = parseCloudEditText(bytes.decodeToString()) ?: throw ImportProblem("人物改动文件无法读取")
        if (op.id != CLOUD_EDIT_FILE.matchEntire(row.name)?.groupValues?.get(1))
            throw ImportProblem("人物改动文件编号异常")
        op
    }
    val commands = foldersOps + filesOps.filter { it.kind in cloudKinds }
    val looks = commands.filter { it.kind == EditKind.LOOK && it.id !in verifiedIds }
    if (looks.isNotEmpty()) {
        val cover = root.filter { it.name == COVERS_FOLDER }.singleOrNull()?.takeIf { it.isFolder }
            ?: throw ImportProblem("头像目录不存在或重名")
        val head = listFiles(cover.id).filter { !it.trashed && it.name == HEADS_FOLDER }.singleOrNull()?.takeIf { it.isFolder }
            ?: throw ImportProblem("头像目录不存在或重名")
        val images = listFiles(head.id).filter { !it.trashed }
        for (op in looks) {
            if (!Regex("p[0-9a-f]{16}").matches(op.person) || processedVideoKey(op.video) != op.video)
                throw ImportProblem("头像修改参数无效")
            val names = setOf("${op.person}-${op.video.take(8).lowercase()}.jpg", "${op.person}.jpg")
            val matches = images.filter { it.name in names && !it.isFolder && !it.isPendingUpload && it.hash.equals(op.video, true) }
            val image = matches.singleOrNull() ?: throw ImportProblem("头像修改图片不存在或重名")
            if (image.sizeBytes !in 2_000L..2_000_000L) throw ImportProblem("头像图片大小异常")
            check(repository.currentAccount == account)
            val bytes = repository.readBytes(image.id).getOrThrow()
            check(repository.currentAccount == account)
            if (bytes.size.toLong() != image.sizeBytes || gcidOf(bytes) != op.video || !jpegSignature(bytes))
                throw ImportProblem("头像图片核验失败")
        }
    }
    return commands
}

/** Conflict policy: deterministic order by time and ID; duplicate IDs with different payloads
 * are rejected, not silently overwritten. Legacy Hub acknowledgements are not replayed. */
internal fun combinedCloudCommands(base: PhoneIndexBase, waiting: List<PeopleEdit>): List<PeopleEdit> {
    val root = cloudRoot(base.raw)
    val legacy = if (CLOUD_LEGACY in root) root.rows(CLOUD_LEGACY) else root.rows("edits")
    val legacyIds = legacy.mapNotNull { (it as? JsonObject)?.get("i")?.word() }.toSet()
    val old = cloudCommands(base.raw)
    val out = linkedMapOf<String, PeopleEdit>()
    for (op in old + waiting.filter { it.id !in legacyIds }) {
        val existing = out[op.id]
        if (existing != null && editJson(existing) != editJson(op)) throw ImportProblem("人物操作编号冲突：${op.id}")
        if (existing == null) out[op.id] = op
    }
    return out.values.sortedWith(compareBy<PeopleEdit> { it.at }.thenBy { it.id })
}

private data class Replay(val people: List<Person>, val receipts: List<JsonObject>)
private fun replayPeople(index: PeopleIndex, commands: List<PeopleEdit>): Replay {
    val rows = index.people.associateByTo(linkedMapOf()) { it.id }
    val redirects = mutableMapOf<String, String>()
    val undone = mutableSetOf<String>()
    val undoOk = mutableSetOf<String>()
    val earlier = mutableSetOf<String>()
    for (op in commands) {
        if (op.kind == EditKind.UNDO) {
            if (op.undo in earlier && undone.add(op.undo)) undoOk.add(op.id)
        } else earlier.add(op.id)
    }
    fun root(id: String): String {
        var current = id
        val seen = mutableSetOf<String>()
        while (current in redirects && seen.add(current)) current = redirects.getValue(current)
        return current
    }
    fun merge(from: String, to: String) {
        val source = rows.getValue(from)
        val target = rows.getValue(to)
        rows[to] = target.changed(avatarHash = target.avatarHash.ifBlank { source.avatarHash },
            videoIds = (target.videoIds + source.videoIds).distinct(), kinds = target.kinds + source.kinds,
            latest = maxOf(target.latest, source.latest), also = (target.also + source.name + source.also).distinct(),
            sourceIds = target.sourceIds + source.sourceIds)
        rows.remove(from)
        redirects[from] = to
    }
    fun take(id: String, video: String): Boolean {
        val p = rows[id] ?: return false
        if (video !in p.videoIds) return false
        val left = p.videoIds - video
        // Keep an empty row internally: subsequent operations may restore its videos.
        rows[id] = p.changed(videoIds = left)
        return true
    }
    val knownVideos = index.files.keys + index.people.flatMap { it.videoIds } + index.recent
    val receipts = commands.map { op ->
        val from = root(op.person)
        val into = root(op.into)
        val who = rows[from]
        val a = who?.name ?: op.person
        var dest = rows[into]?.name ?: op.name
        val state = if (op.kind == EditKind.UNDO) {
            if (op.id in undoOk) "done" else "failed"
        } else if (op.id in undone) "undone" else {
            val applied = when (op.kind) {
                EditKind.NAME -> {
                    val name = cleanPersonName(op.name)
                    if (who == null || name == null) false else {
                        val same = rows.values.firstOrNull { it.id != from && it.name == name }
                        if (same != null) merge(from, same.id)
                        else rows[from] = who.changed(name = name, also = (who.also + who.name).filter { it != name }.distinct())
                        dest = name
                        true
                    }
                }
                EditKind.JOIN -> if (who == null || rows[into] == null || from == into) false else { merge(from, into); true }
                EditKind.HIDE -> if (who == null) false else { rows.remove(from); true }
                EditKind.LOOK -> if (who == null || processedVideoKey(op.video) != op.video) false else {
                    rows[from] = who.changed(avatarHash = op.video)
                    dest = who.name
                    true
                }
                EditKind.TAKE -> take(from, op.video)
                EditKind.PUT -> {
                    val name = cleanPersonName(op.name)
                    val target = if (op.into.isNotEmpty()) rows[into] else rows.values.firstOrNull { it.name == name }
                    if (op.video !in knownVideos || (op.person.isNotEmpty() && (who == null || op.video !in who.videoIds)) ||
                        (target == null && (op.into.isNotEmpty() || name == null))) false
                    else {
                        val id = target?.id ?: personIdOf("cloud-edit:" + op.id)
                        val p = target ?: Person(id, name!!, kinds = setOf(PersonKind.PERSON))
                        if (from != id && op.person.isNotEmpty()) take(from, op.video)
                        rows[id] = p.changed(videoIds = (p.videoIds + op.video).distinct(),
                            latest = maxOf(p.latest, index.files[op.video]?.created.orEmpty()))
                        dest = p.name
                        true
                    }
                }
                else -> false
            }
            if (applied) "ok" else "failed"
        }
        buildJsonObject {
            put("i", op.id); put("t", op.at); put("o", op.kind.wire)
            put("a", a); put("b", dest); put("v", op.video); put("s", state)
            put("d", op.source.ifBlank { "legacy" })
            put("undoable", op.kind != EditKind.UNDO)
            if (op.kind == EditKind.UNDO) put("u", op.undo)
        }
    }
    return Replay(rows.values.filter { it.videoIds.isNotEmpty() }, receipts)
}

/** Build the materialized snapshot with replay metadata, preserving unrelated V1 fields. */
internal fun projectCloudPeople(base: PhoneIndexBase, unedited: PeopleIndex, waiting: List<PeopleEdit>): JsonObject {
    val root = cloudRoot(base.raw)
    val commands = combinedCloudCommands(base, waiting)
    val legacy = if (CLOUD_LEGACY in root) root.rows(CLOUD_LEGACY) else root.rows("edits")
    val replay = replayPeople(unedited, commands)
    val baseline = cloudRoot(phoneIndexText(unedited, base.raw.orEmpty(), "19700102-000000"))
    val projected = cloudRoot(phoneIndexText(unedited.changed(people = replay.people), base.raw.orEmpty(), "19700102-000000"))
    val legacyRows = legacy.mapNotNull { it as? JsonObject }.map { JsonObject(it + ("undoable" to JsonPrimitive(false))) }
    val history = (legacyRows + replay.receipts).distinctBy { it["i"].word() }
        .sortedWith(compareByDescending<JsonObject> { it["t"].word().toLongOrNull() ?: 0L }.thenByDescending { it["i"].word() })
    val supported = ((root["ops"] as? JsonArray).orEmpty().map { it.word() } + cloudKinds.map { it.wire }).distinct().sorted()
    return JsonObject(projected + mapOf(
        CLOUD_BASE to baseline.getValue("people"),
        CLOUD_COMMANDS to (Json.parseToJsonElement(editsText(commands)) as JsonArray),
        CLOUD_LEGACY to legacy,
        "edits" to JsonArray(history),
        "ops" to JsonArray(supported.map { JsonPrimitive(it) })
    ))
}

internal fun cloudProjectionChanged(base: PhoneIndexBase, projected: JsonObject): Boolean {
    val old = cloudRoot(base.raw)
    val ignore = setOf("updated", "by", "publication")
    return old.filterKeys { it !in ignore } != projected.filterKeys { it !in ignore }
}

/** Pure edit sync does not need a directory scan or external metadata service. */
internal fun cloudEditDraft(id: Long, owner: String, base: PhoneIndexBase, projected: JsonObject): PhoneIndexDraft {
    val index = parsePeopleIndex(projected.toString()) ?: throw ImportProblem("修改后的人物索引无效")
    val bytes = projected.toString().encodeToByteArray().size
    if (bytes.toLong() > PHONE_INDEX_MAX) throw ImportProblem("人物索引及操作日志超过 8 MiB，未发布")
    return PhoneIndexDraft(PhoneIndexPreview(id, index.people.size, index.files.size,
        index.people.flatMap { it.videoIds }.distinct().size, index.subtitled.orEmpty().size, index.posters.size,
        bytes, base.name, !cloudProjectionChanged(base, projected)), owner, base, "cloud-edits", projected.toString())
}
