package com.dreyev.vlink.data

import android.app.Activity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Asks Google Play at startup whether a newer version of this app is out (works for Play installs,
 * internal testing included; a sideloaded APK just gets no answer). If so, [offer] holds it and the
 * UI asks "Update now / Later". Update now runs Play's full-screen update, which downloads,
 * installs and restarts the app.
 */
class AppUpdater(private val activity: Activity, private val launcher: ActivityResultLauncher<IntentSenderRequest>) {
    data class Offer(val versionCode: Int, val info: AppUpdateInfo)

    private val manager = AppUpdateManagerFactory.create(activity)
    private val _offer = MutableStateFlow<Offer?>(null)
    val offer: StateFlow<Offer?> = _offer

    /** Once per app start. */
    fun check() {
        manager.appUpdateInfo
            .addOnSuccessListener { info ->
                val ok = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                    info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                AppLog.event("update check: availability ${info.updateAvailability()}, Play version ${info.availableVersionCode()}" + if (ok) " -> offering" else "")
                if (ok) _offer.value = Offer(info.availableVersionCode(), info)
            }
            .addOnFailureListener { AppLog.event("update check failed: ${it.message}") }
    }

    /** "Update now". */
    fun start() {
        val o = _offer.value ?: return
        _offer.value = null
        try {
            manager.startUpdateFlowForResult(o.info, launcher, AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build())
        } catch (e: Exception) { AppLog.event("update start failed: ${e.message}") }
    }

    /** "Later": keep using this version until the next start. */
    fun later() { _offer.value = null }

    /** Back in the app while an update the person started is still running: show it again. */
    fun resumeIfRunning() {
        manager.appUpdateInfo.addOnSuccessListener { info ->
            if (info.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS) {
                try { manager.startUpdateFlowForResult(info, launcher, AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build()) } catch (_: Exception) {}
            }
        }
    }
}
