package com.joechen.musicplayer

import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Bridge for shuffle-round handling (v11): when a "next" command
 * arrives from the notification / headset / other controllers while
 * the last song of a shuffle round is playing, the activity's
 * handler starts the next round and returns true. In-app buttons
 * handle this themselves before issuing a next command.
 */
object QueueBus {
    @Volatile var onNextAtEnd: (() -> Boolean)? = null
}

/**
 * Playback service. The audio path is the stock ExoPlayer /
 * DefaultAudioSink exactly as in v5 — v6 inserted a custom
 * passthrough AudioProcessor into the sink chain to tap PCM for
 * karaoke visuals and playback immediately paused on the user's
 * device, so v7 removes it entirely.
 *
 * Amplitude for the karaoke effects now comes from
 * [Visualizer] attached to the player's audio session. Visualizer
 * only observes the output mix; it cannot block, alter or drop
 * audio, and every failure here is caught and ignored (effects
 * simply stay still). It requires RECORD_AUDIO permission, which
 * the activity requests only when the user opens karaoke with an
 * effect template on; denying it leaves playback untouched.
 *
 * Power saving: capture runs only while [AmplitudeBus.active]
 * (karaoke visible + foreground + playing + template on). When it
 * goes false the Visualizer is released immediately.
 */
class PlaybackService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var player: ExoPlayer? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var visualizer: Visualizer? = null
    private var bassAvg = 0.0
    @Volatile private var lastRms = 0.0
    private var lastBeatMs = 0L
    // running averages + cooldowns per ripple band (low/mid/high)
    private val bandAvg = DoubleArray(3)
    private val bandLastMs = LongArray(3)

    override fun onCreate() {
        super.onCreate()
        val p = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = p
        mediaSession = MediaSession.Builder(this, p)
            .setCallback(object : MediaSession.Callback {
                override fun onPlayerCommandRequest(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    playerCommand: Int
                ): Int {
                    if (playerCommand == Player.COMMAND_SEEK_TO_NEXT ||
                        playerCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
                    ) {
                        val pl = player
                        if (pl != null && pl.mediaItemCount > 0 &&
                            pl.currentMediaItemIndex >= pl.mediaItemCount - 1 &&
                            QueueBus.onNextAtEnd?.invoke() == true
                        ) {
                            // next round already started by the handler;
                            // skip the original (no-op) next command so
                            // it cannot skip the new round's first song
                            return SessionResult.RESULT_INFO_SKIPPED
                        }
                    }
                    return SessionResult.RESULT_SUCCESS
                }
            })
            .build()

        AmplitudeBus.activeListener = { active ->
            // Always (re)create/release on the main thread.
            mainHandler.post { if (active) startVisualizer() else stopVisualizer() }
        }
        if (AmplitudeBus.active) mainHandler.post { startVisualizer() }
    }

    private fun startVisualizer() {
        if (visualizer != null) return
        val sessionId = try {
            player?.audioSessionId ?: return
        } catch (_: Throwable) {
            return
        }
        if (sessionId == C.AUDIO_SESSION_ID_UNSET) return
        try {
            val viz = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            viz.captureSize = range[1].coerceAtMost(1024)
            val rate = min(Visualizer.getMaxCaptureRate(), 20_000) // 20 Hz
            viz.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(
                    v: Visualizer?, waveform: ByteArray?, samplingRate: Int
                ) {
                    try {
                        if (waveform != null) onWaveform(waveform)
                    } catch (_: Throwable) {
                        // visuals must never affect playback
                    }
                }

                override fun onFftDataCapture(
                    v: Visualizer?, fft: ByteArray?, samplingRate: Int
                ) {
                    try {
                        if (fft != null) onFft(fft, samplingRate)
                    } catch (_: Throwable) {
                    }
                }
            }, rate, true, true)
            viz.enabled = true
            visualizer = viz
            bassAvg = 0.0
            bandAvg.fill(0.0)
            bandLastMs.fill(0L)
        } catch (t: Throwable) {
            // No permission / device quirk: effects stay still,
            // playback is completely unaffected.
            Log.w("MusicPlayer", "Visualizer unavailable: ${t.message}")
            visualizer = null
        }
    }

    private fun stopVisualizer() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Throwable) {
        }
        visualizer = null
        AmplitudeBus.amplitude = 0f
        AmplitudeBus.bass = 0f
        AmplitudeBus.bands.fill(0f)
    }

    /** Waveform bytes are unsigned 8-bit, centered at 128. */
    private fun onWaveform(waveform: ByteArray) {
        if (!AmplitudeBus.active) return
        var sumSq = 0.0
        for (b in waveform) {
            val s = ((b.toInt() and 0xFF) - 128) / 128.0
            sumSq += s * s
        }
        if (waveform.isEmpty()) return
        lastRms = sqrt(sumSq / waveform.size)
        AmplitudeBus.amplitude = normalize(lastRms)
    }

    /**
     * FFT bytes: [0]=DC real, [1]=Nyquist real, then (real, imag)
     * pairs per bin. samplingRate is in milliHz.
     */
    private fun onFft(fft: ByteArray, samplingRateMilliHz: Int) {
        if (!AmplitudeBus.active) return
        val mode = AmplitudeBus.mode
        if (mode == FxTemplate.GLOW || mode == FxTemplate.OFF) return
        val bins = fft.size / 2
        if (bins < 8) return
        val sampleRate = samplingRateMilliHz / 1000.0
        if (sampleRate <= 0) return
        val binHz = sampleRate / fft.size

        fun magnitude(bin: Int): Double {
            if (bin <= 0 || bin >= bins) return 0.0
            val re = fft[bin * 2].toDouble()
            val im = fft[bin * 2 + 1].toDouble()
            return sqrt(re * re + im * im) / 128.0
        }

        if (mode == FxTemplate.RIPPLE) {
            // Trigger ripples on a big energy swing in ANY band
            // (low / mid / high), not only the bass beat. Each band
            // has its own running average and cooldown; the view
            // spawns the ring at a random position, tinted by band.
            fun bandEnergy(fLo: Double, fHi: Double): Double {
                var sum = 0.0
                var count = 0
                var f = fLo
                while (f <= fHi) {
                    sum += magnitude((f / binHz).toInt())
                    count++
                    f *= 1.35
                }
                return sum / max(1, count)
            }
            val energies = doubleArrayOf(
                bandEnergy(40.0, 160.0),
                bandEnergy(300.0, 2000.0),
                bandEnergy(4000.0, 10000.0)
            )
            // Absolute energy floors. v8 used 0.02/0.012/0.008, which
            // sits inside the Visualizer FFT noise floor: during
            // silent parts the running averages decayed toward zero,
            // so tiny noise bins were >1.5x average and fired ripples.
            val thresholds = doubleArrayOf(0.06, 0.045, 0.035)
            AmplitudeBus.bass = normalize(energies[0])
            val now = System.currentTimeMillis()
            // Hard silence gate from the waveform RMS: near-digital
            // silence (RMS < ~-36 dBFS) never triggers, whatever the
            // FFT noise floor does.
            val audible = lastRms > 0.015
            for (band in 0..2) {
                val e = energies[band]
                val avg = bandAvg[band]
                if (audible && avg > 0 && e > avg * 1.8 && e > thresholds[band] &&
                    now - bandLastMs[band] > 300 && now - lastBeatMs > 160
                ) {
                    bandLastMs[band] = now
                    lastBeatMs = now
                    val strength = min(1.0, e / max(avg, 1e-6) / 3.0).toFloat()
                    AmplitudeBus.pushRipple(band, strength)
                }
                // floor the average so it cannot collapse in silence
                bandAvg[band] = max(thresholds[band] * 0.5,
                    if (avg == 0.0) e else avg * 0.92 + e * 0.08)
            }
        } else if (mode == FxTemplate.SPECTRUM) {
            val fMin = ln(40.0)
            val fMax = ln(12000.0)
            for (b in 0 until 24) {
                val freq = kotlin.math.exp(fMin + (fMax - fMin) * b / 23.0)
                val bin = (freq / binHz).toInt()
                AmplitudeBus.bands[b] =
                    if (bin >= bins) 0f else normalize(magnitude(bin))
            }
        }
    }

    /** Map linear amplitude to 0..1 via dB, floor -45 dBFS. */
    private fun normalize(amp: Double): Float {
        if (amp <= 1e-6) return 0f
        val db = 20.0 * log10(amp)
        return ((db + 45.0) / 42.0).coerceIn(0.0, 1.0).toFloat()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        AmplitudeBus.activeListener = null
        AmplitudeBus.active = false
        stopVisualizer()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        player = null
        super.onDestroy()
    }
}
