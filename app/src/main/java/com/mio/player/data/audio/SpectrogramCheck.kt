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
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Whole-song audio analysis ("phân tích âm thanh"), Poweramp-style.
 *
 * v1.1.57: spectrogram + cutoff verdict at 44.1 kHz.
 * v1.1.58: native-rate scan (DSD decoded at 176.4 kHz so the
 * spectrogram shows the ultrasonic noise shelf, hi-res PCM kept at
 * its own rate), 96 log bands, and a measurement table: peak /
 * true peak, RMS, DR, integrated LUFS (K-weighted, gated),
 * channel balance + correlation, side/mid, band energies,
 * head/tail silence, DC offset and a suggested gain.
 * Results are cached in cacheDir/spectrogram (v2 keys).
 */
object SpectrogramCheck {
    private const val TAG = "MioSpectrogram"
    private const val BANDS = 96
    private const val TARGET_COLUMNS = 720
    private const val F_MIN = 30.0

    data class Result(val imageFile: File, val verdict: String, val cutoffHz: Int, val metrics: List<Pair<String, String>>)

    private fun cacheDir(context: Context) = File(context.cacheDir, "spectrogram").apply { mkdirs() }
    private fun key(track: Track) = "v3-${track.id}-${track.durationMs}"

    fun cached(context: Context, track: Track): Result? {
        val dir = cacheDir(context)
        val img = File(dir, "${key(track)}.png")
        val txt = File(dir, "${key(track)}.txt")
        if (!img.exists() || !txt.exists()) return null
        val lines = runCatching { txt.readLines() }.getOrNull() ?: return null
        if (lines.size < 2) return null
        val verdict = lines[1]
        val metrics = lines.drop(2).mapNotNull {
            val i = it.indexOf('\t')
            if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
        }
        return Result(img, verdict, lines[0].toIntOrNull() ?: 0, metrics)
    }

    /** Blocking; call on IO. [onProgress] receives 0..100. */
    fun analyze(context: Context, track: Track, onProgress: (Int) -> Unit): Result? {
        cached(context, track)?.let { onProgress(100); return it }
        // v1.1.59 — each decoder gets a FRESH analyzer: if MediaCodec
        // dies mid-scan, its partial data must not be added on top of
        // the FFmpeg rescan (double-counted metrics).
        var analyzer = Analyzer(track.durationMs)
        val ok = try {
            if (track.format == AudioFormat.DSD) decodeWithFfmpeg(context, track, analyzer, onProgress)
            else if (decodeWithMediaCodec(context, track, analyzer, onProgress)) true
            else {
                analyzer = Analyzer(track.durationMs)
                decodeWithFfmpeg(context, track, analyzer, onProgress)
            }
        } catch (e: Exception) {
            Log.w(TAG, "analyze failed", e); false
        }
        if (!ok || analyzer.columns == 0) return null
        onProgress(98)
        val cutoff = analyzer.cutoffHz()
        val verdict = verdictText(track, cutoff, analyzer)
        val metrics = analyzer.metrics(track, cutoff)
        val dir = cacheDir(context)
        val img = File(dir, "${key(track)}.png")
        val bmp = analyzer.render(track)
        FileOutputStream(img).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(dir, "${key(track)}.txt").writeText(
            buildString {
                appendLine(cutoff)
                appendLine(verdict)
                metrics.forEach { appendLine("${it.first}\t${it.second}") }
            }
        )
        onProgress(100)
        return Result(img, verdict, cutoff, metrics)
    }

