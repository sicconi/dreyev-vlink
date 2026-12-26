package com.dreyev.vlink.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.dreyev.vlink.bt.LinkKind
import com.dreyev.vlink.obd.TempUnit
import com.dreyev.vlink.obd.UnitPrefs
import com.dreyev.vlink.obd.UnitSystem
import com.dreyev.vlink.ui.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "vlink_settings")

data class SavedDevice(val address: String, val name: String, val kind: LinkKind)

data class AppSettings(
    val units: UnitPrefs = UnitPrefs(),
    val device: SavedDevice? = null,
    /** "auto" = pick by VIN, else a profile id. */
    val profileId: String = "auto",
    val keepScreenOn: Boolean = true,
    val mountCalibration: String? = null,
    /** System (follow the phone), or always Dark / always Light. */
    val theme: ThemeMode = ThemeMode.SYSTEM,
    /** Reconnect to the saved adapter in the background after the phone restarts. Off by default. */
    val startAtBoot: Boolean = false,
    /** Use adapter speed-ups that pass the check on connect. */
    val fastAdapter: Boolean = true,
    /** Map page shows satellite imagery (remembered across pages and app restarts). */
    val mapSatellite: Boolean = false,
    /** Rear-camera clip around each detected maneuver (6 s before to 6 s after). Off by default. */
    val eventClips: Boolean = false,
    /** Road camera runs during every trip, whatever page is open, for near-miss detection. On by default. */
    val roadCamera: Boolean = true,
    /** Posted speed limits from OpenStreetMap: sign on the speed gauge, limit for the average check. On by default. */
    val speedLimits: Boolean = true,
    /** Camera questions and watch tasks may send camera pictures to Gemini. Off until the driver allows it. */
    val cameraToGemini: Boolean = false,
    /** In-cabin (front) camera for driver attention, alongside the road camera. */
    val cabinCamera: Boolean = false,
    /** Shortest eye closure counted as a microsleep, seconds (1-4, steps of 0.5). */
    val microsleepS: Double = 1.5,
    /** Average speed check: posted limit and how far over it the driver lets the average go (km/h). */
    val avgLimitKmh: Double = 65 * 1.609344,
    val avgMarginKmh: Double = 5 * 1.609344,
    /** Sound (tone + words) for each kind of warning. */
    val alertDistracted: Boolean = true,
    val alertDrowsy: Boolean = true,
    val alertSpeed: Boolean = true,
    /** Questions answered by Gemini Live in its own voice (falls back to the phone's voice). On by default. */
    val liveVoice: Boolean = true,
    /** Camera page: the larger, slower detector (EfficientDet-Lite2) instead of Lite0. */
    val visionAccurate: Boolean = false,
    /** Camera page: run the detector on the GPU. */
    val visionGpu: Boolean = false,
    /** Camera page: lane lines on. Off by default with the simple finder (public app), which wanders. */
    val visionLanes: Boolean = Edition.laneModel,
    /** Draw the lane lines (when off, lanes are still found and used, just not shown). */
    val visionLanesDraw: Boolean = true,
    /** Tint the "in our path" area between the lane lines. */
    val visionLaneArea: Boolean = true,
    /** Light green fill between our lane's lines. */
    val visionLaneFill: Boolean = true,
    /** Listen for "Hey Drive" (on the phone) while the car is on and the app is open. Off by default in the public app. */
    val wakeWord: Boolean = Edition.voiceModel,
    /** "Hey Drive" also when the car is off (app open), e.g. to try it at a desk. */
    val wakeWordAlways: Boolean = false,
    /** "Hey Drive" through the quiet model trained on the driver's voice (off = the beeping recognizer). */
    val wakeQuiet: Boolean = true,
    /** The first-time tour was finished; later starts show only the logo dial. */
    val tourSeen: Boolean = false,
)

