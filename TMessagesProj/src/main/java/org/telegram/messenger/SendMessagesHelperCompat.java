package org.telegram.messenger;

import android.graphics.PointF;

import org.telegram.messenger.SendMessagesHelper.SendingMediaInfo;

import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.HashMap;

/**
 * Fork-owned helpers used by {@link SendMessagesHelper}, kept out of the upstream file to keep its merge
 * surface small. SendMessagesHelper static-imports them.
 */
final class SendMessagesHelperCompat {

    private SendMessagesHelperCompat() {
    }

    static void applyConfirmedSender(TLObject request, TLRPC.InputPeer sender) {
        if (sender == null) return;
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage text = (TLRPC.TL_messages_sendMessage) request;
            text.send_as = sender;
            text.flags |= TLObject.FLAG_13;
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia media = (TLRPC.TL_messages_sendMedia) request;
            media.send_as = sender;
            media.flags |= TLObject.FLAG_13;
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia album = (TLRPC.TL_messages_sendMultiMedia) request;
            album.send_as = sender;
            album.flags |= TLObject.FLAG_13;
        } else if (request instanceof TLRPC.TL_messages_sendInlineBotResult) {
            TLRPC.TL_messages_sendInlineBotResult inline = (TLRPC.TL_messages_sendInlineBotResult) request;
            inline.send_as = sender;
            inline.flags |= TLObject.FLAG_13;
        }
    }

    static boolean acceptsPrice(SendMessageChatArguments arguments, long price, long approved, boolean grouped, boolean ephemeral) {
        if (arguments.rejectPaidMessages) return price == 0 && approved == 0;
        return grouped || ephemeral || price == approved;
    }

    static long senderForRequest(SendMessageChatArguments arguments, boolean retry, HashMap<String, String> params) {
        if (retry && params != null && params.containsKey("expressive_sender")) {
            return Long.parseLong(params.get("expressive_sender"));
        }
        return arguments.confirmedSenderId;
    }

    static HashMap<String, String> expressiveDocParams(SendingMediaInfo info) {
        if (info == null || info.params == null || info.params.isEmpty()) {
            return null;
        }
        HashMap<String, String> docParams = new HashMap<>();
        copyExpressiveParams(info, docParams);
        return docParams.isEmpty() ? null : docParams;
    }

    /** Expressive: keep "expressive_*" submission markers on album items so they can be tracked, cancelled and retried. */
    static void copyExpressiveParams(SendingMediaInfo info, HashMap<String, String> params) {
        if (info == null || info.params == null || params == null) {
            return;
        }
        for (java.util.Map.Entry<String, String> entry : info.params.entrySet()) {
            if (entry.getKey() != null && entry.getKey().startsWith("expressive_")) {
                params.put(entry.getKey(), entry.getValue());
            }
        }
    }

    static PointF getMessageSize(int imageW, int imageH) {
        int photoWidth;
        if (AndroidUtilities.isTablet()) {
            photoWidth = (int) (AndroidUtilities.getMinTabletSide() * 0.7f);
        } else if (imageW >= imageH) {
            photoWidth = Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) - AndroidUtilities.dp(64);
        } else {
            photoWidth = (int) (Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y) * 0.7f);
        }
        int photoHeight = photoWidth + AndroidUtilities.dp(100);
        if (photoWidth > AndroidUtilities.getPhotoSize()) {
            photoWidth = AndroidUtilities.getPhotoSize();
        }
        if (photoHeight > AndroidUtilities.getPhotoSize()) {
            photoHeight = AndroidUtilities.getPhotoSize();
        }
        float scale = photoWidth > 0 ? (float) imageW / (float) photoWidth : 1f;
        int w = (int) (imageW / scale);
        int h = (int) (imageH / scale);
        if (w == 0) {
            w = AndroidUtilities.dp(150);
        }
        if (h == 0) {
            h = AndroidUtilities.dp(150);
        }
        if (h > photoHeight) {
            float scale2 = h;
            h = photoHeight;
            scale2 /= h;
            w = (int) (w / scale2);
        } else if (h < AndroidUtilities.dp(120)) {
            h = AndroidUtilities.dp(120);
            float hScale = (float) imageH / h;
            if (imageW / hScale < photoWidth) {
                w = (int) (imageW / hScale);
            }
        }
        return new PointF(w, h);
    }
}
