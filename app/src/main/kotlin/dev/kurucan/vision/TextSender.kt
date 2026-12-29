package dev.kurucan.vision

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyCharacterMap
import android.view.KeyEvent

/**
 * Types into an app window. ASCII goes as key events; other text (Cyrillic, ₽, «») has no key codes,
 * so it is pasted through the clipboard and the previous clipboard is restored afterwards.
 */
class TextSender(context: Context, private val shell: ShellClient) {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
    private val queue = ArrayDeque<() -> Long>()
    private var running = false
    private var saved: ClipData? = null
    private var holding = false
    private val restore = Runnable {
        if (holding) runCatching { saved?.let(clipboard::setPrimaryClip) ?: clipboard.clearPrimaryClip() }
        holding = false
        saved = null
    }

    fun type(displayId: Int, text: String) = enqueue {
        val events = if (text.all { it.code in 32..126 }) map.getEvents(text.toCharArray()) else null
        if (events != null) {
            for (e in events) shell.call { it.key(displayId, e.action, e.keyCode, e.metaState) }
            20L
        } else {
            main.removeCallbacks(restore)
            if (!holding) {
                saved = runCatching { clipboard.primaryClip }.getOrNull()
                holding = true
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("Vision keyboard", text))
            press(displayId, KeyEvent.KEYCODE_PASTE, 0)
            main.postDelayed(restore, 1500)
            90L // the target app reads the clipboard asynchronously
        }
    }

    fun key(displayId: Int, code: Int, meta: Int) = enqueue {
        press(displayId, code, meta)
        20L
    }

    private fun press(displayId: Int, code: Int, meta: Int) {
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) shell.call { it.key(displayId, action, code, meta) }
    }

    private fun enqueue(job: () -> Long) {
        main.post {
            queue.addLast(job)
            if (!running) next()
        }
    }

    private fun next() {
        val job = queue.removeFirstOrNull()
        running = job != null
        if (job != null) main.postDelayed(::next, runCatching(job).getOrDefault(20L))
    }
}
