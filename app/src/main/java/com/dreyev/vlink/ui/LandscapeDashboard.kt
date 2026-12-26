package com.dreyev.vlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.VehicleState

/**
 * The landscape dashboard: header (logo, link, status, tabs) and the selected page.
 * Shared by the phone in landscape and the Android Auto screen, so both always match.
 * [onSettings] null hides the settings button (the car screen has no settings).
 */
@Composable
fun LandscapeDashboard(
    s: VehicleState,
    u: UnitPrefs,
    tab: Tab,
    onTab: (Tab) -> Unit,
    trail: List<Pair<Double, Double>>,
    now: Long,
    mapSatellite: Boolean,
    onMapSatellite: (Boolean) -> Unit,
    onClearTrail: () -> Unit,
    onResetTrip: () -> Unit,
    onResetLongTerm: () -> Unit,
    onSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
    /** Room kept free at the header's right end (the car's page button sits there). */
    headerEnd: androidx.compose.ui.unit.Dp = 0.dp,
    /** Phone only: maneuver log status and the passenger's mark button (never on the car screen). */
    maneuverLog: ManeuverLogState? = null,
    /** Lane change / correction just detected: shown as a chip over the Drive and Dynamics pages. */
    liveEvent: com.dreyev.vlink.obd.ManeuverEvent? = null,
    /** This drive's events, pinned on the map. */
    mapPins: List<MapPin> = emptyList(),
    /** Phone only: reject the event on the chip ("Not right"). Null on the car screen. */
    onRejectLive: ((com.dreyev.vlink.obd.ManeuverEvent) -> Unit)? = null,
    /** Phone only: the live Camera page. Without it (the car screen) there is no Camera tab. */
    camera: (@Composable () -> Unit)? = null,
    /** Tablet-size window: pages use the large layouts of TabletScreens.kt (never on the car screen). */
    tablet: Boolean = false,
    /** About where the phone is, for the map until the first GPS fix. */
    rough: Pair<Double, Double>? = null,
) {
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LogoChip()
            // Icon instead of the status text, which wrapped ("Reconnecting…") and squeezed the page.
            LinkIcon(s) { onSettings?.invoke() }
            // The status pills give way (clipped) before the mic and Settings buttons: those must always be on screen.
            Box(Modifier.weight(1f).clipToBounds(), contentAlignment = Alignment.CenterEnd) { LandscapeStatus(s) }
            TopTabs(if (camera != null) Tab.entries else CarTabs, tab, onTab)
            LocalAssistantButton.current?.invoke()
            if (onSettings != null) SettingsButton(onSettings)
            if (headerEnd > 0.dp) Spacer(Modifier.width(headerEnd))
        }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (tab == Tab.CAMERA && camera != null) camera()
            else if (tab == Tab.MAP) {
                // Phone: tap a pin for the event's details and a thumbs-down. The car map has no review.
                var picked by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf<Long?>(null) }
                val pins = if (maneuverLog != null) maneuverPins(maneuverLog.review, u, withRejected = true) else mapPins
                MapScreen(s, u, trail, mapSatellite, onMapSatellite, pins, if (maneuverLog != null) ({ id: Long -> picked = id }) else null, rough = rough, onClear = onClearTrail)
                val log = maneuverLog
                val r = log?.review?.firstOrNull { it.id == picked }
                if (log != null && r != null) ManeuverDetailsDialog(r, u, log.tuning, log.onObject, log.onUndo, log.clips[r.id]) { picked = null }
            }
            else if (tablet) TabletLandscapePage(tab, s, u, now, onResetTrip, onResetLongTerm, maneuverLog)
            else FitToHeight(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {
                    when (tab) {
                        Tab.DYNAMICS -> DynamicsLandscape(s, u, maneuverLog)
                        Tab.TIRES -> TiresLandscape(s, u, now)
                        Tab.VEHICLE -> VehicleLandscape(s, u, trail, onResetTrip, onResetLongTerm)
                        else -> DriveLandscape(s, u, onResetTrip, onResetLongTerm)
                    }
                }
            }
            // Over every page, so the driver sees it whichever page is up.
            liveEvent?.let { ev -> ManeuverChip(ev, Modifier.align(Alignment.TopCenter).padding(top = 4.dp), onRejectLive?.let { r -> { r(ev) } }) }
        }
    }
}
