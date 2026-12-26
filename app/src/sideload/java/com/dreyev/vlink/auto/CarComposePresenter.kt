package com.dreyev.vlink.auto

import android.app.Presentation
import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.AppLog
import com.dreyev.vlink.ui.C
import com.dreyev.vlink.ui.LandscapeDashboard
import com.dreyev.vlink.ui.Tab
import com.dreyev.vlink.ui.ThemeMode
import com.dreyev.vlink.ui.VLinkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Draws the phone's landscape dashboard (the very same Compose screens) on the Android Auto
 * surface. A car app only gets a Surface, so the screens live in a [Presentation] on a private
 * [VirtualDisplay] whose output is that surface. The layout is scaled so the car screen shows
 * the same proportions as a phone in landscape (about 900 × 412 dp).
 */
class CarComposePresenter(private val context: Context, private val app: VLinkApp) {
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var owner: Owner? = null

    /** The page on screen; the action strip and taps on the header tabs both change it. */
    var tab by mutableStateOf(Tab.DRIVE)
    /** Gear button in the header, next to the page tabs (opens the car settings screen). */
    var onSettings: (() -> Unit)? = null

    val isShowing get() = presentation?.isShowing == true

    fun show(surface: Surface, width: Int, height: Int, dpi: Int, visible: Rect): Boolean {
        if (isShowing) return true
        return try {
            val dm = context.getSystemService(DisplayManager::class.java)
            val vd = dm.createVirtualDisplay("vlink-car-dash", width, height, dpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
            display = vd
            val o = Owner().also { owner = it }
            val p = object : Presentation(context, vd.display) {
                override fun onCreate(savedInstanceState: Bundle?) {
                    super.onCreate(savedInstanceState)
                    val view = ComposeView(getContext()).apply {
                        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                        setContent { CarContent(visible, width, height) }
                    }
                    window?.decorView?.let {
                        it.setViewTreeLifecycleOwner(o); it.setViewTreeSavedStateRegistryOwner(o); it.setViewTreeViewModelStoreOwner(o)
                    }
                    view.setViewTreeLifecycleOwner(o); view.setViewTreeSavedStateRegistryOwner(o); view.setViewTreeViewModelStoreOwner(o)
                    setContentView(view)
                }
            }
            o.resume()
            p.show()
            presentation = p
            true
        } catch (e: Exception) {
            AppLog.error("car: compose presenter", e)
            release()
            false
        }
    }

    /** A tap on the car screen (where the host reports one): forwarded to the Compose screens. */
    fun click(x: Float, y: Float) {
        val root = presentation?.window?.decorView ?: return
        val t = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0)
        root.dispatchTouchEvent(down); root.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
    }

    fun release() {
        try { presentation?.dismiss() } catch (_: Exception) {}
        presentation = null
        owner?.destroy(); owner = null
        display?.release(); display = null
    }

    @Composable
    private fun CarContent(visible: Rect, width: Int, height: Int) {
        val s by app.store.state.collectAsState()
        val settings by app.settings.collectAsState()
        val live by app.maneuvers.live.collectAsState()
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) { while (true) { delay(1_000); now = System.currentTimeMillis() } }
        val scope = rememberCoroutineScope()
        val trail = app.location.trail.toList()
        val real = LocalDensity.current
        // Fit a phone-landscape-sized page (900 × 412 dp) into the part of the screen the car leaves free.
        val area = if (visible.width() > 0 && visible.height() > 0) visible else Rect(0, 0, width, height)
        val scale = minOf(real.density, area.width() / 900f, area.height() / 412f).coerceAtLeast(0.6f)
        // The car is always drawn dark (night driving), whatever the phone uses.
        VLinkTheme(ThemeMode.DARK) {
            Box(Modifier.fillMaxSize().background(C.bg)) {
                CompositionLocalProvider(LocalDensity provides Density(scale, real.fontScale.coerceAtMost(1.15f))) {
                    val d = LocalDensity.current
                    Box(
                        Modifier.padding(start = with(d) { area.left.toDp() }, top = with(d) { area.top.toDp() })
                            .requiredSize(with(d) { area.width().toDp() }, with(d) { area.height().toDp() }),
                        contentAlignment = Alignment.TopStart,
                    ) {
                        CompositionLocalProvider(com.dreyev.vlink.ui.LocalDriveExtra provides { com.dreyev.vlink.ui.AverageSpeedFor(app, Modifier.fillMaxWidth()) }) {
                            LandscapeDashboard(
                                s, settings.units, tab, { tab = it }, trail, now,
                                settings.mapSatellite, { v -> scope.launch { app.settingsRepo.setMapSatellite(v) } }, { app.location.clearTrail() },
                                { app.efficiency.resetTrip() }, { app.efficiency.resetLongTerm() }, onSettings,
                                Modifier.padding(bottom = 4.dp),
                                headerEnd = 64.dp,
                                liveEvent = live,
                                camera = { com.dreyev.vlink.ui.CarCameraPage(app) },
                            )
                        }
                        // Parked: this drive's events with their clips (button bottom-left, then an overlay).
                        val review by app.maneuvers.review.collectAsState()
                        val clips by app.clips.clips.collectAsState()
                        val speed = s.speedKmh?.takeIf { now - it.timeMs < 5_000 }?.value ?: s.gps?.takeIf { now - it.timeMs < 5_000 }?.value?.speedKmh ?: 0.0
                        val parked = speed < 3.0
                        var events by remember { mutableStateOf(false) }
                        if (!parked) events = false
                        com.dreyev.vlink.ui.WatchBanner(app, Modifier.align(Alignment.TopCenter).padding(top = 56.dp))
                        if (events) com.dreyev.vlink.ui.CarEventsOverlay(review, clips) { events = false }
                        else if (parked && review.isNotEmpty()) Box(Modifier.align(Alignment.BottomStart).padding(start = 14.dp, bottom = 12.dp)) {
                            com.dreyev.vlink.ui.Pill("▶  Events (${review.size})", C.obd) { events = true }
                        }
                    }
                }
            }
        }
    }

    /** Lifecycle + saved state for the Compose view (a Presentation isn't an activity). */
    private class Owner : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
        override val viewModelStore = ViewModelStore()

        init { saved.performAttach(); saved.performRestore(null) }

        fun resume() { registry.currentState = Lifecycle.State.RESUMED }
        fun destroy() { registry.currentState = Lifecycle.State.DESTROYED; viewModelStore.clear() }
    }
}
