package org.telegram.messenger.spans;

import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.text.style.UpdateAppearance;

import androidx.annotation.NonNull;

import org.telegram.messenger.ThemePalette;

public class ForegroundColorSpanThemable extends CharacterStyle implements UpdateAppearance {

    private int color;
    private int colorKey;
    private float alpha = 1;
    private final ThemePalette.ResourcesProvider resourcesProvider;

    public ForegroundColorSpanThemable(int colorKey) {
        this(colorKey, null);
    }

    public ForegroundColorSpanThemable(int colorKey, ThemePalette.ResourcesProvider resourcesProvider) {
        this.colorKey = colorKey;
        this.resourcesProvider = resourcesProvider;
    }

    public void setColorKey(int colorKey) {
        this.colorKey = colorKey;
    }

    public void setAlpha(float alpha) {
        this.alpha = alpha;
    }

    @Override
    public void updateDrawState(@NonNull TextPaint textPaint) {
        color = ThemePalette.multAlpha(ThemePalette.getColor(colorKey, resourcesProvider), alpha);
        if (textPaint.getColor() != color) {
            textPaint.setColor(color);
        }
    }
}
