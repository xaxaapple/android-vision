package dev.kurucan.vision

import android.opengl.GLES11Ext
import android.opengl.GLES30.*

/** One live camera image and how it sits in the world. */
class CameraView {
    var texture = 0
    /** fx, fy, cx, cy relative to the image (0..1). */
    val lens = FloatArray(4)
    /** Camera-to-world rotation at the moment of capture. */
    val rotation = FloatArray(16)
    /** Lens position relative to the middle between the eyes (meters, camera axes). */
    val offset = FloatArray(3)
    /** The image is upside down relative to the screen. */
    var flip = false
}

/**
 * Draws the live camera as the real world. Every pixel is reprojected for the current head direction
 * (hides camera latency) and for each eye's position (corrects for the lens sitting at the phone's edge).
 */
class Passthrough {
    private val program = Program(Shaders.SCREEN_V, FRAGMENT)
    private val copy = Program(Shaders.SCREEN_V, Shaders.HAND_F)
    /** Small blurred copy for frosted glass and the area the camera can't see. */
    private var low: Target? = null
    private var tick = 0
    val lowTexture get() = low?.tex ?: 0

    fun updateLow(view: CameraView, draw: () -> Unit) {
        if (tick++ % 3 != 0) return
        val target = low ?: Target(256, 192, mipmaps = true).also { low = it }
        target.bind()
        glDisable(GL_BLEND)
        copy.use()
        Gl.bind(0, view.texture, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        glUniform1i(copy["uTex"], 0)
        glUniform1i(copy["uFlip"], if (view.flip) 1 else 0)
        draw()
        Gl.bind(0, target.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glEnable(GL_BLEND)
    }

    /** [hand]: if set, only that hand's shape is drawn (over the windows), 21 points in this eye's view tangents. */
    fun draw(view: CameraView, head: FloatArray, tan: FloatArray, eyeX: Float, fade: Float, quad: () -> Unit, depth: Float = 1.5f, hand: FloatArray? = null) {
        program.use()
        Gl.bind(0, view.texture, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        Gl.bind(1, lowTexture)
        glUniform1i(program["uTex"], 0)
        glUniform1i(program["uLow"], 1)
        glUniformMatrix4fv(program["uHead"], 1, false, head, 0)
        glUniformMatrix4fv(program["uCam"], 1, false, view.rotation, 0)
        glUniform4fv(program["uTan"], 1, tan, 0)
        glUniform4fv(program["uLens"], 1, view.lens, 0)
        glUniform3fv(program["uOffset"], 1, view.offset, 0)
        glUniform1f(program["uEyeX"], eyeX)
        glUniform1f(program["uFade"], fade)
        glUniform1i(program["uFlip"], if (view.flip) 1 else 0)
        glUniform1f(program["uDepth"], depth)
        glUniform1i(program["uMask"], if (hand == null) 0 else 1)
        if (hand != null) {
            glUniform2fv(program["uHand"], 21, hand, 0)
            glUniform1f(program["uThick"], 0.011f / depth.coerceAtLeast(0.15f))
        }
        quad()
    }

    private companion object {
        const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
in vec2 vP; out vec4 o;
uniform samplerExternalOES uTex; uniform sampler2D uLow;
uniform mat4 uHead, uCam; uniform vec4 uTan, uLens; uniform vec3 uOffset; uniform float uEyeX, uFade; uniform int uFlip;
uniform float uDepth, uThick; uniform int uMask; uniform vec2 uHand[21];
float segment(vec2 p, int i, int j){ vec2 a = uHand[i], b = uHand[j]-a; return length(p-a-b*clamp(dot(p-a,b)/max(dot(b,b),1e-6),0.0,1.0)); }
float handMask(vec2 p){
  float d = 1e3;
  for(int f=0; f<5; f++){ int k = 1+f*4; for(int s=0; s<3; s++) d = min(d, segment(p,k+s,k+s+1)); }
  float w = 1e3;
  w = min(w, segment(p,0,1)); w = min(w, segment(p,0,5)); w = min(w, segment(p,0,9)); w = min(w, segment(p,0,13)); w = min(w, segment(p,0,17));
  w = min(w, segment(p,1,5)); w = min(w, segment(p,5,9)); w = min(w, segment(p,9,13)); w = min(w, segment(p,13,17));
  d = min(d, w - uThick*0.9);
  return 1.0 - smoothstep(uThick*0.8, uThick*1.15, d);
}
void main(){
  vec2 t = mix(uTan.xy, uTan.zw, vP*0.5+0.5);
  vec3 world = mat3(uHead)*(vec3(t,-1.0)*uDepth + vec3(uEyeX,0.0,0.0));
  vec3 c = transpose(mat3(uCam))*world - uOffset;
  float z = max(-c.z, 0.05);
  vec2 uv = vec2(uLens.z + uLens.x*c.x/z, uLens.w - uLens.y*c.y/z);
  vec2 e = smoothstep(vec2(0.0), vec2(0.03), uv)*smoothstep(vec2(0.0), vec2(0.03), 1.0-uv);
  float inside = -c.z > 0.0 ? e.x*e.y : 0.0;
  vec2 s = uFlip==1 ? 1.0-uv : uv;
  vec3 outside = textureLod(uLow, clamp(uv, 0.02, 0.98), 4.0).rgb*0.45;
  float alpha = uMask==1 ? handMask(t)*inside : 1.0;
  if (alpha < 0.01) discard;
  o = vec4(mix(outside, texture(uTex, s).rgb, inside)*uFade, alpha);
}"""
    }
}
