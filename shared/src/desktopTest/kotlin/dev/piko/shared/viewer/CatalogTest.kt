package dev.piko.shared.viewer

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.viewer.imports.IMPORT_RULES_FIXTURE_FOR_TESTS
import dev.piko.shared.viewer.imports.ImportRules
import dev.piko.shared.viewer.imports.RuleData
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.FileSyncVersionOutdatedException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 全盘目录、新来的视频、查重。 */
class CatalogTest {
    private class Memory : PikoCacheStore {
        val files = mutableMapOf<String, String>()
        override suspend fun read(key: String): String? = files[key]
        override suspend fun write(key: String, value: String) {
            files[key] = value
        }
    }

    private val rules = ImportRules(assertNotNull(RuleData.parse(IMPORT_RULES_FIXTURE_FOR_TESTS)))

    private fun folder(id: String, name: String, parent: String = "", trashed: Boolean = false) = FileStat(kind = "drive#folder", id = id, parentId = parent, name = name, trashed = trashed)
    private fun file(id: String, name: String, parent: String, size: Long = 1_000, hash: String = "", created: String = "2026-12-01T10:00:00", trashed: Boolean = false) =
        FileStat(kind = "drive#file", id = id, parentId = parent, name = name, size = size.toString(), hash = hash, createdTime = created, trashed = trashed, params = mapOf("duration" to "60", "width" to "1920", "height" to "1080"))

    private val base = listOf(
        folder("people", "按人物"), folder("amy", "Amy", "people"), folder("codes", "日本番号"), folder("qxza", "QXZA", "codes"), folder("subs", "字幕", "qxza"),
        folder("west", "欧美片商"), folder("kink", "Pure", "west"), folder("trash", "_待删除"), folder("private", "私人文件"), folder("hidden", "_整理中", "people"),
        file("a1", "a1.mp4", "amy", hash = "AA"), file("pic", "a.jpg", "amy"), file("t1", "t.mp4", "trash"), file("p1", "p.mp4", "private"), file("h1", "h.mp4", "hidden"),
        file("d1", "QXZA-557.mp4", "qxza", created = "2026-12-01T11:00:00"), file("s1", "QXZA-557.zh.srt", "subs"), file("k1", "k.mp4", "kink", created = "2026-12-01T12:00:00"),
        file("gone", "g.mp4", "amy", trashed = true), file("lost", "l.mp4", "nowhere"),
    )

    private class Drive(var pages: List<List<FileStat>>) {
        val asked = mutableListOf<String>()
        var time = 1
        var outdated = false
        var broken = false
        val changes: suspend (String, suspend (List<FileStat>) -> Unit) -> String = { since, onPage ->
            asked += since
            if (broken) error("offline")
            if (outdated && since.isNotEmpty()) throw FileSyncVersionOutdatedException()
            pages.forEach { onPage(it) }
            "T${time++}"
        }
    }

    @Test
    fun `the library is what is inside the four folders`() = runBlocking {
        val view = DriveCatalog(Memory(), { 0 }, Drive(listOf(base.take(6), base.drop(6))).changes).view("me")
        assertEquals(setOf("a1", "d1", "k1"), view.videos.map { it.first.id }.toSet())
        assertEquals(listOf("/日本番号/QXZA/字幕"), view.subtitles.map { it.second })
        assertEquals("/按人物/Amy", view.pathOf("amy"))
        assertNull(view.pathOf("nowhere"))
        assertEquals(60.0, view.videos.first { it.first.id == "a1" }.first.duration)
    }

    @Test
    fun `later only the changes are asked for, also after a restart`() = runBlocking {
        val memory = Memory()
        var now = 0L
        val drive = Drive(listOf(base))
        DriveCatalog(memory, { now }, drive.changes).run {
            view("me")
            view("me")
            assertEquals(listOf(""), drive.asked)
        }
        now += 120_000
        drive.pages = listOf(listOf(file("a2", "a2.mp4", "amy"), file("a1", "a1.mp4", "amy", trashed = true), file("d1", "d1-renamed.mp4", "kink")))
        val view = DriveCatalog(memory, { now }, drive.changes).view("me")
        assertEquals(listOf("", "T1"), drive.asked)
        assertEquals(setOf("a2", "d1", "k1"), view.videos.map { it.first.id }.toSet())
        assertEquals("/欧美片商/Pure", view.videos.first { it.first.id == "d1" }.second)
        assertTrue(memory.files.keys.none { "me" == it })
    }

    @Test
    fun `an outdated version means listing everything again`() = runBlocking {
        var now = 0L
        val drive = Drive(listOf(base))
        val catalog = DriveCatalog(Memory(), { now }, drive.changes)
        catalog.view("me")
        drive.outdated = true
        drive.pages = listOf(base.filter { it.id != "a1" })
        now += 120_000
        assertFalse("a1" in catalog.view("me").rows)
    }

