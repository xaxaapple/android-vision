package dev.kurucan.vision

import android.graphics.Bitmap
import android.opengl.GLES30.*
import android.opengl.GLUtils
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos

/** Background: procedural environments or the real world from the camera. Used only on the GL thread. */
class Environment(private val drawQuad: () -> Unit) {
    private val generator = Program(Shaders.SCREEN_V, Shaders.ENV_F)
    private val sky = Program(Shaders.SCREEN_V, Shaders.SKY_F)
    private var pano: Target? = null

    private var shown = -1
    private var wanted = 0
    private var tile = -1
    var fade = 0f
        private set
    /** Environment ready in pano; -1: none or incomplete. */
    private var panoKind = -1
    private var genKind = -1
    /** How much of the real world turns into the virtual environment (0..1); starts in front and spreads around. */
    var immersion = 0f
    var immersionKind = 0
    private var immersionNow = 0f
    private val immersionCenter = floatArrayOf(0f, 0f, -1f)
    /** Cinema: the surroundings dim (0..1). */
    var dim = 0f
    private var dimNow = 0f
    private val blendPainter = runCatching { Program(Shaders.SCREEN_V, Shaders.BLEND_F) }.getOrNull()
    private val shade get() = fade * (1f - 0.8f * dimNow)

    /** The blend opens around [yaw] (degrees), the gaze direction. */
    fun immersionToward(yaw: Float) {
        Panel.direction(yaw, 0f, immersionCenter)
    }

    private val passthrough = runCatching { Passthrough() }
        .onFailure { android.util.Log.e("Vision", "passthrough", it) }.getOrNull()
    private var view: CameraView? = null
    private var genTick = 0

    /** The real world is shown (live camera). */
    val realWorld get() = shown == CAMERA
    /** Frosted glass samples a head-locked camera image. */
    val isCamera get() = shown == CAMERA
    val texture get() = if (shown == CAMERA) passthrough?.lowTexture ?: 0 else pano?.tex ?: 0
    /** Field of view of [texture] while the camera is shown. */
    var camTanX = 0.7f
        private set
    var camTanY = 0.52f
        private set

    fun select(kind: Int) {
        wanted = kind
    }

    /** A new camera image (or null when the camera is off). */
    fun live(next: CameraView?) {
        view = next
        if (next == null) return
        camTanX = 0.5f / next.lens[0]
        camTanY = 0.5f / next.lens[1]
        passthrough?.updateLow(next, drawQuad)
    }

