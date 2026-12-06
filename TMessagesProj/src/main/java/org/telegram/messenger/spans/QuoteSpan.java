package org.telegram.messenger.spans;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.Editable;
import android.text.Spannable;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineHeightSpan;
import android.text.style.MetricAffectingSpan;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;

public class QuoteSpan implements LeadingMarginSpan {

    public static int COLLAPSE_LINES = 3;

    public final boolean edit;
    public boolean adaptLineHeight = true;
    public int start;
    public int end;
    public boolean isCollapsing;
    public boolean singleLine;
    public boolean first;
    public boolean last;
    public boolean rtl;

    public final QuoteStyleSpan styleSpan;
    private int color = Color.WHITE;

    public QuoteSpan(boolean edit, boolean collapsing, QuoteStyleSpan helperSpan) {
        this.edit = edit;
        this.styleSpan = helperSpan;
        this.isCollapsing = collapsing;
    }

    public void setColor(int color) {
        this.color = color;
    }

    @Override
    public int getLeadingMargin(boolean first) {
        return AndroidUtilities.dp(adaptLineHeight ? 8 : 10);
    }

    @Override
    public void drawLeadingMargin(Canvas c, Paint p, int x, int dir, int top, int baseline, int bottom, CharSequence text, int start, int end, boolean first, android.text.Layout layout) {
    }

    public static class QuoteStyleSpan extends MetricAffectingSpan implements LineHeightSpan {

        @NonNull
        public QuoteSpan span;

        @Override
        public void updateDrawState(TextPaint tp) {
            if (tp != null) {
                tp.setTextSize(AndroidUtilities.dp(span.edit ? 16 : SharedConfig.fontSize - 2));
            }
        }

        @Override
        public void updateMeasureState(@NonNull TextPaint tp) {
            tp.setTextSize(AndroidUtilities.dp(span.edit ? 16 : SharedConfig.fontSize - 2));
            tp.setTextScaleX(span.edit ? 1.1f : 1f);
        }

        @Override
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight, Paint.FontMetricsInt fm) {
            if (span.adaptLineHeight) {
                final int dpVal = span.singleLine ? 7 : 2;
                if (start <= span.start) {
                    fm.ascent -= AndroidUtilities.dp((span.last ? 2 : 0) + dpVal);
                    fm.top -= AndroidUtilities.dp((span.last ? 2 : 0) + dpVal);
                }
                if (end >= span.end) {
                    fm.descent += AndroidUtilities.dp(dpVal);
                    fm.bottom += AndroidUtilities.dp(dpVal);
                }
            }
        }
    }

    public static int putQuote(Spannable spannable, int start, int end, boolean collapse) {
        if (spannable == null) {
            return -1;
        }
        QuoteSpan[] existingSpans = spannable.getSpans(start, end, QuoteSpan.class);
        if (existingSpans != null && existingSpans.length > 0) {
            return -1;
        }
        start = Utilities.clamp(start, spannable.length(), 0);
        end = Utilities.clamp(end, spannable.length(), 0);
        final QuoteStyleSpan styleSpan = new QuoteStyleSpan();
        final QuoteSpan quoteSpan = styleSpan.span = new QuoteSpan(false, collapse, styleSpan);
        quoteSpan.start = start;
        quoteSpan.end = end;
        spannable.setSpan(styleSpan, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        spannable.setSpan(quoteSpan, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return end;
    }

    public static int putQuoteToEditable(Editable editable, int start, int end, boolean collapsed) {
        if (editable == null) {
            return -1;
        }
        start = Utilities.clamp(start, editable.length(), 0);
        end = Utilities.clamp(end, editable.length(), 0);
        if (start > 0 && editable.charAt(start - 1) != '\n') {
            editable.insert(start, "\n");
            start++;
            end++;
        }
        int selectEnd = end + 1;
        if (end >= editable.length() || editable.charAt(end) != '\n') {
            editable.insert(end, "\n");
        }
        final QuoteStyleSpan styleSpan = new QuoteStyleSpan();
        final QuoteSpan quoteSpan = styleSpan.span = new QuoteSpan(true, collapsed, styleSpan);
        quoteSpan.start = start;
        quoteSpan.end = end;
        editable.setSpan(quoteSpan, Utilities.clamp(start, editable.length(), 0), Utilities.clamp(end, editable.length(), 0), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        editable.setSpan(styleSpan, Utilities.clamp(start, editable.length(), 0), Utilities.clamp(end, editable.length(), 0), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        editable.insert(Utilities.clamp(end, editable.length(), 0), "\uFEFF");
        editable.delete(Utilities.clamp(end, editable.length(), 0), Utilities.clamp(end + 1, editable.length(), 0));
        return selectEnd;
    }
}
