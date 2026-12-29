package dev.kurucan.vision

import android.content.Context
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** The app's own preferences; system settings are never touched. */
class Prefs(context: Context) {
    private val store = context.applicationContext.getSharedPreferences("vision", Context.MODE_PRIVATE)

    var stereo by bool("stereo", true)
    var dwell by bool("dwell", false)
    var hands by bool("hands", true)
    /** Scan the room on entry so windows stay fixed in the room. */
    var room by bool("room", true)
    /** On: the pointer follows the hand. Off: the gazed point is selected and the hand only clicks. */
    var handPointer by bool("handRay", false)
    var environment by int("environment", 3, 0..3)
    /** Small menu that opens when the palm faces the user. */
    var wristMenu by bool("wristMenu", true)
    /** When on, a flat (undistorted) demo video is recorded during the VR session. */
    var demo by bool("demo", false)
    /** Virtual environment blended into the real world (0 Lake, 1 Moon, 2 Dunes). */
    var blendKind by int("blendKind", 0, 0..2)
    /** Head tracking from a Gear VR (SM-R325) headset over USB. */
    var gearVr by bool("gearVr", false)
    /** 0.6x passthrough without position tracking, instead of ARCore. */
    var wide by bool("wide", false)
    var sounds by bool("sounds", true)
    var calendarWidget by bool("calendarWidget", false)
    /** 0.6x passthrough while ARCore tracks. [ultraTrying] stays set if starting it took the app down. */
    var ultra by bool("ultra", true)
    var ultraTrying by bool("ultraTrying", false)
    var clockWidget by bool("clockWidget", false)
    /** Saved placement of a window or widget: yaw, pitch, distance, size. */
    fun place(key: String): FloatArray? = store.getString("place:$key", null)?.split(',')?.mapNotNull(String::toFloatOrNull)?.takeIf { it.size == 4 }?.toFloatArray()
    fun savePlace(key: String, value: FloatArray) = store.edit().putString("place:$key", value.joinToString(",")).apply()
    var ipdMm by int("ipd", 63, 54..74)
    /** Screen-to-lens distance; smaller value = wider view. */
    var lensMm by int("lens", 42, 32..60)
    var distortion by int("distortion", 100, 0..160)

    private fun bool(key: String, default: Boolean) = object : ReadWriteProperty<Prefs, Boolean> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getBoolean(key, default)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Boolean) =
            store.edit().putBoolean(key, value).apply()
    }

    private fun int(key: String, default: Int, range: IntRange) = object : ReadWriteProperty<Prefs, Int> {
        override fun getValue(thisRef: Prefs, property: KProperty<*>) = store.getInt(key, default).coerceIn(range)
        override fun setValue(thisRef: Prefs, property: KProperty<*>, value: Int) =
            store.edit().putInt(key, value.coerceIn(range)).apply()
    }
}
