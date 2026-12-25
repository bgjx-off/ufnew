package app.ultraflow

import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Structured project data model. Everything the editor, renderer and exporter need lives here. */

enum class LayerType { VIDEO, IMAGE, TEXT, AUDIO, EFFECT, SHAPE }
enum class BlendMode(val label: String) { NORMAL("Normal"), ADD("Add"), MULTIPLY("Multiply"), SCREEN("Screen") }
enum class EaseType { LINEAR, HOLD, EASE_IN, EASE_OUT, EASE_IN_OUT, BEZIER }
enum class ShapeKind { RECT, ROUNDED, ELLIPSE }
enum class MediaKind { VIDEO, IMAGE, AUDIO }

fun newId(): String = UUID.randomUUID().toString().replace("-", "").substring(0, 12)

const val US = 1_000_000L

/** Interpolation curve applied on the segment that starts at the key owning it. */
class Easing(
    val type: EaseType = EaseType.LINEAR,
    val x1: Float = 0f, val y1: Float = 0f, val x2: Float = 1f, val y2: Float = 1f,
) {
    fun apply(u: Float): Float {
        val t = u.coerceIn(0f, 1f)
        return when (type) {
            EaseType.LINEAR -> t
            EaseType.HOLD -> if (t >= 1f) 1f else 0f
            EaseType.EASE_IN -> bezier(0.42f, 0f, 1f, 1f, t)
            EaseType.EASE_OUT -> bezier(0f, 0f, 0.58f, 1f, t)
            EaseType.EASE_IN_OUT -> bezier(0.42f, 0f, 0.58f, 1f, t)
            EaseType.BEZIER -> bezier(x1, y1, x2, y2, t)
        }
    }

    companion object {
        val LINEAR = Easing()

        /** Cubic bezier easing y(x) with control points (x1,y1),(x2,y2); end points fixed at (0,0),(1,1). */
        fun bezier(x1: Float, y1: Float, x2: Float, y2: Float, x: Float): Float {
            if (x <= 0f) return 0f
            if (x >= 1f) return 1f
            fun cx(s: Float): Float { val i = 1f - s; return 3f * i * i * s * x1 + 3f * i * s * s * x2 + s * s * s }
            fun cy(s: Float): Float { val i = 1f - s; return 3f * i * i * s * y1 + 3f * i * s * s * y2 + s * s * s }
            var lo = 0f
            var hi = 1f
            var s = x
            for (i in 0 until 24) {
                val v = cx(s)
                if (abs(v - x) < 1e-5f) break
                if (v < x) lo = s else hi = s
                s = (lo + hi) * 0.5f
            }
            return cy(s)
        }
    }
}

class Key(var timeUs: Long, var value: Float, var easing: Easing = Easing.LINEAR)

/** A float property with an optional keyframe track. Key times are relative to the owner's start. */
class AnimatedFloat(var base: Float) {
    val keys = ArrayList<Key>()
    val animated: Boolean get() = keys.isNotEmpty()

    fun at(relUs: Long): Float {
        if (keys.isEmpty()) return base
        val first = keys[0]
        if (relUs <= first.timeUs) return first.value
        val last = keys[keys.size - 1]
        if (relUs >= last.timeUs) return last.value
        var i = 0
        while (i < keys.size - 1 && keys[i + 1].timeUs <= relUs) i++
        val a = keys[i]
        val b = keys[i + 1]
        val span = (b.timeUs - a.timeUs).toFloat()
        val u = if (span <= 0f) 1f else (relUs - a.timeUs) / span
        return a.value + (b.value - a.value) * a.easing.apply(u)
    }

    fun keyIndexNear(relUs: Long, tolUs: Long): Int {
        var best = -1
        var bestD = Long.MAX_VALUE
        for (i in keys.indices) {
            val d = abs(keys[i].timeUs - relUs)
            if (d <= tolUs && d < bestD) { best = i; bestD = d }
        }
        return best
    }

    /** Writes [v]. A static property changes its base value; an animated one gets/updates a key at [relUs]. */
    fun setAt(relUs: Long, v: Float, tolUs: Long) {
        if (keys.isEmpty()) { base = v; return }
        val i = keyIndexNear(relUs, tolUs)
        if (i >= 0) keys[i].value = v else insertKey(Key(relUs, v))
    }