    @Test
    fun `without a connection the old one is used, and with none it is said`() = runBlocking {
        var now = 0L
        val drive = Drive(listOf(base))
        val catalog = DriveCatalog(Memory(), { now }, drive.changes)
        drive.broken = true
        assertFailsWith<IllegalStateException> { catalog.view("me") }
        drive.broken = false
        catalog.view("me")
        drive.broken = true
        now += 120_000
        assertEquals(3, catalog.view("me").videos.size)
        Unit
    }

    private class Tree(var version: String? = "1", var files: List<FileStat> = emptyList()) : TreeSource {
        val synced = mutableListOf<Boolean>()
        var read = 0
        var broken = false
        override suspend fun sync(account: String, force: Boolean, incrementalOnly: Boolean): String? {
            synced += force
            if (broken) error("offline")
            return version.takeIf { account == "me" }
        }

        override fun rows(account: String): List<CatalogRow>? {
            read++
            return files.map(::rowOf).takeIf { account == "me" }
        }
    }

    @Test
    fun `a complete tree is used as it is and read once per version`() = runBlocking {
        val memory = Memory()
        val drive = Drive(listOf(base))
        val tree = Tree(files = base.filter { !it.trashed })
        val catalog = DriveCatalog(memory, { 0 }, drive.changes, tree)
        assertEquals(setOf("a1", "d1", "k1"), catalog.view("me").videos.map { it.first.id }.toSet())
        catalog.view("me", fresh = 0)
        assertEquals(1, tree.read)
        assertEquals(listOf(false, true), tree.synced)
        tree.version = "2"
        tree.files = tree.files.filter { it.id != "a1" }
        assertFalse("a1" in catalog.view("me").rows)
        assertEquals(2, tree.read)
        assertTrue(drive.asked.isEmpty() && memory.files.isEmpty())
        tree.broken = true
        assertFailsWith<IllegalStateException> { catalog.view("me", fresh = 0) }
        Unit
    }

    @Test
    fun `a scheduled scan waits for the shared tree without listing the drive`() = runBlocking {
        val drive = Drive(listOf(base))
        val tree = Tree(version = null)
        val catalog = DriveCatalog(Memory(), { 0 }, drive.changes, tree)
        assertNull(catalog.completeTreeView("me"))
        assertTrue(drive.asked.isEmpty())
        tree.version = "1"
        tree.files = base.filter { !it.trashed }
        assertEquals(3, assertNotNull(catalog.completeTreeView("me")).videos.size)
        assertNull(catalog.completeTreeView("other"))
        assertTrue(drive.asked.isEmpty())
    }

    @Test
    fun `until the tree is complete the own list is used`() = runBlocking {
        val memory = Memory()
        var now = 0L
        val drive = Drive(listOf(base))
        val tree = Tree(version = null)
        val catalog = DriveCatalog(memory, { now }, drive.changes, tree)
        assertEquals(3, catalog.view("me").videos.size)
        now += 120_000
        drive.pages = emptyList()
        catalog.view("me")
        assertEquals(listOf("", "T1"), drive.asked)
        assertEquals(0, tree.read)
        tree.version = "1"
        tree.files = base.filter { !it.trashed && it.id != "k1" }
        assertEquals(setOf("a1", "d1"), catalog.view("me").videos.map { it.first.id }.toSet())
        // 又用不上了：接着存着的那一份
        tree.version = null
        now += 120_000
        assertEquals(3, catalog.view("me").videos.size)
        assertEquals("T2", drive.asked.last())
    }

    @Test
    fun `a saved catalogue that cannot be read is listed again`() {
        for (text in listOf("", "2\u0001T", "1", "1\u0001", "1\u0001T\nbad", "1\u0001T\na\u0001b\u0001c\u0001f\u0001x\u0001\u0001\u00010\u00010\u00010")) assertNull(parseCatalog(text), text)
        val row = rowOf(file("a", "名字\u0001\n.mp4", "p", 5, "abc"))
        val (since, rows) = assertNotNull(parseCatalog(catalogText("T9", listOf(row))))
        assertEquals("T9", since)
        assertEquals(listOf("名字  .mp4", "ABC", "5"), rows.getValue("a").run { listOf(name, hash, size.toString()) })
    }

    // --- 新来的视频 ---

    private val index = PeopleIndex(
        listOf(Person("p1", "Amy", "", listOf("old1", "old2"), kinds = setOf(PersonKind.PERSON), latest = "2026-11-01"), Person(personIdOf("Bea"), "改过的名字", "", listOf("b1"), kinds = setOf(PersonKind.CODE))),
        updated = "20261201-000000", recent = listOf("r1"), subtitled = setOf("old1"), edits = emptyList(),
    )

