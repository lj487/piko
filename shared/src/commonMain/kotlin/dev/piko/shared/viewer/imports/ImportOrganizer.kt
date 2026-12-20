package dev.piko.shared.viewer.imports

private const val ALBUM_MIN = 5
private const val MIN_VIDEO_BYTES = 10_000_000L
private const val EXTRA_BYTES = 300_000_000L
private const val EXTRA_RATIO = 0.1
private const val BIG_LEFTOVER = 100_000_000L
private const val SUBTITLE_SECONDS = 2.0

/** 按路径找文件夹，没有就建；记下这次新建了哪些。 */
class ImportFolders(private val cloud: ImportCloud) {
    private val ids = mutableMapOf("" to "")
    private val listing = mutableMapOf<String, List<CloudItem>>()
    val created = mutableListOf<String>()

    suspend fun children(folderId: String, fresh: Boolean = false): List<CloudItem> {
        if (fresh || folderId !in listing) listing[folderId] = cloud.list(folderId)
        return listing.getValue(folderId)
    }

    fun forget() = listing.clear()

    /** 已有的文件夹；没有为 null。同名的有两个时不知道是哪个，当错误。 */
    suspend fun find(path: String): String? {
        var parent = ""
        for (name in path.split('/').filter { it.isNotEmpty() }) {
            parent = child(parent, name) ?: return null
        }
        return parent
    }

    private suspend fun child(parent: String, name: String): String? {
        val same = children(parent).filter { it.isFolder && it.name == name }
        if (same.size > 1) throw ImportProblem("网盘里有两个同名的文件夹：$name")
        return same.firstOrNull()?.id
    }

    suspend fun ensure(path: String): String {
        ids[path]?.let { return it }
        var parent = ""
        var walked = ""
        for (name in path.split('/').filter { it.isNotEmpty() }) {
            walked += "/$name"
            parent = ids[walked] ?: (child(parent, name) ?: cloud.mkdir(parent, name).also {
                created += walked
                listing[parent] = listing[parent].orEmpty() + CloudItem(it, name, isFolder = true)
                listing[it] = emptyList()
            }).also { ids[walked] = it }
        }
        return parent
    }

    suspend fun subfolders(path: String): List<String> = find(path)?.let { id -> children(id).filter { it.isFolder }.map { it.name } }.orEmpty()
}

internal enum class VideoKind { JAV, UNCENSORED, STUDIO, PERSON, OTHER }

/** 任务里的一个文件。[folders] 是从任务文件夹开始的各级文件夹名。 */
internal class TaskFile(val item: CloudItem, val folders: List<String>, val folderId: String) {
    var kind = VideoKind.OTHER
    var info = CodeInfo("")
    var key = ""
    var moved = false
    var told = false
    val ext = extOf(item.name)
    val stem = stemOf(item.name)
    val coded get() = kind == VideoKind.JAV || kind == VideoKind.UNCENSORED
}

/**
 * 把一个下载完成的任务按规则整理，照电脑上 `pikpak_hub/cloudimport.py` 的 Organizer 搬的。
 *
 * 同一集按时长、版本标签、分辨率、大小和格式比较；缺少时长或剪辑不同时保留多版本。
 * 不同文件名的相似视频仍由用户决定。没有充分证据时不判定内容相同。
 */