/** Persisted settings (DataStore). First launch = Imperial + °F. */
class SettingsRepository(private val context: Context) {
    private object K {
        val system = stringPreferencesKey("units_system")
        val temp = stringPreferencesKey("units_temp")
        val devAddr = stringPreferencesKey("device_address")
        val devName = stringPreferencesKey("device_name")
        val devKind = stringPreferencesKey("device_kind")
        val profile = stringPreferencesKey("profile_id")
        val screenOn = booleanPreferencesKey("keep_screen_on")
        val wakeWord = booleanPreferencesKey("wake_word")
        val wakeWordAlways = booleanPreferencesKey("wake_word_always")
        val wakeQuiet = booleanPreferencesKey("wake_quiet")
        val tourSeen = booleanPreferencesKey("tour_seen")
        val mount = stringPreferencesKey("mount_calibration")
        val theme = stringPreferencesKey("theme_mode")
        val boot = booleanPreferencesKey("start_at_boot")
        val fast = booleanPreferencesKey("fast_adapter")
        val satellite = booleanPreferencesKey("map_satellite")
        val clips = booleanPreferencesKey("event_clips")
        val roadCamera = booleanPreferencesKey("road_camera")
        val speedLimits = booleanPreferencesKey("speed_limits")
        val cameraToGemini = booleanPreferencesKey("camera_to_gemini")
        val cabinCamera = booleanPreferencesKey("cabin_camera")
        val microsleepS = androidx.datastore.preferences.core.doublePreferencesKey("microsleep_s")
        val avgLimitKmh = androidx.datastore.preferences.core.doublePreferencesKey("avg_limit_kmh")
        val avgMarginKmh = androidx.datastore.preferences.core.doublePreferencesKey("avg_margin_kmh")
        val alertDistracted = booleanPreferencesKey("alert_distracted")
        val alertDrowsy = booleanPreferencesKey("alert_drowsy")
        val alertSpeed = booleanPreferencesKey("alert_speed")
        val liveVoice = booleanPreferencesKey("live_voice")
        val visionAccurate = booleanPreferencesKey("vision_accurate")
        val visionGpu = booleanPreferencesKey("vision_gpu")
        val visionLanes = booleanPreferencesKey("vision_lanes")
        val visionLanesDraw = booleanPreferencesKey("vision_lanes_draw")
        val visionLaneArea = booleanPreferencesKey("vision_lane_area")
        val visionLaneFill = booleanPreferencesKey("vision_lane_fill")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p -> p.toSettings() }

