package dev.piko.shared.viewer

import dev.piko.shared.data.DriveAppearancePrefs
import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.data.ThumbnailClarity
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.PikPakException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 看片版自己的数据：人物的排法、观看记录、手机上存着的索引、诊断里没有名字。 */
class ViewerDataTest {
    private class Memory : PikoCacheStore {
        val files = mutableMapOf<String, String>()
        var broken = false
        override suspend fun read(key: String): String? = files[key]
        override suspend fun write(key: String, value: String) {
            if (broken) throw IOException("full")
            files[key] = value
        }
    }

    private fun person(id: String, name: String, videos: Int = 1, latest: String = "", vararg kinds: PersonKind) =
        Person(id, name, videoIds = List(videos) { "$id-$it" }, latest = latest, kinds = kinds.toSet().ifEmpty { setOf(PersonKind.OTHER) })

    private fun video(id: String, name: String = "$id.mp4", time: String = "") =
        FileStat(kind = "drive#file", id = id, name = name, size = "10", modifiedTime = time, mimeType = "video/mp4")

    // --- 人物墙 ---

    private val people = listOf(
        person("a", "甲 Ann", 3, "2026-01-01", PersonKind.PERSON),
        person("b", "乙", 9, "2026-03-01", PersonKind.CODE, PersonKind.PERSON),
        person("c", "Cy·Doe", 1, "2026-02-01", PersonKind.WESTERN),
    )

    @Test
    fun `people are sorted the way that was chosen`() {
        assertEquals(listOf("b", "c", "a"), arrangePeople(people, sort = PeopleSort.LATEST).map { it.id })
        assertEquals(listOf("b", "a", "c"), arrangePeople(people, sort = PeopleSort.COUNT).map { it.id })
        assertEquals(listOf("c", "b", "a"), arrangePeople(people, sort = PeopleSort.NAME).map { it.id })
    }

    @Test
    fun `favourites come first, inside them the same order`() {
        assertEquals(listOf("c", "a", "b"), arrangePeople(people, favourites = setOf("a", "c", "gone")).map { it.id })
    }

    @Test
    fun `one person can be in two categories`() {
        assertEquals(setOf("a", "b"), arrangePeople(people, kind = PersonKind.PERSON).map { it.id }.toSet())
        assertEquals(listOf("b"), arrangePeople(people, kind = PersonKind.CODE).map { it.id })
        assertEquals(emptyList(), arrangePeople(people, kind = PersonKind.UNNAMED))
    }

    @Test
    fun `the search does not care about case, spaces or dots`() {
        for (query in listOf("cydoe", "CY DOE", "y·d")) assertEquals(listOf("c"), arrangePeople(people, query).map { it.id }, query)
        assertEquals(listOf("a"), arrangePeople(people, " ann ").map { it.id })
        assertEquals(3, arrangePeople(people, "  ").size)
    }

    @Test
    fun `videos are sorted and filtered`() {
        val videos = listOf(video("1", "b.mp4", "2026-01-01"), video("2", "A.mp4", "2026-03-01"), video("3", "c.mp4", "2026-02-01"))
        assertEquals(listOf("2", "3", "1"), arrangeVideos(videos).map { it.id })
        assertEquals(listOf("1", "3", "2"), arrangeVideos(videos, VideoSort.OLD).map { it.id })
        assertEquals(listOf("2", "1", "3"), arrangeVideos(videos, VideoSort.NAME).map { it.id })
        assertEquals(listOf("3", "1"), arrangeVideos(videos, onlyUnwatched = true) { it == "2" }.map { it.id })
        val sized = listOf(video("1").copy(size = "5"), video("2").copy(size = "900"), video("3").copy(size = "40"))
        assertEquals(listOf("2", "3", "1"), arrangeVideos(sized, VideoSort.LARGE).map { it.id })
        assertEquals(listOf("1", "3", "2"), arrangeVideos(sized, VideoSort.SMALL).map { it.id })
        val moved = listOf(video("1", "a", "2026-09-09").copy(createdTime = "2026-01-01"), video("2", "b", "2026-02-02").copy(createdTime = "2026-02-02"))
        assertEquals(listOf("2", "1"), arrangeVideos(moved).map { it.id }, "移动过的不该跑到最前")
        assertEquals(listOf("1"), arrangeVideos(videos, onlySubtitled = true, subtitled = setOf("1")).map { it.id })
        assertEquals(3, arrangeVideos(videos, onlySubtitled = true, subtitled = null).size)
    }

