package dev.piko.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.i18n.tr
import dev.piko.shared.viewer.SearchTerms

/** 这次打开应用以来搜过的一排，点一个就再搜；没有就不占地方。 */
@Composable
fun SearchHistoryRow(terms: SearchTerms, modifier: Modifier = Modifier, onPick: (String) -> Unit) {
    val shown by terms.flow.collectAsStateWithLifecycle()
    if (shown.isEmpty()) return
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.History,
            contentDescription = tr("搜过的", "Recent searches", "最近の検索", "최근 검색", "搜過的"),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        shown.forEach { term ->
            InputChip(
                selected = false,
                onClick = { onPick(term) },
                label = { Text(term, maxLines = 1) },
                trailingIcon = {
                    IconButton(onClick = { terms.remove(term) }, modifier = Modifier.size(24.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = tr("去掉", "Remove", "削除", "삭제", "去掉"), modifier = Modifier.size(16.dp))
                    }
                },
            )
        }
        TextButton(onClick = { terms.clear() }) { Text(tr("清空", "Clear", "消去", "지우기", "清空")) }
    }
}
