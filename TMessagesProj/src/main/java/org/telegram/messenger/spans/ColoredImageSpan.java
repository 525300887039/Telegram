package org.telegram.messenger.spans;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.style.ReplacementSpan;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ThemePalette;

public class ColoredImageSpan extends ReplacementSpan {

    public boolean draw = true;
    int drawableColor;
    public Drawable drawable;
    public boolean recolorDrawable = true;

    boolean usePaintColor = true;
    public boolean useLinkPaintColor = false;
    int colorKey;
    private int topOffset = 0;
    public float translateX, translateY, rotate;
    private float alpha = 1f;
    private int overrideColor;

    private int size;
    private int sizeWidth;

    public static final int ALIGN_DEFAULT = 0;
    public static final int ALIGN_BASELINE = 1;
    public static final int ALIGN_CENTER = 2;
    private final int verticalAlignment;
    public float spaceScaleX = 1f;
    private float scaleX = 1f, scaleY = 1f;
    private Runnable checkColorDelegate;

    public ColoredImageSpan(int imageRes) {
        this(imageRes, ALIGN_DEFAULT);
    }

    public ColoredImageSpan(Drawable drawable) {
        this(drawable, ALIGN_DEFAULT);
    }

    public ColoredImageSpan(int imageRes, int verticalAlignment) {
        this(resolveDrawable(imageRes), verticalAlignment);
    }

    private static Drawable resolveDrawable(int imageRes) {
        if (ApplicationLoader.applicationContext == null) {
            return null;
        }
        Drawable d = ContextCompat.getDrawable(ApplicationLoader.applicationContext, imageRes);
        return d != null ? d.mutate() : null;
    }

    public ColoredImageSpan(Drawable drawable, int verticalAlignment) {
        this.drawable = drawable;
        if (drawable != null) {
            drawable.setBounds(0, 0, drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight());
        }
        this.verticalAlignment = verticalAlignment;
    }

    private boolean isRelativeSize;
    private Paint.FontMetricsInt fontMetrics;

    public void setRelativeSize(Paint.FontMetricsInt fontMetricsInt) {
        this.isRelativeSize = true;
        this.fontMetrics = fontMetricsInt;
        if (fontMetrics != null) {
            setSize(Math.abs(fontMetrics.descent) + Math.abs(fontMetrics.ascent));
            if (size == 0) {
                setSize(AndroidUtilities.dp(20));
            }
        }
    }

    public void setSize(int size) {
        this.size = size;
        if (drawable != null) {
            drawable.setBounds(0, 0, size, size);
        }
    }

    public void setTranslateX(float tx) { translateX = tx; }
    public void setTranslateY(float ty) { translateY = ty; }
    public ColoredImageSpan translate(float tx, float ty) { translateX = tx; translateY = ty; return this; }
    public void rotate(float r) { rotate = r; }
    public void setWidth(int width) { sizeWidth = width; }
    public ColoredImageSpan setColorKey(int colorKey) { this.colorKey = colorKey; usePaintColor = colorKey < 0; return this; }
    public void setTopOffset(int topOffset) { this.topOffset = topOffset; }
    public void setCheckColorDelegate(Runnable checkColorDelegate) { this.checkColorDelegate = checkColorDelegate; }
    public ColoredImageSpan setScale(float sx) { scaleX = sx; return this; }
    public ColoredImageSpan setScale(float sx, float sy) { scaleX = sx; scaleY = sy; return this; }
    public ColoredImageSpan setOverrideColor(int color) { overrideColor = color; return this; }
    public void setAlpha(float v) { this.alpha = v; }

    @Override
    public int getSize(@NonNull Paint paint, CharSequence charSequence, int i, int i1, @Nullable Paint.FontMetricsInt fm) {
        if (isRelativeSize && fontMetrics != null && fm != null) {
            fm.ascent = fontMetrics.ascent;
            fm.descent = fontMetrics.descent;
            fm.top = fontMetrics.top;
            fm.bottom = fontMetrics.bottom;
            return (int) (Math.abs(scaleX) * Math.abs(spaceScaleX) * size);
        }
        if (sizeWidth != 0) {
            return (int) (Math.abs(scaleX) * sizeWidth);
        }
        int base = size != 0 ? size : (drawable != null ? drawable.getIntrinsicWidth() : AndroidUtilities.dp(16));
        return (int) (Math.abs(scaleX) * Math.abs(spaceScaleX) * base);
    }

    @Override
    public void draw(@NonNull Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, @NonNull Paint paint) {
        if (!draw || drawable == null) return;
        boolean drawableColorIsPaintColor = false;
        int color;
        if (checkColorDelegate != null) {
            checkColorDelegate.run();
        } else if (recolorDrawable) {
            if (overrideColor != 0) {
                color = overrideColor;
            } else if (useLinkPaintColor && paint instanceof TextPaint) {
                color = ((TextPaint) paint).linkColor;
            } else if (usePaintColor) {
                drawableColorIsPaintColor = true;
                color = paint.getColor();
            } else {
                color = ThemePalette.getColor(colorKey);
            }
            if (drawableColor != color) {
                drawableColor = color;
                drawable.setColorFilter(new PorterDuffColorFilter(drawableColor, PorterDuff.Mode.SRC_IN));
            }
        }
        canvas.save();
        int transY = bottom - drawable.getBounds().bottom;
        if (verticalAlignment == ALIGN_CENTER) {
            transY = top + (bottom - top) / 2 - drawable.getBounds().height() / 2;
        } else if (verticalAlignment == ALIGN_DEFAULT) {
            int lineHeight = bottom - top;
            int drawableHeight = size != 0 ? size : drawable.getIntrinsicHeight();
            transY = top + (lineHeight - drawableHeight) / 2 + AndroidUtilities.dp(topOffset);
        }
        canvas.translate(x + translateX, transY + translateY);
        if (scaleX != 1f || scaleY != 1f) {
            canvas.scale(scaleX, scaleY, 0, drawable.getBounds().centerY());
        }
        if (rotate != 0f) {
            canvas.rotate(rotate, drawable.getBounds().centerX(), drawable.getBounds().centerY());
        }
        if (drawableColorIsPaintColor && Color.alpha(drawableColor) > 0) {
            drawable.setAlpha((int) (0xFF * alpha * (paint.getAlpha() / (float) Color.alpha(drawableColor))));
        } else {
            drawable.setAlpha((int) (paint.getAlpha() * alpha));
        }
        drawable.draw(canvas);
        canvas.restore();
    }
}
