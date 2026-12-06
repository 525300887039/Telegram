package org.telegram.messenger.spans;

import android.text.TextPaint;

import org.telegram.messenger.ThemePalette;

public class URLSpanBotCommand extends URLSpanNoUnderline {

    public static boolean enabled = true;
    public int currentType;
    private final TextStyleSpan.TextStyleRun style;

    public URLSpanBotCommand(String url, int type) {
        this(url, type, null);
    }

    public URLSpanBotCommand(String url, int type, TextStyleSpan.TextStyleRun run) {
        super(url);
        currentType = type;
        style = run;
    }

    @Override
    public void updateDrawState(TextPaint p) {
        super.updateDrawState(p);
        if (currentType == 2) {
            p.setColor(0xffffffff);
        } else if (currentType == 1) {
            p.setColor(ThemePalette.getColor(enabled ? ThemePalette.key_chat_messageLinkOut : ThemePalette.key_chat_messageTextOut));
        } else {
            p.setColor(ThemePalette.getColor(enabled ? ThemePalette.key_chat_messageLinkIn : ThemePalette.key_chat_messageTextIn));
        }
        if (style != null) {
            style.applyStyle(p);
        } else {
            p.setUnderlineText(false);
        }
    }
}
