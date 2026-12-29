package dev.kurucan.vision

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.google.ar.core.Session
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * The ultrawide lens next to ARCore: ARCore keeps tracking through the main lens while the 0.6x picture streams
 * from the same logical camera (ARCore "shared camera" plus a physical camera output).
 * [onFailed] is called if the phone refuses; the caller then uses ARCore alone.
 */
class UltraStream private constructor(
    private val context: Context,
    private val cameraId: String,
    private val physicalId: String,
    private val size: Size,
    val tanX: Float,
    val tanY: Float,
) {
    var texture = 0
        private set
    @Volatile var ready = false
        private set
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var thread: HandlerThread? = null
    @Volatile private var device: CameraDevice? = null
    @Volatile private var capture: CameraCaptureSession? = null
    @Volatile private var generation = 0
    private val frame = AtomicBoolean()

    val starting get() = thread != null

    /** GL thread. [resume] starts ARCore once the camera streams; it is called on the camera thread. */
    @SuppressLint("MissingPermission")
    fun start(session: Session, resume: () -> Unit, onFailed: () -> Unit) {
        if (starting) return
        val mine = ++generation
        fun fail(why: String, error: Throwable? = null) {
            Log.w("Vision", "ultrawide with tracking: $why", error)
            if (mine == generation) onFailed()
        }
        try {
            if (texture == 0) texture = Gl.externalTexture()
            val st = SurfaceTexture(texture).apply {
                setDefaultBufferSize(size.width, size.height)
                setOnFrameAvailableListener { frame.set(true) }
            }
            surfaceTexture = st
            val target = Surface(st)
            surface = target
            val t = HandlerThread("ultra-camera").also { it.start() }
            thread = t
            val handler = Handler(t.looper)
            val shared = session.sharedCamera
            shared.setAppSurfaces(cameraId, listOf(target))
            val manager = context.getSystemService(CameraManager::class.java)
            val onDevice = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (mine != generation) return camera.close()
                    device = camera
                    try {
                        val targets = shared.arCoreSurfaces + target
                        val outputs = targets.map { s -> OutputConfiguration(s).also { if (s === target) it.setPhysicalCameraId(physicalId) } }
                        val onSession = object : CameraCaptureSession.StateCallback() {
                            private var resumed = false
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (mine != generation) return s.close()
                                capture = s
                                try {
                                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                    targets.forEach(request::addTarget)
                                    request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                                    request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                                    s.setRepeatingRequest(request.build(), null, handler)
                                } catch (e: Exception) {
                                    fail("request refused", e)
                                }
                            }

                            override fun onActive(s: CameraCaptureSession) {
                                if (mine != generation || resumed) return
                                resumed = true
                                resume()
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) = fail("streams refused")
                        }
                        val config = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR, outputs, { handler.post(it) },
                            shared.createARSessionStateCallback(onSession, handler),
                        )
                        if (runCatching { camera.isSessionConfigurationSupported(config) }.getOrNull() == false) return fail("combination not supported")
                        camera.createCaptureSession(config)
                    } catch (e: Exception) {
                        fail("session", e)
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    fail("camera taken away")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    fail("camera error $error")
                }
            }
            manager.openCamera(cameraId, shared.createARDeviceStateCallback(onDevice, handler), handler)
        } catch (e: Exception) {
            fail("open", e)
        }
    }

    /** GL thread. true when a new picture arrived. */
    fun update(): Boolean {
        val st = surfaceTexture ?: return false
        if (!frame.getAndSet(false)) return false
        st.updateTexImage()
        ready = true
        return true
    }

    /** After ARCore has been paused. */
    fun stop() {
        generation++
        runCatching { capture?.close() }
        runCatching { device?.close() }
        capture = null
        device = null
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
        thread?.quitSafely()
        thread = null
        ready = false
    }

    companion object {
        /** The ultrawide of the logical camera ARCore uses, or null. */
        fun find(context: Context, cameraId: String): UltraStream? = runCatching {
            val manager = context.getSystemService(CameraManager::class.java)
            val logical = manager.getCameraCharacteristics(cameraId)
            val main = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
            var best: Pair<String, Float>? = null
            for (id in logical.physicalCameraIds) {
                val c = manager.getCameraCharacteristics(id)
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.get(0) ?: continue
                if (focal < main * 0.75f && (best == null || focal < best.second)) best = id to focal
            }
            val (id, focal) = best ?: return null
            val c = manager.getCameraCharacteristics(id)
            val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
            val size = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                .getOutputSizes(SurfaceTexture::class.java)
                .filter { abs(it.width * 3 - it.height * 4) < 16 }
                .minByOrNull { abs(it.width - 1600) } ?: return null
            val tanX = sensor.width / (2f * focal)
            UltraStream(context, cameraId, id, size, tanX, tanX * size.height / size.width)
        }.getOrNull()
    }
}