class ImportOrganizer(
    private val cloud: ImportCloud,
    private val rules: ImportRules,
    /** 换过编码、画质、名字的同一个视频，库里有哪些。 */
    private val similar: suspend (CloudItem) -> List<ExistingItem> = { emptyList() },
    /** 视频、同名字幕和换下的旧版作为同一组处理。 */
    private val beforeBatch: suspend () -> Unit = {},
    /** A metadata hit with cast is required; callers without verification fail closed. */
    private val verifiedCode: suspend (String) -> Boolean = { false },
    /** 记进度。每一步之前、之后都叫。 */
    private val save: suspend (ImportJob) -> Unit = {},
) {
    private val recent = mutableListOf<Pair<String, CloudItem>>()
    private val verification = mutableMapOf<String, Boolean>()
    private suspend fun confirmed(code: String): Boolean = verification[code] ?: verifiedCode(code).also { verification[code] = it }

    suspend fun run(job: ImportJob) {
        val folders = ImportFolders(cloud)
        drain(folders, job)
        if (job.finishing) return
        val entry = entryOf(folders, job)
            ?: if (job.report.placed.isEmpty() && job.seen.isEmpty()) throw ImportProblem("在 $IMPORT_ROOT 里找不到下载好的内容，可能被移走了") else return
        val files = walk(folders, entry)
        // 下载完成后目录内容可能仍在同步。空目录不能算作成功，也不能移入待删除。
        if (files.isEmpty() && job.seen.isEmpty() && job.report.placed.isEmpty()) {
            throw ImportProblem("暂未读取到下载文件，稍后重新核对")
        }
        val persons = rules.personAliases(folders.subfolders(PERSON_ROOT))
        val studios = folders.subfolders(STUDIO_ROOT)
        val videos = files.filter { it.ext in VIDEO_EXT && rules.junkReason(it.item.name, it.item.size, it.folders) == null }
        val subtitles = files.filter { it.ext in SUB_EXT }
        videos.forEach { classify(it, persons, studios) }
        val main = mainOf(job, videos)
        job.mains = maxOf(job.mains, main.size)
        save(job)
        val dests = mutableListOf<String>()
        for (video in main) place(folders, job, video, subtitles, alone = job.mains == 1)?.let { dests += it }
        for (album in albums(files)) {
            val containsCode = videos.any { !it.moved && it.coded && it.folders.take(album.folders.size) == album.folders }
            val dest = if (containsCode) OTHER_DIR else dests.distinct().singleOrNull()?.takeIf { it.startsWith("$PERSON_ROOT/") }
                ?: rules.matchPerson((listOf(job.name) + album.folders).joinToString(" "), persons)?.let { "$PERSON_ROOT/$it" }
                ?: OTHER_DIR
            val name = album.folders.last()
            apply(folders, job, listOf(Step(listOf(album.folderId), to = dest))) { placed += PlacedItem("$name（写真图集）", dest) }
            files.filter { it.folderId == album.folderId }.forEach { it.moved = true }
        }
        val left = files.filter { !it.moved }
        for (sub in subtitles.filter { !it.moved && !it.told }) {
            say(job, if (dests.isNotEmpty()) "${sub.item.name}：字幕没对上视频，在待删除里" else "${sub.item.name}：种子带的字幕没有放（视频没有放进库），在待删除里")
        }
        val junk = left.filter { it.item.id !in job.seen }
        junk.filter { it.item.size >= BIG_LEFTOVER && it.ext !in SUB_EXT }.forEach {
            say(job, "${it.item.name}（${sizeText(it.item.size)}）：不是认得的视频，没有处理，在待删除里，清空前先看一下")
        }
        job.report.junk = junk.size
        job.report.junkBytes = junk.sumOf { it.item.size }
        if (entry.isFolder || left.isNotEmpty()) {          // 剩下的随任务文件夹进待删除
            job.finishing = true
            apply(folders, job, listOf(Step(listOf(entry.id), to = IMPORT_TRASH)))
        }
    }

    // ---- 一步步做，做完一步记一步 ----

    private suspend fun apply(folders: ImportFolders, job: ImportJob, steps: List<Step>, note: ImportReport.() -> Unit = {}) {
        beforeBatch()
        job.pending.clear()
        job.pending += steps
        job.report.note()
        save(job)
        drain(folders, job)
    }

    private suspend fun drain(folders: ImportFolders, job: ImportJob) {
        while (job.pending.isNotEmpty()) {
            step(folders, job.pending.first())
            job.pending.removeAt(0)
            job.report.created += folders.created.filter { it !in job.report.created && !it.startsWith("/_待删除") && !it.startsWith(IMPORT_ROOT) && it.substringAfterLast('/') != SUB_DIR }
            save(job)
            folders.forget()                                // 目录内容变了，用到时再列
        }
    }

    private suspend fun step(folders: ImportFolders, step: Step) {
        if (step.to.isEmpty()) {
            cloud.rename(step.ids.single(), step.name)
            return
        }
        if (!importMayPutInto(step.to)) throw ImportProblem("不能放到 ${step.to}")
        val folder = folders.ensure(step.to)
        if (folder.isEmpty()) throw ImportProblem("目标文件夹不对")      // 空的是根目录：绝不往根目录搬
        val there = folders.children(folder, fresh = true).mapTo(mutableSetOf()) { it.id }
        val ids = step.ids.filter { it !in there }
        if (ids.isNotEmpty()) cloud.move(ids, folder)
    }

    private fun say(job: ImportJob, text: String) {
        if (text !in job.report.confirm) job.report.confirm += text
    }

    /** 文件夹里有什么。刚放进去、目录里还没出现的也算，换下来的不算。 */
    private suspend fun listOf(folders: ImportFolders, job: ImportJob, path: String): List<CloudItem> {
        val items = folders.find(path)?.let { folders.children(it) }.orEmpty().filter { it.id !in job.gone }
        val names = items.mapTo(mutableSetOf()) { it.name }
        return items + recent.filter { it.first == path && it.second.id !in job.gone && it.second.name !in names }.map { it.second }
    }

    // ---- 任务里有什么 ----

    private suspend fun entryOf(folders: ImportFolders, job: ImportJob): CloudItem? {
        val root = folders.find(IMPORT_ROOT) ?: return null
        val items = folders.children(root, fresh = true)
        return items.firstOrNull { job.fileId.isNotEmpty() && it.id == job.fileId } ?: items.filter { job.name.isNotEmpty() && it.name == job.name }.singleOrNull()
    }

    private suspend fun walk(folders: ImportFolders, entry: CloudItem): List<TaskFile> {
        if (!entry.isFolder) return listOf(TaskFile(entry, emptyList(), ""))
        val out = mutableListOf<TaskFile>()
        suspend fun collect(folder: String, path: List<String>) {
            for (child in folders.children(folder, fresh = true)) {
                if (child.isFolder) collect(child.id, path + child.name) else out += TaskFile(child, path, folder)
            }
        }
        collect(entry.id, listOf(entry.name))
        return out
    }

    /** 写真图集：同一个文件夹里 5 张以上正常图片（不在预览截图文件夹里），整个文件夹一起放。 */
    private fun albums(files: List<TaskFile>): List<TaskFile> = files
        .filter { it.ext in IMAGE_EXT && it.folders.size > 1 && rules.junkReason(it.item.name, it.item.size, it.folders) == null }
        .groupBy { it.folderId }.values.filter { it.size >= ALBUM_MIN }.map { it.first() }

    private suspend fun classify(video: TaskFile, persons: Map<String, List<String>>, studios: List<String>) {
        val stem = rules.cleanName(video.stem)
        val context = (listOf(stem) + video.folders.asReversed().map { rules.cleanName(it) }).joinToString(" ")
        val mine = rules.uncensoredCode(video.item.name)
        val code = mine ?: rules.uncensoredCode(context)
        if (code != null && confirmed(code)) {
            video.kind = VideoKind.UNCENSORED
            video.info = CodeInfo(code, unc = true, own = mine != null)
            return
        }
        // 番号是物理存储分类，人名仅是索引属性；任何人物/片商别名都不能抢占明确番号。
        val own = rules.javName(video.stem)
        val outer = video.folders.asReversed().mapNotNull { rules.javName(it) }
        if (own != null && confirmed(own.code)) {
            val same = outer.firstOrNull { it.code == own.code }
            video.kind = VideoKind.JAV                      // 记号（-U、-C）只写在文件夹名里的也算
            video.info = (if (same != null && !own.unc && !own.sub) own.copy(unc = same.unc, sub = same.sub) else own).copy(own = true)
            return
        } else if (own == null && code == null && outer.map { it.code }.distinct().size == 1 &&
            (rules.barePart(stem) != null || rules.meaningless(stem)) && confirmed(outer.first().code)) {
            val bare = rules.barePart(stem)
            video.kind = VideoKind.JAV
            video.info = outer.first().copy(own = false, bare = bare != null, part = bare ?: outer.first().part)
            return
        }
        // Unverified names use the existing physical folders, never a newly inferred code directory.
        rules.matchPerson(context, persons)?.let {
            video.kind = VideoKind.PERSON
            video.key = it
            return
        }
        rules.matchStudio(context, studios)?.takeIf { it in studios }?.let {
            video.kind = VideoKind.STUDIO
            video.key = it
        }
    }

    /** 要放进库的视频：去掉附带的短片和太小的，给分集编号，同番号的排在一起。 */
    private fun mainOf(job: ImportJob, videos: List<TaskFile>): List<TaskFile> {
        val biggest = videos.maxOfOrNull { it.item.size } ?: 0
        val main = mutableListOf<TaskFile>()
        for (v in videos.filter { it.item.id !in job.seen }) {
            val extra = v.coded && v.item.size < minOf(EXTRA_BYTES.toDouble(), biggest * EXTRA_RATIO) && (!v.info.own || rules.isSample(v.item.name))
            if (extra || v.item.size in 1 until MIN_VIDEO_BYTES) {
                job.report.extras += SkippedItem(v.item.name, v.item.size)
                job.seen += v.item.id
            } else {
                main += v
            }
        }
        for ((code, group) in main.filter { it.kind == VideoKind.JAV }.groupBy { it.info.code }) {
            val parts = group.map { it.info.part }.toSet()
            if (group.size == 1 && group[0].info.bare && (job.totals[code] ?: 0) == 0) group[0].info = group[0].info.copy(part = 0)      // 只有一个，1.mp4 里的 1 不是集数
            for (v in group) {
                if (1 in parts && 2 in parts && v.info.part == 0 && v.info.c) {
                    v.info = v.info.copy(part = 3, sub = false)      // A、B、C 三集里的 C，不是中文字幕
                } else if (v.info.part == 0 && 2 in parts && 1 !in parts) {
                    v.info = v.info.copy(part = 1)                   // “番号”和“番号-2”：没写集数的是第 1 集
                }
            }
            group.forEach { v -> v.info = job.infos.getOrPut(v.item.id) { v.info } }
            job.totals[code] = maxOf(job.totals[code] ?: 0, group.maxOf { it.info.part })
        }
        return main.sortedWith(compareBy<TaskFile>({ if (it.coded) it.info.code else "" }, { it.info.part }, { !it.info.unc }).thenByDescending { it.item.size })
    }

    // ---- 放到哪里 ----

    private suspend fun place(folders: ImportFolders, job: ImportJob, video: TaskFile, subtitles: List<TaskFile>, alone: Boolean): String? {
        if (video.coded) return placeCode(folders, job, video, subtitles, alone)
        var stem = rules.cleanName(video.stem)
        if (rules.meaningless(stem)) stem = rules.prefixed(stem, video.folders)
        stem = normalizeVersionSuffix(stem.ifEmpty { video.stem })
        val dest = when (video.kind) {
            VideoKind.STUDIO -> "$STUDIO_ROOT/${video.key}"
            VideoKind.PERSON -> "$PERSON_ROOT/${video.key}"
            else -> OTHER_DIR
        }
        val existing = listOf(folders, job, dest)
        existing.firstOrNull { sameContent(video.item, it) }?.let { return skip(job, video, "$dest/${it.name}", kept = false) }
        // 换过编码、画质、名字的同一个视频：先问
        val answer = job.answers[video.item.id]
        val liveMatches = similar(video.item).mapNotNull { rival ->
            val current = listOf(folders, job, rival.path).firstOrNull {
                it.id == rival.item.id && it.name == rival.item.name && it.size == rival.item.size &&
                    it.hash.equals(rival.item.hash, ignoreCase = true)
            } ?: return@mapNotNull null
            ExistingItem(rival.path, current)
        }
        liveMatches.firstOrNull { sameContent(video.item, it.item) }?.let {
            return skip(job, video, "${it.path}/${it.item.name}", kept = false)
        }
        val rivals = if (answer == Answer.BOTH) emptyList() else liveMatches
        if (rivals.isNotEmpty() && answer == null) throw AskUser(Question(video.item.id, video.item, "", rivals))
        if (rivals.isNotEmpty() && answer == Answer.OLD) return skip(job, video, "${rivals[0].path}/${rivals[0].item.name}", kept = true)
        val outIds = rivals.mapTo(mutableSetOf()) { it.item.id }
        val names = existing.filter { it.id !in outIds }.mapTo(mutableSetOf()) { it.name.lowercase() }
        var target = stem + video.ext
        var n = 2
        while (target.lowercase() in names) target = beforeVersionSuffix(stem, " (${n++})") + video.ext
        if (video.kind == VideoKind.OTHER) say(job, "$target：没认出分类，放在 $OTHER_DIR")
        val mine = ownSubs(job, video, subtitles, alone)
        put(folders, job, video, target, dest, mine, subPlan(folders, job, rivals, dest, stemOf(target), mine, if (rivals.isEmpty()) 0.0 else video.item.duration), rivals)
        return dest
    }

    private suspend fun placeCode(folders: ImportFolders, job: ImportJob, video: TaskFile, subtitles: List<TaskFile>, alone: Boolean): String? {
        val uncensored = video.kind == VideoKind.UNCENSORED
        val code = video.info.code
        val label = "$JAV_ROOT/${code.substringBefore('-')}"
        val dest = if (uncensored) "$JAV_ROOT/$NO_CENSOR" else label
        val stem = if (uncensored) code + normalizedVersionMark(video.stem)
            else code + rules.partLabel(video.info.part, job.totals[code] ?: 0) + rules.nameSuffix(video.info)
        val found = listOf(dest, label).distinct().flatMap { path -> listOf(folders, job, path).filter { !it.isFolder && rules.sameCode(it.name, uncensored, code) }.map { ExistingItem(path, it) } }
        found.firstOrNull { sameContent(video.item, it.item) }?.let { return skip(job, video, "${it.path}/${it.item.name}", kept = false) }
        // 旧版可能已经把相同视频放进人物目录。只核验完全一致的指纹，避免新建第二份。
        for (match in similar(video.item).filter { sameContent(video.item, it.item) }) {
            val current = listOf(folders, job, match.path).firstOrNull { it.id == match.item.id &&
                it.name == match.item.name && sameContent(video.item, it) } ?: continue
            if (match.path != dest) say(job, "${current.name}：库里已有相同文件，位于 ${match.path}；可通过片库整理归到 $dest")
            return skip(job, video, "${match.path}/${current.name}", kept = false)
        }
        val samePart = found.filter { rules.sameCode(it.item.name, uncensored, code, video.info.part) }
        val comparable = samePart.filter { sameLength(video.item.duration, it.item.duration) }
        // 保留旧版已经提交的用户选择；新导入只自动比较时长相近的同一集。
        val answer = job.answers[video.item.id]
        if (answer == Answer.OLD && samePart.isNotEmpty()) {
            return skip(job, video, "${samePart[0].path}/${samePart[0].item.name}", kept = true)
        }
        if (answer == null) {
            comparable.firstOrNull { !preferNew(video, it.item) }?.let {
                return skip(job, video, "${it.path}/${it.item.name}", kept = true)
            }
        }
        val out = when (answer) {
            Answer.BOTH, Answer.OLD -> emptyList()
            Answer.NEW -> samePart
            null -> comparable
        }
        if (samePart.any { it !in out }) {
            say(job, "$code：已有同集的其他版本，时长不同、未知或选择都保留，不覆盖原文件")
        }
        val outIds = out.mapTo(mutableSetOf()) { it.item.id }
        val taken = listOf(folders, job, dest).filter { extOf(it.name) in VIDEO_EXT && it.id !in outIds }.mapTo(mutableSetOf()) { stemOf(it.name).lowercase() }
        var name = stem
        var n = 1
        while (name.lowercase() in taken) name = beforeVersionSuffix(stem, " [多版本-${n++}]")
        val mine = ownSubs(job, video, subtitles, alone)
        put(folders, job, video, name + video.ext, dest, mine, subPlan(folders, job, out, dest, name, mine, video.item.duration), out)
        return dest
    }

    /** 原整理规则：版本标签优先，其次短边、体积、MP4；相近时保留已存在的版本。 */
    private fun preferNew(video: TaskFile, old: CloudItem): Boolean {
        if (video.kind == VideoKind.JAV) {
            val oldVersion = rules.javName(stemOf(old.name))?.unc ?: false
            if (video.info.unc != oldVersion) return video.info.unc
        }
        val a = minOf(video.item.width, video.item.height)
        val b = minOf(old.width, old.height)
        if (a > 0 && b > 0 && kotlin.math.abs(a - b) >= 32) return a > b
        val larger = maxOf(video.item.size, old.size)
        if (video.item.size > 0 && old.size > 0 &&
            kotlin.math.abs(video.item.size - old.size) > larger * 0.03) return video.item.size > old.size
        val newMp4 = video.ext == ".mp4"
        val oldMp4 = extOf(old.name) == ".mp4"
        if (newMp4 != oldMp4) return newMp4
        return false
    }

    private suspend fun put(folders: ImportFolders, job: ImportJob, video: TaskFile, target: String, dest: String, mine: TaskFile?, subs: SubPlan, out: List<ExistingItem>) {
        val takeOut = out.map { Step(listOf(it.item.id), to = "$OLD_ROOT/${it.path.substringAfterLast('/')}") }
        val putIn = listOf(Step(listOf(video.item.id), to = dest))
        val clash = out.any { it.path == dest && it.item.name.lowercase() == target.lowercase() }
        val steps = subs.drop + subs.ready + (if (target != video.item.name) listOf(Step(listOf(video.item.id), name = target)) else emptyList()) +
            (if (clash) takeOut + putIn else putIn + takeOut) + subs.after      // 重名时先把旧的移走，平时先放好新的
        apply(folders, job, steps) {
            placed += PlacedItem(target, dest)
            if (out.isNotEmpty()) replaced += ReplacedItem(out.map { "${it.path}/${it.item.name}" }, target)
        }
        job.gone += out.map { it.item.id }
        video.moved = true
        mine?.moved = true
        recent += dest to video.item.copy(name = target)
    }

    private suspend fun skip(job: ImportJob, video: TaskFile, where: String, kept: Boolean): String? {
        (if (kept) job.report.kept else job.report.dups) += SkippedItem(video.item.name, video.item.size, where)
        job.seen += video.item.id
        save(job)
        return null
    }

    // ---- 字幕 ----

    /** 视频配对的字幕：同一文件夹和它的“字幕”子文件夹里，以“视频名.”开头的。第二项是在不在“字幕”里。 */
    private suspend fun paired(folders: ImportFolders, job: ImportJob, path: String, stem: String): List<Pair<CloudItem, Boolean>> {
        val prefix = stem.lowercase() + "."
        return listOf(path to false, "$path/$SUB_DIR" to true).flatMap { (folder, placed) ->
            listOf(folders, job, folder).filter { extOf(it.name) in SUB_EXT && it.name.lowercase().startsWith(prefix) }.map { it to placed }
        }
    }

    /** 种子里带的、属于这个视频的中文字幕。外文和看不出语言的留在任务文件夹（随它进待删除）。 */
    private fun ownSubs(job: ImportJob, video: TaskFile, subtitles: List<TaskFile>, alone: Boolean): TaskFile? {
        val chinese = mutableListOf<TaskFile>()
        for (sub in subtitles.filter { !it.moved && !it.told }) {
            val beside = sub.folderId == video.folderId || (sub.folders.lastOrNull() == SUB_DIR && sub.folders.dropLast(1) == video.folders)
            val named = beside && sub.stem.startsWith(video.stem) && sub.stem.getOrNull(video.stem.length)?.isLetterOrDigit() != true
            val info = if (video.kind == VideoKind.JAV) rules.javName(sub.stem) else null
            val coded = info != null && info.code == video.info.code && info.part == video.info.part
            if (!(named || coded || alone)) continue
            sub.told = true
            val language = rules.subtitleLanguage(sub.item.name, if (named) video.stem else "")
            if (language == "zh") {
                chinese += sub
            } else {
                val label = mapOf("en" to "英文", "ja" to "日文")[language] ?: "看不出语言的"
                say(job, "${sub.item.name}：${label}字幕，在待删除里")
            }
        }
        chinese.drop(1).forEach { say(job, "${it.item.name}：同一个视频的另一份中文字幕，在待删除里") }
        return chinese.firstOrNull()
    }

    private class SubPlan(val drop: List<Step>, val ready: List<Step>, val after: List<Step>)

    /** 字幕怎么放：放视频的文件夹要有 字幕/<视频名>.zh.*；种子自带的优先，没有就沿用时长一样的旧版本的。 */
    private suspend fun subPlan(folders: ImportFolders, job: ImportJob, out: List<ExistingItem>, dest: String, stem: String, mine: TaskFile?, length: Double): SubPlan {
        val drop = mutableListOf<Step>()
        val subs = mutableListOf<Step>()
        val after = mutableListOf<Step>()
        var reused = false
        if (mine != null) {
            val name = "$stem.zh${mine.ext}"
            if (name != mine.item.name) subs += Step(listOf(mine.item.id), name = name)
            subs += Step(listOf(mine.item.id), to = "$dest/$SUB_DIR")
        }
        val outgoing = out.mapTo(mutableSetOf()) { it.item.id }
        val processedSubs = mutableSetOf<String>()
        for (old in out) {
            val oldStem = stemOf(old.item.name)
            // 同名但扩展名不同的保留视频仍然需要这份字幕。
            if (listOf(folders, job, old.path).any {
                it.id !in outgoing && !it.isFolder && extOf(it.name) in VIDEO_EXT &&
                    stemOf(it.name).equals(oldStem, ignoreCase = true)
            }) continue
            val all = paired(folders, job, old.path, oldStem).filter { processedSubs.add(it.first.id) }
            val close = length > 0 && old.item.duration > 0 && kotlin.math.abs(length - old.item.duration) <= SUBTITLE_SECONDS
            val best = if (mine != null || reused || !close) null else all.filter { rules.subtitleLanguage(it.first.name, oldStem) == "zh" }
                .minWithOrNull(compareBy({ it.first.name.lowercase() != "$oldStem.zh.srt".lowercase() }, { it.first.name }))
            if (best != null) {
                val name = "$stem.zh${extOf(best.first.name)}"
                val have = listOf(folders, job, "$dest/$SUB_DIR").any { it.name.lowercase() == name.lowercase() && it.id != best.first.id }
                if (!have) {
                    if (best.first.name != name) subs += Step(listOf(best.first.id), name = name)
                    if (!best.second || old.path != dest) subs += Step(listOf(best.first.id), to = "$dest/$SUB_DIR")
                    reused = true
                }
            }
            val rest = all.map { it.first.id }.filter { !reused || it != best?.first?.id }
            if (rest.isNotEmpty()) drop += Step(rest, to = "$OLD_ROOT/${old.path.substringAfterLast('/')}/$SUB_DIR")
        }
        return SubPlan(drop, subs, after)
    }

    companion object {
        /** 相同大小不是内容相同的充分证据。导入时要求双方有相同指纹和大小。 */
        fun sameContent(a: CloudItem, b: CloudItem): Boolean =
            !a.isFolder && !b.isFolder && a.hash.isNotBlank() && b.hash.isNotBlank() &&
                a.hash.equals(b.hash, ignoreCase = true) && a.size > 0 && a.size == b.size

        internal fun sameLength(a: Double, b: Double): Boolean =
            a.isFinite() && b.isFinite() && a > 0 && b > 0 &&
                kotlin.math.abs(a - b) <= maxOf(15.0, 0.02 * maxOf(a, b))

        fun sizeText(size: Long): String {
            fun fixed(value: Double, digits: Int): String {
                val scale = if (digits == 1) 10 else 1
                val n = kotlin.math.round(value * scale).toLong()
                return if (digits == 1) "${n / 10}.${n % 10}" else "$n"
            }
            return if (size >= 1_000_000_000) fixed(size / 1e9, 1) + " GB" else fixed(size / 1e6, 0) + " MB"
        }
    }
}
