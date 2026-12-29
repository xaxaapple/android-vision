package dev.kurucan.vision

import android.content.ComponentName
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.tan

class VrActivity : ComponentActivity(), GLSurfaceView.Renderer, Scene.Host {
    private lateinit var view: GLSurfaceView
    private lateinit var prefs: Prefs
    private lateinit var phone: HeadTracker
    private lateinit var gear: GearVr
    /** The headset's sensor when it is connected and switched on, otherwise the phone's. */
    private val head: Orientation get() = if (gear.ready) gear else phone
    private lateinit var wide: WideCamera
    private val cameraView = CameraView()
    /** The 0.6x camera should run (read on the GL thread). */
    @Volatile private var wideWanted = false
    private val pad = PadPointer()
    private val padDirection = FloatArray(3)
    private var gearShown = false
    private var wideStarted = 0L
    private var ultraSince = 0L
    private var ultraFrames = 0
    private val touchHead = FloatArray(16)
    @Volatile private var games: Pair<List<XrGames.Game>, Boolean>? = null
    private lateinit var thermal: ThermalGuard
    private lateinit var shell: ShellClient
    private lateinit var camera: HandTracker
    private lateinit var audio: AudioManager
    private lateinit var room: Room
    private var roomOpened = false
    /** Peak rotation speed, decaying slowly; camera frames arrive late. */
    private var motion = 0f
    private var statFrames = 0
    private var statWorst = 0f
    private var statSince = 0L
    /** Restart times when ARCore stalls; if it happens often, fall back to simple mode. */
    private val roomRestarts = ArrayDeque<Long>()
    /** There is one camera: the other users must wait while room scanning is starting. */
    private var roomPending = false
    private var started = false
    private val io = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var scene: Scene? = null
    @Volatile private var apps: List<AppEntry> = emptyList()
    @Volatile private var level = ThermalGuard.Level.COOL
    @Volatile private var stereo = true
    @Volatile private var rotation = Surface.ROTATION_90
    @Volatile private var lensDirty = true

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) {
            val display = getSystemService(DisplayManager::class.java).getDisplay(id) ?: return
            if (id == this@VrActivity.display.displayId) {
                rotation = display.rotation
            }
            else if (display.rotation % 2 == 1) post { it.onDisplayRotated(id) }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        stereo = prefs.stereo
        phone = HeadTracker(this)
        gear = GearVr(this) { m -> post { it.toast(m) } }
        wide = WideCamera(this) { m -> post { it.toast(m) } }
        audio = getSystemService(AudioManager::class.java)
        volumeControlStream = AudioManager.STREAM_MUSIC
        shell = ShellClient(this, onReady = { post { it.onShellReady() } }) {
            post {
                it.closeAll()
                it.toast("Lost connection to Shizuku")
            }
        }
        shell.bind()
        room = Room(this)
        room.onGl = { work -> view.queueEvent { work() } }
        room.onUltraFailed = ::dropUltra
        // Fixed 60 Hz (lower frame rate rather than resolution: less heat), not lowered when hot. Only this window's preference; system settings are untouched.
        window.attributes = window.attributes.apply { preferredRefreshRate = 60f }
        thermal = ThermalGuard(this, ::onHeat)
        camera = HandTracker(this, listOf(pinchSink(0), pinchSink(1)), { frames -> post { it.hands(frames) } }, { m -> post { it.toast(m) } })

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            // RGBA and "recordable" so the demo video encoder can be fed with the same config (it rejects formats without alpha).
            setEGLConfigChooser(RecordableConfigChooser)
            preserveEGLContextOnPause = true
            setRenderer(this@VrActivity)
        }
        setContentView(view)
        hideBars()
        rotation = display.rotation
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (scene == null) exit() else post { it.onBack() }
            }
        })
        io.execute {
            apps = AppRepository.load(this)
            post { it.setApps(apps) }
            val found = XrGames.load(this) to XrGames.hasRuntime(this)
            games = found
            post { it.setGames(found.first, found.second) }
        }
        if (prefs.room && cameraAllowed()) {
            roomPending = true
            io.execute {
                // If the last try to use the ultrawide took the app down, don't repeat it.
                if (prefs.ultraTrying) {
                    prefs.ultra = false
                    prefs.ultraTrying = false
                }
                val ok = room.open(prefs.ultra)
                runOnUiThread {
                    roomPending = false
                    roomOpened = ok
                    if (!ok) post { it.toast("Room scanning isn't available on this phone") }
                    applyCamera()
                }
            }
        }
        io.scheduleWithFixedDelay(::watchWindows, 1, 1, TimeUnit.SECONDS)
    }

    override fun onStart() {
        super.onStart()
        started = true
        phone.start()
        if (prefs.gearVr) gear.start()
        thermal.start()
        view.onResume()
        applyCamera()
        // Reattach app displays that were stopped while in the background.
        post { s -> s.openWindows().forEach { w -> shell.call { it.setSurface(w.displayId, w.surface) } } }
    }

    override fun onStop() {
        // Nothing runs in the background: sensors, camera, GPU and virtual displays stop.
        post { s -> s.openWindows().forEach { w -> shell.call { it.setSurface(w.displayId, null) } } }
        view.queueEvent(::stopDemo) // finalize the file cleanly (before GL stops)
        wideWanted = false
        view.queueEvent { wide.stop() }
        camera.stopped()
        pad.stop()
        gear.stop()
        phone.stop()
        thermal.stop()
        view.onPause()
        started = false
        room.pause() // after GL has stopped
        super.onStop()
    }

    override fun onDestroy() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        camera.close()
        io.shutdownNow()
        Thread { if (io.awaitTermination(5, TimeUnit.SECONDS)) room.close() }.start()
        // Killing the service process also closes all virtual displays.
        shell.unbind()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    private fun hideBars() = window.insetsController?.run {
        systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsets.Type.systemBars())
    }

    private fun post(block: (Scene) -> Unit): Unit = view.queueEvent { scene?.let(block) }

    // ---------------------------------------------------------------- heat and camera

    private fun onHeat(next: ThermalGuard.Level) {
        // By design, resolution and refresh rate never drop with heat. Heat is limited by stopping the
        // camera (43 °C) and leaving VR (47 °C).
        level = next
        when (next) {
            ThermalGuard.Level.HOT -> {
                post { it.toast("Phone is warm: camera paused (hand and room tracking stopped)") }
                applyCamera()
            }
            ThermalGuard.Level.CRITICAL -> {
                Toast.makeText(this, "VR was closed because the phone got too hot. Let it cool down for a bit.", Toast.LENGTH_LONG).show()
                finish()
            }
            else -> applyCamera()
        }
    }

    private fun cameraAllowed() =
        checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun applyCamera() {
        // onSurfaceCreated calls this again once the scene is ready.
        if (roomPending || !started || scene == null) return
        val allowed = level < ThermalGuard.Level.HOT && cameraAllowed()
        val needed = prefs.environment == Environment.CAMERA || prefs.hands
        if (!allowed && needed && level < ThermalGuard.Level.HOT) post { it.toast("No camera permission. You can grant it on the start screen") }
        if (!prefs.hands || !allowed) camera.stopped()
        if (roomOpened && !prefs.wide && allowed) {
            // One camera: stop the wide one first, on the GL thread, then start ARCore.
            wideWanted = false
            view.queueEvent {
                wide.stop()
                if (!room.active && room.resume()) scene?.findSurfaces()
                scene?.environment?.select(prefs.environment)
            }
            return
        }
        view.queueEvent {
            room.pause() // also stops a camera that is still starting
            room.position.fill(0f)
            wideWanted = allowed && needed
            scene?.environment?.select(if (!allowed && prefs.environment == Environment.CAMERA) 0 else prefs.environment)
        }
    }

    private fun pinchSink(hand: Int) = object : PinchDetector.Sink {
        override fun onPinchDown() = post { it.handPress(hand) }
        override fun onHand(tips: FloatArray, closeness: Float, depth: Float, palm: Float) = post { it.handAt(hand, tips, closeness, depth, palm) }
        override fun onHandLost() = post { it.handGone(hand) }
        override fun onPinchUp() = post { it.handRelease(hand) }
    }

    // ---------------------------------------------------------------- Scene.Host (called from the GL thread)

    override fun openWindow(window: AppWindow) {
        val w = window.pixelW
        val h = window.pixelH
        io.execute {
            if (window.closed) return@execute
            val error = try {
                val service = shell.service ?: error("Shizuku is not connected")
                window.displayId = service.createDisplay("Vision: ${window.app.label}", w, h, AppWindow.DPI, window.surface)
                service.launch(window.displayId, window.app.component)
            } catch (e: Exception) {
                Log.e("Vision", "window", e)
                e.message ?: e.javaClass.simpleName
            }
            if (window.closed) shell.call { it.releaseDisplay(window.displayId) }
            else if (error != null) {
                Log.e("Vision", "launch: $error")
                post {
                    it.close(window)
                    it.toast("Couldn't open ${window.app.label}. Long-press its icon to open it on the phone")
                }
            }
        }
    }

    override fun closeWindow(window: AppWindow) {
        if (window.displayId >= 0) runCatching { io.execute { shell.call { it.releaseDisplay(window.displayId) } } }
    }

    /** Closes a window left empty after the user backs out of its app. */
    private fun watchWindows() {
        val s = scene ?: return
        val open = java.util.concurrent.CompletableFuture<List<AppWindow>>()
        view.queueEvent { open.complete(s.openWindows()) }
        val windows = runCatching { open.get(500, TimeUnit.MILLISECONDS) }.getOrNull() ?: return
        for (w in windows) {
            if (w.displayId < 0) continue
            when (shell.call { it.hasContent(w.displayId) }) {
                1 -> w.hadContent = true
                -1 -> w.hadContent = true // Can't be queried on this ROM: keep the window, the user closes it.
                0 -> {
                    val failed = !w.hadContent
                    if (failed && SystemClock.uptimeMillis() - w.launchedAt < 8000) continue
                    post {
                        it.close(w)
                        if (failed) it.toast("${w.app.label} didn't open in a window")
                    }
                }
            }
        }
    }

    override fun launchOnPhone(component: String) = runOnUiThread {
        runCatching {
            startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(ComponentName.unflattenFromString(component))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { post { it.toast("Couldn't open the app") } }
    }

    override fun settingsChanged() {
        stereo = prefs.stereo
        runOnUiThread { if (prefs.gearVr) gear.start() else gear.stop() }
        lensDirty = true
        runOnUiThread(::applyCamera)
    }

    override fun reconnect() = runOnUiThread(shell::bind)

    override fun recenter() {
        if (!room.active) head.recenter()
        lookYaw = 0f
        lookPitch = 0f
        scene?.recentered()
    }

    override fun volume(step: Int): String {
        if (step != 0) audio.adjustStreamVolume(
            AudioManager.STREAM_MUSIC, if (step > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0,
        )
        return "${audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}%"
    }

    override fun exit() = runOnUiThread(::finish)

    // ---------------------------------------------------------------- input

    // Single-screen mode: on the GL thread.
    private var touching = false
    private var looking = false
    private var touchX = 0f
    private var touchY = 0f
    private var lookYaw = 0f
    private var lookPitch = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        val x = e.x
        val y = e.y
        post { s ->
            if (stereo) {
                // Cardboard button: touching anywhere on the screen means "click".
                if (action == MotionEvent.ACTION_DOWN) s.press()
                else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) s.release()
                return@post
            }
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    touching = true
                    touchX = x; touchY = y
                    aim(s)
                    looking = !s.press()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (looking) {
                        lookYaw += (x - touchX) * MONO_FOV / height
                        lookPitch = (lookPitch + (y - touchY) * MONO_FOV / height).coerceIn(-80f, 80f)
                    }
                    touchX = x; touchY = y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    aim(s)
                    s.release()
                    touching = false
                    looking = false
                }
            }
        }
        return true
    }

    private var stickScrolled = 0L

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        // Right stick of a gamepad scrolls what is pointed at.
        if (e.isFromSource(InputDevice.SOURCE_JOYSTICK) && e.actionMasked == MotionEvent.ACTION_MOVE) {
            val y = e.getAxisValue(MotionEvent.AXIS_RZ)
            val x = e.getAxisValue(MotionEvent.AXIS_Z)
            val now = SystemClock.uptimeMillis()
            if ((kotlin.math.abs(x) > 0.3f || kotlin.math.abs(y) > 0.3f) && now - stickScrolled > 60) {
                stickScrolled = now
                post { it.onScroll(x * 0.6f, -y * 0.6f) }
            }
            return true
        }
        if (e.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(e)
        val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
        val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
        post { it.onScroll(h, v) }
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val gamepad = e.isFromSource(InputDevice.SOURCE_GAMEPAD)
        when (e.keyCode) {
            // Right stick click: point with the gamepad's gyroscope.
            KeyEvent.KEYCODE_BUTTON_THUMBR -> if (down && e.repeatCount == 0) e.device?.let { d ->
                val on = pad.toggle(d, kotlin.math.atan2(headM[8], headM[10]))
                post { it.toast(if (on) "Gamepad pointer on. Cross or R2 clicks" else "Gamepad pointer off") }
            }
            KeyEvent.KEYCODE_BUTTON_R2 -> if (e.repeatCount == 0) post { if (down) it.press() else it.release() }
            // The screen is unreachable inside a headset: volume up = click (hold = drag), volume down = home view.
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (!stereo && e.keyCode == KeyEvent.KEYCODE_VOLUME_UP) return super.dispatchKeyEvent(e)
                if (e.repeatCount == 0) post { if (down) it.press() else it.release() }
            }
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_Y -> {
                if (!stereo && e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e)
                if (down && e.repeatCount == 0) post { it.onHome() }
            }
            KeyEvent.KEYCODE_BUTTON_B -> if (down && e.repeatCount == 0) post { it.onBack() }
            KeyEvent.KEYCODE_BACK -> return super.dispatchKeyEvent(e)
            else -> {
                if (gamepad || e.isSystem) return super.dispatchKeyEvent(e)
                val action = e.action; val code = e.keyCode; val meta = e.metaState
                post { it.onKey(action, code, meta) }
            }
        }
        return true
    }

    // ---------------------------------------------------------------- rendering

    private var width = 1
    private var height = 1
    private var lastFrame = 0L
    private lateinit var lens: LensGeometry
    private lateinit var lensProgram: Program
    private var lensMesh = 0
    private var eyes: Target? = null
    private val headM = FloatArray(16)
    private val view4 = FloatArray(16)
    private val proj = FloatArray(16)
    private val viewProj = FloatArray(16)
    private val tans = FloatArray(4)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (scene != null) {
            // The system took the GL context back; exit cleanly instead of running half-broken.
            exit()
            return
        }
        lensProgram = Program(Shaders.LENS_V, Shaders.LENS_F)
        scene = Scene(this, prefs, shell, thermal, room, this).also { if (apps.isNotEmpty()) it.setApps(apps); games?.let { g -> it.setGames(g.first, g.second) } }
        runOnUiThread(::applyCamera) // don't lose requests that arrived before the scene
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
        lensDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        val s = scene ?: return
        val now = System.nanoTime()
        val dt = ((now - lastFrame) * 1e-9f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        statFrames++
        statWorst = max(statWorst, dt)
        if (now - statSince > 2_000_000_000L) {
            android.util.Log.i("Vision", "frame: ${statFrames * 1_000_000_000L / (now - statSince)}/s worst=${(statWorst * 1000).toInt()}ms heat=$level")
            statFrames = 0
            statWorst = 0f
            statSince = now
        }

        if (stereo || room.active) head.read(headM, rotation)
        if (gear.ready != gearShown) {
            gearShown = gear.ready
            lensDirty = true
        }
        motion = max(head.turnRate, motion - dt * 2.5f)
        if (room.active && room.stalledFor > STALL_MS) recoverRoom(s)
        try {
            room.update(head, headM, dt, rotation, width, height)
            updateCamera(s)
        } catch (e: Exception) {
            // If tracking breaks, don't crash; fall back to the wide camera.
            android.util.Log.e("Vision", "camera", e)
            room.pause()
            s.environment.live(null)
            runOnUiThread {
                roomOpened = false
                applyCamera()
            }
        }
        s.setHead(room.position)
        if (pad.active) {
            pad.direction(padDirection)
            s.setRay(padDirection[0], padDirection[1], padDirection[2], true)
        } else if (stereo) {
            s.setRay(-headM[8], -headM[9], -headM[10], true)
        } else aim(s)
        s.pointWithHand(headM, dt, stereo, touching)
        s.cameraOffset(cameraView.offset)
        s.update(dt)
        if (stereo) drawStereo(s) else drawMono(s)
        recordDemo(s, dt)
    }

    /** Feeds the newest camera picture to the background and to hand tracking. */
    /** The phone refused the ultrawide next to tracking: go on with ARCore on the main lens. */
    private fun dropUltra() {
        if (room.ultra == null) return
        prefs.ultraTrying = false
        prefs.ultra = false
        room.close()
        ultraSince = 0L
        scene?.toast("0.6x with tracking isn't available, using the main lens")
        roomPending = true
        io.execute {
            val ok = room.open(false)
            runOnUiThread {
                roomPending = false
                roomOpened = ok
                applyCamera()
            }
        }
    }

    private fun updateCamera(s: Scene) {
        val flip = rotation == Surface.ROTATION_270
        var fresh = false
        val ultra = room.ultra
        if (ultra != null && ultra.starting) {
            val now = SystemClock.uptimeMillis()
            if (ultraSince == 0L) {
                ultraSince = now
                ultraFrames = 0
                prefs.ultraTrying = true
            }
            val arrived = ultra.update()
            if (arrived && room.active && ++ultraFrames == 60) prefs.ultraTrying = false
            if (ultraFrames < 60 && now - ultraSince > 6000) return dropUltra()
            fresh = arrived
        } else ultraSince = 0L
        if (room.active) {
            val useUltra = ultra != null && ultra.ready
            s.environment.live(cameraView.takeIf { useUltra || room.lens[0] > 0f }?.apply {
                if (useUltra) {
                    texture = ultra!!.texture
                    lens[0] = 0.5f / ultra.tanX
                    lens[1] = 0.5f / ultra.tanY
                    lens[2] = 0.5f
                    lens[3] = 0.5f
                    lensOffset(WIDE_LENS_X, offset, flip)
                } else {
                    texture = room.texture
                    room.lens.copyInto(lens)
                    lensOffset(MAIN_LENS_X, offset, flip)
                }
                if (room.tracked) room.cameraRotation.copyInto(this.rotation) else headM.copyInto(this.rotation)
                this.flip = flip
            })
            if (!useUltra) fresh = room.newFrame && room.lens[0] > 0f
        } else if (wideWanted) {
            // A failed start is retried, but not on every frame.
            val now = SystemClock.uptimeMillis()
            if (!wide.active && now - wideStarted > 3000) {
                wideStarted = now
                wide.start()
            }
            fresh = wide.update()
            if (wide.ready) {
                cameraView.apply {
                    texture = wide.texture
                    lens[0] = 0.5f / wide.tanX
                    lens[1] = 0.5f / wide.tanY
                    lens[2] = 0.5f
                    lens[3] = 0.5f
                    lensOffset(WIDE_LENS_X, offset, flip)
                    this.flip = flip
                }
                head.readAt(wide.timestamp, cameraView.rotation, rotation)
                s.environment.live(cameraView)
            }
        } else {
            if (wide.active) wide.stop()
            s.environment.live(null)
        }
        if (!prefs.hands || !fresh) return
        // Collect the previous hand image if it is ready, and start the next one without waiting for the GPU.
        var taken = false
        if (s.environment.takeHands { camera.handBuffer(HAND_W, HAND_H).also { taken = it != null } })
            camera.submitBuffer(HAND_W, HAND_H, cameraView.lens, flip, true)
        else if (taken) camera.submitBuffer(HAND_W, HAND_H, cameraView.lens, flip, false)
        if (camera.wantsHands()) s.environment.startHands(cameraView.texture, HAND_W, HAND_H, flip)
    }

    /** Where the rear lens sits relative to the middle between the eyes (Galaxy S25, approximate). */
    private fun lensOffset(x: Float, out: FloatArray, flip: Boolean) {
        val side = if (flip) -1f else 1f
        out[0] = x * side
        out[1] = 0.022f * side
        out[2] = -0.07f
    }

    /**
     * ARCore sometimes (when the phone heats up and the CPU slows) can't keep up and stalls: hand tracking and the room view freeze.
     * It is restarted first; if that happens three times in a minute, room tracking is dropped and the camera continues in simple mode.
     */
    private fun recoverRoom(s: Scene) {
        val now = android.os.SystemClock.uptimeMillis()
        while (roomRestarts.isNotEmpty() && now - roomRestarts.first() > 60_000) roomRestarts.removeFirst()
        roomRestarts.addLast(now)
        room.pause()
        if (roomRestarts.size < 3 && room.resume()) {
            android.util.Log.w("Vision", "room tracking stalled (${room.stalledFor} ms), restarted")
            return
        }
        android.util.Log.w("Vision", "room tracking keeps stalling, switching to simple mode")
        s.environment.live(null)
        s.toast("Position tracking stalled, switched to the wide camera")
        runOnUiThread {
            roomOpened = false
            applyCamera()
        }
    }

    /** In single-screen mode the ray passes under the finger. */
    private fun aim(s: Scene) {
        // While the room is tracked the phone acts like a window: its sensors give the direction.
        if (!room.active) {
            Matrix.setRotateM(headM, 0, lookYaw, 0f, 1f, 0f)
            Matrix.rotateM(headM, 0, lookPitch, 1f, 0f, 0f)
        }
        val t = tan(MONO_FOV / 2 * PI / 180).toFloat()
        val x = if (touching) (touchX / width * 2 - 1) * t * width / height else 0f
        val y = if (touching) (1 - touchY / height * 2) * t else 0f
        val n = hypot(hypot(x, y), 1f)
        fun axis(i: Int) = (headM[i] * x + headM[4 + i] * y - headM[8 + i]) / n
        s.setRay(axis(0), axis(1), axis(2), touching)
    }

    private fun drawMono(s: Scene) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        val t = tan(MONO_FOV / 2 * PI / 180).toFloat()
        val a = t * width / height
        drawEye(s, -a, -t, a, t, 0f)
    }

    private fun drawStereo(s: Scene) {
        if (lensDirty) rebuildLens()
        val target = eyes ?: return
        val half = prefs.ipdMm / 2000f
        target.bind()
        val w = target.width / 2
        for (eye in 0..1) {
            glViewport(eye * w, 0, w, target.height)
            if (eye == 0) drawEye(s, -lens.outer, -lens.vertical, lens.inner, lens.vertical, -half)
            else drawEye(s, -lens.inner, -lens.vertical, lens.outer, lens.vertical, half)
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glViewport(0, 0, width, height)
        glDisable(GL_BLEND)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        lensProgram.use()
        Gl.bind(0, target.tex)
        glUniform1i(lensProgram["uTex"], 0)
        glBindBuffer(GL_ARRAY_BUFFER, lensMesh)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 20, 0)
        glVertexAttribPointer(1, 3, GL_FLOAT, false, 20, 8)
        glDrawArrays(GL_TRIANGLES, 0, MESH * MESH * 6 * 2)
        glDisableVertexAttribArray(1)
    }

    private fun drawEye(s: Scene, l: Float, b: Float, r: Float, t: Float, eyeX: Float, head: FloatArray = headM) {
        tans[0] = l; tans[1] = b; tans[2] = r; tans[3] = t
        Matrix.frustumM(proj, 0, l * NEAR, r * NEAR, b * NEAR, t * NEAR, NEAR, 50f)
        Matrix.transposeM(view4, 0, head, 0)
        Matrix.translateM(view4, 0, -room.position[0], -room.position[1], -room.position[2])
        val shift = FloatArray(16)
        Matrix.setIdentityM(shift, 0)
        shift[12] = -eyeX
        val eyeView = FloatArray(16)
        Matrix.multiplyMM(eyeView, 0, shift, 0, view4, 0)
        Matrix.multiplyMM(viewProj, 0, proj, 0, eyeView, 0)
        s.draw(head, viewProj, tans, eyeX)
    }

    // ---------------------------------------------------------------- demo video

    private var recorder: DemoRecorder? = null
    private var demoFailed = false
    private var demoLast = 0L
    private var demoHeadReady = false
    /** Head direction smoothed like a camera rig: small jitters don't show in the video. */
    private val demoHead = FloatArray(16)

    /** When on, every ~33 ms renders and records a flat undistorted view, separate from the headset view. */
    private fun recordDemo(s: Scene, dt: Float) {
        if (!prefs.demo || !started) return stopDemo()
        if (recorder == null && !demoFailed) {
            recorder = DemoRecorder.start(this)
            if (recorder == null) {
                demoFailed = true
                s.toast("Demo recording couldn't start on this phone")
            }
            demoHeadReady = false
        }
        val r = recorder ?: return
        smoothDemoHead(dt)
        val now = System.nanoTime()
        if (now - demoLast < 1_000_000_000L / DemoRecorder.FPS - 3_000_000L) return
        demoLast = now
        val ok = r.frame(now) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glViewport(0, 0, DemoRecorder.WIDTH, DemoRecorder.HEIGHT)
            drawEye(s, -DEMO_TAN_X, -DEMO_TAN_Y, DEMO_TAN_X, DEMO_TAN_Y, 0f, demoHead)
        }
        if (!ok) {
            android.util.Log.w("Vision", "could not render demo frame")
            stopDemo()
            demoFailed = true
        }
    }

    private fun stopDemo() {
        val r = recorder ?: return
        recorder = null
        r.stop()
    }

    private fun smoothDemoHead(dt: Float) {
        if (!demoHeadReady) {
            headM.copyInto(demoHead)
            demoHeadReady = true
            return
        }
        val k = 1f - kotlin.math.exp(-dt * 7f)
        // Forward (z) and up (y) axes are smoothed, then re-orthogonalized.
        for (i in 4..6) demoHead[i] += (headM[i] - demoHead[i]) * k
        for (i in 8..10) demoHead[i] += (headM[i] - demoHead[i]) * k
        fun norm(o: Int) {
            val n = kotlin.math.sqrt(demoHead[o] * demoHead[o] + demoHead[o + 1] * demoHead[o + 1] + demoHead[o + 2] * demoHead[o + 2]).coerceAtLeast(1e-6f)
            for (i in o..o + 2) demoHead[i] /= n
        }
        norm(8)
        // x = y × z, y = z × x
        val y0 = demoHead[4]; val y1 = demoHead[5]; val y2 = demoHead[6]
        val z0 = demoHead[8]; val z1 = demoHead[9]; val z2 = demoHead[10]
        demoHead[0] = y1 * z2 - y2 * z1; demoHead[1] = y2 * z0 - y0 * z2; demoHead[2] = y0 * z1 - y1 * z0
        norm(0)
        demoHead[4] = z1 * demoHead[2] - z2 * demoHead[1]
        demoHead[5] = z2 * demoHead[0] - z0 * demoHead[2]
        demoHead[6] = z0 * demoHead[1] - z1 * demoHead[0]
        demoHead[3] = 0f; demoHead[7] = 0f; demoHead[11] = 0f
        demoHead[12] = 0f; demoHead[13] = 0f; demoHead[14] = 0f; demoHead[15] = 1f
    }

    private fun rebuildLens() {
        lensDirty = false
        val metrics = resources.displayMetrics
        val w = width / metrics.xdpi * 0.0254f
        val h = height / metrics.ydpi * 0.0254f
        // The Gear VR has its own lenses: their curve and distance replace the Cardboard settings.
        lens = if (gear.ready) LensGeometry(w, h, prefs.ipdMm / 1000f, GearVrLens.SCREEN_TO_LENS, 1f, GearVrLens::distort)
        else LensGeometry(w, h, prefs.ipdMm / 1000f, prefs.lensMm / 1000f, prefs.distortion / 100f)

        val data = FloatArray(MESH * MESH * 6 * 2 * 5)
        val uv = FloatArray(2)
        var n = 0
        for (eye in 0..1) for (j in 0 until MESH) for (i in 0 until MESH)
            for ((di, dj) in CORNERS) {
                val u = (i + di) / MESH.toFloat()
                val v = (j + dj) / MESH.toFloat()
                lens.leftEyeUv(u, v, uv)
                // The right eye is a mirror image of the left eye.
                data[n++] = if (eye == 0) u - 1f else 1f - u
                data[n++] = v * 2f - 1f
                data[n++] = if (eye == 0) uv[0] else 1f - uv[0]
                data[n++] = uv[1]
                data[n++] = eye.toFloat()
            }
        if (lensMesh != 0) glDeleteBuffers(1, intArrayOf(lensMesh), 0)
        lensMesh = Gl.buffer(data)

        // At the center, 1 = the screen's native resolution.
        val quality = MAX_QUALITY
        val density = (if (gear.ready) GearVrLens.SCREEN_TO_LENS else prefs.lensMm / 1000f) * metrics.xdpi / 0.0254f * quality
        val ew = max(64, ((lens.outer + lens.inner) * density).toInt())
        val eh = max(64, (lens.vertical * 2 * density).toInt())
        if (eyes?.width != ew * 2 || eyes?.height != eh) {
            eyes?.release()
            eyes = Target(ew * 2, eh)
        }
    }

    private companion object {
        const val MONO_FOV = 66f
        const val NEAR = 0.05f
        const val MESH = 32
        const val STALL_MS = 1500L
        /** Demo video: 70 degrees horizontal, 16:9 (same as the camera's sharp field of view). */
        const val DEMO_TAN_X = 0.7002f
        const val DEMO_TAN_Y = 0.3939f
        /** Render at 1.4x the screen and downsample: sharper edges, no text shimmer. More is unnoticeable and only adds heat. */
        const val MAX_QUALITY = 1.4f
        /** Sideways distance of the main and ultrawide lenses from the screen's middle (meters). */
        const val MAIN_LENS_X = -0.038f
        const val WIDE_LENS_X = -0.056f
        const val HAND_W = 640
        const val HAND_H = 360
        val CORNERS = listOf(0 to 0, 1 to 0, 0 to 1, 0 to 1, 1 to 0, 1 to 1)
    }
}

