package com.andadapt.adsync;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** The soundtracks, and adding one. */
public final class LibraryActivity extends Activity {
    private static final int PICK = 1;
    // Preparing carries on while the screen is turned or closed, so it isn't kept in the activity.
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static LibraryActivity showing;
    private static String preparing, message = "";
    private static int percent;

    private Screen screen;
    private LinearLayout list;
    private TextView news;
    private ProgressBar bar;
    private Button add;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Screen s = screen = new Screen(this);
        s.text(getString(R.string.library_help));
        add = s.button(getString(R.string.add), () -> startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"), PICK));
        news = s.text("");
        news.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        s.column.addView(bar);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        s.column.addView(list);
        if (preparing == null) Titles.tidy(this);
    }

    @Override protected void onStart() { super.onStart(); showing = this; draw(); }
    @Override protected void onStop() { if (showing == this) showing = null; super.onStop(); }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request != PICK || result != RESULT_OK || data == null || data.getData() == null || preparing != null) return;
        prepare(getApplicationContext(), data.getData());
    }

    private static void prepare(Context app, Uri uri) {
        String name = Titles.nameOf(app, uri);
        if (Titles.all(app).contains(name)) { message = app.getString(R.string.already, name); redraw(); return; }
        preparing = name;
        percent = 0;
        message = app.getString(R.string.preparing, name);
        redraw();
        new Thread(() -> {
            String done;
            try {
                Titles.prepare(app, uri, name, p -> MAIN.post(() -> {
                    int now = (int) (p * 100);
                    if (now != percent) { percent = now; if (showing != null) showing.bar.setProgress(now); }
                }));
                done = app.getString(R.string.prepared, name);
            } catch (Exception | OutOfMemoryError e) {
                done = app.getString(R.string.prepare_failed, name, e.getMessage() == null ? "" : e.getMessage());
            }
            String text = done;
            MAIN.post(() -> { preparing = null; message = text; redraw(); });
        }, "Prepare").start();
    }

    private static void redraw() { if (showing != null) showing.draw(); }

    private void draw() {
        if (!message.contentEquals(news.getText())) news.setText(message);
        news.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        bar.setVisibility(preparing == null ? View.GONE : View.VISIBLE);
        bar.setProgress(percent);
        add.setEnabled(preparing == null);
        list.removeAllViews();
        java.util.List<String> names = Titles.all(this);
        if (names.isEmpty() && preparing == null) {
            TextView t = new TextView(this);
            t.setText(R.string.none);
            t.setTextSize(18);
            list.addView(t);
        }
        for (String n : names) {
            screen.button(list, n, () -> startActivity(new Intent(this, WatchActivity.class).putExtra(WatchService.TITLE, n)));
            screen.button(list, getString(R.string.remove, n), () -> new AlertDialog.Builder(this).setMessage(getString(R.string.remove_question, n))
                    .setPositiveButton(R.string.remove_yes, (d, w) -> {
                        if (n.equals(WatchService.title)) WatchService.send(this, WatchService.STOP);
                        Titles.remove(this, n);
                        message = "";
                        draw();
                        add.requestFocus();
                    }).setNegativeButton(R.string.cancel, null).show());
        }
    }
}
