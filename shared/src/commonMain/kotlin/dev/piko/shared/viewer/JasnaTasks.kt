package dev.piko.shared.viewer

import dev.piko.shared.data.PikoDriveRepository
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.createFolder
import io.github.nihildigit.pikpak.listFiles
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

private const val RECORDS = "处理记录"
private const val JASNA = "Jasna"
private const val REQUESTS = "请求"
private const val CONTROLS = "控制"
private val CONTROL_TOKEN = Regex("[a-f0-9]{16}")
private val BATCH_ID = Regex("[a-f0-9]{32}")
private val ACK = Regex("[0-9]{13}-[a-f0-9]{6}")
private val CONTROL_NAME = Regex("c1-[a-f0-9]{32}-[a-f0-9]{32}-[a-f0-9]{16}-[0-9]{13}-[a-f0-9]{6}-[pr]")
private const val MAX_BYTES = 1024L * 1024
private const val MAX_BATCHES = 30
private val SNAPSHOT = Regex("jasna-([a-f0-9]{32})-([a-f0-9]{32})-([0-9]{13})-([a-f0-9]{16})\\.json")
private val ID = Regex("[A-Za-z0-9_-]{1,64}")
private val HASH = Regex("[A-Fa-f0-9]{40}")
private val STAGES = setOf("download", "render", "upload", "reconcile", "done")
private val STATES = setOf("active", "queued", "waiting", "paused", "disk_wait", "deferred", "done")

data class JasnaRow(val id: String, val gcid: String, val size: Long, val stage: String, val state: String, val done: Long?, val total: Long?)
data class JasnaControl(val approval: String, val enabled: Boolean, val paused: Boolean, val ack: String)
data class JasnaSnapshot(val worker: String, val batch: String, val updatedAt: Long, val rows: List<JasnaRow>,
                         val control: JasnaControl? = null, val request: String? = null, val requestState: String? = null,
                         val account: String? = null)
data class JasnaTaskList(val snapshots: List<JasnaSnapshot>, val omitted: Int = 0, val unreadable: Int = 0)

