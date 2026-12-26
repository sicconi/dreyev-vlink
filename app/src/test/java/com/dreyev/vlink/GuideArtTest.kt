package com.dreyev.vlink

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.dreyev.vlink.data.Assistant
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.ui.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Pictures of the app's own pages for the tour and the guide: the top 393 x 565 dp of a phone page.
 * Not part of the normal checks. After a page changes its look, regenerate and crop them with
 *   tools/guide-art/make.sh
 */
class GuideArtTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenWidth = 1179, screenHeight = 1695, xdpi = 480, ydpi = 480, density = Density.XXHIGH),
        snapshotHandler = storeImageWriter(File("build/guide-art")) { "$it.png" },
    )

    @Before fun onlyWhenAsked() {
        MapsSwitch.offline = true
        assumeTrue(System.getenv("VLINK_GUIDE_ART") == "1")
    }

    private fun page(tab: Tab, assistant: Assistant.State? = null) {
        // The tire page needs the wheel speeds and brake of the gas car.
        val s = TestStates.simulated().let { if (tab == Tab.TIRES) it else TestStates.ev(it) }
        val now = System.currentTimeMillis()
        shot {
            CompositionLocalProvider(LocalAssistantButton provides { MicButton(Assistant.State.Idle) {} }) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        ScreenHeader(if (tab == Tab.DRIVE) "Connected" else tab.title, "", C.green, {}) { EnginePill(s) }
                        if (tab == Tab.MAP) Box(Modifier.fillMaxWidth().weight(1f)) { MapScreen(s, UnitPrefs(), TestStates.trail) {} }
                        else FitToHeight(Modifier.fillMaxWidth().weight(1f)) {
                            Box(Modifier.fillMaxWidth()) {
                                when (tab) {
                                    Tab.DRIVE -> DriveScreen(s, UnitPrefs(), now, {}, {})
                                    Tab.DYNAMICS -> DynamicsScreen(s, UnitPrefs())
                                    Tab.TIRES -> TiresScreen(s, UnitPrefs(), now)
                                    Tab.VEHICLE -> VehicleScreen(s, UnitPrefs(), TestStates.trail)
                                    Tab.MAP, Tab.CAMERA -> Unit
                                }
                            }
                        }
                        BottomTabs(Tab.entries, tab) {}
                    }
                    if (assistant != null) AssistantPanel(assistant, {}, {})
                }
            }
        }
    }

    private fun shot(content: @Composable () -> Unit) = paparazzi.snapshot {
        VLinkTheme {
            Box(Modifier.fillMaxSize().background(C.bg).wrapContentHeight(Alignment.Top, unbounded = true)) {
                Box(Modifier.fillMaxWidth().requiredHeight(852.dp)) { content() }
            }
        }
    }

    @Test fun drive() = page(Tab.DRIVE)
    @Test fun dynamics() = page(Tab.DYNAMICS)
    @Test fun tires() = page(Tab.TIRES)
    @Test fun vehicle() = page(Tab.VEHICLE)
    @Test fun map() = page(Tab.MAP)
    @Test fun voice() = page(Tab.TIRES, Assistant.State.Answer("Show the tires", "Tires.", "On phone · 0.1 s", local = true))
    @Test fun camera() {
        val t = ScreenshotTest()
        val f = t.cameraFrame()
        shot {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().weight(1f)) { CameraView(f, null, gpuOn = true, onLanes = { _, _, _ -> }, onGpu = {}, onAccurate = {}, cabinOn = true, onCabin = {}, driver = t.fakeDriver) }
                BottomTabs(Tab.entries, Tab.CAMERA) {}
            }
        }
    }
}
