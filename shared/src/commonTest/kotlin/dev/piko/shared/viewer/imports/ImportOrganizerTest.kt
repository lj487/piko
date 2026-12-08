package dev.piko.shared.viewer.imports

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 内存里的网盘。 */
internal class FakeCloud : ImportCloud {
    class Node(val item: CloudItem, var name: String, var parent: String)

    val nodes = linkedMapOf<String, Node>()
    val calls = mutableListOf<String>()
    val tasks = mutableMapOf<String, TaskState>()
    var fail: (String) -> Boolean = { false }
    private var n = 0

    fun new(name: String, parent: String, folder: Boolean, size: Long = 0, hash: String = "", duration: Double = 0.0, width: Int = 0, height: Int = 0): String {
        val id = "f${++n}"
        nodes[id] = Node(CloudItem(id, name, folder, size, hash, duration, width, height), name, parent)
        return id
    }

    fun folder(path: String): String = path.split('/').filter { it.isNotEmpty() }.fold("") { parent, name ->
        nodes.entries.firstOrNull { it.value.parent == parent && it.value.name == name && it.value.item.isFolder }?.key ?: new(name, parent, true)
    }

    fun put(path: String, size: Long = 2_000_000_000, hash: String = "", duration: Double = 0.0, width: Int = 0, height: Int = 0): String =
        new(path.substringAfterLast('/'), folder(path.substringBeforeLast('/')), false, size, hash, duration, width, height)

    fun pathOf(id: String): String {
        val node = nodes.getValue(id)
        return (if (node.parent.isEmpty()) "" else pathOf(node.parent)) + "/" + node.name
    }

    fun files(): List<String> = nodes.filter { !it.value.item.isFolder }.keys.map(::pathOf).sorted()
    fun all(): List<String> = nodes.map { pathOf(it.key) + if (it.value.item.isFolder) "/" else "" }.sorted()

    private fun call(what: String) {
        calls += what
        if (fail(what)) throw IllegalStateException("offline")
    }

    override suspend fun list(folderId: String): List<CloudItem> =
        nodes.values.filter { it.parent == folderId }.map { it.item.copy(name = it.name) }.also { if (fail("list")) throw IllegalStateException("offline") }

    override suspend fun mkdir(parentId: String, name: String): String {
        call("mkdir $name")
        return new(name, parentId, true)
    }

    override suspend fun move(ids: List<String>, folderId: String) {
        call("move")
        check(folderId.isNotEmpty())
        ids.forEach { nodes.getValue(it).parent = folderId }
    }

    override suspend fun rename(id: String, name: String) {
        call("rename $name")
        nodes.getValue(id).name = name
    }

    override suspend fun add(magnet: String, folderId: String): AddedTask {
        call("add ${pathOf(folderId)}")
        val id = "t${tasks.size + 1}"
        tasks[id] = TaskState("PHASE_TYPE_RUNNING", 0, "", "", "")
        return AddedTask(id, "", "")
    }

    override suspend fun stop(taskId: String) {
        call("stop $taskId")
        checkNotNull(tasks.remove(taskId))
    }

    override suspend fun tasks(ids: List<String>): Map<String, TaskState> = tasks.filterKeys { it in ids }.also { call("tasks") }
}

class ImportOrganizerTest {
    private val rules = ImportRules(assertNotNull(RuleData.parse(Json.parseToJsonElement(ORGANIZER_FIXTURE).jsonObject.getValue("rules").toString())))

    private fun JsonElement.texts() = jsonArray.map { it.jsonPrimitive.content }

    private fun load(case: JsonElement): Pair<FakeCloud, ImportJob> {
        val cloud = FakeCloud()
        for (row in case.jsonObject.getValue("before").jsonArray) {
            val (path, folder, size, hash) = row.jsonArray
            if (folder.jsonPrimitive.boolean) cloud.folder(path.jsonPrimitive.content) else cloud.put(path.jsonPrimitive.content, size.jsonPrimitive.long, hash.jsonPrimitive.content)
        }
        val name = case.jsonObject.getValue("name").jsonPrimitive.content
        val root = cloud.folder(IMPORT_ROOT)
        val entry = cloud.nodes.entries.single { it.value.parent == root && it.value.name == name }.key
        return cloud to ImportJob("j", "magnet:?", 0, name = name, fileId = entry)
    }

