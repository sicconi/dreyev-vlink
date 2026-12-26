package com.dreyev.vlink.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.dreyev.vlink.VLinkApp
import com.dreyev.vlink.data.AppLog
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/**
 * Android's Activity Recognition says the phone is now in a vehicle: wake the app and try the
 * adapter, even if the app was asleep or ended (Roberto, Dec 2026). Uses almost no battery: the
 * phone's own low-power motion detection does the work. Android lets a service start in the
 * background for this event. Detection usually takes some 30 s to a few minutes of driving, so the
 * car's Bluetooth (CarLinkReceiver) normally comes first; this covers when it doesn't.
 */
class DrivingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val events = ActivityTransitionResult.extractResult(intent)?.transitionEvents ?: return
        for (e in events) {
            if (e.activityType != DetectedActivity.IN_VEHICLE) continue
            if (e.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) {
                val app = context.applicationContext as? VLinkApp ?: return
                AppLog.event("driving detected (Activity Recognition)")
                app.wakeUp("driving detected")
                app.linkTrigger("driving detected", carSign = true)
            } else {
                AppLog.event("driving ended (Activity Recognition)")
                (context.applicationContext as? VLinkApp)?.trip?.leftVehicle()
            }
        }
    }

    companion object {
        /** Ask Android for in-vehicle start/end. Safe to call often; needs the permission. */
        fun register(context: Context) {
            if (Build.VERSION.SDK_INT >= 29 &&
                context.checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) return
            val req = ActivityTransitionRequest(listOf(
                ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER).build(),
                ActivityTransition.Builder().setActivityType(DetectedActivity.IN_VEHICLE)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT).build(),
            ))
            // Must be mutable: Play services adds the result to it.
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, 7, Intent(context, DrivingReceiver::class.java), flags)
            try {
                @Suppress("MissingPermission")
                ActivityRecognition.getClient(context).requestActivityTransitionUpdates(req, pi)
                    .addOnSuccessListener { AppLog.event("driving detection: on") }
                    .addOnFailureListener { AppLog.error("driving detection", it) }
            } catch (e: Exception) { AppLog.error("driving detection", e) }
        }
    }
}
