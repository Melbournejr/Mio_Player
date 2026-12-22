package com.mio.player.playback.dsd

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.SampleStream
import com.mio.player.data.log.MioLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * v1.1.60 — DoP (DSD over PCM) renderer.
 *
 * Packs the raw 1-bit DSD stream from [DsdExtractor] (planar, LSB-first
 * bytes) into a 24-bit PCM carrier the way a DoP DAC expects: each
 * stereo frame is [marker 0x05/0xFA alternating][16 DSD bits] per
 * channel, MSB-first, at dsdRate/16 (176,4 kHz for DSD64, 352,8 kHz
 * for DSD128). The DAC recognises the marker and reconstructs the
 * DSD stream bit-exactly.
 *
 * SAFETY: a PCM-only DAC plays this carrier as loud noise. This
 * renderer therefore only claims DSD formats while [enabled] is set
 * by PlayerManager, which requires the user's explicit DoP toggle
 * (default off, with a warning) AND a USB DAC AND bit-perfect mode.
 * It never engages on its own.
 *
 * The carrier goes through a plain AudioTrack so Android 14 mixer
 * bit-perfect (set by UsbBitPerfectManager at the carrier rate /
 * 24-bit) can pass it untouched; any resampling or volume scaling
 * would destroy the marker and the DAC would fall back to noise, so
 * volume is fixed at 1.0 while this renderer is active.
 */
@UnstableApi
class DopRenderer(private val ctx: Context) : BaseRenderer(C.TRACK_TYPE_AUDIO), MediaClock {

    /** Set by PlayerManager from the user's DoP toggle + USB DAC +
     *  bit-perfect state. Read on the playback thread. */
    @Volatile var enabled: Boolean = false

    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    private var track: AudioTrack? = null
    private var carrierRate = 0
    private var pending: ByteArray = ByteArray(0)
    private var pendingPos = 0
    private var marker = 0x05
    private var inputEnded = false
    private var basePositionUs = 0L
    private var framesWritten = 0L
    private var started = false

    override fun getName(): String = "DopRenderer"

    override fun supportsFormat(format: Format): Int {
        if (!enabled) return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        val mime = format.sampleMimeType
        if (mime != DsdExtractor.MIME_TYPE_DSF && mime != DsdExtractor.MIME_TYPE_DFF) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        // Format.sampleRate is dsdRate/8 (see DsdExtractor); carrier
        // is dsdRate/16. Only DSD64/128 carriers are realistic on
        // USB DACs (705,6 kHz for DSD256 exceeds most).
        val carrier = format.sampleRate / 2
        if (carrier != 176_400 && carrier != 352_800) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        return RendererCapabilities.create(C.FORMAT_HANDLED)
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        basePositionUs = positionUs
        framesWritten = 0
        pending = ByteArray(0); pendingPos = 0
        marker = 0x05
        inputEnded = false
        track?.let {
            runCatching { it.pause(); it.flush() }
            if (started) runCatching { it.play() }
        }
    }

    override fun onStarted() {
        started = true
        track?.let { runCatching { it.play() } }
    }

    override fun onStopped() {
        started = false
        track?.let { runCatching { it.pause() } }
    }

    override fun onDisabled() {
        releaseTrack()
    }

    override fun onReset() {
        releaseTrack()
    }

    private fun releaseTrack() {
        track?.let { runCatching { it.pause(); it.flush(); it.release() } }
        track = null
        carrierRate = 0
        pending = ByteArray(0); pendingPos = 0
        framesWritten = 0
    }

