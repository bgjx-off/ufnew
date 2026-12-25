package app.ultraflow

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Owns the project state and every editing operation: layers, timeline, keyframes, effects, undo/redo,
 * playback clock, autosave. Activities and views only call into this class and listen to it.
 */
class EditorEngine(private val store: ProjectStore) {
    interface Listener {
        fun onProjectChanged(structural: Boolean) {}
        fun onTime(us: Long) {}
        fun onSelection() {}
        fun onPlayState(playing: Boolean) {}
        fun onUndoState() {}
        fun onMessage(text: String) {}
    }

    lateinit var project: Project
        private set
    var selectedId: String? = null
        private set
    var playheadUs = 0L
        private set
    /** Layers ticked in multi-select mode. Empty means the mode is off. */
    val marked = LinkedHashSet<String>()
    var playing = false
        private set

    val listeners = CopyOnWriteArrayList<Listener>()
    var renderer: PreviewRenderer? = null

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val audio = AudioPreview()
    private val undoStack = ArrayDeque<Project>()
    private val redoStack = ArrayDeque<Project>()
    private var lastKey: Any? = null
    private var lastEditAt = 0L
    private var snap: Project? = null
    private var dirty = false

    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()
    val durationUs get() = project.durationUs
    val keyTolUs get() = max(20_000L, 500_000L / max(1, project.fps))

    // ------------------------------------------------------------------ load / save

    fun load(id: String): Boolean {
        val p = store.load(id) ?: return false
        project = p
        undoStack.clear(); redoStack.clear()
        selectedId = null
        playheadUs = 0
        for (m in p.media) if (m.hasAudio && !m.missing) AudioCache.request(m.path) { fire { it.onProjectChanged(false) } }
        markChanged(true, pushRender = true)
        return true
    }

    fun saveNow() {
        if (!this::project.isInitialized) return
        main.removeCallbacks(autosave)
        try { store.save(snapshot()) } catch (e: Exception) { fire { it.onMessage("Could not save project: ${e.message}") } }
    }

    private val autosave = Runnable {
        val s = snapshot()
        io.execute { try { store.save(s) } catch (e: Exception) { } }
    }

    fun finish() {
        pause()
        saveNow()
        store.pruneUnusedMedia(project)
        store.save(project)
        audio.stop()
        io.shutdown()
    }

    /** Immutable copy for the render and audio threads and for export. */
    fun snapshot(): Project {
        var s = snap
        if (s == null || dirty) { s = project.deepCopy(); snap = s; dirty = false }
        return s
    }

    private fun fire(block: (Listener) -> Unit) { for (l in listeners) block(l) }

    private fun markChanged(structural: Boolean, pushRender: Boolean = true) {
        dirty = true
        if (pushRender) {
            val s = snapshot()
            renderer?.setProject(s)
            audio.setProject(s)
            renderer?.render(playheadUs, !scrubbing)
        }
        main.removeCallbacks(autosave)
        main.postDelayed(autosave, 1500)
        fire { it.onProjectChanged(structural) }
        fire { it.onUndoState() }
    }

    // ------------------------------------------------------------------ undo / redo

    private fun pushUndo() {
        undoStack.addLast(project.deepCopy())
        while (undoStack.size > 30) undoStack.removeFirst()
        redoStack.clear()
    }

    /** Runs a mutation with undo support. Edits with the same [key] within 700 ms share one undo step. */
    fun edit(key: Any? = null, structural: Boolean = false, block: (Project) -> Unit) {
        val now = SystemClock.uptimeMillis()
        if (key == null || key != lastKey || now - lastEditAt > 700) pushUndo()
        lastKey = key
        lastEditAt = now
        block(project)
        if (selectedId != null && project.layerById(selectedId) == null) selectedId = null
        clampPlayhead()
        markChanged(structural)
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        redoStack.addLast(project.deepCopy())
        project = undoStack.removeLast()
        afterHistory()
    }

    fun redo() {
        if (redoStack.isEmpty()) return
        undoStack.addLast(project.deepCopy())
        project = redoStack.removeLast()
        afterHistory()
    }

    private fun afterHistory() {
        lastKey = null
        if (project.layerById(selectedId) == null) { selectedId = null; fire { it.onSelection() } }
        for (m in project.media) m.missing = m.path.isEmpty() || !java.io.File(m.path).exists()
        clampPlayhead()
        markChanged(true)
    }