/** RGBA8888, no depth, GLES3; EGL_RECORDABLE_ANDROID when possible (can render into a video encoder). */
private object RecordableConfigChooser : GLSurfaceView.EGLConfigChooser {
    private const val RECORDABLE = 0x3142
    private const val ES3 = 0x40

    override fun chooseConfig(egl: javax.microedition.khronos.egl.EGL10, display: javax.microedition.khronos.egl.EGLDisplay): EGLConfig {
        fun pick(recordable: Boolean): EGLConfig? {
            val attrs = mutableListOf(
                javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_GREEN_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_BLUE_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE, 8,
                javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE, 0,
                javax.microedition.khronos.egl.EGL10.EGL_RENDERABLE_TYPE, ES3,
            )
            if (recordable) attrs += listOf(RECORDABLE, 1)
            attrs += javax.microedition.khronos.egl.EGL10.EGL_NONE
            val configs = arrayOfNulls<EGLConfig>(16)
            val count = IntArray(1)
            if (!egl.eglChooseConfig(display, attrs.toIntArray(), configs, configs.size, count) || count[0] == 0) return null
            // Pick an exact 8-8-8-8 config (configs with deeper buffers may come first in the list).
            val value = IntArray(1)
            fun size(c: EGLConfig, a: Int) = if (egl.eglGetConfigAttrib(display, c, a, value)) value[0] else -1
            return configs.take(count[0]).filterNotNull().firstOrNull { c ->
                size(c, javax.microedition.khronos.egl.EGL10.EGL_RED_SIZE) == 8 && size(c, javax.microedition.khronos.egl.EGL10.EGL_ALPHA_SIZE) == 8 &&
                    size(c, javax.microedition.khronos.egl.EGL10.EGL_DEPTH_SIZE) == 0
            } ?: configs[0]
        }
        return pick(true) ?: pick(false) ?: error("no suitable EGL config")
    }
}
