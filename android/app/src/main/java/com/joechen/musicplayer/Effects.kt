package com.joechen.musicplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.max
import kotlin.math.min

/** Karaoke visual-effect templates. */
object FxTemplate {
    const val OFF = 0
    const val GLOW = 1
    const val SPECTRUM = 2
    const val RIPPLE = 3
    val NAMES = arrayOf("關閉", "光暈", "頻譜", "漣漪")
}

/**
 * Shared state between the Visualizer capture (in the playback
 * service) and the UI thread (karaoke effect view).
 *
 * Power saving: [active] is only true while the karaoke screen is
 * visible, the activity is resumed (screen on, foreground), playback
 * is running and a template other than OFF is selected. When false
 * the Visualizer is released — no capture or analysis at all.
 *
 * NOTE (v7): v6 tapped PCM via a custom AudioProcessor in the
 * DefaultAudioSink chain and playback immediately paused on the
 * user's Razr. The playback path is back to the stock v5 sink with
 * NO custom processor; amplitude now comes from
 * android.media.audiofx.Visualizer on the player's audio session,
 * which cannot block, alter or drop audio.
 */
object AmplitudeBus {
    /** Notified (on the caller's thread) whenever [active] changes.
     *  PlaybackService uses this to start/stop the Visualizer capture.
     *  Capture is fully decoupled from playback: it can fail or be
     *  denied permission without ever affecting audio output. */
    @Volatile var activeListener: ((Boolean) -> Unit)? = null
    @Volatile var active: Boolean = false
        set(value) {
            val changed = field != value
            field = value
            if (changed) {
                try { activeListener?.invoke(value) } catch (_: Throwable) {}
            }
        }
    @Volatile var mode: Int = FxTemplate.OFF
    /** Normalized loudness 0..1. */
    @Volatile var amplitude: Float = 0f
    /** Normalized low-frequency energy 0..1. */
    @Volatile var bass: Float = 0f
    /** Incremented on each detected beat (ripple template). */
    @Volatile var beatCount: Long = 0
    @Volatile var beatStrength: Float = 0f
    /** Pending ripple events: (band 0=low/1=mid/2=high, strength).
     *  Drained by the effect view each frame; capped so a burst of
     *  detections cannot flood the screen. */
    val rippleQueue = ArrayDeque<Pair<Int, Float>>()
    fun pushRipple(band: Int, strength: Float) {
        synchronized(rippleQueue) {
            if (rippleQueue.size < 4) rippleQueue.addLast(band to strength)
        }
        beatStrength = strength
        beatCount++
    }
    fun drainRipples(): List<Pair<Int, Float>> = synchronized(rippleQueue) {
        if (rippleQueue.isEmpty()) emptyList()
        else ArrayList(rippleQueue).also { rippleQueue.clear() }
    }
    /** 24 log-spaced band levels 0..1 (spectrum template). */
    val bands = FloatArray(24)
}

/**
 * Karaoke background effect view. Draws the selected template behind
 * the lyric column. Updated by tick() at ~30 fps from the activity,
 * only while effects are active; otherwise completely static.
 */
class KaraokeEffectView(context: Context) : View(context) {

    var template: Int = FxTemplate.OFF
    /** User-chosen karaoke color; effects tint to match. */
    var tintColor: Int = Color.parseColor("#4ADE80")
        set(value) {
            field = value
            barPaint.color = value
            ringPaint.color = value
            invalidate()
        }
    private var amp = 0f
    /** Smoothed loudness 0..1, read by the activity for font pulse. */
    val smoothedAmp: Float get() = amp
    private val bandLevels = FloatArray(24)
    private val rnd = java.util.Random()

