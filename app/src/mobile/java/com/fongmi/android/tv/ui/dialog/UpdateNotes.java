package com.fongmi.android.tv.ui.dialog;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Rect;
import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.bumptech.glide.Glide;

import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Image;
import org.commonmark.node.Node;

import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.Markwon;
import io.noties.markwon.MarkwonConfiguration;
import io.noties.markwon.SoftBreakAddsNewLinePlugin;
import io.noties.markwon.image.AsyncDrawable;
import io.noties.markwon.image.AsyncDrawableSpan;
import io.noties.markwon.image.ImageSizeResolver;
import io.noties.markwon.image.glide.GlideImagesPlugin;

final class UpdateNotes {

    private UpdateNotes() {}

    static void bind(TextView view, String notes) {
        Context context = view.getContext();
        Markwon markdown = Markwon.builder(context)
                .usePlugin(SoftBreakAddsNewLinePlugin.create())
                .usePlugin(GlideImagesPlugin.create(context))
                .usePlugin(new AbstractMarkwonPlugin() {
                    @Override
                    public void configureConfiguration(@NonNull MarkwonConfiguration.Builder builder) {
                        builder.linkResolver(UpdateNotes::openLink);
                        builder.imageSizeResolver(new ImageSizeResolver() {
                            @NonNull
                            @Override
                            public Rect resolveImageSize(@NonNull AsyncDrawable image) {
                                Rect bounds = image.getResult().getBounds();
                                int width = image.getLastKnownCanvasWidth();
                                if (bounds.width() <= 0 || width <= 0) return bounds;
                                int height = Math.round(width * (float) bounds.height() / bounds.width());
                                return new Rect(0, 0, width, Math.max(1, height));
                            }
                        });
                    }
                }).build();
        Node document = markdown.parse(notes);
        // Release content must never pass local files or content URIs to Glide.
        document.accept(new AbstractVisitor() {
            @Override
            public void visit(Image image) {
                if (!isWebUrl(image.getDestination())) image.unlink();
            }
        });
        SpannableStringBuilder text = new SpannableStringBuilder(markdown.render(document));
        for (AsyncDrawableSpan span : text.getSpans(0, text.length(), AsyncDrawableSpan.class)) {
            int start = text.getSpanStart(span);
            int end = text.getSpanEnd(span);
            for (ClickableSpan link : text.getSpans(start, end, ClickableSpan.class)) text.removeSpan(link);
            text.setSpan(new ClickableSpan() {
                @Override
                public void onClick(@NonNull View widget) {
                    if (span.getDrawable().getResult() != null) preview(widget, span.getDrawable().getDestination());
                }
            }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        view.setMovementMethod(LinkMovementMethod.getInstance());
        markdown.setParsedMarkdown(view, text);
    }

    private static boolean isWebUrl(String url) {
        Uri uri = Uri.parse(url);
        return ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                && uri.getHost() != null && !uri.getHost().isEmpty();
    }

    private static void openLink(View view, String url) {
        if (!isWebUrl(url)) return;
        try {
            view.getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException ignored) {
            // A browser is optional on Android devices.
        }
    }

    private static void preview(View anchor, String url) {
        Context context = anchor.getContext();
        Dialog dialog = new Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.BLACK);
        ImageView image = new ImageView(context);
        image.setAdjustViewBounds(true);
        image.setOnClickListener(v -> dialog.dismiss());
        scroll.addView(image, ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT);
        dialog.setContentView(scroll);
        View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View v) {}
            public void onViewDetachedFromWindow(View v) { dialog.dismiss(); }
        };
        anchor.addOnAttachStateChangeListener(listener);
        dialog.setOnDismissListener(d -> {
            anchor.removeOnAttachStateChangeListener(listener);
            Glide.with(context.getApplicationContext()).clear(image);
        });
        dialog.show();
        Glide.with(anchor).load(url).into(image);
    }
}