    // ------------------------------------------------------------------ selection

    fun selected(): Layer? = project.layerById(selectedId)

    fun marksChanged() {
        selectedId = null
        fire { it.onSelection() }
    }

    fun select(id: String?) {
        if (selectedId == id) return
        selectedId = id
        fire { it.onSelection() }
    }

    // ------------------------------------------------------------------ playback

    private var scrubbing = false
    private var playStartNs = 0L
    private var playStartUs = 0L
    private var lastDriftCheck = 0L
    private var driftStrikes = 0

    private fun clampPlayhead() { playheadUs = playheadUs.coerceIn(0L, max(0L, project.durationUs)) }

    fun seek(us: Long, scrub: Boolean = false) {
        scrubbing = scrub
        val wasPlaying = playing
        if (wasPlaying) pause()
        playheadUs = us.coerceIn(0L, max(0L, project.durationUs))
        renderer?.render(playheadUs, !scrub)
        fire { it.onTime(playheadUs) }
    }

    fun play() {
        if (playing || project.layers.isEmpty()) return
        if (playheadUs >= project.durationUs - 1000) playheadUs = 0
        scrubbing = false
        playing = true
        startClock(playheadUs)
        fire { it.onPlayState(true) }
        Choreographer.getInstance().postFrameCallback(frameCb)
    }

    private fun startClock(fromUs: Long) {
        playStartUs = fromUs
        playStartNs = System.nanoTime()
        lastDriftCheck = playStartNs
        driftStrikes = 0
        audio.setProject(snapshot())
        audio.start(fromUs)
    }

    fun pause() {
        if (!playing) return
        playing = false
        audio.stop()
        Choreographer.getInstance().removeFrameCallback(frameCb)
        renderer?.render(playheadUs, true)
        fire { it.onPlayState(false) }
    }

    fun togglePlay() { if (playing) pause() else play() }

