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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import com.dreyev.vlink.R
import kotlin.math.cos
import kotlin.math.sin

// ---------- quick start: the logo dial shown at every start ----------

enum class Ready { OK, WAIT, OFF }
class ReadyItem(val name: String, val status: String, val ready: Ready)

/** [progress] 0..1 fills the dial while the dashboard is about to open. */
@Composable
fun QuickStartScreen(items: List<ReadyItem>, progress: () -> Float, onOpen: () -> Unit, onGuide: () -> Unit) {
    TabletScale(C.bg) {
        val h = maxHeight
        val w = maxWidth
        val title: @Composable (TextAlign) -> Unit = {
            Text("Opening your dashboard", color = C.text, fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, textAlign = it, modifier = Modifier.semantics { heading() })
        }
        if (maxWidth > maxHeight) {
            Row(
                Modifier.align(Alignment.Center).widthIn(max = 1040.dp).fillMaxSize().padding(horizontal = 32.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(48.dp),
            ) {
                LogoDial(min(min(h - 40.dp, w * 0.42f), 460.dp), progress, onOpen)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    title(TextAlign.Start)
                    ReadyList(items)
                    QuickButtons(onOpen, onGuide)
                }
            }
        } else {
            Column(
                Modifier.align(Alignment.Center).widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = h).padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.SpaceBetween,
            ) {
                LogoDial(min(min(w - 60.dp, h * 0.42f), 460.dp), progress, onOpen, Modifier.padding(top = 16.dp))
                title(TextAlign.Center)
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.card).border(1.dp, C.border, RoundedCornerShape(16.dp)).padding(20.dp)) { ReadyList(items) }
                QuickButtons(onOpen, onGuide)
            }
        }
    }
}

/** The logo on a gauge face whose arc fills up. Tapping it opens the dashboard, too. */
@Composable
private fun LogoDial(size: Dp, progress: () -> Float, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Open the dashboard", onClick = onOpen), contentAlignment = Alignment.Center) {
        val face = C.card
        Canvas(Modifier.fillMaxSize()) {
            val k = this.size.width / 330f
            val c = center
            drawCircle(face, 144f * k, c)
            val r = 156f * k
            val box = Offset(c.x - r, c.y - r) to Size(2 * r, 2 * r)
            val st = Stroke(14f * k, cap = StrokeCap.Round)
            drawArc(C.track, 135f, 270f, false, box.first, box.second, style = st)
            val f = progress().coerceIn(0f, 1f)
            if (f > 0f) drawArc(C.obd, 135f, 270f * f, false, box.first, box.second, style = st)
            for (i in 0..18) {
                val a = Math.toRadians(135.0 + 15 * i)
                val r0 = 138f * k; val r1 = (if (i % 3 == 0) 126f else 131f) * k
                drawLine(C.tick, Offset(c.x + r0 * cos(a).toFloat(), c.y + r0 * sin(a).toFloat()), Offset(c.x + r1 * cos(a).toFloat(), c.y + r1 * sin(a).toFloat()), 2f * k, StrokeCap.Round)
            }
        }
        Logo(size * 0.655f)
    }
}

