package app.ultraflow

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

object AudioFormatSpec {
    const val RATE = 44100
    const val CHANNELS = 2
}

/** Converts decoder output of any rate/channel layout into 44.1 kHz interleaved stereo 16-bit. */
private class StereoResampler(private val inRate: Int, private val inCh: Int, private val sink: (ShortArray, Int) -> Unit) {
    private val ratio = inRate.toDouble() / AudioFormatSpec.RATE
    private var nextPos = 0.0
    private var base = 0L
    private var prevL = 0f
    private var prevR = 0f
    private var hasPrev = false
    private val out = ShortArray(8192)
    private var outN = 0

    private fun frameL(buf: ShortArray, i: Long): Float = if (i < base) prevL else buf[((i - base).toInt()) * inCh].toFloat()
    private fun frameR(buf: ShortArray, i: Long): Float =
        if (i < base) prevR else buf[((i - base).toInt()) * inCh + (if (inCh > 1) 1 else 0)].toFloat()

    fun push(buf: ShortArray, frames: Int) {
        if (frames <= 0) return
        while (nextPos < base + frames - 1) {
            val i0 = floor(nextPos).toLong()
            val fr = (nextPos - i0).toFloat()
            if (i0 < base && !hasPrev) { nextPos += ratio; continue }
            val l = frameL(buf, i0) * (1f - fr) + frameL(buf, i0 + 1) * fr
            val r = frameR(buf, i0) * (1f - fr) + frameR(buf, i0 + 1) * fr
            out[outN++] = l.toInt().toShort()
            out[outN++] = r.toInt().toShort()
            if (outN >= out.size) { sink(out, outN); outN = 0 }
            nextPos += ratio
        }
        prevL = buf[(frames - 1) * inCh].toFloat()
        prevR = buf[(frames - 1) * inCh + (if (inCh > 1) 1 else 0)].toFloat()
        hasPrev = true
        base += frames
    }

    fun finish() { if (outN > 0) { sink(out, outN); outN = 0 } }
}

/** Decodes media audio once into a raw PCM file that preview and export both read from. */
object AudioCache {
    private lateinit var dir: File
    private val exec = Executors.newSingleThreadExecutor()
    private val inFlight = HashSet<String>()
    private val peakCache = HashMap<String, ByteArray?>()
    private val main = Handler(Looper.getMainLooper())

    fun init(ctx: Context) { if (!this::dir.isInitialized) dir = File(ctx.applicationContext.cacheDir, "audio").also { it.mkdirs() } }

    private fun keyFor(path: String): String {
        val f = File(path)
        return Integer.toHexString((path + f.length() + f.lastModified()).hashCode())
    }

    fun pcmFile(path: String): File? {
        if (!this::dir.isInitialized || path.isEmpty()) return null
        val f = File(dir, keyFor(path) + ".pcm")
        return if (f.exists()) f else null
    }

    fun isReady(path: String) = pcmFile(path) != null

    @Synchronized fun isBusy(path: String): Boolean = this::dir.isInitialized && inFlight.contains(keyFor(path))

    @Synchronized
    fun request(path: String, onDone: (() -> Unit)? = null) {
        if (!this::dir.isInitialized || path.isEmpty() || isReady(path) || !File(path).exists()) { if (isReady(path)) onDone?.let { main.post(it) }; return }
        val key = keyFor(path)
        if (!inFlight.add(key)) return
        exec.execute {
            try {
                val out = File(dir, "$key.pcm")
                val ok = decode(path, out, File(dir, "$key.pk"))
                if (!ok) File(dir, "$key.pcm").delete()
            } catch (t: Throwable) { Log.e("UltraflowAudio", "decode failed: $t") }
            synchronized(this) { inFlight.remove(key) }
            peakCache.remove(path)
            onDone?.let { main.post(it) }
        }
    }

    /** One byte (0..127) per 10 ms of audio, or null if not decoded yet. */
    fun peaks(path: String): ByteArray? {
        if (!this::dir.isInitialized) return null
        synchronized(peakCache) {
            if (peakCache.containsKey(path) && peakCache[path] != null) return peakCache[path]
            val f = File(dir, keyFor(path) + ".pk")
            val b = if (f.exists()) f.readBytes() else null
            if (b != null) peakCache[path] = b
            return b
        }
    }

    fun clear() { if (this::dir.isInitialized) dir.listFiles()?.forEach { it.delete() } }

