package app.ultraflow

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ExportSettings(val width: Int, val height: Int, val fps: Int, val videoBitrate: Int, val audio: Boolean = true)

/** Device codec limits and sensible defaults for export settings. */
object ExportCaps {
    private const val MIME = "video/avc"

    private fun caps(): MediaCodecInfo.CodecCapabilities? {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, true) } }
            val best = infos.firstOrNull { !it.name.startsWith("OMX.google") && !it.name.startsWith("c2.android") } ?: infos.firstOrNull()
            best?.getCapabilitiesForType(MIME)
        } catch (e: Exception) { null }
    }

    fun suggestBitrate(w: Int, h: Int, fps: Int): Int {
        val raw = (w.toLong() * h * fps * 0.085).toLong().coerceIn(1_000_000L, 60_000_000L).toInt()
        return clampBitrate(raw)
    }

    fun clampBitrate(b: Int): Int {
        val r = caps()?.videoCapabilities?.bitrateRange ?: return b
        return b.coerceIn(r.lower, r.upper)
    }

    /** Output size for a short-side target, keeping the project aspect ratio and honouring codec alignment/limits. */
    fun fitSize(projectW: Int, projectH: Int, shortSide: Int): Pair<Int, Int> {
        val aspect = projectW.toFloat() / projectH
        var s = shortSide.toFloat()
        val vc = caps()?.videoCapabilities
        val wa = max(2, vc?.widthAlignment ?: 2)
        val ha = max(2, vc?.heightAlignment ?: 2)
        var w: Int
        var h: Int
        while (true) {
            if (aspect >= 1f) { h = s.roundToInt(); w = (s * aspect).roundToInt() } else { w = s.roundToInt(); h = (s / aspect).roundToInt() }
            w = max(wa, w / wa * wa); h = max(ha, h / ha * ha)
            if (vc == null || vc.isSizeSupported(w, h) || s <= 144f) break
            s *= 0.9f
        }
        return w to h
    }

    fun maxFps(w: Int, h: Int): Int {
        val vc = caps()?.videoCapabilities ?: return 60
        return try { vc.getSupportedFrameRatesFor(w, h).upper.toInt().coerceAtMost(120) } catch (e: Exception) { 30 }
    }
}

class ExportEngine {
    interface Listener {
        fun onProgress(fraction: Float, stage: String)
        fun onFinished(file: File)
        fun onFailed(message: String)
        fun onCancelled()
    }

    @Volatile private var cancelled = false
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    private class Cancelled : RuntimeException()

    fun cancel() { cancelled = true }

    fun start(project: Project, settings: ExportSettings, out: File, listener: Listener) {
        cancelled = false
        thread = Thread({
            try {
                run(project, settings, out, listener)
                main.post { listener.onFinished(out) }
            } catch (c: Cancelled) {
                out.delete()
                main.post { listener.onCancelled() }
            } catch (t: Throwable) {
                Log.e("UltraflowExport", "Export failed", t)
                out.delete()
                main.post { listener.onFailed(t.message ?: t.javaClass.simpleName) }
            }
        }, "uf-export").also { it.start() }
    }

    // ------------------------------------------------------------------ muxer gate

    private class Mux(val muxer: MediaMuxer, val expectAudio: Boolean) {
        var vTrack = -1
        var aTrack = -1
        var started = false
        private class Pending(val track: Int, val data: ByteArray, val info: MediaCodec.BufferInfo)
        private val pending = ArrayList<Pending>()

        fun addTrack(fmt: MediaFormat, video: Boolean) {
            if (video) vTrack = muxer.addTrack(fmt) else aTrack = muxer.addTrack(fmt)
            if (vTrack >= 0 && (!expectAudio || aTrack >= 0)) {
                muxer.start(); started = true
                for (p in pending) muxer.writeSampleData(p.track, ByteBuffer.wrap(p.data), p.info)
                pending.clear()
            }
        }

        fun write(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
            val track = if (video) vTrack else aTrack
            if (started) { muxer.writeSampleData(track, buf, info); return }
            val bytes = ByteArray(info.size)
            buf.position(info.offset); buf.get(bytes)
            pending.add(Pending(track, bytes, MediaCodec.BufferInfo().also { it.set(0, info.size, info.presentationTimeUs, info.flags) }))
        }
    }