    // --- 索引 ---

    private fun index(people: String = "a", extra: String = "") =
        """{"version":1,"updated":"2026-11-30 03:00","people":[{"id":"$people","name":"甲","kinds":["person","new-kind"],"latest":"2026","videos":["v1","v2"]}]$extra}"""

    @Test
    fun `new fields are read and missing ones are fine`() {
        val full = parsePeopleIndex(index(extra = ""","recent":["v2","",3,"v2","v1"],"subtitled":["v1"]"""))!!
        assertEquals(listOf("v2", "v1"), full.recent)
        assertEquals(setOf("v1"), full.subtitled)
        assertEquals(setOf(PersonKind.PERSON), full.people.single().kinds)
        assertEquals("a", full.withVideo("v2")?.id)
        assertEquals("2026-11-30 03:00", full.updatedText)
        assertEquals("2026-11-30 03:05", PeopleIndex(emptyList(), updated = "20261130-030500").updatedText)
        val old = parsePeopleIndex("""{"version":1,"people":[{"id":"a","name":"甲","videos":["v"]}]}""")!!
        assertEquals(setOf(PersonKind.OTHER), old.people.single().kinds)
        assertTrue(old.kinds.isEmpty() && old.recent.isEmpty() && old.subtitled == null)
    }

    private val hash = "0123456789ABCDEF0123456789ABCDEF01234567"
    private val listed = index(extra = ""","recent":["v1"],"ops":["name","hide"],"edits":[],"files":{"v1":["片 1.mp4",1234,"2026-11-30T01:02:03","$hash"],"v2":["x"],"v3":"odd"}""")

    @Test
    fun `videos written in the index are shown without asking the drive`() {
        val read = parsePeopleIndex(listed)!!
        assertEquals(setOf("v1"), read.files.keys)
        val file = read.file("v1")!!
        assertEquals("片 1.mp4" to 1234L, file.name to file.sizeBytes)
        assertEquals("2026-11-30T01:02:03" to hash, file.createdTime to file.hash)
        assertTrue(file.thumbnailLink.startsWith("https://") && hash in file.thumbnailLink && !file.isFolder && !file.trashed)
        assertEquals(null, read.file("v2"))
        assertTrue(read.can(EditKind.HIDE) && !read.can(EditKind.JOIN))
        assertFalse(parsePeopleIndex(index())!!.can(EditKind.HIDE), "旧的程序不认得")
        val changed = read.changed(people = emptyList())
        assertTrue(changed.files.keys == read.files.keys && changed.ops == read.ops && changed.edits == read.edits)
    }

    @Test
    fun `cached generation opens before workers and skips only complete video lookups`() = runBlocking {
        val name = "people-20261212-120000.json"
        val cache = Memory()
        val drive = Drive()
        val people = store(cache, drive)
        cache.files[PeopleStore.indexKey("me")] = "$name\n" + listed.replace("[\"v1\",\"v2\"]", "[\"v1\"]")
        people.preload("me", emptyList(), emptySet())
        val person = people.state.value.index!!.person("a")!!
        assertTrue(drive.asked.isEmpty())
        assertEquals(0L, people.state.value.checkedAt)
        assertEquals(listOf("v1"), people.knownVideos(person)?.map { it.id })
        assertFalse(people.needsCheck(person))
        people.open("me")
        assertEquals(listOf(name), drive.asked)
        people.preload("other", emptyList(), emptySet())
        assertTrue(people.state.value.index == null)
        drive.answer = { loaded(name, index()) }
        people.open("other")
        assertTrue(people.needsCheck(people.state.value.index!!.person("a")!!))
    }