    private fun view(files: List<FileStat> = base) = CatalogView(files.filter { !it.trashed }.map(::rowOf).associateBy { it.id })

    private fun fresh(files: List<FileStat> = base, actors: Map<String, List<String>> = mapOf("QXZA-557" to listOf("Bea", "New")), performers: Map<String, List<String>> = emptyMap()) =
        freshVideos(index, view(files), rules, { actors[it] }, { performers[it.id] })

    @Test
    fun `new videos are found with their people`() {
        val found = fresh(performers = mapOf("k1" to listOf("Cy"))).associateBy { it.row.id }
        assertEquals(setOf("a1", "d1", "k1"), found.keys)
        assertEquals(listOf("Amy"), found.getValue("a1").people)
        assertEquals(listOf("Bea", "New"), found.getValue("d1").people)
        assertTrue(found.getValue("d1").subtitled && found.getValue("d1").kind == PersonKind.CODE)
        assertEquals(listOf("Cy"), found.getValue("k1").people)
        assertEquals(listOf("QXZA-557"), unknownCodes(fresh(actors = emptyMap()), rules))
    }

    @Test
    fun `confirmed aliases and compatibility forms keep the existing person ID after a scan`() = runBlocking {
        val named = Person("stable", "中文名", videoIds = listOf("old1"))
        val prior = PeopleIndex(listOf(named), updated = index.updated)
        val naming = ImportRules(assertNotNull(RuleData.parse(
            """{"version":1,"watermarks":["sample"],"useless":["sample"],"junk_ext":[".txt"],"code_stop":["part"],"uncensored":{"demo":"Demo"},"names":{"原かな":"中文名"},"person_aliases":[["別　表記","中文名"]]}""",
        )))
        val videos = freshVideos(
            prior, view(), naming, { listOf(" 原かな ", "別 表記") }, { null },
            assigned = mapOf("a1" to listOf("中文名　")),
        )
        val result = prior.growing(videos)
        assertEquals(listOf("stable"), result.people.map { it.id })
        assertEquals("中文名", result.person("stable")?.name)
        assertEquals(setOf("原かな", "別 表記"), result.person("stable")?.also?.toSet())
        assertEquals(setOf("old1", "a1", "d1"), result.person("stable")?.videoIds?.toSet())
        assertEquals(setOf("a1", "d1"), result.present(view()).person("stable")?.videoIds?.toSet())
        assertEquals(listOf("stable"), result.growing(freshVideos(result, view(), naming, { listOf("原かな") }, { null })).people.map { it.id })
    }

    @Test
    fun `Japanese code directory name is translated without metadata lookup`() {
        val prior = PeopleIndex(emptyList(), updated = index.updated)
        val catalog = view(base + listOf(folder("jpname", "桜沢", "codes"), file("jpvideo", "QXZA-559.mp4", "jpname")))
        val result = prior.growing(freshVideos(prior, catalog, rules, { null }, { null }))
        val person = result.person(personIdOf("桜沢"))
        assertEquals("樱泽", person?.name)
        assertEquals("桜沢", person?.automaticNameSource)
        assertTrue("桜沢" in person!!.also)
        assertEquals(listOf("jpvideo"), person.videoIds)
    }

    @Test
    fun `the same automatic display name never merges different source names`() {
        val prior = PeopleIndex(emptyList(), updated = index.updated)
        val videos = freshVideos(prior, view(), rules, { listOf("さくら", "サクラ") }, { null })
        val ones = prior.growing(videos).people.filter { it.name == "萨库拉" }
        assertEquals(setOf(personIdOf("さくら"), personIdOf("サクラ")), ones.map { it.id }.toSet())
        assertEquals(setOf("さくら", "サクラ"), ones.map { it.automaticNameSource }.toSet())
        assertTrue(ones.all { it.videoIds == listOf("d1") })
    }

    @Test
    fun `same translated name with one stable identity produces one card across scans and index reload`() {
        val prior = PeopleIndex(emptyList(), updated = index.updated)
        val catalog = view(base + listOf(file("d2", "QXZA-558.mp4", "qxza"), file("d3", "QXZA-559.mp4", "qxza")))
        val casts = mapOf(
            "QXZA-557" to listOf(AvbaseActor("桜沢", "71")),
            "QXZA-558" to listOf(AvbaseActor("桜澤", "71")),
            "QXZA-559" to listOf(AvbaseActor("桜沢", "72")),
        )
        fun scan(from: PeopleIndex, catalog: CatalogView) =
            scanFreshPeople(from, catalog, rules, { null }, { null }, emptyMap()) { casts[it].orEmpty() }
                .let { it.index.growing(it.videos) }
        val grown = scan(prior, catalog)
        val sameName = grown.people.filter { it.name == "樱泽" }
        assertEquals(2, sameName.size)
        assertEquals(setOf("avbase:71", "avbase:72"), sameName.flatMap { it.sourceIds }.toSet())
        val first = assertNotNull(grown.person(personIdOf("avbase:71")))
        assertEquals(setOf("d1", "d2"), first.videoIds.toSet())
        assertTrue("桜沢" in first.also && "桜澤" in first.also)
        assertEquals(listOf("d3"), grown.person(personIdOf("avbase:72"))?.videoIds)
        val reopened = assertNotNull(parsePeopleIndex(phoneIndexText(grown, "{}", index.updated)))
        val repeated = scan(reopened, catalog)
        assertEquals(sameName.map { it.id }.toSet(), repeated.people.filter { it.name == "樱泽" }.map { it.id }.toSet())
        assertEquals(setOf("d1", "d2"), repeated.person(first.id)?.videoIds?.toSet())
    }