    private fun Preferences.toSettings(): AppSettings {
        val sys = this[K.system]?.let { runCatching { UnitSystem.valueOf(it) }.getOrNull() } ?: UnitSystem.IMPERIAL
        val temp = this[K.temp]?.let { runCatching { TempUnit.valueOf(it) }.getOrNull() } ?: TempUnit.F
        val addr = this[K.devAddr]
        return AppSettings(
            units = UnitPrefs(sys, temp),
            device = addr?.let {
                SavedDevice(it, this[K.devName] ?: it, runCatching { LinkKind.valueOf(this[K.devKind] ?: "") }.getOrDefault(LinkKind.CLASSIC))
            },
            profileId = this[K.profile] ?: "auto",
            keepScreenOn = this[K.screenOn] ?: true,
            mountCalibration = this[K.mount],
            theme = this[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: ThemeMode.SYSTEM,
            startAtBoot = this[K.boot] ?: false,
            fastAdapter = this[K.fast] ?: true,
            mapSatellite = this[K.satellite] ?: false,
            eventClips = this[K.clips] ?: false,
            roadCamera = this[K.roadCamera] ?: true,
            speedLimits = this[K.speedLimits] ?: true,
            cameraToGemini = this[K.cameraToGemini] ?: false,
            cabinCamera = this[K.cabinCamera] ?: false,
            microsleepS = (this[K.microsleepS] ?: 1.5).coerceIn(1.0, 4.0),
            avgLimitKmh = this[K.avgLimitKmh] ?: (65 * 1.609344),
            avgMarginKmh = this[K.avgMarginKmh] ?: (5 * 1.609344),
            alertDistracted = this[K.alertDistracted] ?: true,
            alertDrowsy = this[K.alertDrowsy] ?: true,
            alertSpeed = this[K.alertSpeed] ?: true,
            liveVoice = this[K.liveVoice] ?: true,
            visionAccurate = this[K.visionAccurate] ?: false,
            visionGpu = this[K.visionGpu] ?: false,
            visionLanes = this[K.visionLanes] ?: Edition.laneModel,
            visionLanesDraw = this[K.visionLanesDraw] ?: true,
            visionLaneArea = this[K.visionLaneArea] ?: true,
            visionLaneFill = this[K.visionLaneFill] ?: true,
            wakeWord = this[K.wakeWord] ?: Edition.voiceModel,
            wakeWordAlways = this[K.wakeWordAlways] ?: false,
            wakeQuiet = this[K.wakeQuiet] ?: true,
            tourSeen = this[K.tourSeen] ?: false,
        )
    }

    suspend fun setUnitSystem(s: UnitSystem) = context.dataStore.edit { it[K.system] = s.name }
    suspend fun setTempUnit(t: TempUnit) = context.dataStore.edit { it[K.temp] = t.name }
    suspend fun resetUnits() = context.dataStore.edit {
        it[K.system] = UnitSystem.IMPERIAL.name; it[K.temp] = TempUnit.F.name
    }
    suspend fun setDevice(d: SavedDevice?) = context.dataStore.edit {
        if (d == null) { it.remove(K.devAddr); it.remove(K.devName); it.remove(K.devKind) }
        else { it[K.devAddr] = d.address; it[K.devName] = d.name; it[K.devKind] = d.kind.name }
    }
    suspend fun setProfile(id: String) = context.dataStore.edit { it[K.profile] = id }
    suspend fun setTheme(t: ThemeMode) = context.dataStore.edit { it[K.theme] = t.name }
    suspend fun setStartAtBoot(v: Boolean) = context.dataStore.edit { it[K.boot] = v }
    suspend fun setFastAdapter(v: Boolean) = context.dataStore.edit { it[K.fast] = v }
    suspend fun setMapSatellite(v: Boolean) = context.dataStore.edit { it[K.satellite] = v }
    suspend fun setEventClips(v: Boolean) = context.dataStore.edit { it[K.clips] = v }
    suspend fun setRoadCamera(v: Boolean) = context.dataStore.edit { it[K.roadCamera] = v }
    suspend fun setSpeedLimits(v: Boolean) = context.dataStore.edit { it[K.speedLimits] = v }
    suspend fun setCameraToGemini(v: Boolean) = context.dataStore.edit { it[K.cameraToGemini] = v }
    suspend fun setCabinCamera(v: Boolean) = context.dataStore.edit { it[K.cabinCamera] = v }
    suspend fun setAlert(kind: String, v: Boolean) = context.dataStore.edit {
        it[when (kind) { "distracted" -> K.alertDistracted; "drowsy" -> K.alertDrowsy; else -> K.alertSpeed }] = v
    }
    suspend fun setAvgLimitKmh(v: Double) = context.dataStore.edit { it[K.avgLimitKmh] = v.coerceIn(20.0, 200.0) }
    suspend fun setAvgMarginKmh(v: Double) = context.dataStore.edit { it[K.avgMarginKmh] = v.coerceIn(0.0, 40.0) }
    suspend fun setMicrosleepS(v: Double) = context.dataStore.edit { it[K.microsleepS] = v.coerceIn(1.0, 4.0) }
    suspend fun setLiveVoice(v: Boolean) = context.dataStore.edit { it[K.liveVoice] = v }
    suspend fun setVisionAccurate(v: Boolean) = context.dataStore.edit { it[K.visionAccurate] = v }
    suspend fun setVisionGpu(v: Boolean) = context.dataStore.edit { it[K.visionGpu] = v }
    suspend fun setVisionLanes(v: Boolean) = context.dataStore.edit { it[K.visionLanes] = v }
    suspend fun setVisionLanesDraw(v: Boolean) = context.dataStore.edit { it[K.visionLanesDraw] = v }
    suspend fun setVisionLaneArea(v: Boolean) = context.dataStore.edit { it[K.visionLaneArea] = v }
    suspend fun setVisionLaneFill(v: Boolean) = context.dataStore.edit { it[K.visionLaneFill] = v }
    suspend fun setWakeWord(v: Boolean) = context.dataStore.edit { it[K.wakeWord] = v }
    suspend fun setWakeWordAlways(v: Boolean) = context.dataStore.edit { it[K.wakeWordAlways] = v }
    suspend fun setWakeQuiet(v: Boolean) = context.dataStore.edit { it[K.wakeQuiet] = v }
    suspend fun setTourSeen() = context.dataStore.edit { it[K.tourSeen] = true }
    suspend fun setKeepScreenOn(v: Boolean) = context.dataStore.edit { it[K.screenOn] = v }
    suspend fun setMountCalibration(v: String?) = context.dataStore.edit {
        if (v == null) it.remove(K.mount) else it[K.mount] = v
    }
}
