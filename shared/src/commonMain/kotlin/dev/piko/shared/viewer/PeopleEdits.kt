package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.createFolder
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.random.Random

/** 放手动改动的文件夹，在 [LIBRARY_FOLDER] 里，由电脑建。 */
const val CHANGES_FOLDER = "改动"

enum class EditKind(val wire: String) {
    /** 改名；新名字已经有人叫，就是并到那个人。 */
    NAME("name"),

    /** 一个人并到另一个人。 */
    JOIN("join"),

    /** 视频归到一个人；说了从谁那里来，就从那里拿掉。 */
    PUT("put"),

    /** 视频从一个人那里拿掉。 */
    TAKE("take"),

    /** 人物墙上不列这个人，视频不动；以后新来的也不列，撤回就回来。 */
    HIDE("hide"),

    /** 撤回一条。 */
    UNDO("undo"),

    /** 手机做好了一张海报或大头照：[PeopleEdit.person] 是视频指纹或人物 id，[PeopleEdit.video] 是图的指纹。不进改动记录。 */
    PICTURE("pic"),

    /** 用户自己挑的大头照：[PeopleEdit.person] 是人物 id，[PeopleEdit.video] 是图的指纹。电脑核对以后换上，以后也不再换。不进改动记录。 */
    LOOK("look"),

    /** 电脑自己归的：文件名开头是 [PeopleEdit.from] 的归到 [PeopleEdit.to]。手机只能撤回，不会发。 */
    SAME("same"),

    /** 手机认脸认出来的：[PeopleEdit.video] 里有 [PeopleEdit.person]。电脑记下来写进索引，不进改动记录。 */
    FACE("face"),

    /** 查重里说 [PeopleEdit.video] 和 [PeopleEdit.other] 不是重复。电脑记下来以后不列，不进改动记录。 */
    APART("apart"),
    ;

