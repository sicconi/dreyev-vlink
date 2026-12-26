package com.dreyev.vlink

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.height
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import com.android.resources.ScreenOrientation
import com.dreyev.vlink.obd.Elm327
import com.dreyev.vlink.obd.GpsFix
import com.dreyev.vlink.obd.ManufacturerProfile
import com.dreyev.vlink.obd.ObdPoller
import com.dreyev.vlink.obd.Accel3
import com.dreyev.vlink.obd.Reading
import com.dreyev.vlink.obd.SimulatedElm327
import com.dreyev.vlink.obd.Source
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.UnitSystem
import com.dreyev.vlink.obd.TempUnit
import com.dreyev.vlink.obd.VehicleState
import com.dreyev.vlink.obd.VehicleStore
import com.dreyev.vlink.ui.FitToHeight
import com.dreyev.vlink.ui.DynamicsScreen
import com.dreyev.vlink.ui.DynamicsLandscape
import com.dreyev.vlink.ui.BottomTabs
import com.dreyev.vlink.ui.C
import com.dreyev.vlink.ui.DriveLandscape
import com.dreyev.vlink.ui.DriveScreen
import com.dreyev.vlink.ui.EnginePill
import com.dreyev.vlink.ui.ScreenHeader
import com.dreyev.vlink.ui.Tab
import com.dreyev.vlink.ui.ThemeMode
import com.dreyev.vlink.ui.TiresLandscape
import com.dreyev.vlink.ui.TiresScreen
import com.dreyev.vlink.ui.VLinkTheme
import com.dreyev.vlink.ui.MapScreen
import com.dreyev.vlink.ui.VehicleScreen
import com.dreyev.vlink.ui.linkSubtitle
import com.dreyev.vlink.ui.linkTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Renders each dashboard screen with data that went through the real simulator → parser → poller path. */
class ScreenshotTest {
    @Before fun offlineMaps() { com.dreyev.vlink.ui.MapsSwitch.offline = true }

    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5, maxPercentDifference = 0.1)

    private fun portrait(tab: Tab, u: UnitPrefs = UnitPrefs(), theme: ThemeMode = ThemeMode.DARK, ev: Boolean = false,
                         assistant: com.dreyev.vlink.data.Assistant.State? = null, tpms: com.dreyev.vlink.ui.TpmsNoteData? = null) {
        val s = TestStates.simulated().let { if (ev) TestStates.ev(it) else it }
        val now = System.currentTimeMillis()
        paparazzi.snapshot {
            VLinkTheme(theme) {
              androidx.compose.runtime.CompositionLocalProvider(com.dreyev.vlink.ui.LocalAssistantButton provides
                  if (assistant == null) null else ({ com.dreyev.vlink.ui.MicButton(assistant) {} }), com.dreyev.vlink.ui.LocalTpmsNote provides tpms) {
              Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().background(C.bg)) {
                    val (title, dot) = linkTitle(s)
                    ScreenHeader(if (tab == Tab.DRIVE) title else tab.title, linkSubtitle(s), dot, {}) { EnginePill(s) }
                    if (tab == Tab.MAP) Box(Modifier.fillMaxWidth().weight(1f)) { MapScreen(s, u, TestStates.trail) {} }
                    else FitToHeight(Modifier.fillMaxWidth().weight(1f)) {
                        Box(Modifier.fillMaxWidth()) {
                            when (tab) {
                                Tab.DRIVE -> DriveScreen(s, u, now, {}, {})
                                Tab.DYNAMICS -> DynamicsScreen(s, u)
                                Tab.TIRES -> TiresScreen(s, u, now)
                                Tab.VEHICLE -> VehicleScreen(s, u, TestStates.trail)
                                Tab.MAP, Tab.CAMERA -> Unit
                            }
                        }
                    }
                    BottomTabs(Tab.entries, tab) {}
                }
                if (assistant != null) com.dreyev.vlink.ui.AssistantPanel(assistant, {}, {})
              }
              }
            }
        }
    }

    @Test fun drivePortrait() = portrait(Tab.DRIVE)
    @Test fun assistantAnswer() = portrait(Tab.VEHICLE, ev = true, assistant = com.dreyev.vlink.data.Assistant.State.Answer(
        "What's the battery temperature?", "The battery averages 77 °F, with the hottest module at 79 °F. That's a comfortable range.", "3.6 Flash · 2.4 s"))
    @Test fun assistantLocal() = portrait(Tab.DYNAMICS, assistant = com.dreyev.vlink.data.Assistant.State.Answer("Mark this moment", "Marked.", "On phone · 0.1 s", local = true))
    @Test fun assistantThinking() = portrait(Tab.DRIVE, assistant = com.dreyev.vlink.data.Assistant.State.Thinking("What's the hottest battery module?"))
    @Test fun assistantFollowUp() = portrait(Tab.TIRES, assistant = com.dreyev.vlink.data.Assistant.State.Listening(followUp = true, previous = "Tires."))
    @Test fun assistantListening() = portrait(Tab.TIRES, theme = ThemeMode.LIGHT, assistant = com.dreyev.vlink.data.Assistant.State.Listening("show me the"))
    @Test fun tiresPortrait() = portrait(Tab.TIRES)
    @Test fun tiresSensorsSwapped() = portrait(Tab.TIRES, ev = true, tpms = com.dreyev.vlink.ui.TpmsNoteData("Dec 8: FL and RR swapped; new sensor at RL.", true))
    @Test fun vehiclePortrait() = portrait(Tab.VEHICLE)
    @Test fun dynamicsPortrait() = portrait(Tab.DYNAMICS)
    @Test fun dynamicsLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.simulated()
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { FitToHeight(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth()) { DynamicsLandscape(s, UnitPrefs()) } } } } }
    }
    @Test fun dynamicsLandscapeLogging() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.simulated()
        val m = com.dreyev.vlink.ui.ManeuverLogState(active = true, marks = 2, onMark = {})
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { FitToHeight(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth()) { DynamicsLandscape(s, UnitPrefs(), m) } } } } }
    }
    @Test fun vehicleIoniq5() = portrait(Tab.VEHICLE, ev = true)
    /** Full landscape screen with the header, while the adapter is lost (demo at a desk). */
    @Test fun landscapeReconnecting() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val base = TestStates.ev(TestStates.simulated())
        val s = base.copy(link = base.link.copy(state = com.dreyev.vlink.obd.LinkState.ERROR, message = "Adapter not responding, retrying in 5 s"))
        paparazzi.snapshot {
            VLinkTheme {
                Column(Modifier.fillMaxSize().background(C.bg)) {
                    androidx.compose.foundation.layout.Row(
                        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp),
                    ) {
                        com.dreyev.vlink.ui.LogoChip()
                        com.dreyev.vlink.ui.LinkIcon(s) {}
                        Box(Modifier.weight(1f).clipToBounds(), contentAlignment = androidx.compose.ui.Alignment.CenterEnd) { com.dreyev.vlink.ui.LandscapeStatus(s) }
                        com.dreyev.vlink.ui.TopTabs(Tab.entries, Tab.DRIVE) {}
                        com.dreyev.vlink.ui.MicButton(com.dreyev.vlink.data.Assistant.State.Idle, true) {}
                        com.dreyev.vlink.ui.SettingsButton {}
                    }
                    FitToHeight(Modifier.fillMaxWidth().weight(1f)) { Box(Modifier.fillMaxWidth()) { DriveLandscape(s, UnitPrefs(), {}, {}) } }
                }
            }
        }
    }

    @Test fun vehicleLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { FitToHeight(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth()) { com.dreyev.vlink.ui.VehicleLandscape(s, UnitPrefs(), TestStates.trail) } } } } }
    }
    @Test fun mapPortrait() = portrait(Tab.MAP)
    @Test fun driveLight() = portrait(Tab.DRIVE, theme = ThemeMode.LIGHT)
    @Test fun tiresLight() = portrait(Tab.TIRES, theme = ThemeMode.LIGHT)
    @Test fun vehicleLight() = portrait(Tab.VEHICLE, theme = ThemeMode.LIGHT)
    @Test fun driveMetric() = portrait(Tab.DRIVE, UnitPrefs(UnitSystem.METRIC, TempUnit.C))

    @Test fun driveIoniq5() {
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot {
            VLinkTheme {
                Column(Modifier.fillMaxSize().background(C.bg)) {
                    ScreenHeader("VLink connected", "Bluetooth Classic · ELM327 · 14 Hz", C.green, {}) { EnginePill(s) }
                    FitToHeight(Modifier.fillMaxWidth().weight(1f)) { Box(Modifier.fillMaxWidth()) { DriveScreen(s, UnitPrefs(), System.currentTimeMillis(), {}, {}) } }
                    BottomTabs(Tab.entries, Tab.DRIVE) {}
                }
            }
        }
    }

    @Test fun driveIoniq5Regen() {
        val t = System.currentTimeMillis()
        val s = TestStates.ev(TestStates.simulated()).copy(
            hvPowerKw = Reading(-38.0, Source.MFR, "7E4", t), rearMotorKw = Reading(-30.0, Source.MFR, "7E3", t),
            motorRpmFront = Reading(0.0, Source.MFR, "7E4", t),
        ).let { it.copy(efficiency = it.efficiency?.copy(instant = null, recovering = true)) }
        paparazzi.snapshot {
            VLinkTheme {
                Column(Modifier.fillMaxSize().background(C.bg)) {
                    ScreenHeader("VLink connected", "Bluetooth Classic · ELM327 · 14 Hz", C.green, {}) { EnginePill(s) }
                    FitToHeight(Modifier.fillMaxWidth().weight(1f)) { Box(Modifier.fillMaxWidth()) { DriveScreen(s, UnitPrefs(), t, {}, {}) } }
                    BottomTabs(Tab.entries, Tab.DRIVE) {}
                }
            }
        }
    }

    @Test fun mapLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { MapScreen(s, UnitPrefs(), TestStates.trail) {} } } }
    }

    @Test fun privacyLink() = paparazzi.snapshot { VLinkTheme { Column(Modifier.background(C.bg).padding(16.dp)) { com.dreyev.vlink.ui.PrivacyLink() } } }

    /** The live map's buttons: none may cover another, on a short phone and before the first fix too. */
    @Test fun mapButtonsLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxWidth().height(280.dp).background(C.bg)) { MapScreen(s, UnitPrefs(), TestStates.trail, controls = true) {} } } }
    }
    /** As tall as the map on a Samsung A55. */
    @Test fun mapButtonsLandscapeA55() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxWidth().height(313.dp).background(C.bg)) { MapScreen(s, UnitPrefs(), TestStates.trail, controls = true) {} } } }
    }
    @Test fun mapButtonsPortrait() {
        val s = TestStates.ev(TestStates.simulated()).copy(gps = null)
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxWidth().height(640.dp).background(C.bg)) { MapScreen(s, UnitPrefs(), emptyList(), controls = true) {} } } }
    }

    @Test fun driveLandscapeIoniq5() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { FitToHeight(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth()) { DriveLandscape(s, UnitPrefs(), {}, {}) } } } } }
    }

    @Test fun driveLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.simulated()
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { FitToHeight(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth()) { DriveLandscape(s, UnitPrefs(), {}, {}) } } } } }
    }

    @Test fun tiresLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.simulated()
        paparazzi.snapshot { VLinkTheme { Box(Modifier.fillMaxSize().background(C.bg)) { FitToHeight(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth()) { TiresLandscape(s, UnitPrefs(), System.currentTimeMillis()) } } } } }
    }

    /** Android Auto: the shared landscape dashboard on a 1240 × 600 @240 dpi car screen, scaled like the car presenter. */
    private fun car(tab: Tab, live: com.dreyev.vlink.obd.ManeuverEvent? = null, reject: Boolean = false) {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(screenWidth = 1240, screenHeight = 600, xdpi = 240, ydpi = 240,
            density = com.android.resources.Density.HIGH, orientation = ScreenOrientation.LANDSCAPE))
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(minOf(1.5f, 1240 / 900f, 600 / 412f), 1f)) {
                        com.dreyev.vlink.ui.LandscapeDashboard(s, UnitPrefs(), tab, {}, TestStates.trail, System.currentTimeMillis(), false, {}, {}, {}, {}, {}, headerEnd = 64.dp, liveEvent = live, onRejectLive = if (reject) ({ _ -> }) else null)
                    }
                }
            }
        }
    }
    @Test fun carDrive() = car(Tab.DRIVE)
    @Test fun carDriveManeuverChip() = car(
        Tab.DRIVE,
        com.dreyev.vlink.obd.ManeuverEvent(com.dreyev.vlink.obd.ManeuverType.LANE_CHANGE_UNSIGNALED, 1, 0, 5_000, 100.0, 3.2, 3.2, 2.0, 0.06, 0.0, false, false),
    )
    /** Phone landscape: the chip has a "Not right" button. */
    @Test fun dynamicsManeuverChipReject() = car(
        Tab.DYNAMICS,
        com.dreyev.vlink.obd.ManeuverEvent(com.dreyev.vlink.obd.ManeuverType.QUICK_LANE_CHANGE, -1, 0, 2_000, 100.0, -3.2, -3.2, -3.0, 0.25, 0.0, false, false),
        reject = true,
    )
    @Test fun carDynamics() = car(Tab.DYNAMICS)
    @Test fun carTires() = car(Tab.TIRES)
    @Test fun carVehicle() = car(Tab.VEHICLE)
    @Test fun carMap() = car(Tab.MAP)

    /** Parked on a DC charger: power reads CHARGING, efficiency says CHARGING (not regen). */
    @Test fun carDriveCharging() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(screenWidth = 1240, screenHeight = 600, xdpi = 240, ydpi = 240,
            density = com.android.resources.Density.HIGH, orientation = ScreenOrientation.LANDSCAPE))
        val base = TestStates.ev(TestStates.simulated())
        val t = System.currentTimeMillis()
        val s = base.copy(
            hvPowerKw = com.dreyev.vlink.obd.Reading(-142.0, com.dreyev.vlink.obd.Source.MFR, "7E4", t),
            speedKmh = com.dreyev.vlink.obd.Reading(0.0, com.dreyev.vlink.obd.Source.MFR, "7B3", t),
            efficiency = base.efficiency?.copy(instant = null, charging = true),
        )
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(minOf(1.5f, 1240 / 900f, 600 / 412f), 1f)) {
                        com.dreyev.vlink.ui.LandscapeDashboard(s, UnitPrefs(), Tab.DRIVE, {}, TestStates.trail, t, false, {}, {}, {}, {}, null)
                    }
                }
            }
        }
    }

    @Test fun maneuverDetails() {
        val e = com.dreyev.vlink.obd.ManeuverEvent(com.dreyev.vlink.obd.ManeuverType.LANE_CHANGE_UNSIGNALED, 1, 1_796_254_797_200, 1_796_254_801_200, 104.0, 2.35, 2.35, 1.8, 0.074, 0.0, false, false, fitT = 10.6)
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) { com.dreyev.vlink.ui.ManeuverDetailsCard(com.dreyev.vlink.data.ManeuverLogger.Reviewed(e.startMs, e), UnitPrefs(), com.dreyev.vlink.obd.ManeuverTuning(), {}, {}, android.net.Uri.parse("content://clip")) {} }
                }
            }
        }
    }
    @Test fun nearMissDetails() {
        val e = com.dreyev.vlink.obd.ManeuverEvent(
            com.dreyev.vlink.obd.ManeuverType.NEAR_MISS_SWERVE, 1, 1_796_254_797_200, 1_796_254_799_600, 62.0, 0.8, 0.8, 4.0, 0.21, 0.0, false, false,
            peakDecelG = 0.68, minTtcS = 0.8, minHeadwayS = 0.5, minDistanceM = 8.5, leadLabel = "car", swerved = true, swerveM = 0.8,
            driverLook = "looking away", driverOffRoadS = 1.9, driverGlanceS = 2.3, driverEyesClosedS = 0.0,
        )
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    com.dreyev.vlink.ui.ManeuverChip(e, Modifier.align(androidx.compose.ui.Alignment.TopCenter).padding(top = 24.dp)) {}
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) { com.dreyev.vlink.ui.ManeuverDetailsCard(com.dreyev.vlink.data.ManeuverLogger.Reviewed(e.startMs, e), UnitPrefs(), com.dreyev.vlink.obd.ManeuverTuning(), {}, {}, android.net.Uri.parse("content://clip")) {} }
                }
            }
        }
    }

    @Test fun speedLimitGauge() {
        val now = System.currentTimeMillis()
        val us = com.dreyev.vlink.obd.SpeedLimit(55 * 1.609344, true, "I 95", 1)
        val eu = com.dreyev.vlink.obd.SpeedLimit(90.0, false, null, 2)
        fun st(kmh: Double, l: com.dreyev.vlink.obd.SpeedLimit) = com.dreyev.vlink.obd.VehicleState(
            speedKmh = com.dreyev.vlink.obd.Reading(kmh, com.dreyev.vlink.obd.Source.OBD, "0D", now),
            speedLimit = com.dreyev.vlink.obd.Reading(l, com.dreyev.vlink.obd.Source.PHONE, "OSM", now),
        )
        paparazzi.snapshot {
            VLinkTheme {
                androidx.compose.foundation.layout.Row(Modifier.fillMaxSize().background(com.dreyev.vlink.ui.C.bg).padding(8.dp)) {
                    com.dreyev.vlink.ui.EvSpeedGauge(st(100.0, us), UnitPrefs(), 184.dp)
                    com.dreyev.vlink.ui.EvSpeedGauge(st(85.0, eu), UnitPrefs(UnitSystem.METRIC, TempUnit.C), 184.dp)
                }
            }
        }
    }

    @Test fun driverPanelWide() { wideDriver = true; driverPanel() }
    private var wideDriver = false

    @Test fun driverPanel() {
        val st = com.dreyev.vlink.obd.DriverState(
            0, com.dreyev.vlink.obd.Attention.DISTRACTED, true, false, false, 2.4, 2.4, 3.1, 0.04, 15.0, 160.0, 0, -22.0, -18.0, 0.12, 0.55, yawns15Min = 1, mouthOpen = 0.62, yawning = true, kss = 6.8, eyeLeft = 0.1, eyeRight = 0.7,
        )
        val bmp = fakeCabinFrame()
        val eyes = listOf(0.35f to 0.42f, 0.42f to 0.40f, 0.48f to 0.42f, 0.58f to 0.42f, 0.64f to 0.40f, 0.70f to 0.42f)
        if (wideDriver) {
            paparazzi.snapshot {
                VLinkTheme {
                    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF2A3A4A))) {
                        com.dreyev.vlink.ui.DriverPanelContent(st, com.dreyev.vlink.data.DriverCam.View(bmp, eyes, android.graphics.RectF(0.30f, 0.28f, 0.74f, 0.80f), 18, 10f, listOf(0.5f to 0.55f, 0.68f to 0.57f, 0.52f to 0.38f, 0.42f to 0.62f), eyes.take(3), eyes.drop(3), android.graphics.RectF(0.42f, 0.66f, 0.6f, 0.78f)), null, Modifier.align(androidx.compose.ui.Alignment.BottomCenter).padding(8.dp), wide = true)
                    }
                }
            }
            return
        }
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
                    com.dreyev.vlink.ui.DriverPanelContent(st, com.dreyev.vlink.data.DriverCam.View(bmp, eyes, android.graphics.RectF(0.30f, 0.28f, 0.74f, 0.80f), 18, 10f, listOf(0.5f to 0.55f, 0.68f to 0.57f, 0.52f to 0.38f, 0.42f to 0.62f), eyes.take(3), eyes.drop(3), android.graphics.RectF(0.42f, 0.66f, 0.6f, 0.78f)), null, Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(8.dp))
                }
            }
        }
    }

    /** Large system font on a short landscape screen: the buttons must still be fully visible. */
    @Test fun maneuverDetailsLandscapeBigFont() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE, fontScale = 1.3f))
        val e = com.dreyev.vlink.obd.ManeuverEvent(com.dreyev.vlink.obd.ManeuverType.DRIFT_CORRECTED, 1, 1_796_254_797_200, 1_796_254_801_200, 104.0, 2.35, 2.35, 1.8, 0.074, 0.0, false, false, fitT = 10.6, steerReversals = 3)
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) { com.dreyev.vlink.ui.ManeuverDetailsCard(com.dreyev.vlink.data.ManeuverLogger.Reviewed(e.startMs, e), UnitPrefs(), com.dreyev.vlink.obd.ManeuverTuning(), {}, {}, android.net.Uri.parse("content://clip")) {} }
                }
            }
        }
    }

    @Test fun maneuverDetailsLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val e = com.dreyev.vlink.obd.ManeuverEvent(com.dreyev.vlink.obd.ManeuverType.LANE_CHANGE_UNSIGNALED, 1, 1_796_254_797_200, 1_796_254_801_200, 104.0, 2.35, 2.35, 1.8, 0.074, 0.0, false, false, fitT = 10.6)
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) { com.dreyev.vlink.ui.ManeuverDetailsCard(com.dreyev.vlink.data.ManeuverLogger.Reviewed(e.startMs, e), UnitPrefs(), com.dreyev.vlink.obd.ManeuverTuning(), {}, {}, android.net.Uri.parse("content://clip")) {} }
                }
            }
        }
    }

    /** A road scene drawn with plain shapes: a near car closing fast, a truck farther left, a far car. */
    internal fun cameraFrame(): com.dreyev.vlink.data.LiveDetector.Frame {
        val bmp = android.graphics.Bitmap.createBitmap(640, 480, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val p = android.graphics.Paint()
        p.color = 0xFF8FB4D8.toInt(); c.drawRect(0f, 0f, 640f, 216f, p)
        p.color = 0xFF55595E.toInt(); c.drawRect(0f, 216f, 640f, 480f, p)
        // Lane markings meeting at (320, 216): dashed on the left, solid on the right.
        p.color = 0xFFEEEEEE.toInt()
        fun marking(bx: Float, from: Float, to: Float) {
            fun x(y: Float, dx: Float) = 320f + (bx + dx - 320f) * (y - 216f) / 264f
            val path = android.graphics.Path().apply { moveTo(x(from, -9f), from); lineTo(x(from, 9f), from); lineTo(x(to, 9f), to); lineTo(x(to, -9f), to); close() }
            c.drawPath(path, p)
        }
        var y0 = 222f
        while (y0 < 480f) { marking(40f, y0, minOf(480f, y0 + 18f + (y0 - 216f) * 0.25f)); y0 += 30f + (y0 - 216f) * 0.5f }
        marking(600f, 220f, 480f)
        p.color = 0xFF2B3A55.toInt(); c.drawRect(270f, 250f, 380f, 340f, p)
        p.color = 0xFFDDDDDD.toInt(); c.drawRect(70f, 170f, 200f, 320f, p)
        p.color = 0xFF883333.toInt(); c.drawRect(420f, 235f, 460f, 268f, p)
        val model = laneModelView()
        fun v(id: Int, l: Float, t: Float, r: Float, b: Float, label: String, d: Float, ttc: Float?) =
            com.dreyev.vlink.obd.TrackedVehicle(id, com.dreyev.vlink.obd.VisionBox(l, t, r, b, label, 0.8f), d, ttc, 10)
        return com.dreyev.vlink.data.LiveDetector.Frame(bmp, listOf(
            v(1, 270f, 250f, 380f, 340f, "car", 8.6f, 1.8f),
            v(2, 70f, 170f, 200f, 320f, "truck", 11.4f, 3.2f),
            v(3, 420f, 235f, 460f, 268f, "car", 23.7f, null),
            v(4, 560f, 215f, 580f, 275f, "person", 14.2f, null),
            v(5, 395f, 60f, 410f, 102f, "traffic light", 23.8f, null),
        ), 14.6f, 38, 640, 480, 320, false, com.dreyev.vlink.data.LiveDetector.Load(11.5f, 42f, 33.5f), "CPU", model.lanes, model.overlay, model.rect, "lanes GPU 21 ms",
            mapOf(2 to com.dreyev.vlink.obd.CutInEstimator.CutIn(1.2f, 1.1f, 0.6f)))
    }

    /**
     * What the lane model would return for the drawn frame: a marking mask of the two drawn lines
     * plus the next lane's line (640×360, the frame's centered crop from row 60), fitted by the
     * real LaneMaskFitter, and the overlay the app draws.
     */
    private fun laneModelView(): com.dreyev.vlink.data.LaneModel.Result {
        val w = 640; val h = 360
        val mask = BooleanArray(w * h); val road = BooleanArray(w * h)
        for (ym in 0 until h) {
            val y = ym + 60f
            if (y < 220f) continue
            val k = (y - 216f) / 264f
            for (bx in listOf(40f, 600f, -500f)) {
                val cx = 320f + (bx - 320f) * k
                for (x in (cx - 2 - 6 * k).toInt()..(cx + 2 + 6 * k).toInt()) if (x in 0 until w) mask[ym * w + x] = true
            }
            val l = 320f + (-500f - 320f) * k; val r = 320f + (600f - 320f) * k
            for (x in maxOf(0, l.toInt()) until minOf(w, r.toInt())) road[ym * w + x] = true
        }
        val f = com.dreyev.vlink.obd.LaneMaskFitter()
        var lanes: com.dreyev.vlink.obd.LaneResult? = null
        repeat(4) { lanes = f.update(mask, w, h) }
        val ov = IntArray(320 * 180) { i ->
            val x = (i % 320) * 2; val y = (i / 320) * 2; val j = y * w + x
            if (mask[j] || mask[j + 1]) 0xE6FFE066.toInt() else if (road[j]) 0x3C3DA5FF else 0
        }
        val bmp = android.graphics.Bitmap.createBitmap(ov, 320, 180, android.graphics.Bitmap.Config.ARGB_8888)
        return com.dreyev.vlink.data.LaneModel.Result(lanes!!.mapped(1f, 60f), bmp, android.graphics.RectF(0f, 60f, 640f, 420f), 21)
    }

    /** The real lane finder on the drawn frame, as the app runs it (320 px wide grayscale). */
    private fun lanesOf(bmp: android.graphics.Bitmap): com.dreyev.vlink.obd.LaneResult {
        val small = android.graphics.Bitmap.createScaledBitmap(bmp, 320, 240, true)
        val px = IntArray(320 * 240); small.getPixels(px, 0, 320, 0, 0, 320, 240)
        val lum = IntArray(px.size) { val c = px[it]; (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8 }
        val f = com.dreyev.vlink.obd.LaneFinder()
        var r: com.dreyev.vlink.obd.LaneResult? = null
        repeat(6) { r = f.update(lum, 320, 240) }
        return r!!.scaled(2f)
    }

    @Test fun watchBanner() {
        val t = com.dreyev.vlink.obd.WatchTask(1, "large blue building on the right", false, com.dreyev.vlink.obd.WatchCamera.ROAD, 0, 600_000)
        val t2 = com.dreyev.vlink.obd.WatchTask(2, "gas station", true, com.dreyev.vlink.obd.WatchCamera.ROAD, 0, 600_000)
        val photo = android.graphics.Bitmap.createBitmap(384, 216, android.graphics.Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF8FB4D8.toInt())
            val c = android.graphics.Canvas(this); val p = android.graphics.Paint()
            p.color = 0xFF505860.toInt(); c.drawRect(0f, 150f, 384f, 216f, p)
            p.color = 0xFF2F6FD0.toInt(); c.drawRect(250f, 40f, 350f, 150f, p)
            p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 4f; p.color = 0xFF39C5FF.toInt(); c.drawRect(244f, 34f, 356f, 154f, p)
        }
        val hit = com.dreyev.vlink.obd.WatchHit(t, "right side, ahead", floatArrayOf(0.15f, 0.65f, 0.7f, 0.92f), "blue glass office block")
        paparazzi.snapshot {
            VLinkTheme {
                androidx.compose.foundation.layout.Column(Modifier.background(androidx.compose.ui.graphics.Color(0xFF202830)).padding(16.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)) {
                    com.dreyev.vlink.ui.WatchBannerContent(listOf(t, t2), null)
                    com.dreyev.vlink.ui.WatchBannerContent(listOf(t, t2), com.dreyev.vlink.data.SceneWatcher.Shown(hit, photo, 0))
                }
            }
        }
    }

    @Test fun tripEndQuestion() {
        paparazzi.snapshot {
            VLinkTheme {
                androidx.compose.foundation.layout.Column(Modifier.background(com.dreyev.vlink.ui.C.bg).padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(24.dp)) {
                    com.dreyev.vlink.ui.TripEndCard(listOf("Watching for police stations"), {}, {})
                    com.dreyev.vlink.ui.TripEndCard(listOf("Watching for a large blue building on the right", "Trip log recording", "Average speed check"), {}, {})
                }
            }
        }
    }

    @Test fun licensesPage() {
        paparazzi.snapshot { VLinkTheme { com.dreyev.vlink.ui.LicensesScreen {} } }
    }

    /** A 360x480 cabin frame with a face-like oval in it. */
    private fun fakeCabinFrame() = android.graphics.Bitmap.createBitmap(360, 480, android.graphics.Bitmap.Config.ARGB_8888).apply {
        eraseColor(0xFF303840.toInt())
        val c = android.graphics.Canvas(this)
        val p = android.graphics.Paint().apply { isAntiAlias = true; color = 0xFFC8A088.toInt() }
        c.drawOval(android.graphics.RectF(0.30f * 360, 0.28f * 480, 0.74f * 360, 0.80f * 480), p)
        p.color = 0xFF202020.toInt(); c.drawRect(0.28f * 360, 0.22f * 480, 0.76f * 360, 0.34f * 480, p)
    }

    /** The driver panel as the Camera page shows it, with made-up readings. */
    internal val fakeDriver: @androidx.compose.runtime.Composable (Modifier, Boolean) -> Unit = { m, wide ->
        val st = com.dreyev.vlink.obd.DriverState(
            0, com.dreyev.vlink.obd.Attention.DISTRACTED, true, false, false, 2.4, 2.4, 3.1, 0.04, 15.0, 160.0, 0, -22.0, -18.0, 0.12, 0.55, yawns15Min = 1, mouthOpen = 0.62, yawning = true, kss = 6.8, eyeLeft = 0.1, eyeRight = 0.7,
        )
        val bmp = fakeCabinFrame()
        val eyes = listOf(0.35f to 0.42f, 0.42f to 0.40f, 0.48f to 0.42f, 0.58f to 0.42f, 0.64f to 0.40f, 0.70f to 0.42f)
        com.dreyev.vlink.ui.DriverPanelContent(st, com.dreyev.vlink.data.DriverCam.View(bmp, eyes, android.graphics.RectF(0.30f, 0.28f, 0.74f, 0.80f), 18, 10f, listOf(0.5f to 0.55f, 0.68f to 0.57f, 0.52f to 0.38f, 0.42f to 0.62f), eyes.take(3), eyes.drop(3), android.graphics.RectF(0.42f, 0.66f, 0.6f, 0.78f)), null, m, wide)
    }

    @Test fun cameraPage() {
        val f = cameraFrame()
        paparazzi.snapshot {
            VLinkTheme {
                Column(Modifier.fillMaxSize().background(C.bg)) {
                    Box(Modifier.fillMaxWidth().weight(1f)) { com.dreyev.vlink.ui.CameraView(f, null, gpuOn = true, onLanes = { _, _, _ -> }, onGpu = {}, onAccurate = {}, cabinOn = true, onCabin = {}, driver = fakeDriver) }
                    BottomTabs(Tab.entries, Tab.CAMERA) {}
                }
            }
        }
    }

    @Test fun cameraLandscape() {
        paparazzi.unsafeUpdateConfig(DeviceConfig.PIXEL_5.copy(orientation = ScreenOrientation.LANDSCAPE))
        val f = cameraFrame()
        val s = TestStates.ev(TestStates.simulated())
        paparazzi.snapshot {
            VLinkTheme {
                Box(Modifier.fillMaxSize().background(C.bg)) {
                    com.dreyev.vlink.ui.LandscapeDashboard(s, UnitPrefs(), Tab.CAMERA, {}, TestStates.trail, System.currentTimeMillis(), false, {}, {}, {}, {}, {},
                        camera = { com.dreyev.vlink.ui.CameraView(f, null, gpuOn = true, onLanes = { _, _, _ -> }, onGpu = {}, onAccurate = {}, cabinOn = true, onCabin = {}, driver = fakeDriver) })
                }
            }
        }
    }
}
