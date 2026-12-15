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
 * The one owner of the cameras (rear for the road; front for the cabin, see [attach]). Event clips (video) and the live Camera page (frame analysis)
 * each attach a use case here, and the hub binds whatever is attached together, so both can run
 * at once. It has its own lifecycle: resumed while anything is attached. Main thread only.
 */
class CameraHub(private val context: Context) {
    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private val attached = LinkedHashMap<String, UseCase>()
    /** Use cases for the front (in-cabin) camera. */
    private val front = LinkedHashMap<String, UseCase>()
    private var provider: ProcessCameraProvider? = null
    private var loading = false
    /** Called after each bind with the camera, or null when the bind failed. */
    private val listeners = LinkedHashMap<String, (Camera?) -> Unit>()
    /** Why the front camera isn't running alongside the rear one, or null when it is (or isn't asked for). */
    private val _frontNote = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val frontNote: kotlinx.coroutines.flow.StateFlow<String?> = _frontNote

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val doRebind = Runnable { rebind() }
    /** Camera ids Android reports as open (by this app or any other), for the log. */
    private val inUse = HashSet<String>()

    init {
        owner.registry.currentState = Lifecycle.State.CREATED
        // Log when Android sees each camera opened or closed, so the log shows whether the
        // hardware really closes after we release it (the green privacy dot follows this).
        try {
            val cm = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
            cm.registerAvailabilityCallback(object : android.hardware.camera2.CameraManager.AvailabilityCallback() {
                override fun onCameraUnavailable(id: String) {
                    if (!inUse.add(id)) return
                    AppLog.event("camera hw: $id open" + if (attached.isEmpty() && front.isEmpty()) " (nothing of ours attached: another app?)" else "")
                }
                override fun onCameraAvailable(id: String) { if (inUse.remove(id)) AppLog.event("camera hw: $id closed") }
            }, main)
        } catch (e: Exception) { AppLog.error("camera: availability callback", e) }
    }

    /** Several attach/detach calls often come together (trip end stops clips, vision and cabin
     * camera at once): bind once, after they settle, instead of opening cameras in between. */
    private fun scheduleRebind() {
        main.removeCallbacks(doRebind)
        main.postDelayed(doRebind, SETTLE_MS)
    }

    /** [frontCamera] true = the in-cabin (selfie) camera, run at the same time as the rear one when the phone can. */
    fun attach(key: String, useCase: UseCase, frontCamera: Boolean = false, onBound: (Camera?) -> Unit = {}) {
        if (frontCamera) front[key] = useCase else attached[key] = useCase
        listeners[key] = onBound
        scheduleRebind()
    }

    fun detach(key: String) {
        if (attached.remove(key) == null && front.remove(key) == null) return
        listeners.remove(key)
        scheduleRebind()
    }

    /** True if this phone can stream the rear and front cameras at once (Android concurrent cameras). */
    fun concurrentSupported(p: ProcessCameraProvider): Boolean = try {
        p.availableConcurrentCameraInfos.any { set ->
            set.any { it.lensFacing == CameraSelector.LENS_FACING_BACK } && set.any { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
        }
    } catch (_: Exception) { false }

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
        val frontCases = front.values.toList()
        if (cases.isEmpty() && frontCases.isEmpty()) {
            owner.registry.currentState = Lifecycle.State.CREATED; _frontNote.value = null
            AppLog.event("camera: all released")
            // If Android still has a camera open 10 s later, say so in the log.
            main.postDelayed({
                if (attached.isEmpty() && front.isEmpty() && inUse.isNotEmpty()) AppLog.event("camera hw: still open 10 s after release: $inUse")
            }, 10_000)
            return
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        fun notify(keys: Collection<String>, cam: Camera?) = keys.toList().forEach { k -> listeners[k]?.invoke(cam) }
        // Front camera alone.
        if (cases.isEmpty()) {
            val cam = try { p.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, *frontCases.toTypedArray()) }
            catch (e: Exception) { AppLog.error("camera: front bind", e); null }
            _frontNote.value = if (cam == null) "The front camera could not start" else null
            AppLog.event("camera: bound front ${front.keys}")
            notify(front.keys, cam)
            return
        }
        // Both: Android concurrent cameras (at most two streams each, ~720p). The road keeps priority.
        if (frontCases.isNotEmpty()) {
            if (concurrentSupported(p)) {
                try {
                    val both = p.bindToLifecycle(
                        listOf(
                            androidx.camera.core.ConcurrentCamera.SingleCameraConfig(
                                CameraSelector.DEFAULT_BACK_CAMERA, groupOf(cases), owner,
                            ),
                            androidx.camera.core.ConcurrentCamera.SingleCameraConfig(
                                CameraSelector.DEFAULT_FRONT_CAMERA, groupOf(frontCases), owner,
                            ),
                        ),
                    )
                    val back = both.cameras.getOrNull(0); val fr = both.cameras.getOrNull(1)
                    _frontNote.value = null
                    AppLog.event("camera: bound rear ${attached.keys} + front ${front.keys} (concurrent)")
                    notify(attached.keys, back); notify(front.keys, fr)
                    return
                } catch (e: Exception) {
                    AppLog.error("camera: concurrent bind failed, rear camera only", e)
                    _frontNote.value = "This phone couldn't run the cabin camera with the road camera (${e.message?.take(80)})"
                    try { p.unbindAll() } catch (_: Exception) {}
                }
            } else {
                _frontNote.value = "This phone can't run the front and rear cameras at the same time"
                AppLog.event("camera: no concurrent rear+front support; cabin camera waits")
            }
            notify(front.keys, null)
        } else _frontNote.value = null
        val cam = try {
            p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *cases.toTypedArray())
        } catch (e: Exception) {
            // The phone can't stream both at once: the live page (last attached) wins until it closes.
            AppLog.error("camera: could not bind ${attached.keys}", e)
            try { p.unbindAll(); p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, cases.last()) } catch (e2: Exception) { AppLog.error("camera: bind", e2); null }
        }
        AppLog.event("camera: bound ${attached.keys}")
        notify(attached.keys, cam)
    }

    private fun groupOf(cases: List<UseCase>): androidx.camera.core.UseCaseGroup =
        androidx.camera.core.UseCaseGroup.Builder().apply { cases.forEach { addUseCase(it) } }.build()

    private companion object {
        const val SETTLE_MS = 250L
    }
}