    // ------------------------------------------------------------------ the export itself

    private fun createVideoEncoder(w0: Int, h0: Int, fps: Int, bitrate0: Int): Triple<MediaCodec, Surface, IntArray> {
        var w = w0; var h = h0; var bitrate = bitrate0
        var last: Exception? = null
        for (attempt in 0 until 3) {
            if (attempt == 1) bitrate = max(1_000_000, bitrate / 2)
            if (attempt == 2) { w = max(16, w / 16 * 16); h = max(16, h / 16 * 16) }
            var codec: MediaCodec? = null
            try {
                val fmt = MediaFormat.createVideoFormat("video/avc", w, h)
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                codec = MediaCodec.createEncoderByType("video/avc")
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = codec.createInputSurface()
                codec.start()
                return Triple(codec, surface, intArrayOf(w, h))
            } catch (e: Exception) {
                last = e
                try { codec?.release() } catch (x: Exception) { }
            }
        }
        throw RuntimeException("This device could not start an H.264 encoder at ${w0}x$h0 (${last?.message})")
    }

    private fun run(project: Project, s: ExportSettings, out: File, listener: Listener) {
        val dur = project.durationUs
        if (dur <= 0 || project.layers.none { it.isVisual || it.type == LayerType.EFFECT }) throw RuntimeException("Nothing to export: add media or text to the timeline first")
        out.parentFile?.mkdirs()
        fun progress(f: Float, stage: String) { main.post { listener.onProgress(f.coerceIn(0f, 1f), stage) } }

        // --- make sure audio is decoded before we start
        var mixer: AudioMixer? = null
        val wantAudio = s.audio && AudioMixer(project).also { it.close() }.hasAudio()
        if (wantAudio) {
            progress(0f, "Preparing audio")
            val paths = project.media.filter { it.hasAudio && !it.missing }.map { it.path }
            for (p in paths) AudioCache.request(p)
            val limit = System.currentTimeMillis() + 180_000
            while (paths.any { !AudioCache.isReady(it) && AudioCache.isBusy(it) } && System.currentTimeMillis() < limit) {
                if (cancelled) throw Cancelled()
                Thread.sleep(100)
            }
            mixer = AudioMixer(project)
        }

        val (venc, inputSurface, size) = createVideoEncoder(s.width, s.height, s.fps, s.videoBitrate)
        val w = size[0]; val h = size[1]
        var aenc: MediaCodec? = null
        var egl: EglCore? = null
        var win: android.opengl.EGLSurface? = null
        var comp: Compositor? = null
        var muxer: MediaMuxer? = null
        val cbThread = HandlerThread("uf-export-frames").also { it.start() }
        try {
            if (wantAudio) {
                val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AudioFormatSpec.RATE, AudioFormatSpec.CHANNELS)
                af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                af.setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
                af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                aenc.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                aenc.start()
            }
            val mx = Mux(MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), wantAudio)
            muxer = mx.muxer

            egl = EglCore()
            win = egl.createWindow(inputSurface)
            egl.makeCurrent(win)
            comp = Compositor(Handler(cbThread.looper)) { Log.w("UltraflowExport", it) }
            comp.init()

