package com.radolyn.ayugram.transfer;

import android.os.SystemClock;

import java.util.HashMap;

/**
 * ETA estimator for progress lines (Locked transfers + Downloads). Fed with a 0..1 fraction
 * whenever the screen rebuilds (~every 2 s); keeps an outlier-resistant smoothed rate per key
 * and formats a remaining-time estimate. Accuracy rules (v4.60):
 *  - warm-up: no estimate before ~8 s of samples (a single burst is not a rate);
 *  - zero/negative instant rates never enter the average (a stall is not "almost done");
 *  - burst clamping: an instant rate above 3x the smoothed rate is clamped (cache flushes
 *    and UI jumps must not teleport the ETA);
 *  - honesty: no progress for ~10 s shows "stalled" instead of a frozen number;
 *  - the displayed time is quantized to 5 s steps so it does not flicker second by second.
 * Fractions are always against the REAL transferred size (compressed upload, actual download),
 * so a compressed video's ETA refers to what is actually sent.
 */
public final class TransferEta {
    private TransferEta() {}

    private static final long WARMUP_MS = 8000L;
    private static final long STALL_MS = 10000L;

    private static final class Sample {
        long firstAt;
        long at;
        float fraction;
        double rate;
        int samples;
    }

    private static final HashMap<String, Sample> states = new HashMap<>();

    /**
     * v4.76: card progress text from the REAL fraction. Whole percents below 99%; from 99%
     * up show one decimal so a moving tail is visible (the integer cap made 99.0-99.9% look
     * frozen and tripped the stall detector). Flooring never rounds up to 100 while running.
     */
    public static String percentText(float fraction) {
        if (fraction < 0f) {
            return "";
        }
        if (fraction >= 0.99f && fraction < 1f) {
            int tenths = Math.min(999, (int) (fraction * 1000f));
            return (tenths / 10) + "." + (tenths % 10);
        }
        return String.valueOf(Math.min(100, (int) (fraction * 100f)));
    }

    /** Returns "  ·  ETA m:ss", "  ·  stalled", or "" while warming up. */
    public static synchronized String eta(String key, float fraction) {
        long now = SystemClock.elapsedRealtime();
        Sample s = states.get(key);
        if (s == null || fraction < s.fraction - 0.0005f || fraction <= 0f) {
            s = new Sample();
            s.firstAt = now;
            s.at = now;
            s.fraction = fraction;
            states.put(key, s);
            return "";
        }
        long dt = now - s.at;
        if (dt >= 1500) {
            float df = fraction - s.fraction;
            if (df > 0f) {
                double instantRate = df / (dt / 1000.0);
                if (s.samples > 0 && instantRate > 3.0 * s.rate) {
                    instantRate = 3.0 * s.rate; // burst clamp: no teleporting estimates
                }
                s.rate = s.samples == 0 ? instantRate : 0.4 * instantRate + 0.6 * s.rate;
                s.samples++;
            }
            s.at = now;
            s.fraction = fraction;
        }
        return format(s, fraction, now);
    }

    private static String format(Sample s, float fraction, long now) {
        if (fraction >= 1f) {
            return "";
        }
        if (s.samples == 0 || s.rate <= 1e-6) {
            return "";
        }
        if (now - s.at >= STALL_MS && now - s.firstAt >= STALL_MS) {
            // No progress for a while: say so instead of freezing the last number.
            return "  ·  stalled";
        }
        if (now - s.firstAt < WARMUP_MS || s.samples < 2) {
            return "";
        }
        long secs = (long) ((1.0 - fraction) / s.rate);
        secs = ((secs + 4) / 5) * 5; // 5 s quantization: steady display, no per-second flicker
        if (secs < 0 || secs > 359999) {
            return "";
        }
        String clock = secs >= 3600
                ? (secs / 3600) + ":" + String.format("%02d:%02d", (secs / 60) % 60, secs % 60)
                : (secs / 60) + ":" + String.format("%02d", secs % 60);
        return "  ·  ETA " + clock;
    }
}
