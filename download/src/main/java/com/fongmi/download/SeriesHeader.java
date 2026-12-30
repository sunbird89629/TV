package com.fongmi.download;

import android.app.Activity;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.View;
import android.widget.TextView;

import com.google.android.material.appbar.AppBarLayout;

final class SeriesHeader implements AppBarLayout.OnOffsetChangedListener {
    private final View nav, poster, details, follow, online, meta, state;
    private final TextView title, heading;
    private final CharSequence pageTitle;
    private final Rect titleClip = new Rect();

    SeriesHeader(Activity activity) {
        AppBarLayout bar = activity.findViewById(R.id.series_bar);
        nav = activity.findViewById(R.id.series_nav);
        poster = activity.findViewById(R.id.series_poster);
        details = activity.findViewById(R.id.series_details);
        follow = activity.findViewById(R.id.series_follow);
        online = activity.findViewById(R.id.series_open_online);
        meta = activity.findViewById(R.id.series_meta);
        state = activity.findViewById(R.id.series_state);
        title = activity.findViewById(R.id.series_title);
        heading = activity.findViewById(R.id.series_heading);
        pageTitle = heading.getText();
        View hero = activity.findViewById(R.id.series_hero);
        nav.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (hero.getMinimumHeight() != v.getHeight()) hero.setMinimumHeight(v.getHeight());
        });
        bar.addOnOffsetChangedListener(this);
    }

    @Override
    public void onOffsetChanged(AppBarLayout bar, int offset) {
        float p = Math.min(1f, -offset / (float) Math.max(1, bar.getTotalScrollRange()));
        nav.setTranslationY(-offset);
        poster.setTranslationY(-offset * .55f);
        poster.setAlpha(1 - p);

        // Move the title toward the measured toolbar slot, including wrapped titles.
        View line = (View) title.getParent();
        float start = details.getTop() + line.getTop() + title.getTop();
        float end = heading.getTop();
        details.setTranslationY(-offset + (end - start) * Math.min(1f, p / .88f));
        title.setTranslationX((heading.getLeft() - details.getLeft() - line.getLeft()
                - title.getLeft()) * phase(p, .22f, .88f));
        // Keep the moving text clear of the speed label before the toolbar takes over.
        float trim = phase(p, .38f, .66f);
        int width = Math.min(title.getWidth(), heading.getWidth());
        titleClip.set(0, 0, Math.round(title.getWidth() * (1 - trim) + width * trim),
                Math.round(title.getHeight() * (1 - trim) + heading.getHeight() * trim));
        title.setClipBounds(trim == 0 ? null : titleClip);
        title.setAlpha(1 - phase(p, .88f, 1));
        CharSequence label = p < .5f ? pageTitle : title.getText();
        if (!TextUtils.equals(heading.getText(), label)) heading.setText(label);
        heading.setAlpha(1 - phase(p, 0, .42f) + phase(p, .88f, 1));
        fadeAction(follow, 1 - phase(p, 0, .36f));
        fadeAction(online, 1 - phase(p, 0, .32f));
        meta.setAlpha(1 - phase(p, .18f, .67f));
        state.setAlpha(1 - phase(p, .18f, .48f));
    }

    private static void fadeAction(View view, float alpha) {
        view.setAlpha(alpha);
        if (view.getVisibility() != View.GONE)
            view.setVisibility(alpha > .1f ? View.VISIBLE : View.INVISIBLE);
    }

    private static float phase(float p, float from, float to) {
        float t = Math.min(1, Math.max(0, (p - from) / (to - from)));
        return t * t * (3 - 2 * t);
    }
}
