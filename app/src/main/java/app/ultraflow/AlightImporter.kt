package app.ultraflow

import android.content.Context
import android.net.Uri
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.max
import kotlin.math.min

/** Minimal XML tree so the converter stays independent of the DOM API. */
class XNode(val name: String, val attrs: Map<String, String>, val children: List<XNode>, val text: String) {
    fun attr(k: String): String? = attrs[k]
    fun child(n: String): XNode? = children.firstOrNull { it.name == n }
    fun all(n: String): List<XNode> = children.filter { it.name == n }

    companion object {
        fun parse(text: String): XNode {
            val f = DocumentBuilderFactory.newInstance()
            try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (e: Exception) { }
            try { f.isExpandEntityReferences = false } catch (e: Exception) { }
            val doc = f.newDocumentBuilder().parse(InputSource(StringReader(text.removePrefix("\uFEFF"))))
            return from(doc.documentElement)
        }

        private fun from(e: Element): XNode {
            val attrs = LinkedHashMap<String, String>()
            val nm = e.attributes
            for (i in 0 until nm.length) attrs[nm.item(i).nodeName] = nm.item(i).nodeValue
            val kids = ArrayList<XNode>()
            val sb = StringBuilder()
            var c: Node? = e.firstChild
            while (c != null) {
                if (c is Element) kids.add(from(c)) else if (c.nodeType == Node.TEXT_NODE || c.nodeType == Node.CDATA_SECTION_NODE) sb.append(c.nodeValue)
                c = c.nextSibling
            }
            return XNode(e.nodeName, attrs, kids, sb.toString())
        }
    }
}

class ImportReport {
    val warnings = ArrayList<String>()
    val missingMedia = ArrayList<String>()
    val unsupportedEffects = LinkedHashMap<String, Int>()
    val unsupportedLayers = LinkedHashMap<String, Int>()
    val approximatedEffects = LinkedHashMap<String, Int>()
    var layers = 0
    var effects = 0
    var media = 0
    var keyframes = 0

    fun summary(): String {
        val sb = StringBuilder()
        sb.append("Imported $layers layer(s), $effects effect(s), $media media file(s), $keyframes keyframe(s).")
        if (missingMedia.isNotEmpty()) sb.append("\n\nMissing media (layers kept, use Relink):\n").append(missingMedia.joinToString("\n") { "• $it" })
        if (unsupportedLayers.isNotEmpty()) sb.append("\n\nSkipped layer types:\n").append(unsupportedLayers.entries.joinToString("\n") { "• ${it.key} × ${it.value}" })
        if (unsupportedEffects.isNotEmpty()) sb.append("\n\nUnsupported effects (skipped):\n").append(unsupportedEffects.entries.joinToString("\n") { "• ${it.key} × ${it.value}" })
        if (approximatedEffects.isNotEmpty()) sb.append("\n\nConverted to the closest Ultraflow effect:\n").append(approximatedEffects.entries.joinToString("\n") { "• ${it.key} × ${it.value}" })
        if (warnings.isNotEmpty()) sb.append("\n\nNotes:\n").append(warnings.distinct().joinToString("\n") { "• $it" })
        return sb.toString()
    }
}

class ImportResult(val project: Project, val report: ImportReport)

class ImportException(message: String) : IOException(message)

/** Converts an Alight Motion scene (XML) into an Ultraflow [Project]. Media access is delegated to [resolveMedia]. */
class SceneConverter(private val resolveMedia: (decl: XNode) -> MediaRef?) {
    val report = ImportReport()
    private lateinit var project: Project
    private val mediaByUri = HashMap<String, MediaRef?>()
    private var easingApprox = 0