    @Test
    fun `a person's page opens from the index and asks the drive at most every ten minutes`() = runBlocking {
        var now = 1_000_000_000L
        val one = listed.replace("[\"v1\",\"v2\"]", "[\"v1\"]")
        val drive = Drive().apply { answer = { loaded(text = one) } }
        val people = store(Memory(), drive) { now }
        people.open("me@x")
        val person = people.state.value.index!!.person("a")!!
        assertEquals(listOf("v1"), people.knownVideos(person)?.map { it.id })
        assertTrue(people.needsCheck(person))
        people.freshVideos(person)
        assertFalse(people.needsCheck(person))
        now += 11 * 60_000
        assertTrue(people.needsCheck(person))
        people.loadCovers()
        assertEquals(emptyList(), drive.fetched, "索引里写着指纹的封面不用问")
    }

    @Test
    fun `one batch of covers that fails does not lose the others`() = runBlocking {
        val many = (1..150).joinToString(",") { """{"id":"p$it","name":"n$it","videos":["v$it"]}""" }
        val problems = mutableListOf<LoadProblem>()
        var calls = 0
        val people = PeopleStore(
            cache = Memory(),
            now = { 1_000_000_000 },
            load = { loaded(text = """{"version":1,"updated":"x","people":[$many]}""") },
            videos = { emptyList() },
            files = { ids -> if (++calls == 1) throw IOException("slow") else ids.map { video(it).copy(thumbnailLink = "https://t/$it") } },
            onProblem = { problems += it },
        )
        people.open("me@x")
        people.loadCovers()
        assertEquals(50, people.coverLinks.value.size)
        assertEquals(listOf(LoadProblem.OFFLINE), problems)
        people.loadCovers()
        assertEquals(150, people.coverLinks.value.size, "没问到的那批下次再问")
    }

    // --- 移到待删除 ---

    private fun viewer(kept: Memory, people: String, moveAway: suspend (List<String>) -> Result<Unit>, now: () -> Long = { 1_800_000_000_000 }): ViewerData {
        val cache = Memory()
        cache.files[PeopleStore.indexKey("me")] = "people-1.json\n$people"
        return ViewerData(cache, kept, CoroutineScope(Dispatchers.Unconfined), client = { null }, repository = { error("no") }, now = now, moveAway = moveAway)
    }

    private val two = """{"version":1,"updated":"2026","people":[{"id":"a","name":"甲","videos":["v1","v2"]},{"id":"b","name":"乙","videos":["v2","v3"]}],"recent":["v1","v3"]}"""

    private fun shown(data: ViewerData) = data.people.state.value.index!!.let { it.people.associate { p -> p.id to p.videoIds } to it.recent }

    @Test
    fun `what was moved away is no longer listed, also after a restart`() = runBlocking {
        val kept = Memory()
        val asked = mutableListOf<List<String>>()
        val data = viewer(kept, two, { asked += it; Result.success(Unit) })
        data.open("me")
        data.people.open("me")
        val result = data.remove(listOf("v1", "v2", "v1"))
        assertEquals(Triple(2, 0, null), Triple(result.moved, result.left, result.problem))
        assertEquals(listOf(listOf("v1", "v2")), asked)
        assertEquals(mapOf("b" to listOf("v3")) to listOf("v3"), shown(data))
        val again = viewer(kept, two, { Result.success(Unit) })
        again.open("me")
        again.people.open("me")
        assertEquals(mapOf("b" to listOf("v3")) to listOf("v3"), shown(again))
        again.gone.settle(parsePeopleIndex("""{"version":1,"people":[{"id":"b","name":"乙","videos":["v2"]}]}""")!!)
        assertEquals(setOf("v2"), again.gone.flow.value.keys, "索引里已经没有的不再记")
        val later = viewer(kept, two, { Result.success(Unit) }, now = { 1_800_000_000_000 + 4L * 24 * 3600 * 1000 })
        later.open("me")
        assertTrue(later.gone.flow.value.isEmpty(), "太久的不再藏着")
    }

    @Test
    fun `what is being moved away is not listed while waiting and comes back when it fails`() = runBlocking {
        var during: Any? = null
        lateinit var data: ViewerData
        data = viewer(Memory(), two, {
            during = shown(data)
            Result.failure(ViewOnlyException("没有删除：测试"))
        })
        data.open("me")
        data.people.open("me")
        val before = shown(data)
        data.remove(listOf("v1", "v2"))
        assertEquals<Any?>(mapOf("b" to listOf("v3")) to listOf("v3"), during)
        assertEquals(before, shown(data))
        assertTrue(data.gone.flow.value.isEmpty())
    }