    private fun verdictText(track: Track, cutoffHz: Int, analyzer: Analyzer): String {
        val khz = String.format(Locale.US, "%.1f", cutoffHz / 1000.0)
        val base = "Phổ nhạc thật kéo tới khoảng $khz kHz."
        // v1.1.59 — verdict from the SHAPE, not one number. Genuine
        // DSD also has a loud ultrasonic noise shelf, so shelf energy
        // alone proves nothing (the v1.1.58 mistake). A PCM->DSD
        // conversion shows three things together: music stops at the
        // PCM Nyquist wall (~22,05 kHz for 44,1 kHz), an empty gap
        // above it, then the DSD noise shelf higher up.
        val gap = analyzer.bandEnergyDb(24000.0, 60000.0)
        val shelf = analyzer.bandEnergyDb(60000.0, Double.MAX_VALUE)
        val wallAtPcmNyquist = cutoffHz in 19000..23500
        return when {
            track.format == AudioFormat.DSD && wallAtPcmNyquist && gap < -40 && shelf > gap + 15 ->
                "$base Nhạc dừng đúng vách ~22 kHz, phía trên là khoảng trống rồi mới tới dải nhiễu siêu âm của DSD — dấu hiệu nguồn gốc là PCM 44,1/48 kHz chuyển sang DSD, không phải DSD thu gốc."
            track.format == AudioFormat.DSD && wallAtPcmNyquist && gap < -40 ->
                "$base Nhạc dừng đúng vách ~22 kHz và phía trên gần như trống — dấu hiệu nguồn gốc là PCM 44,1/48 kHz chuyển sang DSD."
            track.format == AudioFormat.DSD ->
                "$base Không thấy vách cắt cứng quanh 22 kHz kèm khoảng trống phía trên, nên chưa có dấu hiệu file này là PCM chuyển đổi; dải nhiễu siêu âm ở trên cùng là đặc trưng bình thường của DSD."
            cutoffHz >= 19000 && track.sampleRateHz <= 48000 ->
                "$base Không thấy vách cắt sớm — file giữ được dải cao đầy đủ, không giống hàng upconvert từ MP3 thấp."
            cutoffHz >= 19000 ->
                "$base File hi-res nhưng nhạc thật chỉ tới vùng này, phía trên gần như trống — nghi nguồn gốc là bản 44,1/48 kHz nâng tần số (upconvert)."
            cutoffHz >= 17000 -> "$base Dải cao bị cắt nhẹ ở vùng này, thường gặp ở MP3 256–320 kbps hoặc master gốc vốn ít treble."
            track.format == AudioFormat.MP3 && track.bitrateKbps in 1..160 ->
                "$base Vách cắt quanh 16 kHz là bình thường với MP3 ${track.bitrateKbps} kbps."
            else -> "$base Vách cắt sớm kiểu này là dấu hiệu file nguồn bị nén mất dữ liệu (MP3 thấp) rồi đóng gói lại — nghi upconvert."
        }
    }

