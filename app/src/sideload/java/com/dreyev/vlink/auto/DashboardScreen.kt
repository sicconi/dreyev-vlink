package com.dreyev.vlink.auto

import android.graphics.Rect
import android.util.Log
import android.view.Surface
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.dreyev.vlink.BuildConfig
import com.dreyev.vlink.R
import com.dreyev.vlink.data.AppLog
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.ui.Tab
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The car screen: a NavigationTemplate whose map surface we paint with [CarDashRenderer].
 * The action strip switches between the Drive, Tires, Vehicle and Map pages. The Map page hands
 * the surface to [CarMapPresenter] (a real Google map) and falls back to drawing the trace.
 */
class DashboardScreen(carContext: CarContext, private val app: VLinkApp) : Screen(carContext) {
    private val renderer = CarDashRenderer()
    private var page = CarPage.DRIVE
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var dpi = 160
    private val mapPresenter = CarMapPresenter(carContext)
    /** Main path: the phone's own landscape screens drawn on the car surface. */
    private val dash = CarComposePresenter(carContext, app).also {
        it.onSettings = { screenManager.push(CarSettingsScreen(carContext, app)) }
    }
    private var dashFailed = false
    private var mapFailed = false
    private var tick = 0
    private var visible: Rect? = null
    private var loop: Job? = null

    private val surfaceCallback = object : SurfaceCallback {
        override fun onSurfaceAvailable(container: SurfaceContainer) {
            AppLog.event("car: surface ${container.width}x${container.height} @${container.dpi}dpi, valid=${container.surface?.isValid}")
            surface = container.surface; width = container.width; height = container.height; dpi = container.dpi
            mapFailed = false; dashFailed = false
            render()
        }
        override fun onVisibleAreaChanged(visibleArea: Rect) {
            visible = Rect(visibleArea)
            // The map's padding is fixed when it attaches, so re-attach for the new area.
            if (mapPresenter.isShowing) mapPresenter.release()
            render()
        }
        override fun onStableAreaChanged(stableArea: Rect) { if (visible == null) render() }
        override fun onSurfaceDestroyed(container: SurfaceContainer) { AppLog.event("car: surface destroyed"); mapPresenter.release(); dash.release(); surface = null }
        // Taps on the car screen (hosts that report them) go to the dashboard: header tabs, Satellite, resets.
        override fun onClick(x: Float, y: Float) { if (dash.isShowing) { dash.click(x, y); invalidate() } }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                AppLog.event("car: dashboard created")
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceCallback)
            }
            override fun onStart(owner: LifecycleOwner) {
                AppLog.event("car: dashboard started")
                // ~10 fps is plenty for gauges and keeps the phone cool.
                loop = lifecycleScope.launch {
                    while (isActive) { render(); delay(100) }
                }
            }
            override fun onStop(owner: LifecycleOwner) { loop?.cancel(); loop = null; mapPresenter.release(); dash.release() }
        })
    }

    private var renderErrors = 0

    @Synchronized
    private fun render() {
        try { renderFrame() } catch (e: Exception) {
            // Never let one bad frame take the whole car screen down; log the first few.
            if (renderErrors++ < 3) AppLog.error("car: render", e)
        }
    }

    private fun renderFrame() {
        val sf = surface ?: return
        if (!sf.isValid || width == 0) return
        val area = visible?.takeIf { it.width() > 0 && it.height() > 0 } ?: Rect(0, 0, width, height)
        // The Compose dashboard redraws itself; once it is up there is nothing to do per frame.
        if (!dashFailed) {
            if (dash.isShowing) return
            if (mapPresenter.isShowing) mapPresenter.release()
            // Use the whole screen: the single page button only covers the header's right end,
            // which the dashboard leaves empty in the car.
            if (dash.show(sf, width, height, dpi, Rect(0, 0, width, height))) { AppLog.event("car: phone landscape dashboard on ${area.width()}x${area.height()}"); return }
            dashFailed = true
            AppLog.event("car: dashboard presenter failed, drawing the simple pages")
        }
        val trailNow = app.location.trail.toList() // both run on the main thread
        if (page == CarPage.MAP && BuildConfig.HAS_MAPS_KEY && !mapFailed) {
            if (!mapPresenter.isShowing && !mapPresenter.show(sf, width, height, dpi, area)) mapFailed = true
            if (!mapFailed) {
                // The map animates itself; feeding it once a second is enough.
                if (tick++ % 10 == 0) mapPresenter.update(app.store.state.value, app.settings.value.units, trailNow, com.dreyev.vlink.ui.maneuverPins(app.maneuvers.review.value, app.settings.value.units))
                return
            }
        } else if (mapPresenter.isShowing) {
            mapPresenter.release()
        }
        val canvas = try { sf.lockCanvas(null) } catch (e: Exception) { Log.w("VLink", "lockCanvas", e); return }
        try {
            renderer.draw(canvas, area, page, app.store.state.value, app.settings.value.units, trailNow)
        } finally {
            sf.unlockCanvasAndPost(canvas)
        }
    }

    // The navigation action strip holds at most four buttons, so the fourth one alternates
    // between Vehicle and Map. The current page is tinted cyan; the header tabs show all five.
    private fun pageAction(res: Int, selected: Boolean, onClick: () -> Unit): Action {
        val icon = CarIcon.Builder(IconCompat.createWithResource(carContext, res))
            .setTint(if (selected) CYAN else CarColor.createCustom(0xFFDDE3E9.toInt(), 0xFFDDE3E9.toInt()))
            .build()
        return Action.Builder().setIcon(icon).setOnClickListener { onClick(); render(); invalidate() }.build()
    }

    private fun goTo(t: Tab) {
        dash.tab = t
        page = when (t) { Tab.TIRES -> CarPage.TIRES; Tab.VEHICLE -> CarPage.VEHICLE; Tab.MAP -> CarPage.MAP; else -> CarPage.DRIVE }
        tick = 0
    }

    private companion object {
        val CYAN: CarColor = CarColor.createCustom(0xFF4CC9F0.toInt(), 0xFF4CC9F0.toInt())
    }

    override fun onGetTemplate(): Template {
        AppLog.event("car: template requested (page ${dash.tab.title})")
        // Android Auto requires at least one button on this template. One small "next page" button
        // (the header tabs show all five pages and switch directly where the car reports taps).
        val pages = com.dreyev.vlink.ui.Tab.entries.toList()
        val next = pages[(pages.indexOf(dash.tab) + 1) % pages.size]
        val strip = ActionStrip.Builder()
            .addAction(pageAction(R.drawable.ic_car_next, false) { goTo(next) })
            .build()
        return NavigationTemplate.Builder()
            .setActionStrip(strip)
            .setBackgroundColor(CarColor.createCustom(0xFF0B0E12.toInt(), 0xFF0B0E12.toInt()))
            .build()
    }
}
