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

    static void remove(Context c, String name) {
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
            decode(ex, codec, length, b, p -> progress.accept(0.65 * p));
            b.finish(p -> progress.accept(0.65 + 0.35 * p));
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new IOException("This kind of file can't be read.", e);
        } finally {
            if (codec != null) codec.release();
            ex.release();
        }
    }

    private static void decode(MediaExtractor ex, MediaCodec codec, long length, EpisodeFingerprints.Builder b,
                               DoubleConsumer progress) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        Resampler resampler = null;
        int rate = 0, channels = 1, encoding = AudioFormat.ENCODING_PCM_16BIT;
        boolean fed = false, any = false;
        float[] mono = new float[0];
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
                for (int f = 0; f < frames; f++) {
                    float sum = 0;
                    for (int ch = 0; ch < channels; ch++) sum += isFloat ? floats.get() : shorts.get() / 32768f;
                    mono[f] = sum / channels;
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