    @Test
    fun `unverified equivalent translations stay separate across repeated scans`() {
        val prior = PeopleIndex(emptyList(), updated = index.updated)
        val catalog = view(base + listOf(
            folder("jp1", "桜沢", "codes"), folder("jp2", "桜澤", "codes"),
            file("jpvideo1", "QXZA-558.mp4", "jp1"), file("jpvideo2", "QXZA-559.mp4", "jp2"),
        ))
        fun scan(from: PeopleIndex) = from.growing(freshVideos(from, catalog, rules, { null }, { null }))
        val grown = scan(prior)
        val reopened = assertNotNull(parsePeopleIndex(phoneIndexText(grown, "{}", index.updated)))
        val repeated = scan(reopened)
        val people = repeated.people.filter { it.name == "樱泽" }
        assertEquals(2, people.size)
        assertEquals(setOf(personIdOf("桜沢"), personIdOf("桜澤")), people.map { it.id }.toSet())
        assertEquals(listOf("jpvideo1"), repeated.person(personIdOf("桜沢"))?.videoIds)
        assertEquals(listOf("jpvideo2"), repeated.person(personIdOf("桜澤"))?.videoIds)
    }

    @Test
    fun `Avbase identity keeps a proven card and separates another actor with the same name`() {
        val prior = PeopleIndex(listOf(Person("saved", "同名", videoIds = listOf("d1"))), updated = index.updated)
        val catalog = view(base + listOf(file("d2", "QXZA-558.mp4", "qxza"), file("d3", "QXZA-559.mp4", "qxza")))
        val casts = mapOf(
            "QXZA-557" to listOf(AvbaseActor("同名", "7")),
            "QXZA-558" to listOf(AvbaseActor("同名", "7")),
            "QXZA-559" to listOf(AvbaseActor("同名", "8")),
        )
        val result = prior.growing(freshVideos(prior, catalog, rules, { null }, { null }) { casts[it].orEmpty() })
        assertEquals(setOf("d1", "d2"), result.person("saved")?.videoIds?.toSet())
        assertEquals(setOf("avbase:7"), result.person("saved")?.sourceIds)
        assertEquals(listOf("d3"), result.person(personIdOf("avbase:8"))?.videoIds)
        assertEquals("同名", result.person(personIdOf("avbase:8"))?.name)
        val next = view(base + file("later", "QXZA-560.mp4", "qxza"))
        val renamed = result.growing(freshVideos(result, next, rules, { null }, { null }) { listOf(AvbaseActor("别名", "7")) })
        assertEquals("saved", renamed.withVideo("later")?.id)
        assertTrue("别名" in renamed.person("saved")!!.also)
    }

    @Test
    fun `a known alias keeps the original card when the new video first gets an AvBase id`() {
        val old = Person("saved", "中文名", avatarHash = "avatar", videoIds = listOf("d1"), also = listOf("原かな"))
        val prior = PeopleIndex(listOf(old), updated = index.updated)
        val catalog = view(base + file("d2", "QXZA-558.mp4", "qxza"))
        val scan = scanFreshPeople(prior, catalog, rules, { null }, { null }, emptyMap()) { code ->
            if (code == "QXZA-558") listOf(AvbaseActor("原かな", "7")) else emptyList()
        }
        val result = scan.index.growing(scan.videos)
        assertEquals("saved", result.withVideo("d2")?.id)
        assertEquals(listOf("d1", "d2"), result.person("saved")?.videoIds)
        assertEquals("avatar", result.person("saved")?.avatarHash)
        assertEquals(setOf("avbase:7"), result.person("saved")?.sourceIds)
        assertNull(result.person(personIdOf("avbase:7")))
    }

