package app.ultraflow

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** JSON (de)serialisation of the project model. Unknown or missing fields fall back to defaults. */
object ProjectJson {
    const val VERSION = 1

    private fun r(v: Float): Double = Math.round(v * 100000.0) / 100000.0

    private fun animToJson(a: AnimatedFloat): JSONObject {
        val o = JSONObject().put("b", r(a.base))
        if (a.keys.isNotEmpty()) {
            val arr = JSONArray()
            for (k in a.keys) {
                val e = k.easing
                val row = JSONArray().put(k.timeUs).put(r(k.value)).put(e.type.name)
                if (e.type == EaseType.BEZIER) row.put(r(e.x1)).put(r(e.y1)).put(r(e.x2)).put(r(e.y2))
                arr.put(row)
            }
            o.put("k", arr)
        }
        return o
    }

    private fun animFromJson(o: JSONObject?, into: AnimatedFloat) {
        if (o == null) return
        into.base = o.optDouble("b", into.base.toDouble()).toFloat()
        val arr = o.optJSONArray("k") ?: return
        into.keys.clear()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            val type = try { EaseType.valueOf(row.optString(2, "LINEAR")) } catch (e: Exception) { EaseType.LINEAR }
            val ease = if (type == EaseType.BEZIER) Easing(type, row.optDouble(3).toFloat(), row.optDouble(4).toFloat(), row.optDouble(5).toFloat(), row.optDouble(6).toFloat()) else Easing(type)
            into.keys.add(Key(row.optLong(0), row.optDouble(1).toFloat(), ease))
        }
        into.keys.sortBy { it.timeUs }
    }

    fun toJson(p: Project): JSONObject {
        val o = JSONObject()
        o.put("version", VERSION).put("id", p.id).put("name", p.name).put("createdAt", p.createdAt).put("modifiedAt", p.modifiedAt)
        o.put("width", p.width).put("height", p.height).put("fps", p.fps).put("bgColor", p.bgColor)
        val media = JSONArray()
        for (m in p.media) media.put(JSONObject().put("id", m.id).put("kind", m.kind.name).put("name", m.name).put("path", m.path)
            .put("uri", m.originalUri).put("w", m.width).put("h", m.height).put("rot", m.rotation).put("dur", m.durationUs)
            .put("audio", m.hasAudio).put("fps", r(m.fps)))
        o.put("media", media)
        val layers = JSONArray()
        for (l in p.layers) {
            val lo = JSONObject()
            lo.put("id", l.id).put("type", l.type.name).put("name", l.name).put("start", l.startUs).put("dur", l.durationUs)
                .put("srcIn", l.sourceInUs).put("speed", r(l.speed)).put("visible", l.visible).put("blend", l.blend.name)
                .put("boxW", r(l.boxW)).put("boxH", r(l.boxH)).put("flipH", l.flipH).put("flipV", l.flipV)
            l.mediaId?.let { lo.put("media", it) }
            l.text?.let { t ->
                lo.put("text", JSONObject().put("t", t.text).put("font", t.fontKey).put("size", r(t.sizePx)).put("color", t.color)
                    .put("align", t.align).put("bold", t.bold).put("italic", t.italic).put("wrap", r(t.wrapWidth)).put("ls", r(t.letterSpacing)))
            }
            l.shape?.let { s ->
                lo.put("shape", JSONObject().put("kind", s.kind.name).put("w", r(s.w)).put("h", r(s.h)).put("color", s.color).put("corner", r(s.corner)))
            }
            val props = JSONObject()
            for (k in Props.ALL) props.put(k, animToJson(l.prop(k)))
            lo.put("props", props)
            val fx = JSONArray()
            for (e in l.effects) {
                val eo = JSONObject().put("id", e.id).put("effect", e.effectId).put("enabled", e.enabled)
                val po = JSONObject()
                for ((k, v) in e.params) po.put(k, animToJson(v))
                eo.put("params", po)
                fx.put(eo)
            }
            lo.put("effects", fx)
            layers.put(lo)
        }
        o.put("layers", layers)
        return o
    }

    fun fromJson(o: JSONObject): Project {
        val p = Project(o.optString("id", newId()), o.optString("name", "Untitled"), o.optLong("createdAt", System.currentTimeMillis()),
            o.optLong("modifiedAt", System.currentTimeMillis()), o.optInt("width", 1080), o.optInt("height", 1920), o.optInt("fps", 30),
            o.optInt("bgColor", 0xFF000000.toInt()))
        o.optJSONArray("media")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val kind = try { MediaKind.valueOf(m.optString("kind")) } catch (e: Exception) { continue }
                p.media.add(MediaRef(m.optString("id", newId()), kind, m.optString("name"), m.optString("path"), m.optString("uri"),
                    m.optInt("w"), m.optInt("h"), m.optInt("rot"), m.optLong("dur"), m.optBoolean("audio"), false, m.optDouble("fps", 0.0).toFloat()))
            }
        }
        o.optJSONArray("layers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val lo = arr.optJSONObject(i) ?: continue
                val type = try { LayerType.valueOf(lo.optString("type")) } catch (e: Exception) { continue }
                val l = Layer(lo.optString("id", newId()), type)
                l.name = lo.optString("name"); l.startUs = lo.optLong("start"); l.durationUs = max1(lo.optLong("dur", 3 * US))
                l.sourceInUs = lo.optLong("srcIn"); l.speed = lo.optDouble("speed", 1.0).toFloat().let { if (it <= 0f) 1f else it }
                l.visible = lo.optBoolean("visible", true)
                l.blend = try { BlendMode.valueOf(lo.optString("blend", "NORMAL")) } catch (e: Exception) { BlendMode.NORMAL }
                l.boxW = lo.optDouble("boxW", 0.0).toFloat(); l.boxH = lo.optDouble("boxH", 0.0).toFloat()
                l.flipH = lo.optBoolean("flipH"); l.flipV = lo.optBoolean("flipV")
                l.mediaId = if (lo.has("media")) lo.optString("media") else null
                lo.optJSONObject("text")?.let { t ->
                    l.text = TextSpec(t.optString("t", "Text"), t.optString("font", "sans"), t.optDouble("size", 96.0).toFloat(), t.optInt("color", -1),
                        t.optInt("align", 1), t.optBoolean("bold"), t.optBoolean("italic"), t.optDouble("wrap", 0.0).toFloat(), t.optDouble("ls", 0.0).toFloat())
                }
                lo.optJSONObject("shape")?.let { s ->
                    l.shape = ShapeSpec(try { ShapeKind.valueOf(s.optString("kind")) } catch (e: Exception) { ShapeKind.RECT },
                        s.optDouble("w", 400.0).toFloat(), s.optDouble("h", 400.0).toFloat(), s.optInt("color", 0xFF00FF00.toInt()), s.optDouble("corner", 40.0).toFloat())
                }
                val props = lo.optJSONObject("props")
                for (k in Props.ALL) animFromJson(props?.optJSONObject(k), l.prop(k))
                lo.optJSONArray("effects")?.let { fx ->
                    for (j in 0 until fx.length()) {
                        val eo = fx.optJSONObject(j) ?: continue
                        val def = EffectsLibrary.byId(eo.optString("effect")) ?: continue
                        val inst = EffectInstance(eo.optString("id", newId()), def.id, eo.optBoolean("enabled", true))
                        for (pdef in def.params) {
                            val a = AnimatedFloat(pdef.def)
                            animFromJson(eo.optJSONObject("params")?.optJSONObject(pdef.key), a)
                            inst.params[pdef.key] = a
                        }
                        l.effects.add(inst)
                    }
                }
                p.layers.add(l)
            }
        }
        return p
    }

    private fun max1(v: Long) = if (v < 1000) 1000 else v
}

