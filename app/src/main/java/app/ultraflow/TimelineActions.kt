package app.ultraflow

/** Extra timeline editing commands. Each change is one undo step. */

private var clipboard: Layer? = null
private const val MIN_US = 100_000L

fun EditorEngine.copySelected(): Boolean {
    clipboard = selected()?.deepCopy(newIdentity = true) ?: return false
    return true
}

/** Pastes the copied layer on top, starting at the playhead. */
fun EditorEngine.paste(): Boolean {
    val c = clipboard?.deepCopy(newIdentity = true) ?: return false
    // Media belongs to one project, so a layer from another project cannot be pasted here.
    if ((c.type == LayerType.VIDEO || c.type == LayerType.IMAGE || c.type == LayerType.AUDIO) && project.mediaOf(c) == null) return false
    c.startUs = playheadUs
    edit(structural = true) { it.layers.add(c) }
    select(c.id)
    return true
}

fun EditorEngine.trimStartToPlayhead(): Boolean {
    val l = selected() ?: return false
    if (playheadUs <= l.startUs || playheadUs > l.endUs - MIN_US) return false
    trimStart(l, playheadUs)
    return true
}

fun EditorEngine.trimEndToPlayhead(): Boolean {
    val l = selected() ?: return false
    if (playheadUs < l.startUs + MIN_US || playheadUs >= l.endUs) return false
    trimEnd(l, playheadUs)
    return true
}

fun EditorEngine.moveSelectedToPlayhead(): Boolean {
    val l = selected() ?: return false
    moveLayer(l, playheadUs)
    return true
}

/** Deletes the layer and pulls every layer that starts after it back by its length. */
fun EditorEngine.rippleDelete(): Boolean {
    val l = selected() ?: return false
    val end = l.endUs
    val length = l.durationUs
    edit(structural = true) { p ->
        p.layers.remove(l)
        for (other in p.layers) if (other.startUs >= end) other.startUs -= length
    }
    select(null)
    return true
}

fun EditorEngine.stepFrame(frames: Int) {
    val frameUs = 1_000_000.0 / project.fps.coerceAtLeast(1)
    val current = Math.round(playheadUs / frameUs)
    seek(Math.round((current + frames) * frameUs))
}

/** Jumps to the nearest clip start, clip end or selected-layer keyframe in the given direction. */
fun EditorEngine.jumpToEdit(forward: Boolean) {
    val points = ArrayList<Long>()
    points.add(0L)
    for (l in project.layers) { points.add(l.startUs); points.add(l.endUs) }
    selected()?.let { l -> for (t in l.allTracks()) for (k in t.keys) points.add(l.startUs + k.timeUs) }
    val tolerance = keyTolUs
    val target = if (forward) points.filter { it > playheadUs + tolerance }.minOrNull()
    else points.filter { it < playheadUs - tolerance }.maxOrNull()
    if (target != null) seek(target)
}

// ------------------------------------------------------------------ multi-select

fun EditorEngine.markedLayers(): List<Layer> = project.layers.filter { it.id in marked }

fun EditorEngine.toggleMark(id: String) {
    if (!marked.remove(id)) marked.add(id)
    marksChanged()
}

fun EditorEngine.clearMarks() {
    marked.clear()
    marksChanged()
}

/** Runs [block] on every marked layer as a single undo step. */
private fun EditorEngine.editMarked(block: (Project, Layer) -> Unit) {
    val layers = markedLayers()
    if (layers.isEmpty()) return
    edit(structural = true) { p -> for (l in layers) block(p, l) }
}

fun EditorEngine.deleteMarked() {
    editMarked { p, l -> p.layers.remove(l) }
    clearMarks()
}

fun EditorEngine.alignStartsMarked() {
    val first = markedLayers().minOfOrNull { it.startUs } ?: return
    editMarked { _, l -> l.startUs = first }
}

fun EditorEngine.alignEndsMarked() {
    val last = markedLayers().maxOfOrNull { it.endUs } ?: return
    editMarked { _, l -> l.startUs = last - l.durationUs }
}

/** Puts the marked layers one after another, in the order they were ticked. */
fun EditorEngine.sequenceMarked() {
    val order = marked.mapNotNull { project.layerById(it) }
    var at = order.minOfOrNull { it.startUs } ?: return
    edit(structural = true) { _ -> for (l in order) { l.startUs = at; at = l.endUs } }
}

fun EditorEngine.trimStartMarked() {
    val at = playheadUs
    editMarked { _, l ->
        if (at > l.startUs && at <= l.endUs - MIN_US) {
            val cut = at - l.startUs
            if (l.type == LayerType.VIDEO || l.type == LayerType.AUDIO) l.sourceInUs += (cut * l.speed).toLong()
            l.durationUs -= cut
            l.startUs = at
            for (t in l.allTracks()) t.shiftKeys(-cut)
        }
    }
}

fun EditorEngine.trimEndMarked() {
    val at = playheadUs
    editMarked { _, l -> if (at >= l.startUs + MIN_US && at < l.endUs) l.durationUs = at - l.startUs }
}

fun EditorEngine.splitMarked() {
    val at = playheadUs
    editMarked { p, a ->
        val cut = at - a.startUs
        if (cut >= MIN_US && a.durationUs - cut >= MIN_US) {
            val b = a.deepCopy(newIdentity = true)
            val whole = a.durationUs
            for (t in a.allTracks()) t.cropTo(0, cut)
            for (t in b.allTracks()) t.cropTo(cut, whole)
            a.durationUs = cut
            b.startUs = at
            b.durationUs = whole - cut
            b.sourceInUs = a.sourceInUs + (cut * a.speed).toLong()
            p.layers.add(p.layers.indexOf(a) + 1, b)
        }
    }
}