    @Test
    fun `an existing generated duplicate is repaired without new videos`() {
        val id = personIdOf("avbase:7")
        val old = Person("saved", "同名", avatarHash = "avatar", videoIds = listOf("d1"))
        val duplicate = Person(id, "同名", videoIds = listOf("d2"), also = listOf("别名"), sourceIds = setOf("avbase:7"))
        val prior = PeopleIndex(listOf(old, duplicate), updated = index.updated, recent = listOf("a1", "k1"))
        val catalog = view(base + file("d2", "QXZA-558.mp4", "qxza"))
        assertEquals(listOf("QXZA-557"), historicalAvbaseCodes(prior, catalog, rules))
        fun scan(from: PeopleIndex) = scanFreshPeople(from, catalog, rules, { null }, { null }, emptyMap()) { code ->
            if (code == "QXZA-557") listOf(AvbaseActor("同名", "7")) else emptyList()
        }
        val result = scan(prior)
        assertTrue(result.videos.isEmpty())
        val person = result.index.people.single()
        assertEquals(old.id, person.id)
        assertEquals(old.avatarHash, person.avatarHash)
        assertEquals(listOf("d1", "d2"), person.videoIds)
        assertEquals(listOf("别名"), person.also)
        assertEquals(duplicate.sourceIds, person.sourceIds)
        assertEquals(prior.recent, result.index.recent)
        assertTrue(scan(result.index).index === result.index)
        assertEquals(emptyList(), historicalAvbaseCodes(result.index, catalog, rules))
        val reopened = assertNotNull(parsePeopleIndex(phoneIndexText(result.index, "{}", index.updated))).people.single()
        assertEquals(person.id, reopened.id)
        assertEquals(person.avatarHash, reopened.avatarHash)
        assertEquals(person.videoIds, reopened.videoIds)
        assertEquals(person.also, reopened.also)
        assertEquals(person.sourceIds, reopened.sourceIds)
    }

    @Test
    fun `a known alias cannot join the old card when two AvBase ids use it`() {
        val old = Person("saved", "中文名", videoIds = listOf("a1"), also = listOf("同名"))
        val prior = PeopleIndex(listOf(old), updated = index.updated)
        val catalog = view(base + file("d2", "QXZA-558.mp4", "qxza"))
        val casts = mapOf(
            "QXZA-557" to listOf(AvbaseActor("同名", "7"), AvbaseActor("同名", "8")),
            "QXZA-558" to listOf(AvbaseActor("同名", "7")),
        )
        val scan = scanFreshPeople(prior, catalog, rules, { null }, { null }, emptyMap()) { casts[it].orEmpty() }
        val result = scan.index.growing(scan.videos)
        assertEquals(emptySet(), result.person(old.id)?.sourceIds)
        assertEquals(setOf("d1", "d2"), result.person(personIdOf("avbase:7"))?.videoIds?.toSet())
        assertEquals(listOf("d1"), result.person(personIdOf("avbase:8"))?.videoIds)
    }

    @Test
    fun `what the index has is not new, and old videos only join people who are there`() {
        val old = base.map { if (it.id == "a1") it.copy(createdTime = "2026-11-20T00:00:00") else it }
        // 电脑不开时把旧视频挪进 Amy 的文件夹：Amy 在索引里，照样算进去
        assertEquals(setOf("a1", "d1", "k1"), fresh(old).map { it.row.id }.toSet())
        assertEquals(listOf("Amy"), fresh(old).single { it.row.id == "a1" }.people)
        // 旧的放在索引里没有的人的文件夹：不凭它变出一个人来（去掉了、并走了的人也就不会回来）
        val stranger = old + listOf(folder("zed", "Zed", "people"), file("z1", "z1.mp4", "zed", created = "2026-11-01T00:00:00"))
        assertTrue(fresh(stranger).none { it.row.id == "z1" })
        // 新的在新人的文件夹：照旧是个新人物
        val newcomer = old + listOf(folder("zed", "Zed", "people"), file("z2", "z2.mp4", "zed", created = "2026-12-01T09:00:00"))
        assertEquals(listOf("Zed"), fresh(newcomer).single { it.row.id == "z2" }.people)
        val listed = PeopleIndex(index.people, updated = index.updated, recent = listOf("a1", "d1"))
        assertEquals(setOf("k1"), freshVideos(listed, view(), rules, { null }, { null }).map { it.row.id }.toSet())
        assertEquals(emptyList(), freshVideos(PeopleIndex(emptyList(), updated = "odd"), view(), rules, { null }, { null }))
        assertEquals("2026-11-28", dayBefore("20261201-102155"))
    }

    @Test
    fun `someone the computer took out is not brought back by a new video`() {
        val took = PeopleIndex(index.people, updated = index.updated, edits = listOf(DoneEdit("e1", 0, EditKind.HIDE, "Zed", "", "", DoneEdit.State.OK)))
        val files = base + listOf(folder("zed", "Zed", "people"), file("z2", "z2.mp4", "zed", created = "2026-12-01T09:00:00"))
        assertEquals(emptyList(), freshVideos(took, view(files), rules, { null }, { null }).single { it.row.id == "z2" }.people)
    }