    // 旧电脑样本先识别人名/片商，新的规则优先识别番号。
    // 只对确实改变了分类前提的样本改为验证新规则，其他样本仍核对完整历史结果。
    private fun changedPrecedence(cloud: FakeCloud): Boolean {
        val persons = rules.personAliases(cloud.nodes.keys.map(cloud::pathOf).filter {
            it.substringBeforeLast('/') == PERSON_ROOT
        }.map { it.substringAfterLast('/') })
        val studios = cloud.nodes.keys.map(cloud::pathOf).filter {
            it.substringBeforeLast('/') == STUDIO_ROOT
        }.map { it.substringAfterLast('/') }
        return cloud.nodes.entries.any { (id, node) ->
            val path = cloud.pathOf(id)
            if (node.item.isFolder || !path.startsWith("$IMPORT_ROOT/") || extOf(node.name) !in VIDEO_EXT) return@any false
            val names = listOf(stemOf(node.name)) + path.substringBeforeLast('/').removePrefix("$IMPORT_ROOT/").split('/').asReversed()
            val context = names.map(rules::cleanName).joinToString(" ")
            names.any { rules.javName(it) != null } && rules.uncensoredCode(context) == null &&
                (rules.matchPerson(context, persons) != null || rules.matchStudio(context, studios) != null)
        }
    }

    private fun assertCodeDestinations(cloud: FakeCloud, incoming: Map<String, String>, job: ImportJob) {
        for ((id, oldPath) in incoming) {
            val row = cloud.nodes.getValue(id)
            if (row.item.isFolder || extOf(row.name) !in VIDEO_EXT) continue
            val path = cloud.pathOf(id)
            if (path.startsWith("$IMPORT_TRASH/")) continue
            // A tiny accessory video can remain inside an intact photo album. Verify the
            // original relative path and album receipt rather than exempting arbitrary files.
            val album = job.report.placed.firstOrNull { placed ->
                val name = placed.name.removeSuffix("（写真图集）")
                placed.name.endsWith("（写真图集）") &&
                    oldPath.contains("/$name/") &&
                    path == "${placed.dest}/$name/${oldPath.substringAfter("/$name/")}"
            }
            if (album != null) {
                assertFalse(path.startsWith("$PERSON_ROOT/") && rules.javName(stemOf(row.name)) != null, oldPath)
                continue
            }
            val own = rules.javName(stemOf(oldPath.substringAfterLast('/')))
            val folders = oldPath.substringBeforeLast('/').removePrefix("$IMPORT_ROOT/").split('/').asReversed()
            val outer = folders.mapNotNull { rules.javName(it) }
            val stem = rules.cleanName(stemOf(oldPath.substringAfterLast('/')))
            val unc = rules.uncensoredCode(oldPath)
            // A parent code applies only to a bare part or meaningless name, never a distinct title.
            val inherited = outer.firstOrNull()?.takeIf {
                own == null && unc == null && outer.map { it.code }.distinct().size == 1 &&
                    (rules.barePart(stem) != null || rules.meaningless(stem))
            }
            val code = own ?: inherited
            if (unc != null) assertEquals("$JAV_ROOT/$NO_CENSOR", path.substringBeforeLast('/'), oldPath)
            else if (code != null) assertEquals("$JAV_ROOT/${code.code.substringBefore('-')}", path.substringBeforeLast('/'), oldPath)
        }
    }

