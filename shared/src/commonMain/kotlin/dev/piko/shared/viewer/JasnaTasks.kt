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
private const val MAX_BYTES = 1024L * 1024
private const val MAX_BATCHES = 30
private val SNAPSHOT = Regex("jasna-([a-f0-9]{32})-([a-f0-9]{32})-([0-9]{13})-([a-f0-9]{16})\\.json")
private val ID = Regex("[A-Za-z0-9_-]{1,64}")
private val HASH = Regex("[A-Fa-f0-9]{40}")
private val STAGES = setOf("download", "render", "upload", "reconcile", "done")
private val STATES = setOf("active", "queued", "waiting", "paused", "disk_wait", "deferred", "done")

data class JasnaRow(val id: String, val gcid: String, val size: Long, val stage: String, val state: String, val done: Long?, val total: Long?)
data class JasnaSnapshot(val worker: String, val batch: String, val updatedAt: Long, val rows: List<JasnaRow>)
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
    return JasnaSnapshot(worker, batch, updated, parsed)
}

private suspend fun PikPakClient.jasnaFolder(): String? {
    val library = listFiles("").singleOrNull { it.isFolder && !it.trashed && it.name == LIBRARY_FOLDER } ?: return null
    val records = listFiles(library.id).singleOrNull { it.isFolder && !it.trashed && it.name == RECORDS } ?: return null
    return listFiles(records.id).singleOrNull { it.isFolder && !it.trashed && it.name == JASNA }?.id
}

suspend fun loadJasnaTasks(client: PikPakClient, repository: PikoDriveRepository): JasnaTaskList {
    val folder = client.jasnaFolder() ?: return JasnaTaskList(emptyList())
    val latest = client.listFiles(folder)
        .filter { !it.isFolder && !it.trashed && it.sizeBytes in 1..MAX_BYTES && SNAPSHOT.matches(it.name) }
        .groupBy { SNAPSHOT.matchEntire(it.name)!!.groupValues.take(3) }
        .values.map { copies -> copies.maxBy { it.name } }.sortedByDescending { SNAPSHOT.matchEntire(it.name)!!.groupValues[3] }
    var failures = 0
    val snapshots = latest.take(MAX_BATCHES).mapNotNull { file ->
        try {
            parseJasnaSnapshot(file.name, repository.readBytes(file.id).getOrThrow().decodeToString())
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