    @Test
    fun `TPDB adds performers alongside folder people without changing its existing assignments`() {
        val catalog = view(base + listOf(
            file("older", "older.mp4", "kink", size = 1_000_000, hash = "F1", created = "2026-10-01T01:00:00"),
            file("known", "known.mp4", "kink", size = 1_000_000, hash = "F2"),
            file("other", "other.mp4", "private", size = 1_000_000, hash = "F3"),
        ))
        val folders = PeopleIndex(listOf(Person("amy", "Amy", folderId = "amy")))
        val folderResult = folders.growingWestern(catalog, { if (it.id == "older") listOf("Cy") else null })
        assertEquals("amy", folderResult.person("amy")?.folderId)
        assertEquals(listOf("older"), folderResult.person(personIdOf("Cy"))?.videoIds)

        val existing = PeopleIndex(listOf(Person("saved", "Deferred", videoIds = listOf("known"))), recent = listOf("older"))
        assertEquals(listOf("older"), catalog.westernWithoutCast(existing).map { it.first.id }.toList())
        val updated = existing.growingWestern(catalog, { listOf("Cy") })
        assertEquals("saved", updated.withVideo("known")?.id)
        assertEquals(listOf("older"), updated.recent)
        assertEquals(listOf("older"), updated.person(personIdOf("Cy"))?.videoIds)
        assertNull(existing.growingWestern(catalog, { listOf("Cy") }, setOf("older")).person(personIdOf("Cy")))
    }

    @Test
    fun `videos no longer in the library are not listed, nor people left without any`() {
        val stale = PeopleIndex(
            listOf(Person("p1", "Amy", "", listOf("a1", "t1"), kinds = setOf(PersonKind.PERSON)), Person("p2", "Gone", "", listOf("t1", "lost"), kinds = setOf(PersonKind.PERSON))),
            updated = "20261201-000000", recent = listOf("a1", "t1"), subtitled = setOf("t1", "a1"),
            files = mapOf("a1" to IndexedVideo("a1.mp4", 1, "", ""), "t1" to IndexedVideo("t.mp4", 1, "", "")),
        )
        // t1 已经在 _待删除 里，lost 不在片库里
        val shown = stale.present(view())
        assertEquals(listOf("a1"), shown.person("p1")?.videoIds)
        assertNull(shown.person("p2"))
        assertEquals(listOf("a1"), shown.recent)
        assertEquals(setOf("a1"), shown.files.keys)
        assertEquals(setOf("a1"), shown.subtitled)
        // 目录还没列出来：不动
        assertTrue(stale.present(CatalogView(emptyMap())) === stale)
    }

    @Test
    fun `they are added to the people who are there, or become new ones`() {
        val grown = index.growing(fresh())
        assertEquals(listOf("old1", "a1", "old2"), grown.person("p1")?.videoIds)
        assertEquals("2026-12-01T10:00:00", grown.person("p1")?.latest)
        assertEquals(listOf("b1", "d1"), grown.person(personIdOf("Bea"))?.videoIds)
        assertEquals("改过的名字", grown.person(personIdOf("Bea"))?.name)
        assertEquals(listOf("d1"), grown.person(personIdOf("New"))?.videoIds)
        assertEquals(listOf("k1", "d1", "a1", "r1"), grown.recent)
        assertEquals(setOf("old1", "d1"), grown.subtitled)
        assertTrue(index.growing(emptyList()) === index)
    }

    @Test
    fun `a person id is the one the computer makes`() {
        assertEquals("p" + java.security.MessageDigest.getInstance("SHA-1").digest("张三".toByteArray()).joinToString("") { "%02x".format(it) }.take(16), personIdOf("张三"))
    }

    // --- 查重 ---

    private fun dup(vararg more: FileStat) = findDuplicates(view(base + more), rules)

    @Test
    fun `identical files keep the one with subtitles, then the older one`() {
        val found = dup(
            file("x1", "x.mp4", "amy", 5_000, "HH", "2026-01-01"), file("x2", "x-copy.mp4", "kink", 5_000, "HH", "2025-01-01"),
            file("x2s", "x-copy.zh.srt", "kink"), file("y1", "y.mp4", "amy", 5_000, "HH2"), file("y2", "y.mp4", "kink", 6_000, "HH2"),
        )
        assertEquals(listOf("x2"), found.same.map { it.keep.row.id })
        assertEquals(listOf("x1"), found.same.single().extra.map { it.row.id })
        assertEquals(5_000, found.extraBytes)
        assertEquals(emptyList(), found.unclear.map { it.code })
    }