    internal fun fmt(v: Double, digits: Int = 1): String =
        String.format(Locale.US, "%.${digits}f", v).replace('.', ',')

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
        var copiedInput: File? = null
        try {
            val direct = File(track.path)
            val inputFile = if (direct.exists() && direct.canRead()) direct else {
                copiedInput = File(dir, "tmp-input-${key(track)}")
                context.contentResolver.openInputStream(track.uri)?.use { input ->
                    FileOutputStream(copiedInput).use { input.copyTo(it) }
                } ?: return false
                copiedInput
            }
            // v1.1.59 — DSD scanned at 352.8 kHz (spectrogram to
            // ~169 kHz, like Poweramp's 200 kHz view): at 176.4 kHz
            // FFmpeg's DSD->PCM lowpass ate the ultrasonic noise
            // shelf, so the plot looked nothing like Poweramp's.
            // Hi-res PCM keeps its own rate capped at 192 kHz.
            val targetRate = when {
                track.format == AudioFormat.DSD -> 352800
                track.sampleRateHz > 48000 -> min(track.sampleRateHz, 192000)
                else -> 44100
            }
            analyzer.setSampleRate(targetRate)
            // Decode in chunks so the temp file stays small (stereo
            // f32 at 352.8 kHz is ~2.8 MB/s).
            val chunkSec = if (targetRate > 192000) 10 else 20
            val totalSec = max(1, (track.durationMs / 1000).toInt())
            var startSec = 0
            var any = false
            while (startSec < totalSec) {
                val raw = File(dir, "tmp-chunk.f32")
                val cmd = "-y -ss $startSec -t $chunkSec -i \"${inputFile.absolutePath}\" -vn -ac 2 -ar $targetRate -f f32le \"${raw.absolutePath}\""
                val session = FFmpegKit.execute(cmd)
                if (ReturnCode.isSuccess(session.returnCode) && raw.exists() && raw.length() >= 4096) {
                    any = true
                    raw.inputStream().buffered().use { stream ->
                        val bytes = ByteArray(256 * 1024)
                        while (true) {
                            val n = stream.read(bytes)
                            if (n < 0) break
                            analyzer.feedFloatStereoBytes(bytes, n)
                        }
                    }
                }
                raw.delete()
                startSec += chunkSec
                onProgress((startSec * 95 / totalSec).coerceIn(0, 95))
            }
            analyzer.finish()
            return any && analyzer.columns > 0
        } catch (e: Exception) {
            Log.w(TAG, "FFmpeg decode failed", e)
            return false
        } finally {
            copiedInput?.delete()
        }
    }

    // ---------- analysis ----------

    private class Analyzer(durationMs: Long) {
        private var sampleRate = 44100
        private var fftSize = 4096
        private var hop = 1024
        private var fMax = 20000.0
        private var ring = FloatArray(4096)
        private var ringPos = 0
        private var sinceHop = 0
        private var window = FloatArray(4096)
        private var re = FloatArray(4096)
        private var im = FloatArray(4096)
        private val columnData = ArrayList<FloatArray>()
        private var groupAcc = FloatArray(BANDS) { -120f }
        private var groupCount = 0
        private var groupSize = 1
        private var avgPower = DoubleArray(2048)
        private var binBand = IntArray(2048) { -1 }
        private var avgFrames = 0L
        private val durationSec = max(1.0, durationMs / 1000.0)
        val columns: Int get() = columnData.size

        // stereo statistics
        private var frames = 0L
        private var sumL = 0.0; private var sumR = 0.0
        private var sumL2 = 0.0; private var sumR2 = 0.0; private var sumLR = 0.0
        private var peakL = 0.0; private var peakR = 0.0
        private var peakAtSec = 0.0
        private var truePeak = 0.0
        private var prevL = FloatArray(3); private var prevR = FloatArray(3)
        // 100 ms block RMS for silence + DR + LUFS gating
        private val blockRms = ArrayList<Double>()
        private var blockAcc = 0.0; private var blockCount = 0
        private val lufsBlocks = ArrayList<Double>()
        private var lufsAcc = 0.0; private var lufsCount = 0
        private var kShelfL = Biquad(); private var kShelfR = Biquad()
        private var kHpL = Biquad(); private var kHpR = Biquad()

        fun setSampleRate(sr: Int) {
            sampleRate = sr
            // v1.1.61 — scan speed: 32k FFT every 8k samples at
            // 352,8 kHz took minutes on the user's phone. Columns
            // are grouped to ~720 anyway, so 16k FFT with hop = FFT/2
            // at high rates loses nothing visible and is ~4x faster.
            fftSize = when {
                sr >= 160000 -> 16384
                sr >= 80000 -> 8192
                else -> 4096
            }
            hop = if (sr >= 160000) fftSize / 2 else fftSize / 4
            fMax = min(200000.0, sr / 2.0 * 0.96)
            ring = FloatArray(fftSize); ringPos = 0; sinceHop = 0
            window = FloatArray(fftSize) { (0.5 - 0.5 * cos(2 * PI * it / (fftSize - 1))).toFloat() }
            re = FloatArray(fftSize); im = FloatArray(fftSize)
            avgPower = DoubleArray(fftSize / 2)
            // v1.1.61 — bin->band lookup table (was log10 per bin per frame).
            val binHz0 = sr.toDouble() / fftSize
            val logRange0 = log10(fMax / F_MIN)
            binBand = IntArray(fftSize / 2) { bin ->
                val freq = bin * binHz0
                if (freq < F_MIN || freq > fMax) -1
                else (log10(freq / F_MIN) / logRange0 * BANDS).toInt().coerceIn(0, BANDS - 1)
            }
            val estFrames = (durationSec * sr / hop).toInt()
            groupSize = max(1, estFrames / TARGET_COLUMNS)
            // K-weighting (ITU-R BS.1770): high shelf + high pass.
            kShelfL = Biquad.shelf(sr); kShelfR = Biquad.shelf(sr)
            kHpL = Biquad.highPass(sr); kHpR = Biquad.highPass(sr)
        }

        private fun feedFrame(l: Float, r: Float) {
            frames++
            sumL += l; sumR += r
            sumL2 += l.toDouble() * l; sumR2 += r.toDouble() * r; sumLR += l.toDouble() * r
            val al = abs(l.toDouble()); val ar = abs(r.toDouble())
            if (al > peakL) peakL = al
            if (ar > peakR) peakR = ar
            if (max(al, ar) >= max(peakL, peakR)) peakAtSec = frames.toDouble() / sampleRate
            truePeak = max(truePeak, interpPeak(prevL, l))
            truePeak = max(truePeak, interpPeak(prevR, r))
            prevL = floatArrayOf(prevL[1], prevL[2], l)
            prevR = floatArrayOf(prevR[1], prevR[2], r)
            // blocks
            blockAcc += (l.toDouble() * l + r.toDouble() * r) / 2
            if (++blockCount >= sampleRate / 10) {
                blockRms.add(sqrt(blockAcc / blockCount)); blockAcc = 0.0; blockCount = 0
            }
            val kl = kHpL.process(kShelfL.process(l.toDouble()))
            val kr = kHpR.process(kShelfR.process(r.toDouble()))
            lufsAcc += kl * kl + kr * kr
            if (++lufsCount >= sampleRate * 2 / 5) { // 400 ms blocks
                lufsBlocks.add(lufsAcc / lufsCount); lufsAcc = 0.0; lufsCount = 0
            }
            // STFT on mono mix
            ring[ringPos] = (l + r) / 2f
            ringPos = (ringPos + 1) % fftSize
            if (++sinceHop >= hop) { sinceHop = 0; processFrame() }
        }

        private fun interpPeak(prev: FloatArray, cur: Float): Double {
            // Catmull-Rom 4x oversampling approximation of true peak.
            val p0 = prev[0].toDouble(); val p1 = prev[1].toDouble()
            val p2 = prev[2].toDouble(); val p3 = cur.toDouble()
            var m = abs(p2)
            for (i in 1..3) {
                val t = i / 4.0
                val v = 0.5 * ((2 * p1) + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t * t +
                    (-p0 + 3 * p1 - 3 * p2 + p3) * t * t * t)
                m = max(m, abs(v))
            }
            return m
        }

        fun feedPcm(buf: java.nio.ByteBuffer, channels: Int, encoding: Int) {
            buf.order(java.nio.ByteOrder.nativeOrder())
            when (encoding) {
                android.media.AudioFormat.ENCODING_PCM_FLOAT -> {
                    val fb = buf.asFloatBuffer()
                    while (fb.remaining() >= channels) {
                        val l = fb.get(); val r = if (channels > 1) fb.get() else l
                        repeat(channels - 2) { fb.get() }
                        feedFrame(l, r)
                    }
                }
                android.media.AudioFormat.ENCODING_PCM_32BIT -> {
                    val ib = buf.asIntBuffer()
                    while (ib.remaining() >= channels) {
                        val l = ib.get() / 2147483648f
                        val r = if (channels > 1) ib.get() / 2147483648f else l
                        repeat(channels - 2) { ib.get() }
                        feedFrame(l, r)
                    }
                }
                else -> {
                    val sb = buf.asShortBuffer()
                    while (sb.remaining() >= channels) {
                        val l = sb.get() / 32768f
                        val r = if (channels > 1) sb.get() / 32768f else l
                        repeat(channels - 2) { sb.get() }
                        feedFrame(l, r)
                    }
                }
            }
        }

        fun feedFloatStereoBytes(bytes: ByteArray, length: Int) {
            val buf = java.nio.ByteBuffer.wrap(bytes, 0, length)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            while (buf.remaining() >= 2) feedFrame(buf.get(), buf.get())
        }

        private fun processFrame() {
            for (i in 0 until fftSize) {
                re[i] = ring[(ringPos + i) % fftSize] * window[i]
                im[i] = 0f
            }
            fft(re, im)
            val bandMax = FloatArray(BANDS) { -120f }
            for (bin in 1 until fftSize / 2) {
                val power = (re[bin] * re[bin] + im[bin] * im[bin]).toDouble()
                avgPower[bin] += power
                val band = binBand[bin]
                if (band < 0) continue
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
            if (blockCount > 0) { blockRms.add(sqrt(blockAcc / blockCount)); blockCount = 0 }
        }

        fun cutoffHz(): Int {
            if (avgFrames == 0L) return 0
            val binHz = sampleRate.toDouble() / fftSize
            var peak = 0.0
            for (bin in 1 until fftSize / 2) {
                if (bin * binHz > 20000) break
                if (avgPower[bin] > peak) peak = avgPower[bin]
            }
            if (peak <= 0) return 0
            var cutoff = 0
            val smooth = 9
            for (bin in smooth until fftSize / 2 - smooth) {
                if (bin * binHz > 22000) break
                var sum = 0.0
                for (k in -smooth..smooth) sum += avgPower[bin + k]
                val db = 10 * log10(sum / (2 * smooth + 1) / peak + 1e-12)
                if (db > -72) cutoff = (bin * binHz).toInt()
            }
            return min(cutoff, 22050)
        }

        /** Energy of [fromHz, toHz) relative to total, in dB. */
        fun bandEnergyDb(fromHz: Double, toHz: Double): Double {
            val binHz = sampleRate.toDouble() / fftSize
            var total = 0.0; var part = 0.0
            for (bin in 1 until fftSize / 2) {
                total += avgPower[bin]
                val f = bin * binHz
                if (f >= fromHz && f < toHz) part += avgPower[bin]
            }
            if (total <= 0 || part <= 0) return -120.0
            return 10 * log10(part / total)
        }

        private fun db(v: Double) = 20 * log10(max(v, 1e-9))
        private fun timeStr(sec: Double) = "${(sec / 60).toInt()}:${String.format(Locale.US, "%04.1f", sec % 60)}"

        fun metrics(track: Track, cutoffHz: Int): List<Pair<String, String>> {
            val n = max(1L, frames).toDouble()
            val rmsL = sqrt(sumL2 / n); val rmsR = sqrt(sumR2 / n)
            val rms = sqrt((sumL2 + sumR2) / (2 * n))
            val peak = max(peakL, peakR)
            val balance = db(rmsR) - db(rmsL)
            val corr = if (sumL2 > 0 && sumR2 > 0) sumLR / sqrt(sumL2 * sumR2) else 0.0
            val midE = (sumL2 + sumR2 + 2 * sumLR) / 4
            val sideE = (sumL2 + sumR2 - 2 * sumLR) / 4
            val sideMid = if (midE > 0) 10 * log10(max(sideE, 1e-12) / midE) else -120.0
            val dc = (sumL + sumR) / (2 * n) * 100
            // silence head/tail at -60 dBFS block threshold
            var head = 0; while (head < blockRms.size && db(blockRms[head]) < -60) head++
            var tail = 0; while (tail < blockRms.size && db(blockRms[blockRms.size - 1 - tail]) < -60) tail++
            // DR: peak vs RMS of loudest 20% of 100 ms blocks (approx TT DR)
            val sortedBlocks = blockRms.sortedDescending()
            val loudCount = max(1, sortedBlocks.size / 5)
            val loudRms = sqrt(sortedBlocks.take(loudCount).sumOf { it * it } / loudCount)
            val dr = db(peak) - db(loudRms)
            // Integrated LUFS with absolute + relative gating (simplified)
            val lufs = integratedLufs()
            val suggestedGain = -18.0 - lufs
            val headroom = -db(truePeak)
            val out = ArrayList<Pair<String, String>>()
            out += "Điểm cắt phổ" to "${fmt(cutoffHz / 1000.0)} kHz"
            out += "Đỉnh" to "${fmt(db(peak), 2)} dBFS tại ${timeStr(peakAtSec)}"
            out += "Đỉnh thực" to "${fmt(db(truePeak), 2)} dBTP"
            out += "RMS" to "${fmt(db(rms))} dBFS"
            out += "Dải động" to "DR${dr.toInt()}"
            out += "Độ to" to "${fmt(lufs)} LUFS"
            out += "Khuếch đại đề xuất" to "${if (suggestedGain >= 0) "+" else ""}${fmt(suggestedGain, 2)} dB"
            out += "Khoảng dự trữ" to "${if (headroom >= 0) "+" else ""}${fmt(headroom, 2)} dB"
            out += "Cân bằng kênh" to when {
                abs(balance) < 0.1 -> "Giữa"
                balance > 0 -> "Phải +${fmt(balance, 2)} dB"
                else -> "Trái +${fmt(-balance, 2)} dB"
            }
            out += "Tương quan stereo" to fmt(corr, 2)
            out += "Side/Mid" to "${fmt(sideMid)} dB"
            out += "Theo kênh" to "L: đỉnh ${fmt(db(peakL))}, RMS ${fmt(db(rmsL))} dBFS · R: đỉnh ${fmt(db(peakR))}, RMS ${fmt(db(rmsR))} dBFS"
            out += "Hạ âm (<60 Hz)" to "${fmt(bandEnergyDb(0.0, 60.0))} dB"
            out += "Bass (60–250 Hz)" to "${fmt(bandEnergyDb(60.0, 250.0))} dB"
            out += "Mid (250 Hz–4 kHz)" to "${fmt(bandEnergyDb(250.0, 4000.0))} dB"
            out += "Treble (4–20 kHz)" to "${fmt(bandEnergyDb(4000.0, 20000.0))} dB"
            if (sampleRate > 48000) out += "Siêu âm (>20 kHz)" to "${fmt(bandEnergyDb(20000.0, Double.MAX_VALUE))} dB"
            out += "Khoảng lặng đầu" to "${fmt(head / 10.0, 2)} s"
            out += "Khoảng lặng cuối" to "${fmt(tail / 10.0, 2)} s"
            out += "Độ lệch DC" to "${fmt(dc, 4)}%"
            out += "Vỡ tiếng" to if (truePeak > 1.0) "Có (đỉnh thực vượt 0 dBTP)" else "Không"
            return out
        }

        private fun integratedLufs(): Double {
            if (lufsBlocks.isEmpty()) return -70.0
            fun loudness(energies: List<Double>): Double {
                if (energies.isEmpty()) return -70.0
                return -0.691 + 10 * log10(max(energies.average(), 1e-12))
            }
            val absGated = lufsBlocks.filter { -0.691 + 10 * log10(max(it, 1e-12)) > -70 }
            val first = loudness(absGated)
            val relGated = absGated.filter { -0.691 + 10 * log10(max(it, 1e-12)) > first - 10 }
            return loudness(relGated)
        }

        fun render(track: Track): Bitmap {
            val w = 1080; val h = 620
            val left = 92; val right = 24; val top = 24; val bottom = 56
            val plotW = w - left - right; val plotH = h - top - bottom
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(0xFF07181D.toInt())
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
                    val v = ((column[b] - (ref - 84f)) / 84f).coerceIn(0f, 1f).pow(1.35f)
                    paint.color = inferno(v)
                    val y1 = top + plotH - b * rowH
                    canvas.drawRect(x0, y1 - rowH - 0.5f, x0 + colW + 0.5f, y1, paint)
                }
            }
            val label = Paint().apply { color = 0xFF9FB8BE.toInt(); textSize = 26f; isAntiAlias = true }
            val grid = Paint().apply { color = 0x33FFFFFF; strokeWidth = 1f }
            val freqLabels = listOf(50.0, 100.0, 250.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0, 50000.0, 100000.0, 200000.0)
                .filter { it in F_MIN..fMax }
            for (freq in freqLabels) {
                val frac = log10(freq / F_MIN) / log10(fMax / F_MIN)
                val y = (top + plotH - frac * plotH).toFloat()
                canvas.drawLine(left.toFloat(), y, (left + plotW).toFloat(), y, grid)
                val text = if (freq >= 1000) "${(freq / 1000).toInt()}k" else "${freq.toInt()}"
                canvas.drawText(text, 14f, y + 9f, label)
            }
            val durSec = track.durationMs / 1000
            for (i in 0..4) {
                val x = left + plotW * i / 4f
                val sec = durSec * i / 4
                canvas.drawText("${sec / 60}:${String.format(Locale.US, "%02d", sec % 60)}", x - 22f, (h - 18).toFloat(), label)
            }
            return bmp
        }

        private fun inferno(v: Float): Int {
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

    private class Biquad(
        private val b0: Double = 1.0, private val b1: Double = 0.0, private val b2: Double = 0.0,
        private val a1: Double = 0.0, private val a2: Double = 0.0
    ) {
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
        companion object {
            /** BS.1770 stage 1: high shelf +4 dB at ~1680 Hz. */
            fun shelf(sr: Int): Biquad {
                val f = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
                val k = tan(PI * f / sr); val vh = 10.0.pow(g / 20); val vb = vh.pow(0.4996667741545416)
                val a0 = 1 + k / q + k * k
                return Biquad(
                    (vh + vb * k / q + k * k) / a0,
                    2 * (k * k - vh) / a0,
                    (vh - vb * k / q + k * k) / a0,
                    2 * (k * k - 1) / a0,
                    (1 - k / q + k * k) / a0
                )
            }
            /** BS.1770 stage 2: high pass at ~38 Hz. */
            fun highPass(sr: Int): Biquad {
                val f = 38.13547087602444; val q = 0.5003270373238773
                val k = tan(PI * f / sr)
                val a0 = 1 + k / q + k * k
                return Biquad(1 / a0, -2 / a0, 1 / a0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
            }
        }
    }
}