    @Test
    fun `historical fixtures and new code priority both preserve files`() = runBlocking {
        val cases = Json.parseToJsonElement(ORGANIZER_FIXTURE).jsonObject.getValue("cases").jsonArray
        assertTrue(cases.size >= 80)
        cases.forEachIndexed { index, case ->
            val (cloud, job) = load(case)
            val changed = changedPrecedence(cloud)
            val incoming = cloud.nodes.keys.associateWith(cloud::pathOf).filterValues { it.startsWith("$IMPORT_ROOT/") }
            val fileIds = cloud.nodes.filterValues { !it.item.isFolder }.keys.toSet()
            verifiedOrganizer(cloud, rules).run(job)
            assertEquals(fileIds, cloud.nodes.filterValues { !it.item.isFolder }.keys.toSet(), "case $index")
            if (changed) {
                assertCodeDestinations(cloud, incoming, job)
                assertTrue(job.pending.isEmpty(), "case $index")
                return@forEachIndexed
            }
            val expected = case.jsonObject
            // Historical case 43 used the task folder code even for a distinct video title.
            // Keep the original fixture intact, but correct its two path expectations explicitly.
            // All file IDs, directories, receipts and counters are still checked.
            val pathCorrections = if (index == 43) {
                assertEquals("QXZA-557", expected.getValue("name").jsonPrimitive.content)
                assertTrue("/_导入中/QXZA-557/【国产极品】小美.mp4" in incoming.values)
                mapOf("/日本番号/QXZA/QXZA-557.mp4" to "/其他/新下载/小美.mp4")
            } else emptyMap()
            fun expectedPaths(key: String): List<String> {
                val paths = expected.getValue(key).texts()
                assertTrue(pathCorrections.keys.all { it in paths }, "case $index $key: stale fixture correction")
                return paths.map { pathCorrections[it] ?: it }.sorted()
            }
            assertEquals(expectedPaths("after"), cloud.all(), "case $index")
            assertEquals(expectedPaths("placed"), job.report.placed.map { "${it.dest}/${it.name}" }.sorted(), "case $index")
            assertEquals(expected.getValue("dups").jsonPrimitive.int, job.report.dups.size, "case $index")
            assertEquals(expected.getValue("extras").jsonPrimitive.int, job.report.extras.size, "case $index")
            assertEquals(expected.getValue("junk").jsonPrimitive.int, job.report.junk, "case $index")
            assertEquals(expected.getValue("created").texts(), job.report.created.sorted(), "case $index")
            assertEquals(emptyList(), job.pending.toList())
        }
    }

    @Test
    fun `it picks up where it stopped`() = runBlocking {
        val cases = Json.parseToJsonElement(ORGANIZER_FIXTURE).jsonObject.getValue("cases").jsonArray
        cases.take(60).forEachIndexed { index, case ->
            val (cloud, first) = load(case)
            val (baseline, baselineJob) = load(case)
            verifiedOrganizer(baseline, rules).run(baselineJob)
            val random = Random(index)
            var saved = Json.encodeToString(ImportJob.serializer(), first)
            cloud.fail = { random.nextInt(5) == 0 }
            var tries = 0
            while (tries++ < 400) {
                val job = Json.decodeFromString(ImportJob.serializer(), saved)      // 每次都像重开了应用
                val done = runCatching { verifiedOrganizer(cloud, rules) { saved = Json.encodeToString(ImportJob.serializer(), it) }.run(job) }.isSuccess
                if (done) break
            }
            assertTrue(tries < 400, "case $index")
            assertEquals(baseline.all(), cloud.all(), "case $index")
        }
    }

    @Test
    fun `unconfirmed code retains existing person classification and does not create code folder`() = runBlocking {
        val cloud = FakeCloud().apply {
            folder("/按人物/张三 Zhang San")
            put("/_导入中/t/张三 QXZA-557.mp4", hash = "A")
        }
        ImportOrganizer(cloud, rules).run(job())
        assertTrue(cloud.files().any { it.startsWith("/按人物/张三 Zhang San/") })
        assertFalse(cloud.files().any { it.startsWith("/日本番号/") })
    }