    @Test
    fun `subtitles go along, those of a longer name do not`() {
        val found = dup(file("x1", "x.mp4", "amy", 5_000, "HH", "2026-01-01"), file("x2", "x.mp4", "kink", 5_000, "HH", "2025-01-01"), file("x3", "x.b.mp4", "kink", 9, "Q"),
            file("s1", "x.en.srt", "kink"), file("s2", "x.b.en.srt", "kink"))
        val group = found.same.single()
        assertEquals("x2", group.keep.row.id)
        assertEquals(listOf("x1" to "/_待删除/重复/按人物/Amy"), movesOf(group.extra.single()))
        assertEquals(listOf("s1"), group.keep.subtitles.map { it.first.id })
        assertTrue(movesOf(group.keep).all { duplicateMayPutInto(it.second) })
        for (path in listOf("/_待删除", "/按人物/Amy", "/_待删除/重复", "/_待删除/重复/私人文件", "/")) assertFalse(duplicateMayPutInto(path), path)
    }

    @Test
    fun `the same part with other contents is asked about`() {
        val found = dup(file("d2", "hhd800.com@qxza-557-C.mp4", "qxza", 9_000, "ZZ"), file("d3", "QXZA-557-B.mp4", "qxza", 9_000, "ZY"))
        assertTrue(found.same.isEmpty(), "Different parts must not be treated as metadata duplicates")
        assertEquals(listOf("QXZA-557" to 0), found.unclear.map { it.code to it.part })
        assertEquals(setOf("d1", "d2"), found.unclear.single().copies.map { it.row.id }.toSet())
    }

    @Test
    fun `matching metadata can group the same known part but not another code`() {
        val found = dup(
            file("x1", "QXZB-123.mp4", "qxza", 9_000, "XX"),
            file("x2", "QXZB-123-C.mp4", "qxza", 9_000, "XY"),
            file("x3", "QXZC-123.mp4", "qxza", 9_000, "XZ"),
            file("x4", "QXZB-123-B.mp4", "qxza", 9_000, "XA"),
        )
        val group = found.same.single()
        assertEquals(setOf("x1", "x2"), (listOf(group.keep) + group.extra).map { it.row.id }.toSet())
    }

    @Test
    fun `versions that were kept on purpose are not asked about again`() {
        assertEquals(emptyList(), dup(file("d2", "QXZA-557 [多版本-1].mp4", "qxza", 9_000, "ZZ")).unclear)
        assertEquals(1, dup(file("d2", "QXZA-557 [多版本-1].mp4", "qxza", 9_000, "ZZ"), file("d3", "QXZA-557-C.mp4", "qxza", 8_000, "ZY")).unclear.size)
    }

    // --- 查资料 ---

    @Test
    fun `the cast and the cover come from the page of that code`() {
        val page = """<script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"works":[
            {"work_id":"ABC-1","actors":[{"name":"X"}]},
            {"work_id":"qxza557","products":[{"image_url":"https://evil.test/a.jpg"},{"image_url":"https://pics.dmm.co.jp/a/b.jpg"}],
             "actors":[{"id":1,"name":"甲","talent":{"id":9}},{"id":2,"name":"甲","talent":{"id":9}},{"id":3,"name":"乙"},{"name":""}]}]}}}</script>"""
        val work = assertNotNull(Avbase.parseWork(page, "QXZA-557"))
        assertEquals(listOf("甲", "乙"), work.actors)
        assertEquals(listOf("9", null), work.cast?.map { it.talentId })
        assertEquals("https://pics.dmm.co.jp/a/b.jpg", work.cover)
        for (bad in listOf("", "__NEXT_DATA__", """<script id="__NEXT_DATA__">{}</script>""", page.replace("qxza557", "qxza558"))) assertNull(Avbase.parseWork(bad, "QXZA-557"))
    }

    private class Web(val pages: MutableList<String> = mutableListOf(), var broken: Boolean = false) : ViewerWeb {
        val asked = mutableListOf<String>()
        override suspend fun page(url: String): String {
            asked += url
            if (broken) error("offline")
            return pages.removeAt(0)
        }
        override suspend fun picture(url: String): ByteArray = ByteArray(0)
        override suspend fun part(url: String, start: Long, length: Int): ByteArray = ByteArray(length)
        override suspend fun ask(url: String, key: String, body: String): String {
            asked += "$url $body"
            return pages.removeAt(0)
        }
    }

    @Test
    fun `a code is looked up once, a failure is not remembered`() = runBlocking {
        var now = 0L
        val web = Web(mutableListOf("""x __NEXT_DATA__>{"props":{"pageProps":{"works":[{"work_id":"QXZA-557","actors":[{"name":"甲"}]}]}}}</script>""", "nothing", "nothing"))
        val memory = Memory()
        val avbase = Avbase(memory, web, { now }, gap = 0)
        assertEquals(listOf("甲"), avbase.work("QXZA-557")?.actors)
        assertEquals(listOf("甲"), Avbase(memory, web, { now }, gap = 0).work("QXZA-557")?.actors)
        assertEquals(1, web.asked.size)
        web.broken = true
        assertNull(avbase.work("ABC-1"))
        web.broken = false
        assertEquals(false, avbase.work("ABC-1")?.found)
        assertEquals(false, avbase.work("ABC-1")?.found)
        now += 8L * 24 * 3600 * 1000
        avbase.work("ABC-1")
        assertEquals(4, web.asked.size)
    }