    fun convert(root: XNode, projectId: String? = null): Project {
        if (root.name != "scene") throw ImportException("This file is not an Alight Motion scene")
        val w = root.attr("width")?.toIntOrNull() ?: 0
        val h = root.attr("height")?.toIntOrNull() ?: 0
        if (w <= 0 || h <= 0 || w > 16384 || h > 16384) throw ImportException("The scene has no valid size")
        val fps = root.attr("fps")?.toFloatOrNull()?.toInt()?.coerceIn(1, 240) ?: 30
        project = if (projectId != null) Project(id = projectId, width = w, height = h, fps = fps) else Project(width = w, height = h, fps = fps)
        project.name = root.attr("title")?.takeIf { it.isNotBlank() } ?: "Imported project"
        project.bgColor = parseColor(root.attr("bgcolor")) ?: 0xFF000000.toInt()

        for (decl in root.all("media")) {
            val uri = decl.attr("uri") ?: continue
            val ref = resolveMedia(decl)
            mediaByUri[uri] = ref
            if (ref != null) {
                project.media.add(ref)
                report.media++
                if (ref.missing) report.missingMedia.add(ref.name)
            }
        }
        val tags = setOf("shape", "text", "audio", "drawing", "embedScene", "camera", "nullobj", "model", "image", "video", "group")
        for (n in root.children) if (n.name in tags) convertLayer(n)
        if (project.layers.isEmpty()) report.warnings.add("No supported layers were found in this project")
        if (easingApprox > 0) report.warnings.add("$easingApprox keyframe curve(s) (bounce/elastic/etc.) were approximated with ease in-out")
        return project
    }

    // ------------------------------------------------------------------ helpers

    private fun floats(s: String?): FloatArray? {
        if (s == null) return null
        val parts = s.split(',')
        val out = FloatArray(parts.size)
        for (i in parts.indices) out[i] = parts[i].trim().toFloatOrNull() ?: return null
        return out
    }

    private fun parseColor(s: String?): Int? {
        if (s == null || !s.startsWith("#")) return null
        val v = s.substring(1).toLongOrNull(16) ?: return null
        return if (s.length == 9) v.toInt() else if (s.length == 7) (0xFF000000L or v).toInt() else null
    }

    private fun parseEasing(e: String?): Easing {
        if (e.isNullOrBlank()) return Easing.LINEAR
        val parts = e.trim().split(Regex("\\s+"))
        return when (parts[0]) {
            "linear" -> Easing.LINEAR
            "step", "hold" -> Easing(EaseType.HOLD)
            "cubicBezier" -> if (parts.size >= 5) {
                val v = parts.drop(1).map { it.toFloatOrNull() ?: return Easing.LINEAR }
                Easing(EaseType.BEZIER, v[0], v[1], v[2], v[3])
            } else Easing.LINEAR
            else -> { easingApprox++; Easing(EaseType.EASE_IN_OUT) }
        }
    }

    /** Reads a (possibly keyframed) property node into one AnimatedFloat per vector component. */
    private fun readTrack(node: XNode?, comps: Int, durUs: Long): Array<AnimatedFloat>? {
        if (node == null) return null
        val out = Array(comps) { AnimatedFloat(0f) }
        val kfs = node.all("kf")
        if (kfs.isEmpty()) {
            val v = floats(node.attr("value")) ?: return null
            for (i in 0 until comps) out[i].base = if (i < v.size) v[i] else 0f
            return out
        }
        val parsed = kfs.mapNotNull { k ->
            val t = k.attr("t")?.toFloatOrNull() ?: return@mapNotNull null
            val v = floats(k.attr("v")) ?: return@mapNotNull null
            Triple(t, v, parseEasing(k.attr("e")))
        }.sortedBy { it.first }
        if (parsed.isEmpty()) return null
        for (i in parsed.indices) {
            val (t, v, _) = parsed[i]
            // easing on a keyframe describes the approach to it, ours describes the segment leaving a key
            val ease = if (i + 1 < parsed.size) parsed[i + 1].third else Easing.LINEAR
            for (c in 0 until comps) out[c].keys.add(Key((t.coerceIn(0f, 1f) * durUs).toLong(), if (c < v.size) v[c] else 0f, ease))
            report.keyframes++
        }
        for (c in 0 until comps) out[c].base = out[c].keys[0].value
        return out
    }

    private fun apply(dst: AnimatedFloat, src: AnimatedFloat, scale: Float = 1f, offset: Float = 0f) {
        dst.base = src.base * scale + offset
        dst.keys.clear()
        for (k in src.keys) dst.keys.add(Key(k.timeUs, k.value * scale + offset, k.easing))
    }