    private fun insertKey(k: Key) {
        var idx = keys.size
        for (i in keys.indices) if (keys[i].timeUs > k.timeUs) { idx = i; break }
        keys.add(idx, k)
    }

    /** Adds or removes a key at [relUs]. Returns true when a key now exists there. */
    fun toggleKey(relUs: Long, tolUs: Long): Boolean {
        val i = keyIndexNear(relUs, tolUs)
        if (i >= 0) {
            val removed = keys.removeAt(i)
            if (keys.isEmpty()) base = removed.value
            return false
        }
        val v = at(relUs)
        if (keys.isEmpty()) base = v
        insertKey(Key(relUs, v))
        return true
    }

    fun hasKeyAt(relUs: Long, tolUs: Long) = keyIndexNear(relUs, tolUs) >= 0

    fun shiftKeys(deltaUs: Long) { for (k in keys) k.timeUs += deltaUs }

    fun copy(): AnimatedFloat {
        val c = AnimatedFloat(base)
        for (k in keys) c.keys.add(Key(k.timeUs, k.value, k.easing))
        return c
    }

    /** Keeps only keys inside [fromUs, toUs] (relative), baking the boundary values so the curve is unchanged. */
    fun cropTo(fromUs: Long, toUs: Long) {
        if (keys.isEmpty()) return
        val vFrom = at(fromUs)
        val vTo = at(toUs)
        val inside = keys.filter { it.timeUs > fromUs && it.timeUs < toUs }.map { Key(it.timeUs - fromUs, it.value, it.easing) }
        val startEase = keys.lastOrNull { it.timeUs <= fromUs }?.easing ?: Easing.LINEAR
        keys.clear()
        keys.add(Key(0, vFrom, startEase))
        keys.addAll(inside)
        keys.add(Key(toUs - fromUs, vTo))
    }
}

data class TextSpec(
    val text: String = "Text",
    val fontKey: String = "sans",
    val sizePx: Float = 96f,
    val color: Int = 0xFFFFFFFF.toInt(),
    val align: Int = 1,          // 0 left, 1 center, 2 right
    val bold: Boolean = false,
    val italic: Boolean = false,
    val wrapWidth: Float = 0f,   // project units; 0 = 90% of canvas width
    val letterSpacing: Float = 0f,
)

data class ShapeSpec(
    val kind: ShapeKind = ShapeKind.RECT,
    val w: Float = 400f,
    val h: Float = 400f,
    val color: Int = 0xFF00FF00.toInt(),
    val corner: Float = 40f,
)

class EffectInstance(
    val id: String = newId(),
    val effectId: String,
    var enabled: Boolean = true,
    val params: LinkedHashMap<String, AnimatedFloat> = LinkedHashMap(),
) {
    fun copy(newIdentity: Boolean = false): EffectInstance {
        val p = LinkedHashMap<String, AnimatedFloat>()
        for ((k, v) in params) p[k] = v.copy()
        return EffectInstance(if (newIdentity) newId() else id, effectId, enabled, p)
    }
}

class MediaRef(
    val id: String = newId(),
    var kind: MediaKind,
    var name: String,
    var path: String = "",
    var originalUri: String = "",
    var width: Int = 0,          // display size (after rotation metadata)
    var height: Int = 0,
    var rotation: Int = 0,
    var durationUs: Long = 0,
    var hasAudio: Boolean = false,
    var missing: Boolean = false,
    var fps: Float = 0f,
) {
    fun copy() = MediaRef(id, kind, name, path, originalUri, width, height, rotation, durationUs, hasAudio, missing, fps)
}

object Props {
    val ALL = listOf("posX", "posY", "scaleX", "scaleY", "rotation", "opacity", "anchorX", "anchorY", "cropL", "cropT", "cropR", "cropB", "volume")
}

class Layer(val id: String = newId(), var type: LayerType) {
    var name: String = ""
    var startUs: Long = 0
    var durationUs: Long = 3 * US
    var sourceInUs: Long = 0
    var speed: Float = 1f
    var mediaId: String? = null
    var visible: Boolean = true
    var blend: BlendMode = BlendMode.NORMAL
    var text: TextSpec? = null
    var shape: ShapeSpec? = null
    var boxW: Float = 0f
    var boxH: Float = 0f
    var flipH: Boolean = false
    var flipV: Boolean = false