    companion object {
        fun of(wire: String): EditKind? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 手动改人物的一条改动。只改索引里显示的，不动网盘里的视频和文件夹。
 *
 * 写成 [CHANGES_FOLDER] 里一个空文件夹的名字（[folderName]），电脑每分钟读一次。格式和电脑上的 `pikpak_hub/edits.py` 一致。
 */
data class PeopleEdit(
    val id: String,
    /** 秒。 */
    val at: Long,
    val kind: EditKind,
    /** 人物的 id：改谁、并掉谁、从谁那里拿。 */
    val person: String = "",
    /** 人物的 id：并到谁、归到谁。 */
    val into: String = "",
    /** 新名字，或归到的新人物。 */
    val name: String = "",
    val video: String = "",
    /** 另一个视频。 */
    val other: String = "",
    /** 撤回哪一条。 */
    val undo: String = "",
    /** 改的时候两边的名字，只给改动记录看，不发出去。 */
    val from: String = "",
    val to: String = "",
    /** Origin of the cloud operation; empty for legacy commands. */
    val source: String = "",
)

/** 手机上刚新建、电脑还没读到的人，编号是临时的，不能拿去再改。 */
val Person.isDraft: Boolean get() = id.startsWith(DRAFT)

private const val DRAFT = "new-"

/** 不改人物怎么显示的。 */
private val QUIET = setOf(EditKind.PICTURE, EditKind.LOOK, EditKind.FACE, EditKind.APART, EditKind.SAME)

private val UNPADDED = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
private const val MAX_NAME = 60
private const val MAX_FOLDER_NAME = 243
private val FOLDER_NAME = Regex("e1-[A-Za-z0-9_-]{8,240}")

/** 编号：时间加随机，同一条改动重发还是这一个。 */
fun newEditId(nowMillis: Long, random: Random = Random): String =
    nowMillis.toString(36) + buildString { repeat(8) { append("0123456789abcdefghijklmnopqrstuvwxyz"[random.nextInt(36)]) } }

/** 名字两头去空白、中间的空白并成一个；空的、太长的、有控制字符的为 null。 */
fun cleanPersonName(name: String): String? = name.trim().replace(Regex("\\s+"), " ")
    .takeIf { it.isNotEmpty() && it.length <= MAX_NAME && it.none { c -> c.code < 32 || c.code == 127 } }

internal fun editJson(edit: PeopleEdit): JsonObject = buildJsonObject {
    put("i", edit.id)
    put("t", edit.at)
    put("o", edit.kind.wire)
    if (edit.person.isNotEmpty()) put("p", edit.person)
    if (edit.into.isNotEmpty()) put("q", edit.into)
    if (edit.name.isNotEmpty()) put("n", edit.name)
    if (edit.video.isNotEmpty()) put("v", edit.video)
    if (edit.other.isNotEmpty()) put("w", edit.other)
    if (edit.undo.isNotEmpty()) put("u", edit.undo)
    if (edit.source.isNotEmpty()) put("d", edit.source)
}

/** 写成文件夹名；名字太长放不下为 null。 */
fun folderName(edit: PeopleEdit): String? =
    ("e1-" + UNPADDED.encode(editJson(edit).toString().encodeToByteArray())).takeIf { it.length <= MAX_FOLDER_NAME && isEditFolderName(it) }

fun isEditFolderName(name: String): Boolean = FOLDER_NAME.matches(name)

internal val CLOUD_EDIT_FILE = Regex("edit-([0-9a-z]{6,20})\\.json")
internal const val CLOUD_EDIT_MAX = 64L * 1024

internal fun parseCloudEditText(raw: String): PeopleEdit? = runCatching {
    val item = Json.parseToJsonElement(raw) as? JsonObject ?: return null
    val edit = editOf(item) ?: return null
    if (!Regex("[0-9a-z]{6,20}").matches(edit.id) || edit.at <= 0) return null
    if (edit.kind == EditKind.UNDO && edit.undo.isEmpty()) edit.copy(undo = edit.other, other = "") else edit
}.getOrNull()

internal fun parseCloudEditFolder(name: String): PeopleEdit? {
    if (!isEditFolderName(name)) return null
    return runCatching { parseCloudEditText(UNPADDED.decode(name.removePrefix("e1-")).decodeToString()) }.getOrNull()
}

private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

private fun editOf(item: JsonObject): PeopleEdit? {
    val kind = EditKind.of(item["o"].text()) ?: return null
    val id = item["i"].text().ifEmpty { return null }
    val at = (item["t"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
    return PeopleEdit(
        id, at, kind,
        person = item["p"].text(), into = item["q"].text(), name = item["n"].text(), video = item["v"].text(),
        other = item["w"].text(), undo = item["u"].text(), from = item["a"].text(), to = item["b"].text(), source = item["d"].text(),
    )
}

/** 索引里记着的一条：电脑已经读到。[from]、[to] 是当时的名字。 */
class DoneEdit(val id: String, val at: Long, val kind: EditKind, val from: String, val to: String, val video: String, val state: State, val source: String = "", val reversible: Boolean = true, val undoTarget: String = "") {
    enum class State { OK, FAILED, UNDONE }

    val canUndo: Boolean get() = reversible && kind != EditKind.UNDO && state == State.OK
}

/** 索引里的 `edits`。没有这一项为 null：电脑上的程序还不会读改动。 */
internal fun doneEdits(element: JsonElement?): List<DoneEdit>? = (element as? JsonArray)?.mapNotNull { each ->
    val item = each as? JsonObject ?: return@mapNotNull null
    val kind = EditKind.of(item["o"].text()) ?: return@mapNotNull null
    val state = when (item["s"].text()) {
        "ok", "done" -> DoneEdit.State.OK
        "undone" -> DoneEdit.State.UNDONE
        else -> DoneEdit.State.FAILED
    }
    val at = (item["t"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
    DoneEdit(item["i"].text(), at, kind, item["a"].text(), item["b"].text(), item["v"].text(), state, item["d"].text(), (item["undoable"] as? JsonPrimitive)?.content != "false", item["u"].text())
}

/** 电脑还没读到的改动，先照着显示。撤回的要等电脑。索引里已经有的不再算。 */
fun PeopleIndex.with(pending: List<PeopleEdit>): PeopleIndex {
    val known = edits.orEmpty().mapTo(mutableSetOf()) { it.id }
    val fresh = pending.filter { it.id !in known && it.kind != EditKind.UNDO && it.kind !in QUIET }.sortedBy { it.at }
    if (fresh.isEmpty() || fromFolders) return this
    val shown = fresh.fold(people) { list, edit -> list.with(edit) }
    return changed(people = shown)
}

private fun List<Person>.with(edit: PeopleEdit): List<Person> {
    val who = firstOrNull { it.id == edit.person }
    return when (edit.kind) {
        EditKind.NAME -> {
            val same = firstOrNull { it.name == edit.name && it.id != edit.person }
            when {
                who == null -> this
                same != null -> joined(who, same)
                else -> map { if (it === who) it.changed(name = edit.name) else it }
            }
        }
        EditKind.JOIN -> {
            val into = firstOrNull { it.id == edit.into }
            if (who == null || into == null || who === into) this else joined(who, into)
        }
        EditKind.PUT -> {
            val target = firstOrNull { it.id == edit.into } ?: firstOrNull { edit.into.isEmpty() && it.name == edit.name }
            val put = when {
                target != null -> map { if (it === target) it.changed(videoIds = (it.videoIds + edit.video).distinct()) else it }
                edit.into.isEmpty() && edit.name.isNotEmpty() ->
                    this + Person(DRAFT + edit.id, edit.name, videoIds = listOf(edit.video), kinds = setOf(PersonKind.PERSON))
                else -> return this
            }
            if (target != null && target.id == edit.person) put else put.without(edit.video, edit.person)
        }
        EditKind.TAKE -> without(edit.video, edit.person)
        EditKind.HIDE -> filter { it.id != edit.person }
        EditKind.UNDO, EditKind.PICTURE, EditKind.LOOK, EditKind.FACE, EditKind.APART, EditKind.SAME -> this
    }
}

private fun List<Person>.joined(who: Person, into: Person): List<Person> = mapNotNull {
    when {
        it === who -> null
    it === into -> it.changed(videoIds = (it.videoIds + who.videoIds).distinct(), kinds = it.kinds + who.kinds, latest = maxOf(it.latest, who.latest),
        also = (it.also + who.name + who.also).distinct(), sourceIds = it.sourceIds + who.sourceIds)
        else -> it
    }
}

private fun List<Person>.without(video: String, person: String): List<Person> = mapNotNull {
    if (it.id == person && video in it.videoIds) it.changed(videoIds = it.videoIds - video).takeIf { left -> left.videoIds.isNotEmpty() } else it
}

/**
 * 在 [CHANGES_FOLDER] 里建一个空文件夹，名字就是改动。文件夹不在、有重名都拒绝，什么也不建。
 * 闸门只在这一刻放行“在这个文件夹里建这个名字的文件夹”。
 */
suspend fun PikPakClient.sendEdit(gate: ViewOnlyGate, edit: PeopleEdit, repository: PikoDriveRepository? = null) {
    val outgoing = edit.copy(source = edit.source.ifEmpty { peopleIndexSource() })
    val name = folderName(outgoing)
    if (name == null && (outgoing.kind !in cloudKinds || repository == null)) throw ViewOnlyException("没有改：名字太长")
    suspend fun ensure(parent: String, wanted: String): String {
        val found = listFiles(parent).filter { !it.trashed && it.name == wanted }
        if (found.isEmpty()) {
            gate.permittingNewFolder(parent, wanted) {
                try { createFolder(parent, wanted) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (listFiles(parent).none { !it.trashed && it.isFolder && it.name == wanted }) throw e
                }
            }
        }
        return listFiles(parent).singleOrNull { !it.trashed && it.isFolder && it.name == wanted }?.id
            ?: throw ViewOnlyException("网盘改动目录重名或类型冲突")
    }
    val library = ensure("", LIBRARY_FOLDER)
    val changes = ensure(library, CHANGES_FOLDER)
    if (name == null) {
        val repo = checkNotNull(repository)
        check(repo.currentAccount == account)
        val fileName = "edit-${outgoing.id}.json"
        val bytes = editJson(outgoing).toString().encodeToByteArray()
        val hash = gcidOf(bytes)
        suspend fun verify(): Boolean {
            val found = listFiles(changes).filter { !it.trashed && it.name == fileName }
            if (found.isEmpty()) return false
            val row = found.singleOrNull()?.takeUnless { it.isFolder }
                ?: throw ViewOnlyException("人物改动文件重名")
            check(repo.currentAccount == account)
            if (row.sizeBytes != bytes.size.toLong() || !repo.readBytes(row.id).getOrThrow().contentEquals(bytes))
                throw ViewOnlyException("人物改动编号冲突")
            return true
        }
        if (verify()) return
        try {
            gate.permittingEditCommand(changes, fileName, bytes.size.toLong(), hash) {
                repo.uploadBytes(changes, fileName, bytes).getOrThrow()
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (!verify()) throw e }
        if (!verify()) throw ViewOnlyException("人物改动上传后核验失败")
        return
    }
    if (listFiles(changes).any { !it.trashed && it.isFolder && it.name == name }) return
    gate.permittingFolder(changes, name) {
        try { createFolder(changes, name) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (listFiles(changes).none { !it.trashed && it.isFolder && it.name == name }) throw e
        }
    }
}

/** 发出去、电脑还没读到的改动。存在应用私有目录，按账号分开。 */
class PeopleEdits(
    private val store: PikoCacheStore,
    private val now: () -> Long,
    private val send: suspend (PeopleEdit) -> Unit,
) {
    private val waiting = MutableStateFlow<List<PeopleEdit>>(emptyList())
    private val turn = Mutex()
    private var account = ""

    val pending: StateFlow<List<PeopleEdit>> = waiting.asStateFlow()

    suspend fun open(account: String) = turn.withLock {
        if (account == this.account) return@withLock
        val loaded = store.read(key(account))?.let(::parseEdits).orEmpty()
        this.account = account
        waiting.value = loaded
    }

    /** 先发，发成了才算；发不出去就抛出来，什么也没改。 */
    suspend fun add(edit: PeopleEdit) = turn.withLock {
        send(edit)
        waiting.value = waiting.value + edit
        save()
    }

    /** 索引里已经有的、太老的不再等。 */
    suspend fun settle(done: List<DoneEdit>) = turn.withLock {
        val ids = done.mapTo(mutableSetOf()) { it.id }
        val left = waiting.value.filter { it.id !in ids && now() / 1000 - it.at < KEEP_SECONDS }
        if (left.size == waiting.value.size) return@withLock
        waiting.value = left
        save()
    }

    private suspend fun save() {
        if (account.isEmpty()) return
        try {
            store.write(key(account), editsText(waiting.value))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 存不下只是重开应用以后先看不到这条，电脑照样会读
        }
    }

    companion object {
        private const val KEEP_SECONDS = 14L * 24 * 3600
        internal fun key(account: String) = "edits-${accountKey(account)}.json"
    }
}

internal fun editsText(edits: List<PeopleEdit>): String = buildJsonArray {
    edits.forEach { edit -> add(JsonObject(editJson(edit) + mapOf("a" to JsonPrimitive(edit.from), "b" to JsonPrimitive(edit.to)))) }
}.toString()

internal fun parseEdits(text: String): List<PeopleEdit>? =
    (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::editOf) }
