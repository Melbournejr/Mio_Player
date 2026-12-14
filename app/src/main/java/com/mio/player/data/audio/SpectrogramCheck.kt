package com.mio.player.data.audio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.mio.player.data.model.AudioFormat
import com.mio.player.data.model.Track
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * v1.1.57 — whole-song spectrogram check ("kiểm tra quang phổ").
 *
 * Decodes the file once (MediaCodec for PCM formats, FFmpegKit for
 * DSD), runs an STFT while decoding, renders a spectrogram bitmap
 * (time x log-frequency, inferno colours) and estimates the real
 * spectral cutoff from the average spectrum, so a fake lossless /
 * upconverted file shows its cliff (e.g. hard cut at ~16 kHz).
 * Results are cached in cacheDir/spectrogram.
 */
object SpectrogramCheck {
    private const val TAG = "MioSpectrogram"
    private const val FFT_SIZE = 4096
    private const val HOP = 1024
    private const val BANDS = 72
    private const val TARGET_COLUMNS = 720
    private const val F_MIN = 30.0
    private const val F_MAX = 20000.0

    data class Result(val imageFile: File, val verdict: String, val cutoffHz: Int)

    private fun cacheDir(context: Context) = File(context.cacheDir, "spectrogram").apply { mkdirs() }
    private fun key(track: Track) = "${track.id}-${track.durationMs}"

    fun cached(context: Context, track: Track): Result? {
        val dir = cacheDir(context)
        val img = File(dir, "${key(track)}.png")
        val txt = File(dir, "${key(track)}.txt")
        if (!img.exists() || !txt.exists()) return null
        val lines = runCatching { txt.readLines() }.getOrNull() ?: return null
        if (lines.size < 2) return null
        return Result(img, lines.drop(1).joinToString("\n"), lines[0].toIntOrNull() ?: 0)
    }

