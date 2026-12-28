package com.andadapt.adsync;

import com.andadapt.adsync.engine.EpisodeFingerprints;

/** Something to play, read from any place. Used on one thread. */
interface Sound extends AutoCloseable {
    int rate();
    int channels();
    /** Make samples from..to (sample times, all channels) ready for `at`. */
    void need(long from, long to);
    /** One sample, from -1 to 1; silence outside the soundtrack. */
    float at(long i, int channel);
    @Override void close();

    /** The mono sound kept with the fingerprints: duller, but always there. */
    static Sound plain(EpisodeFingerprints e) {
        return new Sound() {
            @Override public int rate() { return Resampler.OUT; }
            @Override public int channels() { return 1; }
            @Override public void need(long from, long to) {}
            @Override public float at(long i, int channel) { return e.soundAt(i); }
            @Override public void close() {}
        };
    }
}
