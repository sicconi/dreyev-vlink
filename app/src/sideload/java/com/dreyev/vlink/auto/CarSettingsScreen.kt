package com.dreyev.vlink.auto

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.obd.TempUnit
import com.dreyev.vlink.obd.UnitSystem
import kotlinx.coroutines.launch

/**
 * Settings on the car screen: the ones that make sense while driving. Everything else
 * (adapter, profiles, calibration, signal finder) stays on the phone.
 */
class CarSettingsScreen(carContext: CarContext, private val app: VLinkApp) : Screen(carContext) {
    private fun toggle(title: String, note: String?, on: Boolean, set: suspend (Boolean) -> Unit): Row =
        Row.Builder().setTitle(title).apply { note?.let { addText(it) } }
            .setToggle(Toggle.Builder { v -> app.scope.launch { set(v); invalidate() } }.setChecked(on).build())
            .build()

    private fun action(title: String, note: String, run: () -> Unit): Row =
        Row.Builder().setTitle(title).addText(note).setOnClickListener {
            run()
            CarToast.makeText(carContext, "$title: done", CarToast.LENGTH_SHORT).show()
        }.build()

    override fun onGetTemplate(): Template {
        val s = app.settings.value
        val repo = app.settingsRepo
        val list = ItemList.Builder()
            .addItem(toggle("Metric units", "km/h, km, kPa instead of mph, miles, psi", s.units.system == UnitSystem.METRIC) {
                repo.setUnitSystem(if (it) UnitSystem.METRIC else UnitSystem.IMPERIAL)
            })
            .addItem(toggle("Temperature in °C", null, s.units.temp == TempUnit.C) { repo.setTempUnit(if (it) TempUnit.C else TempUnit.F) })
            .addItem(toggle("Satellite map", null, s.mapSatellite) { repo.setMapSatellite(it) })
            .addItem(toggle("Keep phone screen on", "Only while the car is READY", s.keepScreenOn) { repo.setKeepScreenOn(it) })
            .addItem(action("Reset trip efficiency", "Starts a new trip average") { app.efficiency.resetTrip() })
            .addItem(action("Clear map trail", "Erases the driven path on the map") { app.location.clearTrail() })
            .build()
        return ListTemplate.Builder()
            .setTitle("Settings")
            .setHeaderAction(Action.BACK)
            .setSingleList(list)
            .build()
    }
}