    private fun mediaFor(uri: String?): MediaRef? = if (uri == null) null else mediaByUri[uri]

    // ------------------------------------------------------------------ layers

    private fun convertLayer(n: XNode) {
        val kind = n.name
        if (kind in setOf("drawing", "embedScene", "camera", "nullobj", "model", "group")) {
            report.unsupportedLayers[kind] = (report.unsupportedLayers[kind] ?: 0) + 1
            return
        }
        val startMs = n.attr("startTime")?.toLongOrNull() ?: 0L
        val endMs = n.attr("endTime")?.toLongOrNull() ?: (startMs + 3000)
        val durUs = max(100_000L, (endMs - startMs) * 1000L)
        val fillVideo = n.attr("fillVideo")
        val fillImage = n.attr("fillImage")
        val layer: Layer
        val W = project.width.toFloat()
        val H = project.height.toFloat()
        when (kind) {
            "audio" -> {
                val m = mediaFor(n.attr("src")) ?: run { report.warnings.add("Audio layer without media was skipped"); return }
                layer = Layer(type = LayerType.AUDIO)
                layer.mediaId = m.id
            }
            "text" -> {
                layer = Layer(type = LayerType.TEXT)
                val fontAttr = n.attr("font") ?: ""
                val fname = Regex("name=([^&]+)").find(fontAttr)?.groupValues?.get(1)?.replace('+', ' ') ?: fontAttr
                val weight = Regex("weight=(\\d+)").find(fontAttr)?.groupValues?.get(1)?.toIntOrNull() ?: 400
                val italic = fontAttr.contains("italic=1")
                val align = when (n.attr("align")) { "left" -> 0; "right" -> 2; else -> 1 }
                val size = n.attr("size")?.toFloatOrNull() ?: 48f
                val color = parseColor(n.child("fillColor")?.attr("value")) ?: parseColor(n.child("gradient")?.attr("startColor")) ?: 0xFFFFFFFF.toInt()
                if (n.attr("fillType") == "gradient" || n.attr("fillType") == "media") report.warnings.add("Text gradient/picture fills are shown as a solid colour")
                layer.text = TextSpec(n.child("content")?.text ?: "", FontCache.keyForName(fname), size, color, align, weight >= 600, italic,
                    n.attr("wrapWidth")?.toFloatOrNull() ?: 0f)
                report.warnings.add("Text sizes and fonts are approximate (bundled fonts are used)")
            }
            else -> {
                if (fillVideo != null || fillImage != null) {
                    val uri = fillVideo ?: fillImage
                    val m = mediaFor(uri)
                    layer = Layer(type = if (fillVideo != null) LayerType.VIDEO else LayerType.IMAGE)
                    if (m == null) { report.missingMedia.add(uri ?: "?"); report.warnings.add("A layer references media that is not declared in the project") }
                    layer.mediaId = m?.id
                    val size = floats(readProp(n, "size")?.attr("value") ?: readProp(n, "size")?.child("kf")?.attr("v"))
                    if (size != null && size.size >= 2 && size[0] > 0 && size[1] > 0) {
                        place(layer, m, size[0], size[1], n.attr("mediaFillMode") ?: "fill")
                    }
                } else {
                    layer = Layer(type = LayerType.SHAPE)
                    val sz = floats(readProp(n, "size")?.attr("value") ?: readProp(n, "size")?.child("kf")?.attr("v")) ?: floatArrayOf(min(W, H) * 0.4f, min(W, H) * 0.4f)
                    val shapeId = n.attr("s") ?: ".rect"
                    val k = when {
                        shapeId.contains("circle") || shapeId.contains("oval") || shapeId.contains("ellipse") -> ShapeKind.ELLIPSE
                        shapeId.contains("round") -> ShapeKind.ROUNDED
                        else -> ShapeKind.RECT
                    }
                    if (!(shapeId == ".rect" || shapeId == ".circle")) report.warnings.add("Shape \"$shapeId\" was approximated")
                    val color = parseColor(n.child("fillColor")?.attr("value")) ?: parseColor(n.child("gradient")?.attr("startColor")) ?: 0xFFFFFFFF.toInt()
                    if (n.attr("fillType") == "gradient") report.warnings.add("Gradient fills are shown as a solid colour")
                    if (n.attr("fillType") == "none") layer.visible = true
                    layer.shape = ShapeSpec(k, max(2f, sz[0]), max(2f, sz.getOrElse(1) { sz[0] }), color, min(sz[0], sz.getOrElse(1) { sz[0] }) * 0.15f)
                }
            }
        }
        layer.name = n.attr("label") ?: ""
        layer.startUs = startMs * 1000L
        layer.durationUs = durUs
        layer.visible = n.attr("hidden") != "true"
        layer.blend = when (n.attr("blending")) { "add" -> BlendMode.ADD; "multiply" -> BlendMode.MULTIPLY; "screen" -> BlendMode.SCREEN; else -> BlendMode.NORMAL }
        if (n.attr("blending") != null && layer.blend == BlendMode.NORMAL && n.attr("blending") != "normal") report.warnings.add("Blend mode \"${n.attr("blending")}\" is shown as Normal")
        if (layer.type == LayerType.VIDEO || layer.type == LayerType.AUDIO) {
            layer.sourceInUs = (n.attr("inTime")?.toLongOrNull() ?: 0L) * 1000L
            layer.speed = n.attr("speed")?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f
        }
        if (n.attr("parent") != null && n.attr("parent") != "0") report.warnings.add("Layer parenting is not supported; parented layers lose inherited motion")
        if (n.attr("clippingMask") == "true") report.warnings.add("Clipping masks are not supported")

        // transform
        val tr = n.child("transform")
        val cx = W / 2f
        val cy = H / 2f
        readTrack(tr?.child("location"), 3, durUs)?.let { apply(layer.posX, it[0], 1f, -cx); apply(layer.posY, it[1], 1f, -cy) }
        readTrack(tr?.child("scale"), 2, durUs)?.let { apply(layer.scaleX, it[0]); apply(layer.scaleY, it[1]) }
        readTrack(tr?.child("rotation"), 1, durUs)?.let { apply(layer.rotation, it[0], -1f) }
        readTrack(tr?.child("opacity"), 1, durUs)?.let { apply(layer.opacity, it[0]) }
        if (tr?.child("pivot") != null) { val p = floats(tr.child("pivot")?.attr("value")); if (p != null && (abs0(p[0]) || abs0(p.getOrElse(1) { 0f }))) report.warnings.add("Custom pivot points are not carried over") }
        n.child("gain")?.let { g -> readTrack(g, 1, durUs)?.let { apply(layer.volume, it[0]) } }

        // effects
        for (fx in n.all("effect")) convertEffect(fx, layer, durUs)
        project.layers.add(layer)
        report.layers++
    }

