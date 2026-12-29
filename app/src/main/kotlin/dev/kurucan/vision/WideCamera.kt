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
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Live passthrough from the widest view of the rear camera (0.6x on the Galaxy S25), straight into a GPU texture:
 * no CPU copy. Field of view is read from the phone, not hard-coded. All methods are called on the GL thread.
 */
class WideCamera(private val context: Context, private val onError: (String) -> Unit) {
    var texture = 0
        private set
    /** Half-angle tangents of the image. */
    var tanX = 1.1f
        private set
    var tanY = 0.82f
        private set
    /** Capture time of the current image (elapsedRealtime ns). */
    var timestamp = 0L
        private set
    var ready = false
        private set
    var sensorOrientation = 90
        private set
    val active get() = surfaceTexture != null

    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var realtimeClock = true
    private val frame = AtomicBoolean()
    @Volatile private var generation = 0

    @SuppressLint("MissingPermission")
    fun start() {
        if (active) return
        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val id = manager.cameraIdList.first {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK
            }
            val c = manager.getCameraCharacteristics(id)
            val zoom = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f
            val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
            val size = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
                .getOutputSizes(SurfaceTexture::class.java)
                .filter { abs(it.width * 3 - it.height * 4) < 16 }
                .minByOrNull { abs(it.width - 1600) } ?: Size(1440, 1080)
            // Zoom ratio is defined relative to the main camera's field of view.
            tanX = sensor.width / (2f * focal) / zoom
            tanY = tanX * size.height / size.width
            sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            realtimeClock = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)!!
            val fps = fpsRanges.firstOrNull { it.lower == 60 && it.upper == 60 } ?: fpsRanges.maxWithOrNull(compareBy<Range<Int>>({ it.upper.coerceAtMost(60) }, { it.lower }))!!
            Log.i("Vision", "wide camera $id zoom=$zoom size=$size fps=$fps tan=$tanX,$tanY")

            if (texture == 0) texture = Gl.externalTexture()
            val st = SurfaceTexture(texture).apply {
                setDefaultBufferSize(size.width, size.height)
                setOnFrameAvailableListener { frame.set(true) }
            }
            surfaceTexture = st
            val target = Surface(st)
            surface = target
            val t = HandlerThread("wide-camera").also { it.start() }
            thread = t
            val handler = Handler(t.looper)
            val mine = ++generation
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (mine != generation) return camera.close()
                    device = camera
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(target)
                        set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                        // Stabilization crops and lags; both break the 1:1 view.
                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                        // Keep straight lines straight.
                        if (c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)?.contains(CameraMetadata.DISTORTION_CORRECTION_MODE_FAST) == true)
                            set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_FAST)
                    }.build()
                    camera.createCaptureSession(
                        SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(target)), { handler.post(it) },
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    if (mine != generation) return
                                    session = s
                                    runCatching { s.setRepeatingRequest(request, null, handler) }
                                        .onFailure { onError("Camera stream failed") }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) = onError("Camera stream failed")
                            },
                        ),
                    )
                }

                override fun onDisconnected(camera: CameraDevice) = camera.close()

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    this@WideCamera.onError("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            Log.e("Vision", "wide camera", e)
            stop()
            onError("Couldn't open the camera")
        }
    }

    /** true when a new image arrived. */
    fun update(): Boolean {
        val st = surfaceTexture ?: return false
        if (!frame.getAndSet(false)) return false
        st.updateTexImage()
        timestamp = if (realtimeClock) st.timestamp else SystemClock.elapsedRealtimeNanos() - 40_000_000L
        ready = true
        return true
    }

    fun stop() {
        generation++
        runCatching { session?.close() }
        runCatching { device?.close() }
        session = null
        device = null
        surface?.release()
        surface = null
        surfaceTexture?.release()
        surfaceTexture = null
        thread?.quitSafely()
        thread = null
        ready = false
    }
}
