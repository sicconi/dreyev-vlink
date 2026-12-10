package com.dreyev.vlink.data

import android.content.Context
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry

/**
 * The one owner of the rear camera. Event clips (video) and the live Camera page (frame analysis)
 * each attach a use case here, and the hub binds whatever is attached together, so both can run
 * at once. It has its own lifecycle: resumed while anything is attached. Main thread only.
 */
class CameraHub(private val context: Context) {
    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private val attached = LinkedHashMap<String, UseCase>()
    private var provider: ProcessCameraProvider? = null
    private var loading = false
    /** Called after each bind with the camera, or null when the bind failed. */
    private val listeners = LinkedHashMap<String, (Camera?) -> Unit>()

    init { owner.registry.currentState = Lifecycle.State.CREATED }

    fun attach(key: String, useCase: UseCase, onBound: (Camera?) -> Unit = {}) {
        attached[key] = useCase; listeners[key] = onBound
        rebind()
    }

    fun detach(key: String) {
        if (attached.remove(key) == null) return
        listeners.remove(key)
        rebind()
    }

    private fun rebind() {
        val p = provider
        if (p == null) {
            if (loading) return
            loading = true
            val f = ProcessCameraProvider.getInstance(context)
            f.addListener({
                loading = false
                try { provider = f.get(); rebind() } catch (e: Exception) { AppLog.error("camera: provider", e); listeners.values.toList().forEach { it(null) } }
            }, ContextCompat.getMainExecutor(context))
            return
        }
        try { p.unbindAll() } catch (_: Exception) {}
        val cases = attached.values.toList()
        if (cases.isEmpty()) { owner.registry.currentState = Lifecycle.State.CREATED; return }
        owner.registry.currentState = Lifecycle.State.RESUMED
        val cam = try {
            p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *cases.toTypedArray())
        } catch (e: Exception) {
            // The phone can't stream both at once: the live page (last attached) wins until it closes.
            AppLog.error("camera: could not bind ${attached.keys}", e)
            try { p.unbindAll(); p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, cases.last()) } catch (e2: Exception) { AppLog.error("camera: bind", e2); null }
        }
        AppLog.event("camera: bound ${attached.keys}")
        listeners.values.toList().forEach { it(cam) }
    }
}