    val posX = AnimatedFloat(0f)
    val posY = AnimatedFloat(0f)
    val scaleX = AnimatedFloat(1f)
    val scaleY = AnimatedFloat(1f)
    val rotation = AnimatedFloat(0f)
    val opacity = AnimatedFloat(1f)
    val anchorX = AnimatedFloat(0.5f)
    val anchorY = AnimatedFloat(0.5f)
    val cropL = AnimatedFloat(0f)
    val cropT = AnimatedFloat(0f)
    val cropR = AnimatedFloat(0f)
    val cropB = AnimatedFloat(0f)
    val volume = AnimatedFloat(1f)
    val effects = ArrayList<EffectInstance>()

    val endUs: Long get() = startUs + durationUs
    val isVisual: Boolean get() = type != LayerType.AUDIO && type != LayerType.EFFECT
    val hasAudioTrack: Boolean get() = type == LayerType.AUDIO || type == LayerType.VIDEO

    fun activeAt(t: Long) = visible && t >= startUs && t < endUs

    fun prop(key: String): AnimatedFloat = when (key) {
        "posX" -> posX; "posY" -> posY; "scaleX" -> scaleX; "scaleY" -> scaleY
        "rotation" -> rotation; "opacity" -> opacity; "anchorX" -> anchorX; "anchorY" -> anchorY
        "cropL" -> cropL; "cropT" -> cropT; "cropR" -> cropR; "cropB" -> cropB
        "volume" -> volume
        else -> throw IllegalArgumentException("Unknown property $key")
    }

    fun allTracks(): List<AnimatedFloat> {
        val l = ArrayList<AnimatedFloat>()
        for (k in Props.ALL) l.add(prop(k))
        for (e in effects) l.addAll(e.params.values)
        return l
    }

    fun displayName(): String = name.ifBlank {
        when (type) {
            LayerType.TEXT -> text?.text?.lineSequence()?.firstOrNull().orEmpty().ifBlank { "Text" }
            LayerType.EFFECT -> "Effect layer"
            LayerType.SHAPE -> "Shape"
            LayerType.AUDIO -> "Audio"
            LayerType.VIDEO -> "Video"
            LayerType.IMAGE -> "Image"
        }
    }

    fun deepCopy(newIdentity: Boolean = false): Layer {
        val c = Layer(if (newIdentity) newId() else id, type)
        c.name = name; c.startUs = startUs; c.durationUs = durationUs; c.sourceInUs = sourceInUs; c.speed = speed
        c.mediaId = mediaId; c.visible = visible; c.blend = blend; c.text = text; c.shape = shape
        c.boxW = boxW; c.boxH = boxH; c.flipH = flipH; c.flipV = flipV
        for (k in Props.ALL) { val s = prop(k); val d = c.prop(k); d.base = s.base; d.keys.addAll(s.keys.map { Key(it.timeUs, it.value, it.easing) }) }
        for (e in effects) c.effects.add(e.copy(newIdentity))
        return c
    }

    /** Source-media time for a timeline time. */
    fun sourceTimeUs(t: Long): Long = sourceInUs + ((t - startUs) * speed).toLong()
}

class Project(
    val id: String = newId(),
    var name: String = "Untitled",
    var createdAt: Long = System.currentTimeMillis(),
    var modifiedAt: Long = System.currentTimeMillis(),
    var width: Int = 1080,
    var height: Int = 1920,
    var fps: Int = 30,
    var bgColor: Int = 0xFF000000.toInt(),
) {
    val media = ArrayList<MediaRef>()
    val layers = ArrayList<Layer>()          // index 0 = bottom of the stack

    /** Derived from the content so the timeline never carries unused trailing space. */
    val durationUs: Long get() { var m = 0L; for (l in layers) m = max(m, l.endUs); return m }

    fun mediaOf(layer: Layer): MediaRef? = layer.mediaId?.let { id -> media.firstOrNull { it.id == id } }
    fun layerById(id: String?): Layer? = if (id == null) null else layers.firstOrNull { it.id == id }

    fun deepCopy(): Project {
        val p = Project(id, name, createdAt, modifiedAt, width, height, fps, bgColor)
        for (m in media) p.media.add(m.copy())
        for (l in layers) p.layers.add(l.deepCopy())
        return p
    }
}

class ProjectMeta(
    val id: String, val name: String, val createdAt: Long, val modifiedAt: Long,
    val width: Int, val height: Int, val fps: Int, val durationUs: Long,
)

fun clampF(v: Float, lo: Float, hi: Float) = max(lo, min(hi, v))
