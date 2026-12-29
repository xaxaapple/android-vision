package dev.kurucan.vision

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.sqrt

/** One tracked hand. [points]: 21 joints as view-angle tangents (x,y); [depth]: distance from the camera (m). */
class HandFrame(val points: FloatArray, val depth: Float)

/**
 * Both hands from small copies of the camera picture. Frames stay in memory and are never stored.
 * Slot 0 is the right hand, slot 1 the left.
 */
class HandTracker(
    private val context: Context,
    sinks: List<PinchDetector.Sink>,
    private val onFrames: (Array<HandFrame?>) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val pinch = sinks.map(::PinchDetector)
    private val busy = AtomicBoolean()
    private val worker = Executors.newSingleThreadExecutor()
    // Worker thread only.
    private var landmarker: HandLandmarker? = null
    private var bitmap: Bitmap? = null
    private var failed = false
    @Volatile private var lastHand = 0L
    @Volatile private var lastDetect = 0L
    private var pixels: ByteBuffer? = null

    /** Rare checks once no hand has been visible for a while: less heat with the hands down. */
    private fun due(): Boolean {
        val now = SystemClock.uptimeMillis()
        val idle = now - lastHand
        return now - lastDetect >= if (idle < 1500) 30 else if (idle < 4000) 60 else 140
    }

    fun wantsHands() = due() && !busy.get()

    /** GL thread: buffer to fill if hands should be detected, otherwise null. */
    fun handBuffer(w: Int, h: Int): ByteBuffer? {
        if (!due() || !busy.compareAndSet(false, true)) return null
        return pixels?.takeIf { it.capacity() == w * h * 4 } ?: ByteBuffer.allocateDirect(w * h * 4).also { pixels = it }
    }

    /** [lens]: fx, fy, cx, cy relative to the texture (0..1). [flip]: the image was read rotated 180 degrees. */
    fun submitBuffer(w: Int, h: Int, lens: FloatArray, flip: Boolean, filled: Boolean) {
        if (!filled) return busy.set(false)
        val l = lens.copyOf()
        val ok = runCatching {
            worker.execute {
                try {
                    val image = bitmap?.takeIf { it.width == w && it.height == h }
                        ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
                    pixels!!.rewind()
                    image.copyPixelsFromBuffer(pixels!!)
                    detect(image) { x, y, out, i ->
                        val u = if (flip) 1 - x else x
                        val v = if (flip) 1 - y else y
                        val s = if (flip) -1f else 1f
                        out[i] = s * (u - l[2]) / l[0]
                        out[i + 1] = s * (l[3] - v) / l[1]
                    }
                } catch (e: Exception) {
                    Log.w("Vision", "hand image", e)
                } finally {
                    busy.set(false)
                }
            }
        }.isSuccess
        if (!ok) busy.set(false)
    }

    fun stopped() {
        runCatching { worker.execute { pinch.forEach { it.reset() }; onFrames(arrayOfNulls(2)) } }
    }

    fun close() {
        worker.execute {
            landmarker?.close()
            landmarker = null
        }
        worker.shutdown()
    }

    private fun detect(source: Bitmap, project: (Float, Float, FloatArray, Int) -> Unit) {
        lastDetect = SystemClock.uptimeMillis()
        if (failed) return
        try {
            val detector = landmarker ?: create().also { landmarker = it }
            handle(detector.detectForVideo(BitmapImageBuilder(source).build(), lastDetect), project)
        } catch (e: Exception) {
            Log.e("Vision", "hand tracking", e)
            failed = true
            onError("Couldn't start hand tracking")
        }
    }

    private fun handle(result: HandLandmarkerResult, project: (Float, Float, FloatArray, Int) -> Unit) {
        val frames = arrayOfNulls<HandFrame>(2)
        val seen = BooleanArray(2)
        for (n in result.landmarks().indices) {
            val hand = result.landmarks()[n]
            val world = result.worldLandmarks().getOrNull(n) ?: continue
            // MediaPipe assumes a mirrored picture: with the rear camera the right hand is reported as "Left".
            var slot = if (result.handedness().getOrNull(n)?.firstOrNull()?.categoryName() == "Left") 0 else 1
            if (seen[slot]) slot = 1 - slot
            seen[slot] = true
            lastHand = SystemClock.uptimeMillis()
            val points = FloatArray(42)
            for (i in 0 until 21) project(hand[i].x(), hand[i].y(), points, i * 2)
            fun distance(a: Int, b: Int): Float {
                val x = world[a].x() - world[b].x()
                val y = world[a].y() - world[b].y()
                val z = world[a].z() - world[b].z()
                return sqrt(x * x + y * y + z * z)
            }
            // Distance = real size / angular size, over several palm edges so it holds as the hand turns.
            var real = 0f
            var angular = 0f
            for ((p, q) in PALM) {
                real += hypot(world[p].x() - world[q].x(), world[p].y() - world[q].y())
                angular += hypot(points[p * 2] - points[q * 2], points[p * 2 + 1] - points[q * 2 + 1])
            }
            val depth = real / angular.coerceAtLeast(0.01f)
            val ax = points[10] - points[0]; val ay = points[11] - points[1]
            val bx = points[34] - points[0]; val by = points[35] - points[1]
            val turn = (ax * by - ay * bx) / (hypot(ax, ay) * hypot(bx, by)).coerceAtLeast(1e-5f)
            val palm = if (slot == 0) turn else -turn
            val tips = FloatArray(10)
            for ((i, joint) in TIPS.withIndex()) {
                tips[i * 2] = points[joint * 2]
                tips[i * 2 + 1] = points[joint * 2 + 1]
            }
            frames[slot] = HandFrame(points, depth)
            pinch[slot].update(tips, distance(4, 8) / distance(0, 9).coerceAtLeast(0.01f), depth, palm)
        }
        for (i in 0..1) if (!seen[i]) pinch[i].lost()
        onFrames(frames)
    }

    private fun create(): HandLandmarker {
        fun build(delegate: Delegate) = HandLandmarker.createFromOptions(
            context.applicationContext,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(delegate).build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.4f)
                // Confidence drops when fingers touch; don't drop the hand right away.
                .setMinHandPresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .build(),
        )
        return try {
            build(Delegate.GPU)
        } catch (e: Exception) {
            Log.w("Vision", "no GPU, falling back to CPU", e)
            build(Delegate.CPU)
        }
    }

    private companion object {
        val TIPS = intArrayOf(4, 8, 12, 16, 20)
        val PALM = listOf(0 to 5, 0 to 17, 5 to 17, 0 to 9)
    }
}
