package com.joechen.musicplayer

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Process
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
import kotlin.math.exp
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
    // v31 adaptive calibration (see adaptiveNormalize)
    private var peakRms = 0.0
    private var lastCaptureMs = 0L
    private var zeroSinceMs = 0L
    private var fallbackNormalized = false
    private var lastBeatMs = 0L
    // running averages + cooldowns per ripple band (low/mid/high)
    private val bandAvg = DoubleArray(3)
    private val bandLastMs = LongArray(3)

    override fun onCreate() {
        super.onCreate()
        // v36: v35 persisted a NORMALIZED preference after the
        // user played with device volume at zero; v36 restores
        // v33 behaviour, so clear that preference and use
        // AS_PLAYED again.
        try {
            getSharedPreferences("viz_prefs", Context.MODE_PRIVATE)
                .edit().remove("prefer_normalized").apply()
        } catch (_: Throwable) {}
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
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    // Only this app and trusted system controllers
                    // (notification / Bluetooth / media button / Auto,
                    // as marked trusted by Media3) may control playback.
                    // Arbitrary third-party apps are rejected.
                    val allowed = controller.packageName == packageName ||
                        controller.uid == Process.myUid() ||
                        controller.isTrusted
                    return if (allowed) {
                        MediaSession.ConnectionResult.accept(
                            MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS,
                            MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                        )
                    } else {
                        Log.w("MusicPlayer", "Rejected media controller: ${controller.packageName}")
                        MediaSession.ConnectionResult.reject()
                    }
                }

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
                            (QueueBus.onNextAtEnd?.invoke() == true ||
                                startFolderLoopFromSaved())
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


        // v49: folder loop/next-round must not depend on the activity
        // being alive. The activity is destroyed on fold/background/
        // process pressure while this service keeps playing; its
        // STATE_ENDED listener and queueKind die with it, so the last
        // folder song simply stopped instead of looping to the first.
        // The service now owns FOLDER end handling from the persisted
        // queue descriptor (playback_state + playback_source.bin).
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) startFolderLoopFromSaved()
            }
        })

        AmplitudeBus.activeListener = { active ->
            // Always (re)create/release on the main thread.
            mainHandler.post {
                if (active) startVisualizer() else stopVisualizer()
            }
        }
        if (AmplitudeBus.active) mainHandler.post { startVisualizer() }
    }


    /** Restart the persisted folder queue: sequential -> first song,
     *  folder-shuffle -> fresh shuffled round avoiding the song that
     *  just ended. Returns false for non-folder queues (shuffle-all
     *  stays with the activity, which owns its chunked order). */
    private fun startFolderLoopFromSaved(): Boolean {
        val pl = player ?: return false
        return try {
            val prefs = getSharedPreferences("playback_state", Context.MODE_PRIVATE)
            if (prefs.getString("kind", "") != "FOLDER") return false
            var ids = readSavedIds("playback_source.bin")
            if (ids.isEmpty()) ids = readSavedIds("playback_queue.bin")
            if (ids.isEmpty()) return false
            val currentId = pl.currentMediaItem?.mediaId?.toLongOrNull()
            val order = if (prefs.getBoolean("folder_shuffle", false)) {
                val shuffled = ids.shuffled().toMutableList()
                if (shuffled.size > 1 && shuffled[0] == currentId) {
                    val swap = 1 + (Math.random() * (shuffled.size - 1)).toInt()
                    val tmp = shuffled[0]; shuffled[0] = shuffled[swap]; shuffled[swap] = tmp
                }
                shuffled
            } else ids
            // Reuse existing items (metadata intact); query MediaStore
            // only for ids missing from the current queue (e.g. songs
            // before the toggle point in sequential mode).
            val existing = HashMap<Long, MediaItem>()
            for (i in 0 until pl.mediaItemCount) {
                val item = pl.getMediaItemAt(i)
                item.mediaId.toLongOrNull()?.let { existing[it] = item }
            }
            val items = order.map { id -> existing[id] ?: mediaItemForId(id) }
            pl.shuffleModeEnabled = false
            pl.repeatMode = Player.REPEAT_MODE_OFF
            pl.setMediaItems(items, 0, 0)
            pl.prepare()
            pl.play()
            true
        } catch (t: Throwable) {
            Log.w("MusicPlayer", "Folder loop failed: ${t.message}")
            false
        }
    }

    private fun readSavedIds(name: String): List<Long> {
        return try {
            val file = java.io.File(filesDir, name)
            if (!file.exists()) return emptyList()
            java.io.DataInputStream(
                java.io.BufferedInputStream(java.io.FileInputStream(file))
            ).use { inp ->
                val n = inp.readInt()
                if (n < 0 || n > 500_000) return emptyList()
                List(n) { inp.readLong() }
            }
        } catch (e: Exception) { emptyList() }
    }

    private fun mediaItemForId(id: Long): MediaItem {
        var title = ""; var artist = ""; var album = ""
        try {
            contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(
                    MediaStore.Audio.Media.TITLE,
                    MediaStore.Audio.Media.ARTIST,
                    MediaStore.Audio.Media.ALBUM
                ),
                "${MediaStore.Audio.Media._ID}=?",
                arrayOf(id.toString()), null
            )?.use { c ->
                if (c.moveToFirst()) {
                    title = c.getString(0) ?: ""
                    artist = c.getString(1) ?: ""
                    album = c.getString(2) ?: ""
                }
            }
        } catch (_: Throwable) {}
        return MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title).setArtist(artist).setAlbumTitle(album)
                    .build()
            )
            .build()
    }

    private fun startVisualizer() {
        if (visualizer != null) return
        val sid = try {
            player?.audioSessionId ?: return
        } catch (_: Throwable) {
            return
        }
        if (sid == C.AUDIO_SESSION_ID_UNSET || sid == 0) return
        try {
            val viz = Visualizer(sid)
            // v30 ROOT CAUSE of "silence still showers stars":
            // Visualizer defaults to SCALING_MODE_NORMALIZED, which
            // rescales every capture so its peak is full-scale —
            // quiet passages were amplified to near-max amplitude,
            // so no gate downstream could tell silence from chorus.
            // AS_PLAYED reports the real output level.
            // Set before enabled (required order). If a device
            // rejects AS_PLAYED, keep the Visualizer alive in
            // NORMALIZED instead of losing all effects (v31).
            fallbackNormalized = false
            try {
                viz.scalingMode = if (fallbackNormalized)
                    Visualizer.SCALING_MODE_NORMALIZED
                else Visualizer.SCALING_MODE_AS_PLAYED
            } catch (_: Throwable) {
                fallbackNormalized = true
            }
            AmplitudeBus.amplitude = 0f
            lastRms = 0.0
            zeroSinceMs = 0L
            lastCaptureMs = 0L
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
            AmplitudeBus.amplitude = 0f
            lastRms = 0.0
        }
    }

    private fun stopVisualizer() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Throwable) {
        }
        visualizer = null
        fallbackNormalized = false
        zeroSinceMs = 0L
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
        val now = System.currentTimeMillis()
        val dt = if (lastCaptureMs == 0L) 0.05
            else ((now - lastCaptureMs) / 1000.0).coerceIn(0.0, 1.0)
        lastCaptureMs = now
        // v37 AGC baseline: instant attack, ~5 s decay. The
        // reference re-baselines a few seconds after the user
        // changes device volume, so 20% and 80% volume give
        // similar effect strength; short verse/chorus contrast
        // is preserved because decay is gradual, not per-frame
        // normalization. Long quiet passages slowly baseline up.
        peakRms = max(lastRms, peakRms * exp(-dt / 5.0))
        AmplitudeBus.amplitude = adaptiveNormalize(lastRms)
        maybeFallbackToNormalized(now)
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
            // v31: FFT magnitudes are AS_PLAYED too, so scale the
            // absolute floors by the adaptive reference (at full
            // volume peakRms~0.15 the old values are restored).
            val refScale = (refRms() / 0.15).coerceIn(0.01, 1.5)
            val thresholds = doubleArrayOf(
                0.06 * refScale, 0.045 * refScale, 0.035 * refScale)
            AmplitudeBus.bass = adaptiveNormalize(energies[0])
            val now = System.currentTimeMillis()
            // Hard silence gate from the waveform RMS: near-digital
            // silence (RMS < ~-36 dBFS) never triggers, whatever the
            // FFT noise floor does.
            val audible = lastRms > max(SILENCE_FLOOR,
                peakRms * 0.04)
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
                    if (bin >= bins) 0f else adaptiveNormalize(magnitude(bin))
            }
        }
    }

    private fun refRms(): Double = max(peakRms, MIN_REF)

    /**
     * v31 GLOBAL calibration for AS_PLAYED (all templates).
     * v30 read real output level but kept the old absolute
     * mapping (gate ~-32 dBFS RMS): at normal device volume the
     * scaled waveform sits far below that, so starlight/glow —
     * and glow/spectrum/ripple too — all went dead.
     * v37: user found effects only reached desired strength
     * above half device volume — the old absolute floors
     * (silence 0.003 / MIN_REF 0.010) ate low-volume signal.
     * Floors are now near digital silence (raw <= 0.0006 gives
     * exactly 0; true silence is 0 regardless of gain) and
     * MIN_REF 0.002 caps AGC gain at ~37 dB so noise is not
     * amplified without limit. Above the floor loudness is
     * relative to the AGC peak reference: amp = 0.82 +
     * relDb/42. Chorus near peak ~0.72-0.82, verse ~12 dB
     * down ~0.53 — similar at 20% or 80% device volume once
     * the reference adapts (~2-3 s).
     */
    private fun adaptiveNormalize(raw: Double): Float {
        if (raw <= SILENCE_FLOOR) return 0f
        val relDb = 20.0 * log10(raw / refRms())
        return (0.82 + relDb / 42.0).coerceIn(0.0, 1.0).toFloat()
    }

    /**
     * Some devices return all-128 (zero) waveform in AS_PLAYED.
     * v31: if capture stays exactly silent >6 s while playing,
     * switch to NORMALIZED in-place for this session so effects
     * at least move (silence discrimination is weaker there).
     * Not persisted: next karaoke entry tries AS_PLAYED again.
     */
    private fun maybeFallbackToNormalized(now: Long) {
        if (fallbackNormalized) return
        if (lastRms > 0.0005 || player?.isPlaying != true) {
            zeroSinceMs = 0L
            return
        }
        if (zeroSinceMs == 0L) { zeroSinceMs = now; return }
        if (now - zeroSinceMs < 6_000) return
        val viz = visualizer ?: return
        try {
            viz.enabled = false
            viz.scalingMode = Visualizer.SCALING_MODE_NORMALIZED
            viz.enabled = true
            fallbackNormalized = true
            peakRms = 0.0
            bandAvg.fill(0.0)
            Log.w("MusicPlayer", "AS_PLAYED silent while playing; NORMALIZED fallback")
        } catch (_: Throwable) {
        }
        zeroSinceMs = 0L
    }

    private companion object {
        const val SILENCE_FLOOR = 0.0006
        const val MIN_REF = 0.002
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
