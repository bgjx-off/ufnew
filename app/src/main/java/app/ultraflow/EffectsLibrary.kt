package app.ultraflow

import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Effect catalogue, loaded from the XML files in assets/effects. Every effect is data: id, name, category, parameters (with ranges and defaults)
 * and the GLSL passes that implement it. [EffectsEngine] executes these definitions, and it is the
 * only implementation used by both the live preview and the exporter.
 */

enum class ParamKind { SLIDER, COLOR, TOGGLE }

class EffectParam(
    val key: String,
    val label: String,
    val min: Float,
    val max: Float,
    val def: Float,
    val kind: ParamKind = ParamKind.SLIDER,
    val unit: String = "",
) {
    /** Only slider parameters can carry keyframes. */
    val animatable: Boolean get() = kind == ParamKind.SLIDER
}

/**
 * One fragment-shader pass. [body] must define `vec4 fx(vec2 uv)`.
 * Available helpers: samp(), orig(), unp(), hash(), noise(), uTex, uRes, uPx, uTime, uDir and one `u_<key>` uniform per parameter.
 */
class EffectPass(val body: String, val dx: Float = 0f, val dy: Float = 0f, val needsOriginal: Boolean = false)

class EffectDef(
    val id: String,
    val name: String,
    val category: String,
    val params: List<EffectParam>,
    val passes: List<EffectPass>,
    /** Effects that need renderer support rather than shader passes (e.g. motion trails). */
    val special: String? = null,
    /** Extra room (in layer units) the effect needs around the layer so it is not clipped. */
    val padding: (EffectParamValues) -> Float = { 0f },
    val thumbnail: String? = null,
) {
    fun param(key: String): EffectParam? = params.firstOrNull { it.key == key }

    fun newInstance(): EffectInstance {
        val m = LinkedHashMap<String, AnimatedFloat>()
        for (p in params) m[p.key] = AnimatedFloat(p.def)
        return EffectInstance(effectId = id, params = m)
    }
}

fun interface EffectParamValues { operator fun get(key: String): Float }

fun rgbToFloat(rgb: Int): Float = (rgb and 0xFFFFFF).toFloat()
fun floatToRgb(f: Float): Int = f.toInt() and 0xFFFFFF

object EffectsLibrary {
    const val SPECIAL_TRAILS = "trails"

    var all: List<EffectDef> = emptyList()
        private set
    private var index: Map<String, EffectDef> = emptyMap()
    val categories: List<String> get() = all.map { it.category }.distinct()

    fun byId(id: String): EffectDef? = index[id]
    fun inCategory(c: String): List<EffectDef> = all.filter { it.category == c }

    /** Replaces the catalogue. A broken file is reported and skipped, so it cannot crash the app. */
    fun load(files: Map<String, String>, onError: (String, Exception) -> Unit = { _, e -> throw e }) {
        val parsed = files.mapNotNull { (file, xml) ->
            try { parse(xml) } catch (e: Exception) { onError(file, e); null }
        }
        all = parsed.sortedBy { it.first }.map { it.second }
        index = all.associateBy { it.id }
    }

    private fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.req(name: String): String {
        require(hasAttribute(name)) { "<$tagName> is missing '$name'" }
        return getAttribute(name)
    }

    private fun parse(xml: String): Pair<Int, EffectDef> {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(xml.byteInputStream()).documentElement
        val params = root.children("param").map { p ->
            val key = p.req("key")
            val label = p.req("label")
            val def = p.req("default")
            when (p.getAttribute("type")) {
                "color" -> EffectParam(key, label, 0f, 16777215f, rgbToFloat(def.removePrefix("#").toInt(16)), ParamKind.COLOR)
                "toggle" -> EffectParam(key, label, 0f, 1f, if (def == "true") 1f else 0f, ParamKind.TOGGLE)
                else -> EffectParam(key, label, p.req("min").toFloat(), p.req("max").toFloat(), def.toFloat(), ParamKind.SLIDER, p.getAttribute("unit"))
            }
        }
        val passes = root.children("pass").map {
            EffectPass(it.textContent, it.getAttribute("dx").toFloatOrNull() ?: 0f,
                it.getAttribute("dy").toFloatOrNull() ?: 0f, it.getAttribute("needsOriginal") == "true")
        }
        val pads = root.children("padding").map { it.req("param") to it.req("scale").toFloat() }
        val def = EffectDef(root.req("id"), root.req("name"), root.req("category"), params, passes,
            special = root.getAttribute("special").ifEmpty { null },
            padding = { v -> pads.fold(0f) { m, (k, scale) -> maxOf(m, kotlin.math.abs(v[k]) * scale) } },
            thumbnail = root.getAttribute("thumbnail").ifEmpty { null })
        return (root.getAttribute("order").toIntOrNull() ?: 1000) to def
    }
}