class ProjectStore private constructor(ctx0: Context?, val root: File) {
    constructor(context: Context) : this(context.applicationContext, File(context.applicationContext.filesDir, "projects"))

    /** Context-free store used by unit tests (media import from content URIs is unavailable). */
    constructor(root: File) : this(null, root)

    private val ctxOrNull: Context? = ctx0
    private val ctx: Context get() = ctxOrNull ?: throw IllegalStateException("This store has no Android context")
    init { root.mkdirs() }

    fun dir(id: String) = File(root, id)
    fun mediaDir(id: String) = File(dir(id), "media").also { it.mkdirs() }
    fun thumbFile(id: String) = File(dir(id), "thumb.jpg")

    fun create(name: String, w: Int, h: Int, fps: Int): Project {
        val p = Project(name = name, width = w, height = h, fps = fps)
        save(p)
        return p
    }

    fun save(p: Project) {
        p.modifiedAt = System.currentTimeMillis()
        val d = dir(p.id); d.mkdirs()
        writeAtomic(File(d, "project.json"), ProjectJson.toJson(p).toString())
        val meta = JSONObject().put("id", p.id).put("name", p.name).put("createdAt", p.createdAt).put("modifiedAt", p.modifiedAt)
            .put("w", p.width).put("h", p.height).put("fps", p.fps).put("dur", p.durationUs)
        writeAtomic(File(d, "meta.json"), meta.toString())
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) { target.delete(); if (!tmp.renameTo(target)) throw IOException("Could not write ${target.name}") }
    }

    fun load(id: String): Project? {
        val f = File(dir(id), "project.json")
        if (!f.exists()) return null
        return try {
            val p = ProjectJson.fromJson(JSONObject(f.readText()))
            for (m in p.media) m.missing = m.path.isEmpty() || !File(m.path).exists()
            p
        } catch (e: Exception) { null }
    }

    fun list(): List<ProjectMeta> {
        val out = ArrayList<ProjectMeta>()
        for (d in root.listFiles().orEmpty()) {
            if (!d.isDirectory) continue
            try {
                val mf = File(d, "meta.json")
                if (mf.exists()) {
                    val o = JSONObject(mf.readText())
                    out.add(ProjectMeta(o.getString("id"), o.optString("name", "Untitled"), o.optLong("createdAt"), o.optLong("modifiedAt"),
                        o.optInt("w"), o.optInt("h"), o.optInt("fps"), o.optLong("dur")))
                } else load(d.name)?.let { out.add(ProjectMeta(it.id, it.name, it.createdAt, it.modifiedAt, it.width, it.height, it.fps, it.durationUs)) }
            } catch (e: Exception) { }
        }
        return out.sortedByDescending { it.modifiedAt }
    }

    fun delete(id: String) { dir(id).deleteRecursively() }

    fun rename(id: String, name: String) { load(id)?.let { it.name = name; save(it) } }

    fun saveThumb(id: String, bmp: Bitmap) {
        try { thumbFile(id).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) } } catch (e: Exception) { }
    }

    /** Removes media that no layer references any more (files and entries). */
    fun pruneUnusedMedia(p: Project) {
        val used = p.layers.mapNotNull { it.mediaId }.toSet()
        val it = p.media.iterator()
        while (it.hasNext()) {
            val m = it.next()
            if (m.id !in used) { if (m.path.startsWith(mediaDir(p.id).path)) File(m.path).delete(); it.remove() }
        }
    }

    // ------------------------------------------------------------------ media import

    fun displayName(uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) { val n = c.getString(0); if (!n.isNullOrBlank()) return n }
            }
        } catch (e: Exception) { }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "media"
    }

    fun kindFor(uri: Uri, name: String): MediaKind? {
        val mime = ctx.contentResolver.getType(uri) ?: ""
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            mime.startsWith("video/") || ext in setOf("mp4", "mov", "m4v", "3gp", "mkv", "webm") -> MediaKind.VIDEO
            mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic") -> MediaKind.IMAGE
            mime.startsWith("audio/") || ext in setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus") -> MediaKind.AUDIO
            else -> null
        }
    }

    /** Copies the picked file into the project's media folder and reads its properties. Blocking. */
    fun importMedia(projectId: String, uri: Uri): MediaRef {
        val name = displayName(uri)
        val kind = kindFor(uri, name) ?: throw IOException("Unsupported file type: $name")
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(mediaDir(projectId), "${newId().take(6)}_$safe")
        ctx.contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it, 1 shl 16) } }
            ?: throw IOException("Cannot open $name")
        val ref = MediaRef(kind = kind, name = name, path = dest.path, originalUri = uri.toString())
        probe(ref)
        return ref
    }

    /** Fills dimensions/duration/audio flags from the file on disk. */
    fun probe(ref: MediaRef) {
        val f = File(ref.path)
        ref.missing = !f.exists()
        if (ref.missing) return
        when (ref.kind) {
            MediaKind.IMAGE -> {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(ref.path, o)
                var w = o.outWidth; var h = o.outHeight
                val orient = try { ExifInterface(ref.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } catch (e: Exception) { 1 }
                if (orient == ExifInterface.ORIENTATION_ROTATE_90 || orient == ExifInterface.ORIENTATION_ROTATE_270 ||
                    orient == ExifInterface.ORIENTATION_TRANSPOSE || orient == ExifInterface.ORIENTATION_TRANSVERSE) { val t = w; w = h; h = t }
                ref.width = w; ref.height = h
            }
            MediaKind.VIDEO, MediaKind.AUDIO -> {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(ref.path)
                    ref.durationUs = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
                    if (ref.kind == MediaKind.VIDEO) {
                        var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                        var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                        ref.rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                        if (ref.rotation == 90 || ref.rotation == 270) { val t = w; w = h; h = t }
                        ref.width = w; ref.height = h
                        ref.hasAudio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
                        ref.fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f
                    } else ref.hasAudio = true
                } finally { try { r.release() } catch (e: Exception) { } }
            }
        }
    }

    /** Points a missing media entry at a newly picked file. */
    fun relink(projectId: String, ref: MediaRef, uri: Uri) {
        val fresh = importMedia(projectId, uri)
        ref.path = fresh.path; ref.originalUri = fresh.originalUri
        ref.width = fresh.width; ref.height = fresh.height; ref.rotation = fresh.rotation
        ref.durationUs = fresh.durationUs; ref.hasAudio = fresh.hasAudio; ref.missing = false
    }
}