    @Test
    fun `code priority keeps performer and studio aliases out of physical code paths`() = runBlocking {
        val cloud = FakeCloud().apply {
            folder("/按人物/张三 Zhang San")
            folder("/欧美片商/Pine Like")
            put("/_导入中/t/张三/QXZA-557.mp4", hash = "A")
            put("/_导入中/t/Pine Like QXZB-123.mkv", hash = "B")
            put("/_导入中/t/张三 QXZC-321/1.mp4", hash = "C")
            put("/_导入中/t/张三 普通视频.mp4", hash = "D")
        }
        verifiedOrganizer(cloud, rules).run(job())
        assertTrue("/日本番号/QXZA/QXZA-557.mp4" in cloud.files(), cloud.files().toString())
        assertTrue("/日本番号/QXZB/QXZB-123.mkv" in cloud.files(), cloud.files().toString())
        assertTrue("/日本番号/QXZC/QXZC-321.mp4" in cloud.files(), cloud.files().toString())
        assertTrue("/按人物/张三 Zhang San/张三 普通视频.mp4" in cloud.files(), cloud.files().toString())
        assertTrue(cloud.files().none { it.startsWith("$PERSON_ROOT/") && rules.javName(stemOf(it.substringAfterLast('/'))) != null })
    }

    @Test
    fun `a distinct named video does not inherit a surrounding code`() = runBlocking {
        val cloud = FakeCloud().apply {
            folder("/按人物/李小四")
            put("/_导入中/t/QXZA-557/李小四 独立视频.mp4", hash = "A")
            put("/_导入中/t/QXZA-557/1.mp4", hash = "B")
        }
        val ids = cloud.nodes.filterValues { !it.item.isFolder }.keys.toSet()
        verifiedOrganizer(cloud, rules).run(job())
        assertEquals(ids, cloud.nodes.filterValues { !it.item.isFolder }.keys.toSet())
        assertTrue(cloud.files().any { it.startsWith("/按人物/李小四/") })
        assertTrue(cloud.files().any { it.startsWith("/日本番号/QXZA/") })
    }

    @Test
    fun `photo album keeps its small accessory video without a person folder`() = runBlocking {
        val cloud = FakeCloud().apply {
            folder("/按人物/张三 Zhang San")
            put("/_导入中/t/张三 QXZA-557.mp4", size = 2_000_000_000, hash = "A")
            repeat(6) { put("/_导入中/t/张三 写真/$it.jpg", size = 2_000_000) }
            put("/_导入中/t/张三 写真/合集/QXZE-777.ts", size = 5_000_000, hash = "B")
        }
        val before = cloud.nodes.filterValues { !it.item.isFolder }.keys.toSet()
        val job = job()
        verifiedOrganizer(cloud, rules).run(job)
        assertEquals(before, cloud.nodes.filterValues { !it.item.isFolder }.keys.toSet())
        assertTrue("/其他/新下载/张三 写真/合集/QXZE-777.ts" in cloud.files(), cloud.files().toString())
        repeat(6) { assertTrue("/其他/新下载/张三 写真/$it.jpg" in cloud.files()) }
        assertTrue("/日本番号/QXZA/QXZA-557.mp4" in cloud.files())
    }

    @Test
    fun `a legacy person folder exact duplicate does not create a second copy`() = runBlocking {
        val cloud = FakeCloud().apply {
            put("/按人物/张三/QXZA-557.mp4", hash = "A")
            put("/_导入中/t/QXZA-557.mp4", hash = "A")
        }
        val old = cloud.nodes.entries.single { cloud.pathOf(it.key) == "/按人物/张三/QXZA-557.mp4" }.value.item
        val job = job()
        verifiedOrganizer(cloud, rules, { listOf(ExistingItem("/按人物/张三", old)) }).run(job)
        assertEquals(1, job.report.dups.size)
        assertTrue("/按人物/张三/QXZA-557.mp4" in cloud.files())
        assertTrue(cloud.files().none { it.startsWith("$JAV_ROOT/") })
    }

    // --- 库里已有同一集 ---

    private fun coded(existing: String = "/日本番号/QXZA/QXZA-557.mp4", size: Long = 3_000_000_000, hash: String = "A".repeat(40), duration: Double = 0.0): FakeCloud = FakeCloud().apply {
        put(existing, 2_000_000_000, "B".repeat(40), duration = 7200.0)
        put("/日本番号/QXZA/字幕/QXZA-557.zh.srt", 60_000)
        put("/_导入中/t/hhd800.com@qxza-557.mp4", size, hash, duration)
        folder("/按人物")
        folder("/欧美片商")
    }