    private fun abs0(v: Float) = Math.abs(v) > 0.01f

    private fun readProp(n: XNode, name: String): XNode? = n.all("property").firstOrNull { it.attr("name") == name }

    private fun place(layer: Layer, m: MediaRef?, bw: Float, bh: Float, mode: String) {
        val mw = (m?.width ?: 0).toFloat()
        val mh = (m?.height ?: 0).toFloat()
        if (mw <= 0f || mh <= 0f) { layer.boxW = bw; layer.boxH = bh; return }
        when (mode) {
            "stretch" -> { layer.boxW = bw; layer.boxH = bh }
            "fit" -> { val k = min(bw / mw, bh / mh); layer.boxW = mw * k; layer.boxH = mh * k }
            else -> {
                val k = max(bw / mw, bh / mh)
                layer.boxW = mw * k; layer.boxH = mh * k
                val cx = max(0f, (layer.boxW - bw) / 2f / layer.boxW)
                val cy = max(0f, (layer.boxH - bh) / 2f / layer.boxH)
                layer.cropL.base = cx; layer.cropR.base = cx; layer.cropT.base = cy; layer.cropB.base = cy
            }
        }
    }

    // ------------------------------------------------------------------ effects

    private class Map1(val key: String, val names: List<String>, val scale: Float = 1f)
    private class EffectRule(val def: String, val exact: Boolean, val maps: List<Map1>)

