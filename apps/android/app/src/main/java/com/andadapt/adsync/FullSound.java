package com.andadapt.adsync;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import com.andadapt.adsync.engine.EpisodeFingerprints;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;

/**
 * The soundtrack in full quality, compressed (AAC), in a file of our own: every packet holds 1,024
 * samples and its place is listed, so any moment can be found exactly. Android's own way of moving
 * about in an MP3 can be out by a noticeable amount.
 */
final class FullSound implements Sound {
    private static final int PACKET = 1024, MAGIC = 0x41445331;
    private static final String AAC = MediaFormat.MIMETYPE_AUDIO_AAC;

    /** Compresses the sound while it's being prepared. */
    static final class Writer implements AutoCloseable {
        private final RandomAccessFile out;
        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final int rate, channels;
        private long[] places = new long[4096];
        private int count;
        private byte[] setup;
        private long frames;

        static boolean canStore(int rate) { return rate >= 16000 && rate <= 48000; }

        Writer(File f, int rate, int channels) throws IOException {
            this.rate = rate;
            this.channels = channels;
            out = new RandomAccessFile(f, "rw");
            MediaCodec c = null;
            try {
                out.setLength(0);
                c = MediaCodec.createEncoderByType(AAC);
                MediaFormat m = MediaFormat.createAudioFormat(AAC, rate, channels);
                m.setInteger(MediaFormat.KEY_BIT_RATE, 80_000 * channels);
                m.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                c.configure(m, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                c.start();
            } catch (IOException | RuntimeException e) {
                if (c != null) c.release();
                out.close();
                throw e;
            }
            codec = c;
        }

        /** x holds count samples for each channel in turn. */
        void add(short[] x, int count) throws IOException {
            int done = 0, all = count * channels;
            while (done < all) {
                int i = codec.dequeueInputBuffer(10_000);
                if (i >= 0) {
                    ByteBuffer b = codec.getInputBuffer(i).order(ByteOrder.nativeOrder());
                    int n = Math.min(all - done, b.capacity() / 2 / channels * channels);
                    b.clear();
                    b.asShortBuffer().put(x, done, n);
                    codec.queueInputBuffer(i, 0, n * 2, frames * 1_000_000 / rate, 0);
                    done += n;
                    frames += n / channels;
                }
                drain(0);
            }
        }

        private boolean drain(long wait) throws IOException {
            int o;
            while ((o = codec.dequeueOutputBuffer(info, wait)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    ByteBuffer c = codec.getOutputFormat().getByteBuffer("csd-0");
                    if (c != null) { setup = new byte[c.remaining()]; c.duplicate().get(setup); }
                }
                if (o < 0) continue;
                byte[] b = new byte[info.size];
                ByteBuffer buf = codec.getOutputBuffer(o);
                buf.position(info.offset).limit(info.offset + info.size);
                buf.get(b);
                boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) setup = b;
                else if (b.length > 0) {
                    if (count == places.length) places = Arrays.copyOf(places, count * 2);
                    places[count++] = out.getFilePointer();
                    out.write(b);
                }
                codec.releaseOutputBuffer(o, false);
                if (end) return true;
            }
            return false;
        }

        void finish() throws IOException {
            long until = System.nanoTime() + 10_000_000_000L;
            boolean told = false;
            while (true) {
                if (!told) {
                    int i = codec.dequeueInputBuffer(10_000);
                    if (i >= 0) { codec.queueInputBuffer(i, 0, 0, frames * 1_000_000 / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM); told = true; }
                }
                if (drain(10_000)) break;
                if (System.nanoTime() > until) throw new IOException("The encoder didn't finish");
            }
            if (setup == null || count == 0) throw new IOException("The encoder gave nothing");
            long list = out.getFilePointer();
            ByteBuffer b = ByteBuffer.allocate(count * 8 + setup.length + 40);
            for (int i = 0; i < count; i++) b.putLong(places[i]);
            b.put(setup);
            b.putInt(0);                    // the delay, filled in by setDelay
            b.putInt(setup.length).putInt(count).putInt(rate).putInt(channels).putLong(frames).putLong(list).putInt(MAGIC);
            out.write(b.array());
        }

        @Override public void close() throws IOException { codec.release(); out.close(); }
    }

    private final RandomAccessFile file;
    private final MediaCodec codec;
    private final int rate, channels, count;
    private final long frames, list;
    private final long[] places;
    private int delay;                      // samples that encoding and decoding put before the sound