    private fun job() = ImportJob("j", "magnet:?", 0, name = "t")

    @Test
    fun `the same file is put with the things to delete， without asking`() = runBlocking {
        for (cloud in listOf(coded(size = 2_000_000_000, hash = "B".repeat(40)))) {
            val job = job()
            verifiedOrganizer(cloud, rules).run(job)
            assertEquals(1, job.report.dups.size)
            assertTrue("/_待删除/导入/t/hhd800.com@qxza-557.mp4" in cloud.files() && "/日本番号/QXZA/QXZA-557.mp4" in cloud.files())
        }
    }

    // --- 换过编码、画质、名字的同一个视频 ---

    private class Alike(val cloud: FakeCloud, val job: ImportJob, val old: ExistingItem, val video: String)

    private fun alike(): Alike {
        val cloud = FakeCloud()
        val old = cloud.put("/按人物/Amy/Old name.mp4", 2_000_000_000, "OLD", 600.0)
        cloud.folder("/其他")
        cloud.folder("/_待删除")
        val video = cloud.put("/_导入中/Amy summer/Amy summer.mp4", 4_000_000_000, "NEW", 600.3)
        val job = ImportJob("j", "magnet:?", 0, name = "Amy summer", fileId = cloud.nodes.getValue(video).parent)
        return Alike(cloud, job, ExistingItem("/按人物/Amy", cloud.nodes.getValue(old).item), video)
    }

    private suspend fun Alike.run(vararg found: ExistingItem = arrayOf(old)) = verifiedOrganizer(cloud, rules, { found.toList() }).run(job)

    @Test
    fun `a download that looks like one in the library asks first`() = runBlocking {
        val case = alike()
        val before = case.cloud.all()
        val ask = assertFailsWith<AskUser> { case.run() }
        assertEquals("", ask.question.code)
        assertEquals(listOf("/按人物/Amy"), ask.question.existing.map { it.path })
        assertEquals(before, case.cloud.all())
    }

    @Test
    fun `the answer decides which one stays`() = runBlocking {
        for (answer in Answer.entries) {
            val case = alike()
            case.job.answers[case.video] = answer
            case.run()
            val files = case.cloud.files()
            assertEquals(answer != Answer.OLD, "/按人物/Amy/Amy summer.mp4" in files, "$answer $files")
            assertEquals(answer != Answer.NEW, "/按人物/Amy/Old name.mp4" in files, "$answer $files")
            assertEquals(answer == Answer.NEW, "/_待删除/导入/旧版本/Amy/Old name.mp4" in files, "$answer $files")
        }
    }

    @Test
    fun `one that is no longer there is not asked about`() = runBlocking {
        val case = alike()
        case.run(ExistingItem("/按人物/Bea", case.old.item))
        assertTrue("/按人物/Amy/Amy summer.mp4" in case.cloud.files())
    }

    @Test
    fun `unknown or different duration keeps both versions without asking`() = runBlocking {
        for (cloud in listOf(coded(), coded(size = 2_000_000_000, hash = ""), coded(duration = 5000.0))) {
            val job = job()
            verifiedOrganizer(cloud, rules).run(job)
            assertTrue("/日本番号/QXZA/QXZA-557 [多版本-1].mp4" in cloud.files())
            assertTrue("/日本番号/QXZA/QXZA-557.mp4" in cloud.files())
            assertTrue(job.report.dups.isEmpty())
        }
    }

    @Test
    fun `comparable versions automatically keep the higher quality one`() = runBlocking {
        val better = coded(duration = 7200.0)
        val newJob = job()
        verifiedOrganizer(better, rules).run(newJob)
        assertEquals(1, newJob.report.replaced.size)
        assertTrue("/日本番号/QXZA/字幕/QXZA-557.zh.srt" in better.files())
        val worse = coded(size = 1_000_000_000, duration = 7200.0)
        val oldJob = job()
        verifiedOrganizer(worse, rules).run(oldJob)
        assertEquals(1, oldJob.report.kept.size)
        assertTrue("/日本番号/QXZA/QXZA-557.mp4" in worse.files())
    }

