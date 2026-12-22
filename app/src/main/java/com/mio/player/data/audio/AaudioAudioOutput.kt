package com.mio.player.data.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Step 3 (AAudio Exclusive) — a Media3 [AudioOutput] backed by one native
 * AAudio stream (v1.1.39). Created by [AaudioOutputProvider] only when the
 * stream was actually granted the requested rate AND exclusive (MMAP)
 * sharing; otherwise the provider falls back to the standard AudioTrack
 * output, so the sink always gets a working output.
 *
 * Position model (v1.1.45 — corrected after reading DefaultAudioSink
 * 1.9.0, see getPositionUs): the position is RELATIVE to this output's
 * start — frames the device has actually consumed (framesRead) since
 * the first write, converted to time. DefaultAudioSink adds the media
 * offset itself via applyMediaPositionParameters (its checkpoint
 * mediaTimeUs), so the AudioOutput must NOT add the presentation
 * timestamp. Adding it (v1.1.39–v1.1.44) inflated the raw position
 * (e.g. 7.3M frames after a seek to 1:16 while the sink's
 * writtenFrames is only a few thousand since the flush), so
 * hasAudioOutputPendingData (writtenFrames > currentPositionFrames)
 * became false, MediaCodecAudioRenderer reported not-ready, and the
 * player never left BUFFERING — isPlaying=false, UI 0:00, "48 kHz" —
 * even though audio played. The v1.1.44 framesWritten fallback made
 * it worse by closing the written-vs-played gap entirely.
 * framesRead always lags framesWritten by the stream buffer, so
 * written > played stays true and the renderer stays ready.
 * Gapless works because the sink's checkpoints carry the media time
 * across outputs; pause / end-of-stream behave correctly because
 * framesRead stops while paused and keeps advancing while the
 * remaining buffered frames play out after [stop].
 *
 * Honest limitations (AAudio has no AudioTrack session and no speed
 * control):
 * - There is no audio session, so the Android AudioEffect-based effects
 *   (Graphic EQ, Bass Boost, Virtualizer, Loudness) cannot attach and do
 *   not apply in this mode. Only the Parametric EQ (a Media3 processor
 *   in the sink chain) still applies. The UI says so.
 * - Playback speed != 1.0 is not supported by AAudio (it would need
 *   resampling); the value is stored and reported, but audio plays at
 *   1.0x. Turn Hi-Res off to use speed control.
 * - Volume (ReplayGain) IS honored: when volume != 1.0 the int16 samples
 *   are scaled in a scratch buffer before writing. The fast path
 *   (volume == 1.0) writes the sink's buffer directly, without copying.
 */
