package com.dreyev.vlink.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * Explains a blank Google map: which package and signing fingerprint this install really has
 * (Google Maps checks both against the key's Android restrictions) and the Maps SDK's own
 * authorization error from this app's log, if it printed one.
 */
object MapDiagnostics {
    fun signingSha1(context: Context): String? = try {
        val pm = context.packageManager
        val certs = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            if (info == null) null
            else if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        }
        // The current signer is the last entry of the history.
        certs?.lastOrNull()?.let { sig ->
            MessageDigest.getInstance("SHA-1").digest(sig.toByteArray()).joinToString(":") { "%02X".format(it) }
        }
    } catch (e: Exception) { null }

    fun installer(context: Context): String? = try {
        if (Build.VERSION.SDK_INT >= 30) context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
        else @Suppress("DEPRECATION") context.packageManager.getInstallerPackageName(context.packageName)
    } catch (e: Exception) { null }

    /** Lines the Maps SDK logged about the key (an app may read its own log without a permission). */
    fun mapsErrors(): List<String> = try {
        val p = ProcessBuilder("logcat", "-d", "-t", "2000", "-v", "brief").redirectErrorStream(true).start()
        val lines = p.inputStream.bufferedReader().readLines()
        p.waitFor()
        lines.filter { l ->
            l.contains("Authorization failure") || l.contains("API Key:") || l.contains("Android Application (") ||
                l.contains("Ensure that the") || (l.contains("Maps") && (l.contains("API key") || l.contains("not authorized")))
        }.map { it.substringAfter("): ").trim() }.distinct().takeLast(6)
    } catch (e: Exception) { listOf("could not read log: ${e.message}") }

    fun summary(context: Context): String =
        "package ${context.packageName}, signing SHA-1 ${signingSha1(context) ?: "unknown"}, installed by ${installer(context) ?: "unknown"}"
}
