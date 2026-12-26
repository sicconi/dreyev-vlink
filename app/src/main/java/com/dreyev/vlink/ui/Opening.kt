package com.dreyev.vlink.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.LinkState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * What covers the dashboard: the tour at the very first start, then the logo dial for
 * [QUICK_START_MS] at every start, and the guide when asked for. The dashboard runs underneath
 * from the first moment, so nothing connects later because of these pages.
 */
enum class Opening { LOADING, TOUR, QUICK, GUIDE, NONE }

private const val QUICK_START_MS = 3_000

/**
 * [askPermissions] shows Android's prompts and [permissionAnswers] counts how often they were
 * answered. [accessNeeded]: this is a new install that hasn't been asked yet.
 */
@Composable
fun OpeningPages(
    app: VLinkApp, stage: Opening, onStage: (Opening) -> Unit,
    accessNeeded: () -> Boolean, askPermissions: () -> Unit, permissionAnswers: StateFlow<Int>,
    onSettings: () -> Unit,
) {
    if (stage == Opening.NONE) return
    val scope = rememberCoroutineScope()
    // Swallows touches, so they don't reach the dashboard underneath.
    Box(Modifier.fillMaxSize().background(if (stage == Opening.TOUR) TourBackground else C.bg).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        when (stage) {
            Opening.LOADING -> LaunchedEffect(Unit) {
                // From storage: the in-memory settings are still the defaults right after a start.
                onStage(if (app.settingsRepo.settings.first().tourSeen) Opening.QUICK else Opening.TOUR)
            }
            Opening.QUICK -> QuickStart(app, { onStage(Opening.NONE) }, { onStage(Opening.GUIDE) })
            Opening.TOUR -> {
                val settings by app.settings.collectAsState()
                // Fixed when the tour starts, so answering the prompts doesn't take a page away.
                val access = rememberSaveable { accessNeeded() }
                val pages = remember(settings.device == null) {
                    listOfNotNull(TourPage.LIVE, TourPage.ROAD, TourPage.VOICE, TourPage.ACCESS.takeIf { access }, if (settings.device == null) TourPage.CONNECT else TourPage.READY)
                }
                val pager = rememberPagerState { pages.size }
                fun go(page: Int) { scope.launch { pager.animateScrollToPage(page) } }
                fun finish(settingsPage: Boolean = false) {
                    app.scope.launch { app.settingsRepo.setTourSeen() }
                    // Swiped past the Allow page: ask now.
                    if (accessNeeded()) askPermissions()
                    if (settingsPage) onSettings()
                    onStage(Opening.NONE)
                }
                LaunchedEffect(Unit) { permissionAnswers.drop(1).collect { if (pages.getOrNull(pager.currentPage) == TourPage.ACCESS) pager.animateScrollToPage(pager.currentPage + 1) } }
                BackHandler(pager.currentPage > 0) { go(pager.currentPage - 1) }
                TourScreen(
                    pages, pager,
                    onNext = { p ->
                        when (p) {
                            TourPage.ACCESS -> if (accessNeeded()) askPermissions() else go(pager.currentPage + 1)
                            TourPage.CONNECT -> finish(settingsPage = true)
                            TourPage.READY -> finish()
                            else -> go(pager.currentPage + 1)
                        }
                    },
                    onSkip = { if (settings.device != null && !access) finish() else go(pages.indexOfFirst { it.image == null }.coerceAtLeast(0)) },
                    onDemo = { app.startDemo(electric = false); finish() },
                )
            }
            Opening.GUIDE -> {
                val settings by app.settings.collectAsState()
                var tab by rememberSaveable { mutableStateOf(GuideTab.FEATURES) }
                BackHandler { onStage(Opening.NONE) }
                GuideScreen(
                    tab, { tab = it }, settings.wakeWord && app.assistant.wakeAvailable, { onStage(Opening.NONE) },
                    onPage = { p -> onStage(Opening.NONE); app.assistant.showPage(p) },
                    onCommand = { q -> onStage(Opening.NONE); app.assistant.ask(q) },
                )
            }
            Opening.NONE -> Unit
        }
    }
}

@Composable
private fun QuickStart(app: VLinkApp, onOpen: () -> Unit, onGuide: () -> Unit) {
    val s by app.store.state.collectAsState()
    val settings by app.settings.collectAsState()
    val camera by app.cameraGranted.collectAsState()
    val cameraOn by app.vision.running.collectAsState()
    val fill = remember { Animatable(0f) }
    // The clock decides, not the animation: with animations off in Android, that one ends at once.
    LaunchedEffect(Unit) { launch { fill.animateTo(1f, tween(QUICK_START_MS, easing = LinearEasing)) }; delay(QUICK_START_MS.toLong()); onOpen() }
    val link = when {
        s.link.state == LinkState.CONNECTED -> ReadyItem("VLink adapter", if (s.link.simulated) "Demo car" else "Connected", Ready.OK)
        settings.device == null -> ReadyItem("VLink adapter", "Not set up", Ready.OFF)
        !app.scanner.isEnabled -> ReadyItem("VLink adapter", "Bluetooth is off", Ready.OFF)
        else -> ReadyItem("VLink adapter", "Connecting", Ready.WAIT)
    }
    val road = when {
        !settings.roadCamera -> ReadyItem("Road camera", "Off", Ready.OFF)
        !camera -> ReadyItem("Road camera", "Needs access", Ready.OFF)
        else -> ReadyItem("Road camera", if (cameraOn) "Running" else "Ready", Ready.OK)
    }
    val fix = s.gps?.takeIf { System.currentTimeMillis() - it.timeMs < 10_000 }
    val gps = if (fix != null) ReadyItem("GPS", "Ready", Ready.OK) else ReadyItem("GPS", "Searching", Ready.WAIT)
    QuickStartScreen(listOf(link, road, gps), { fill.value }, onOpen, onGuide)
}