@UnstableApi
class AaudioAudioOutput(
    private val context: Context,
    private var engine: AaudioEngine,
    /** The requested (== actual, enforced by the engine) sample rate. */
    private val sampleRate: Int,
    /** v1.1.54 — true when the sink feeds PCM float. */
    private val useFloat: Boolean = false
) : AudioOutput {

    private val listeners = mutableSetOf<AudioOutput.Listener>()

    /** True once the first write captured framesReadAtBase. */
    private var baseCaptured: Boolean = false
    /** framesRead() captured on the first write after open/flush. */
    private var framesReadAtBase: Long = 0L
    /** Write calls so far, for throttled diagnostic logging. */
    private var writeCount: Long = 0L
    /** True once play() has been called and the stream is started. */
    private var started = false
    /** True after stop() (end of stream) until the next flush. */
    private var stopped = false
    /** True between pause() and the next play()/flush(). While paused,
     *  write() must NOT restart the stream (see write). */
    private var paused = false
    /** Current volume (ReplayGain). 1.0 = fast path, no copy. */
    private var volume: Float = 1.0f
    /** Current playback parameters (speed is stored, not applied). */
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
    /** Scratch direct buffer for the volume-scaling path. */
    private var scratch: ByteBuffer? = null

    override fun play() {
        paused = false
        if (!started) {
            started = true
            stopped = false
            // v1.1.44 — log whether requestStart actually succeeded.
            // A failed start leaves the stream unstarted: writes fail
            // with INVALID_STATE and getPositionUs() never advances,
            // which is exactly the v1.1.43 symptom (0:00, button ▶).
            var ok = engine.start()
            if (!ok) {
                // v1.1.52 — the stream's device may be gone
                // (headphone/BT disconnect, call route change):
                // a disconnected AAudio stream never starts again.
                // Reopen once on the current default device; if
                // that fails the sink's write error path takes over.
                val reopened = reopenEngine()
                if (reopened) ok = engine.start()
                com.mio.player.data.log.MioLog.event(context, "AAudio play: reopened=$reopened requestStart ok=$ok rate=$sampleRate")
            } else {
                com.mio.player.data.log.MioLog.event(context, "AAudio play: requestStart ok=$ok rate=$sampleRate")
            }
            listeners.forEach { it.onPositionAdvancing(System.currentTimeMillis()) }
        }
    }

    /** v1.1.52 — close the dead stream and open a fresh one at the
     *  same rate on the current default device. Resets the position
     *  base so getPositionUs stays relative to the new stream. */
    private fun reopenEngine(): Boolean {
        runCatching { engine.close() }
        val fresh = AaudioEngine.open(sampleRate, 2, useFloat) ?: return false
        engine = fresh
        baseCaptured = false
        framesReadAtBase = 0L
        writeCount = 0L
        return true
    }

    override fun pause() {
        paused = true
        if (started) {
            started = false
            val ok = engine.pause()
            com.mio.player.data.log.MioLog.event(context, "AAudio pause: requestPause ok=$ok rate=$sampleRate")
        }
    }

    @Throws(AudioOutput.WriteException::class)
    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        if (!engine.isOpen) throw AudioOutput.WriteException(-1, false)
        // v1.1.47 — while paused, NEVER restart the stream. The sink
        // can still call write() after pause() (its playback loop
        // wakes periodically); the v1.1.43 safety net below used to
        // requestStart the paused stream again, so the user heard
        // ~200 ms slices of music about once a second while the UI
        // showed paused (2026-11-25 video: bursts at 10.8/11.8/
        // 12.8... s, each one AAudio buffer long). Returning false
        // keeps the buffer unconsumed in the sink; play() restarts
        // the stream and the sink retries from the same buffer.
        if (paused) return false
        // v1.1.43 — safety net: make sure the stream is started before
        // writing. play() can be missed (e.g. the sink creates the
        // output after its own play() already ran, or flush() left
        // the stream FLUSHED), and a write to a non-started stream
        // fails with INVALID_STATE, stalling the sink at 0:00.
        if (!started && !stopped) {
            started = true
            stopped = false
            // v1.1.44 — log the safety-net start too; if this is the
            // path that runs (play() was missed), the log proves it.
            val ok = engine.start()
            com.mio.player.data.log.MioLog.event(context, "AAudio write-start: requestStart ok=$ok rate=$sampleRate")
            listeners.forEach { it.onPositionAdvancing(System.currentTimeMillis()) }
        }
        if (!baseCaptured) {
            baseCaptured = true
            framesReadAtBase = engine.framesRead()
        }
        val remaining = buffer.remaining()
        if (remaining <= 0) return true
        val bytesWritten: Int
        if (volume == 1.0f) {
            // Fast path: write the sink's buffer directly (no copy).
            val offset = buffer.position()
            bytesWritten = engine.write(buffer, offset, remaining)
        } else {
            // Volume path: copy + scale int16 samples into a scratch
            // buffer (the sink's buffer must not be modified), then write
            // the scratch. The buffer is int16 stereo (float output OFF).
            val scratchBuf = getScratch(remaining)
            scratchBuf.clear()
            val src = buffer.duplicate().order(ByteOrder.nativeOrder())
            val dst = scratchBuf.order(ByteOrder.nativeOrder())
            if (useFloat) {
                val floatCount = remaining / 4
                val srcFloats = src.asFloatBuffer()
                val dstFloats = dst.asFloatBuffer()
                for (i in 0 until floatCount) {
                    dstFloats.put(i, (srcFloats.get(i) * volume).coerceIn(-1f, 1f))
                }
            } else {
                val shortCount = remaining / 2
                val srcShorts = src.asShortBuffer()
                val dstShorts = dst.asShortBuffer()
                for (i in 0 until shortCount) {
                    val scaled = (srcShorts.get(i) * volume).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    dstShorts.put(i, scaled.toShort())
                }
            }
            scratchBuf.position(0)
            scratchBuf.limit(remaining)
            bytesWritten = engine.write(scratchBuf, 0, remaining)
        }
        if (bytesWritten < 0) {
            // Negative = native error. The output cannot be reused.
            // v1.1.44 — log it: a stream of WriteExceptions is the
            // difference between "writes fail" and "writes return 0",
            // and the next user log must show which one it is.
            // v1.1.52 — try reopening the stream once (device
            // disconnect) and retry this buffer; if that fails,
            // report a RECOVERABLE write exception so the sink
            // recreates the output instead of killing playback
            // (the old fatal throw skipped tracks / stuck play).
            com.mio.player.data.log.MioLog.event(context, "AAudio write ERROR: code=$bytesWritten rate=$sampleRate — reopening")
            if (volume == 1.0f && reopenEngine() && engine.start()) {
                started = true
                stopped = false
                val retry = engine.write(buffer, buffer.position(), remaining)
                if (retry >= 0) {
                    if (retry > 0) buffer.position(buffer.position() + retry)
                    return retry == remaining
                }
            }
            throw AudioOutput.WriteException(bytesWritten, true)
        }
        if (bytesWritten > 0) {
            // Advance the sink buffer by exactly what was consumed.
            buffer.position(buffer.position() + bytesWritten)
        }
        // v1.1.45 — throttled write diagnostics: the first 3 writes
        // and then every 500th. framesRead is what drives the
        // position; framesWritten is what proves the sink is feeding
        // the stream. (The v1.1.44 comment here claimed a
        // framesWritten fallback in getPositionUs — that fallback
        // is REMOVED in v1.1.45 because it broke renderer readiness;
        // see getPositionUs.)
        writeCount++
        if (writeCount <= 3L || writeCount % 500L == 0L) {
            com.mio.player.data.log.MioLog.event(context, "AAudio write #$writeCount: bytes=$bytesWritten/$remaining read=${engine.framesRead()} written=${engine.framesWritten()} bufFrames=${engine.bufferSizeInFrames} xrun=${engine.xRunCount()} rate=$sampleRate")
        }
        return bytesWritten == remaining
    }

    override fun flush() {
        engine.flush()
        baseCaptured = false
        framesReadAtBase = 0L
        writeCount = 0L
        stopped = false
        paused = false
        // v1.1.43 — requestFlush leaves the stream FLUSHED; it needs
        // requestStart again before writing. Reset `started` so the
        // next play() actually restarts it (play() is a no-op while
        // `started` is true).
        started = false
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        paused = true
        // v1.1.43 — DO NOT call engine.stop() here (AAudioStream_
        // requestStop). The comment above already said so, but the code
        // did it anyway: requestStop puts the stream in STOPPED state,
        // and a write to a STOPPED stream returns INVALID_STATE, so
        // the sink's output buffer never drains, hasPendingData stays
        // true and handleBuffer returns false forever — every track
        // stuck at 0:00, no sound (v1.1.42 video). The remaining
        // buffered frames play out on their own and the stream is
        // closed on release(), which is what this method's contract
        // actually needs. `started` is intentionally left alone: the
        // stream is still started, so a later play()/write() must not
        // skip the start call — and the write() safety net restarts
        // it anyway if it ever finds itself not started.
    }

    override fun release() {
        engine.close()
        listeners.forEach { it.onReleased() }
        listeners.clear()
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
    }

    override fun isOffloadedPlayback(): Boolean = false

    override fun getAudioSessionId(): Int = C.AUDIO_SESSION_ID_UNSET

    override fun getSampleRate(): Int = sampleRate

    override fun getBufferSizeInFrames(): Long = engine.bufferSizeInFrames.toLong()

    override fun getPositionUs(): Long {
        // v1.1.45 — THE ROOT CAUSE (found by reading Media3 1.9.0
        // DefaultAudioSink + the v1.1.44 log, not by guessing).
        // DefaultAudioSink.hasAudioOutputPendingData:
        //   currentPositionFrames = durationUsToSampleCount(
        //       audioOutput.getPositionUs(), sampleRate)
        //   return writtenFrames > currentPositionFrames
        // MediaCodecAudioRenderer.isReady() returns
        // audioSink.hasPendingData(), so the player only becomes
        // READY (isPlaying=true) while writtenFrames >
        // currentPositionFrames — i.e. while there is unplayed data
        // buffered in the output. And getCurrentPositionUs applies
        // applyMediaPositionParameters, which ADDS the media offset
        // (checkpoint mediaTimeUs = presentation time / seek target)
        // to this raw position. So this method must return the
        // position RELATIVE to this output's start — frames the HAL
        // has consumed since the first write — and must NOT add
        // basePresentationTimeUs.
        // v1.1.39–v1.1.44 added the base: after a seek to 1:16 the
        // raw position became ~7.3M frames while writtenFrames
        // (reset to 0 on flush) was only a few thousand, so
        // written > played became false, the renderer reported
        // not-ready, and the player never left BUFFERING —
        // isPlaying=false, UI 0:00, "48 kHz" — even though audio
        // played (v1.1.44 log: read=401280 written=419328 at write
        // #500, sound confirmed). The v1.1.44 framesWritten
        // fallback made it worse: it made the position track
        // written frames, closing the gap entirely (position ==
        // written → written > played false even at 0:00).
        // framesRead always lags framesWritten by the stream
        // buffer, so with framesRead only, written > played stays
        // true and the renderer stays ready.
        if (!baseCaptured) return 0L
        val framesPlayed = (engine.framesRead() - framesReadAtBase).coerceAtLeast(0L)
        return framesPlayed * 1_000_000L / sampleRate
    }

    override fun getPlaybackParameters(): PlaybackParameters = playbackParameters

    override fun isStalled(): Boolean = false

    override fun addListener(listener: AudioOutput.Listener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: AudioOutput.Listener) {
        listeners.remove(listener)
    }

    override fun setPlaybackParameters(playbackParams: PlaybackParameters) {
        // AAudio has no speed control (it would need resampling); store
        // the value so getPlaybackParameters() reports it, but audio
        // plays at 1.0x. This is a documented limitation of Hi-Res mode.
        if (playbackParams.speed != 1.0f) {
            Log.w("MioAAudio", "playback speed ${playbackParams.speed} not supported in AAudio mode, playing at 1.0x")
        }
        playbackParameters = playbackParams
    }

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) {
        // No offload in this output; nothing to do.
    }

    override fun setOffloadEndOfStream() {
        // No offload in this output; nothing to do.
    }

    override fun attachAuxEffect(effectId: Int) {
        // No audio session, so no aux effect can attach.
    }

    override fun setAuxEffectSendLevel(level: Float) {
        // No audio session, so no aux effect can attach.
    }

    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {
        // Routing is decided by the exclusive stream itself.
    }

    private fun getScratch(bytes: Int): ByteBuffer {
        val current = scratch
        if (current == null || current.capacity() < bytes) {
            scratch = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        }
        return scratch!!
    }
}

