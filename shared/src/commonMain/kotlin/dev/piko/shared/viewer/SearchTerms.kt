package dev.piko.shared.viewer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 这次打开应用以来搜过的词，新的在前。只在内存里，关掉应用就没了，不存、不同步。 */
class SearchTerms(private val most: Int = 12) {
    private val terms = MutableStateFlow<List<String>>(emptyList())
    val flow: StateFlow<List<String>> = terms.asStateFlow()

    /** 空的、太长的不记；搜过的提到最前。刚才那个词接着打长了的，只留长的。 */
    fun add(text: String) {
        val term = text.trim().replace(SPACES, " ")
        if (term.isEmpty() || term.length > LONGEST) return
        terms.update { old ->
            val rest = old.filterNot { it.equals(term, ignoreCase = true) }
            val before = rest.firstOrNull()
            (listOf(term) + if (before != null && term.startsWith(before, ignoreCase = true)) rest.drop(1) else rest).take(most)
        }
    }

    fun remove(term: String) = terms.update { it - term }

    fun clear() {
        terms.value = emptyList()
    }

    companion object {
        private const val LONGEST = 60
        private val SPACES = Regex("\\s+")

        /** 找人物。 */
        val people = SearchTerms()

        /** 搜文件。 */
        val files = SearchTerms()
    }
}
