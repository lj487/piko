package dev.piko.shared.viewer.plugins

import dev.piko.shared.viewer.imports.IMPORT_ROOT
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/*
 * 网盘 /_片库/插件 里的设置文件（*.json）能调的数（用户 2026-12-03：小调整不用编译、不用重装）。
 * 没写的照默认；写错的、超出范围的那一项不用，在「我的 → 插件」里说哪一项不对。
 * 几个设置文件按名字排，后面的盖前面的。
 */

/** 能调的数和它们的默认值。键名就是设置文件里的名字。 */
data class ViewerConfig(
    /** 最近添加里列多少天以内的没整理视频。 */
    val unsortedDays: Int = 30,
    /** 没整理的视频会在哪几处（含子文件夹）；空串是直接放在根目录的。 */
    val unsortedFolders: List<String> = listOf("", IMPORT_ROOT, "/My Pack", "/My Telegram"),
    /** 最近添加最多列几个。 */
    val recentItems: Int = 60,
    /** 唤醒：上一轮查完多少天再查一轮。 */
    val warmEveryDays: Int = 7,
    /** 唤醒：人物页多少小时内查过的不再查。 */
    val warmRecheckHours: Int = 12,
    /** 唤醒：人物页一次最多查几个。 */
    val warmPersonMost: Int = 300,
    /** 手机写人物索引：最多几小时一次。 */
    val phoneIndexEveryHours: Int = 6,
    /** 手机写人物索引：电脑的索引多少小时没更新才写。 */
    val phoneIndexStaleHours: Int = 24,
)

/** 现在用的那一份，读设置文件时换。 */
object ViewerTuning {
    private val current = MutableStateFlow(ViewerConfig())
    val state = current.asStateFlow()

    var config: ViewerConfig
        get() = current.value
        set(value) { current.value = value }
}

/** 读一份设置文件：在 [base] 上改，返回改好的和不对的项（说给人听）。整份读不懂时只有一条。 */
fun readConfig(text: String, base: ViewerConfig = ViewerConfig()): Pair<ViewerConfig, List<String>> {
    val root = runCatching { Json.parseToJsonElement(text.trimStart('﻿')) }.getOrNull() as? JsonObject
        ?: return base to listOf("不是 JSON 对象")
    var config = base
    val wrong = mutableListOf<String>()
    fun number(key: String, range: IntRange, set: (Int) -> ViewerConfig) {
        val value = root[key] ?: return
        val n = (value as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (n == null || n !in range) wrong += "$key 要是 ${range.first} 到 ${range.last} 的整数" else config = set(n)
    }
    number("unsortedDays", 1..3650) { config.copy(unsortedDays = it) }
    number("recentItems", 10..500) { config.copy(recentItems = it) }
    number("warmEveryDays", 1..365) { config.copy(warmEveryDays = it) }
    number("warmRecheckHours", 1..720) { config.copy(warmRecheckHours = it) }
    number("warmPersonMost", 1..2000) { config.copy(warmPersonMost = it) }
    number("phoneIndexEveryHours", 1..720) { config.copy(phoneIndexEveryHours = it) }
    number("phoneIndexStaleHours", 1..720) { config.copy(phoneIndexStaleHours = it) }
    root["unsortedFolders"]?.let { value ->
        val folders = (value as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        if (folders == null || folders.any { it == null || !folderPath(it) } || folders.size > 50) {
            wrong += "unsortedFolders 要是文件夹路径的列表，比如 \"/My Pack\"，根目录写 \"\""
        } else {
            config = config.copy(unsortedFolders = folders.filterNotNull().distinct())
        }
    }
    val known = setOf("unsortedDays", "unsortedFolders", "recentItems", "warmEveryDays", "warmRecheckHours", "warmPersonMost", "phoneIndexEveryHours", "phoneIndexStaleHours")
    root.keys.filter { it !in known && !it.startsWith("_") }.forEach { wrong += "不认得 $it" }
    return config to wrong
}

/** `/a/b` 这样的路径，或者空串（根目录）；不许 `..`、空的一段、隐藏的一段。 */
private fun folderPath(path: String): Boolean {
    if (path.isEmpty()) return true
    if (!path.startsWith("/") || path.length > 300) return false
    return path.drop(1).split('/').all { it.isNotBlank() && it != "." && it != ".." && !it.startsWith(".") }
}
