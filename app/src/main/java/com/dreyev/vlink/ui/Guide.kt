package com.dreyev.vlink.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.R
import com.dreyev.vlink.data.Edition

/** Opens the guide and replays the first-time tour. Null where there is none (the car screen, tests). */
class HelpActions(val openGuide: () -> Unit, val replayTour: () -> Unit)
val LocalHelp = staticCompositionLocalOf<HelpActions?> { null }

/** Line icons of the opening and guide pages, as SVG paths on a 24 x 24 grid. */
internal object Glyph {
    const val GAUGE = "M4 17a8.5 8.5 0 1 1 16 0M12 14l4-5"
    const val CAMERA = "M4 8h3l2-3h6l2 3h3v11H4zM8.5 13a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0-7 0"
    const val CURVE = "M7 21C7 13 17 13 17 5M13.5 8L17 4.5L20.5 8"
    const val EYE = "M2.5 12S6 5.5 12 5.5S21.5 12 21.5 12S18 18.500 12 18.500S2.500 12 2.500 12zM9 12a3 3 0 1 0 6 0a3 3 0 1 0-6 0"
    const val LIMIT = "M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M8 12h8"
    const val MIC = "M9 6a3 3 0 0 1 6 0v5a3 3 0 0 1-6 0zM5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3"
    const val GEAR = "M8.5 12a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0-7 0M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M5.6 18.4l2.1-2.1M16.3 7.7l2.1-2.1"
    const val CHECK = "M5 12.5l4.5 4.5L19 7.5"
    const val BACK = "M15 5l-7 7l7 7"
    const val WAIT = "M12 4a8 8 0 1 1-8 8"
    const val DASH = "M6 12h12"
    const val BLUETOOTH = "M7 7.5l10 9L12 21V3l5 4.500l-10 9"
    const val PIN = "M12 21.500S5 14.500 5 9.500a7 7 0 0 1 14 0C19 14.500 12 21.500 12 21.500zM9.500 9.500a2.500 2.500 0 1 0 5 0a2.500 2.500 0 1 0-5 0"
    const val BELL = "M6 16.500V11a6 6 0 0 1 12 0v5.500l1.500 1.500h-15zM10 20.500h4"
    const val CAR = "M4 16v-4l2-5.500h12l2 5.500v4zM4 12h16M6 16v2.500M18 16v2.500"
}

@Composable
internal fun LineIcon(path: String, color: Color, size: Dp = 24.dp) {
    val p = remember(path) { PathParser().parsePathString(path).toPath() }
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(p, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

/** Full screen, everything drawn up to 1.5 times larger on a tablet so the page fills it. */
@Composable
internal fun TabletScale(background: Color, content: @Composable BoxWithConstraintsScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize().background(background)) {
        val f = (if (maxWidth > maxHeight) minOf(maxWidth / 900.dp, maxHeight / 560.dp) else minOf(maxWidth / 440.dp, maxHeight / 820.dp)).coerceIn(1f, 1.5f)
        val d = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(d.density * f, d.fontScale)) { BoxWithConstraints(Modifier.fillMaxSize(), content = content) }
    }
}

enum class GuideTab(val title: String) { FEATURES("Features"), PAGES("Pages"), COMMANDS("Commands") }

private class Feature(val glyph: String, val title: String, val text: String)
private val Features = listOf(
    Feature(Glyph.GAUGE, "See your car live", "Speed, power or RPM, battery or engine, tires and efficiency."),
    Feature(Glyph.CAMERA, "Watch the road ahead", "Estimates the distance to vehicles and notes close calls."),
    Feature(Glyph.CURVE, "Review your driving", "Logs hard braking, swerves and lane changes, with G-force."),
    Feature(Glyph.EYE, "Notice when you look away", "Optional cabin camera alerts for distraction and drowsiness."),
    Feature(Glyph.LIMIT, "Keep to the limit", "Posted limits, and your average in average-speed zones."),
    Feature(Glyph.MIC, "Do it by voice", "Change pages and settings without touching the screen."),
)

private class PageInfo(val tab: Tab, @DrawableRes val image: Int, val text: String)
private val Pages = listOf(
    PageInfo(Tab.DRIVE, R.drawable.guide_drive, "Speed, power, battery, efficiency"),
    PageInfo(Tab.DYNAMICS, R.drawable.guide_dynamics, "G-force, steering, pedals, event log"),
    PageInfo(Tab.TIRES, R.drawable.guide_tires, "Pressure and temperature per wheel"),
    PageInfo(Tab.VEHICLE, R.drawable.guide_vehicle, "VIN, odometer, batteries, GPS"),
    PageInfo(Tab.MAP, R.drawable.guide_map, "Your route and where events happened"),
    PageInfo(Tab.CAMERA, R.drawable.guide_camera, "Vehicles ahead, lanes, driver attention"),
)

/** One group of phrases; [gemini] ones need Gemini, so only the AA app has them. */
class CommandGroup(val title: String, val phrases: List<String>, val gemini: Boolean = false)

/** Phrases on the Commands page. Each one runs when tapped, so the tests check that the phone knows it. */
val GuideCommands: List<CommandGroup> = listOf(
    CommandGroup("Go to a page", listOf("Show the tires", "Map", "Camera")),
    CommandGroup("While driving", listOf("Mark this moment", "Start the trip log", "Start average speed")),
    CommandGroup("Change the display", listOf("Switch to metric units", "Use Celsius", "Dark theme", "Satellite map on")),
    CommandGroup("Camera page", listOf("Turn on the lanes", "Hide lane lines", "Event clips on")),
    CommandGroup("Ask a question", listOf("Is my 12 volt battery OK?", "What did we just pass?", "Tell me when you see a blue building"), gemini = true),
).filter { Edition.gemini || !it.gemini }

