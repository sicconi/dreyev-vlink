package com.dreyev.vlink.auto

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.AppLog

/**
 * Android Auto entry point. Uses the navigation category so the app gets a full drawing
 * surface for gauges. That category is meant for navigation apps, so this build is meant
 * for sideloading with Android Auto developer mode, not Play Store review.
 */
class VLinkCarAppService : CarAppService() {
    // Sideloaded app: accept any Android Auto host (Play builds would allow-list host signatures).
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreate() {
        super.onCreate()
        AppLog.event("car: service created")
        (application as? com.dreyev.vlink.VLinkApp)?.let { it.wakeUp("Android Auto"); it.retryLink() }
    }

    override fun onCreateSession(): Session {
        AppLog.event("car: session requested")
        return VLinkSession()
    }

    override fun onDestroy() {
        AppLog.event("car: service destroyed")
        super.onDestroy()
    }
}

class VLinkSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        AppLog.event("car: create screen, host API ${carContext.carAppApiLevel}")
        val app = carContext.applicationContext as VLinkApp
        // Same data layer as the phone UI: one adapter link feeds both screens.
        try { app.startPhoneSensors() } catch (e: Exception) { AppLog.error("car: phone sensors", e) }
        try { app.autoConnect() } catch (e: Exception) { AppLog.error("car: auto connect", e) }
        return try {
            DashboardScreen(carContext, app)
        } catch (e: Exception) {
            AppLog.error("car: dashboard screen", e)
            ErrorScreen(carContext, e.message ?: e.javaClass.simpleName)
        }
    }
}

/** Shown instead of a blank car screen when the dashboard can't start. */
class ErrorScreen(carContext: CarContext, private val reason: String) : Screen(carContext) {
    override fun onGetTemplate(): Template =
        MessageTemplate.Builder("dreyev VLink couldn't start the dashboard: $reason. Open the app on the phone, then try again.")
            .setTitle("dreyev VLink")
            .setHeaderAction(Action.APP_ICON)
            .build()
}