    // What's decoded now: `have` samples starting at sample `start` of the decoder's sound.
    private float[] buf = new float[0];
    private long start;
    private int have, nextPacket;
    private boolean fresh = true, broken;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    FullSound(File f) throws IOException {
        file = new RandomAccessFile(f, "r");
        MediaCodec c = null;
        try {
            long end = file.length();
            if (end < 40) throw new IOException("Damaged");
            file.seek(end - 40);
            delay = file.readInt();
            int setup = file.readInt();
            count = file.readInt();
            rate = file.readInt();
            channels = file.readInt();
            frames = file.readLong();
            list = file.readLong();
            if (file.readInt() != MAGIC || count <= 0 || setup < 0 || list + count * 8L + setup + 40 != end) throw new IOException("Damaged");
            byte[] b = new byte[count * 8 + setup];
            file.seek(list);
            file.readFully(b);
            places = new long[count];
            ByteBuffer.wrap(b).asLongBuffer().get(places);
            c = MediaCodec.createDecoderByType(AAC);
            MediaFormat m = MediaFormat.createAudioFormat(AAC, rate, channels);
            m.setByteBuffer("csd-0", ByteBuffer.wrap(Arrays.copyOfRange(b, count * 8, b.length)));   // a copy: Android ignores where a slice starts
            c.configure(m, null, null, 0);
            c.start();
        } catch (IOException | RuntimeException e) {
            if (c != null) c.release();
            file.close();
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
        codec = c;
    }

    @Override public int rate() { return rate; }
    @Override public int channels() { return channels; }

    @Override public float at(long i, int channel) {
        long k = i + delay - start;
        return i < 0 || i >= frames || k < 0 || k >= have ? 0 : buf[(int) k * channels + channel];
    }

    @Override public void need(long from, long to) {
        from = Math.max(0, from) + delay;
        to = Math.min(frames, to) + delay;
        if (to <= from || broken) return;
        try {
            if (from < start || from > start + have + rate || fresh) seek(from);
            if (from - start > 2L * rate) {                     // drop what has been played
                int drop = (int) Math.min(have, from - start - rate / 10);
                System.arraycopy(buf, drop * channels, buf, 0, (have - drop) * channels);
                have -= drop;
                start += drop;
            }
            long until = System.nanoTime() + 2_000_000_000L;
            while (start + have < to && nextPacket <= count && System.nanoTime() < until) decode();
        } catch (IOException | RuntimeException e) {
            android.util.Log.w("ADSync", "Full quality sound stopped", e);
            broken = true;                                      // silence, not a crash
        }
    }

    private void seek(long from) {
        if (!fresh) codec.flush();
        fresh = false;
        // Each packet needs the one before it, so start a few early.
        nextPacket = (int) Math.max(0, Math.min(count - 1, from / PACKET - 4));
        start = (long) nextPacket * PACKET;
        have = 0;
    }

    private void decode() throws IOException {
        int i = nextPacket < count ? codec.dequeueInputBuffer(0) : -1;
        if (i >= 0) {
            long a = places[nextPacket], b = nextPacket + 1 < count ? places[nextPacket + 1] : list;
            byte[] x = new byte[(int) (b - a)];
            file.seek(a);
            file.readFully(x);
            ByteBuffer in = codec.getInputBuffer(i);
            in.clear();
            in.put(x);
            codec.queueInputBuffer(i, 0, x.length, (long) nextPacket * PACKET * 1_000_000 / rate, 0);
            nextPacket++;
        }
        int o = codec.dequeueOutputBuffer(info, 5_000);
        if (o < 0) { if (nextPacket == count && i < 0 && o == MediaCodec.INFO_TRY_AGAIN_LATER) nextPacket++; return; }
        ByteBuffer out = codec.getOutputBuffer(o).order(ByteOrder.nativeOrder());
        out.position(info.offset).limit(info.offset + info.size);
        ShortBuffer s = out.asShortBuffer();
        int n = s.remaining() / channels;
        // Phones differ in what they give first after a move, so go by the time on the first piece.
        if (have == 0 && n > 0) start = Math.round(info.presentationTimeUs * (double) rate / 1_000_000);
        if (buf.length < (have + n) * channels) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, (have + n) * channels));
        for (int k = 0; k < n * channels; k++) buf[have * channels + k] = s.get() / 32768f;
        have += n;
        codec.releaseOutputBuffer(o, false);
    }

    @Override public void close() {
        codec.release();
        try { file.close(); } catch (IOException e) { /* only reading */ }
    }

    /**
     * Measure the delay on this phone by comparing with the sound kept with the fingerprints, after
     * moving to three different places. False if they don't agree, and the plain sound should be used.
     */
    static boolean measureDelay(File f, EpisodeFingerprints e) throws IOException {
        int lagMax = Resampler.OUT / 5, n = Resampler.OUT / 2, agreed = 0;
        double sum = 0, first = 0;
        int rate;
        try (FullSound s = new FullSound(f)) {
            s.delay = 0;
            rate = s.rate;
            for (int part = 1; part <= 9 && agreed < 3; part++) {
                long at = e.soundLength() / 10L * part;
                double loud = 0;
                for (int i = 0; i < n; i++) loud += e.soundAt(at + i) * e.soundAt(at + i);
                if (loud / n < 1e-5) continue;                  // nearly silent: can't be compared
                long from = at * rate / Resampler.OUT;
                int length = (int) ((long) (n + lagMax) * rate / Resampler.OUT);
                s.need(from, from + length);
                float[] mono = new float[length], y = new float[n + lagMax + 16];
                for (int i = 0; i < length; i++) for (int c = 0; c < s.channels; c++) mono[i] += s.at(from + i, c) / s.channels;
                int[] got = {0};
                Resampler r = new Resampler(rate);
                Resampler.Sink sink = (z, k) -> { k = Math.min(k, y.length - got[0]); System.arraycopy(z, 0, y, got[0], k); got[0] += k; };
                r.add(mono, length, sink);
                r.finish(sink);
                double best = 0;
                int lag = -1;
                for (int l = 0; l < lagMax; l++) {
                    double dot = 0, power = 1e-9;
                    for (int i = 0; i < n; i++) { dot += y[l + i] * e.soundAt(at + i); power += y[l + i] * y[l + i]; }
                    double match = dot / Math.sqrt(power * loud);
                    if (match > best) { best = match; lag = l; }
                }
                android.util.Log.i("ADSync", "Full quality delay near " + at / Resampler.OUT + " s: " + lag + ", match " + best);
                if (best < 0.8) return false;
                if (agreed == 0) first = lag;
                if (Math.abs(lag - first) > Resampler.OUT / 500) return false;      // 2 ms
                sum += lag;
                agreed++;
            }
        }
        if (agreed < 2) return false;
        try (RandomAccessFile w = new RandomAccessFile(f, "rw")) {
            w.seek(w.length() - 40);
            w.writeInt((int) Math.round(sum / agreed * rate / Resampler.OUT));
        }
        return true;
    }
}