/** The guide: what the app does, what is on each page, and what to say. [hands] = "Hey Drive" is on. */
@Composable
fun GuideScreen(tab: GuideTab, onTab: (GuideTab) -> Unit, hands: Boolean, onBack: () -> Unit, onPage: (Tab) -> Unit, onCommand: (String) -> Unit) {
    TabletScale(C.bg) {
        val wide = maxWidth >= 600.dp
        val roomy = maxHeight >= 700.dp
        Column(Modifier.align(Alignment.TopCenter).widthIn(max = 1000.dp).fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(if (roomy) 16.dp else 8.dp)) {
            val tabs: @Composable (Modifier) -> Unit = { m ->
                Row(m.clip(RoundedCornerShape(16.dp)).background(C.card).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    GuideTab.entries.forEach { t ->
                        Box(
                            Modifier.weight(t.title.length + 4f).heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).background(if (t == tab) C.selected else Color.Transparent)
                                .clickable(role = Role.Tab) { onTab(t) }.semantics { selected = t == tab },
                            contentAlignment = Alignment.Center,
                        ) { Text(t.title, color = if (t == tab) C.text else C.textFaint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).clip(RoundedCornerShape(22.dp)).clickable(role = Role.Button, onClick = onBack).semantics { contentDescription = "Back" }, contentAlignment = Alignment.Center) {
                    LineIcon(Glyph.BACK, C.text, 26.dp)
                }
                Text("Guide", color = C.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = (if (wide) Modifier else Modifier.weight(1f)).semantics { heading() })
                if (wide) tabs(Modifier.weight(1f).padding(horizontal = 12.dp))
                Logo(108.dp)
            }
            if (!wide) tabs(Modifier.fillMaxWidth())
            // A new scroll position for each tab.
            androidx.compose.runtime.key(tab) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    when (tab) {
                        GuideTab.FEATURES -> FeatureList(wide)
                        GuideTab.PAGES -> PageList(wide, onPage)
                        GuideTab.COMMANDS -> CommandList(wide, hands, onCommand)
                    }
                }
            }
        }
    }
}

/** [items] in one column, or two side by side on a wide screen. */
@Composable
private fun <T> Grid(items: List<T>, wide: Boolean, gap: Dp, cell: @Composable (T, Modifier) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        items.chunked(if (wide) 2 else 1).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                row.forEach { cell(it, Modifier.weight(1f)) }
                if (wide && row.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun FeatureList(wide: Boolean) {
    Grid(Features, wide, 24.dp) { f, m ->
        Row(m.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            LineIcon(f.glyph, C.obd, 30.dp)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(f.title, color = C.text, fontSize = 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold)
                Text(f.text, color = C.textDim, fontSize = 15.sp, lineHeight = 21.sp)
            }
        }
    }
    Text(
        "An information display, not a safety system. It can miss things, so keep your eyes on the road.",
        color = C.textDim, fontSize = 14.sp, lineHeight = 20.sp,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).background(C.card).padding(horizontal = 14.dp, vertical = 12.dp),
    )
}

@Composable
private fun PageList(wide: Boolean, onPage: (Tab) -> Unit) {
    Grid(Pages, wide, 12.dp) { p, m ->
        Row(
            m.heightIn(min = 88.dp).clip(RoundedCornerShape(14.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(14.dp))
                .clickable(role = Role.Button) { onPage(p.tab) }.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Image(painterResource(p.image), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(98.dp, 72.dp).clip(RoundedCornerShape(8.dp)))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(p.tab.title, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text(p.text, color = C.textDim, fontSize = 14.sp, lineHeight = 19.sp)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        val label: @Composable (String) -> Unit = { Text(it, color = C.textDim, fontSize = 14.sp, maxLines = 1) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { LineIcon(Glyph.MIC, C.obd, 22.dp); label("Speak") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) { LineIcon(Glyph.GEAR, C.obd, 22.dp); label("Settings") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Logo(54.dp)
            label("This guide")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommandList(wide: Boolean, hands: Boolean, onCommand: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.selected).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        LineIcon(Glyph.MIC, C.text, 30.dp)
        Text(
            (if (hands) "Tap the mic and speak, or say “Hey Drive” first." else "Tap the mic and speak. You can turn on “Hey Drive” in Settings.") + " Tap a phrase below to try it.",
            color = C.text, fontSize = 16.sp, lineHeight = 22.sp,
        )
    }
    Grid(GuideCommands, wide, 20.dp) { g, m ->
        Column(m, verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(g.title, color = C.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (g.gemini) { GeminiSparkle(16.dp); Text("Answered by Gemini", color = C.phone, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                g.phrases.forEach { p ->
                    Box(
                        Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp)).background(C.card).border(1.dp, if (g.gemini) C.phone.copy(alpha = 0.6f) else C.wheel, RoundedCornerShape(22.dp))
                            .clickable(role = Role.Button) { onCommand(p) }.padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("“$p”", color = C.text, fontSize = 15.sp) }
                }
            }
        }
    }
}
