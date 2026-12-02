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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
) {
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LogoChip()
            // Icon instead of the status text, which wrapped ("Reconnecting…") and squeezed the page.
            LinkIcon(s) { onSettings?.invoke() }
            Spacer(Modifier.weight(1f))
            LandscapeStatus(s)
            TopTabs(Tab.entries, tab, onTab)
            if (onSettings != null) SettingsButton(onSettings)
            if (headerEnd > 0.dp) Spacer(Modifier.width(headerEnd))
        }
        if (tab == Tab.MAP) Box(Modifier.fillMaxWidth().weight(1f)) { MapScreen(s, u, trail, mapSatellite, onMapSatellite, onClearTrail) }
        else FitToHeight(Modifier.fillMaxWidth().weight(1f)) {
            Box(Modifier.fillMaxWidth()) {
                when (tab) {
                    Tab.DYNAMICS -> DynamicsLandscape(s, u, maneuverLog)
                    Tab.TIRES -> TiresLandscape(s, u, now)
                    Tab.VEHICLE -> VehicleLandscape(s, u, trail, onResetTrip, onResetLongTerm)
                    else -> DriveLandscape(s, u, onResetTrip, onResetLongTerm)
                }
            }
        }
    }
}
