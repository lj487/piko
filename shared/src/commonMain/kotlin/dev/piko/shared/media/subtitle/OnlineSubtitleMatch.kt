package dev.piko.shared.media.subtitle

import dev.piko.shared.media.player.isChineseSubtitle

/** Ranking is advisory. Never silently select a subtitle just because it ranked first. */
object OnlineSubtitleMatch {
    private val episode = Regex("""(?i)S([0-9]{1,2})[ ._-]*E([0-9]{1,3})(?![0-9])|第\s*([0-9]{1,3})\s*[集话話]|(?:^|[ ._-])EP?([0-9]{1,3})(?![0-9])""")
    private val part = Regex("""(?i)(?:^|[ ._-])(?:CD|DISC|PART)[ ._-]*([0-9]{1,2})(?![0-9])""")
    private val year = Regex("""(?<![0-9])(?:19|20)[0-9]{2}(?![0-9])""")
    private val tags = Regex("""(?i)(?:^|[ ._-])(?:chs|cht|zh|hans|hant|cn|tw|chinese|简体|繁体|繁體|中文|双语|雙語)(?=$|[ ._-])""")
    private val symbols = Regex("""[^\p{L}\p{N}]""")
    private fun number(m: MatchResult?, i: Int) = m?.groupValues?.get(i)?.toIntOrNull()
    private fun episodeOf(name: String): Pair<Int?, Int?>? {
        val match = episode.find(name) ?: return null
        return number(match, 1) to (number(match, 2) ?: number(match, 3) ?: number(match, 4))
    }

    fun keyword(fileName: String): ExtractedSubtitleKeyword {
        val name = fileName.substringAfterLast('/').substringAfterLast('\\').take(240)
        val extracted = OnlineSubtitleKeywordExtractor.extract(name)
        if (!episode.containsMatchIn(name) && !part.containsMatchIn(name)) return extracted
        val cleaned = OnlineSubtitleKeywordExtractor.cleanFileName(name.substringBeforeLast('.'))
        return ExtractedSubtitleKeyword(cleaned, null)
    }

    private fun title(name: String) = OnlineSubtitleKeywordExtractor.cleanFileName(name.substringBeforeLast('.'))
        .replace(tags, "").replace(symbols, "").lowercase()

    private fun matches(query: OnlineSubtitleQuery, item: OnlineSubtitleCandidate): Boolean {
        val file = query.rawFileName
        val a = episodeOf(file)
        val b = episodeOf(item.title)
        if (a != b && !(item.matchedByGcid && b == null)) return false
        val disc = number(part.find(file), 1)
        val other = number(part.find(item.title), 1)
        if (disc != other && !(item.matchedByGcid && other == null)) return false
        val y = year.find(file)?.value
        val z = year.find(item.title)?.value
        if (y != null && z != null && y != z) return false
        if (item.matchedByGcid) return true
        if (query.durationMillis > 0 && item.durationMillis != null && !item.durationMatched) return false
        if (item.codeMatched && query.extractedCode != null) {
            val code = query.extractedCode.replace(symbols, "").uppercase()
            return code.isNotBlank() && Regex("(?<![A-Z0-9])" + Regex.escape(code) + "(?![0-9])")
                .containsMatchIn(item.title.uppercase().replace(Regex("""[-_ ]"""), ""))
        }
        val target = title(file)
        return target.length >= 3 && target == title(item.title)
    }

    fun automatic(query: OnlineSubtitleQuery, ranked: List<OnlineSubtitleCandidate>, machine: Boolean): List<OnlineSubtitleCandidate> {
        val eligible = ranked.filter {
            (machine || !it.isMachineTranslated) &&
                (isChineseSubtitle(it.languageTag, it.title) || it.languageTag.isNullOrBlank()) &&
                matches(query, it)
        }
        if (eligible.size > 1 && !eligible[0].matchedByGcid && eligible[0].score - eligible[1].score < 15) {
            return emptyList()
        }
        return eligible.take(3)
    }

    fun shouldSearch(mode: Int, hasAny: Boolean, hasChinese: Boolean, manualChoice: Boolean): Boolean =
        !manualChoice && ((mode == 1 && !hasAny) || (mode == 2 && !hasChinese))
}