    @Test
    fun `resolution takes priority over size and mp4 takes priority over similar quality`() = runBlocking {
        val resolution = FakeCloud().apply {
            put("/日本番号/QXZA/QXZA-557.mp4", 4_000_000_000, "OLD", 600.0, 1280, 720)
            put("/_导入中/t/QXZA-557.mkv", 2_000_000_000, "NEW", 600.0, 1920, 1080)
        }
        verifiedOrganizer(resolution, rules).run(job())
        assertTrue("/日本番号/QXZA/QXZA-557.mkv" in resolution.files())
        assertTrue("/_待删除/导入/旧版本/QXZA/QXZA-557.mp4" in resolution.files())
        val format = FakeCloud().apply {
            put("/日本番号/QXZA/QXZA-557.mkv", 2_000_000_000, "OLD", 600.0, 1920, 1080)
            put("/_导入中/t/QXZA-557.mp4", 2_010_000_000, "NEW", 600.0, 1920, 1080)
        }
        verifiedOrganizer(format, rules).run(job())
        assertTrue("/日本番号/QXZA/QXZA-557.mp4" in format.files())
        assertTrue("/_待删除/导入/旧版本/QXZA/QXZA-557.mkv" in format.files())
    }

    @Test
    fun `replacing one version never moves subtitles of a retained same stem video`() = runBlocking {
        val cloud = FakeCloud().apply {
            put("/日本番号/QXZA/QXZA-557.mp4", 1_000_000_000, "OLD", 600.0)
            put("/日本番号/QXZA/QXZA-557.mkv", 2_000_000_000, "OTHER", 1000.0)
            put("/日本番号/QXZA/字幕/QXZA-557.zh.srt", 60000)
            put("/_导入中/t/QXZA-557.mp4", 3_000_000_000, "NEW", 600.0)
        }
        verifiedOrganizer(cloud, rules).run(job())
        assertTrue("/日本番号/QXZA/QXZA-557.mkv" in cloud.files())
        assertTrue("/日本番号/QXZA/QXZA-557 [多版本-1].mp4" in cloud.files())
        assertTrue("/日本番号/QXZA/字幕/QXZA-557.zh.srt" in cloud.files())
        assertTrue("/_待删除/导入/旧版本/QXZA/QXZA-557.mp4" in cloud.files())
    }

    @Test
    fun `same size alone is not an exact duplicate`() {
        val a = CloudItem("a", "a.mp4", size = 100)
        val b = CloudItem("b", "b.mp4", size = 100)
        assertFalse(ImportOrganizer.sameContent(a, b))
        assertTrue(ImportOrganizer.sameContent(a.copy(hash = "abc"), b.copy(hash = "ABC")))
        assertFalse(ImportOrganizer.sameContent(a.copy(hash = "abc"), b.copy(hash = "def")))
    }

    @Test
    fun `duration thresholds require known positive durations`() {
        assertTrue(ImportOrganizer.sameLength(100.0, 115.0))
        assertTrue(ImportOrganizer.sameLength(7200.0, 7300.0))
        assertFalse(ImportOrganizer.sameLength(100.0, 116.0))
        assertFalse(ImportOrganizer.sameLength(0.0, 100.0))
    }

    private suspend fun answered(answer: Answer, cloud: FakeCloud): ImportJob {
        val job = job()
        val video = cloud.nodes.entries.single { !it.value.item.isFolder && cloud.pathOf(it.key).startsWith("/_导入中/") }
        job.answers[video.key] = answer
        verifiedOrganizer(cloud, rules).run(job)
        return job
    }

