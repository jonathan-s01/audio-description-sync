package com.andadapt.adsync;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

/** Watching one title. */
public final class WatchActivity extends Activity {
    private static final int STEP = 25;         // milliseconds
    private String title;
    private TextView status, news, timing;
    private Button start, pause, resync;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Screen s = new Screen(this);
        status = s.text("");
        start = s.button("", this::startOrStop);
        pause = s.button("", () -> WatchService.send(this, WatchService.paused ? WatchService.RESUME : WatchService.PAUSE));
        resync = s.button(getString(R.string.resync), () -> WatchService.send(this, WatchService.RESYNC));
        // The status changes every second, so only this, the last real change, is spoken by itself.
        news = s.text("");
        news.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        s.button(getString(R.string.earlier), () -> adjust(-STEP));
        s.button(getString(R.string.later), () -> adjust(STEP));
        timing = s.text("");
        timing.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        s.text(getString(R.string.watch_help));
        open(getIntent());
        if (getActionBar() != null) getActionBar().setDisplayHomeAsUpEnabled(true);
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); open(i); draw(); }

    private void open(Intent i) { title = i.getStringExtra(WatchService.TITLE); setTitle(title); showTiming(); }

    @Override protected void onStart() { super.onStart(); WatchService.watcher = this::draw; draw(); }
    @Override protected void onStop() { WatchService.watcher = null; super.onStop(); }

    private boolean listening() { return title != null && title.equals(WatchService.title); }

    private void startOrStop() {
        if (listening()) { WatchService.send(this, WatchService.STOP); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(Build.VERSION.SDK_INT >= 33
                    ? new String[] {Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[] {Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        startForegroundService(new Intent(this, WatchService.class).setAction(WatchService.START).putExtra(WatchService.TITLE, title));
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startOrStop();
        else news.setText(R.string.mic_needed);
    }

    private void adjust(int by) {
        int ms = Math.max(-1000, Math.min(1000, WatchService.adjustment(this) + by));
        WatchService.prefs(this).edit().putInt("adjustment", ms).apply();
        if (listening()) WatchService.send(this, WatchService.ADJUST);
        showTiming();
    }

    private void showTiming() {
        int ms = WatchService.adjustment(this);
        timing.setText(ms == 0 ? getString(R.string.on_time) : getString(ms > 0 ? R.string.plays_later : R.string.plays_earlier, Math.abs(ms)));
    }

    private void draw() {
        boolean on = listening();
        set(status, on ? WatchService.status : getString(R.string.not_listening));
        if (!WatchService.news.isEmpty()) set(news, WatchService.news);
        set(start, getString(on ? R.string.stop : R.string.start));
        set(pause, getString(on && WatchService.paused ? R.string.resume : R.string.pause));
        pause.setEnabled(on);
        resync.setEnabled(on);
    }

    private static void set(TextView v, String s) { if (!s.contentEquals(v.getText())) v.setText(s); }
}
