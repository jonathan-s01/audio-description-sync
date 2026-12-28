package com.andadapt.adsync;

/** Turns sound at any sample rate into 16,000 samples a second, a piece at a time. */
final class Resampler {
    interface Sink { void accept(float[] x, int count) throws java.io.IOException; }

    static final int OUT = 16000;
    private static final int ZEROS = 16, STEPS = 256;

    private final double step;          // input samples per output sample
    private final int half;             // how far the filter reaches each way, in input samples
    private final float[] filter;       // one side, STEPS points per input sample
    private float[] in;
    private int have;
    private long base, next;            // input position of in[0]; number of the next output sample

    Resampler(int rate) {
        step = (double) rate / OUT;
        double cutoff = Math.min(1, 1 / step) * 0.95;           // below half of the lower rate, so nothing folds back
        half = (int) Math.ceil(ZEROS / cutoff);
        filter = new float[half * STEPS + 2];
        for (int i = 0; i <= half * STEPS; i++) {
            double x = (double) i / STEPS, a = Math.PI * x * cutoff;
            double window = 0.5 + 0.5 * Math.cos(Math.PI * x / half);
            filter[i] = (float) (cutoff * (i == 0 ? 1 : Math.sin(a) / a) * window);
        }
        in = new float[half + 65536];
        have = half;                    // silence before the start
        base = -half;
    }

    void add(float[] x, int count, Sink sink) throws java.io.IOException {
        if (have + count > in.length) in = java.util.Arrays.copyOf(in, (have + count) * 2);
        System.arraycopy(x, 0, in, have, count);
        have += count;
        run(sink);
    }

    /** Give out the last samples. */
    void finish(Sink sink) throws java.io.IOException { add(new float[half + 1], half + 1, sink); }

    private void run(Sink sink) throws java.io.IOException {
        float[] out = new float[(int) (have / step) + 2];
        int n = 0;
        while (true) {
            double at = next * step;
            long whole = (long) at;
            if (whole + half + 1 > base + have) break;
            int c = (int) (whole - base);
            double frac = at - whole, sum = 0;
            for (int k = Math.max(0, c - half + 1); k <= c + half && k < have; k++) {
                double d = Math.abs(k - c - frac) * STEPS;
                int i = (int) d;
                if (i >= half * STEPS) continue;
                double f = d - i;
                sum += in[k] * (filter[i] * (1 - f) + filter[i + 1] * f);
            }
            out[n++] = (float) sum;
            next++;
        }
        long keepFrom = (long) (next * step) - half;
        int drop = (int) Math.max(0, Math.min(have, keepFrom - base));
        System.arraycopy(in, drop, in, 0, have - drop);
        have -= drop;
        base += drop;
        if (n > 0) sink.accept(out, n);
    }
}
