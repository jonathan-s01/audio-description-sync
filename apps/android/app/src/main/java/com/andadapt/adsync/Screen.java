package com.andadapt.adsync;

import android.app.Activity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Plain screens: one column of text and buttons that scrolls, with large text and touch targets. */
final class Screen {
    private final Activity activity;
    final LinearLayout column;

    Screen(Activity a) {
        activity = a;
        column = new LinearLayout(a);
        column.setOrientation(LinearLayout.VERTICAL);
        int gap = dp(16);
        column.setPadding(gap, gap, gap, gap);
        ScrollView scroll = new ScrollView(a);
        scroll.setFitsSystemWindows(true);
        scroll.addView(column);
        a.setContentView(scroll);
    }

    int dp(int n) { return Math.round(n * activity.getResources().getDisplayMetrics().density); }

    TextView text(CharSequence s) {
        TextView t = new TextView(activity);
        t.setText(s);
        t.setTextSize(18);
        t.setPadding(0, dp(8), 0, dp(8));
        column.addView(t);
        return t;
    }

    Button button(CharSequence s, Runnable press) { return button(column, s, press); }

    Button button(ViewGroup in, CharSequence s, Runnable press) {
        Button b = new Button(activity);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setMinHeight(dp(56));
        b.setOnClickListener(v -> press.run());
        in.addView(b);
        return b;
    }
}