    private val frameCb = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!playing) return
            val now = System.nanoTime()
            var t = playStartUs + (now - playStartNs) / 1000
            val dur = project.durationUs
            if (t >= dur) {
                playheadUs = dur
                pause()
                renderer?.render(dur, true)
                fire { it.onTime(dur) }
                return
            }
            if (now - lastDriftCheck > 600_000_000L) {
                lastDriftCheck = now
                val ap = audio.positionUs()
                if (ap != null && abs(ap - t) > 160_000) { if (++driftStrikes >= 2) { startClock(t); driftStrikes = 0 } } else driftStrikes = 0
            }
            playheadUs = t
            renderer?.render(t, true)
            fire { it.onTime(t) }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ------------------------------------------------------------------ layers

    private fun insertTop(l: Layer) { project.layers.add(l); selectedId = l.id }

    fun addMedia(ref: MediaRef): Layer? {
        var created: Layer? = null
        edit(structural = true) { p ->
            p.media.add(ref)
            val l = Layer(type = when (ref.kind) { MediaKind.VIDEO -> LayerType.VIDEO; MediaKind.IMAGE -> LayerType.IMAGE; MediaKind.AUDIO -> LayerType.AUDIO })
            l.name = ref.name
            l.mediaId = ref.id
            l.startUs = if (p.layers.isEmpty()) 0 else playheadUs
            l.durationUs = if (ref.kind == MediaKind.IMAGE || ref.durationUs <= 0) 5 * US else max(100_000L, ref.durationUs)
            insertTop(l)
            created = l
        }
        if (ref.hasAudio) AudioCache.request(ref.path) { fire { it.onProjectChanged(false) } }
        fire { it.onSelection() }
        return created
    }

    fun addText(): Layer {
        val l = Layer(type = LayerType.TEXT)
        edit(structural = true) { p ->
            l.text = TextSpec(sizePx = p.width * 0.09f, bold = true)
            l.startUs = if (p.layers.isEmpty()) 0 else playheadUs
            l.durationUs = 4 * US
            insertTop(l)
        }
        fire { it.onSelection() }
        return l
    }

    fun addShape(kind: ShapeKind): Layer {
        val l = Layer(type = LayerType.SHAPE)
        edit(structural = true) { p ->
            val s = min(p.width, p.height) * 0.4f
            l.shape = ShapeSpec(kind, s, if (kind == ShapeKind.RECT) s * 0.6f else s, 0xFF00FF00.toInt(), s * 0.12f)
            l.startUs = if (p.layers.isEmpty()) 0 else playheadUs
            l.durationUs = 4 * US
            insertTop(l)
        }
        fire { it.onSelection() }
        return l
    }

    /** An adjustment layer: its effects apply to everything below it. */
    fun addEffectLayer(def: EffectDef?): Layer {
        val l = Layer(type = LayerType.EFFECT)
        edit(structural = true) { p ->
            l.startUs = if (p.layers.isEmpty()) 0 else playheadUs
            l.durationUs = max(3 * US, p.durationUs - l.startUs)
            if (def != null) l.effects.add(def.newInstance())
            insertTop(l)
        }
        fire { it.onSelection() }
        return l
    }

    fun addEffect(layer: Layer, def: EffectDef) {
        if (layer.type == LayerType.AUDIO) return
        edit(structural = true) { layer.effects.add(def.newInstance()) }
    }

    fun moveEffect(layer: Layer, inst: EffectInstance, by: Int) {
        val i = layer.effects.indexOf(inst)
        val j = i + by
        if (i < 0 || j !in layer.effects.indices) return
        edit(structural = true) { java.util.Collections.swap(layer.effects, i, j) }
    }

    fun duplicateEffect(layer: Layer, inst: EffectInstance) =
        edit(structural = true) { layer.effects.add(layer.effects.indexOf(inst) + 1, inst.copy(newIdentity = true)) }

    fun resetEffect(layer: Layer, inst: EffectInstance) {
        val fresh = EffectsLibrary.byId(inst.effectId)?.newInstance() ?: return
        val i = layer.effects.indexOf(inst)
        if (i >= 0) edit(structural = true) { layer.effects[i] = fresh }
    }

    fun removeEffect(layer: Layer, inst: EffectInstance) = edit(structural = true) { layer.effects.remove(inst) }

    fun setEffectEnabled(inst: EffectInstance, on: Boolean) = edit(structural = true) { inst.enabled = on }

    fun duplicateSelected() {
        val l = selected() ?: return
        edit(structural = true) { p ->
            val c = l.deepCopy(newIdentity = true)
            c.name = l.displayName() + " copy"
            p.layers.add(p.layers.indexOf(l) + 1, c)
            selectedId = c.id
        }
        fire { it.onSelection() }
    }

    fun deleteSelected() {
        val l = selected() ?: return
        edit(structural = true) { p -> p.layers.remove(l); selectedId = null }
        fire { it.onSelection() }
    }

    fun splitSelected(): Boolean {
        val a = selected() ?: return false
        val cut = playheadUs - a.startUs
        if (cut < 100_000 || a.durationUs - cut < 100_000) { fire { it.onMessage("Move the playhead inside the selected layer to split it") }; return false }
        edit(structural = true) { p ->
            val b = a.deepCopy(newIdentity = true)
            val origDur = a.durationUs
            for (t in a.allTracks()) t.cropTo(0, cut)
            for (t in b.allTracks()) t.cropTo(cut, origDur)
            a.durationUs = cut
            b.startUs = playheadUs
            b.durationUs = origDur - cut
            b.sourceInUs = a.sourceInUs + (cut * a.speed).toLong()
            p.layers.add(p.layers.indexOf(a) + 1, b)
            selectedId = b.id
        }
        fire { it.onSelection() }
        return true
    }

    fun moveLayerInStack(layer: Layer, up: Boolean) {
        val i = project.layers.indexOf(layer)
        val j = if (up) i + 1 else i - 1
        if (i < 0 || j < 0 || j >= project.layers.size) return
        edit(structural = true) { p -> p.layers.removeAt(i); p.layers.add(j, layer) }
    }

    // ------------------------------------------------------------------ timeline edits

    /** Moves a layer to another position in the stack. One drag is one undo step. */
    fun reorderLayer(layer: Layer, toIndex: Int) {
        if (toIndex !in project.layers.indices || project.layers.indexOf(layer) < 0) return
        edit("reorder${layer.id}", true) { p -> p.layers.remove(layer); p.layers.add(toIndex, layer) }
    }

    fun moveLayer(layer: Layer, newStartUs: Long) = edit("move${layer.id}") { layer.startUs = max(0L, newStartUs) }

    private fun hasFiniteSource(l: Layer) = l.type == LayerType.VIDEO || l.type == LayerType.AUDIO

    fun trimStart(layer: Layer, newStartUs: Long) = edit("trimS${layer.id}") {
        var ns = min(newStartUs, layer.endUs - 100_000L)
        if (hasFiniteSource(layer)) ns = max(ns, layer.startUs - (layer.sourceInUs / layer.speed).toLong())
        ns = max(0L, ns)
        val delta = ns - layer.startUs
        if (hasFiniteSource(layer)) layer.sourceInUs += (delta * layer.speed).toLong()
        layer.durationUs -= delta
        layer.startUs = ns
        for (t in layer.allTracks()) t.shiftKeys(-delta)
    }

    fun trimEnd(layer: Layer, newEndUs: Long) = edit("trimE${layer.id}") {
        var ne = max(newEndUs, layer.startUs + 100_000L)
        val m = project.mediaOf(layer)
        if (hasFiniteSource(layer) && m != null && m.durationUs > 0) {
            ne = min(ne, layer.startUs + ((m.durationUs - layer.sourceInUs) / layer.speed).toLong())
        }
        layer.durationUs = ne - layer.startUs
    }

    fun setSpeed(layer: Layer, speed: Float) = edit("speed${layer.id}", true) {
        val s = clampF(speed, 0.1f, 8f)
        if (hasFiniteSource(layer)) layer.durationUs = max(100_000L, (layer.durationUs * layer.speed / s).toLong())
        layer.speed = s
    }

    // ------------------------------------------------------------------ properties and keyframes

    fun relTime(layer: Layer): Long = (playheadUs - layer.startUs).coerceIn(0L, layer.durationUs)

    fun setValue(layer: Layer, prop: AnimatedFloat, v: Float) = edit(System.identityHashCode(prop)) {
        prop.setAt(relTime(layer), v, keyTolUs)
    }

    fun toggleKeyframe(layer: Layer, prop: AnimatedFloat): Boolean {
        var r = false
        edit(structural = false) { r = prop.toggleKey(relTime(layer), keyTolUs) }
        return r
    }

    fun hasKeyHere(layer: Layer, prop: AnimatedFloat) = prop.hasKeyAt(relTime(layer), keyTolUs)

    /** Sets several properties in one undo step (used by on-canvas gestures). */
    fun setValues(layer: Layer, key: Any, vararg pairs: Pair<AnimatedFloat, Float>) = edit(key) {
        val rel = relTime(layer)
        for ((a, v) in pairs) a.setAt(rel, v, keyTolUs)
    }

    fun setFlag(block: () -> Unit) = edit(structural = false) { block() }

    fun setText(layer: Layer, spec: TextSpec) = edit("text${layer.id}", false) { layer.text = spec }
    fun setShape(layer: Layer, spec: ShapeSpec) = edit("shape${layer.id}") { layer.shape = spec }
    fun setBlend(layer: Layer, b: BlendMode) = edit { layer.blend = b }
    fun setName(layer: Layer, n: String) = edit("name${layer.id}") { layer.name = n }
    fun setVisible(layer: Layer, v: Boolean) = edit(structural = true) { layer.visible = v }
    fun setFlip(layer: Layer, h: Boolean?, v: Boolean?) = edit { if (h != null) layer.flipH = h; if (v != null) layer.flipV = v }

    /** Called after media has been replaced on disk (relink). */
    fun mediaRelinked() {
        renderer?.invalidateMedia()
        for (m in project.media) if (m.hasAudio && !m.missing) AudioCache.request(m.path) { fire { it.onProjectChanged(false) } }
        markChanged(true)
    }

    fun xfOf(layer: Layer): Xf? =
        Geo.transform(layer, project.mediaOf(layer), relTime(layer), project.width, project.height)

    /** Topmost visible visual layer under a canvas point (origin at the canvas centre). */
    fun hitTest(x: Float, y: Float): Layer? {
        for (i in project.layers.indices.reversed()) {
            val l = project.layers[i]
            if (!l.isVisual || !l.activeAt(playheadUs)) continue
            val xf = xfOf(l) ?: continue
            if (xf.contains(x, y)) return l
        }
        return null
    }

    fun requestThumbnail() {
        val r = renderer ?: return
        val p = project
        val w = 360
        val h = max(2, (w.toFloat() * p.height / p.width).toInt())
        r.capture(min(playheadUs, max(0L, p.durationUs - 1)), w, h) { bmp -> if (bmp != null) { store.saveThumb(p.id, bmp); bmp.recycle() } }
    }
}
