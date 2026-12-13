package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.viewer.imports.CodeInfo
import dev.piko.shared.viewer.imports.ImportCloud
import dev.piko.shared.viewer.imports.ImportProblem
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.JAV_ROOT
import dev.piko.shared.viewer.imports.PikPakImportCloud
import dev.piko.shared.viewer.imports.RuleData
import dev.piko.shared.viewer.imports.stemOf
import io.github.nihildigit.pikpak.FILE_USAGE_FETCH
import io.github.nihildigit.pikpak.PikPakClient
import io.github.nihildigit.pikpak.getFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 手机自己做的几样活（导入、查重、认脸、海报）共用的：网盘、目录、规则、怎么报错。 */
internal class WorkContext(
    val kept: PikoCacheStore,
    val scope: CoroutineScope,
    private val client: () -> PikPakClient?,
    val repository: () -> PikoDriveRepository,
    val people: PeopleStore,
    val now: () -> Long,
    val web: ViewerWeb,
    val tools: PictureTools?,
    val catalog: DriveCatalog,
    val onProblem: (LoadProblem) -> Unit,
) {
    val shelf = LibraryShelf(::drive, repository, now)
    val processing = ProcessingSync(this)

    /** 登录着的账号。 */
    val owner: String? get() = client()?.account

    fun gate(): ViewOnlyGate = ViewerMode.gate ?: throw ViewOnlyException()
    fun drive(): PikPakClient = client() ?: throw LoadFailure(LoadProblem.NOT_SIGNED_IN)
    fun importCloud(account: String? = null): ImportCloud? =
        client()?.takeIf { account == null || it.account == account }?.let { PikPakImportCloud(it, gate()) }
    fun reason(e: Exception): String = (e as? CloudIndexConflict)?.message ?: (e as? ImportProblem)?.message ?: (e as? ViewOnlyException)?.errorDescription ?: problemOf(e).label

    /** 说给人听，也记一笔。 */
    fun note(e: Exception) = onProblem(problemOf(e))

    suspend fun send(edit: PeopleEdit) = drive().sendEdit(gate(), edit, repository())
    fun editId(): String = newEditId(now())

    /** 现取的下载链接，会过期。 */
    suspend fun link(fileId: String): String? = drive().getFile(fileId, usage = FILE_USAGE_FETCH).downloadUrl

    // ---- 整理规则 ----

    private val ruleFile = shelf.Latest("规则", 2_000_000) { RuleData.parse(it) }

    /** 网盘里最新的一份规则；还没有为 null。十分钟内不再去看。 */
    suspend fun rules(): RuleData? = ruleFile.get()

    private var book: ImportRules? = null

    /** 规则表编一次正则不便宜，表没换就接着用。 */
    fun bookOf(table: RuleData): ImportRules = book?.takeIf { it.data === table } ?: ImportRules(table).also { book = it }

    /** 片名 → 番号。正则算一遍不便宜，算过的记着；规则换了重来。只认番号文件夹里的。 */
    private val infoOf = HashMap<String, CodeInfo?>()
    private var infoFor: RuleData? = null
    private val codeLock = Mutex()

    suspend fun infoIn(view: CatalogView, rules: ImportRules): Map<String, CodeInfo?> = codeLock.withLock {
        if (infoFor !== rules.data) {
            infoOf.clear()
            infoFor = rules.data
        }
        view.videos.filter { it.second.startsWith("$JAV_ROOT/") }.associate { (row, _) ->
            if (row.name !in infoOf) infoOf[row.name] = rules.javName(stemOf(row.name))
            row.name to infoOf[row.name]
        }
    }

    suspend fun open() = ruleFile.forget()
}
