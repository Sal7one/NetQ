package com.sal7one.testingnetworkstuff

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.Font
import testingnetworkstuff.composeapp.generated.resources.*

internal val Mint = Color(0xFF64F5C3)
internal val Amber = Color(0xFFFFC477)
internal val Ice = Color(0xFF88BBFF)
internal val Ink = Color(0xFF090F17)
internal val Paper = Color(0xFFF4FAFF)
internal val Soft = Color(0xFFA0B2C5)
internal val Raised = Color(0xFF131E2B)
internal val Line = Color(0xFF253446)
private val colors = darkColorScheme(
    primary = Mint, onPrimary = Ink, secondary = Ice, background = Ink, surface = Raised,
    onBackground = Paper, onSurface = Paper, onSurfaceVariant = Soft, outline = Soft,
)
internal val gutter = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp)
internal val rhythm = Arrangement.spacedBy(16.dp)

private enum class Screen(val title: String) { MONITOR("Monitor"), DEVICE("Device"), STREAM("Streaming") }

@Composable
fun App() {
    val family = FontFamily(Font(Res.font.space_Medium), Font(Res.font.space_Bold, FontWeight.Bold))
    val type = remember(family) {
        fun style(size: Int, bold: Boolean = false) = TextStyle(fontFamily = family, fontSize = size.sp,
            lineHeight = (size * 1.26f).sp, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal)
        Typography(
            headlineLarge = style(30, true), titleLarge = style(22, true), titleMedium = style(17, true),
            bodyLarge = style(16), bodyMedium = style(14), bodySmall = style(13),
            labelLarge = style(15, true), labelMedium = style(13, true), labelSmall = style(11, true),
        )
    }
    val preview = LocalInspectionMode.current
    val github = remember { if (preview) null else GithubSession() }
    DisposableEffect(github) { onDispose { github?.close() } }
    var screen by remember { mutableStateOf(Screen.MONITOR) }
    var engine by remember { mutableStateOf(if (preview) Engine.KOTLIN else Engine.NATIVE) }
    var replay by remember { mutableStateOf(preview) }
    val live = rememberLiveMonitor(engine, github, screen == Screen.MONITOR && !replay)
    MaterialTheme(colors, typography = type) {
        CompositionLocalProvider(LocalContentColor provides Paper) {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF101E2B), Ink, Ink)))
                .safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 660.dp).fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Brand()
                        Spacer(Modifier.weight(1f))
                        when (screen) {
                            Screen.MONITOR -> Switcher(listOf("Live", "Replay"), if (replay) 1 else 0,
                                Modifier.width(174.dp)) { replay = it == 1 }
                            Screen.DEVICE -> Caption("ANDROID")
                            Screen.STREAM -> Caption("PLAYBACK LAB")
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        when (screen) {
                            Screen.MONITOR -> MonitorScreen(engine, { engine = it }, replay, live, github)
                            Screen.DEVICE -> DeviceTrafficPanel()
                            Screen.STREAM -> StreamingLab()
                        }
                    }
                    HorizontalDivider(color = Line)
                    Row(Modifier.fillMaxWidth().selectableGroup()) {
                        Screen.entries.filter { it != Screen.DEVICE || supportsDeviceTraffic }.forEach { item ->
                            val active = screen == item
                            val tint by animateColorAsState(if (active) Mint else Soft)
                            Column(Modifier.weight(1f).selectable(active, role = Role.Tab, onClick = { screen = item })
                                .padding(vertical = 9.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                TabIcon(item, tint)
                                Text(item.title, color = tint, style = type.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Brand() {
    Canvas(Modifier.size(32.dp)) {
        listOf(0.28f, 0.84f, 0.53f, 0.34f).forEachIndexed { i, length ->
            val x = size.width * (0.15f + i * 0.233f)
            val h = length * center.y
            drawLine(Mint, Offset(x + h * 0.2f, center.y - h), Offset(x - h * 0.2f, center.y + h),
                size.width * 0.138f, StrokeCap.Round)
        }
    }
    Text("NetQ", Modifier.padding(start = 9.dp), style = MaterialTheme.typography.titleLarge,
        fontSize = 26.sp, letterSpacing = (-1).sp)
}

@Composable
private fun TabIcon(screen: Screen, tint: Color) {
    Canvas(Modifier.size(23.dp)) {
        val u = size.width / 24
        val stroke = Stroke(1.9f * u, cap = StrokeCap.Round)
        when (screen) {
            Screen.MONITOR -> drawPath(Path().apply {
                moveTo(u, 12*u); lineTo(6*u, 12*u); lineTo(9*u, 4*u)
                lineTo(14*u, 20*u); lineTo(17*u, 12*u); lineTo(23*u, 12*u)
            }, tint, style = stroke)
            Screen.DEVICE -> {
                drawRoundRect(tint, Offset(5*u, 2*u), androidx.compose.ui.geometry.Size(14*u, 20*u),
                    androidx.compose.ui.geometry.CornerRadius(3*u), style = stroke)
                drawLine(tint, Offset(11*u, 18*u), Offset(13*u, 18*u), 2*u, StrokeCap.Round)
            }
            Screen.STREAM -> {
                drawCircle(tint, 10*u, style = stroke)
                drawPath(Path().apply {
                    moveTo(10*u, 7.5f*u); lineTo(17*u, 12*u); lineTo(10*u, 16.5f*u); close()
                }, tint)
            }
        }
    }
}

@Composable
internal fun Switcher(labels: List<String>, selected: Int, modifier: Modifier = Modifier, select: (Int) -> Unit) {
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Ink).selectableGroup().padding(4.dp)) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            val color by animateColorAsState(if (active) Line else Color.Transparent)
            Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(color)
                .selectable(active, role = Role.RadioButton) { if (!active) select(index) }
                .heightIn(min = 40.dp).padding(4.dp), contentAlignment = Alignment.Center) {
                Text(label, color = if (active) Paper else Soft, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = Raised,
        border = BorderStroke(1.dp, Line)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
internal fun Caption(text: String, color: Color = Soft) {
    Text(text, color = color, style = MaterialTheme.typography.labelSmall, letterSpacing = 1.5.sp)
}

@Composable
internal fun Note(text: String, color: Color = Soft) {
    Text(text, color = color, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun DataRow(label: String, value: String, color: Color = Paper) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Note(label)
        Spacer(Modifier.weight(1f))
        Text(value, Modifier.weight(2.5f, fill = false), style = MaterialTheme.typography.labelLarge, color = color)
    }
}

@Composable
internal fun Action(label: String, enabled: Boolean = true, click: () -> Unit) {
    Button(click, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled, shape = RoundedCornerShape(16.dp)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}
