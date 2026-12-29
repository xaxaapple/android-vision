package dev.kurucan.vision

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.atan2
import kotlin.math.sqrt

/** Head orientation from the Gear VR headset's own sensor over USB. Needs no root and no Meta services. */
class GearVr(private val context: Context, private val onStatus: (String) -> Unit) : Orientation {
    private val usb = context.getSystemService(UsbManager::class.java)
    @Volatile private var running = false
    @Volatile override var ready = false
        private set
    private val lock = Any()
    private val fusion = GyroFusion()
    private var rate = 0f
    private val times = LongArray(HISTORY)
    private val history = Array(HISTORY) { FloatArray(4) }
    private var at = 0
    private var yawOffset = 0f
    private var recenterPending = true
    private val matrix = FloatArray(16)
    private val yaw = FloatArray(16)
    private var reader: Thread? = null
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (running && intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) connect()
        }
    }

    private fun device(): UsbDevice? = usb.deviceList.values.firstOrNull { it.vendorId == SAMSUNG && it.productId == GEAR_VR }

    fun start() {
        if (running) return
        running = true
        val filter = IntentFilter(PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        registered = true
        if (device() == null) onStatus("Gear VR not found on USB") else connect()
    }

    private fun connect() {
        val d = device() ?: return
        if (reader?.isAlive == true) return
        if (!usb.hasPermission(d)) {
            val intent = Intent(PERMISSION).setPackage(context.packageName)
            usb.requestPermission(d, PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_MUTABLE))
            return
        }
        for (i in 0 until d.interfaceCount) {
            val face = d.getInterface(i)
            if (face.interfaceClass != UsbConstants.USB_CLASS_HID) continue
            val input = (0 until face.endpointCount).map(face::getEndpoint)
                .firstOrNull { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_INT } ?: continue
            val connection = usb.openDevice(d) ?: break
            if (!connection.claimInterface(face, true)) {
                connection.close()
                continue
            }
            reader = thread(name = "gearvr") { read(connection, face, input) }
            return
        }
        onStatus("Couldn't open the Gear VR sensor")
    }

    private fun read(connection: UsbDeviceConnection, face: UsbInterface, input: UsbEndpoint) {
        val buffer = ByteArray(64)
        var lastAlive = 0L
        var last = 0L
        var silent = 0
        try {
            while (running && silent < 20) {
                val now = SystemClock.uptimeMillis()
                if (now - lastAlive > 3000) {
                    val report = GearVrProtocol.keepAlive(10_000)
                    // HID SET_REPORT, feature report 8.
                    connection.controlTransfer(0x21, 0x09, 0x0308, face.id, report, report.size, 100)
                    lastAlive = now
                }
                val size = connection.bulkTransfer(input, buffer, buffer.size, 100)
                if (size <= 0) {
                    silent++
                    continue
                }
                val samples = GearVrProtocol.parse(buffer, size) ?: continue
                silent = 0
                val time = SystemClock.elapsedRealtimeNanos()
                val dt = if (last == 0L) 0.001f else ((time - last) * 1e-9f / samples.size.coerceAtLeast(1)).coerceIn(0.0002f, 0.02f)
                last = time
                synchronized(lock) {
                    for (s in samples) {
                        fusion.update(s.accel, s.gyro, dt)
                        rate = sqrt(s.gyro[0] * s.gyro[0] + s.gyro[1] * s.gyro[1] + s.gyro[2] * s.gyro[2])
                    }
                    times[at] = time
                    fusion.q.copyInto(history[at])
                    at = (at + 1) % HISTORY
                }
                if (!ready) {
                    ready = true
                    recenterPending = true
                    onStatus("Gear VR sensor connected")
                }
            }
            if (running) onStatus("Gear VR sensor stopped, using the phone's sensors")
        } catch (e: Exception) {
            Log.w("Vision", "gear vr", e)
        } finally {
            ready = false
            runCatching { connection.releaseInterface(face) }
            connection.close()
        }
    }

    fun stop() {
        running = false
        reader?.join(500)
        reader = null
        ready = false
        if (registered) context.unregisterReceiver(receiver)
        registered = false
    }

    override val turnRate get() = synchronized(lock) { rate }

    override fun recenter() {
        recenterPending = true
    }

    override fun correctYaw(delta: Float) {
        yawOffset -= delta
    }

    override fun read(out: FloatArray, displayRotation: Int) {
        val q = synchronized(lock) { fusion.q.copyOf() }
        HeadTracker.quatToMatrix(q, matrix)
        if (recenterPending) {
            yawOffset = atan2(matrix[8], matrix[10])
            recenterPending = false
        }
        turn(out)
    }

    override fun readAt(time: Long, out: FloatArray, displayRotation: Int) {
        val q = synchronized(lock) {
            var best = 0
            for (i in 1 until HISTORY) if (kotlin.math.abs(times[i] - time) < kotlin.math.abs(times[best] - time)) best = i
            (if (times[best] == 0L) fusion.q else history[best]).copyOf()
        }
        HeadTracker.quatToMatrix(q, matrix)
        turn(out)
    }

    private fun turn(out: FloatArray) {
        Matrix.setRotateM(yaw, 0, Math.toDegrees(-yawOffset.toDouble()).toFloat(), 0f, 1f, 0f)
        Matrix.multiplyMM(out, 0, yaw, 0, matrix, 0)
    }

    companion object {
        private const val PERMISSION = "dev.kurucan.vision.USB"
        private const val SAMSUNG = 0x04e8
        private const val GEAR_VR = 0xa500
        private const val HISTORY = 512
    }
}