    @Test
    fun `keeping the new one moves the old one to the things to delete`() = runBlocking {
        val cloud = coded(duration = 7200.0)
        val job = answered(Answer.NEW, cloud)
        assertTrue(listOf("/日本番号/QXZA/QXZA-557.mp4", "/_待删除/导入/旧版本/QXZA/QXZA-557.mp4", "/日本番号/QXZA/字幕/QXZA-557.zh.srt").all { it in cloud.files() }, cloud.files().toString())
        assertEquals(listOf("/日本番号/QXZA/QXZA-557.mp4"), job.report.replaced.single().old)
    }

    @Test
    fun `the old subtitles only stay when the length is the same`() = runBlocking {
        val cloud = coded(duration = 7300.0)
        answered(Answer.NEW, cloud)
        assertTrue("/_待删除/导入/旧版本/QXZA/字幕/QXZA-557.zh.srt" in cloud.files() && "/日本番号/QXZA/字幕/QXZA-557.zh.srt" !in cloud.files())
    }

    @Test
    fun `keeping the old one leaves the new one in the task folder`() = runBlocking {
        val cloud = coded()
        val job = answered(Answer.OLD, cloud)
        assertTrue("/_待删除/导入/t/hhd800.com@qxza-557.mp4" in cloud.files() && job.report.kept.size == 1 && job.report.placed.isEmpty())
    }

    @Test
    fun `keeping both names the new one differently`() = runBlocking {
        val cloud = coded()
        answered(Answer.BOTH, cloud)
        assertTrue("/日本番号/QXZA/QXZA-557 [多版本-1].mp4" in cloud.files() && "/日本番号/QXZA/QXZA-557.mp4" in cloud.files())
    }

    @Test
    fun `other parts of the same code are not asked about`() = runBlocking {
        val cloud = FakeCloud().apply {
            put("/日本番号/QXZA/QXZA-557-A.mp4", 2_000_000_000, "B".repeat(40))
            put("/_导入中/t/QXZA-557-B.mp4", 2_000_000_001, "C".repeat(40))
        }
        verifiedOrganizer(cloud, rules).run(job())
        assertTrue("/日本番号/QXZA/QXZA-557-B.mp4" in cloud.files(), cloud.files().toString())
    }

    // --- 只往该去的地方放 ---

    @Test
    fun `it only puts things where they belong`() {
        for (path in listOf("/按人物/张三", "/按人物/张三/字幕", "/日本番号/QXZA", "/欧美片商/Pure/字幕", "/其他/新下载", "/其他/新下载/字幕", "/_待删除/导入", "/_待删除/导入/旧版本/QXZA/字幕")) assertTrue(importMayPutInto(path), path)
        for (path in listOf("", "/", "/按人物", "/按人物/", "/按人物/a/b", "/日本番号/字幕/x/y", "/其他", "/其他/别的", "/_待删除", "/私人文件", "/私人文件/a", "/按人物/..", "/_片库", "/_待删除/重复", "/按人物//字幕")) assertFalse(importMayPutInto(path), path)
    }

    @Test
    fun `a missing download is said so， and two folders of one name stop it`() = runBlocking {
        assertFailsWith<ImportProblem> { verifiedOrganizer(FakeCloud().apply { folder(IMPORT_ROOT) }, rules).run(job()) }
        val cloud = FakeCloud().apply {
            put("/_导入中/t/QXZA-557.mp4")
            new("日本番号", "", true)
            new("日本番号", "", true)
        }
        val before = cloud.all()
        assertFailsWith<ImportProblem> { verifiedOrganizer(cloud, rules).run(job()) }
        assertEquals(before, cloud.all())
    }

    @Test
    fun `sizes are readable`() {
        assertEquals(listOf("5 MB", "1.5 GB", "12.0 GB"), listOf(5_200_000L, 1_460_000_000L, 12_000_000_000L).map(ImportOrganizer::sizeText))
    }
}

private fun verifiedOrganizer(
    cloud: ImportCloud, rules: ImportRules,
    similar: suspend (CloudItem) -> List<ExistingItem> = { emptyList() },
    save: suspend (ImportJob) -> Unit = {},
): ImportOrganizer = ImportOrganizer(cloud, rules, similar, verifiedCode = { true }, save = save)
