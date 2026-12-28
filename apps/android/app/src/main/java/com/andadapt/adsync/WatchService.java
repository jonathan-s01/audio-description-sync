package com.andadapt.adsync;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.andadapt.adsync.engine.EpisodeFingerprints;
import com.andadapt.adsync.engine.FingerprintCatalog;
import com.andadapt.adsync.engine.SpeedVariant;
import com.andadapt.adsync.engine.SyncEngine;
import com.andadapt.adsync.engine.SyncEvent;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Listens to the TV and plays the soundtrack in time with it, with the screen off too. */
public final class WatchService extends Service {
    static final String START = "start", STOP = "stop", PAUSE = "pause", RESUME = "resume", RESYNC = "resync", ADJUST = "adjust", TITLE = "title";
    private static final int SR = Resampler.OUT, NOTE = 1;

    /** What the Watch screen shows. Used on the main thread only. */
    interface Watcher { void changed(); }
    static Watcher watcher;
    static String title;                    // null when not listening
    static boolean paused;
    static String status = "";              // now
    static String news = "";                // the last change worth speaking

    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private boolean pausedByOther;          // a call or another app took over the sound

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("watch", MODE_PRIVATE); }

    static void send(Context c, String action) { c.startService(new Intent(c, WatchService.class).setAction(action)); }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String action = i == null ? STOP : i.getAction();
        if (START.equals(action)) begin(i.getStringExtra(TITLE));
        else if (listener == null) stopSelf();
        else if (STOP.equals(action)) finish(getString(R.string.not_listening));
        else if (PAUSE.equals(action)) { pausedByOther = false; pause(true); }
        else if (RESUME.equals(action)) { pausedByOther = false; pause(false); }
        else if (RESYNC.equals(action)) {
            pausedByOther = false; paused = false;
            listener.ask.add(e -> e.resync(false));
            show(getString(R.string.finding), true);
        } else if (ADJUST.equals(action)) listener.player.setAdjustment(adjustment(this) / 1000.0);
        return START_NOT_STICKY;
    }

    static int adjustment(Context c) { return prefs(c).getInt("adjustment", 0); }

    private void begin(String name) {
        if (listener != null) end();
        title = name;
        paused = false;
        pausedByOther = false;
        status = getString(R.string.finding);
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("watch", getString(R.string.channel), NotificationManager.IMPORTANCE_LOW));
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTE, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTE, notification());
        }
        EpisodeFingerprints sound;
        try {
            sound = Titles.open(this, name);
        } catch (IOException e) {
            finish(getString(R.string.open_failed));
            return;
        }
        audio = getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                .setOnAudioFocusChangeListener(this::focusChanged, main).build();
        audio.requestAudioFocus(focus);
        listener = new Listener(name, sound);
        listener.start();
        show(status, true);
    }

    private void focusChanged(int change) {
        if (listener == null) return;
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            if (pausedByOther) { pausedByOther = false; pause(false); }
        } else if (change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && !paused) {
            // After a short interruption (a call) it carries on by itself; otherwise the viewer presses Resume.
            pausedByOther = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
            pause(true);
        }
    }

    private void pause(boolean on) {
        if (on == paused) return;
        paused = on;
        if (!on) audio.requestAudioFocus(focus);
        listener.ask.add(e -> { if (on) e.pause(); else e.resync(true); });
        show(getString(on ? R.string.paused : R.string.finding), true);
        getSystemService(NotificationManager.class).notify(NOTE, notification());
    }

    private void show(String text, boolean speak) {
        status = text;
        if (speak) news = text;
        if (watcher != null) watcher.changed();
    }

    private void finish(String why) {
        end();
        title = null;
        paused = false;
        show(why, true);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void end() {
        if (listener != null) listener.finish();
        listener = null;
        if (audio != null && focus != null) audio.abandonAudioFocusRequest(focus);
    }

    @Override public void onDestroy() {
        if (listener != null) { end(); title = null; show(getString(R.string.not_listening), false); }
        super.onDestroy();
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, WatchActivity.class).putExtra(TITLE, title),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, "watch").setSmallIcon(R.drawable.icon).setContentTitle(title)
                .setContentText(getString(paused ? R.string.pause : R.string.channel)).setContentIntent(open).setOngoing(true)
                .addAction(button(paused ? RESUME : PAUSE, paused ? R.string.resume : R.string.pause))
                .addAction(button(STOP, R.string.stop)).build();
    }

    private Notification.Action button(String action, int label) {
        PendingIntent p = PendingIntent.getService(this, action.hashCode(), new Intent(this, WatchService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, getString(label), p).build();
    }

    static String clock(double t) {
        int s = (int) Math.max(0, t);
        return s >= 3600 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(java.util.Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    /** Without headphones the phone would hear its own soundtrack and follow itself. */
    static boolean headphones(AudioManager a) {
        for (AudioDeviceInfo d : a.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            switch (d.getType()) {
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_HEARING_AID: case AudioDeviceInfo.TYPE_BLE_HEADSET:
                    return true;
                default:
            }
        }
        return false;
    }

    private interface Ask { void to(SyncEngine e); }

    /** The microphone, the engine and the player. The engine is only ever used on this thread. */
    private final class Listener extends Thread {
        final ConcurrentLinkedQueue<Ask> ask = new ConcurrentLinkedQueue<>();
        final SoundtrackPlayer player;
        private final String name;
        private final SyncEngine engine;
        private volatile boolean running = true;
        private boolean wasFollowing, hadHeadphones = true;
        private double lastShown;

        Listener(String name, EpisodeFingerprints sound) {
            super("Listener");
            this.name = name;
            player = new SoundtrackPlayer(Titles.sound(WatchService.this, name, sound));
            player.setAdjustment(adjustment(WatchService.this) / 1000.0);
            engine = new SyncEngine(new FingerprintCatalog(Collections.singletonList(sound)));
            engine.setSettleSeconds(SyncEngine.SETTLE_S);
            engine.setOnlyEpisode(0);
            engine.setMatchSpeed(true);
            engine.startVariant(SpeedVariant.named(prefs(WatchService.this).getString("speed " + name, "")));
            engine.onEvent(this::heard);
        }

        void finish() { running = false; player.finish(); }

        private void tell(int text, Object... args) {
            String s = getString(text, args);
            main.post(() -> { if (listener == this && !paused) show(s, true); });
        }

        private void heard(SyncEvent e) {
            if (e.kind.equals("speed")) prefs(WatchService.this).edit().putString("speed " + name, e.state).apply();
        }

        @SuppressLint("MissingPermission")      // the Watch screen asks first; without it, the recorder fails to start
        @Override public void run() {
            AudioRecord mic = null;
            PowerManager.WakeLock awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "adsync:watch");
            try {
                awake.acquire(6 * 60 * 60 * 1000L);
                int least = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
                // Room for 4 seconds, so a slow look-up loses nothing. Voice recognition: no noise removal.
                mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_FLOAT, Math.max(least, 4 * SR * 4));
                mic.startRecording();
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException();
                player.start();
                listen(mic);
            } catch (IllegalStateException | IllegalArgumentException | SecurityException | UnsupportedOperationException e) {
                main.post(() -> { if (listener == this) WatchService.this.finish(getString(R.string.mic_failed)); });
            } finally {
                player.finish();
                if (mic != null) mic.release();
                if (awake.isHeld()) awake.release();
            }
        }

        private void listen(AudioRecord mic) {
            float[] piece = new float[SR / 10];
            AudioTimestamp ts = new AudioTimestamp();
            long read = 0;
            while (running) {
                int n = mic.read(piece, 0, piece.length, AudioRecord.READ_BLOCKING);
                if (n < 0) throw new IllegalStateException();
                if (n == 0) continue;
                read += n;
                double wall = SoundtrackPlayer.now();
                if (mic.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    double t = ts.nanoTime / 1e9 + (double) (read - ts.framePosition) / SR;
                    if (Math.abs(t - wall) < 5) wall = t;
                }
                Ask a;
                while ((a = ask.poll()) != null) a.to(engine);
                if (!engine.paused()) engine.append(n == piece.length ? piece : java.util.Arrays.copyOf(piece, n), wall);
                boolean ears = headphones(audio);
                player.setMuted(!ears);
                boolean following = engine.episode() >= 0;
                if (following) player.follow(engine.positionAt(wall), wall, engine.variant().rate, engine.confident()); else player.silence();
                report(following, ears, following ? engine.positionAt(wall) : 0, wall);
            }
        }

        private void report(boolean following, boolean ears, double at, double now) {
            if (engine.paused()) { wasFollowing = false; return; }
            if (ears != hadHeadphones) {
                hadHeadphones = ears;
                if (!ears) tell(R.string.no_headphones);
            }
            if (following != wasFollowing) {
                wasFollowing = following;
                lastShown = now;
                if (following && ears) tell(R.string.found, clock(at)); else if (!following) tell(R.string.lost);
            } else if (now - lastShown >= 1) {
                lastShown = now;
                String s = !ears ? getString(R.string.no_headphones) : !following ? getString(R.string.finding)
                        : engine.confident() ? getString(R.string.following, clock(at)) : getString(R.string.checking);
                main.post(() -> { if (listener == this && !paused) show(s, false); });
            }
        }
    }
}
