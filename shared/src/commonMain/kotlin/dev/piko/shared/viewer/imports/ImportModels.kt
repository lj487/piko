package dev.piko.shared.viewer.imports

import kotlinx.serialization.Serializable

const val IMPORT_ROOT = "/_导入中"
const val IMPORT_TRASH = "/_待删除/导入"
const val OLD_ROOT = "$IMPORT_TRASH/旧版本"
const val PERSON_ROOT = "/按人物"
const val JAV_ROOT = "/日本番号"
const val STUDIO_ROOT = "/欧美片商"
const val OTHER_DIR = "/其他/新下载"
const val SUB_DIR = "字幕"
const val NO_CENSOR = "无码"

/** 网盘里的一项。时长、宽高 PikPak 有时还没算出来，没有为 0。 */
@Serializable
data class CloudItem(
    val id: String,
    val name: String,
    val isFolder: Boolean = false,
    val size: Long = 0,
    val hash: String = "",
    val duration: Double = 0.0,
    val width: Int = 0,
    val height: Int = 0,
)

class AddedTask(val taskId: String, val fileId: String, val name: String)

/** 一个文件现在在哪个文件夹。 */
class Located(val parent: String, val item: CloudItem)

class TaskState(val phase: String, val progress: Int, val message: String, val fileId: String, val name: String)

/** 整理要用到的网盘操作。[move]、[rename]、[mkdir]、[add] 各自只放行那一个请求，见 ViewOnlyGate。 */
interface ImportCloud {
    suspend fun list(folderId: String): List<CloudItem>
    suspend fun mkdir(parentId: String, name: String): String
    suspend fun move(ids: List<String>, folderId: String)

    /** 移动，发出去就回来，不等到。没发成的返回原因，不一定真没成。 */
    suspend fun send(ids: List<String>, folderId: String): Exception? {
        move(ids, folderId)
        return null
    }

    /** 这些文件现在各在哪；找不到、在回收站的不在里面。不会按编号查的为 null，用的地方改成列文件夹。 */
    suspend fun locate(ids: Collection<String>): Map<String, Located>? = null

    /** 等这些文件到各自的文件夹，返回到了的；[doubtful] 是没发成的。 */
    suspend fun arrived(where: Map<String, String>, doubtful: Set<String>): Set<String> = where.keys
    suspend fun rename(id: String, name: String)
    suspend fun add(magnet: String, folderId: String): AddedTask
    suspend fun stop(taskId: String)
    suspend fun tasks(ids: List<String>): Map<String, TaskState>
}

/** 一步操作。先记下再做：中途断了，下次从没做完的那一步接着做。 */
@Serializable
data class Step(
    /** 移动的是哪些；改名时只有一个。 */
    val ids: List<String>,
    /** 移到哪个文件夹；改名为空。 */
    val to: String = "",
    /** 改成什么名字；移动为空。 */
    val name: String = "",
)

@Serializable
data class PlacedItem(val name: String, val dest: String)

@Serializable
data class ReplacedItem(val old: List<String>, val new: String)

@Serializable
data class SkippedItem(val name: String, val size: Long, val where: String = "")

/** 整理的结果。 */
@Serializable
class ImportReport(
    val placed: MutableList<PlacedItem> = mutableListOf(),
    val replaced: MutableList<ReplacedItem> = mutableListOf(),
    /** 库里已有一样的，没放。 */
    val dups: MutableList<SkippedItem> = mutableListOf(),
    /** 你选了留旧的。 */
    val kept: MutableList<SkippedItem> = mutableListOf(),
    /** 附带的短片、太小的。 */
    val extras: MutableList<SkippedItem> = mutableListOf(),
    val confirm: MutableList<String> = mutableListOf(),
    val created: MutableList<String> = mutableListOf(),
    var junk: Int = 0,
    var junkBytes: Long = 0,
)

/** 分不出留哪个，要问。 */
@Serializable
data class Question(val videoId: String, val video: CloudItem, val code: String, val existing: List<ExistingItem>)

@Serializable
data class ExistingItem(val path: String, val item: CloudItem)

@Serializable
enum class Answer { NEW, OLD, BOTH }

@Serializable
enum class JobState { DOWNLOADING, ORGANIZING, ASKING, DONE, FAILED, STOPPED }

/** 一次导入。存在应用私有目录，按账号分开。 */
@Serializable
class ImportJob(
    val id: String,
    val magnet: String,
    val created: Long,
    var name: String = "",
    var taskId: String = "",
    var fileId: String = "",
    var state: JobState = JobState.DOWNLOADING,
    var progress: Int = 0,
    /** 给人看的：失败原因、PikPak 的提示。 */
    var message: String = "",
    var errors: Int = 0,
    var nextTry: Long = 0,
    val pending: MutableList<Step> = mutableListOf(),
    val report: ImportReport = ImportReport(),
    /** 已经决定不放进库的文件。 */
    val seen: MutableList<String> = mutableListOf(),
    /** 番号 → 一共几集。 */
    val totals: MutableMap<String, Int> = mutableMapOf(),
    /** 一共要放几个视频。只有一个时，没写明是谁的字幕就是它的；放到一半重来时不能重新数。 */
    var mains: Int = 0,
    /** 已经定下的番号和集数：放走几个以后再看剩下的，会看错是第几集。 */
    val infos: MutableMap<String, CodeInfo> = mutableMapOf(),
    var finishing: Boolean = false,
    var question: Question? = null,
    val answers: MutableMap<String, Answer> = mutableMapOf(),
    /** 换下来的旧视频。 */
    val gone: MutableList<String> = mutableListOf(),
    var stopRequested: Boolean = false,
)

/** 分不出留哪个：等人选。 */
class AskUser(val question: Question) : Exception("ask")

/** 找不到、放不了这类说得清的原因。 */
class ImportProblem(message: String) : Exception(message)

/** 整理只许往这些地方放。 */
fun importMayPutInto(path: String): Boolean {
    val parts = path.removeSuffix("/$SUB_DIR").trim('/').split('/')
    val plain = parts.none { it.isBlank() || it == "." || it == ".." }
    val root = "/" + parts[0]
    return plain && when {
        path == IMPORT_TRASH || path.startsWith("$IMPORT_TRASH/") -> parts.size >= 2
        path == OTHER_DIR || path == "$OTHER_DIR/$SUB_DIR" -> true
        root == PERSON_ROOT || root == JAV_ROOT || root == STUDIO_ROOT -> parts.size == 2
        else -> false
    }
}
