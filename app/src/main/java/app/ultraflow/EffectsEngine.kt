package app.ultraflow

import android.graphics.Color
import android.opengl.GLES20
import android.util.Log

/**
 * Executes [EffectDef] shader passes on framebuffers. Used unchanged for the live preview and for export,
 * which is what keeps both outputs identical.
 */
class EffectsEngine(private val pool: FboPool) {
    private val programs = HashMap<String, GlProgram?>()

    companion object {
        internal const val VS = """
attribute vec2 aPos;
varying vec2 vUv;
void main() { gl_Position = vec4(aPos * 2.0, 0.0, 1.0); vUv = aPos + 0.5; }"""

        internal const val HEADER = """
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
varying vec2 vUv;
uniform sampler2D uTex;
uniform sampler2D uOrig;
uniform vec2 uRes;
uniform float uPx;
uniform float uTime;
uniform vec2 uDir;
vec4 samp(vec2 p) {
  vec2 q = step(vec2(0.0), p) * step(p, vec2(1.0));
  return texture2D(uTex, p) * (q.x * q.y);
}
vec4 orig(vec2 p) {
  vec2 q = step(vec2(0.0), p) * step(p, vec2(1.0));
  return texture2D(uOrig, p) * (q.x * q.y);
}
vec3 unp(vec4 c) { return c.a > 0.001 ? c.rgb / c.a : vec3(0.0); }
float hash(vec2 p) {
  vec3 p3 = fract(vec3(p.xyx) * 0.1031);
  p3 += dot(p3, p3.yzx + 33.33);
  return fract((p3.x + p3.y) * p3.z);
}
float noise(vec2 p) {
  vec2 i = floor(p); vec2 f = fract(p);
  f = f * f * (3.0 - 2.0 * f);
  return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}
"""

        /** Complete fragment shader source for one pass of an effect (also used by the unit tests). */
        fun fragmentSource(def: EffectDef, passIndex: Int): String {
            val sb = StringBuilder(HEADER)
            for (p in def.params) sb.append(if (p.kind == ParamKind.COLOR) "uniform vec3 u_${p.key};\n" else "uniform float u_${p.key};\n")
            sb.append(def.passes[passIndex].body).append("\nvoid main() { gl_FragColor = fx(vUv); }\n")
            return sb.toString()
        }
    }

    private fun values(inst: EffectInstance, def: EffectDef, relUs: Long) = EffectParamValues { key ->
        inst.params[key]?.at(relUs) ?: def.param(key)?.def ?: 0f
    }

    /** Shader-based effects that will actually run for this layer. */
    fun activeShaderEffects(effects: List<EffectInstance>): List<EffectInstance> =
        effects.filter { it.enabled && EffectsLibrary.byId(it.effectId)?.let { d -> d.special == null && d.passes.isNotEmpty() } == true }

    /** The enabled motion-trails effect, if any. */
    fun trails(effects: List<EffectInstance>): EffectInstance? =
        effects.firstOrNull { it.enabled && EffectsLibrary.byId(it.effectId)?.special == EffectsLibrary.SPECIAL_TRAILS }

    /** Room (layer units) needed around the layer for the enabled effects. */
    fun requiredPadding(effects: List<EffectInstance>, relUs: Long): Float {
        var pad = 0f
        for (inst in activeShaderEffects(effects)) {
            val def = EffectsLibrary.byId(inst.effectId) ?: continue
            pad = maxOf(pad, def.padding(values(inst, def, relUs)))
        }
        return pad
    }

    private fun programFor(def: EffectDef, passIndex: Int): GlProgram? {
        val key = "${def.id}:$passIndex"
        if (programs.containsKey(key)) return programs[key]
        val prog = try { GlProgram(VS, fragmentSource(def, passIndex)) } catch (e: RuntimeException) {
            Log.e(Gl.TAG, "Effect ${def.id} pass $passIndex disabled: ${e.message}")
            null
        }
        programs[key] = prog
        return prog
    }

    /**
     * Runs every enabled effect in order. [input] is never released; the returned framebuffer is either
     * [input] (nothing ran) or a pooled framebuffer the caller must release.
     * [pxPerUnit] is the number of framebuffer pixels per layer unit, so parameters expressed in pixels
     * keep the same look at any output resolution.
     */
    fun apply(input: Fbo, effects: List<EffectInstance>, relUs: Long, pxPerUnit: Float): Fbo {
        var cur = input
        for (inst in activeShaderEffects(effects)) {
            val def = EffectsLibrary.byId(inst.effectId) ?: continue
            val effectInput = cur
            var src = effectInput
            var failed = false
            for (pi in def.passes.indices) {
                val prog = programFor(def, pi)
                if (prog == null) { failed = true; break }
                val dst = pool.acquire(cur.w, cur.h)
                runPass(def, pi, prog, src, effectInput, dst, inst, relUs, pxPerUnit)
                if (src !== effectInput) pool.release(src)
                src = dst
            }
            if (failed) { if (src !== effectInput) pool.release(src); continue }
            if (effectInput !== input) pool.release(effectInput)
            cur = src
        }
        return cur
    }

    private fun runPass(def: EffectDef, passIndex: Int, prog: GlProgram, src: Fbo, effectInput: Fbo, dst: Fbo,
                        inst: EffectInstance, relUs: Long, pxPerUnit: Float) {
        val pass = def.passes[passIndex]
        dst.bind()
        GLES20.glDisable(GLES20.GL_BLEND)
        prog.use()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, src.tex)
        GLES20.glUniform1i(prog.loc("uTex"), 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, effectInput.tex)
        GLES20.glUniform1i(prog.loc("uOrig"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform2f(prog.loc("uRes"), dst.w.toFloat(), dst.h.toFloat())
        GLES20.glUniform1f(prog.loc("uPx"), pxPerUnit)
        GLES20.glUniform1f(prog.loc("uTime"), relUs / 1_000_000f)
        GLES20.glUniform2f(prog.loc("uDir"), pass.dx, pass.dy)
        for (p in def.params) {
            val v = inst.params[p.key]?.at(relUs) ?: p.def
            if (p.kind == ParamKind.COLOR) {
                val c = floatToRgb(v)
                GLES20.glUniform3f(prog.loc("u_${p.key}"), Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f)
            } else {
                GLES20.glUniform1f(prog.loc("u_${p.key}"), v)
            }
        }
        Quad.draw()
    }

    fun release() {
        for (p in programs.values) p?.destroy()
        programs.clear()
    }
}