    @Test
    fun `legacy cached names can be upgraded without losing the old result`() = runBlocking {
        val memory = Memory()
        memory.write("avbase.json", """{"QXZA-557":{"actors":["旧名"],"found":true}}""")
        val page = """x __NEXT_DATA__>{"props":{"pageProps":{"works":[{"work_id":"QXZA-557","actors":[{"name":"新名","talent":{"id":43}}]}]}}}</script>"""
        val avbase = Avbase(memory, Web(mutableListOf(page)), { 100L }, gap = 0)
        assertEquals(listOf("旧名"), avbase.known("QXZA-557")?.actors)
        assertTrue(avbase.needsIdentity("QXZA-557"))
        assertEquals(listOf(AvbaseActor("新名", "43")), avbase.work("QXZA-557", refreshIdentity = true)?.cast)
        assertFalse(avbase.needsIdentity("QXZA-557"))
    }

    @Test
    fun `only fingerprints are sent to TPDB, and answers that disagree are not used`() = runBlocking {
        val h1 = "0".repeat(15) + "1"
        val h2 = "0".repeat(15) + "2"
        fun scene(vararg who: Pair<String, String>) = """{"id":"1","performers":[${who.joinToString(",") { """{"as":null,"performer":{"name":"${it.first}","gender":"${it.second}","images":[{"url":"https://cdn.theporndb.net/${it.first}.jpg"}]}}""" }}]}"""
        val web = Web(mutableListOf("""{"data":{"findScenesBySceneFingerprints":[[${scene("Ann" to "FEMALE", "Bob" to "MALE")}],[${scene("Ann" to "FEMALE")},${scene("Cy" to "FEMALE")}]]}}"""))
        val found = Tpdb(web) { "SECRET" }.byHash(listOf(h1, h2, "bad name.mp4"))
        assertEquals(listOf("Ann"), found.getValue(h1).map { it.name })
        assertEquals("https://cdn.theporndb.net/Ann.jpg", found.getValue(h1).single().image)
        assertFalse(h2 in found)
        assertTrue("bad name" !in web.asked.single() && "SECRET" !in web.asked.single())
        assertEquals(emptyMap(), Tpdb(web) { null }.byHash(listOf(h1)))
        assertFalse(Tpdb(web) { "" }.ready)
    }

    @Test
    fun `TPDB errors and invalid results are different from a successful miss`() = runBlocking {
        val responses = mutableListOf(
            """{"errors":[{"message":"Unauthenticated"}],"data":null}""",
            """{"data":{"findScenesBySceneFingerprints":[null]}}""",
            """{"data":{"findScenesBySceneFingerprints":[[]]}}""",
        )
        val tpdb = Tpdb(Web(responses)) { "SECRET" }
        val hashes = listOf("0000000000000001")
        assertFailsWith<TpdbFailure> { tpdb.byHash(hashes) }
        assertFailsWith<TpdbFailure> { tpdb.byHash(hashes) }
        assertTrue(tpdb.byHash(hashes).isEmpty())
    }

    @Test
    fun `the fingerprint is the one Stash uses`() {
        assertEquals("00000000000f4240", Tpdb.oshash(1_000_000, ByteArray(Tpdb.CHUNK), ByteArray(Tpdb.CHUNK)))
        val head = ByteArray(Tpdb.CHUNK) { it.toByte() }
        val expected = run {
            var total = 1_000_000L
            repeat(2) { for (i in head.indices step 8) total += java.nio.ByteBuffer.wrap(head, i, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).long }
            "%016x".format(total)
        }
        assertEquals(expected, Tpdb.oshash(1_000_000, head, head))
        assertEquals("", Tpdb.oshash(1_000_000, head, ByteArray(8)))
    }

    @Test
    fun `pictures only come from places we know`() {
        for (url in listOf("https://pics.dmm.co.jp/a.jpg", "https://cdn.theporndb.net/x/y.jpg")) assertTrue(pictureAllowed(url), url)
        for (url in listOf("http://pics.dmm.co.jp/a.jpg", "https://pics.dmm.co.jp.evil.test/a.jpg", "https://eviltheporndb.net/a.jpg", "https://pics.dmm.co.jp/now_printing.jpg", "", "https://u@pics.dmm.co.jp/a.jpg", "https://cdn.theporndb.net:444/a")) {
            assertFalse(pictureAllowed(url), url)
        }
    }
}