    private fun ensureTrack(rate: Int): Boolean {
        if (track != null && carrierRate == rate) return true
        releaseTrack()
        val minBuf = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_24BIT_PACKED
        )
        if (minBuf <= 0) {
            MioLog.event(ctx, "DoP FAIL getMinBufferSize=$minBuf rate=$rate")
            return false
        }
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_24BIT_PACKED)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 4, rate * 6 / 2)) // ~0,5 s
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            MioLog.event(ctx, "DoP FAIL AudioTrack build ${e.message}")
            return false
        }
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            MioLog.event(ctx, "DoP FAIL AudioTrack state=${t.state} rate=$rate")
            runCatching { t.release() }
            return false
        }
        t.setVolume(1.0f)
        track = t
        carrierRate = rate
        MioLog.event(ctx, "DoP carrier OPEN ${rate}Hz 24bit")
        if (started) runCatching { t.play() }
        return true
    }

    /** Reverse the bits of one LSB-first DSD byte to MSB-first. */
    private fun reverseBits(b: Int): Int {
        var v = b and 0xFF
        v = ((v and 0x55) shl 1) or ((v ushr 1) and 0x55)
        v = ((v and 0x33) shl 2) or ((v ushr 2) and 0x33)
        v = ((v and 0x0F) shl 4) or ((v ushr 4) and 0x0F)
        return v
    }

    /** Pack one planar LSBF packet ([L bytes][R bytes]) into DoP
     *  carrier frames appended to [pending]. */
    private fun packPacket(data: ByteBuffer) {
        val size = data.remaining()
        val half = size / 2
        if (half < 2) return
        val frames = half / 2
        val out = ByteArray(frames * 6) // stereo 24-bit packed
        var o = 0
        for (f in 0 until frames) {
            // Left: marker, then 16 DSD bits MSB-first.
            out[o++] = marker.toByte()
            out[o++] = reverseBits(data.get(f * 2).toInt()).toByte()
            out[o++] = reverseBits(data.get(f * 2 + 1).toInt()).toByte()
            // Right.
            out[o++] = marker.toByte()
            out[o++] = reverseBits(data.get(half + f * 2).toInt()).toByte()
            out[o++] = reverseBits(data.get(half + f * 2 + 1).toInt()).toByte()
            marker = if (marker == 0x05) 0xFA else 0x05
        }
        val remaining = pending.size - pendingPos
        val merged = ByteArray(remaining + out.size)
        System.arraycopy(pending, pendingPos, merged, 0, remaining)
        System.arraycopy(out, 0, merged, remaining, out.size)
        pending = merged
        pendingPos = 0
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        // Feed from the sample stream while we have room.
        var guard = 0
        while (!inputEnded && pending.size - pendingPos < carrierRate.coerceAtLeast(176_400) * 3 && guard++ < 16) {
            inputBuffer.clear()
            val fh = getFormatHolder()
            val result = readSource(fh, inputBuffer, 0)
            when (result) {
                C.RESULT_FORMAT_READ -> {
                    val rate = fh.format?.sampleRate?.div(2) ?: 0
                    if (rate > 0) ensureTrack(rate)
                }
                C.RESULT_BUFFER_READ -> {
                    if (inputBuffer.isEndOfStream) {
                        inputEnded = true
                    } else {
                        val data = inputBuffer.data
                        if (data != null && data.remaining() > 0) {
                            if (track == null) {
                                val rate = fh.format?.sampleRate?.div(2) ?: 352_800
                                ensureTrack(rate)
                            }
                            data.order(ByteOrder.LITTLE_ENDIAN)
                            packPacket(data)
                        }
                    }
                }
                else -> break // RESULT_NOTHING_READ
            }
        }
        // Drain to the AudioTrack without blocking the playback thread.
        val t = track ?: return
        val available = pending.size - pendingPos
        if (available > 0) {
            val written = t.write(pending, pendingPos, available, AudioTrack.WRITE_NON_BLOCKING)
            if (written > 0) {
                pendingPos += written
                framesWritten += written / 6
                if (pendingPos >= pending.size) { pending = ByteArray(0); pendingPos = 0 }
            }
        }
    }

    override fun isEnded(): Boolean {
        if (!inputEnded) return false
        if (pending.size - pendingPos > 0) return false
        val t = track ?: return true
        val head = runCatching { t.playbackHeadPosition.toLong() }.getOrDefault(framesWritten)
        return head >= framesWritten
    }

    override fun isReady(): Boolean {
        val t = track ?: return false
        if (inputEnded) return true
        // Ready once ~0,25 s of carrier is queued in the track.
        val head = runCatching { t.playbackHeadPosition.toLong() }.getOrDefault(0)
        return framesWritten - head >= carrierRate / 4
    }

    /** Position from frames actually played, like the AAudio output
     *  contract: never frames written. */
    override fun getPositionUs(): Long {
        val t = track ?: return basePositionUs
        if (carrierRate <= 0) return basePositionUs
        val head = runCatching { t.playbackHeadPosition.toLong() }.getOrDefault(0)
        return basePositionUs + head * 1_000_000L / carrierRate
    }

    override fun getMediaClock(): MediaClock = this

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        // DoP carrier rate is fixed by the DSD rate; speed changes
        // would break the marker. Ignore (bit-perfect means untouched).
    }

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
}
