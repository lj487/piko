package dev.piko.shared.viewer

import dev.piko.shared.search.nfkcNormalize

/** An approximate display name. Han characters are converted by shape, without inferring a reading. */
internal fun japanesePersonDisplay(source: String, variants: Map<Char, Char>): String? {
    val input = nfkcNormalize(source)
    val kana = input.map { if (it in 'ァ'..'ヶ' || it in 'ヽ'..'ヾ') it - 0x60 else it }.joinToString("")
    if (kana.none { it in 'ぁ'..'ゖ' } && !kana.all { it.isNameHan() || it.isWhitespace() || it == '・' }) return null
    val display = buildString {
        var at = 0
        while (at < kana.length) {
            val char = kana[at++]
            if ((char == 'う' || char == 'お') && at > 1 && kana[at - 2] in longOVowels) continue
            if (char == 'っ') {
                val next = kana.getOrNull(at) ?: return null
                if (next !in mora) return null
                continue
            }
            if (char == 'ー') {
                if (at < 2 || kana[at - 2].toString() !in sounds && kana[at - 2] !in smallKana) return null
                continue
            }
            val pair = kana.getOrNull(at)?.let { "$char$it" }
            val combined = pair?.let(sounds::get)
            if (combined != null) {
                append(combined)
                at++
            } else {
                val single = sounds[char.toString()]
                when {
                    single != null -> append(single)
                    char.isWhitespace() || char == '・' -> append(char)
                    char.isNameHan() -> append(variants[char] ?: japaneseVariants[char] ?: char)
                    else -> return null
                }
            }
        }
    }
    return display.takeIf { it != input }
}

// Kotlin/Native does not support the Han script property in its regular expressions.
private fun Char.isNameHan(): Boolean = code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF || code in 0xF900..0xFAFF ||
    this == '々' || this == '〇' || this == '〻'

private val smallKana = "ゃゅょぁぃぅぇぉ"
private const val longOVowels = "おこごそぞとどのほぼぽもよろをょぉ"
private val japaneseVariants = mapOf(
    '桜' to '樱', '沢' to '泽', '辺' to '边', '髙' to '高', '濱' to '滨',
    '斎' to '斋', '齋' to '斋', '篠' to '筱', '島' to '岛', '廣' to '广',
    '徳' to '德', '龍' to '龙', '澤' to '泽', '櫻' to '樱',
    '黒' to '黑', '緑' to '绿', '橋' to '桥', '長' to '长', '穂' to '穗',
    '瀬' to '濑', '岡' to '冈', '冨' to '富',
    '劍' to '剑', '剣' to '剑', '斉' to '齐', '齊' to '齐', '會' to '会',
    '愛' to '爱', '國' to '国', '來' to '来', '実' to '实',
    '恵' to '惠', '絵' to '绘', '優' to '优', '麗' to '丽',
    '華' to '华', '蘭' to '兰', '鈴' to '铃',
    '亜' to '亚', '栄' to '荣', '綾' to '绫', '夢' to '梦',
    '葉' to '叶', '穎' to '颖', '澁' to '涩', '渋' to '涩',
    '關' to '关', '関' to '关', '涼' to '凉', '禮' to '礼',
)

private val sounds = buildMap {
    for ((kana, chinese) in listOf(
        "あいうえお" to "阿伊乌埃奥", "かきくけこ" to "卡基库凯科", "がぎぐげご" to "加吉古盖戈",
        "さしすせそ" to "萨希苏塞索", "ざじずぜぞ" to "扎吉兹泽佐", "たちつてと" to "塔奇茨特托",
        "だぢづでど" to "达吉兹德多", "なにぬねの" to "纳尼努内诺", "はひふへほ" to "哈希夫赫霍",
        "ばびぶべぼ" to "巴比布贝博", "ぱぴぷぺぽ" to "帕皮普佩波", "まみむめも" to "玛米姆梅莫",
        "やゆよ" to "雅由优", "らりるれろ" to "拉里卢雷罗", "わゐゑをん" to "瓦伊埃奥恩",
    )) {
        for (i in kana.indices) put(kana[i].toString(), chinese[i].toString())
    }
    for ((start, options) in mapOf(
        'き' to listOf("恰", "丘", "乔"), 'ぎ' to listOf("嘉", "久", "久奥"),
        'し' to listOf("夏", "修", "肖"), 'じ' to listOf("贾", "朱", "乔"),
        'ち' to listOf("恰", "丘", "乔"), 'ぢ' to listOf("贾", "朱", "乔"),
        'に' to listOf("尼娅", "纽", "尼奥"), 'ひ' to listOf("希娅", "休", "希奥"),
        'び' to listOf("比娅", "比尤", "比奥"), 'ぴ' to listOf("皮娅", "皮尤", "皮奥"),
        'み' to listOf("米娅", "缪", "米奥"), 'り' to listOf("莉娅", "琉", "里奥"),
    )) {
        "ゃゅょ".forEachIndexed { i, end -> put("$start$end", options[i]) }
    }
    putAll(mapOf("ふぁ" to "法", "ふぃ" to "菲", "ふぇ" to "费", "ふぉ" to "佛",
        "てぃ" to "蒂", "でぃ" to "迪", "うぃ" to "威", "うぇ" to "韦", "うぉ" to "沃",
        "しぇ" to "谢", "ちぇ" to "切", "じぇ" to "杰", "ゔぁ" to "瓦", "ゔぃ" to "维",
        "ゔ" to "武", "ゔぇ" to "韦", "ゔぉ" to "沃"))
}

private val mora = sounds.keys.map { it.first() }.toSet()