private fun JsonElement?.stringValue(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.longValue(): Long? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal fun parseJasnaSnapshot(name: String, text: String): JasnaSnapshot? {
    val match = SNAPSHOT.matchEntire(name) ?: return null
    val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
    val (worker, batch, stamp) = match.destructured
    val updated = stamp.toLongOrNull() ?: return null
    if (root["version"].longValue() != 1L || root["worker"].stringValue() != worker ||
        root["batch"].stringValue() != batch || root["updated_at"].longValue() != updated) return null
    val rows = root["rows"] as? JsonArray ?: return null
    if (rows.size > 2000) return null
    val parsed = rows.map { element ->
        val row = element as? JsonObject ?: return null
        val id = row["id"].stringValue()?.takeIf(ID::matches) ?: return null
        val gcid = row["gcid"].stringValue()?.takeIf(HASH::matches) ?: return null
        val size = row["size"].longValue()?.takeIf { it > 0 } ?: return null
        val stage = row["stage"].stringValue()?.takeIf { it in STAGES } ?: return null
        val state = row["state"].stringValue()?.takeIf { it in STATES } ?: return null
        if ((stage == "done") != (state == "done")) return null
        val done = row["done"].longValue()
        val total = row["total"].longValue()
        val bytes = done != null && total != null && done >= 0 && total > 0 && done <= total
        JasnaRow(id, gcid.uppercase(), size, stage, state, done.takeIf { bytes }, total.takeIf { bytes })
    }
    val control = (root["control"] as? JsonObject)?.let { value ->
        val approval = value["approval"].stringValue()?.takeIf(CONTROL_TOKEN::matches)
        val enabled = (value["enabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val paused = (value["paused"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val ack = value["ack"].stringValue()?.takeIf { it.isEmpty() || ACK.matches(it) }
        if (approval != null && enabled != null && paused != null && ack != null) JasnaControl(approval, enabled, paused, ack) else null
    }
    val request = root["request"].stringValue()?.takeIf(ID::matches)
    val requestState = root["request_state"].stringValue()?.takeIf { request != null && it in setOf("accepted", "review_pending") }
    return JasnaSnapshot(worker, batch, updated, parsed, control, request, requestState)
}

/** Group by worker and batch only: groupValues[0] contains the whole file name. */
internal fun <T> latestJasnaSnapshots(files: List<T>, nameOf: (T) -> String): List<T> =
    files.filter { SNAPSHOT.matches(nameOf(it)) }
        .groupBy { SNAPSHOT.matchEntire(nameOf(it))!!.groupValues.let { groups -> groups[1] to groups[2] } }
        .values.map { copies -> copies.maxBy { nameOf(it) } }
        .sortedByDescending { SNAPSHOT.matchEntire(nameOf(it))!!.groupValues[3] }

private suspend fun PikPakClient.jasnaFolder(): String? {
    val library = listFiles("").singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER } ?: return null
    val records = listFiles(library.id).singleOrNull { it.isFolder && !it.trashed && it.name == RECORDS } ?: return null
    return listFiles(records.id).singleOrNull { it.isFolder && !it.trashed && it.name == JASNA }?.id
}

suspend fun loadJasnaTasks(client: PikPakClient, repository: PikoDriveRepository): JasnaTaskList {
    val folder = client.jasnaFolder() ?: return JasnaTaskList(emptyList())
    val latest = latestJasnaSnapshots(client.listFiles(folder)
        .filter { !it.isFolder && !it.trashed && it.sizeBytes in 1..MAX_BYTES }) { it.name }
    var failures = 0
    val snapshots = latest.take(MAX_BATCHES).mapNotNull { file ->
        try {
            val bytes = repository.readBytes(file.id).getOrThrow()
            if (bytes.size.toLong() != file.sizeBytes || bytes.size.toLong() > MAX_BYTES) { failures++; return@mapNotNull null }
            parseJasnaSnapshot(file.name, bytes.decodeToString())?.copy(account = client.account)
                ?: run { failures++; null }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failures++; null }
    }
    return JasnaTaskList(snapshots, (latest.size - MAX_BATCHES).coerceAtLeast(0), failures)
}

internal fun jasnaRequestName(personId: String, requestId: String): String {
    require(ID.matches(personId) && ID.matches(requestId))
    val json = buildJsonObject { put("v", 1); put("i", requestId); put("p", personId) }
    val encoded = "j1-" + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.toString().encodeToByteArray())
    require(encoded.length <= 200)
    return encoded
}

/** The only allowed remote mutation is this exact empty request folder. */
suspend fun PikPakClient.sendJasnaRequest(gate: ViewOnlyGate, personId: String, requestId: String, checkAccount: () -> Unit) {
    val name = jasnaRequestName(personId, requestId)
    val folder = jasnaFolder() ?: throw ViewOnlyException("电脑尚未启用任务同步")
    val requests = listFiles(folder).singleOrNull { it.isFolder && !it.trashed && it.name == REQUESTS }
        ?: throw ViewOnlyException("电脑尚未创建请求目录")
    checkAccount()
    val present = listFiles(requests.id).filter { !it.trashed && it.name == name }
    if (present.isNotEmpty()) {
        require(present.all { it.isFolder })
        return
    }
    checkAccount()
    gate.permittingNewFolder(requests.id, name) { createFolder(requests.id, name) }
}

internal fun jasnaControlName(snapshot: JasnaSnapshot, paused: Boolean, now: Long, nonce: String): String {
    val control = requireNotNull(snapshot.control)
    require(control.enabled && BATCH_ID.matches(snapshot.worker) && BATCH_ID.matches(snapshot.batch))
    require(CONTROL_TOKEN.matches(control.approval) && now - snapshot.updatedAt in -300_000L..600_000L)
    val order = "$now-$nonce"
    require(ACK.matches(order) && order > control.ack)
    return "c1-${snapshot.worker}-${snapshot.batch}-${control.approval}-$order-${if (paused) "p" else "r"}"
        .also { require(CONTROL_NAME.matches(it)) }
}

/** Scope every write to the exact control folder and requested name. */
suspend fun PikPakClient.sendJasnaControl(gate: ViewOnlyGate, snapshot: JasnaSnapshot, name: String, checkAccount: () -> Unit) {
    val control = requireNotNull(snapshot.control)
    require(CONTROL_NAME.matches(name) && name.startsWith("c1-${snapshot.worker}-${snapshot.batch}-${control.approval}-"))
    val folder = jasnaFolder() ?: throw ViewOnlyException("电脑尚未启用任务同步")
    val controls = listFiles(folder).singleOrNull { it.isFolder && !it.trashed && it.name == CONTROLS }
        ?: throw ViewOnlyException("电脑尚未启用远程控制")
    checkAccount()
    val present = listFiles(controls.id).filter { !it.trashed && it.name == name }
    if (present.isNotEmpty()) {
        require(present.all { it.isFolder })
        return
    }
    checkAccount()
    gate.permittingNewFolder(controls.id, name) { createFolder(controls.id, name) }
}
