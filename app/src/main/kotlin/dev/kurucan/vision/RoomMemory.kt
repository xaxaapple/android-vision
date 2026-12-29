package dev.kurucan.vision

import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Remembers where things were put on the walls of a room, between sessions and without any cloud.
 * Each remembered spot has a small picture of the wall next to it; when ARCore recognizes the picture again,
 * the saved "room coordinates" are mapped onto the current session. No Android classes, so it is unit tested.
 */
class RoomMemory(private val dir: File) {
    /** A wall picture: its middle and the direction the wall faces (degrees), in room coordinates. */
    class Snapshot(val name: String, val room: Int, val width: Float, val x: Float, val y: Float, val z: Float, val yaw: Float)

    /** A window or widget on a wall, in room coordinates. */
    class Pin(val room: Int, val key: String, val x: Float, val y: Float, val z: Float, val yaw: Float, val size: Float)

    /** Room coordinates to this session: turn by [yaw] degrees about the vertical, then move. */
    class Shift(val yaw: Float, val x: Float, val y: Float, val z: Float) {
        private val c = cos(Math.toRadians(yaw.toDouble())).toFloat()
        private val s = sin(Math.toRadians(yaw.toDouble())).toFloat()

        fun toSession(p: FloatArray) = floatArrayOf(p[0] * c + p[2] * s + x, p[1] + y, -p[0] * s + p[2] * c + z)

        fun toRoom(p: FloatArray): FloatArray {
            val a = p[0] - x
            val b = p[2] - z
            return floatArrayOf(a * c - b * s, p[1] - y, a * s + b * c)
        }

        companion object {
            /** From where the picture is now and where it was saved. */
            fun between(saved: Snapshot, position: FloatArray, yaw: Float): Shift {
                val turn = Shift(yaw - saved.yaw, 0f, 0f, 0f)
                val p = turn.toSession(floatArrayOf(saved.x, saved.y, saved.z))
                return Shift(turn.yaw, position[0] - p[0], position[1] - p[1], position[2] - p[2])
            }
        }
    }

    private val index = File(dir, "room.txt")
    val snapshots = ArrayList<Snapshot>()
    val pins = ArrayList<Pin>()

    /** The room this session is in; -1 until a picture is recognized or something is pinned. */
    var room = -1
        private set
    var shift = Shift(0f, 0f, 0f, 0f)
        private set
    /** The current room was made up this session, because nothing had been recognized when something was pinned. */
    private var fresh = false
    /** Set once when a saved room is recognized; the owner clears it after restoring. */
    @Volatile var recognized = false

    init {
        load()
    }

    fun picture(name: String) = File(dir, "$name.png")

    @Synchronized
    fun forgetSession() {
        room = -1
        fresh = false
        shift = Shift(0f, 0f, 0f, 0f)
        recognized = false
    }

    /** ARCore sees the picture [name] at [position] (session coordinates), its wall facing [yaw]. */
    @Synchronized
    fun seen(name: String, position: FloatArray, yaw: Float) {
        val saved = snapshots.firstOrNull { it.name == name } ?: return
        // The first recognition decides; a different room can't take over mid-session.
        if (room >= 0 && !(fresh && saved.room != room)) return
        val made = room
        room = saved.room
        shift = Shift.between(saved, position, yaw)
        if (fresh) adopt(made)
        fresh = false
        recognized = true
    }

    private fun currentRoom(): Int {
        if (room < 0) {
            room = (pins.map { it.room } + snapshots.map { it.room }).maxOrNull()?.plus(1) ?: 0
            fresh = true
        }
        return room
    }

    /** A room made up this session turned out to be a known one: what was saved in session coordinates moves over. */
    private fun adopt(made: Int) {
        fun moved(x: Float, y: Float, z: Float) = shift.toRoom(floatArrayOf(x, y, z))
        for ((i, s) in snapshots.withIndex()) if (s.room == made) {
            val p = moved(s.x, s.y, s.z)
            snapshots[i] = Snapshot(s.name, room, s.width, p[0], p[1], p[2], s.yaw - shift.yaw)
        }
        for (new in pins.filter { it.room == made }) {
            pins.removeAll { it.key == new.key }
            val p = moved(new.x, new.y, new.z)
            pins += Pin(room, new.key, p[0], p[1], p[2], new.yaw - shift.yaw, new.size)
        }
        store()
    }

    /** Is there a picture near this spot (session coordinates)? */
    @Synchronized
    fun covered(position: FloatArray): Boolean {
        val p = shift.toRoom(position)
        return snapshots.any { it.room == room && hypot(hypot(it.x - p[0], it.y - p[1]), it.z - p[2]) < 1.2f }
    }

    /** Stores a wall picture taken now; [save] writes the image file. */
    @Synchronized
    fun addSnapshot(width: Float, position: FloatArray, yaw: Float, save: (File) -> Unit): Snapshot {
        val id = currentRoom()
        val name = "wall${System.currentTimeMillis()}"
        dir.mkdirs()
        save(picture(name))
        val p = shift.toRoom(position)
        val snapshot = Snapshot(name, id, width, p[0], p[1], p[2], yaw - shift.yaw)
        snapshots += snapshot
        // ARCore gets slower with many pictures: drop the oldest.
        while (snapshots.size > MAX_SNAPSHOTS) picture(snapshots.removeAt(0).name).delete()
        store()
        return snapshot
    }

    @Synchronized
    fun pin(key: String, position: FloatArray, yaw: Float, size: Float) {
        val id = currentRoom()
        pins.removeAll { it.key == key }
        val p = shift.toRoom(position)
        pins += Pin(id, key, p[0], p[1], p[2], yaw - shift.yaw, size)
        store()
    }

    @Synchronized
    fun unpin(key: String) {
        if (pins.removeAll { it.key == key }) store()
    }

    /** Pins of the current room as session positions and facing directions. */
    @Synchronized
    fun restore(): List<Triple<Pin, FloatArray, Float>> =
        pins.filter { it.room == room }.map { Triple(it, shift.toSession(floatArrayOf(it.x, it.y, it.z)), it.yaw + shift.yaw) }

    private fun store() {
        dir.mkdirs()
        val text = buildString {
            for (s in snapshots) appendLine("S\t${s.name}\t${s.room}\t${s.width}\t${s.x}\t${s.y}\t${s.z}\t${s.yaw}")
            for (p in pins) appendLine("P\t${p.key}\t${p.room}\t${p.x}\t${p.y}\t${p.z}\t${p.yaw}\t${p.size}")
        }
        val temp = File(dir, "room.tmp")
        temp.writeText(text)
        temp.renameTo(index)
    }

    private fun load() {
        if (!index.exists()) return
        for (line in index.readLines()) {
            val f = line.split('\t')
            if (f.size < 8) continue
            val room = f[2].toIntOrNull() ?: continue
            val n = f.drop(3).take(5).mapNotNull(String::toFloatOrNull)
            if (n.size < 5) continue
            if (f[0] == "S") snapshots += Snapshot(f[1], room, n[0], n[1], n[2], n[3], n[4])
            else if (f[0] == "P") pins += Pin(room, f[1], n[0], n[1], n[2], n[3], n[4])
        }
    }

    companion object {
        const val MAX_SNAPSHOTS = 40

        /** Direction (degrees) a wall with this normal faces. */
        fun yawOf(x: Float, z: Float) = Math.toDegrees(atan2(x, z).toDouble()).toFloat()
    }
}