            val info = MediaCodec.BufferInfo()
            fun drain(enc: MediaCodec, video: Boolean, eos: Boolean) {
                var spins = 0
                while (true) {
                    val idx = enc.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!eos) return
                        if (++spins > 1000) throw RuntimeException("Encoder did not finish")
                        if (cancelled) throw Cancelled()
                        continue
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { mx.addTrack(enc.outputFormat, video); continue }
                    if (idx < 0) continue
                    spins = 0
                    val buf = enc.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && buf != null) {
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        mx.write(video, buf, info)
                    }
                    enc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }

            val totalAudioFrames = dur * AudioFormatSpec.RATE / 1_000_000L
            var audioFed = 0L
            val block = ShortArray(1024 * 2)
            val bb = ByteBuffer.allocate(1024 * 4).order(ByteOrder.LITTLE_ENDIAN)
            var audioEosSent = false
            fun feedAudio(upToUs: Long) {
                val ae = aenc ?: return
                val mixerNow = mixer ?: return
                val target = min(totalAudioFrames, upToUs * AudioFormatSpec.RATE / 1_000_000L)
                while (audioFed < target) {
                    val idx = ae.dequeueInputBuffer(0)
                    if (idx < 0) { drain(ae, false, false); return }
                    val n = min(1024L, totalAudioFrames - audioFed).toInt()
                    mixerNow.mix(audioFed, n, block)
                    bb.clear()
                    for (i in 0 until n * 2) bb.putShort(block[i])
                    val ib = ae.getInputBuffer(idx)!!
                    ib.clear(); ib.put(bb.array(), 0, n * 4)
                    ae.queueInputBuffer(idx, 0, n * 4, audioFed * 1_000_000L / AudioFormatSpec.RATE, 0)
                    audioFed += n
                    drain(ae, false, false)
                }
                if (audioFed >= totalAudioFrames && !audioEosSent && upToUs >= dur) {
                    var idx = ae.dequeueInputBuffer(10_000)
                    var tries = 0
                    while (idx < 0 && tries++ < 200) { drain(ae, false, false); idx = ae.dequeueInputBuffer(10_000) }
                    if (idx >= 0) {
                        ae.queueInputBuffer(idx, 0, 0, totalAudioFrames * 1_000_000L / AudioFormatSpec.RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        audioEosSent = true
                    }
                }
            }

            val total = max(1, ceil(dur * s.fps / 1_000_000.0).toInt())
            for (i in 0 until total) {
                if (cancelled) throw Cancelled()
                val t = i * 1_000_000L / s.fps
                val f = comp.render(project, min(t, dur - 1), w, h, true)
                comp.blit(f, w, h)
                egl.setPresentationTime(win, t * 1000L)
                egl.swap(win)
                drain(venc, true, false)
                feedAudio(t + 700_000L)
                if (i % 2 == 0) progress(0.02f + 0.95f * i / total, "Rendering frame ${i + 1} of $total")
            }
            progress(0.97f, "Finishing")
            venc.signalEndOfInputStream()
            drain(venc, true, true)
            if (aenc != null) {
                feedAudio(dur)
                var guard = 0
                while (!audioEosSent && guard++ < 100) feedAudio(dur)
                drain(aenc, false, true)
            }
            if (!mx.started) throw RuntimeException("Encoder produced no output")
            mx.muxer.stop()
            muxer = null
            mx.muxer.release()
            progress(1f, "Done")
        } finally {
            try { comp?.release() } catch (e: Exception) { }
            try { win?.let { egl?.destroySurface(it) } } catch (e: Exception) { }
            try { egl?.release() } catch (e: Exception) { }
            try { venc.stop() } catch (e: Exception) { }
            try { venc.release() } catch (e: Exception) { }
            try { aenc?.stop() } catch (e: Exception) { }
            try { aenc?.release() } catch (e: Exception) { }
            try { inputSurface.release() } catch (e: Exception) { }
            try { muxer?.release() } catch (e: Exception) { }
            mixer?.close()
            cbThread.quitSafely()
        }
    }

    companion object {
        /** Copies the finished file into the shared Movies folder. Returns (content uri or null, human readable location). */
        fun publish(ctx: Context, file: File): Pair<Uri?, String> {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues()
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                v.put("relative_path", "Movies/Ultraflow")
                v.put("is_pending", 1)
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v)
                if (uri != null) {
                    ctx.contentResolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o, 1 shl 16) } }
                    val done = ContentValues(); done.put("is_pending", 0)
                    ctx.contentResolver.update(uri, done, null, null)
                    return uri to "Movies/Ultraflow/${file.name}"
                }
                return null to file.path
            }
            return try {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Ultraflow")
                dir.mkdirs()
                val dest = File(dir, file.name)
                file.copyTo(dest, true)
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), arrayOf("video/mp4"), null)
                null to dest.path
            } catch (e: Exception) { null to file.path }
        }
    }
}
