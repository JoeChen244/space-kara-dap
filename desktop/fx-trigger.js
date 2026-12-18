'use strict';
/*
 * Ripple trigger for Web Audio byte-frequency data.
 *
 * Band energies here are averages of AnalyserNode byte values (0..255)
 * normalised to 0..1 across wide frequency ranges. Those averages sit
 * fairly high during music (roughly 0.1-0.45) and move smoothly, so a
 * trigger of "energy > movingAverage * 1.8" (ported from the Android
 * Visualizer version) only fires while the average is still near zero at
 * startup, then effectively never again.
 *
 * Instead this tracks a lower-envelope baseline per band: it falls
 * quickly toward quieter moments and rises very slowly during loud
 * passages, so a beat that stands out from the recent trough keeps
 * triggering for the whole song without latching or spamming.
 */
(function (global) {
  const BANDS = [
    // low 40-160Hz, mid 300-2000Hz, high 4000-10000Hz
    { floor: 0.09, ratio: 1.3, delta: 0.04, jump: 0.055, cooldown: 0.3 },
    { floor: 0.075, ratio: 1.26, delta: 0.035, jump: 0.05, cooldown: 0.3 },
    { floor: 0.055, ratio: 1.3, delta: 0.03, jump: 0.045, cooldown: 0.3 },
  ];
  const SILENCE_LEVEL = 0.008; // time-domain RMS below this = silence

  class RippleTrigger {
    constructor() {
      this.reset(0);
    }

    reset(now) {
      this.baseline = [null, null, null];
      this.prev = [null, null, null];
      this.coolUntil = [0, 0, 0];
      this.lastTime = null;
      this.warmupUntil = (now || 0) + 0.2;
    }

    /*
     * energies: [low, mid, high] each 0..1 (mean byte value / 255)
     * level: time-domain RMS 0..1
     * now: seconds (performance.now()/1000)
     * returns array of band indices that triggered this frame
     */
    update(energies, level, now) {
      const dt = this.lastTime === null
        ? 1 / 60
        : Math.min(0.1, Math.max(0.001, now - this.lastTime));
      this.lastTime = now;
      const fired = [];
      for (let bi = 0; bi < 3; bi++) {
        const energy = Math.max(0, Math.min(1, energies[bi] || 0));
        const cfg = BANDS[bi];
        if (this.baseline[bi] === null) {
          this.baseline[bi] = energy;
          this.prev[bi] = energy;
          continue;
        }
        const baseline = this.baseline[bi];
        const prev = this.prev[bi];
        const loudEnough = level >= SILENCE_LEVEL && energy >= cfg.floor;
        const standsOut = energy >= baseline * cfg.ratio + cfg.delta * 0.5;
        const jumped = energy - prev >= cfg.jump &&
          energy >= baseline * 1.14 + cfg.delta * 0.5;
        if (loudEnough && (standsOut || jumped) &&
            now >= this.warmupUntil && now >= this.coolUntil[bi]) {
          fired.push(bi);
          this.coolUntil[bi] = now + cfg.cooldown;
        }
        // Lower-envelope baseline: fall fast, rise very slowly.
        const tau = energy > baseline ? 4.0 : 0.25;
        const alpha = 1 - Math.exp(-dt / tau);
        this.baseline[bi] = baseline + (energy - baseline) * alpha;
        // Short-term smoothed previous energy for jump detection.
        const pAlpha = 1 - Math.exp(-dt / 0.06);
        this.prev[bi] = prev + (energy - prev) * pAlpha;
      }
      return fired;
    }
  }

  RippleTrigger.BANDS = BANDS;
  RippleTrigger.SILENCE_LEVEL = SILENCE_LEVEL;

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = { RippleTrigger };
  } else {
    global.RippleTrigger = RippleTrigger;
  }
})(typeof window !== 'undefined' ? window : globalThis);