    private val rules: Map<String, EffectRule> = mapOf(
        "gaussianblur" to EffectRule("blur.gaussian", false, listOf(Map1("radius", listOf("radius", "blur", "size", "amount", "strength")))),
        "blur" to EffectRule("blur.gaussian", false, listOf(Map1("radius", listOf("radius", "blur", "size", "amount")))),
        "boxblur" to EffectRule("blur.gaussian", false, listOf(Map1("radius", listOf("radius", "size", "amount")))),
        "motionblur" to EffectRule("blur.motion", false, listOf(Map1("distance", listOf("distance", "length", "amount")), Map1("angle", listOf("angle")))),
        "zoomblur" to EffectRule("blur.zoom", false, listOf(Map1("amount", listOf("strength", "amount")))),
        "dblur" to EffectRule("blur.directional", false, listOf(Map1("length", listOf("length", "distance", "amount")), Map1("angle", listOf("angle")))),
        "pinchbulge" to EffectRule("distort.bulge", false, listOf(Map1("amount", listOf("amount", "strength")))),
        "wavewarp" to EffectRule("distort.wave", false, listOf(Map1("amplitude", listOf("amplitude", "mag", "amount")), Map1("frequency", listOf("frequency", "freq")))),
        "ripple" to EffectRule("distort.ripple", false, listOf(Map1("amplitude", listOf("amplitude", "mag")), Map1("frequency", listOf("frequency", "freq")))),
        "randomdisplace" to EffectRule("distort.displacement", false, listOf(Map1("amount", listOf("mag", "amount")))),
        "pixelate" to EffectRule("visual.pixelate", false, listOf(Map1("size", listOf("size", "amount")))),
        "mosaic" to EffectRule("visual.pixelate", false, listOf(Map1("size", listOf("size", "amount")))),
        "vignette" to EffectRule("visual.vignette", false, listOf(Map1("amount", listOf("amount", "strength", "opacity")))),
        "noise" to EffectRule("visual.noise", true, listOf(Map1("amount", listOf("amount")))),
        "sharpen" to EffectRule("visual.sharpen", false, listOf(Map1("amount", listOf("amount", "strength")))),
        "sharpenv" to EffectRule("visual.sharpen", false, listOf(Map1("amount", listOf("amount", "strength")))),
        "softglow" to EffectRule("visual.glow", false, listOf(Map1("intensity", listOf("strength", "intensity", "amount")))),
        "glow" to EffectRule("visual.glow", false, listOf(Map1("radius", listOf("radius", "size")), Map1("intensity", listOf("intensity", "strength", "amount")))),
        "lightglow" to EffectRule("visual.glow", false, listOf(Map1("radius", listOf("radius", "size")), Map1("intensity", listOf("intensity", "strength", "amount")))),
        "shake" to EffectRule("motion.shake", true, listOf(Map1("amplitude", listOf("mag")), Map1("frequency", listOf("freq")), Map1("seed", listOf("seed")))),
        "vshake" to EffectRule("motion.shake", false, listOf(Map1("amplitude", listOf("mag", "amount")), Map1("frequency", listOf("freq")))),
        "exposure" to EffectRule("color.exposure", false, listOf(Map1("stops", listOf("exposure", "amount")))),
        "colortemp" to EffectRule("color.temperature", false, listOf(Map1("amount", listOf("temperature", "temp", "amount")))),
        "dropshadow" to EffectRule("visual.shadow", false, listOf(Map1("blur", listOf("blur", "size")), Map1("opacity", listOf("opacity")))),
        "shadow" to EffectRule("visual.shadow", false, listOf(Map1("blur", listOf("blur", "size")), Map1("opacity", listOf("opacity")))),
    )