    private fun decode(path: String, out: File, pk: File): Boolean {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        val tmp = File(out.path + ".tmp")
        try {
            ex.setDataSource(path)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { track = i; fmt = f; break }
            }
            if (track < 0 || fmt == null) return false
            ex.selectTrack(track)
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()
            val os = BufferedOutputStream(FileOutputStream(tmp), 1 shl 16)
            val peaks = java.io.ByteArrayOutputStream()
            var peakMax = 0
            var peakN = 0
            val bytes = ByteBuffer.allocate(16384 * 2).order(ByteOrder.LITTLE_ENDIAN)
            val sink = { s: ShortArray, n: Int ->
                var i = 0
                while (i < n) {
                    val chunk = min(n - i, 16384)
                    bytes.clear()
                    for (k in 0 until chunk) bytes.putShort(s[i + k])
                    os.write(bytes.array(), 0, chunk * 2)
                    for (k in 0 until chunk step 2) {
                        peakMax = max(peakMax, abs(s[i + k].toInt()))
                        if (++peakN >= 441) { peaks.write(min(127, peakMax / 256)); peakMax = 0; peakN = 0 }
                    }
                    i += chunk
                }
            }
            var rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var rs = StereoResampler(rate, ch, sink)
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var stall = 0
            var scratch = ShortArray(0)
            while (!outDone) {
                if (!inDone) {
                    val i = codec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = codec.outputFormat
                    val nr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    val nc = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (nr != rate || nc != ch) { rs.finish(); rate = nr; ch = nc; rs = StereoResampler(rate, ch, sink) }
                } else if (o >= 0) {
                    stall = 0
                    if (info.size > 0) {
                        val ob = codec.getOutputBuffer(o)!!
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val n = sb.remaining()
                        if (scratch.size < n) scratch = ShortArray(n)
                        sb.get(scratch, 0, n)
                        rs.push(scratch, n / ch)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (o == MediaCodec.INFO_TRY_AGAIN_LATER && inDone && ++stall > 400) break
            }
            rs.finish()
            os.flush(); os.close()
            FileOutputStream(pk).use { it.write(peaks.toByteArray()) }
            return tmp.renameTo(out)
        } finally {
            try { codec?.stop() } catch (e: Exception) { }
            try { codec?.release() } catch (e: Exception) { }
            ex.release()
            if (tmp.exists()) tmp.delete()
        }
    }
}

/** Mixes all audible layers of a project snapshot into 44.1 kHz stereo blocks. */
class AudioMixer(private val project: Project) {
    private class Src(val raf: RandomAccessFile, val frames: Long)
    private val srcs = HashMap<String, Src>()
    private val lastTry = HashMap<String, Long>()
    private var acc = FloatArray(0)
    private var chunk = ShortArray(0)
    private var bytes = ByteArray(0)

    fun hasAudio(): Boolean = project.layers.any { l ->
        l.visible && l.hasAudioTrack && (l.type == LayerType.AUDIO || project.mediaOf(l)?.hasAudio == true) && project.mediaOf(l)?.missing == false
    }

    private fun open(path: String): Src? {
        srcs[path]?.let { return it }
        val now = System.currentTimeMillis()
        if (now - (lastTry[path] ?: 0L) < 700) return null
        lastTry[path] = now
        val f = AudioCache.pcmFile(path) ?: return null
        val s = Src(RandomAccessFile(f, "r"), f.length() / 4)
        srcs[path] = s
        return s
    }