    fun thumbnail(kind: Int): Int {
        val t = Target(384, 240, mipmaps = true)
        t.bind()
        generator.use()
        glUniform1i(generator["uKind"], kind)
        glUniform1i(generator["uThumb"], 1)
        glDisable(GL_BLEND)
        drawQuad()
        Gl.bind(0, t.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        return t.tex
    }

    /** Spreads heavy generation across frames: doesn't stall or overheat the GPU. */
    fun update(dt: Float) {
        if (shown != wanted) {
            fade = (fade - dt * 3f).coerceAtLeast(0f)
            if (fade > 0f) return
            if (wanted == CAMERA) {
                if (view == null) return // waiting for the first frame
                shown = CAMERA
                return
            }
            if (generate(wanted)) shown = wanted
        } else {
            fade = (fade + dt * 1.2f).coerceAtMost(1f)
        }
        // While in the real world, the virtual environment is prepared piece by piece in the background for blending.
        if (shown == CAMERA && immersion > 0f && genTick++ % 2 == 0) generate(immersionKind)
        val ready = shown == CAMERA && panoKind == immersionKind && blendPainter != null
        immersionNow += ((if (ready) immersion else 0f) - immersionNow) * (1f - kotlin.math.exp(-dt * 2.2f))
        if (immersionNow < 0.002f && immersion == 0f) immersionNow = 0f
        dimNow += (dim - dimNow) * (1f - kotlin.math.exp(-dt * 3f))
    }

    /** Generates one tile of the environment; true when all are done. */
    private fun generate(kind: Int): Boolean {
        if (panoKind == kind) return true
        if (genKind != kind) {
            genKind = kind
            panoKind = -1
            tile = -1
        }
        val target = pano ?: Target(PANO_W, PANO_H, mipmaps = true, repeat = true).also { pano = it }
        tile++
        target.bind()
        glEnable(GL_SCISSOR_TEST)
        glScissor(tile % COLS * TILE, tile / COLS * TILE, TILE, TILE)
        generator.use()
        glUniform1i(generator["uKind"], kind)
        glUniform1i(generator["uThumb"], 0)
        glDisable(GL_BLEND)
        drawQuad()
        glDisable(GL_SCISSOR_TEST)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glEnable(GL_BLEND)
        if (tile < COLS * ROWS - 1) return false
        Gl.bind(0, target.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        panoKind = kind
        tile = -1
        return true
    }

    private val handPainter = runCatching { Program(Shaders.SCREEN_V, Shaders.HAND_F) }.getOrNull()
    private var handTarget: Target? = null

    private val pbo = IntArray(2)
    private val fences = LongArray(2)
    private var pboNext = 0
    private var pboSize = 0

    /**
     * Downscales the camera frame to [w]x[h] and starts an asynchronous readback. A synchronous read waits for the GPU
     * and stalls rendering every time, so the result is collected on a later frame with [takeHands].
     */
    fun startHands(cameraTexture: Int, w: Int, h: Int, flip: Boolean) {
        val painter = handPainter ?: return
        if (fences[pboNext] != 0L) return // previous readback not collected yet
        val target = handTarget?.takeIf { it.width == w && it.height == h } ?: Target(w, h).also { handTarget?.release(); handTarget = it }
        if (pbo[0] == 0 || pboSize != w * h * 4) {
            if (pbo[0] != 0) glDeleteBuffers(2, pbo, 0)
            glGenBuffers(2, pbo, 0)
            pboSize = w * h * 4
            for (id in pbo) {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, id)
                glBufferData(GL_PIXEL_PACK_BUFFER, pboSize, null, GL_STREAM_READ)
            }
        }
        target.bind()
        glDisable(GL_BLEND)
        painter.use()
        Gl.bind(0, cameraTexture, android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        glUniform1i(painter["uTex"], 0)
        glUniform1i(painter["uFlip"], if (flip) 1 else 0)
        drawQuad()
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo[pboNext])
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        fences[pboNext] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        pboNext = 1 - pboNext
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glEnable(GL_BLEND)
    }

    /** Fills [out] if a readback has finished. Never waits. */
    fun takeHands(out: () -> java.nio.ByteBuffer?): Boolean {
        for (k in 0..1) {
            val i = (pboNext + k) % 2 // oldest first
            val f = fences[i]
            if (f == 0L) continue
            val state = glClientWaitSync(f, 0, 0)
            if (state != GL_ALREADY_SIGNALED && state != GL_CONDITION_SATISFIED) continue
            glDeleteSync(f)
            fences[i] = 0L
            val buffer = out() ?: return false
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo[i])
            val mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, pboSize, GL_MAP_READ_BIT) as? java.nio.ByteBuffer
            val ok = mapped != null
            if (mapped != null) {
                buffer.clear()
                buffer.put(mapped)
                buffer.flip()
            }
            glUnmapBuffer(GL_PIXEL_PACK_BUFFER)
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
            return ok
        }
        return false
    }

    /**
     * The real hands are shown in front of the windows, as on Vision Pro: the camera picture is drawn again
     * inside each hand's outline. Nothing is drawn on top of the fingers.
     */
    fun drawHands(head: FloatArray, tan: FloatArray, eyeX: Float, hands: Array<HandFrame?>) {
        val current = view ?: return
        val painter = passthrough ?: return
        if (shown != CAMERA) return
        for (hand in hands) {
            if (hand == null) continue
            val d = hand.depth.coerceIn(0.2f, 1.2f)
            for (i in 0 until 21) {
                val x = hand.points[i * 2] * d + current.offset[0]
                val y = hand.points[i * 2 + 1] * d + current.offset[1]
                val z = d - current.offset[2]
                seen[i * 2] = (x - eyeX) / z
                seen[i * 2 + 1] = y / z
            }
            glEnable(GL_BLEND)
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            painter.draw(current, head, tan, eyeX, shade, drawQuad, d, seen)
        }
    }

    private val seen = FloatArray(42)

    /** [tan]: tangents of the left, bottom, right and top view angles; [eyeX]: this eye's offset from the middle. */
    fun draw(head: FloatArray, tan: FloatArray, eyeX: Float) {
        glDisable(GL_BLEND)
        val current = view
        if (shown == CAMERA && current != null && passthrough != null) {
            passthrough.draw(current, head, tan, eyeX, shade, drawQuad)
        } else {
            sky.use()
            Gl.bind(0, texture)
            glUniform1i(sky["uEnv"], 0)
            glUniformMatrix4fv(sky["uHead"], 1, false, head, 0)
            glUniform4fv(sky["uTan"], 1, tan, 0)
            glUniform1f(sky["uFade"], shade)
            glUniform1i(sky["uCamera"], 0)
            glUniform2f(sky["uCamTan"], camTanX, camTanY)
            drawQuad()
        }
        glEnable(GL_BLEND)
        if (shown != CAMERA) return
        val painter = blendPainter
        if (immersionNow > 0.003f && painter != null && panoKind == immersionKind) {
            glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            painter.use()
            Gl.bind(0, pano!!.tex)
            glUniform1i(painter["uEnv"], 0)
            glUniformMatrix4fv(painter["uHead"], 1, false, head, 0)
            glUniform4fv(painter["uTan"], 1, tan, 0)
            glUniform1f(painter["uFade"], shade)
            glUniform1f(painter["uAmount"], immersionNow)
            glUniform3fv(painter["uCenter"], 1, immersionCenter, 0)
            drawQuad()
        }
    }

    companion object {
        const val CAMERA = 3
        private const val PANO_W = 4096
        private const val PANO_H = 2048
        private const val TILE = 512
        private const val COLS = PANO_W / TILE
        private const val ROWS = PANO_H / TILE
    }
}