    private class Ring(
        var radius: Float, var alpha: Float, val strength: Float,
        val cx: Float, val cy: Float, val band: Int
    )
    private val rings = ArrayList<Ring>()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4ADE80")
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#4ADE80")
    }

    private fun tintArgb(alpha: Int, lighten: Float = 0f): Int {
        fun mix(c: Int) = (c + (255 - c) * lighten).toInt().coerceIn(0, 255)
        return Color.argb(
            alpha.coerceIn(0, 255),
            mix(Color.red(tintColor)), mix(Color.green(tintColor)),
            mix(Color.blue(tintColor))
        )
    }

    /** Advance smoothing/animation one frame and redraw. */
    fun tick() {
        val target = AmplitudeBus.amplitude
        // v10: faster attack/release so glow brightness visibly
        // follows volume (silent = dim, loud = bright) without
        // strobing; still smoothed over ~2-4 frames
        amp += (target - amp) * if (target > amp) 0.8f else 0.32f
        when (template) {
            FxTemplate.SPECTRUM -> {
                for (i in bandLevels.indices) {
                    val t = AmplitudeBus.bands[i]
                    bandLevels[i] += (t - bandLevels[i]) *
                        if (t > bandLevels[i]) 0.6f else 0.18f
                }
            }
            FxTemplate.RIPPLE -> {
                // spawn at random positions in the safe area
                // (y capped so rings never center on the camera corner)
                for ((band, strength) in AmplitudeBus.drainRipples()) {
                    if (rings.size >= 6) break
                    val cx = width * (0.14f + 0.64f * rnd.nextFloat())
                    val cy = height * (0.14f + 0.54f * rnd.nextFloat())
                    rings.add(
                        Ring(
                            radius = 30f,
                            alpha = 0.75f + 0.25f * strength,
                            strength = strength,
                            cx = cx, cy = cy, band = band
                        )
                    )
                }
                val maxR = max(width, height) * 0.8f
                val it = rings.iterator()
                while (it.hasNext()) {
                    val r = it.next()
                    // high-band rings expand faster and stay smaller
                    val speed = when (r.band) { 0 -> 1f; 1 -> 1.25f; else -> 1.6f }
                    r.radius += maxR / 39f * speed // ~1.3 s life at 30 fps (v9: halved)
                    r.alpha *= 0.945f
                    if (r.alpha < 0.02f || r.radius > maxR) it.remove()
                }
            }
        }
        invalidate()
    }

    /** Freeze/clear all effect state (paused, hidden, template off). */
    fun clear() {
        amp = 0f
        bandLevels.fill(0f)
        rings.clear()
        AmplitudeBus.drainRipples()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (template == FxTemplate.OFF || width == 0) return
        // Visual center shifted left/up, away from bottom-right camera.
        val cx = width * 0.42f
        val cy = height * 0.44f
        when (template) {
            FxTemplate.GLOW -> {
                // v10: brightness driven directly by volume with a
                // wide dynamic range — near-silence is very dim,
                // loud parts glow bright. Power curve keeps quiet
                // passages dark and reserves brightness for peaks.
                val level = Math.pow(amp.toDouble(), 1.6).toFloat()
                val gr = min(width, height) * 0.55f * (0.62f + 0.8f * level)
                glowPaint.shader = RadialGradient(
                    cx, cy, gr,
                    tintArgb((5 + 195 * level).toInt()),
                    tintArgb(0),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, gr, glowPaint)
                glowPaint.shader = null
            }
            FxTemplate.SPECTRUM -> {
                // v14: bars span the full width edge to edge per user
                // request; bars behind the bottom-right camera corner
                // are purely decorative, so that's acceptable.
                val areaW = width.toFloat()
                val barW = areaW / 24f
                val maxH = height * 0.57f // v12: 1.5x taller bars
                val bottom = height - 8f
                for (i in 0 until 24) {
                    val h = max(4f, bandLevels[i] * maxH)
                    val left = i * barW + barW * 0.18f
                    val right = (i + 1) * barW - barW * 0.18f
                    barPaint.alpha = 128 // v12: 50% transparency
                    canvas.drawRoundRect(
                        RectF(left, bottom - h, right, bottom),
                        6f, 6f, barPaint
                    )
                }
                barPaint.alpha = 255
            }
            FxTemplate.RIPPLE -> {
                // soft ambient glow behind the rings
                val gr = min(width, height) * 0.5f * (0.8f + 0.45f * amp)
                glowPaint.shader = RadialGradient(
                    cx, cy, gr,
                    tintArgb((26 + 95 * amp).toInt()),
                    tintArgb(0),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, gr, glowPaint)
                glowPaint.shader = null
                for (ring in rings) {
                    // low = pure tint, mid/high progressively lighter
                    val lighten = when (ring.band) { 0 -> 0f; 1 -> 0.3f; else -> 0.55f }
                    ringPaint.color = tintArgb(255, lighten)
                    ringPaint.alpha = (ring.alpha * 255).toInt().coerceIn(0, 255)
                    ringPaint.strokeWidth = 6f + 13f * ring.strength
                    canvas.drawCircle(ring.cx, ring.cy, ring.radius, ringPaint)
                    // inner echo ring for extra presence
                    if (ring.radius > 70f) {
                        ringPaint.alpha =
                            (ring.alpha * 130).toInt().coerceIn(0, 255)
                        ringPaint.strokeWidth = 3f + 6f * ring.strength
                        canvas.drawCircle(ring.cx, ring.cy, ring.radius * 0.72f, ringPaint)
                    }
                }
                ringPaint.color = tintColor
            }
        }
    }
}

/**
 * Long-press progress ring for karaoke track change: a rotating arc
 * that fills over the hold duration. Drawn centered on the touch
 * point (clamped away from the bottom-right camera corner).
 */
class KaraokeHoldRingView(context: Context) : View(context) {
    var progress: Float = 0f // 0..1 over the 2 s hold
    var centerX: Float = 0f
    var centerY: Float = 0f
    var ringColor: Int = Color.parseColor("#4ADE80")
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(70, 255, 255, 255)
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (progress <= 0f || width == 0) return
        val r = min(width, height) * 0.09f
        val cx = centerX.coerceIn(r + 16f, width * 0.82f)
        val cy = centerY.coerceIn(r + 16f, height * 0.82f)
        val rect = RectF(cx - r, cy - r, cx + r, cy + r)
        trackPaint.strokeWidth = r * 0.16f
        arcPaint.strokeWidth = r * 0.16f
        arcPaint.color = ringColor
        canvas.drawCircle(cx, cy, r, trackPaint)
        // rotating start angle + growing sweep = spinning fill ring
        val spin = (System.currentTimeMillis() % 900L) / 900f * 360f
        canvas.drawArc(rect, -90f + spin, 360f * progress, false, arcPaint)
    }
}