    /** Blocking; call on IO. [onProgress] receives 0..100. */
    fun analyze(context: Context, track: Track, onProgress: (Int) -> Unit): Result? {
        cached(context, track)?.let { onProgress(100); return it }
        val analyzer = Analyzer(track.durationMs)
        val ok = try {
            if (track.format == AudioFormat.DSD) decodeWithFfmpeg(context, track, analyzer, onProgress)
            else decodeWithMediaCodec(context, track, analyzer, onProgress) ||
                decodeWithFfmpeg(context, track, analyzer, onProgress)
        } catch (e: Exception) {
            Log.w(TAG, "analyze failed", e); false
        }
        if (!ok || analyzer.columns == 0) return null
        onProgress(98)
        val cutoff = analyzer.cutoffHz()
        val verdict = verdictText(track, cutoff)
        val dir = cacheDir(context)
        val img = File(dir, "${key(track)}.png")
        val bmp = analyzer.render(track)
        FileOutputStream(img).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "${key(track)}.txt").writeText("$cutoff\n$verdict")
        onProgress(100)
        return Result(img, verdict, cutoff)
    }

    private fun verdictText(track: Track, cutoffHz: Int): String {
        val khz = String.format(java.util.Locale.US, "%.1f", cutoffHz / 1000.0)
        val base = "Phổ thật kéo tới khoảng $khz kHz."
        return when {
            cutoffHz >= 19000 -> "$base Không thấy vách cắt sớm — file giữ được dải cao đầy đủ, không giống hàng upconvert từ MP3 thấp."
            cutoffHz >= 17000 -> "$base Dải cao bị cắt nhẹ ở vùng này, thường gặp ở MP3 256–320 kbps hoặc master gốc vốn ít treble."
            track.format == AudioFormat.MP3 && track.bitrateKbps in 1..160 ->
                "$base Vách cắt quanh 16 kHz là bình thường với MP3 ${track.bitrateKbps} kbps."
            else -> "$base Vách cắt sớm kiểu này là dấu hiệu file nguồn bị nén mất dữ liệu (MP3 thấp) rồi đóng gói lại — nghi upconvert."
        }
    }

    // ---------- decoding ----------

    private fun decodeWithMediaCodec(context: Context, track: Track, analyzer: Analyzer, onProgress: (Int) -> Unit): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, track.uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { trackIndex = i; format = f; break }
            }
            if (trackIndex < 0 || format == null) return false
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return false
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            analyzer.setSampleRate(sampleRate)
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buf = codec.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex >= 0 -> {
                        val buf = codec.getOutputBuffer(outIndex)!!
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        analyzer.feedPcm(buf, channels, pcmEncoding)
                        if (track.durationMs > 0) {
                            val pct = (info.presentationTimeUs / 1000 * 95 / track.durationMs).toInt()
                            onProgress(pct.coerceIn(0, 95))
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                }
            }
            codec.stop(); codec.release()
            analyzer.finish()
            return analyzer.columns > 0
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec decode failed", e)
            return false
        } finally {
            extractor.release()
        }
    }

    private fun decodeWithFfmpeg(context: Context, track: Track, analyzer: Analyzer, onProgress: (Int) -> Unit): Boolean {
        val dir = cacheDir(context)
        var inputFile: File? = null
        var copiedInput: File? = null
        val raw = File(dir, "tmp-${key(track)}.f32")
        try {
            val direct = File(track.path)
            inputFile = if (direct.exists() && direct.canRead()) direct else {
                copiedInput = File(dir, "tmp-input-${key(track)}")
                context.contentResolver.openInputStream(track.uri)?.use { input ->
                    FileOutputStream(copiedInput).use { input.copyTo(it) }
                } ?: return false
                copiedInput
            }
            // Decode to mono float32 at 44.1 kHz: enough to see the
            // audible-band cutoff, small temp file, deleted after.
            val cmd = "-y -i \"${inputFile.absolutePath}\" -vn -ac 1 -ar 44100 -f f32le \"${raw.absolutePath}\""
            val session = FFmpegKit.execute(cmd)
            if (!ReturnCode.isSuccess(session.returnCode) || !raw.exists() || raw.length() < 4096) return false
            analyzer.setSampleRate(44100)
            raw.inputStream().buffered().use { stream ->
                val bytes = ByteArray(64 * 1024)
                val total = raw.length().coerceAtLeast(1)
                var readTotal = 0L
                while (true) {
                    val n = stream.read(bytes)
                    if (n < 0) break
                    analyzer.feedFloatBytes(bytes, n)
                    readTotal += n
                    onProgress((readTotal * 95 / total).toInt().coerceIn(0, 95))
                }
            }
            analyzer.finish()
            return analyzer.columns > 0
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg decode failed", e)
            return false
        } finally {
            raw.delete(); copiedInput?.delete()
        }
    }

    // ---------- STFT analysis ----------

    private class Analyzer(durationMs: Long) {
        private var sampleRate = 44100
        private var decimate = 1
        private val ring = FloatArray(FFT_SIZE)
        private var ringPos = 0
        private var sinceHop = 0
        private var sampleCounter = 0L
        private val window = FloatArray(FFT_SIZE) { (0.5 - 0.5 * cos(2 * PI * it / (FFT_SIZE - 1))).toFloat() }
        private val re = FloatArray(FFT_SIZE)
        private val im = FloatArray(FFT_SIZE)
        private val bandEdges = DoubleArray(BANDS + 1) { F_MIN * (F_MAX / F_MIN).pow(it.toDouble() / BANDS) }
        // columns of band levels in dB (max-pooled groups of frames)
        private val columnData = ArrayList<FloatArray>()
        private var groupAcc = FloatArray(BANDS) { -120f }
        private var groupCount = 0
        private val groupSize: Int
        private val avgPower = DoubleArray(FFT_SIZE / 2)
        private var avgFrames = 0L
        val columns: Int get() = columnData.size

        init {
            val estFrames = if (durationMs > 0) (durationMs / 1000.0 * 44100 / HOP).toInt() else TARGET_COLUMNS
            groupSize = max(1, estFrames / TARGET_COLUMNS)
        }

        fun setSampleRate(sr: Int) {
            sampleRate = sr
            decimate = max(1, sr / 44100)
        }

        private fun feedSample(s: Float) {
            if (decimate > 1 && (sampleCounter++ % decimate) != 0L) return
            ring[ringPos] = s
            ringPos = (ringPos + 1) % FFT_SIZE
            if (++sinceHop >= HOP) { sinceHop = 0; processFrame() }
        }

        fun feedPcm(buf: java.nio.ByteBuffer, channels: Int, encoding: Int) {
            buf.order(java.nio.ByteOrder.nativeOrder())
            when (encoding) {
                android.media.AudioFormat.ENCODING_PCM_FLOAT -> {
                    val fb = buf.asFloatBuffer()
                    while (fb.remaining() >= channels) {
                        var sum = 0f; repeat(channels) { sum += fb.get() }
                        feedSample(sum / channels)
                    }
                }
                android.media.AudioFormat.ENCODING_PCM_32BIT -> {
                    val ib = buf.asIntBuffer()
                    while (ib.remaining() >= channels) {
                        var sum = 0.0; repeat(channels) { sum += ib.get() / 2147483648.0 }
                        feedSample((sum / channels).toFloat())
                    }
                }
                else -> { // PCM 16-bit (default)
                    val sb = buf.asShortBuffer()
                    while (sb.remaining() >= channels) {
                        var sum = 0f; repeat(channels) { sum += sb.get() / 32768f }
                        feedSample(sum / channels)
                    }
                }
            }
        }

        fun feedFloatBytes(bytes: ByteArray, length: Int) {
            val buf = java.nio.ByteBuffer.wrap(bytes, 0, length).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            while (buf.hasRemaining()) feedSample(buf.get())
        }

        private fun processFrame() {
            for (i in 0 until FFT_SIZE) {
                re[i] = ring[(ringPos + i) % FFT_SIZE] * window[i]
                im[i] = 0f
            }
            fft(re, im)
            val effRate = sampleRate.toDouble() / decimate
            val binHz = effRate / FFT_SIZE
            val bandMax = FloatArray(BANDS) { -120f }
            for (bin in 1 until FFT_SIZE / 2) {
                val power = (re[bin] * re[bin] + im[bin] * im[bin]).toDouble()
                avgPower[bin] += power
                val freq = bin * binHz
                if (freq < F_MIN || freq > F_MAX) continue
                val band = (log10(freq / F_MIN) / log10(F_MAX / F_MIN) * BANDS).toInt().coerceIn(0, BANDS - 1)
                val db = (10 * log10(power + 1e-12)).toFloat()
                if (db > bandMax[band]) bandMax[band] = db
            }
            avgFrames++
            for (b in 0 until BANDS) if (bandMax[b] > groupAcc[b]) groupAcc[b] = bandMax[b]
            if (++groupCount >= groupSize) {
                columnData.add(groupAcc)
                groupAcc = FloatArray(BANDS) { -120f }
                groupCount = 0
            }
        }

        fun finish() {
            if (groupCount > 0) { columnData.add(groupAcc); groupCount = 0 }
        }

        fun cutoffHz(): Int {
            if (avgFrames == 0L) return 0
            val effRate = sampleRate.toDouble() / decimate
            val binHz = effRate / FFT_SIZE
            var peak = 0.0
            for (bin in 1 until FFT_SIZE / 2) if (avgPower[bin] > peak) peak = avgPower[bin]
            if (peak <= 0) return 0
            // Highest frequency whose smoothed average level stays
            // within 72 dB of the spectral peak.
            var cutoff = 0
            val smooth = 9
            for (bin in smooth until FFT_SIZE / 2 - smooth) {
                var sum = 0.0
                for (k in -smooth..smooth) sum += avgPower[bin + k]
                val db = 10 * log10(sum / (2 * smooth + 1) / peak + 1e-12)
                if (db > -72) cutoff = (bin * binHz).toInt()
            }
            return min(cutoff, (effRate / 2).toInt())
        }

        fun render(track: Track): Bitmap {
            val w = 1080; val h = 620
            val left = 92; val right = 24; val top = 24; val bottom = 56
            val plotW = w - left - right; val plotH = h - top - bottom
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(0xFF07181D.toInt())
            // global level reference: 99.5th percentile of column maxima
            val all = columnData.flatMap { it.asIterable() }.sorted()
            val ref = if (all.isEmpty()) 0f else all[(all.size * 0.995).toInt().coerceIn(0, all.size - 1)]
            val paint = Paint()
            val cols = columnData.size.coerceAtLeast(1)
            val colW = plotW.toFloat() / cols
            val rowH = plotH.toFloat() / BANDS
            for (c in 0 until cols) {
                val column = columnData[c]
                val x0 = left + c * colW
                for (b in 0 until BANDS) {
                    val v = ((column[b] - (ref - 78f)) / 78f).coerceIn(0f, 1f).pow(1.35f)
                    paint.color = inferno(v)
                    val y1 = top + plotH - b * rowH
                    canvas.drawRect(x0, y1 - rowH - 0.5f, x0 + colW + 0.5f, y1, paint)
                }
            }
            // axes
            val label = Paint().apply { color = 0xFF9FB8BE.toInt(); textSize = 26f; isAntiAlias = true }
            val grid = Paint().apply { color = 0x33FFFFFF; strokeWidth = 1f }
            for (freq in listOf(100.0, 250.0, 1000.0, 4000.0, 10000.0, 20000.0)) {
                val frac = log10(freq / F_MIN) / log10(F_MAX / F_MIN)
                val y = (top + plotH - frac * plotH).toFloat()
                canvas.drawLine(left.toFloat(), y, (left + plotW).toFloat(), y, grid)
                val text = if (freq >= 1000) "${(freq / 1000).toInt()}k" else "${freq.toInt()}"
                canvas.drawText(text, 18f, y + 9f, label)
            }
            val durSec = track.durationMs / 1000
            for (i in 0..4) {
                val x = left + plotW * i / 4f
                val sec = durSec * i / 4
                canvas.drawText("${sec / 60}:${String.format("%02d", sec % 60)}", x - 22f, (h - 18).toFloat(), label)
            }
            return bmp
        }

        private fun inferno(v: Float): Int {
            // black -> purple -> magenta -> orange -> yellow-white
            val stops = arrayOf(
                intArrayOf(0, 0, 4), intArrayOf(40, 11, 84), intArrayOf(101, 21, 110),
                intArrayOf(187, 55, 84), intArrayOf(249, 142, 9), intArrayOf(252, 255, 164)
            )
            val scaled = v.coerceIn(0f, 1f) * (stops.size - 1)
            val i = min(scaled.toInt(), stops.size - 2)
            val f = scaled - i
            val r = (stops[i][0] + (stops[i + 1][0] - stops[i][0]) * f).toInt()
            val g = (stops[i][1] + (stops[i + 1][1] - stops[i][1]) * f).toInt()
            val b = (stops[i][2] + (stops[i + 1][2] - stops[i][2]) * f).toInt()
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        private fun fft(re: FloatArray, im: FloatArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    var tmp = re[i]; re[i] = re[j]; re[j] = tmp
                    tmp = im[i]; im[i] = im[j]; im[j] = tmp
                }
            }
            var len = 2
            while (len <= n) {
                val ang = -2 * PI / len
                val wRe = cos(ang).toFloat(); val wIm = sin(ang).toFloat()
                var i = 0
                while (i < n) {
                    var curRe = 1f; var curIm = 0f
                    for (k in 0 until len / 2) {
                        val uRe = re[i + k]; val uIm = im[i + k]
                        val vRe = re[i + k + len / 2] * curRe - im[i + k + len / 2] * curIm
                        val vIm = re[i + k + len / 2] * curIm + im[i + k + len / 2] * curRe
                        re[i + k] = uRe + vRe; im[i + k] = uIm + vIm
                        re[i + k + len / 2] = uRe - vRe; im[i + k + len / 2] = uIm - vIm
                        val nextRe = curRe * wRe - curIm * wIm
                        curIm = curRe * wIm + curIm * wRe
                        curRe = nextRe
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
