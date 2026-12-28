package com.andadapt.adsync;

import android.content.Context;
import android.database.Cursor;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.provider.OpenableColumns;

import com.andadapt.adsync.engine.EpisodeFingerprints;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.DoubleConsumer;

/** The saved soundtracks. Each is one fingerprint file, which also holds the sound that is played. */
final class Titles {
    private Titles() {}

    static File folder(Context c) { return new File(c.getFilesDir(), "titles"); }

    static List<String> all(Context c) {
        List<String> names = new ArrayList<>();
        String[] files = folder(c).list();
        if (files != null) for (String f : files) {
            // The key is saved last, so its presence means the rest is whole.
            if (f.endsWith(".fpkey")) names.add(f.substring(0, f.length() - 6));
        }
        Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    static EpisodeFingerprints open(Context c, String name) throws IOException {
        return EpisodeFingerprints.load(name, new File(folder(c), name + ".fp"));
    }

    /** What to play: full quality if it could be kept, otherwise the sound kept with the fingerprints. */
    static Sound sound(Context c, String name, EpisodeFingerprints e) {
        File f = new File(folder(c), name + ".sound");
        if (f.exists()) try { return new FullSound(f); } catch (IOException x) { /* use the plain one */ }
        return Sound.plain(e);
    }

    static void remove(Context c, String name) {
        new File(folder(c), name + ".sound").delete();
        new File(folder(c), name + ".fpkey").delete();
        new File(folder(c), name + ".fp").delete();
    }

    /** Remove what a preparation left behind when the app was closed during it. */
    static void tidy(Context c) {
        File[] files = folder(c).listFiles();
        if (files != null) for (File f : files) if (f.getName().endsWith(".tmp")) f.delete();
    }

    /** The chosen file's name without its ending, safe to use as a file name. */
    static String nameOf(Context c, Uri uri) {
        String name = null;
        try (Cursor q = c.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (q != null && q.moveToFirst()) name = q.getString(0);
        } catch (RuntimeException e) {
            // Some file apps don't give a name.
        }
        if (name == null) name = uri.getLastPathSegment();
        if (name == null) name = "Soundtrack";
        name = name.replaceAll("[/\\\\\\p{Cntrl}]", " ").trim();
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        while (name.startsWith(".")) name = name.substring(1);
        if (name.length() > 80) name = name.substring(0, 80).trim();
        return name.isEmpty() ? "Soundtrack" : name;
    }

    /** Decode a soundtrack and save its fingerprints. progress goes from 0 to 1. */
    static void prepare(Context c, Uri uri, String name, DoubleConsumer progress) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        File full = new File(folder(c), name + ".sound"), part = new File(folder(c), name + ".sound.tmp");
        // Only the name matters: the file itself isn't copied.
        try (EpisodeFingerprints.Builder b = new EpisodeFingerprints.Builder(new File(name + ".audio"), folder(c))) {
            ex.setDataSource(c, uri, null);
            MediaFormat format = null;
            for (int i = 0; i < ex.getTrackCount() && format == null; i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { ex.selectTrack(i); format = f; }
            }
            if (format == null) throw new IOException("There's no sound in this file.");
            long length = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();
            boolean kept = decode(ex, codec, length, b, part, p -> progress.accept(0.75 * p));
            full.delete();
            EpisodeFingerprints e = b.finish(p -> progress.accept(0.75 + 0.25 * p));
            // Full quality is a bonus: if anything about it fails, the title still works without.
            try {
                if (kept && FullSound.measureDelay(part, e)) part.renameTo(full);
            } catch (IOException | RuntimeException x) {
                android.util.Log.w("ADSync", "No full quality sound", x);
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new IOException("This kind of file can't be read.", e);
        } finally {
            part.delete();
            if (codec != null) codec.release();
            ex.release();
        }
    }

    /** The two sides of a sample, from however many channels there are. */
    static float side(float[] x, int from, int channels, int side) {
        if (channels <= 2) return x[from + Math.min(side, channels - 1)];
        // Front, centre, back: the usual order for 5.1. The centre carries the speech.
        if (channels >= 6) return (x[from + side] + 0.7f * x[from + 2] + 0.7f * x[from + 4 + side]) / 2.4f;
        float sum = 0;
        for (int c = 0; c < channels; c++) sum += x[from + c];
        return sum / channels;
    }

    /** Returns whether the full quality sound was saved in `full`. */
    private static boolean decode(MediaExtractor ex, MediaCodec codec, long length, EpisodeFingerprints.Builder b,
                                  File full, DoubleConsumer progress) throws IOException {
        FullSound.Writer[] writer = {null};
        try {
            decode(ex, codec, length, b, full, writer, progress);
            if (writer[0] == null) return false;
            try {
                writer[0].finish();
                return true;
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("ADSync", "Full quality not kept", e);
                return false;
            }
        } finally {
            if (writer[0] != null) writer[0].close();
        }
    }

    private static void decode(MediaExtractor ex, MediaCodec codec, long length, EpisodeFingerprints.Builder b,
                               File full, FullSound.Writer[] writer, DoubleConsumer progress) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        Resampler resampler = null;
        int rate = 0, channels = 1, encoding = AudioFormat.ENCODING_PCM_16BIT;
        boolean fed = false, any = false;
        float[] mono = new float[0], all = new float[0];
        short[] sides = new short[0];
        while (true) {
            if (!fed) {
                int i = codec.dequeueInputBuffer(10_000);
                if (i >= 0) {
                    int n = ex.readSampleData(codec.getInputBuffer(i), 0);
                    if (n < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        fed = true;
                    } else {
                        codec.queueInputBuffer(i, 0, n, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
            }
            int o = codec.dequeueOutputBuffer(info, 10_000);
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = codec.getOutputFormat();
                int newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                if (resampler != null && newRate != rate) throw new IOException("The sample rate changes part-way through.");
                rate = newRate;
                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                encoding = f.containsKey(MediaFormat.KEY_PCM_ENCODING) ? f.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) throw new IOException("This kind of file can't be read.");
                if (resampler == null) resampler = new Resampler(rate);
            }
            if (o < 0) continue;
            if (info.size > 0 && resampler != null) {
                ByteBuffer buf = codec.getOutputBuffer(o);
                buf.position(info.offset).limit(info.offset + info.size);
                buf.order(ByteOrder.nativeOrder());
                boolean isFloat = encoding == AudioFormat.ENCODING_PCM_FLOAT;
                int frames = info.size / (isFloat ? 4 : 2) / channels;
                if (mono.length < frames) mono = new float[frames];
                FloatBuffer floats = isFloat ? buf.asFloatBuffer() : null;
                ShortBuffer shorts = isFloat ? null : buf.asShortBuffer();
                if (all.length < frames * channels) all = new float[frames * channels];
                for (int k = 0; k < frames * channels; k++) all[k] = isFloat ? floats.get() : shorts.get() / 32768f;
                for (int f = 0; f < frames; f++) {
                    float sum = 0;
                    for (int ch = 0; ch < channels; ch++) sum += all[f * channels + ch];
                    mono[f] = sum / channels;
                }
                int out = Math.min(channels, 2);
                try {
                    if (!any && FullSound.Writer.canStore(rate)) writer[0] = new FullSound.Writer(full, rate, out);
                    if (writer[0] != null) {
                        if (sides.length < frames * out) sides = new short[frames * out];
                        for (int f = 0; f < frames; f++) for (int s = 0; s < out; s++) {
                            sides[f * out + s] = (short) (32767 * Math.max(-1, Math.min(1, side(all, f * channels, channels, s))));
                        }
                        writer[0].add(sides, frames);
                    }
                } catch (IOException | RuntimeException e) {
                    android.util.Log.w("ADSync", "Full quality not kept", e);
                    if (writer[0] != null) writer[0].close();
                    writer[0] = null;
                }
                resampler.add(mono, frames, (x, n) -> b.add(x, 0, n));
                any = true;
                if (length > 0) progress.accept(Math.min(1, (double) info.presentationTimeUs / length));
            }
            boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            codec.releaseOutputBuffer(o, false);
            if (end) break;
        }
        if (!any) throw new IOException("There's no sound in this file.");
        resampler.finish((x, n) -> b.add(x, 0, n));
    }
}
