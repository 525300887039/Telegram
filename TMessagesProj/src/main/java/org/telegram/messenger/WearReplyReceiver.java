/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;

import androidx.core.app.RemoteInput;

import org.telegram.tgnet.TLRPC;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.UUID;

public class WearReplyReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        ApplicationLoader.postInitApplication();
        int currentAccount = ExpressiveEntryIntent.notificationAccount(intent);
        if (currentAccount < 0) return;
        Bundle remoteInput = RemoteInput.getResultsFromIntent(intent);
        if (remoteInput == null) {
            return;
        }
        CharSequence text = remoteInput.getCharSequence(NotificationsController.EXTRA_VOICE_REPLY);
        if (TextUtils.isEmpty(text)) {
            return;
        }
        long dialogId = intent.getLongExtra("dialog_id", 0);
        int maxId = intent.getIntExtra("max_id", 0);
        long topicId = intent.getLongExtra("topic_id", 0);
        if (maxId <= 0 || topicId < 0 || !DialogObject.isUserDialog(dialogId) && !DialogObject.isChatDialog(dialogId)) return;
        AccountInstance account = AccountInstance.getInstance(currentAccount);
        String body = text.toString();
        Runnable keep = () -> keepAsDraft(account, body, dialogId, topicId, maxId);
        if (ExpressiveEntryIntent.isAppLocked()) {
            keep.run();
            return;
        }
        ExpressiveEntryIntent.withNotificationPeer(this, intent, account, dialogId, () -> {
            if (ExpressiveEntryIntent.notificationAccount(intent) != currentAccount) return;
            MessagesController controller = account.getMessagesController();
            TLRPC.Chat chat = dialogId < 0 ? controller.getChat(-dialogId) : null;
            TLRPC.User user = dialogId > 0 ? controller.getUser(dialogId) : null;
            if (ExpressiveEntryIntent.isAppLocked() || body.trim().isEmpty() || controller.isMonoForum(dialogId) ||
                    topicId > Integer.MAX_VALUE || controller.isForum(dialogId) != (topicId != 0) ||
                    (dialogId < 0 ? ChatObject.isNotInChat(chat) || chat.min || !ChatObject.canSendPlain(chat) :
                            user == null || user.min || UserObject.isDeleted(user))) {
                keep.run();
                return;
            }
            SendMessagesHelper.SendMessageParams reply = prepareReply(account, body, dialogId, (int) topicId, maxId);
            SendMessageChatArguments.Builder arguments = new SendMessageChatArguments.Builder();
            arguments.setRejectPaidMessages(true);
            arguments.setCurrentCheck(() -> ExpressiveEntryIntent.unlockedNotificationAccount(intent) == currentAccount);
            reply.sendMessageChatArguments = arguments.build();
            if (!account.getSendMessagesHelper().sendPreparedMessages(Collections.singletonList(reply))) {
                if (ExpressiveEntryIntent.notificationAccount(intent) == currentAccount) keep.run();
                return;
            }
            // A text reply acknowledges messages, never playback or reaction badges.
            controller.markDialogAsRead(dialogId, maxId, maxId, 0, false, topicId, 0, true, 0);
        }, keep);
    }

    static SendMessagesHelper.SendMessageParams prepareReply(AccountInstance account, String body, long dialogId, int topicId, int maxId) {
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.message = "";
        message.id = maxId;
        message.peer_id = account.getMessagesController().getPeer(dialogId);
        MessageObject top = null;
        if (topicId != 0) {
            // The sender checks the original message's topic before deciding to quote across topics.
            message.reply_to = new TLRPC.TL_messageReplyHeader();
            message.reply_to.forum_topic = true;
            message.reply_to.reply_to_top_id = topicId;
            TLRPC.TL_message root = new TLRPC.TL_message();
            root.message = "";
            root.id = topicId;
            root.peer_id = message.peer_id;
            root.action = new TLRPC.TL_messageActionTopicCreate();
            root.action.title = "";
            top = new MessageObject(account.getCurrentAccount(), root, false, false);
            top.isTopicMainMessage = true;
        }
        MessageObject reply = new MessageObject(account.getCurrentAccount(), message, false, false);
        return SendMessagesHelper.SendMessageParams.of(body, dialogId, reply, top, null, true, null, null, null, true, 0, 0, null, false);
    }

    /** Keep each unsent reply separate from the composer and the cloud, even if the chat is not loaded yet. */
    static void keepAsDraft(AccountInstance accountInstance, String text, long dialogId, long topicId, int maxId) {
        int slot = accountInstance.getCurrentAccount();
        UserConfig user = UserConfig.getInstance(slot);
        String key = slot + ":" + user.getClientUserId() + ":" + user.loginTime + ":" + dialogId + ":" + topicId;
        try {
            JSONObject reply = new JSONObject().put("text", text).put("reply", maxId).put("created", System.currentTimeMillis());
            boolean saved = ApplicationLoader.applicationContext.getSharedPreferences("expressive_chat_drafts", Context.MODE_PRIVATE)
                    .edit().putString(key + ":locked:" + UUID.randomUUID(), reply.toString()).commit();
            if (!saved) return;
        } catch (JSONException e) {
            FileLog.e(e);
            return;
        }
        accountInstance.getNotificationsController().showReplyKept(dialogId, topicId);
    }
}
