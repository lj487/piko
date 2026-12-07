package dev.piko.shared.viewer.plugins

import dev.piko.shared.data.PikoCacheStore
import dev.piko.shared.viewer.Person
import dev.piko.shared.viewer.PersonKind
import dev.piko.shared.viewer.imports.FakeCloud
import dev.piko.shared.viewer.imports.ImportCloud
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginsTest {
    @Test
    fun `failed upload leaves the original installed`() = runBlocking {
        val cloud = FakeCloud()
        val active = cloud.folder("/plugins")
        val old = cloud.put("/plugins/settings.json")
        assertFailsWith<IllegalStateException> {
            replacePlugin(cloud, active, "settings.json", { error("should not archive") }) { error("upload failed") }
        }
        assertEquals(listOf(old), cloud.list(active).map { it.id })
        assertTrue(cloud.calls.isEmpty())
    }

    @Test
    fun `switch failure restores the old version and an acknowledged switch archives it`() = runBlocking {
        val cloud = FakeCloud()
        val active = cloud.folder("/plugins")
        val archive = cloud.folder("/pending")
        val old = cloud.put("/plugins/settings.json")
        val staged = cloud.put("/plugins/staged.tmp")
        cloud.fail = { it == "rename settings.json" }
        assertFailsWith<IllegalStateException> {
            replacePlugin(cloud, active, "settings.json", { archive }) { staged }
        }
        assertEquals(listOf(old), cloud.list(active).map { it.id })
        assertEquals(listOf(staged), cloud.list(archive).map { it.id })

        cloud.fail = { false }
        val next = cloud.put("/plugins/next.tmp")
        val lostResponse = object : ImportCloud by cloud {
            override suspend fun rename(id: String, name: String) {
                cloud.rename(id, name)
                error("response dropped")
            }
        }
        replacePlugin(lostResponse, active, "settings.json", { archive }) { next }
        assertEquals(listOf(next), cloud.list(active).map { it.id })
        assertEquals(setOf(staged, old), cloud.list(archive).map { it.id }.toSet())
    }

    private class Memory : PikoCacheStore {
        val map = HashMap<String, String>()
        override suspend fun read(key: String): String? = map[key]
        override suspend fun write(key: String, value: String) {
            map[key] = value
        }
    }

    /** 假的网盘插件文件夹。 */
    private class Folder : PluginSource {
        val files = LinkedHashMap<String, String>()
        var reads = 0
        var versions = HashMap<String, Int>()

        fun put(name: String, text: String) {
            files[name] = text
            versions[name] = (versions[name] ?: 0) + 1
        }

        override suspend fun list(): List<FileStat> = files.map { (name, text) ->
            FileStat(kind = "drive#file", id = "id-$name", name = name, size = text.length.toString(), hash = "h-$name-${versions[name]}", modifiedTime = "2026-12-03T10:00:00")
        }

        override suspend fun read(file: FileStat): String {
            reads++
            return files.getValue(file.name)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val folder = Folder()
    private val kept = Memory()

    private fun plugins(hook: Long = 2_000) =
        ViewerPlugins(kept, RhinoScriptEngine(limitMillis = 1_500), scope, folder, { 0L }, ViewerPlugins.Limits(load = 3_000, hook = hook, run = 3_000))

    private val people = listOf(
        Person("p1", "Amy", "", listOf("v1"), kinds = setOf(PersonKind.PERSON), latest = "2026-12-01"),
        Person("p2", "Bea", "", listOf("v2", "v3", "v4"), kinds = setOf(PersonKind.CODE), latest = "2026-11-01"),
        Person("p3", "Cy", "", listOf("v5", "v6"), kinds = setOf(PersonKind.PERSON), latest = "2026-10-01"),
    )

    @AfterTest
    fun reset() {
        ViewerTuning.config = ViewerConfig()
    }

    @Test
    fun `settings files are merged by name and wrong items are reported`() = runBlocking {
        folder.put("a.json", """{"unsortedDays": 60, "recentItems": 100}""")
        folder.put("b.json", """{"recentItems": 120, "unsortedFolders": ["", "/Downloads"], "warmEveryDays": 0, "colour": "red"}""")
        folder.put("bad.json", "not json")
        val plugins = plugins().apply { open("me"); refresh(force = true) }
        assertEquals(60, ViewerTuning.config.unsortedDays)
        assertEquals(120, ViewerTuning.config.recentItems, "后面的盖前面的")
        assertEquals(listOf("", "/Downloads"), ViewerTuning.config.unsortedFolders)
        assertEquals(7, ViewerTuning.config.warmEveryDays, "超出范围的不用")
        val info = plugins.state.value.plugins.associateBy { it.name }
        assertEquals(listOf("warmEveryDays 要是 1 到 365 的整数", "不认得 colour"), info.getValue("b.json").notes)
        assertEquals("不是 JSON 对象", info.getValue("bad.json").problem)
    }

    @Test
    fun `a script runs only after it is turned on and plugins chain by name`() = runBlocking {
        folder.put("1-count.js", "function sortPeople(people) { return people.slice().sort(function (a, b) { return b.count - a.count; }).map(function (p) { return p.id; }); }")
        folder.put("2-drop.js", "function sortPeople(people) { return people.filter(function (p) { return p.name !== 'Cy'; }).map(function (p) { return p.id; }); }")
        val plugins = plugins().apply { open("me"); refresh(force = true) }
        assertNull(plugins.sortPeople(people, emptySet()), "新导入的关着")
        assertTrue(plugins.state.value.plugins.none { it.enabled })
        plugins.enable("1-count.js", true)
        assertEquals(listOf("p2", "p3", "p1"), plugins.sortPeople(people, emptySet())?.map { it.id })
        plugins.enable("2-drop.js", true)
        assertEquals(listOf("p2", "p1"), plugins.sortPeople(people, emptySet())?.map { it.id }, "前一个的结果给后一个")
        assertEquals(setOf(PluginHooks.PEOPLE), plugins.state.value.plugins.first { it.name == "1-count.js" }.hooks)
        // 打开的记在手机上，重开还在
        val again = plugins().apply { open("me") }
        assertEquals(listOf("p2", "p1"), again.sortPeople(people, emptySet())?.map { it.id })
    }

    @Test
    fun `a plugin that throws or runs too long is stopped and the list stays as it was`() = runBlocking {
        folder.put("throws.js", "function recentAdded(items) { throw new Error('坏了'); }")
        folder.put("loops.js", "function personVideos(input) { while (true) {} }")
        folder.put("wrong.js", "function sortPeople(people) { return 'not a list'; }")
        val plugins = plugins(hook = 500).apply { open("me"); refresh(force = true) }
        listOf("throws.js", "loops.js", "wrong.js").forEach { plugins.enable(it, true) }
        val item = RecentItem("v1", "a.mp4", "", "", 1, false)
        assertEquals(listOf(item), plugins.recentAdded(listOf(item)), "出错了照原样")
        val video = FileStat(kind = "drive#file", id = "v1", name = "a.mp4")
        assertEquals(listOf("v1"), plugins.personVideos(people[0], listOf(video))?.map { it.id }, "超时了照原样")
        val problems = plugins.state.value.plugins.associate { it.name to it.problem }
        assertEquals("recentAdded 出错：坏了", problems["throws.js"])
        assertTrue(problems["loops.js"].orEmpty().startsWith("超时"), problems.toString())
        plugins.sortPeople(people, emptySet())
        assertEquals("sortPeople 回的格式不对", plugins.state.value.plugins.first { it.name == "wrong.js" }.problem)
        // 停下的不再问：照没有插件的样子
        assertNull(plugins.sortPeople(people, emptySet()))
        assertTrue(!plugins.has(PluginHooks.RECENT) && !plugins.has(PluginHooks.VIDEOS))
    }

    @Test
    fun `classify gives names only for videos it knows and buttons are listed`() = runBlocking {
        folder.put("sort.js", """
            function classify(videos) {
              var out = {};
              videos.forEach(function (v) { if (v.code) out[v.id] = ['Bea', ' ', 'a/b']; });
              out['nobody'] = ['X'];
              return out;
            }
            function actions() { return [{ id: 'pack', title: '整理 My Pack', description: '认得出番号的放进日本番号' }, { title: 'no id' }]; }
            function run(input) { return input.videos.filter(function (v) { return v.code; }).map(function (v) { return { op: 'move', id: v.id, to: '/日本番号/' + v.code.split('-')[0] }; }); }
        """.trimIndent())
        val plugins = plugins().apply { open("me"); refresh(force = true); enable("sort.js", true) }
        val got = plugins.classify(listOf(ClassifyItem("v1", "ABC-123.mp4", "/My Pack", "", 1, "ABC-123"), ClassifyItem("v2", "x.mp4", "/My Pack", "", 1, "")))
        assertEquals(mapOf("v1" to listOf("Bea")), got)
        val action = plugins.state.value.actions.single()
        assertEquals(listOf("sort.js", "pack", "整理 My Pack"), listOf(action.plugin, action.id, action.title))
        val reply = assertNotNull(plugins.run(action, JsonObject(mapOf("videos" to kotlinx.serialization.json.Json.parseToJsonElement("""[{"id":"v1","code":"ABC-123"},{"id":"v2","code":""}]""")))))
        assertEquals("/日本番号/ABC", reply.jsonArray.single().jsonObject["to"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unchanged files are not read again and removed ones are forgotten`() = runBlocking {
        folder.put("a.js", "function sortPeople(p) { return []; }")
        val plugins = plugins().apply { open("me"); refresh(force = true); enable("a.js", true) }
        assertEquals(1, folder.reads)
        plugins.refresh(force = true)
        assertEquals(1, folder.reads, "没变的不再读")
        folder.put("a.js", "function sortPeople(p) { return p.map(function (x) { return x.id; }); }")
        plugins.refresh(force = true)
        assertEquals(2, folder.reads)
        assertEquals(people.map { it.id }, plugins.sortPeople(people, emptySet())?.map { it.id }, "换了内容照样开着")
        folder.files.clear()
        plugins.refresh(force = true)
        assertTrue(plugins.state.value.plugins.isEmpty())
        folder.put("a.js", "function sortPeople(p) { return []; }")
        plugins.refresh(force = true)
        assertTrue(plugins.state.value.plugins.single().enabled.not(), "删了再放回来要重新打开")
    }

    @Test
    fun `the sample plugins in the docs work`() = runBlocking {
        val docs = java.io.File("../docs/plugins")
        for (name in listOf("设置.json", "最近7天.js", "人物按视频数.js", "整理MyPack.js")) folder.put(name, java.io.File(docs, name).readText())
        val plugins = plugins().apply { open("me"); refresh(force = true) }
        listOf("最近7天.js", "人物按视频数.js", "整理MyPack.js").forEach { plugins.enable(it, true) }
        assertTrue(plugins.state.value.plugins.all { it.problem == null && it.notes.isEmpty() }, plugins.state.value.plugins.toString())
        val today = java.time.LocalDate.now().toString()
        val items = listOf(RecentItem("new", "a.mp4", "", "${today}T10:00:00", 1, false), RecentItem("old", "b.mp4", "", "2020-01-01T10:00:00", 1, true))
        assertEquals(listOf("new"), plugins.recentAdded(items)?.map { it.id })
        assertEquals(listOf("p3", "p2", "p1"), plugins.sortPeople(people, setOf("p3"))?.map { it.id }, "收藏的在前，其余按视频数")
        val action = plugins.state.value.actions.single()
        val input = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"videos":[{"id":"v1","path":"/My Pack","code":"ABC-123"},{"id":"v2","path":"/My Pack/sub","code":"DEF-001"},{"id":"v3","path":"/My Pack","code":""},{"id":"v4","path":"/其他","code":"GHI-002"}]}""",
        ).jsonObject
        val ops = assertNotNull(plugins.run(action, input)).jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject["to"]!!.jsonPrimitive.content }
        assertEquals(listOf("v1" to "/日本番号/ABC", "v2" to "/日本番号/DEF"), ops)
    }

    @Test
    fun `the examples in the handoff document work`() = runBlocking {
        val doc = java.io.File("../docs/plugins/HANDOFF.md").readText()
        val blocks = Regex("```js\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(doc).map { it.groupValues[1] }.toList()
        assertEquals(3, blocks.size)
        blocks.forEachIndexed { i, code -> folder.put("ex$i.js", code) }
        val json = Regex("```json\n(.*?)```", RegexOption.DOT_MATCHES_ALL).find(doc)!!.groupValues[1]
        assertEquals(60 to emptyList<String>(), readConfig(json).let { (config, wrong) -> config.unsortedDays to wrong })
        val plugins = plugins().apply { open("me"); refresh(force = true) }
        blocks.indices.forEach { plugins.enable("ex$it.js", true) }
        val items = listOf(RecentItem("a", "a.mp4", "/My Telegram/x", "", 1, true), RecentItem("b", "b.mp4", "", "", 1, false))
        assertEquals(listOf("b"), plugins.recentAdded(items)?.map { it.id })
        assertEquals(mapOf("v1" to listOf("某人")), plugins.classify(listOf(ClassifyItem("v1", "有某词的.mp4", "/其他", "", 1, ""), ClassifyItem("v2", "别的.mp4", "/其他", "", 1, ""))))
        val action = plugins.state.value.actions.single()
        val input = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"videos":[{"id":"v1","name":"abc.com@ABC-123.mp4"},{"id":"v2","name":"plain.mp4"}]}""",
        ).jsonObject
        val ops = assertNotNull(plugins.run(action, input)).jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("ABC-123.mp4"), ops)
        assertTrue(plugins.state.value.plugins.all { it.problem == null }, plugins.state.value.plugins.toString())
    }

    @Test
    fun `without an engine only settings are used`() = runBlocking {
        folder.put("a.json", """{"recentItems": 30}""")
        folder.put("b.js", "function sortPeople(p) { return []; }")
        val plugins = ViewerPlugins(kept, null, scope, folder, { 0L }).apply { open("me"); refresh(force = true); enable("b.js", true) }
        assertEquals(30, ViewerTuning.config.recentItems)
        assertNull(plugins.sortPeople(people, emptySet()))
        assertEquals("这个版本跑不了脚本", plugins.state.value.plugins.first { it.name == "b.js" }.problem)
        assertTrue(plugins.state.value.noEngine)
    }
}