/**
 * Step 3 — [AudioOutputProvider] that serves AAudio outputs when Hi-Res
 * mode is on, and delegates everything else to the standard
 * [AudioTrackAudioOutputProvider]. The AAudio decision happens in
 * [getAudioOutput]: the stream is opened with the config's sample rate,
 * and only kept when the engine accepted it (exact rate + exclusive);
 * otherwise the delegate's AudioTrack output is returned, so the sink
 * always gets a working output and playback never fails because of
 * AAudio.
 */
@UnstableApi
class AaudioOutputProvider(
    private val context: Context,
    /** True when the user enabled Hi-Res (AAudio) in Settings. */
    @Volatile var hiResEnabled: Boolean
) : AudioOutputProvider {

    /** v1.1.53 — true while the routed output is Bluetooth.
     *  AAudio exclusive buys nothing over BT (the BT stack encodes
     *  LDAC/AAC regardless) and its small MMAP buffer underruns
     *  audibly on BT routes, so BT always uses the AudioTrack
     *  mixer path. PlayerManager flips this on device changes. */
    @Volatile var bluetoothOutput: Boolean = false

    /** v1.1.59 — true while USB bit-perfect is engaged. Mixer
     *  bit-perfect only applies to AudioTrack outputs; an AAudio
     *  stream bypasses the mixer entirely, so with Hi-Res on the
     *  bit-perfect preference silently did nothing. While this is
     *  set the provider must hand back the AudioTrack output. */
    @Volatile var usbBitPerfectOutput: Boolean = false

    private val aaudioAllowed: Boolean get() = hiResEnabled && !bluetoothOutput && !usbBitPerfectOutput

    private val delegate = AudioTrackAudioOutputProvider.Builder(context).build()
    private val listeners = mutableSetOf<AudioOutputProvider.Listener>()

    /** The last AAudio stream state, for the Settings status display. */
    @Volatile var lastAaudioState: AaudioState = AaudioState.Idle
        private set

    /** v1.1.49 — clear the reported AAudio state (Hi-Res toggled off). */
    fun clearAaudioState() { lastAaudioState = AaudioState.Idle }

    sealed interface AaudioState {
        data object Idle : AaudioState
        data class Active(val sampleRate: Int, val exclusive: Boolean, val lowLatency: Boolean) : AaudioState
        data class Fallback(val reason: String) : AaudioState
    }

    override fun getFormatSupport(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.FormatSupport {
        return delegate.getFormatSupport(formatConfig)
    }

    @Throws(AudioOutputProvider.ConfigurationException::class)
    override fun getOutputConfig(formatConfig: AudioOutputProvider.FormatConfig): AudioOutputProvider.OutputConfig {
        val config = delegate.getOutputConfig(formatConfig)
        // v1.1.42 — the sink calls this when the input format changes,
        // before getAudioOutput creates the new output. If the new
        // format's rate differs from the last AAudio output's rate, the
        // sink will recreate the output, so the old Active state is
        // stale (it would otherwise be shown for the new track until
        // getAudioOutput runs). Reset to Idle; getAudioOutput sets the
        // real state when the new output is created. Same rate means
        // the output is reused, so keep the state.
        val last = lastAaudioState
        val newRate = formatConfig.format.sampleRate
        if (last is AaudioState.Active && newRate > 0 && last.sampleRate != newRate) {
            lastAaudioState = AaudioState.Idle
        }
        if (!aaudioAllowed) {
            // v1.1.49 — Hi-Res off means no AAudio output can be
            // active; clear any stale Active state from before the
            // toggle so Settings/Now Playing stop claiming AAudio.
            // v1.1.53 — same for Bluetooth output (mixer path).
            lastAaudioState = when {
                usbBitPerfectOutput -> AaudioState.Fallback("Bit-perfect USB — phát qua AudioTrack bit-perfect")
                bluetoothOutput && hiResEnabled ->
                    AaudioState.Fallback("Đang ra Bluetooth — phát qua mixer (codec của hệ thống)")
                else -> AaudioState.Idle
            }
            // v1.1.59 — vary buffer size so toggling bit-perfect
            // forces the sink to recreate the output (+2 distinct
            // from the Hi-Res +1 below).
            return if (usbBitPerfectOutput)
                config.buildUpon().setBufferSize(config.bufferSize + 2).build()
            else config
        }
        // Force the sink to recreate the output when Hi-Res toggles:
        // DefaultAudioSink reuses the current AudioOutput whenever the
        // new OutputConfig equals the old one, so without a differing
        // field a Hi-Res toggle would silently keep the old AudioTrack
        // output for every same-format track. The buffer size is the
        // benign field to vary — the AAudio engine ignores it (the HAL
        // sets the stream's own buffer) and the AudioTrack path never
        // sees this config. +1 byte guarantees inequality with the
        // delegate's config for the same format.
        return config.buildUpon().setBufferSize(config.bufferSize + 1).build()
    }

    @Throws(AudioOutputProvider.InitializationException::class)
    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (aaudioAllowed && (config.encoding == C.ENCODING_PCM_16BIT || config.encoding == C.ENCODING_PCM_FLOAT) && config.channelMask == AudioFormat.CHANNEL_OUT_STEREO) {
            val engine = AaudioEngine.open(config.sampleRate, 2, config.encoding == C.ENCODING_PCM_FLOAT)
            if (engine != null) {
                lastAaudioState = AaudioState.Active(engine.sampleRate, engine.isExclusive, engine.isLowLatency)
                // v1.1.40 — log the real outcome to mio-log.txt so the
                // next user log proves whether exclusive engaged and at
                // what rate, instead of the UI guessing.
                com.mio.player.data.log.MioLog.event(context, "AAudio ACTIVE: ${engine.sampleRate} Hz exclusive=${engine.isExclusive} lowLatency=${engine.isLowLatency} bufFrames=${engine.bufferSizeInFrames}")
                return AaudioAudioOutput(context, engine, config.sampleRate, config.encoding == C.ENCODING_PCM_FLOAT)
            }
            lastAaudioState = AaudioState.Fallback(
                "AAudio không mở được ${config.sampleRate} Hz exclusive trên máy này — đã về mixer"
            )
            com.mio.player.data.log.MioLog.event(context, "AAudio FALLBACK: open failed for ${config.sampleRate} Hz (exclusive refused or rate unsupported) — using mixer")
        } else if (aaudioAllowed) {
            lastAaudioState = AaudioState.Fallback("Định dạng không phải PCM stereo — đã về mixer")
            com.mio.player.data.log.MioLog.event(context, "AAudio FALLBACK: format not PCM stereo (encoding=${config.encoding}) — using mixer")
        } else if (bluetoothOutput && hiResEnabled) {
            lastAaudioState = AaudioState.Fallback("Đang ra Bluetooth — phát qua mixer (codec của hệ thống)")
        } else {
            lastAaudioState = AaudioState.Idle
        }
        return delegate.getAudioOutput(config)
    }

    override fun addListener(listener: AudioOutputProvider.Listener) {
        listeners.add(listener)
        delegate.addListener(listener)
    }

    override fun removeListener(listener: AudioOutputProvider.Listener) {
        listeners.remove(listener)
        delegate.removeListener(listener)
    }

    override fun release() {
        delegate.release()
    }
}
