package com.dreyev.vlink

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import com.dreyev.vlink.obd.SectionAverage
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState
import com.dreyev.vlink.ui.AverageSpeedCard
import com.dreyev.vlink.ui.BottomTabs
import com.dreyev.vlink.ui.C
import com.dreyev.vlink.ui.EnginePill
import com.dreyev.vlink.ui.LandscapeDashboard
import com.dreyev.vlink.ui.LocalDriveExtra
import com.dreyev.vlink.ui.LocalTpmsNote
import com.dreyev.vlink.ui.ManeuverLogState
import com.dreyev.vlink.ui.ScreenHeader
import com.dreyev.vlink.ui.Tab
import com.dreyev.vlink.ui.TabletPortraitPage
import com.dreyev.vlink.ui.TpmsNoteData
import com.dreyev.vlink.ui.VLinkTheme
import com.dreyev.vlink.ui.linkSubtitle
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The dashboard pages on tablets, from the smallest Galaxy Tab window (about 1200 × 750 dp) to the largest (about 1480 × 924 dp). */
class TabletScreenshotTest {
    @Before fun offlineMaps() { com.dreyev.vlink.ui.MapsSwitch.offline = true }

    @get:Rule
    val paparazzi = Paparazzi(maxPercentDifference = 0.1)

    private enum class Size(val w: Int, val h: Int) { SMALL(1200, 750), MEDIUM(1280, 800), LARGE(1480, 924) }

    private val log = ManeuverLogState(active = true, marks = 2, onMark = {})

    private fun shot(tab: Tab, size: Size, landscape: Boolean, ev: Boolean = true, running: Boolean = false, note: Boolean = false) {
        val w = if (landscape) size.w else size.h
        val h = if (landscape) size.h else size.w
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(
            screenWidth = w, screenHeight = h, xdpi = 160, ydpi = 160, density = Density.MEDIUM,
            orientation = if (landscape) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT,
        ))
        val s = TestStates.simulated().let { if (ev) TestStates.ev(it) else it }
        val now = System.currentTimeMillis()
        val avg: @Composable () -> Unit = {
            val st = if (running) SectionAverage.Status(true, 0, 460.0, 13.4, 104.6, 96.5, 38.0, 82.0, SectionAverage.Level.OVER) else null
            AverageSpeedCard(st, UnitPrefs(), 88.5, 8.0, {}, {}, {}, {}, Modifier.fillMaxWidth())
        }
        paparazzi.snapshot {
            VLinkTheme {
                CompositionLocalProvider(LocalDriveExtra provides avg, LocalTpmsNote provides if (note) TpmsNoteData("Dec 8: FL and RR swapped; new sensor at RL.", true) else null) {
                    // 24 dp for the status bar and 16 dp for the gesture bar, as on the device.
                    Box(Modifier.fillMaxSize().background(C.bg).padding(top = 24.dp, bottom = 16.dp)) { if (landscape) Landscape(s, tab, now) else Portrait(s, tab, now) }
                }
            }
        }
    }

    @Composable private fun Landscape(s: VehicleState, tab: Tab, now: Long) =
        LandscapeDashboard(s, UnitPrefs(), tab, {}, TestStates.trail, now, false, {}, {}, {}, {}, {}, maneuverLog = log, camera = {}, tablet = true)

    @Composable private fun Portrait(s: VehicleState, tab: Tab, now: Long) = Column(Modifier.fillMaxSize()) {
        ScreenHeader(tab.title, linkSubtitle(s), C.green, {}) { EnginePill(s) }
        Box(Modifier.fillMaxWidth().weight(1f)) { TabletPortraitPage(tab, s, UnitPrefs(), now, {}, {}, log) }
        BottomTabs(Tab.entries, tab) {}
    }

    @Test fun driveLandscape() = shot(Tab.DRIVE, Size.MEDIUM, true)
    @Test fun driveLandscapeSmallMeasuring() = shot(Tab.DRIVE, Size.SMALL, true, running = true)
    @Test fun driveLandscapeLarge() = shot(Tab.DRIVE, Size.LARGE, true)
    @Test fun driveLandscapeGas() = shot(Tab.DRIVE, Size.MEDIUM, true, ev = false)
    @Test fun drivePortrait() = shot(Tab.DRIVE, Size.MEDIUM, false)
    @Test fun drivePortraitSmallMeasuring() = shot(Tab.DRIVE, Size.SMALL, false, running = true)
    @Test fun drivePortraitGas() = shot(Tab.DRIVE, Size.MEDIUM, false, ev = false)

    @Test fun dynamicsLandscape() = shot(Tab.DYNAMICS, Size.MEDIUM, true, ev = false)
    @Test fun dynamicsLandscapeSmall() = shot(Tab.DYNAMICS, Size.SMALL, true)
    @Test fun dynamicsLandscapeLarge() = shot(Tab.DYNAMICS, Size.LARGE, true, ev = false)
    @Test fun dynamicsPortrait() = shot(Tab.DYNAMICS, Size.MEDIUM, false, ev = false)

    @Test fun tiresLandscape() = shot(Tab.TIRES, Size.MEDIUM, true, ev = false)
    @Test fun tiresLandscapeSmallNote() = shot(Tab.TIRES, Size.SMALL, true, note = true)
    @Test fun tiresPortrait() = shot(Tab.TIRES, Size.MEDIUM, false, ev = false)
    @Test fun tiresPortraitSmallNote() = shot(Tab.TIRES, Size.SMALL, false, note = true)

    @Test fun vehicleLandscape() = shot(Tab.VEHICLE, Size.MEDIUM, true)
    @Test fun vehicleLandscapeSmall() = shot(Tab.VEHICLE, Size.SMALL, true)
    @Test fun vehicleLandscapeGas() = shot(Tab.VEHICLE, Size.LARGE, true, ev = false)
    @Test fun vehiclePortrait() = shot(Tab.VEHICLE, Size.MEDIUM, false)
    @Test fun vehiclePortraitSmallGas() = shot(Tab.VEHICLE, Size.SMALL, false, ev = false)
}
