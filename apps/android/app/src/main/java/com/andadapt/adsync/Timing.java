package com.andadapt.adsync;

/** Decides when playback has to jump to stay with the TV. The same limits as the iPhone app. */
final class Timing {
    static final double JUMP = 0.3, DRIFT = 0.06, PATIENCE = 1;

    private double offSince = Double.NaN;

    void reset() { offSince = Double.NaN; }

    /** off: how far the TV is ahead of what is being heard, in seconds. */
    boolean shouldMove(double off, boolean confident, double now) {
        if (!confident) return false;
        off = Math.abs(off);
        if (off > JUMP) return true;
        if (off <= DRIFT) { offSince = Double.NaN; return false; }
        if (Double.isNaN(offSince)) offSince = now;
        return now - offSince > PATIENCE;
    }
}
