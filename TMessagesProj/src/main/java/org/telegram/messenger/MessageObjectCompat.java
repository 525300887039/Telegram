package org.telegram.messenger;

import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;

import org.telegram.messenger.MessageObject.GroupedMessages;
import org.telegram.messenger.spans.AnimatedEmojiSpan;
import org.telegram.tgnet.TLRPC;

import java.util.List;

/**
 * Fork-owned helpers used by {@link MessageObject}. Upstream keeps these in org.telegram.ui classes
 * that this fork deleted; they live here instead of inside MessageObject to keep the upstream file's
 * merge surface small. MessageObject static-imports them.
 */
final class MessageObjectCompat {

    private MessageObjectCompat() {
    }

    static String getAvatarColorName(int color) {
        final int[] resIds = new int[] {
            R.string.ColorRed, R.string.ColorOrange, R.string.ColorViolet,
            R.string.ColorGreen, R.string.ColorCyan, R.string.ColorBlue, R.string.ColorPink
        };
        int idx = Math.abs(color) % resIds.length;
        return LocaleController.getString(resIds[idx]);
    }

    static CharSequence reactionToCharSequence(TLRPC.Reaction reaction) {
        if (reaction instanceof TLRPC.TL_reactionEmoji) {
            return ((TLRPC.TL_reactionEmoji) reaction).emoticon;
        }
        if (reaction instanceof TLRPC.TL_reactionCustomEmoji) {
            SpannableStringBuilder spannableStringBuilder = new SpannableStringBuilder("d");
            spannableStringBuilder.setSpan(new AnimatedEmojiSpan(((TLRPC.TL_reactionCustomEmoji) reaction).document_id, null), 0, 1, 0);
            return spannableStringBuilder;
        }
        return "";
    }

    static boolean isTonsiteUrl(String url) {
        if (url == null) {
            return false;
        }
        Uri uri = Uri.parse(url);
        if ("tonsite".equals(uri.getScheme())) {
            return true;
        }
        String host = uri.getAuthority();
        if (host == null && uri.getScheme() == null) {
            host = Uri.parse("http://" + uri).getAuthority();
        }
        return host != null && (host.endsWith(".ton") || host.endsWith(".adnl"));
    }

    private static java.util.regex.Pattern youtubeIdPattern;
    static String getYouTubeVideoId(String url) {
        if (url == null) {
            return null;
        }
        if (youtubeIdPattern == null) {
            youtubeIdPattern = java.util.regex.Pattern.compile("(?:youtube(?:-nocookie)?\\.com/(?:[^/\\n\\s]+/\\S+/|(?:v|e(?:mbed)?)/|\\S*?[?&]v=)|youtu\\.be/)([a-zA-Z0-9_-]{11})");
        }
        java.util.regex.Matcher matcher = youtubeIdPattern.matcher(url);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static java.util.regex.Pattern timestampLinkPattern;
    static int getTimestampFromLink(Uri data) {
        if (data == null) {
            return -1;
        }
        List<String> segments = data.getPathSegments();
        String timestampStr = null;
        if (segments != null && segments.contains("video")) {
            timestampStr = data.getQuery();
        } else if (data.getQueryParameter("t") != null) {
            timestampStr = data.getQueryParameter("t");
        }
        if (TextUtils.isEmpty(timestampStr)) {
            return -1;
        }
        if (timestampLinkPattern == null) {
            timestampLinkPattern = java.util.regex.Pattern.compile("^\\??(?:(\\d+)[dD])?(?:(\\d+)h)?(?:(\\d+)[mM])?(?:(\\d+)[sS])?$");
        }
        try {
            java.util.regex.Matcher match = timestampLinkPattern.matcher(timestampStr);
            if (match.matches()) {
                int d = TextUtils.isEmpty(match.group(1)) ? 0 : Integer.parseInt(match.group(1));
                int h = TextUtils.isEmpty(match.group(2)) ? 0 : Integer.parseInt(match.group(2));
                int m = TextUtils.isEmpty(match.group(3)) ? 0 : Integer.parseInt(match.group(3));
                int s = TextUtils.isEmpty(match.group(4)) ? 0 : Integer.parseInt(match.group(4));
                return s + 60 * m + 60 * 60 * h + 60 * 60 * 24 * d;
            }
        } catch (Throwable ignore) {
        }
        try {
            return Integer.parseInt(timestampStr);
        } catch (Throwable ignore) {
        }
        if (timestampStr.contains(":")) {
            String[] parts = timestampStr.split(":");
            try {
                int s = parts.length >= 1 ? Integer.parseInt(parts[parts.length - 1]) : 0;
                int m = parts.length >= 2 ? Integer.parseInt(parts[parts.length - 2]) : 0;
                int h = parts.length >= 3 ? Integer.parseInt(parts[parts.length - 3]) : 0;
                int d = parts.length >= 4 ? Integer.parseInt(parts[parts.length - 4]) : 0;
                return s + 60 * m + 60 * 60 * h + 60 * 60 * 24 * d;
            } catch (Throwable ignore) {
            }
        }
        return -1;
    }

    static CharSequence getMessageCaptionFallback(MessageObject messageObject, GroupedMessages group, int[] msgId) {
        if (messageObject == null) {
            return null;
        }
        String restrictionReason = MessagesController.getInstance(messageObject.currentAccount).getRestrictionReason(messageObject.messageOwner.restriction_reason);
        if (!TextUtils.isEmpty(restrictionReason)) {
            return restrictionReason;
        }
        if (messageObject.isVoiceTranscriptionOpen()) {
            return messageObject.getVoiceTranscription();
        }
        if (messageObject.caption != null) {
            return messageObject.caption;
        }
        if (group == null) {
            return null;
        }
        CharSequence caption = null;
        for (int a = 0, N = group.messages.size(); a < N; a++) {
            MessageObject message = group.messages.get(a);
            if (message.caption != null) {
                if (caption != null) {
                    return null;
                }
                caption = message.caption;
                if (msgId != null) {
                    msgId[0] = message.getId();
                }
            }
        }
        return caption;
    }
}
