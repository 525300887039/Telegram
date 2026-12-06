package org.telegram.messenger;

import android.graphics.Paint;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;

import androidx.annotation.NonNull;

import org.telegram.messenger.spans.AnimatedEmojiSpan;
import org.telegram.tgnet.TLRPC;

import java.util.Objects;

/** UI-free reaction descriptor extracted from ReactionsLayoutInBubble.VisibleReaction. */
public class VisibleReaction {

    public boolean isStar;
    public boolean isEffect;
    public long effectId;
    public boolean premium;
    public boolean sticker;

    public String emojicon;
    public long documentId;
    public long hash;

    public static VisibleReaction asStar() {
        VisibleReaction r = new VisibleReaction();
        r.isStar = true;
        return r;
    }

    public static VisibleReaction fromTL(TLRPC.Reaction reaction) {
        VisibleReaction r = new VisibleReaction();
        if (reaction instanceof TLRPC.TL_reactionPaid) {
            r.isStar = true;
        } else if (reaction instanceof TLRPC.TL_reactionEmoji) {
            r.emojicon = ((TLRPC.TL_reactionEmoji) reaction).emoticon;
            r.hash = r.emojicon != null ? r.emojicon.hashCode() : 0L;
        } else if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            r.documentId = ((TLRPC.TL_reactionCustomEmoji) reaction).document_id;
            r.hash = r.documentId;
        }
        return r;
    }

    public static VisibleReaction fromTL(TLRPC.TL_availableEffect effect) {
        VisibleReaction r = new VisibleReaction();
        r.isEffect = true;
        r.effectId = effect.id;
        r.sticker = effect.effect_animation_id == 0;
        r.documentId = effect.effect_sticker_id;
        r.hash = effect.id;
        r.premium = effect.premium_required;
        r.emojicon = effect.emoticon;
        return r;
    }

    public static VisibleReaction fromEmojicon(TLRPC.TL_availableReaction reaction) {
        VisibleReaction r = new VisibleReaction();
        r.emojicon = reaction.reaction;
        r.hash = r.emojicon != null ? r.emojicon.hashCode() : 0L;
        return r;
    }

    public static VisibleReaction fromEmojicon(String reaction) {
        if (reaction == null) {
            reaction = "";
        }
        VisibleReaction r = new VisibleReaction();
        if (reaction.startsWith("animated_")) {
            try {
                r.documentId = Long.parseLong(reaction.substring(9));
                r.hash = r.documentId;
            } catch (Exception ignore) {
                r.emojicon = reaction;
                r.hash = r.emojicon.hashCode();
            }
        } else {
            r.emojicon = reaction;
            r.hash = r.emojicon.hashCode();
        }
        return r;
    }

    public static VisibleReaction fromCustomEmoji(Long documentId) {
        VisibleReaction r = new VisibleReaction();
        r.documentId = documentId != null ? documentId : 0L;
        r.hash = r.documentId;
        return r;
    }

    public TLRPC.Reaction toTLReaction() {
        if (isStar) {
            return new TLRPC.TL_reactionPaid();
        }
        if (emojicon != null) {
            TLRPC.TL_reactionEmoji r = new TLRPC.TL_reactionEmoji();
            r.emoticon = emojicon;
            return r;
        }
        TLRPC.TL_reactionCustomEmoji r = new TLRPC.TL_reactionCustomEmoji();
        r.document_id = documentId;
        return r;
    }

    public static boolean equalsTLReaction(TLRPC.Reaction a, TLRPC.Reaction b) {
        return reactionsEqual(a, b);
    }

    public static boolean reactionsEqual(TLRPC.Reaction a, TLRPC.Reaction b) {
        if (a instanceof TLRPC.TL_reactionEmoji) {
            return b instanceof TLRPC.TL_reactionEmoji &&
                    TextUtils.equals(((TLRPC.TL_reactionEmoji) a).emoticon, ((TLRPC.TL_reactionEmoji) b).emoticon);
        } else if (a instanceof TLRPC.TL_reactionCustomEmoji) {
            return b instanceof TLRPC.TL_reactionCustomEmoji &&
                    ((TLRPC.TL_reactionCustomEmoji) a).document_id == ((TLRPC.TL_reactionCustomEmoji) b).document_id;
        } else if (a instanceof TLRPC.TL_reactionPaid) {
            return b instanceof TLRPC.TL_reactionPaid;
        }
        return false;
    }

    public boolean isSame(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            return TextUtils.equals(((TLRPC.TL_reactionEmoji) reaction).emoticon, emojicon);
        } else if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            return ((TLRPC.TL_reactionCustomEmoji) reaction).document_id == documentId;
        } else if (reaction instanceof TLRPC.TL_reactionPaid) {
            return isStar;
        }
        return false;
    }

    public VisibleReaction flatten() {
        return this;
    }

    public CharSequence toCharSequence(Paint.FontMetricsInt fontMetrics, int cacheType) {
        if (!TextUtils.isEmpty(emojicon)) {
            return emojicon;
        }
        SpannableString string = new SpannableString("\uD83D\uDE00");
        AnimatedEmojiSpan emojiSpan = new AnimatedEmojiSpan(documentId, fontMetrics);
        emojiSpan.cacheType = cacheType;
        string.setSpan(emojiSpan, 0, string.length(), Spanned.SPAN_INCLUSIVE_EXCLUSIVE);
        return string;
    }

    public CharSequence toCharSequence(Paint.FontMetricsInt fontMetrics) {
        if (!TextUtils.isEmpty(emojicon)) {
            return emojicon;
        }
        SpannableString string = new SpannableString("\uD83D\uDE00");
        AnimatedEmojiSpan emojiSpan = new AnimatedEmojiSpan(documentId, fontMetrics);
        string.setSpan(emojiSpan, 0, string.length(), Spanned.SPAN_INCLUSIVE_EXCLUSIVE);
        return string;
    }

    public CharSequence toCharSequence(int textSizeDp) {
        TextPaint textPaint = new TextPaint();
        textPaint.setTextSize(AndroidUtilities.dp(textSizeDp));
        if (!TextUtils.isEmpty(emojicon)) {
            return Emoji.replaceEmoji(emojicon, textPaint.getFontMetricsInt(), false);
        }
        SpannableString string = new SpannableString("\uD83D\uDE00");
        AnimatedEmojiSpan emojiSpan = new AnimatedEmojiSpan(documentId, textPaint.getFontMetricsInt());
        string.setSpan(emojiSpan, 0, string.length(), Spanned.SPAN_INCLUSIVE_EXCLUSIVE);
        return string;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        VisibleReaction that = (VisibleReaction) o;
        return isStar == that.isStar && documentId == that.documentId && Objects.equals(emojicon, that.emojicon);
    }

    @Override
    public int hashCode() {
        return Objects.hash(isStar, emojicon, documentId);
    }

    @NonNull
    @Override
    public String toString() {
        if (!TextUtils.isEmpty(emojicon)) {
            return emojicon;
        }
        return "VisibleReaction{" + documentId + ", " + emojicon + "}";
    }
}