    private fun convertEffect(fx: XNode, layer: Layer, durUs: Long) {
        val id = fx.attr("id") ?: return
        val stem = id.substringAfterLast('.').lowercase(Locale.US).trimEnd { it.isDigit() }
        val rule = rules[stem]
        val def = rule?.let { EffectsLibrary.byId(it.def) }
        if (rule == null || def == null) { report.unsupportedEffects[id.substringAfterLast('.')] = (report.unsupportedEffects[id.substringAfterLast('.')] ?: 0) + 1; return }
        val inst = def.newInstance()
        inst.enabled = fx.attr("hidden") != "true"
        for (m in rule.maps) {
            val p = def.param(m.key) ?: continue
            val node = m.names.firstNotNullOfOrNull { nm -> fx.all("property").firstOrNull { it.attr("name") == nm } } ?: continue
            val tr = readTrack(node, 1, durUs) ?: continue
            val target = inst.params[m.key] ?: continue
            apply(target, tr[0], m.scale)
            target.base = target.base.coerceIn(p.min, p.max)
            for (k in target.keys) k.value = k.value.coerceIn(p.min, p.max)
        }
        layer.effects.add(inst)
        report.effects++
        if (!rule.exact) report.approximatedEffects[id.substringAfterLast('.') + " → " + def.name] = (report.approximatedEffects[id.substringAfterLast('.') + " → " + def.name] ?: 0) + 1
    }
}

object AlightImporter {
    private const val MAX_XML = 64L shl 20
    private const val MAX_MEDIA = 4L shl 30

