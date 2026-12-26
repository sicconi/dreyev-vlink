package com.dreyev.vlink.service

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dreyev.vlink.VLinkApp

/**
 * The phone made a Bluetooth link to some device: usually the car's own Bluetooth (phone calls,
 * music, wireless Android Auto) as the car turns on. Declared in the manifest, so Android starts
 * the app for it even after it ended the app in the background (Dec 2026: the app was gone after
 * a night of retries and only connected once opened by hand). Starting the connection service
 * from here is allowed when the app's battery use is "Unrestricted".
 */
class CarLinkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val app = context.applicationContext as? VLinkApp ?: return
        @Suppress("DEPRECATION") val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        // Our own link to the adapter also raises this: don't let it cut that attempt short.
        if (d != null && d.address.equals(app.settings.value.device?.address, ignoreCase = true)) return
        val name = try { d?.name?.let { " ($it)" } ?: "" } catch (_: SecurityException) { "" }
        app.linkTrigger("Bluetooth device connected$name", carSign = true)
    }
}
