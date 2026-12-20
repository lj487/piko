package dev.piko.ui.viewer

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.piko.shared.viewer.FeaturedTheme
import dev.piko.shared.viewer.TaskPreferences
import dev.piko.shared.viewer.ViewerData
import dev.piko.ui.screens.settings.*
import kotlin.math.roundToInt

@Composable
internal fun IosPosters(data: ViewerData) {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val prefs = choices.details
    var picking by remember { mutableStateOf(false) }
    fun label(n: Int) = if (n == 0) "自适应" else "$n 列"
    SettingsGroup("海报墙") {
        SettingsNavigationRow(Icons.Outlined.GridOn, "海报列数", label(prefs.columns), onClick = { picking = true })
        SettingsSwitchRow(Icons.Outlined.Sell, "角标", "显示无码和字幕角标", prefs.badges,
            { value -> data.preferences { it.copy(badges = value) } })
    }
    if (picking) SettingsChoiceDialog(Icons.Outlined.GridOn, "海报列数", onDismiss = { picking = false }) {
        listOf(0, 2, 3, 4).forEach { n ->
            SettingsChoiceOption(label(n), prefs.columns == n, onClick = {
                data.preferences { it.copy(columns = n) }
                picking = false
            })
        }
    }
}

@Composable
internal fun IosFeaturedOptions(data: ViewerData) {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val prefs = choices.details
    SettingsGroup(null) {
        SettingsSwitchRow(Icons.Outlined.ViewCarousel, "并排显示两张竖版海报", null, prefs.pairedPortraits,
            { value -> data.preferences { it.copy(pairedPortraits = value) } })
        if (prefs.hiddenPicks.isNotEmpty()) SettingsNavigationRow(Icons.Outlined.Visibility,
            "恢复已隐藏的精选", "${prefs.hiddenPicks.size} 部影片", onClick = {
                data.preferences { it.copy(hiddenPicks = emptySet()) }
            }, trailingIcon = null)
    }
    SettingsGroup("精选背景") {
        FeaturedTheme.entries.forEach { option ->
            val name = when (option) {
                FeaturedTheme.SYSTEM -> "与页面一致"
                FeaturedTheme.TONAL -> "柔和色调"
                FeaturedTheme.CINEMA -> "深色影院"
            }
            SettingsRow(name, onClick = { data.preferences { it.copy(featuredTheme = option) } },
                trailing = { RadioButton(option == prefs.featuredTheme, onClick = null) })
        }
    }
}

internal fun TaskPreferences.moveModule(name: String, steps: Int): TaskPreferences {
    val from = modules.indexOf(name)
    if (from < 0) return this
    val to = (from + steps).coerceIn(modules.indices)
    if (from == to) return this
    return copy(modules = modules.toMutableList().apply { add(to, removeAt(from)) })
}

@Composable
internal fun IosModules(data: ViewerData) {
    val choices by data.settings.flow.collectAsStateWithLifecycle()
    val prefs = choices.details
    Note("点名称显示或隐藏模块，拖动左侧手柄调整顺序。")
    prefs.modules.forEachIndexed { index, name ->
        key(name) {
            var distance by remember { mutableFloatStateOf(0f) }
            var height by remember { mutableIntStateOf(1) }
            fun move(delta: Int) = data.preferences { it.moveModule(name, delta) }
            val shown = name !in prefs.hidden
            SettingsCard(Modifier.onSizeChanged { height = it.height }.zIndex(if (distance == 0f) 0f else 1f)
                .graphicsLayer { translationY = distance }) {
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.DragHandle, "拖动$name", Modifier.size(44.dp)
                        .pointerInput(name) {
                            detectVerticalDragGestures(
                                onDragCancel = { distance = 0f },
                                onDragEnd = {
                                    val delta = (distance / (height + 12.dp.toPx())).roundToInt()
                                    distance = 0f
                                    if (delta != 0) move(delta)
                                },
                            ) { event, dy ->
                                event.consume()
                                distance += dy
                            }
                        }.padding(10.dp))
                    Row(Modifier.weight(1f).heightIn(min = 44.dp).toggleable(shown, role = Role.Checkbox) { show ->
                        data.preferences { it.copy(hidden = if (show) it.hidden - name else it.hidden + name) }
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(shown, onCheckedChange = null)
                        Text(name, Modifier.padding(start = 6.dp))
                    }
                    IconButton({ move(-1) }, enabled = index > 0) { Icon(Icons.Outlined.KeyboardArrowUp, "上移$name") }
                    IconButton({ move(1) }, enabled = index < prefs.modules.lastIndex) { Icon(Icons.Outlined.KeyboardArrowDown, "下移$name") }
                }
            }
        }
    }
    if (prefs.hidden.isNotEmpty()) TextButton(onClick = {
        data.preferences { it.copy(hidden = emptySet()) }
    }) { Text("恢复所有隐藏模块") }
}