    private fun read(src: Src, start: Long, count: Int, dst: ShortArray) {
        java.util.Arrays.fill(dst, 0, count * 2, 0)
        val from = max(0L, start)
        val to = min(src.frames, start + count)
        if (to <= from) return
        val n = (to - from).toInt()
        if (bytes.size < n * 4) bytes = ByteArray(n * 4)
        src.raf.seek(from * 4)
        src.raf.readFully(bytes, 0, n * 4)
        val off = (from - start).toInt()
        for (i in 0 until n * 2) dst[off * 2 + i] = ((bytes[i * 2].toInt() and 0xFF) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
    }

    /** Fills [out] (interleaved stereo, frames*2 shorts) with the mix starting at [startFrame]. */
    fun mix(startFrame: Long, frames: Int, out: ShortArray) {
        if (acc.size < frames * 2) acc = FloatArray(frames * 2)
        java.util.Arrays.fill(acc, 0, frames * 2, 0f)
        val rate = AudioFormatSpec.RATE.toDouble()
        for (layer in project.layers) {
            if (!layer.visible || !layer.hasAudioTrack) continue
            val media = project.mediaOf(layer) ?: continue
            if (media.missing || (layer.type == LayerType.VIDEO && !media.hasAudio)) continue
            val ls = layer.startUs * rate / 1e6
            val le = layer.endUs * rate / 1e6
            val f0 = max(0L, Math.ceil(ls).toLong() - startFrame).toInt()
            val f1 = min(frames.toLong(), floor(le).toLong() - startFrame).toInt()
            if (f1 <= f0) continue
            val src = try { open(media.path) } catch (e: Exception) { null } ?: continue
            val srcPos0 = (layer.sourceInUs * rate / 1e6) + ((startFrame + f0) - ls) * layer.speed
            val cnt = f1 - f0
            val firstFrame = floor(srcPos0).toLong()
            val need = (cnt * layer.speed).toInt() + 3
            if (chunk.size < need * 2) chunk = ShortArray(need * 2)
            read(src, firstFrame, need, chunk)
            val v0 = layer.volume.at(((startFrame + f0) * 1e6 / rate).toLong() - layer.startUs)
            val v1 = layer.volume.at(((startFrame + f1) * 1e6 / rate).toLong() - layer.startUs)
            for (i in 0 until cnt) {
                val p = srcPos0 + i * layer.speed - firstFrame
                val i0 = p.toInt()
                val fr = (p - i0).toFloat()
                val a = i0 * 2
                val g = v0 + (v1 - v0) * (i.toFloat() / cnt)
                val l = chunk[a] * (1f - fr) + chunk[a + 2] * fr
                val r = chunk[a + 1] * (1f - fr) + chunk[a + 3] * fr
                acc[(f0 + i) * 2] += l * g
                acc[(f0 + i) * 2 + 1] += r * g
            }
        }
        for (i in 0 until frames * 2) {
            val v = acc[i]
            out[i] = (if (v > 32767f) 32767 else if (v < -32768f) -32768 else v.toInt()).toShort()
        }
    }

    fun close() { for (s in srcs.values) try { s.raf.close() } catch (e: Exception) { }; srcs.clear() }
}

/** Plays the project mix through an AudioTrack. Started and stopped in lockstep with the playhead. */
class AudioPreview {
    @Volatile private var project: Project? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    @Volatile private var startUs = 0L

    fun setProject(p: Project) { project = p }

    fun start(fromUs: Long): Boolean {
        stop()
        val p = project ?: return false
        if (!AudioMixer(p).also { it.close() }.hasAudio()) return false
        val min = AudioTrack.getMinBufferSize(AudioFormatSpec.RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioFormatSpec.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(max(min, 16384) * 2)
                .setTransferMode(AudioTrack.MODE_STREAM).build()
        } catch (e: Exception) { Log.e("UltraflowAudio", "AudioTrack failed: $e"); return false }
        track = t
        startUs = fromUs
        running = true
        val startFrame = fromUs * AudioFormatSpec.RATE / 1_000_000L
        thread = Thread({
            var mixer: AudioMixer? = null
            var mixerFor: Project? = null
            val block = ShortArray(1024 * 2)
            var frame = startFrame
            try {
                t.play()
                while (running) {
                    val cur = project ?: break
                    if (cur !== mixerFor) { mixer?.close(); mixer = AudioMixer(cur); mixerFor = cur }
                    mixer!!.mix(frame, 1024, block)
                    t.write(block, 0, block.size)
                    frame += 1024
                }
            } catch (e: Exception) { Log.e("UltraflowAudio", "playback error: $e") }
            finally { mixer?.close() }
        }, "uf-audio")
        thread!!.start()
        return true
    }

    /** Timeline position of what is currently audible, or null when audio is not running. */
    fun positionUs(): Long? {
        val t = track ?: return null
        if (!running) return null
        return startUs + (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL) * 1_000_000L / AudioFormatSpec.RATE
    }

    fun stop() {
        running = false
        thread?.let { try { it.join(800) } catch (e: InterruptedException) { } }
        thread = null
        track?.let { try { it.pause(); it.flush(); it.release() } catch (e: Exception) { } }
        track = null
    }
}
