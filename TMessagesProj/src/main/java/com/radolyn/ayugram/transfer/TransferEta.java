package com.radolyn.ayugram.transfer;

import android.os.SystemClock;

import java.util.HashMap;

/**
 * ETA estimator for progress lines (Locked transfers + Downloads). Fed with a 0..1 fraction
 * whenever the screen rebuilds (~every 2 s); keeps an exponentially smoothed rate per key and
 * formats a remaining-time estimate. Resets when the fraction drops (new phase/item reusing a
 * key). Pure UI-side: no engine changes, no extra threads.
 */
public final class TransferEta {
    private TransferEta() {}

    private static final class Sample {
        long at;
        float fraction;
        double rate;
        int samples;
    }

    private static final HashMap<String, Sample> states = new HashMap<>();

    /** Returns "  ·  ETA m:ss" once enough samples exist, otherwise "". */
    public static synchronized String eta(String key, float fraction) {
        long now = SystemClock.elapsedRealtime();
        Sample s = states.get(key);
        if (s == null || fraction < s.fraction - 0.0005f || fraction <= 0f) {
            s = new Sample();
            s.at = now;
            s.fraction = fraction;
            states.put(key, s);
            return "";
        }
        long dt = now - s.at;
        if (dt >= 1500) {
            float df = fraction - s.fraction;
            double instantRate = Math.max(0.0, df / (dt / 1000.0));
            s.rate = s.samples == 0 ? instantRate : 0.4 * instantRate + 0.6 * s.rate;
            s.at = now;
            s.fraction = fraction;
            s.samples++;
        }
        return format(s, fraction);
    }

    private static String format(Sample s, float fraction) {
        if (s.samples == 0 || s.rate <= 1e-6 || fraction >= 1f) {
            return "";
        }
        long secs = (long) ((1.0 - fraction) / s.rate);
        if (secs < 0 || secs > 359999) {
            return "";
        }
        String clock = secs >= 3600
                ? (secs / 3600) + ":" + String.format("%02d:%02d", (secs / 60) % 60, secs % 60)
                : (secs / 60) + ":" + String.format("%02d", secs % 60);
        return "  ·  ETA " + clock;
    }
}
