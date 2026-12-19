package com.joechen.musicplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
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
    const val STARLIGHT = 4
    const val DASH = 5 // v38 speed lines
    val NAMES = arrayOf("關閉", "光暈", "頻譜", "漣漪", "星光", "疾走")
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
            washShader = null
            softLightShader = null
            softLightShader2 = null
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

    // v27 starlight: falling gradient sparkles; v28 intensity x2
    // per user. Hard cap keeps the outer screen (1272x1080) cheap:
    // <=260 tiny paths at 30 fps,
    // no per-frame allocation (path/HSV arrays reused).
    private class Star(
        var x: Float, var y: Float, var vy: Float, var drift: Float,
        var size: Float, var hueShift: Float, var phase: Float,
        var twinkleHz: Float, var life: Float, var maxLife: Float,
        // v32: brightness is fixed at spawn from the loudness at
        // that moment (louder = brighter start) and then only
        // decays over the fall; later volume changes do not
        // brighten/dim existing stars. Hue drift rate likewise
        // frozen at spawn.
        val initBrightness: Float, val hueDriftRate: Float
    )
    // v32: short-lived glints around the current lyric line,
    // spawned only when loud (see tickStars).
    private class Sparkle(
        var x: Float, var y: Float, var size: Float,
        var hueShift: Float, var phase: Float,
        var life: Float, var maxLife: Float, val initBrightness: Float
    )
    private val sparkles = ArrayList<Sparkle>(MAX_SPARKLES)
    private var sparkleAcc = 0f
    /** Current lyric text bounds in this view's coordinates,
     *  set by the activity each tick (starlight sparkles). */
    var lyricBounds: RectF? = null
    private val stars = ArrayList<Star>(MAX_STARS)
    private var spawnAcc = 0f
    private var starTime = 0f
    // v29: gated/gamma loudness for starlight only (see tickStars)
    private var starAmp = 0f
    private var starLevel = 0f
    /** Gated starlight loudness 0..1, for lyric glow in activity. */
    val starLevelValue: Float get() = starLevel
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPath = Path()
    private val hsv = FloatArray(3)
    private var washShader: LinearGradient? = null
    // v33: starlight ambient soft light — cached radial gradients
    // centered on origin, translated to the orbiting position each
    // frame (rebuilt only on size/tint change).
    private var softLightShader: RadialGradient? = null
    private var softLightShader2: RadialGradient? = null
    private var softLightRadius = 0f
    private var softLightRadius2 = 0f
    private val ambientPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // v38 dash: radial speed lines rotating around lyric center
    private class Streak(var angle: Float, var radius: Float, var len: Float,
        var phase: Float, var life: Float, var maxLife: Float, var hueShift: Float)
    private val streaks = ArrayList<Streak>(140)
    private var streakAcc = 0f
    private var dashRotation = 0.0
    private var dashAmp = 0f
    private var dashLevel = 0f
    /** Gated dash loudness 0..1, for lyric glow in activity. */
    val dashLevelValue: Float get() = dashLevel
    private var dashTime = 0f
    private val streakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    // v40 dash background dust: tiny hearts + round motes floating
    // in space, camera-flying feel. Spawn far (small/faint near
    // center), drift outward + grow slightly + brighten as they
    // approach, pass by and fade. Sizes stay particle-small even
    // when near (hearts <= ~15px, dots <= ~8px on outer screen).
    private class Dust(
        var dx: Float, var dy: Float, var z: Float, var vz: Float,
        var heart: Boolean, var phase: Float, var rot: Float,
        var hueShift: Float, var bright: Float, var age: Float = 0f
    )
    private val dust = ArrayList<Dust>(90)
    private var dustAcc = 0f
    // v48: dust has its own clock so sway/rotation speed scale
    // with the transition boost below (dashTime also drives the
    // speed lines, which must NOT boost).
    private var dustTime = 0f
    // v48: sentence-transition boost. On each dash line change
    // (ghost fade-out + new line fade-in overlap, 1.5 s) all
    // dust movement speeds up to x3 and returns to normal by
    // the end of the crossfade. Envelope over the 1.5 s window:
    // smoothstep up 1->3 in 0.35 s, hold x3 until 1.0 s,
    // smoothstep down 3->1 over the last 0.5 s. Positions
    // integrate dt*mul, so nothing teleports.
    private var dustBoostT = -1f // <0 = inactive
    private var dustBoostMul = 1f

    /** Start/extend the dust transition boost (dash line change). */
    fun triggerDustBoost() {
        if (template != FxTemplate.DASH) return
        // Retriggering mid-boost (fast lines) must not jump the
        // multiplier: re-enter the up-ramp at the phase whose
        // envelope equals the current multiplier (inverse
        // smoothstep), so speed is continuous and the hold
        // simply extends.
        val s = ((dustBoostMul - 1f) / 2f).coerceIn(0f, 1f)
        val x = 0.5 - kotlin.math.sin(
            kotlin.math.asin(1.0 - 2.0 * s) / 3.0)
        dustBoostT = (x * 0.35).toFloat()
    }

    private fun dustBoostEnvelope(t: Float): Float {
        fun smooth(x: Float): Float {
            val c = x.coerceIn(0f, 1f); return c * c * (3f - 2f * c)
        }
        return when {
            t < 0.35f -> 1f + 2f * smooth(t / 0.35f)
            t < 1.0f -> 3f
            t < 1.5f -> 1f + 2f * (1f - smooth((t - 1.0f) / 0.5f))
            else -> 1f
        }
    }
    private val dustPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val heartPath = Path()

    companion object {
        private const val MAX_STARS = 260
        private const val MAX_SPARKLES = 48
        // starlight gate / full-scale on adaptive amp (v31):
        // amp is relative to a slow peak tracker (see
        // PlaybackService), chorus ~0.72-0.82, verse ~0.43,
        // quiet intro ~0.28, true silence exactly 0.
        private const val GATE = 0.24f
        private const val FULL = 0.72f
    }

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
        tickInternal()
    }

    private fun tickInternal() {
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
            FxTemplate.STARLIGHT -> tickStars()
            FxTemplate.DASH -> tickDash()
        }
        invalidate()
    }

    private fun tickStars() {
        if (width == 0 || height == 0) return
        starTime += 1f / 30f
        // v29/v31 amplitude mapping: hard gate + gamma 1.8.
        // v31 amp is adaptive (relative to slow peak tracker,
        // absolute silence floor in PlaybackService), so gate
        // 0.24 / full 0.72 work at any device volume; true
        // silence amp is exactly 0. Just above gate: a few small
        // slow stars; loud bursts hit the v28 maximum shower.
        // Smoothing: fast attack so bursts respond immediately,
        // slower release while audible, but quick release once
        // below the gate so quiet parts clear promptly.
        val target = AmplitudeBus.amplitude
        starAmp += (target - starAmp) * when {
            target > starAmp -> 0.85f
            target < GATE -> 0.45f
            else -> 0.22f
        }
        val gated = ((starAmp - GATE) / (FULL - GATE)).coerceIn(0f, 1f)
        val level = Math.pow(gated.toDouble(), 1.8).toFloat()
        starLevel = level
        // v30: below gate spawn is exactly zero (v29 trickle
        // removed) and accumulator resets so no burst on return.
        if (level <= 0f) spawnAcc = 0f else spawnAcc += 3.8f * level
        while (spawnAcc >= 1f) {
            spawnAcc -= 1f
            if (stars.size >= MAX_STARS) break
            val big = level > 0f && rnd.nextFloat() < 0.30f
            stars.add(Star(
                x = rnd.nextFloat() * width,
                y = -20f - rnd.nextFloat() * height * 0.08f,
                // fall speed scales clearly: quiet crawl -> loud
                // plunge (same loud-end speed as v28)
                vy = height * (0.09f + 0.20f * rnd.nextFloat()) *
                    (0.25f + 1.30f * level),
                drift = (rnd.nextFloat() - 0.5f) * width * 0.04f,
                // size scales clearly (same loud-end size as v28);
                // gated trickle stars are tiny
                size = ((if (big) 24f else 11f) + rnd.nextFloat() * 16f *
                    (0.15f + 1.75f * level)) *
                    if (level <= 0f) 0.45f else 1f,
                // wide hue spread for clear color variety
                hueShift = -90f + rnd.nextFloat() * 220f,
                phase = rnd.nextFloat() * 6.283f,
                twinkleHz = 1.6f + rnd.nextFloat() * 4.4f,
                life = 0f,
                maxLife = 1.8f + rnd.nextFloat() * 1.8f,
                // louder at spawn = brighter start; quiet spawns
                // start dim (level is gamma-shaped, so this keeps
                // a clear loud/quiet contrast)
                initBrightness = 0.30f + 0.70f * level,
                hueDriftRate = 45f * (0.05f + 1.95f * level)
            ))
        }
        val dt = 1f / 30f
        // v32: existing stars are unaffected by later volume
        // changes — life runs at a steady rate and brightness
        // simply decays over the fall (see drawStars). Quiet
        // parts clear because spawning stops, not because old
        // stars are dimmed/killed early.
        val it = stars.iterator()
        while (it.hasNext()) {
            val st = it.next()
            st.life += dt
            st.y += st.vy * dt
            st.x += (st.drift +
                kotlin.math.sin(starTime * 2.8f + st.phase) * width * 0.016f) * dt
            if (st.life >= st.maxLife || st.y > height + 30f) it.remove()
        }
        tickSparkles(level, dt)
    }

    private fun tickDash() {
        if (width == 0 || height == 0) return
        val dt = 1f / 30f
        dashTime += dt
        val target = AmplitudeBus.amplitude
        dashAmp += (target - dashAmp) * when {
            target > dashAmp -> 0.85f
            target < GATE -> 0.45f
            else -> 0.22f
        }
        val gated = ((dashAmp - GATE) / (FULL - GATE)).coerceIn(0f, 1f)
        val level = Math.pow(gated.toDouble(), 1.35).toFloat()
        dashLevel = level
        // rotation speed follows loudness (quiet crawl -> loud spin)
        dashRotation += (0.06 + 1.55 * level) * dt
        if (level <= 0.01f) streakAcc = 0f else streakAcc += (0.25f + 3.1f * level)
        val maxR = kotlin.math.hypot(width.toDouble(), height.toDouble()).toFloat() * 0.62f
        while (streakAcc >= 1f) {
            streakAcc -= 1f
            if (streaks.size >= 140) break
            streaks.add(Streak(
                angle = rnd.nextFloat() * 6.283f,
                radius = maxR * (0.30f + 0.45f * rnd.nextFloat()),
                len = maxR * (0.10f + 0.22f * rnd.nextFloat()) * (0.45f + level),
                phase = rnd.nextFloat() * 6.283f,
                life = 0f, maxLife = 0.28f + rnd.nextFloat() * 0.5f,
                hueShift = -35f + rnd.nextFloat() * 70f))
        }
        val it = streaks.iterator()
        while (it.hasNext()) {
            val st = it.next(); st.life += dt
            st.radius += maxR * (0.25f + 0.9f * level) * dt
            if (st.life >= st.maxLife || st.radius > maxR) it.remove()
        }
        tickDust(level, dt)
    }

    /** Dust motes accompanying the text flight: parallax depth
     *  layers (near = faster/bigger/brighter), gentle sway.
     *  Volume only slightly affects approach speed/brightness;
     *  dust keeps floating even in quiet parts. */
    private fun tickDust(level: Float, dt: Float) {
        // v48: advance the transition boost envelope; dtEff is
        // the boosted particle clock for this frame.
        if (dustBoostT >= 0f) {
            dustBoostT += dt
            dustBoostMul = dustBoostEnvelope(dustBoostT)
            if (dustBoostT >= 1.5f) { dustBoostT = -1f; dustBoostMul = 1f }
        }
        val dtEff = dt * dustBoostMul
        dustTime += dtEff
        // spawn scales with boost too, so density holds while
        // motes exit faster (hard cap still applies)
        dustAcc += (0.45f + 0.55f * level) * dustBoostMul
        while (dustAcc >= 1f) {
            dustAcc -= 1f
            if (dust.size >= 90) break
            // v41: spawn distributed across the whole screen and
            // across depth, NOT clustered at center (v40 far
            // motes all projected onto the lyric and ate the
            // text). Uniform dx/dy; keep the central lyric band
            // sparse by pushing would-be center motes above/below
            // it. Age-based fade-in (drawDust) hides pop-in even
            // for motes spawned at nearer depths.
            var sdx = rnd.nextFloat() * 2f - 1f
            var sdy = rnd.nextFloat() * 2f - 1f
            if (kotlin.math.abs(sdx) < 0.62f &&
                kotlin.math.abs(sdy) < 0.34f) {
                sdy = (if (sdy >= 0f) 1f else -1f) *
                    (0.38f + 0.55f * rnd.nextFloat())
            }
            dust.add(Dust(
                dx = sdx,
                dy = sdy,
                z = 0.30f + 0.70f * rnd.nextFloat(),
                vz = 0.05f + 0.09f * rnd.nextFloat(),
                heart = rnd.nextFloat() < 0.35f,
                phase = rnd.nextFloat() * 6.283f,
                rot = (rnd.nextFloat() - 0.5f) * 0.7f,
                hueShift = -25f + rnd.nextFloat() * 50f,
                bright = 0.55f + 0.45f * rnd.nextFloat()
            ))
        }
        val speedMul = 0.75f + 0.7f * level
        val dit = dust.iterator()
        while (dit.hasNext()) {
            val d = dit.next()
            // age (fade-in envelope) stays on real time so motes
            // never pop in faster during a boost; movement
            // (approach + rotation) integrates the boosted dt
            d.age += dt
            d.z -= d.vz * speedMul * dtEff
            d.rot += kotlin.math.sin(dustTime * 0.9f + d.phase) * 0.15f * dtEff
            if (d.z <= 0.02f) dit.remove()
        }
    }

    private fun drawDust(canvas: Canvas, cx: Float, cy: Float,
        baseHue: Float, baseSat: Float) {
        // far first so near motes draw on top
        val sorted = dust.sortedByDescending { it.z }
        for (d in sorted) {
            val near = 1f - d.z // 0 far -> 1 passing camera
            // v41 parallax: already spread across the screen when
            // far (was 0.12, which collapsed everything onto the
            // lyric), expanding gently outward as it approaches
            val spread = 0.58f + 0.72f * near * near
            // v48: sway runs on dustTime so it speeds up with
            // the transition boost like approach/rotation
            val swayX = kotlin.math.sin(dustTime * 0.7f + d.phase) * 10f * (0.3f + near)
            val swayY = kotlin.math.cos(dustTime * 0.55f + d.phase * 1.7f) * 8f * (0.3f + near)
            val x = cx + d.dx * width * 0.52f * spread + swayX
            val y = cy + d.dy * height * 0.52f * spread + swayY
            if (x < -30f || x > width + 30f || y < -30f || y > height + 30f) continue
            // v41 alpha envelope: fade IN over the first ~1.1 s
            // of life (smoothstep), hold, fade OUT as it passes
            // the camera. Particles never pop in at full
            // brightness over the text.
            val inF = (d.age / 1.1f).coerceIn(0f, 1f)
            val fadeIn = inF * inF * (3f - 2f * inF)
            val fadeOut = ((1f - near) / 0.22f).coerceIn(0f, 1f)
            val fade = fadeIn * fadeOut
            if (fade <= 0.01f) continue
            val alpha = (fade * d.bright * (0.55f + 0.45f * dashLevel) * 175f)
                .toInt().coerceIn(0, 255)
            if (d.heart) {
                // small heart, pink-leaning accent, soft bokeh halo
                val s = 3.5f + 11f * near // <= ~15px even when near
                hsv[0] = (baseHue * 0.35f + 335f * 0.65f + d.hueShift + 720f) % 360f
                hsv[1] = (0.35f + 0.4f * baseSat).coerceIn(0f, 1f)
                hsv[2] = 1f
                canvas.save()
                canvas.translate(x, y)
                canvas.rotate(d.rot * 57.3f)
                heartPath.reset()
                heartPath.moveTo(0f, s * 0.85f)
                heartPath.cubicTo(-s * 1.15f, s * 0.05f, -s * 0.62f, -s * 0.95f, 0f, -s * 0.32f)
                heartPath.cubicTo(s * 0.62f, -s * 0.95f, s * 1.15f, s * 0.05f, 0f, s * 0.85f)
                heartPath.close()
                // out-of-focus halo: same shape, larger, faint
                dustPaint.color = Color.HSVToColor((alpha * 0.22f).toInt(), hsv)
                canvas.save(); canvas.scale(1.9f, 1.9f)
                canvas.drawPath(heartPath, dustPaint); canvas.restore()
                dustPaint.color = Color.HSVToColor(alpha, hsv)
                canvas.drawPath(heartPath, dustPaint)
                canvas.restore()
            } else {
                // round dust mote: soft bokeh dot, warm/accent tint
                val r = 1.2f + 6f * near // <= ~8px even when near
                hsv[0] = (baseHue + d.hueShift + 720f) % 360f
                hsv[1] = (baseSat * 0.35f).coerceIn(0f, 1f)
                hsv[2] = 1f
                dustPaint.color = Color.HSVToColor((alpha * 0.20f).toInt(), hsv)
                canvas.drawCircle(x, y, r * 2.4f, dustPaint)
                dustPaint.color = Color.HSVToColor(alpha, hsv)
                canvas.drawCircle(x, y, r, dustPaint)
            }
        }
    }

    private fun drawDash(canvas: Canvas) {
        // faint base so loud streaks read against near-black
        ambientPaint.shader = null
        ambientPaint.color = tintArgb(10, 0.05f)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ambientPaint)
        val cx = width * 0.5f; val cy = height * 0.5f // v41: exact center
        // v40: no background radial glow circle — glow lives only
        // on the lyric text and the speed-line halo pass below.
        Color.colorToHSV(tintColor, hsv)
        val baseHue = hsv[0]; val baseSat = hsv[1]; val baseVal = hsv[2]
        // v40: floating dust hearts/motes behind text and lines
        drawDust(canvas, cx, cy, baseHue, baseSat)
        for (st in streaks) {
            val frac = (st.life / st.maxLife).coerceIn(0f, 1f)
            val envelope = kotlin.math.sin(frac * Math.PI).toFloat()
            // v39: each streak scales 0% -> 100% (length and
            // thickness) over its first 0.3 s, then flickers/fades
            val growRaw = (st.life / 0.3f).coerceIn(0f, 1f)
            val grow = 1f - (1f - growRaw) * (1f - growRaw)
            if (grow <= 0.01f) continue
            // flicker: fast twinkle per streak
            val flicker = 0.45f + 0.55f * kotlin.math.abs(
                kotlin.math.sin(dashTime * 22f + st.phase))
            val alpha = (255f * (0.22f + 1.05f * dashLevel) *
                envelope * flicker).toInt().coerceIn(0, 255)
            if (alpha <= 3) continue
            hsv[0] = (baseHue + st.hueShift + 720f) % 360f
            // v39: white-hot core as loudness rises
            hsv[1] = (baseSat * 0.65f * (1f - 0.55f * dashLevel))
                .coerceIn(0f, 1f)
            hsv[2] = 1f
            val a = st.angle + dashRotation.toFloat()
            val cos = kotlin.math.cos(a); val sin = kotlin.math.sin(a)
            val x1 = cx + cos * st.radius; val y1 = cy + sin * st.radius
            val x2 = cx + cos * (st.radius + st.len * grow)
            val y2 = cy + sin * (st.radius + st.len * grow)
            // louder = thicker; thickness also grows in over 0.3 s
            val coreW = (1.5f + 9f * dashLevel * envelope) * grow
            // v39 glow pass: wide, faint halo under the core line
            if (dashLevel > 0.03f) {
                streakPaint.color = Color.HSVToColor(
                    (alpha * 0.38f * dashLevel).toInt().coerceIn(0, 255), hsv)
                streakPaint.strokeWidth = coreW * 3.4f
                canvas.drawLine(x1, y1, x2, y2, streakPaint)
            }
            streakPaint.color = Color.HSVToColor(alpha, hsv)
            streakPaint.strokeWidth = coreW
            canvas.drawLine(x1, y1, x2, y2, streakPaint)
        }
    }

    /** v32: glints around the lyric line when loud. Spawn rate
     *  and starting brightness follow the gated level; each
     *  glint fades quickly on its own clock. */
    private fun tickSparkles(level: Float, dt: Float) {
        val b = lyricBounds
        if (b == null || level < 0.25f) {
            sparkleAcc = 0f
        } else {
            // ~0 at level .25 ramping to ~27/s at full loudness
            sparkleAcc += 0.9f * (level - 0.25f) / 0.75f
            val margin = 56f
            while (sparkleAcc >= 1f) {
                sparkleAcc -= 1f
                if (sparkles.size >= MAX_SPARKLES) break
                // sample the band around the text rect: pick a
                // point in the expanded rect, push it out of the
                // text rect to the nearest edge if it landed inside
                var x = b.left - margin + rnd.nextFloat() * (b.width() + 2 * margin)
                var y = b.top - margin + rnd.nextFloat() * (b.height() + 2 * margin)
                if (x in b.left..b.right && y in b.top..b.bottom) {
                    val dl = x - b.left; val dr = b.right - x
                    val dtp = y - b.top; val db = b.bottom - y
                    when (minOf(dl, dr, dtp, db)) {
                        dl -> x = b.left - rnd.nextFloat() * margin
                        dr -> x = b.right + rnd.nextFloat() * margin
                        dtp -> y = b.top - rnd.nextFloat() * margin
                        else -> y = b.bottom + rnd.nextFloat() * margin
                    }
                }
                sparkles.add(Sparkle(
                    x = x, y = y,
                    size = (7f + rnd.nextFloat() * 11f) * (0.6f + 0.7f * level),
                    hueShift = -60f + rnd.nextFloat() * 120f,
                    phase = rnd.nextFloat() * 6.283f,
                    life = 0f,
                    maxLife = 0.35f + rnd.nextFloat() * 0.45f,
                    initBrightness = 0.45f + 0.55f * level
                ))
            }
        }
        val it = sparkles.iterator()
        while (it.hasNext()) {
            val sp = it.next()
            sp.life += dt
            if (sp.life >= sp.maxLife) it.remove()
        }
    }

    /** Freeze/clear all effect state (paused, hidden, template off). */
    fun clear() {
        amp = 0f
        bandLevels.fill(0f)
        rings.clear()
        stars.clear()
        sparkles.clear()
        sparkleAcc = 0f
        spawnAcc = 0f
        starAmp = 0f
        starLevel = 0f
        streaks.clear(); streakAcc = 0f; dashAmp = 0f; dashLevel = 0f
        dust.clear(); dustAcc = 0f
        dustBoostT = -1f; dustBoostMul = 1f
        AmplitudeBus.drainRipples()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawInternal(canvas)
        if (template == FxTemplate.STARLIGHT && !AmplitudeBus.active &&
            isShown && windowVisibility == View.VISIBLE
        ) {
            postInvalidateDelayed(33L)
        }
    }

    private fun drawInternal(canvas: Canvas) {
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
            FxTemplate.STARLIGHT -> drawStars(canvas)
            FxTemplate.DASH -> drawDash(canvas)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // restart the ambient soft-light drift when coming back
        if (visibility == View.VISIBLE &&
            template == FxTemplate.STARLIGHT
        ) invalidate()
    }

    /**
     * v33: ambient soft light behind the stars so the background
     * is never fully black. A large accent-tinted radial glow
     * orbits the screen center on an elliptical path reaching
     * toward the four corners (~24 s per loop), with a fainter
     * secondary glow on the opposite side for depth, over a very
     * faint full-screen tint. Phase comes from the wall clock so
     * it keeps drifting smoothly while paused (when tick() is not
     * running); onDraw self-schedules redraws in that state.
     */
    private fun drawSoftLight(canvas: Canvas) {
        // faint base tint: guarantees no pure-black background
        ambientPaint.shader = null
        ambientPaint.color = tintArgb(12, 0.05f)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ambientPaint)

        if (softLightShader == null) {
            softLightRadius = max(width, height) * 0.72f
            softLightShader = RadialGradient(
                0f, 0f, softLightRadius,
                intArrayOf(
                    tintArgb(56, 0.18f), tintArgb(32, 0.10f),
                    tintArgb(12, 0.04f), tintArgb(0)
                ),
                floatArrayOf(0f, 0.45f, 0.75f, 1f),
                Shader.TileMode.CLAMP
            )
            softLightRadius2 = max(width, height) * 0.52f
            softLightShader2 = RadialGradient(
                0f, 0f, softLightRadius2,
                intArrayOf(
                    tintArgb(30, 0.30f), tintArgb(14, 0.16f), tintArgb(0)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val t = android.os.SystemClock.uptimeMillis() / 1000.0
        val theta = t * 2.0 * Math.PI / 24.0
        // gentle breathing so it feels alive, never strobing
        val breathe = 0.88f + 0.12f * kotlin.math.sin(t * 2.0 * Math.PI / 9.0).toFloat()
        val orbitX = width * 0.34f
        val orbitY = height * 0.34f
        val cx = width / 2f + kotlin.math.cos(theta).toFloat() * orbitX
        val cy = height / 2f + kotlin.math.sin(theta).toFloat() * orbitY

        // secondary glow opposite the primary
        ambientPaint.shader = softLightShader2
        ambientPaint.alpha = (255f * breathe).toInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(width - cx, height - cy)
        canvas.drawCircle(0f, 0f, softLightRadius2, ambientPaint)
        canvas.restore()

        ambientPaint.shader = softLightShader
        ambientPaint.alpha = (255f * breathe).toInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(cx, cy)
        canvas.drawCircle(0f, 0f, softLightRadius, ambientPaint)
        canvas.restore()

        ambientPaint.shader = null
        ambientPaint.alpha = 255
    }

    private fun drawStars(canvas: Canvas) {
        drawSoftLight(canvas)
        // faint vertical gradient wash from the accent color at the
        // top, brightness following volume (shader cached per size)
        if (washShader == null) {
            washShader = LinearGradient(
                0f, 0f, 0f, height.toFloat(),
                tintArgb(70, 0.15f), tintArgb(0),
                Shader.TileMode.CLAMP
            )
        }
        glowPaint.shader = washShader
        glowPaint.alpha = (255f * starLevel).toInt().coerceIn(0, 255) // v29: no wash below gate
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), glowPaint)
        glowPaint.shader = null
        glowPaint.alpha = 255

        Color.colorToHSV(tintColor, hsv)
        val baseHue = hsv[0]; val baseSat = hsv[1]; val baseVal = hsv[2]
        for (st in stars) {
            val lifeFrac = (st.life / st.maxLife).coerceIn(0f, 1f)
            val fallFrac = (st.y / height).coerceIn(0f, 1f)
            // v32: brightness starts at the spawn-time value and
            // steadily decays — progress is whichever of life /
            // fall-to-bottom is further along, so a star is fully
            // faded by the time it reaches the bottom (or its
            // life ends). Quick fade-in only, no volume input.
            val progress = max(lifeFrac, fallFrac)
            val fadeIn = (lifeFrac / 0.08f).coerceIn(0f, 1f)
            val decay = Math.pow((1f - progress).toDouble(), 1.25).toFloat()
            val twinkle = 0.85f + 0.15f *
                kotlin.math.sin(starTime * st.twinkleHz * 6.283f + st.phase)
            val alpha = (255f * st.initBrightness * fadeIn * decay *
                twinkle).toInt().coerceIn(0, 255)
            if (alpha <= 2) continue
            // gradient: hue drifts as the star falls (accent -> shifted
            // hue). v28: fall drift doubled, plus a continuous time
            // drift whose rate scales with loudness (louder = colors
            // cycle faster); direction follows the star's hueShift
            // sign so neighbors diverge. Saturation stays higher so
            // the hue variety reads clearly instead of washing white.
            val hueDir = if (st.hueShift >= 0f) 1f else -1f
            val timeDrift = st.life * st.hueDriftRate * hueDir
            hsv[0] = (baseHue + st.hueShift * (0.2f + 1.3f * fallFrac) +
                timeDrift + 720f) % 360f
            hsv[1] = (baseSat * (1f - 0.25f * fallFrac)).coerceIn(0f, 1f)
            hsv[2] = max(baseVal, 0.85f)
            starPaint.color = Color.HSVToColor(alpha, hsv)
            // 4-point sparkle: long vertical points, short horizontal
            val r = st.size * (0.85f + 0.30f * twinkle)
            val w = r * 0.22f
            starPath.reset()
            starPath.moveTo(st.x, st.y - r)
            starPath.quadTo(st.x, st.y, st.x + w, st.y)
            starPath.quadTo(st.x, st.y, st.x, st.y + r)
            starPath.quadTo(st.x, st.y, st.x - w, st.y)
            starPath.quadTo(st.x, st.y, st.x, st.y - r)
            starPath.close()
            canvas.drawPath(starPath, starPaint)
            // bright core
            starPaint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawCircle(st.x, st.y, max(1.2f, r * 0.14f), starPaint)
        }
        drawSparkles(canvas, baseHue, baseSat, baseVal)
    }

    /** v32: twinkling glints around the lyric line (loud parts). */
    private fun drawSparkles(canvas: Canvas, baseHue: Float, baseSat: Float, baseVal: Float) {
        for (sp in sparkles) {
            val frac = (sp.life / sp.maxLife).coerceIn(0f, 1f)
            val envelope = kotlin.math.sin(frac * Math.PI).toFloat()
            val alpha = (255f * sp.initBrightness * envelope).toInt().coerceIn(0, 255)
            if (alpha <= 2) continue
            hsv[0] = (baseHue + sp.hueShift + 720f) % 360f
            hsv[1] = (baseSat * 0.55f).coerceIn(0f, 1f)
            hsv[2] = max(baseVal, 0.92f)
            starPaint.color = Color.HSVToColor(alpha, hsv)
            val r = sp.size * (0.5f + 0.5f * envelope)
            val w = r * 0.20f
            starPath.reset()
            starPath.moveTo(sp.x, sp.y - r)
            starPath.quadTo(sp.x, sp.y, sp.x + w, sp.y)
            starPath.quadTo(sp.x, sp.y, sp.x, sp.y + r)
            starPath.quadTo(sp.x, sp.y, sp.x - w, sp.y)
            starPath.quadTo(sp.x, sp.y, sp.x, sp.y - r)
            starPath.close()
            canvas.drawPath(starPath, starPaint)
            starPaint.color = Color.argb(alpha, 255, 255, 255)
            canvas.drawCircle(sp.x, sp.y, max(1f, r * 0.16f), starPaint)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        washShader = null
        softLightShader = null
        softLightShader2 = null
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