    @Test
    fun `a removed video is hidden at once even while the index is loading`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var loads = 0
        val people = PeopleStore(
            cache = Memory(),
            now = { 1_000_000_000L + loads },
            load = {
                if (++loads > 1) gate.await()
                LoadedPeople(PeopleIndex(listOf(Person("a", "Amy", "", listOf("a1", "a2"), kinds = setOf(PersonKind.PERSON)))), "people-$loads.json", "raw")
            },
            videos = { emptyList() },
        )
        people.open("me")
        val loading = launch { people.open("me", force = true) }
        while (!people.state.value.refreshing) kotlinx.coroutines.yield()
        // 还在下索引
        kotlinx.coroutines.withTimeout(2_000) { people.dropped(setOf("a1")) }
        assertEquals(listOf("a2"), people.state.value.index!!.people.single().videoIds)
        assertTrue(people.state.value.refreshing)
        gate.complete(Unit)
        loading.join()
        // 新的一份来了也还是不列
        assertEquals(listOf("a2"), people.state.value.index!!.people.single().videoIds)
        assertEquals("people-2.json", people.state.value.fileName)
    }

    @Test
    fun `moving away goes in batches and stops at the first failure`() = runBlocking {
        val many = (1..120).joinToString(",") { "\"v$it\"" }
        var calls = 0
        val data = viewer(Memory(), """{"version":1,"people":[{"id":"a","name":"甲","videos":[$many]}]}""", {
            if (++calls == 2) Result.failure(ViewOnlyException("没有删除：测试")) else Result.success(Unit)
        })
        data.open("me")
        data.people.open("me")
        val result = data.remove((1..120).map { "v$it" })
        assertEquals(listOf<Any?>(50, 70, "没有删除：测试"), listOf<Any?>(result.moved, result.left, result.problem))
        assertEquals(2, calls)
        assertEquals(70, data.people.state.value.index!!.people.single().videoIds.size)
    }

    @Test
    fun `an index from the future is told apart from a broken one`() {
        assertTrue(isNewerIndex("""{"version":2,"people":[]}"""))
        for (text in listOf("", "x", """{"version":1}""", """{"people":[]}""")) assertFalse(isNewerIndex(text), text)
    }

    // --- 手机上存着的 ---

    private class Drive {
        var answer: () -> LoadedPeople? = { null }
        val asked = mutableListOf<String>()
        val fetched = mutableListOf<List<String>>()
    }

    private fun store(cache: Memory, drive: Drive, problems: MutableList<LoadProblem> = mutableListOf(), clock: () -> Long = { 1_000_000_000 }) = PeopleStore(
        cache = cache,
        now = clock,
        load = { drive.asked += it; drive.answer() },
        videos = { listOf(video("v1")) },
        files = { ids -> drive.fetched += ids; ids.filter { it != "gone" }.map { video(it).copy(thumbnailLink = "https://t/$it") } },
        onProblem = { problems += it },
    )

    private fun loaded(name: String = "people-1.json", text: String = index()) = LoadedPeople(parsePeopleIndex(text)!!, name, text)

    @Test
    fun `the saved index is shown at once and the drive is asked only for a newer one`() = runBlocking {
        val cache = Memory()
        val drive = Drive().apply { answer = { loaded() } }
        store(cache, drive).open("me@x")
        val again = store(cache, drive.apply { answer = { null } })
        again.open("me@x")
        assertEquals(listOf("", "people-1.json"), drive.asked)
        assertEquals("甲", again.state.value.index?.people?.single()?.name)
        assertTrue(again.state.value.checkedAt > 0 && again.state.value.problem == null)
        assertTrue(cache.files.keys.none { "me" in it && "x" in it }, "文件名里不写账号")
    }

    @Test
    fun `without a network the saved index stays and the reason is shown`() = runBlocking {
        val cache = Memory()
        val drive = Drive().apply { answer = { loaded() } }
        store(cache, drive).open("me")
        val problems = mutableListOf<LoadProblem>()
        val offline = store(cache, drive.apply { answer = { throw IOException("no") } }, problems)
        offline.open("me")
        assertEquals(1, offline.state.value.index?.people?.size)
        assertEquals(LoadProblem.OFFLINE, offline.state.value.problem)
        assertEquals(listOf(LoadProblem.OFFLINE), problems)
        assertFalse(offline.state.value.refreshing)
    }

    @Test
    fun `an unreadable or missing index never replaces a good one`() = runBlocking {
        val cache = Memory()
        val drive = Drive().apply { answer = { loaded() } }
        val store = store(cache, drive)
        store.open("me")
        val folders = PeopleIndex(listOf(Person("f", "文件夹", folderId = "f")))
        for (problem in listOf(LoadProblem.NO_INDEX, LoadProblem.BAD_INDEX, LoadProblem.NEWER_INDEX)) {
            drive.answer = { LoadedPeople(folders, problem = problem) }
            store.open("me", force = true)
            assertEquals("a", store.state.value.index?.people?.single()?.id)
            assertEquals(problem, store.state.value.problem)
        }
    }

    @Test
    fun `folders are shown until there is an index`() = runBlocking {
        val drive = Drive().apply { answer = { LoadedPeople(PeopleIndex(listOf(Person("f", "文件夹", folderId = "f"))), problem = LoadProblem.NO_INDEX) } }
        val cache = Memory()
        val store = store(cache, drive)
        store.open("me")
        assertTrue(store.state.value.index!!.fromFolders && cache.files.isEmpty())
        drive.answer = { loaded() }
        store.open("me", force = true)
        assertEquals(listOf("", ""), drive.asked)
        assertFalse(store.state.value.index!!.fromFolders)
        assertNull(store.state.value.problem)
    }

    @Test
    fun `local performer results do not go into the published index`() = runBlocking {
        val drive = Drive().apply { answer = { loaded() } }
        val store = store(Memory(), drive)
        store.open("me")
        val extra = Person("tpdb", "出演者", videoIds = listOf("west1"))
        store.grow(local = { it.changed(people = it.people + extra) }) { it }
        assertEquals(extra, store.state.value.index?.withVideo("west1"))
        assertNotNull(store.grown())
        assertNull(store.grown()?.withVideo("west1"))
    }

    @Test
    fun `it is not asked again within ten minutes unless told to`() = runBlocking {
        var now = 1_000_000_000L
        val drive = Drive().apply { answer = { loaded() } }
        val store = store(Memory(), drive, clock = { now })
        store.open("me")
        drive.answer = { null }
        now += 9 * 60_000
        store.open("me")
        assertEquals(1, drive.asked.size)
        store.open("me", force = true)
        now += 11 * 60_000
        store.open("me")
        assertEquals(3, drive.asked.size)
    }

    @Test
    fun `another account starts from its own copy`() = runBlocking {
        val drive = Drive().apply { answer = { loaded() } }
        val store = store(Memory(), drive)
        store.open("one")
        drive.answer = { throw IOException("no") }
        store.open("two")
        assertNull(store.state.value.index)
        assertEquals(LoadProblem.OFFLINE, store.state.value.problem)
    }

    @Test
    fun `a full phone does not stop anything`() = runBlocking {
        val cache = Memory().apply { broken = true }
        val store = store(cache, Drive().apply { answer = { loaded() } })
        store.open("me")
        assertEquals(1, store.state.value.index?.people?.size)
        assertEquals(1, store.freshVideos(store.state.value.index!!.people.single()).size)
    }

    @Test
    fun `the videos of a person are kept on the phone`() = runBlocking {
        val cache = Memory()
        val store = store(cache, Drive().apply { answer = { loaded() } })
        store.open("me")
        val person = store.state.value.index!!.people.single()
        assertNull(store.savedVideos(person))
        store.freshVideos(person)
        assertEquals(listOf("v1"), store.savedVideos(person)?.map { it.id })
        cache.files.keys.filter { it.startsWith("videos-") }.forEach { cache.files[it] = "junk" }
        assertNull(store.savedVideos(person))
    }

    @Test
    fun `people without a portrait borrow the newest picture, asked for once`() = runBlocking {
        val text = """{"version":1,"people":[{"id":"a","name":"甲","videos":["v1"]},{"id":"b","name":"乙","videos":["gone"]},
            {"id":"c","name":"丙","avatar":"G","videos":["v3"]},{"id":"d","name":"丁","videos":["v4"]}],"posters":{"v4":"P"}}"""
        val cache = Memory()
        val drive = Drive().apply { answer = { loaded(text = text) } }
        val store = store(cache, drive)
        store.open("me")
        store.loadCovers()
        store.loadCovers()
        assertEquals(listOf(listOf("v1", "gone")), drive.fetched)
        assertEquals(mapOf("v1" to "https://t/v1"), store.coverLinks.value)
        val again = store(cache, drive.apply { answer = { null } })
        again.open("me")
        assertEquals(mapOf("v1" to "https://t/v1"), again.coverLinks.value)
    }

    // --- 观看记录 ---

    @Test
    fun `what counts as finished and as worth resuming`() {
        fun at(position: Long, duration: Long) = Watched("v", "v", 0, position, duration)
        val hour = 3_600_000L
        assertTrue(at(hour - 50_000, hour).finished && at((hour * 0.96).toLong(), hour).finished)
        assertFalse(at(hour / 2, hour).finished)
        assertFalse(at(31_000, 90_000).finished, "短片不能因为剩不到一分钟就算看完")
        assertTrue(at(hour / 2, hour).resumable)
        assertFalse(at(20_000, hour).resumable || at(hour, hour).resumable)
    }

    @Test
    fun `the history keeps the last position, newest first, and survives a restart`() = runBlocking {
        val store = Memory()
        var now = 1L
        val history = WatchHistory(store, CoroutineScope(Dispatchers.Unconfined)) { now }
        history.open("me")
        history.playingFrom("p", listOf("v1"))
        history.record("v1", "一.mp4", 100_000, 1_000_000, last = true)
        now = 2
        history.record("v2", "二.mp4", 200_000, 1_000_000, last = true)
        now = 3
        history.record("v1", "一.mp4", 300_000, 1_000_000, last = true)
        assertEquals(listOf("v1" to 300_000L, "v2" to 200_000L), history.flow.value.map { it.fileId to it.position })
        assertEquals(listOf("p", ""), history.flow.value.map { it.person })
        val again = WatchHistory(store, CoroutineScope(Dispatchers.Unconfined)) { now }
        again.open("me")
        assertEquals(history.flow.value, again.flow.value)
        again.open("other")
        assertTrue(again.flow.value.isEmpty())
        history.forget("v1")
        assertEquals(listOf("v2"), history.flow.value.map { it.fileId })
        history.clear()
        assertEquals(emptyList(), parseHistory(store.files.getValue(WatchHistory.key("me"))))
    }

    @Test
    fun `nothing is recorded before an account is open or for a glance`() = runBlocking {
        val history = WatchHistory(Memory(), CoroutineScope(Dispatchers.Unconfined)) { 1 }
        history.record("v", "v", 100_000, 1_000_000, last = true)
        history.open("me")
        history.record("v", "v", 2_000, 1_000_000, last = true)
        history.record("", "v", 100_000, 1_000_000, last = true)
        history.record("v", "v", 100_000, 0, last = true)
        assertTrue(history.flow.value.isEmpty())
    }

    @Test
    fun `the history does not grow without end and is not written every time`() = runBlocking {
        val store = Memory()
        var now = 1_000_000L
        val history = WatchHistory(store, CoroutineScope(Dispatchers.Unconfined)) { now }
        history.open("me")
        repeat(WatchHistory.MAX + 20) { history.record("v$it", "v", 100_000, 1_000_000, last = true) }
        assertEquals(WatchHistory.MAX, history.flow.value.size)
        val before = store.files.getValue(WatchHistory.key("me"))
        now += 1
        history.record("new", "v", 100_000, 1_000_000, last = false)
        assertEquals(before, store.files.getValue(WatchHistory.key("me")))
        now += 20_000
        history.record("new", "v", 110_000, 1_000_000, last = false)
        assertTrue(before != store.files.getValue(WatchHistory.key("me")))
    }

    @Test
    fun `a broken history file is an empty history`() {
        for (text in listOf("", "x", "[]", """{"items":3}""", """{"items":[1,{"id":"a"},{"id":"","at":1,"position":1,"duration":2}]}""")) {
            assertEquals(emptyList(), parseHistory(text), text)
        }
    }

    // --- 选择和收藏 ---

    @Test
    fun `choices survive a restart and unknown values fall back`() = runBlocking {
        val store = Memory()
        val settings = ViewerSettings(store, CoroutineScope(Dispatchers.Unconfined))
        settings.open("me")
        settings.change { it.copy(peopleSort = PeopleSort.NAME, playNext = false) }
        settings.toggleFavourite("a")
        settings.toggleFavourite("b")
        settings.toggleFavourite("a")
        val again = ViewerSettings(store, CoroutineScope(Dispatchers.Unconfined))
        again.open("me")
        assertEquals(ViewerChoices(PeopleSort.NAME, VideoSort.NEW, setOf("b"), playNext = false), again.flow.value)
        assertEquals(ViewerChoices(), parseChoices("""{"peopleSort":"?","videoSort":1,"favourites":"x"}"""))
        val changed = ViewerChoices(ownPlayer = false, scrubPreview = false)
        assertEquals(changed, parseChoices(choicesText(changed)))
        assertNull(parseChoices("x"))
    }

    // --- 封面 ---

    @Test
    fun `covers are sharp here and only here, unless data saving was chosen`() {
        val standard = DriveAppearancePrefs()
        val saving = standard.copy(thumbnailClarity = ThumbnailClarity.LOW)
        assertEquals(standard, standard.forViewer())
        ViewerMode.gate = ViewOnlyGate()
        try {
            assertEquals(ThumbnailClarity.HIGH, standard.forViewer().thumbnailClarity)
            assertEquals(saving, saving.forViewer())
        } finally {
            ViewerMode.gate = null
        }
    }

    // --- 原因和诊断 ---

    @Test
    fun `every failure has a reason`() {
        fun pikpak(status: Int?) = PikPakException(errorCode = 1, errorMessage = "secret", errorDescription = "secret", httpStatus = status)
        assertEquals(LoadProblem.BUSY, problemOf(pikpak(429)))
        assertEquals(LoadProblem.REFUSED, problemOf(pikpak(401)))
        assertEquals(LoadProblem.SERVER, problemOf(pikpak(503)))
        assertEquals(LoadProblem.UNKNOWN, problemOf(pikpak(null)))
        assertEquals(LoadProblem.OFFLINE, problemOf(IOException("x")))
        assertEquals(LoadProblem.OFFLINE, problemOf(IllegalStateException("x", IOException("y"))))
        assertEquals(LoadProblem.GONE, problemOf(LoadFailure(LoadProblem.GONE)))
        assertEquals(LoadProblem.UNKNOWN, problemOf(IllegalStateException("x")))
        assertEquals(LoadProblem.entries.size, LoadProblem.entries.map { it.code }.toSet().size)
    }

    @Test
    fun `the diagnostics have numbers and codes but no names`() = runBlocking {
        val cache = Memory()
        cache.files[PeopleStore.indexKey("me@secret")] = "people-1.json\n" + index(extra = ""","recent":["v1"],"subtitled":["v1"]""").replace("甲", "人名秘密")
        val kept = Memory()
        val data = ViewerData(cache, kept, CoroutineScope(Dispatchers.Unconfined), client = { null }, repository = { error("no") }, now = { 1_800_000_000_000 })
        data.open("me@secret")
        data.people.open("me@secret")
        data.history.record("v1", "片名秘密.mp4", 100_000, 1_000_000, last = true)
        data.settings.toggleFavourite("a")
        data.failed(IOException("https://secret"))
        val report = data.report("0.5.0", "iOS 27.3，iPhone")
        for (secret in listOf("秘密", "secret", "me@", "https", "v1")) assertFalse(secret in report, secret)
        for (wanted in listOf("0.5.0", "iOS 27.3", "人物 1", "收藏 1", "观看记录 1", "接着看 1", "最近添加 1", "有字幕 1", "开屏锁 没有", "P1", "P2", "2026-11-30 03:00")) {
            assertTrue(wanted in report, wanted)
        }
    }
}
