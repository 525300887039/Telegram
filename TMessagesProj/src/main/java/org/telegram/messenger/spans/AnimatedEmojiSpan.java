package org.telegram.messenger.spans;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ReplacementSpan;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.tgnet.TLRPC;

public class AnimatedEmojiSpan extends ReplacementSpan {

    public interface InvalidateHolder {
        void invalidate();
    }

    public static class EmojiGroupedSpans {
        public boolean isEmpty() {
            return true;
        }

        public void release() {
        }
    }

    public long documentId;
    public TLRPC.Document document;
    public String emoji;
    private float scale;
    public float extraScale = 1f;
    public boolean standard;
    public boolean full = false;
    public boolean top = false;
    public boolean invert = false;

    private Paint.FontMetricsInt fontMetrics;
    private boolean preserveFontMetrics;
    private int minimumLineHeight;
    public float size = AndroidUtilities.dp(20);
    public int cacheType = -1;
    public String documentAbsolutePath;
    protected int measuredSize;
    public boolean fromEmojiKeyboard;

    public AnimatedEmojiSpan(@NonNull TLRPC.Document document, Paint.FontMetricsInt fontMetrics) {
        this(document.id, 1.2f, fontMetrics);
        this.document = document;
    }

    public AnimatedEmojiSpan(@NonNull TLRPC.Document document, float scale, Paint.FontMetricsInt fontMetrics) {
        this(document.id, scale, fontMetrics);
        this.document = document;
    }

    public AnimatedEmojiSpan(long documentId, Paint.FontMetricsInt fontMetrics) {
        this(documentId, 1.2f, fontMetrics);
    }

    public AnimatedEmojiSpan(long documentId, float scale, Paint.FontMetricsInt fontMetrics) {
        this.documentId = documentId;
        this.scale = scale;
        this.fontMetrics = fontMetrics;
        if (fontMetrics != null) {
            size = Math.abs(fontMetrics.descent) + Math.abs(fontMetrics.ascent);
            if (size == 0) {
                size = AndroidUtilities.dp(20);
            }
        }
    }

    public AnimatedEmojiSpan setSize(int size) {
        this.size = size;
        return this;
    }

    public AnimatedEmojiSpan setPreserveFontMetrics(boolean preserveFontMetrics) {
        this.preserveFontMetrics = preserveFontMetrics;
        return this;
    }

    public AnimatedEmojiSpan setMinimumLineHeight(int minimumLineHeight) {
        this.minimumLineHeight = minimumLineHeight;
        return this;
    }

    public static void applyFontMetricsForString(CharSequence text, Paint textPaint) {
        if (text instanceof Spannable && textPaint != null) {
            AnimatedEmojiSpan[] spans = ((Spannable) text).getSpans(0, text.length(), AnimatedEmojiSpan.class);
            if (spans != null) {
                for (AnimatedEmojiSpan span : spans) {
                    span.applyFontMetrics(textPaint.getFontMetricsInt());
                }
            }
        }
    }

    public long getDocumentId() {
        return document != null ? document.id : documentId;
    }

    public void replaceFontMetrics(Paint.FontMetricsInt newMetrics) {
        this.fontMetrics = newMetrics;
        if (fontMetrics != null) {
            size = Math.abs(fontMetrics.descent) + Math.abs(fontMetrics.ascent);
            if (size == 0) {
                size = AndroidUtilities.dp(20);
            }
        }
    }

    public void replaceFontMetrics(Paint.FontMetricsInt newMetrics, int newSize, int cacheType) {
        fontMetrics = newMetrics;
        size = newSize;
        this.cacheType = cacheType;
    }

    public void applyFontMetrics(Paint.FontMetricsInt newMetrics, int cacheType) {
        fontMetrics = newMetrics;
        this.cacheType = cacheType;
    }

    public void applyFontMetrics(Paint.FontMetricsInt newMetrics) {
        fontMetrics = newMetrics;
    }

    public static AnimatedEmojiSpan cloneSpan(AnimatedEmojiSpan span, Paint.FontMetricsInt fontMetricsInt) {
        AnimatedEmojiSpan copy = span.document != null
                ? new AnimatedEmojiSpan(span.document, span.scale, fontMetricsInt != null ? fontMetricsInt : span.fontMetrics)
                : new AnimatedEmojiSpan(span.documentId, span.scale, fontMetricsInt != null ? fontMetricsInt : span.fontMetrics);
        if (fontMetricsInt != null) {
            copy.size = span.size;
        }
        copy.fromEmojiKeyboard = span.fromEmojiKeyboard;
        copy.standard = span.standard;
        copy.emoji = span.emoji;
        return copy;
    }

    public static CharSequence cloneSpans(CharSequence text) {
        return cloneSpans(text, -1, null, 1.0f);
    }

    public static CharSequence cloneSpans(CharSequence text, int newCacheType) {
        return cloneSpans(text, newCacheType, null, 1.0f);
    }

    public static CharSequence cloneSpans(CharSequence text, int newCacheType, Paint.FontMetricsInt fontMetricsInt) {
        return cloneSpans(text, newCacheType, fontMetricsInt, 1.0f);
    }

    public static CharSequence cloneSpans(CharSequence text, int newCacheType, Paint.FontMetricsInt fontMetricsInt, float scale) {
        if (!(text instanceof Spanned)) {
            return text;
        }
        Spanned spanned = (Spanned) text;
        AnimatedEmojiSpan[] spans = spanned.getSpans(0, spanned.length(), AnimatedEmojiSpan.class);
        if (spans == null || spans.length == 0) {
            return text;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(spanned);
        for (AnimatedEmojiSpan span : spans) {
            int start = sb.getSpanStart(span);
            int end = sb.getSpanEnd(span);
            int flags = sb.getSpanFlags(span);
            sb.removeSpan(span);
            AnimatedEmojiSpan cloned = cloneSpan(span, fontMetricsInt);
            if (newCacheType >= 0) {
                cloned.cacheType = newCacheType;
            }
            sb.setSpan(cloned, start, end, flags);
        }
        return sb;
    }

    @Override
    public int getSize(@NonNull Paint paint, CharSequence text, int start, int end, @Nullable Paint.FontMetricsInt fm) {
        if (fm != null && fontMetrics != null && !preserveFontMetrics) {
            fm.top = fontMetrics.top;
            fm.bottom = fontMetrics.bottom;
            fm.ascent = fontMetrics.ascent;
            fm.descent = fontMetrics.descent;
        }
        measuredSize = Math.max(1, (int) (size * scale));
        return measuredSize;
    }

    @Override
    public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
    }
}