@Composable
private fun ReadyList(items: List<ReadyItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        items.forEach { i ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                when (i.ready) {
                    Ready.OK -> LineIcon(Glyph.CHECK, C.green)
                    Ready.WAIT -> LineIcon(Glyph.WAIT, C.lowAmber)
                    Ready.OFF -> LineIcon(Glyph.DASH, C.textFaint)
                }
                Text(i.name, color = C.text, fontSize = 18.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                Text(i.status, color = C.textFaint, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun QuickButtons(onOpen: () -> Unit, onGuide: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BigButton("Guide", Color.Transparent, C.text, Modifier.weight(1f), border = C.tick, onClick = onGuide)
        BigButton("Open now", C.obd, if (C.isDark) Color(0xFF06222D) else Color.White, Modifier.weight(1.6f), onClick = onOpen)
    }
}

@Composable
private fun BigButton(label: String, bg: Color, fg: Color, modifier: Modifier = Modifier, border: Color? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier.heightIn(min = 60.dp).clip(shape).background(bg).then(if (border != null) Modifier.border(1.dp, border, shape) else Modifier)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = fg, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
}

// ---------- first-time tour ----------

/** The tour is always light, whatever the theme: the logo's dark letters sit straight on the page. */
val TourBackground = Color(0xFFEEF3F7)
private val Ink = Color(0xFF00587A)
private val InkDark = Color(0xFF003F56)

enum class TourPage(val head: String, val body: String, @DrawableRes val image: Int? = null) {
    LIVE("See your car live", "Speed, power, battery, tires and efficiency, read from the car through your VLink adapter.", R.drawable.tour_drive),
    ROAD("A second look at the road", "The rear camera estimates the distance to vehicles ahead and notes close calls.", R.drawable.tour_camera),
    VOICE("Just say it", "Tap the mic and say “Show the tires” or “Mark this moment”.", R.drawable.tour_voice),
    /** Before Android's own permission prompts (new installs only). */
    ACCESS("Allow a few things", "Android asks about each one next. You can change your answers later in the phone's settings."),
    CONNECT("Connect your VLink", "No adapter yet? Try the demo car. Tap the dreyev logo any time to open the guide."),
    /** Instead of CONNECT when an adapter is already saved. */
    READY("You're all set", "Tap the dreyev logo at the top of any page to open the guide.", R.drawable.tour_drive),
}

private class Line(val glyph: String?, val title: String, val text: String)
private val AccessLines = listOf(
    Line(Glyph.BLUETOOTH, "Nearby devices", "Finds your VLink adapter"),
    Line(Glyph.PIN, "Location", "GPS speed, map and speed limits"),
    Line(Glyph.BELL, "Notifications", "Shows when the app is connected"),
    Line(Glyph.CAR, "Physical activity", "Notices when a drive starts"),
)
private val ConnectLines = listOf(
    Line(null, "Plug it in", "The port is under the dash, near the steering wheel"),
    Line(null, "Pair it", "In your phone's Bluetooth settings, PIN 1234 or 0000"),
    Line(null, "Pick it here", "Choose it from the adapter list"),
)

/**
 * Swipeable pages. [onNext] is the big button of the page shown; [onDemo] is offered on the Connect
 * page; [onSkip] leaves the pictures.
 */
@Composable
fun TourScreen(pages: List<TourPage>, pager: PagerState, onNext: (TourPage) -> Unit, onSkip: () -> Unit, onDemo: () -> Unit) {
    val page = pages[pager.currentPage.coerceIn(pages.indices)]
    val top: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Logo(132.dp, onDark = false)
            Box(Modifier.weight(1f))
            if (page.image != null && page != TourPage.READY) Box(
                Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onSkip).padding(horizontal = 8.dp), contentAlignment = Alignment.Center,
            ) { Text("Skip", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
            else Box(Modifier.size(48.dp))
        }
    }
    val dots: @Composable (Modifier) -> Unit = { m ->
        Row(m.semantics(mergeDescendants = true) { contentDescription = "Page ${pager.currentPage + 1} of ${pages.size}" }, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            pages.indices.forEach { n -> Box(Modifier.size(if (n == pager.currentPage) 20.dp else 8.dp, 8.dp).clip(CircleShape).background(if (n == pager.currentPage) Ink else Color(0xFFA9BAC6))) }
        }
    }
    val demo: @Composable (Modifier) -> Unit = { m -> if (page == TourPage.CONNECT) BigButton("Demo car", Color.Transparent, Ink, m, border = Ink, onClick = onDemo) }
    val next: @Composable (Modifier) -> Unit = { m ->
        BigButton(
            when (page) { TourPage.ACCESS -> "Continue"; TourPage.CONNECT -> "Connect"; TourPage.READY -> "Open dashboard"; else -> "Next" },
            Ink, Color.White, m.widthIn(min = 120.dp), onClick = { onNext(page) },
        )
    }
    TabletScale(TourBackground) {
        if (maxWidth > maxHeight) Row(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
            // The picture gets the full height; only it swipes.
            HorizontalPager(pager, Modifier.weight(1f).fillMaxHeight(), pageSpacing = 16.dp) { i -> TourPanel(pages[i], Modifier.fillMaxSize()) }
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                top()
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.CenterStart) { TourText(page, Modifier.verticalScroll(rememberScrollState())) }
                dots(Modifier)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { demo(Modifier.weight(1f)); next(Modifier.weight(1f)) }
            }
        }
        else Column(Modifier.fillMaxSize().padding(vertical = 12.dp)) {
            Box(Modifier.padding(start = 24.dp, end = 16.dp)) { top() }
            HorizontalPager(pager, Modifier.fillMaxWidth().weight(1f)) { i ->
                Column(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
                    TourPanel(pages[i], Modifier.fillMaxWidth().weight(1f))
                    TourText(pages[i], Modifier.fillMaxWidth().heightIn(min = 124.dp))
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                dots(Modifier.weight(1f)); demo(Modifier); next(Modifier)
            }
        }
    }
}

@Composable
private fun TourText(p: TourPage, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(p.head, color = InkDark, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text(p.body, color = Color(0xFF36414D), fontSize = 18.sp, lineHeight = 26.sp)
    }
}

/** Blue panel: the page as it looks in the app (its lower end runs out of the panel), or a short list. */
@Composable
private fun TourPanel(p: TourPage, modifier: Modifier) {
    BoxWithConstraints(modifier.clip(RoundedCornerShape(24.dp)).background(Ink)) {
        if (p.image != null) {
            // The pictures are the top 393 x 565 dp of a phone page.
            val ratio = 565f / 393f
            val w = min(maxWidth - 32.dp, (maxHeight - 20.dp) / ratio)
            Image(
                painterResource(p.image), contentDescription = null, contentScale = ContentScale.FillBounds,
                modifier = Modifier.align(Alignment.BottomCenter).size(w, w * ratio).clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)),
            )
        } else {
            val lines = if (p == TourPage.ACCESS) AccessLines else ConnectLines
            Column(
                Modifier.align(Alignment.Center).widthIn(max = 460.dp).verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(if (maxHeight < 300.dp) 12.dp else 24.dp),
            ) {
                lines.forEachIndexed { n, l ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(44.dp).clip(CircleShape).background(TourBackground), contentAlignment = Alignment.Center) {
                            if (l.glyph != null) LineIcon(l.glyph, Ink, 26.dp) else Text("${n + 1}", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(l.title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text(l.text, color = Color(0xFFD6E8F0), fontSize = 15.sp, lineHeight = 20.sp)
                        }
                    }
                }
            }
        }
    }
}
