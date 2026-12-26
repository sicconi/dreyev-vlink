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
                override fun onCameraAvailable(id: String) {
                    if (!inUse.remove(id)) return
                    AppLog.event("camera hw: $id closed")
                    if (pairMissing) { main.removeCallbacks(pairCheck); main.postDelayed(pairCheck, 1_000) }
                }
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

    /** The cabin camera is wanted, but Android offered no rear + front pair: ask again now and then. */
    private var pairMissing = false
    private var pairChecks = 0
    private var resetting = false
    /** CameraX restarts since the pair last worked. Each one blinks the road camera, so only a few. */
    private var pairRestarts = 0
    /** Makes the front camera without CameraX, for when it sees no pair: (onRunning, onFailed). */
    var frontDirect: ((() -> Unit, (String) -> Unit) -> DirectFrontCamera)? = null
    private var direct: DirectFrontCamera? = null
    /** Tries that failed since the cabin camera was last switched on: each may disturb the road camera. */
    private var directFails = 0
    private val pairCheck = Runnable { checkPair() }
    /** Open the front camera before the rear one; set once the usual order failed on this phone. */
    private var frontFirst = false
    /** The rear camera's bind while the front one opens first. */
    private var pendingRear: Runnable? = null
    private var rear: Camera? = null
    private val rearCheck = Runnable { checkRear() }
    private val directTry = Runnable { if (pairMissing) startDirect() }

    /** What Android answers right now (CameraX asks only once, when it starts, and keeps that answer). */
    private fun pairNow(log: Boolean): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        return try {
            val cm = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
            fun facing(id: String) = try {
                when (cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)) {
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "back"
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    else -> "other"
                }
            } catch (_: Exception) { "?" }
            val sets = cm.concurrentCameraIds
            if (log) AppLog.event("camera: Android's concurrent sets " + sets.map { s -> s.map { "$it ${facing(it)}" } } +
                ", all cameras " + cm.cameraIdList.map { "$it ${facing(it)}" } + ", in use $inUse, feature " +
                context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_CONCURRENT) +
                ", ${android.os.Build.MODEL} Android ${android.os.Build.VERSION.RELEASE}")
            sets.any { s -> val f = s.map { facing(it) }; "back" in f && "front" in f }
        } catch (e: Exception) { AppLog.error("camera: concurrent sets", e); false }
    }

    /** Android lists no pair, so CameraX won't try. Ask for the front camera ourselves. */
    private fun startDirect() {
        val make = frontDirect ?: return
        if (direct != null || directFails >= MAX_DIRECT_TRIES || front.isEmpty()) return
        var me: DirectFrontCamera? = null
        me = make({
            AppLog.event("camera: front camera runs beside the rear one (direct, ${if (frontFirst) "front" else "rear"} first)")
            _frontNote.value = null; pairMissing = false; main.removeCallbacks(pairCheck)
            bindPendingRear()
            main.postDelayed(rearCheck, REAR_CHECK_MS)
        }, { if (direct === me) directFailed() })   // not a late word from one already replaced
        direct = me
        me.start()
    }

    private fun directFailed() {
        direct = null; directFails++
        main.removeCallbacks(rearCheck)
        bindPendingRear()   // the road camera never waits for the cabin one
        if (front.isEmpty() || attached.isEmpty()) return
        if (directFails >= MAX_DIRECT_TRIES) { _frontNote.value = NOTE_NO; return }
        _frontNote.value = NOTE_WAIT
        // Some phones take the two cameras only in one order: from now on, front first.
        frontFirst = true
        main.removeCallbacks(doRebind); main.postDelayed(doRebind, 1_000)
    }

    private fun bindPendingRear() { val b = pendingRear ?: return; main.removeCallbacks(b); pendingRear = null; b.run() }

    /** The cabin camera must not cost us the road: if the rear camera isn't open by now, give the front one back. */
    private fun checkRear() {
        val d = direct ?: return
        if (rear?.cameraInfo?.cameraState?.value?.type == androidx.camera.core.CameraState.Type.OPEN) return
        AppLog.event("camera: the rear camera isn't open beside the front one, closing the front one")
        d.stop()
        directFailed()
    }

    private fun stopDirect() {
        main.removeCallbacks(directTry); main.removeCallbacks(rearCheck)
        pendingRear?.let { main.removeCallbacks(it) }; pendingRear = null
        direct?.stop(); direct = null
    }

    private fun checkPair() {
        if (!pairMissing || front.isEmpty() || attached.isEmpty()) return
        val p = provider ?: return
        if (pairNow(log = pairChecks < 3) && pairRestarts < MAX_PAIR_RESTARTS) {
            // Android offers the pair now, but CameraX still holds the old answer: start it afresh.
            AppLog.event("camera: rear+front pair available now, restarting CameraX")
            pairMissing = false
            restartCameraX(p)
        } else {
            pairChecks++
            main.removeCallbacks(pairCheck)
            main.postDelayed(pairCheck, (5_000L * pairChecks).coerceAtMost(60_000L))
        }
    }

    @android.annotation.SuppressLint("VisibleForTests") // the only way to make CameraX ask Android again
    private fun restartCameraX(p: ProcessCameraProvider) {
        resetting = true
        stopDirect()
        pairRestarts++
        provider = null
        p.shutdownAsync().addListener({ resetting = false; rebind() }, ContextCompat.getMainExecutor(context))
    }

    private fun rebind() {
        if (resetting) return   // binds when CameraX is back
        pairMissing = false; main.removeCallbacks(pairCheck)
        stopDirect()
        if (front.isEmpty()) directFails = 0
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
                    _frontNote.value = null; pairRestarts = 0
                    AppLog.event("camera: bound rear ${attached.keys} + front ${front.keys} (concurrent)")
                    notify(attached.keys, back); notify(front.keys, fr)
                    return
                } catch (e: Exception) {
                    AppLog.error("camera: concurrent bind failed, rear camera only", e)
                    _frontNote.value = "This phone couldn't run the cabin camera with the road camera (${e.message?.take(80)})"
                    try { p.unbindAll() } catch (_: Exception) {}
                }
            } else {
                AppLog.event("camera: no concurrent rear+front support; cabin camera waits")
                if (pairNow(log = true) && pairRestarts < MAX_PAIR_RESTARTS) {
                    AppLog.event("camera: Android does offer the pair, restarting CameraX")
                    restartCameraX(p)
                    return
                }
                // Not listed doesn't mean impossible: some phones (Samsung A55, "feature false") run both cameras
                // without declaring Android's concurrent camera feature. So always try.
                _frontNote.value = if (directFails >= MAX_DIRECT_TRIES) NOTE_NO else NOTE_TRY
                pairMissing = true; pairChecks = 0
                main.postDelayed(pairCheck, 5_000)
                if (frontFirst && directFails < MAX_DIRECT_TRIES) {
                    val b = Runnable { pendingRear = null; bindRear(p, cases) }
                    pendingRear = b
                    main.postDelayed(b, FRONT_FIRST_WAIT_MS)
                    main.postDelayed(directTry, 700)   // the rear camera needs a moment to close
                    notify(front.keys, null)
                    return
                }
                // Once the rear camera has had time to open: it keeps priority.
                main.postDelayed(directTry, 1_500)
            }
            notify(front.keys, null)
        } else _frontNote.value = null
        bindRear(p, cases)
    }

    private fun bindRear(p: ProcessCameraProvider, cases: List<UseCase>) {
        val cam = try {
            p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, *cases.toTypedArray())
        } catch (e: Exception) {
            // The phone can't stream both at once: the live page (last attached) wins until it closes.
            AppLog.error("camera: could not bind ${attached.keys}", e)
            try { p.unbindAll(); p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, cases.last()) } catch (e2: Exception) { AppLog.error("camera: bind", e2); null }
        }
        AppLog.event("camera: bound ${attached.keys}")
        rear = cam
        attached.keys.toList().forEach { k -> listeners[k]?.invoke(cam) }
    }

    private fun groupOf(cases: List<UseCase>): androidx.camera.core.UseCaseGroup =
        androidx.camera.core.UseCaseGroup.Builder().apply { cases.forEach { addUseCase(it) } }.build()

    private companion object {
        const val SETTLE_MS = 250L
        const val REAR_CHECK_MS = 4_000L
        const val FRONT_FIRST_WAIT_MS = 3_000L
        const val MAX_DIRECT_TRIES = 3
        const val NOTE_TRY = "Starting the cabin camera…"
        const val NOTE_NO = "This phone wouldn't run the front and rear cameras at the same time. Switch Cabin off and on to try again."
        const val NOTE_WAIT = "The cabin camera didn't start beside the road camera. Trying again…"
        const val MAX_PAIR_RESTARTS = 3
    }
}
