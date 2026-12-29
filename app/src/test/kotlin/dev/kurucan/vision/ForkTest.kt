package dev.kurucan.vision

import dev.kurucan.vision.KeyboardLayout.Action
import dev.kurucan.vision.KeyboardLayout.Lang
import dev.kurucan.vision.KeyboardLayout.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkTest {
    private fun typed(rows: List<List<KeyboardLayout.Key>>) =
        rows.flatten().flatMap { listOfNotNull((it.action as? Action.Type)?.text, it.alt) }.joinToString("")

    @Test fun bothAlphabetsAreComplete() {
        val ru = typed(KeyboardLayout.floating(Lang.RU, Page.LETTERS, false))
        for (c in "абвгдеёжзийклмнопрстуфхцчшщъыьэюя") assertTrue("$c", c in ru)
        val en = typed(KeyboardLayout.floating(Lang.EN, Page.LETTERS, false))
        for (c in 'a'..'z') assertTrue("$c", c in en)
        val deskRu = typed(KeyboardLayout.desk(Lang.RU, false, false))
        for (c in "абвгдеёжзийклмнопрстуфхцчшщъыьэюя") assertTrue("$c", c in deskRu)
    }

    @Test fun symbolsArePresent() {
        val all = typed(KeyboardLayout.floating(Lang.RU, Page.SYMBOLS, false)) + typed(KeyboardLayout.floating(Lang.RU, Page.MORE, false))
        for (c in "1234567890.,?!@#%&*()+=-_/\\:;\"'[]{}<>₽€«»№—…") assertTrue("$c", c in all)
    }

    @Test fun shiftedRussianDigits() {
        val out = typed(KeyboardLayout.desk(Lang.RU, true, false))
        assertTrue("\"№;%:?*" in out)
    }

    @Test fun gearVrSampleUnpacks() {
        // 9.81 m/s² on y, packed as three signed 21-bit values.
        val value = 98100L
        val packed = value shl (64 - 42)
        val bytes = ByteArray(8) { (packed shr (56 - it * 8)).toByte() }
        val v = GearVrProtocol.vector(bytes, 0)
        assertEquals(0f, v[0], 1e-4f)
        assertEquals(9.81f, v[1], 1e-3f)
        assertEquals(0f, v[2], 1e-4f)
    }

    @Test fun gyroTurnsAndGravityHolds() {
        val f = GyroFusion()
        val rest = floatArrayOf(0f, 9.81f, 0f)
        repeat(1000) { f.update(rest, floatArrayOf(0f, (Math.PI / 2).toFloat(), 0f), 0.001f) }
        assertEquals(0.707f, f.q[1], 0.01f)
        assertEquals(0.707f, f.q[3], 0.01f)
    }

    @Test fun tapIsAQuickDip() {
        val t = TapDetector()
        var taps = 0
        listOf(0.5f, 0.5f, 0.4f, 0.25f, 0.25f, 0.25f).forEachIndexed { i, v -> if (t.update(v, 1000L + i * 33)) taps++ }
        assertEquals(1, taps)
    }

    @Test fun fingerPressesOnlyFromTheFront() {
        val t = DirectTouch()
        assertEquals(DirectTouch.Event.NONE, t.update(-0.02f, true)) // appeared behind the panel
        t.update(0.05f, true)
        assertEquals(DirectTouch.Event.DOWN, t.update(0.0f, true))
        assertEquals(DirectTouch.Event.NONE, t.update(0.02f, true)) // jitter does not release
        assertEquals(DirectTouch.Event.UP, t.update(0.05f, true))
    }

    @Test fun roomIsFoundAgainInANewSession() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val first = RoomMemory(dir)
        val shot = first.addSnapshot(0.5f, floatArrayOf(0f, 0f, -2f), 0f) { it.writeText("x") }
        first.pin("app", floatArrayOf(1f, 0.2f, -2f), 0f, 1.2f)
        // Next session: the user starts turned by 90 degrees and one meter higher.
        val next = RoomMemory(dir)
        next.seen(shot.name, floatArrayOf(-2f, 1f, 0f), 90f)
        assertTrue(next.recognized)
        val (pin, at, yaw) = next.restore().single()
        assertEquals("app", pin.key)
        assertEquals(-2f, at[0], 1e-4f)
        assertEquals(1.2f, at[1], 1e-4f)
        assertEquals(-1f, at[2], 1e-4f)
        assertEquals(90f, yaw, 1e-4f)
        val back = next.shift.toRoom(at)
        assertEquals(1f, back[0], 1e-4f)
        assertEquals(-2f, back[2], 1e-4f)
        dir.deleteRecursively()
    }

    @Test fun pinsMadeBeforeRecognitionJoinTheKnownRoom() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val shot = RoomMemory(dir).addSnapshot(0.5f, floatArrayOf(0f, 0f, -2f), 0f) { it.writeText("x") }
        val next = RoomMemory(dir)
        next.pin("early", floatArrayOf(1f, 0f, 0f), 0f, 1f)
        next.seen(shot.name, floatArrayOf(0f, 1f, -2f), 0f)
        assertTrue(next.recognized)
        val (pin, at, _) = next.restore().single()
        assertEquals(shot.room, pin.room)
        assertEquals(1f, at[0], 1e-4f)
        assertEquals(0f, at[1], 1e-4f)
        assertEquals(-1f, pin.y, 1e-4f)
        dir.deleteRecursively()
    }
}