    /** Reads a picked file (Alight package/zip or plain scene XML) and creates a stored project. Blocking: run off the main thread. */
    fun import(ctx: Context, store: ProjectStore, uri: Uri): ImportResult {
        val tmp = File(ctx.cacheDir, "import_${newId()}.tmp")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 16) } }
                ?: throw ImportException("Cannot open the selected file")
            return importFile(store, tmp)
        } finally { tmp.delete() }
    }

    fun importFile(store: ProjectStore, file: File): ImportResult {
        val head = ByteArray(2)
        file.inputStream().use { it.read(head) }
        val isZip = head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        return if (isZip) importZip(store, file) else importXml(store, file)
    }

    private fun importXml(store: ProjectStore, file: File): ImportResult {
        if (file.length() > MAX_XML) throw ImportException("The file is too large to be a project")
        val text = file.readText()
        if (!text.trimStart().startsWith("<") && !text.trimStart().startsWith("\uFEFF<")) throw ImportException("Unsupported file: expected an Alight Motion project (.alm / XML)")
        val root = try { XNode.parse(text) } catch (e: Exception) { throw ImportException("The project XML could not be read: ${e.message}") }
        val conv = SceneConverter { decl -> missingRef(decl) }
        val project = conv.convert(root)
        store.save(project)
        conv.report.warnings.add("A plain XML file carries no media: relink the media for each layer")
        return ImportResult(project, conv.report)
    }

    private fun kindOf(decl: XNode): MediaKind {
        val type = decl.attr("type") ?: ""
        val name = (decl.attr("filename") ?: decl.attr("uri") ?: "").lowercase()
        return when {
            type.startsWith("video/") -> MediaKind.VIDEO
            type.startsWith("audio/") -> MediaKind.AUDIO
            type.startsWith("image/") -> MediaKind.IMAGE
            name.substringAfterLast('.') in setOf("mp4", "mov", "m4v", "webm", "mkv", "3gp") -> MediaKind.VIDEO
            name.substringAfterLast('.') in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac") -> MediaKind.AUDIO
            else -> MediaKind.IMAGE
        }
    }

    private fun missingRef(decl: XNode): MediaRef {
        val uri = decl.attr("uri") ?: ""
        val name = decl.attr("filename")?.takeIf { it.isNotBlank() } ?: uri.substringAfterLast('/')
        val ref = MediaRef(id = newId(), kind = kindOf(decl), name = name, originalUri = uri, missing = true)
        ref.width = decl.attr("width")?.toIntOrNull() ?: 0
        ref.height = decl.attr("height")?.toIntOrNull() ?: 0
        ref.durationUs = decl.attr("duration")?.toLongOrNull() ?: 0L
        ref.hasAudio = ref.kind != MediaKind.IMAGE
        val orient = decl.attr("orientation")?.toIntOrNull() ?: 0
        if (orient == 90 || orient == 270) { val t = ref.width; ref.width = ref.height; ref.height = t }
        return ref
    }

    private fun leaf(p: String) = p.substringAfterLast('/').substringAfterLast('\\')

    private fun importZip(store: ProjectStore, file: File): ImportResult {
        val zip = try { ZipFile(file) } catch (e: Exception) { throw ImportException("The package is not a valid archive") }
        zip.use { z ->
            val entries = LinkedHashMap<String, ZipEntry>()
            val e = z.entries()
            while (e.hasMoreElements()) { val en = e.nextElement(); if (!en.isDirectory) entries[en.name] = en }
            if (entries.size > 20_000) throw ImportException("The package contains too many files")

            // manifest.txt maps media signatures to entry names ("sig:...:entry")
            val sigs = HashMap<String, String>()
            entries.entries.firstOrNull { leaf(it.key).equals("manifest.txt", true) }?.let { me ->
                z.getInputStream(me.value).bufferedReader().useLines { lines ->
                    for (line in lines) { val p = line.trim().split(':', limit = 3); if (p.size >= 2) sigs[p[0]] = p.last() }
                }
            }
            val mediaTargets = HashSet<String>()
            fun find(name: String?): ZipEntry? {
                if (name.isNullOrBlank()) return null
                entries[name]?.let { return it }
                val lower = name.lowercase()
                entries.entries.firstOrNull { it.key.lowercase() == lower }?.let { return it.value }
                val l = leaf(name).lowercase()
                return entries.entries.firstOrNull { leaf(it.key).lowercase() == l }?.value
            }

            // find the scene
            var sceneRoot: XNode? = null
            val candidates = entries.values.filter { it.name.endsWith(".xml", true) && it.size in 1..MAX_XML }
                .sortedBy { if (leaf(it.name).lowercase() in setOf("project.xml", "scene.xml")) 0 else 1 }
            for (c in candidates) {
                val root = try { XNode.parse(z.getInputStream(c).bufferedReader().readText()) } catch (ex: Exception) { null } ?: continue
                if (root.name == "scene") { sceneRoot = root; break }
            }
            if (sceneRoot == null) throw ImportException("No Alight Motion scene was found in this package")

            var total = 0L
            var projectRef: Project? = null
            lateinit var conv: SceneConverter
            val pid = newId()
            conv = SceneConverter { decl ->
                val uri = decl.attr("uri") ?: ""
                val candidatesNames = listOfNotNull(
                    decl.attr("sig")?.let { sigs[it] },
                    if (uri.startsWith("amproj:") || uri.startsWith("am-docs:")) uri.substringAfter(':') else null,
                    uri.takeIf { it.isNotBlank() },
                    decl.attr("filename"),
                )
                val entry = candidatesNames.firstNotNullOfOrNull { find(it) }
                val ref = missingRef(decl)
                if (entry == null) ref else {
                    if (entry.size > MAX_MEDIA || total + max(0L, entry.size) > 2 * MAX_MEDIA) { conv.report.warnings.add("${ref.name} is too large and was skipped"); ref }
                    else {
                        var dest = File(store.mediaDir(pid), leaf(entry.name).replace(Regex("[^A-Za-z0-9._-]"), "_"))
                        var n = 2
                        while (dest.exists() || !mediaTargets.add(dest.path)) dest = File(store.mediaDir(pid), "${n++}_${leaf(entry.name).replace(Regex("[^A-Za-z0-9._-]"), "_")}")
                        z.getInputStream(entry).use { i -> dest.outputStream().use { o -> total += i.copyTo(o, 1 shl 16) } }
                        ref.path = dest.path
                        ref.missing = false
                        try { store.probe(ref) } catch (ex: Exception) { ref.missing = !dest.exists() }
                        ref
                    }
                }
            }
            try {
                val project = conv.convert(sceneRoot, pid)
                projectRef = project
                store.save(project)
                return ImportResult(project, conv.report)
            } catch (t: Throwable) {
                if (projectRef == null) store.delete(pid) else store.delete(pid)
                throw t
            }
        }
    }
}
