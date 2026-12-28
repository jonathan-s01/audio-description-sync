package com.andadapt.adsync;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;

import com.andadapt.adsync.engine.EpisodeFingerprints;

/**
 * Plays the soundtrack in time with the TV, on its own thread. Android says which sample is being heard
 * and when, so the difference from the TV is measured, headphones' delay included, not guessed.
 */
final class SoundtrackPlayer extends Thread {
    private static final int SR = Resampler.OUT, PIECE = SR / 50;

    /** Where the TV is: soundtrack time ref at clock time wall (seconds, System.nanoTime), moving at rate. */
    private static final class Place {
        final double ref, wall, rate;
        final boolean confident;
        Place(double ref, double wall, double rate, boolean confident) {
            this.ref = ref; this.wall = wall; this.rate = rate; this.confident = confident;
        }
    }

    private final EpisodeFingerprints sound;
    private volatile Place place;
    private volatile double adjustment;      // seconds; more than 0 plays later
    private volatile boolean running = true, muted;
    /** For tests: how far the TV was ahead of what was heard at the last measurement. */
    volatile double lastOff = Double.NaN;
    volatile int starts;

    private AudioTrack track;
    private double startRef, rate, lead = 0.2;
    private long written, startedAt;
    private final Timing timing = new Timing();

    SoundtrackPlayer(EpisodeFingerprints sound) { super("Soundtrack"); this.sound = sound; }

    static double now() { return System.nanoTime() / 1e9; }

    void follow(double ref, double wall, double rate, boolean confident) { place = new Place(ref, wall, rate, confident); }
    void silence() { place = null; }
    void setAdjustment(double seconds) { adjustment = seconds; }
    void setMuted(boolean on) { muted = on; }
    void finish() { running = false; interrupt(); }

    @Override public void run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        try {
            while (running) {
                Place p = place;
                if (p == null || muted) { end(); Thread.sleep(20); continue; }
                if (track == null) {
                    if (!p.confident) { Thread.sleep(20); continue; }
                    begin(p);
                }
                write();
                check(p);
            }
        } catch (InterruptedException e) {
            // finish() was called.
        } finally {
            end();
        }
    }

    private double tvAt(Place p, double t) { return p.ref + (t - adjustment - p.wall) * p.rate; }

    private void begin(Place p) {
        int least = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(least, SR / 4 * 4)).build();
        rate = p.rate;
        written = 0;
        timing.reset();
        startRef = tvAt(p, now() + lead);
        startedAt = System.nanoTime();
        track.play();
        starts++;
    }

    private void write() {
        float[] x = new float[PIECE];
        for (int i = 0; i < PIECE; i++) {
            double at = startRef * SR + (written + i) * rate;
            long w = (long) Math.floor(at);
            float f = (float) (at - w);
            if (f == 0) { x[i] = sound.soundAt(w); continue; }
            // A curve through four samples: smooth enough for the 4% speed changes this is for.
            float a = sound.soundAt(w - 1), b = sound.soundAt(w), c = sound.soundAt(w + 1), d = sound.soundAt(w + 2);
            x[i] = b + 0.5f * f * (c - a + f * (2 * a - 5 * b + 4 * c - d + f * (3 * (b - c) + d - a)));
        }
        if (written < SR / 50) for (int i = 0; i < PIECE; i++) x[i] *= (float) (written + i) / (SR / 50);  // no click
        int n = track.write(x, 0, PIECE, AudioTrack.WRITE_BLOCKING);
        if (n < 0) end(); else written += n;              // the headphones changed: start again
    }

    private void check(Place p) {
        if (track == null) return;
        if (p.rate != rate) { end(); return; }
        AudioTimestamp ts = new AudioTimestamp();
        // The first measurements after starting can be rough.
        if (System.nanoTime() - startedAt < 400_000_000L || !track.getTimestamp(ts) || ts.framePosition <= 0) return;
        double t = ts.nanoTime / 1e9, heard = startRef + ts.framePosition * rate / SR, off = tvAt(p, t) - heard;
        lastOff = off;
        if (timing.shouldMove(off, p.confident, now())) {
            // Aim better next time, unless the TV itself jumped.
            if (Math.abs(off) < 1.5) lead = Math.max(0, Math.min(2, lead + off / rate));
            end();
        }
    }

    private void end() {
        if (track == null) return;
        try { track.pause(); track.flush(); } catch (IllegalStateException e) { /* it had already stopped */ }
        track.release();
        track = null;
    }
}
