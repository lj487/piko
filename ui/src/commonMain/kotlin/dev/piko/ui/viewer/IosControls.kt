package dev.piko.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.piko.ui.navigation.MainTab
import dev.piko.ui.platform.LocalPikoPlatform
import dev.piko.ui.screens.settings.SettingsCard
import dev.piko.ui.theme.*

/** 24 单位画布，设置行和导航共用轮廓。 */
internal object IosLines {
    private fun line(name: String, data: String, width: Float = 1.65f) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            addPath(PathParser().parsePathString(data).toNodes(), stroke = SolidColor(Color.Black),
                strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
        }.build()

    val drive = line("Drive", "M2 18V6Q2 3.5 4.5 3.5H9L11.5 6H19Q22 6 22 9V18Q22 20.5 19 20.5H5Q2 20.5 2 18Z M9 17C5.8 17 5.5 12.7 8.8 12.3C9.6 8.5 15 8.5 15.5 12C19.3 12.3 19 17 16 17Z", 1.45f)
    val library = line("Library", "M8 2.5H16M5 5.5H19M6 9H18Q22 9 22 13V18Q22 22 18 22H6Q2 22 2 18V13Q2 9 6 9Z M10.5 12.8L15.2 15.5L10.5 18.2Z", 1.5f)
    val player = line("Captions", "M5 5H19Q21 5 21 7V17Q21 19 19 19H5Q3 19 3 17V7Q3 5 5 5Z M7 11H9M13 11H17M7 15H12M16 15H17")
    val privacy = line("Privacy", "M12 2Q16 5 20 5.5V12Q20 18.5 12 22Q4 18.5 4 12V5.5Q8 5 12 2Z M9 12L11 14L15 10")
    val settings = line("Sliders", "M3 5H9M13 5H21M9 3V7M3 12H13M17 12H21M17 10V14M3 19H10M14 19H21M10 17V21")
    val download = line("Download", "M21.5 12A9.5 9.5 0 1 1 2.5 12A9.5 9.5 0 1 1 21.5 12 M12 6.5V17M8 13L12 17L16 13")
    val home = line("Home", "M3 10L12 2.5L21 10V19Q21 21 19 21H15V14H9V21H5Q3 21 3 19Z")
    val person = line("Person", "M16 7.5A4 4 0 1 1 8 7.5A4 4 0 1 1 16 7.5 M4 21Q4 14 12 14Q20 14 20 21Z")
    val people = line("People", "M13 8A3.5 3.5 0 1 1 6 8A3.5 3.5 0 1 1 13 8 M2 20Q2 14 9.5 14Q17 14 17 20Z M16 5Q21 8 16 11M18 14Q22 15 22 20H20")
    val tasks = line("Tasks", "M3 6L4.5 7.5L7 4.5M3 12L4.5 13.5L7 10.5M3 18L4.5 19.5L7 16.5M11 6H21M11 12H21M11 18H21")
    val back = line("Back", "M15 6L9 12L15 18")
    val next = line("Next", "M9 6L15 12L9 18")
    val transfer = line("Transfer", "M8 3V21M4 17L8 21L12 17M16 21V3M12 7L16 3L20 7")
}

@Composable
internal fun IosHeader(title: String, back: (() -> Unit)? = null, action: (@Composable () -> Unit)? = null) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 44.dp)) {
        if (back != null) IconButton(back, Modifier.size(44.dp).background(MaterialTheme.colorScheme.surfaceContainer, CircleShape)) {
            Icon(IosLines.back, "返回")
        }
        Text(title, modifier = Modifier.align(if (back == null) Alignment.CenterStart else Alignment.Center)
            .padding(start = if (back == null) 0.dp else 48.dp, end = if (back == null && action != null) 144.dp else 48.dp),
            fontWeight = FontWeight.Bold, fontSize = if (back == null) 29.sp else 18.sp,
            lineHeight = if (back == null) 36.sp else 24.sp)
        if (action != null) Box(Modifier.align(Alignment.CenterEnd)) { action() }
    }
}

@Composable
internal fun IosNavigation(current: MainTab, count: Int, select: (MainTab) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val solid = LocalPikoPlatform.current.reducedTransparency || LocalPikoPlatform.current.increasedContrast
    Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 520.dp).fillMaxWidth().clip(RoundedCornerShape(32.dp))
            .background(colors.surfaceContainer.copy(alpha = if (solid) 1f else .96f)).padding(4.dp).selectableGroup()) {
            MainTab.shown.forEach { tab ->
                val selected = current.inBar == tab
                val symbol = when (tab) {
                    MainTab.RECENT -> IosLines.home
                    MainTab.PEOPLE -> IosLines.people
                    MainTab.LIBRARY, MainTab.FILES -> IosLines.library
                    MainTab.TRANSFERS -> IosLines.tasks
                    MainTab.SETTINGS -> IosLines.person
                }
                Column(Modifier.weight(1f).clip(RoundedCornerShape(28.dp))
                    .background(if (selected) colors.surfaceVariant else Color.Transparent)
                    .selectable(selected, role = Role.Tab, onClick = { select(tab) })
                    .padding(vertical = 5.dp).heightIn(min = 44.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    BadgedBox(badge = {
                        if (!selected && tab == MainTab.TRANSFERS && count > 0) Badge { Text(if (count > 99) "99+" else "$count") }
                    }) { Icon(symbol, null, Modifier.size(24.dp)) }
                    Text(tab.title, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
internal fun IosModePicker() {
    val current = LocalAppearance.current.mode
    val choose = LocalChooseIosMode.current
    val colors = MaterialTheme.colorScheme
    SettingsCard {
        Row(Modifier.selectableGroup().padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(ThemeMode.LIGHT, ThemeMode.DARK).forEach { mode ->
                val active = current == mode
                val normal = mode == ThemeMode.LIGHT
                val tint = if (active) colors.surfaceContainer else colors.onSurfaceVariant
                Row(Modifier.weight(1f).clip(RoundedCornerShape(15.dp))
                    .background(if (active) colors.onSurface else Color.Transparent)
                    .selectable(active, role = Role.RadioButton) { choose(mode) }.heightIn(min = 46.dp).padding(4.dp),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (normal) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, null, Modifier.size(20.dp), tint)
                    Spacer(Modifier.width(6.dp))
                    Text(if (normal) "正常模式" else "黑夜模式", color = tint, style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}
