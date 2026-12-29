package dev.kurucan.vision

import android.view.KeyEvent
import kotlin.math.abs

/**
 * The keyboard: a floating phone-like one, or a desk keyboard with a full PC layout and a touchpad.
 * Keys are elements of a free panel, so they can be pinched, touched or tapped like any button.
 */
class KeyboardUi(
    private val text: TextPainter,
    private val sender: TextSender,
    private val target: () -> AppWindow?,
    private val click: () -> Unit,
    private val onDesk: () -> Unit,
) {
    val panel = Panel(dist = 0.9f, free = true)
    var open = false
    var desk = false
        private set
    private var lang = KeyboardLayout.Lang.EN
    private var page = KeyboardLayout.Page.LETTERS
    private var shift = false
    private var caps = false
    private var ctrl = false
    private var alt = false

    /** Touchpad cursor inside the focused window, 0..1. */
    var cursorU = 0.5f
        private set
    var cursorV = 0.5f
        private set

    private val unit get() = if (desk) 0.040f else 0.062f

    fun build(): Unit = panel.rebuild {
        val rows = if (desk) KeyboardLayout.desk(lang, shift, caps) else KeyboardLayout.floating(lang, page, shift)
        val u = unit
        val gap = u * 0.1f
        val width = rows.maxOf { r -> r.sumOf { it.units.toDouble() }.toFloat() } * u
        val rowH = u * if (desk) 1.0f else 1.15f
        val height = rows.size * rowH
        val padH = if (desk) 0.17f else 0f
        val total = height + padH + 0.11f
        panel.add(Element(0f, 0f, width + 0.06f, total, Shaders.GLASS).apply { radius = 0.045f; color = floatArrayOf(0f, 0f, 0f, 0.12f) })
        var y = total / 2 - 0.035f - rowH / 2
        for (row in rows) {
            var x = -row.sumOf { it.units.toDouble() }.toFloat() * u / 2
            for (key in row) {
                val w = key.units * u
                add(key, x + w / 2, y, w - gap, rowH - gap)
                x += w
            }
            y -= rowH
        }
        if (desk) {
            val py = y + rowH / 2 - padH / 2
            panel.add(Element(-0.03f, py, width * 0.46f, padH - 0.016f, Shaders.SOLID).apply {
                radius = 0.02f
                color = floatArrayOf(1f, 1f, 1f, 0.10f)
                pad = PAD_MOVE
                onClick = {}
            })
            panel.add(Element(width * 0.23f + 0.012f, py, 0.045f, padH - 0.016f, Shaders.SOLID).apply {
                radius = 0.02f
                color = floatArrayOf(1f, 1f, 1f, 0.16f)
                pad = PAD_SCROLL
                onClick = {}
            })
        }
        // Grab bar, floating/desk switch and close button under the keys.
        val barY = -total / 2 - 0.035f
        panel.add(Element(0f, barY, 0.2f, 0.016f, Shaders.SOLID).apply { radius = 0.008f; color = floatArrayOf(1f, 1f, 1f, 0.75f); grab = true; hitPad = 0.025f })
        pill(if (desk) "Floating" else "Desk", -0.19f, barY, 0.13f) { setDesk(!desk) }
        pill("✕", 0.16f, barY, 0.06f) { open = false }
    }

    fun setDesk(on: Boolean) {
        desk = on
        page = KeyboardLayout.Page.LETTERS
        build()
        onDesk()
    }

    private fun pill(label: String, x: Float, y: Float, w: Float, action: () -> Unit) {
        panel.add(Element(x, y, w, 0.048f, Shaders.GLASS).apply {
            radius = 0.024f
            color = floatArrayOf(0f, 0f, 0f, 0f)
            onClick = { click(); action() }
        })
        text(label, x, y, 0.024f, w)
    }

    private fun text(value: String, x: Float, y: Float, em: Float, maxWidth: Float) {
        if (value.isBlank()) return
        val t = text.text(value, 600, 12f)
        var h = em * t.height / TextPainter.PX
        var w = h * t.width / t.height
        // The texture has padding around the glyphs, so it may be a little wider than the key.
        if (w > maxWidth * 1.4f) {
            h *= maxWidth * 1.4f / w
            w = maxWidth * 1.4f
        }
        panel.add(Element(x, y, w, h, Shaders.IMAGE).apply { tex = t.id; z = 0.006f })
    }

    private fun add(key: KeyboardLayout.Key, x: Float, y: Float, w: Float, h: Float) {
        val on = when (key.action) {
            KeyboardLayout.Action.Shift -> shift
            KeyboardLayout.Action.Caps -> caps
            KeyboardLayout.Action.Ctrl -> ctrl
            KeyboardLayout.Action.Alt -> alt
            else -> false
        }
        panel.add(Element(x, y, w, h, Shaders.SOLID).apply {
            radius = minOf(w, h) * 0.3f
            color = floatArrayOf(1f, 1f, 1f, if (on) 0.6f else 0.13f)
            lift = 0.012f
            onClick = { press(key) }
            key.alt?.let { alternative -> onLong = { click(); type(alternative, 0) } }
        })
        text(key.label, x, y, h * if (key.label.length > 2) 0.34f else 0.48f, w)
    }

    private fun press(key: KeyboardLayout.Key) {
        click()
        when (val a = key.action) {
            is KeyboardLayout.Action.Type -> type(a.text, key.code)
            is KeyboardLayout.Action.Code -> {
                target()?.let { sender.key(it.displayId, a.code, meta()) }
                release()
            }
            KeyboardLayout.Action.Shift -> { shift = !shift; build() }
            KeyboardLayout.Action.Caps -> { caps = !caps; build() }
            KeyboardLayout.Action.Ctrl -> { ctrl = !ctrl; build() }
            KeyboardLayout.Action.Alt -> { alt = !alt; build() }
            KeyboardLayout.Action.Language -> {
                lang = if (lang == KeyboardLayout.Lang.EN) KeyboardLayout.Lang.RU else KeyboardLayout.Lang.EN
                build()
            }
            is KeyboardLayout.Action.Show -> { page = a.page; build() }
            KeyboardLayout.Action.Desk -> setDesk(!desk)
            KeyboardLayout.Action.Close -> open = false
        }
    }

    private fun type(value: String, code: Int) {
        val win = target() ?: return
        if ((ctrl || alt) && code != 0) sender.key(win.displayId, code, meta())
        else sender.type(win.displayId, value)
        release()
    }

    private fun meta() = (if (ctrl) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0) or
        (if (alt) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON else 0) or
        (if (shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0)

    /** One-shot modifiers switch off after a key. */
    private fun release() {
        if (!shift && !ctrl && !alt) return
        shift = false
        ctrl = false
        alt = false
        build()
    }

    // ---------------------------------------------------------------- touchpad

    private var lastX = 0f
    private var lastY = 0f
    private var travelled = 0f
    private var scrolled = 0f

    fun padDown(x: Float, y: Float) {
        lastX = x
        lastY = y
        travelled = 0f
        scrolled = 0f
    }

    fun padMove(kind: Int, x: Float, y: Float) {
        val dx = x - lastX
        val dy = y - lastY
        lastX = x
        lastY = y
        travelled += abs(dx) + abs(dy)
        if (kind == PAD_MOVE) {
            cursorU = (cursorU + dx * 3.5f).coerceIn(0f, 1f)
            cursorV = (cursorV - dy * 4.5f).coerceIn(0f, 1f)
        } else {
            scrolled += dy
            if (abs(scrolled) > 0.008f) {
                target()?.scroll(cursorU, cursorV, 0f, if (scrolled > 0) -0.5f else 0.5f)
                scrolled = 0f
            }
        }
    }

    /** A short touch without movement is a click at the cursor. */
    fun padUp(kind: Int) {
        if (kind != PAD_MOVE || travelled > 0.012f) return
        val win = target() ?: return
        click()
        win.touchDown(cursorU, cursorV, false)
        win.touchUp()
    }

    companion object {
        const val PAD_MOVE = 1
        const val PAD_SCROLL = 2
    }
}
