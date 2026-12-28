package com.andadapt.adsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

public class AppTest {
    private static float[] resample(float[] x, int rate, int piece) throws Exception {
        Resampler r = new Resampler(rate);
        float[][] out = {new float[0]};
        Resampler.Sink sink = (y, n) -> { int o = out[0].length; out[0] = Arrays.copyOf(out[0], o + n); System.arraycopy(y, 0, out[0], o, n); };
        for (int i = 0; i < x.length; i += piece) {
            int n = Math.min(piece, x.length - i);
            r.add(Arrays.copyOfRange(x, i, i + n), n, sink);
        }
        r.finish(sink);
        return out[0];
    }

    private static float[] tone(double hz, int rate, double seconds) {
        float[] x = new float[(int) (rate * seconds)];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * hz * i / rate));
        return x;
    }

    @Test public void keepsTimeAndPitchAtEveryRate() throws Exception {
        for (int rate : new int[] {8000, 16000, 22050, 32000, 44100, 48000, 96000}) {
            float[] y = resample(tone(1000, rate, 3), rate, 1152), want = tone(1000, 16000, 3);
            assertEquals("length at " + rate, want.length, y.length, 2);
            for (int i = 1000; i < want.length - 1000; i++) assertEquals(rate + " Hz, sample " + i, want[i], y[i], 0.005);
        }
    }

    @Test public void removesSoundTooHighToKeep() throws Exception {
        float[] y = resample(tone(12000, 48000, 1), 48000, 1000);
        for (int i = 1000; i < y.length - 1000; i++) assertEquals(0, y[i], 0.005);
    }

    @Test public void pieceSizeDoesntMatter() throws Exception {
        float[] x = tone(440, 44100, 1);
        org.junit.Assert.assertArrayEquals(resample(x, 44100, 7), resample(x, 44100, 44100), 1e-6f);
    }

    @Test public void movesOnlyWhenItShould() {
        Timing t = new Timing();
        assertTrue("far out", t.shouldMove(0.5, true, 0));
        assertFalse("not sure where the TV is", t.shouldMove(0.5, false, 0));
        assertFalse(t.shouldMove(-0.1, true, 10));
        assertFalse(t.shouldMove(-0.1, true, 10.9));
        assertTrue("a little out for over a second", t.shouldMove(-0.1, true, 11.1));
        assertFalse("back in time", t.shouldMove(0.01, true, 12));
        assertFalse("starts counting again", t.shouldMove(0.1, true, 12.5));
    }

    @Test public void clock() {
        assertEquals("0:05", WatchService.clock(5.9));
        assertEquals("1:02:03", WatchService.clock(3723));
    }
}
