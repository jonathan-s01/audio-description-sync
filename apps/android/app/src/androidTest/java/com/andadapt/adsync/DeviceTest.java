package com.andadapt.adsync;

import android.app.Activity;
import android.app.Instrumentation;
import android.net.Uri;
import android.os.Bundle;

import com.andadapt.adsync.engine.EpisodeFingerprints;
import com.andadapt.adsync.engine.FingerprintCatalog;
import com.andadapt.adsync.engine.SyncEngine;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.Random;

/**
 * Checks on a phone or simulator, with made-up sound: decoding, fingerprints, finding the place, and
 * playing in time. Run: adb shell am instrument -w com.andadapt.adsync.test/com.andadapt.adsync.DeviceTest
 */
public final class DeviceTest extends Instrumentation {
    private final StringBuilder log = new StringBuilder();
    private int failed;

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }

    private void check(String what, boolean ok, String detail) {
        if (!ok) failed++;
        log.append(ok ? "pass: " : "FAIL: ").append(what).append(" (").append(detail).append(")\n");
    }

    /** Bursts of changing notes over noise, 44,100 Hz stereo: something like a busy programme. */
    private static float[] programme(int seconds, int rate) {
        Random r = new Random(7);
        float[] x = new float[seconds * rate];
        for (int s = 0; s < x.length; s += rate / 8) {
            double[] hz = {200 + r.nextInt(3000), 200 + r.nextInt(3000), 200 + r.nextInt(3000)};
            double loud = 0.05 + 0.2 * r.nextDouble();
            for (int i = s; i < Math.min(x.length, s + rate / 8); i++) {
                double v = 0.02 * r.nextGaussian();
                for (double h : hz) v += loud * Math.sin(2 * Math.PI * h * i / rate) * Math.exp(-6.0 * (i - s) / rate);
                x[i] = (float) Math.max(-1, Math.min(1, v));
            }
        }
        return x;
    }

    private static void wav(File f, float[] x, int rate) throws Exception {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + x.length * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + x.length * 4).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 2)
                .putInt(rate).putInt(rate * 4).putShort((short) 4).putShort((short) 16).put("data".getBytes()).putInt(x.length * 4);
        for (float v : x) { short s = (short) (v * 32767); b.putShort(s).putShort(s); }
        try (DataOutputStream o = new DataOutputStream(new FileOutputStream(f))) { o.write(b.array()); }
    }

    @Override public void onStart() {
        String name = "Device test";
        try {
            int rate = 44100, length = 90;
            float[] x = programme(length, rate);
            File source = new File(getTargetContext().getCacheDir(), name + ".wav");
            wav(source, x, rate);
            Titles.remove(getTargetContext(), name);
            double[] last = {0};
            Titles.prepare(getTargetContext(), Uri.fromFile(source), name, p -> last[0] = p);
            source.delete();
            check("listed when ready", Titles.all(getTargetContext()).contains(name), "" + Titles.all(getTargetContext()));
            EpisodeFingerprints e = Titles.open(getTargetContext(), name);
            check("length", Math.abs(e.duration() - length) < 0.02, e.duration() + " s, progress ended at " + last[0]);
            check("fingerprints", e.hashCount() > 1000, e.hashCount() + "");

            // Full quality: right rate, and the same sound as the original at places far apart, in any order.
            try (Sound full = Titles.sound(getTargetContext(), name, e)) {
                check("full quality kept", full.rate() == rate && full.channels() == 2, full.rate() + " Hz, " + full.channels() + " channels");
                for (int at : new int[] {70, 5, 40, 41, 0, 88}) {
                    long from = (long) at * rate;
                    int n = rate / 2, best = 0;
                    full.need(from - 200, from + n + 200);
                    double most = -1;
                    for (int lag = -200; lag <= 200; lag++) {
                        double dot = 0, a = 1e-9, b = 1e-9;
                        for (int i = 0; i < n; i++) {
                            double u = x[(int) from + i], v = full.at(from + i + lag, 1);
                            dot += u * v; a += u * u; b += v * v;
                        }
                        if (dot / Math.sqrt(a * b) > most) { most = dot / Math.sqrt(a * b); best = lag; }
                    }
                    check("full quality at " + at + " s", Math.abs(best) <= rate / 1000 && most > 0.9, "out by " + best + " samples, match " + most);
                }
            }

            // The TV: the same sound from 40 s in, quieter and with noise.
            SyncEngine engine = new SyncEngine(new FingerprintCatalog(Collections.singletonList(e)));
            engine.setSettleSeconds(SyncEngine.SETTLE_S);
            engine.setOnlyEpisode(0);
            Random r = new Random(1);
            float[] piece = new float[1600];
            double found = -1;
            long began = System.nanoTime();
            for (int i = 0; i < 250; i++) {
                for (int k = 0; k < 1600; k++) piece[k] = 0.3f * e.soundAt(40 * 16000L + i * 1600L + k) + 0.01f * (float) r.nextGaussian();
                engine.append(piece, (i + 1) * 0.1);
                if (found < 0 && engine.episode() >= 0) found = (i + 1) * 0.1;
            }
            double took = (System.nanoTime() - began) / 1e9, off = engine.positionAt(25) - 65;
            check("finds the place", found > 0 && found < 15, "after " + found + " s of sound");
            check("right place", Math.abs(off) < 0.03, "out by " + off + " s");
            check("fast enough", took < 12, took + " s for 25 s of sound");

            // Playing in time, from a made-up TV. Then the TV skips.
            SoundtrackPlayer player = new SoundtrackPlayer(Titles.sound(getTargetContext(), name, e));
            double t0 = SoundtrackPlayer.now();
            player.follow(10, t0, 1, true);
            player.start();
            Thread.sleep(6000);
            check("plays in time", Math.abs(player.lastOff) <= Timing.DRIFT, "out by " + player.lastOff + " s, started " + player.starts + " times");
            player.follow(50, SoundtrackPlayer.now(), 1, true);
            Thread.sleep(5000);
            check("in time after a skip", Math.abs(player.lastOff) <= Timing.DRIFT, "out by " + player.lastOff + " s, started " + player.starts + " times");
            player.follow(20, SoundtrackPlayer.now(), 25 / 23.976, true);
            Thread.sleep(6000);
            check("in time at another speed", Math.abs(player.lastOff) <= Timing.DRIFT, "out by " + player.lastOff + " s, started " + player.starts + " times");
            player.finish();
            player.join(2000);
            SoundtrackPlayer plain = new SoundtrackPlayer(Sound.plain(e));
            plain.follow(10, SoundtrackPlayer.now(), 1, true);
            plain.start();
            Thread.sleep(5000);
            check("plain sound in time", Math.abs(plain.lastOff) <= Timing.DRIFT, "out by " + plain.lastOff + " s");
            plain.finish();
            plain.join(2000);
            check("stops", !player.isAlive(), "");
        } catch (Throwable t) {
            check("no errors", false, android.util.Log.getStackTraceString(t));
        } finally {
            Titles.remove(getTargetContext(), name);
        }
        Bundle b = new Bundle();
        b.putString(REPORT_KEY_STREAMRESULT, "\n" + log + (failed == 0 ? "ALL PASSED" : failed + " FAILED") + "\n");
        finish(failed == 0 ? Activity.RESULT_OK : Activity.RESULT_CANCELED, b);
    }
}
