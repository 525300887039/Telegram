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

import java.util.ArrayList;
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
        int[] voiceMsgIds = intent.getIntArrayExtra("voice_msg_ids");
        if (dialogId == 0 || maxId <= 0 || topicId < 0 || DialogObject.isEncryptedDialog(dialogId)) {
            return;
        }
        AccountInstance accountInstance = AccountInstance.getInstance(currentAccount);
        if (ExpressiveEntryIntent.isAppLocked()) {
            keepAsDraft(accountInstance, text.toString(), dialogId, topicId, maxId);
            return;
        }
        if (DialogObject.isUserDialog(dialogId)) {
            TLRPC.User user = accountInstance.getMessagesController().getUser(dialogId);
            if (user == null) {
                Utilities.globalQueue.postRunnable(() -> {
                    TLRPC.User user1 = accountInstance.getMessagesStorage().getUserSync(dialogId);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (user1 == null || ExpressiveEntryIntent.notificationAccount(intent) != currentAccount) return;
                        accountInstance.getMessagesController().putUser(user1, true);
                        sendMessage(accountInstance, text, dialogId, topicId, maxId, voiceMsgIds);
                    });
                });
                return;
            }
        } else if (DialogObject.isChatDialog(dialogId)) {
            TLRPC.Chat chat = accountInstance.getMessagesController().getChat(-dialogId);
            if (chat == null) {
                Utilities.globalQueue.postRunnable(() -> {
                    TLRPC.Chat chat1 = accountInstance.getMessagesStorage().getChatSync(-dialogId);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (chat1 == null || ExpressiveEntryIntent.notificationAccount(intent) != currentAccount) return;
                        accountInstance.getMessagesController().putChat(chat1, true);
                        sendMessage(accountInstance, text, dialogId, topicId, maxId, voiceMsgIds);
                    });
                });
                return;
            }
        }
        sendMessage(accountInstance, text, dialogId, topicId, maxId, voiceMsgIds);
    }

    private void sendMessage(AccountInstance accountInstance, CharSequence text, long dialog_id, long topicId, int max_id, int[] voiceMsgIds) {
        if (ExpressiveEntryIntent.isAppLocked()) {
            keepAsDraft(accountInstance, text.toString(), dialog_id, topicId, max_id);
            return;
        }
        MessageObject replyToMsgId = null;
        MessageObject replyToTopMsgId = null;
        if (max_id != 0) {
            TLRPC.TL_message replyMessage = new TLRPC.TL_message();
            replyMessage.message = "";
            replyMessage.id = max_id;
            replyMessage.peer_id = accountInstance.getMessagesController().getPeer(dialog_id);
            replyToMsgId = new MessageObject(accountInstance.getCurrentAccount(), replyMessage, false, false);
        }
        if (topicId != 0) {
            TLRPC.TL_message topicStartMessage = new TLRPC.TL_message();
            topicStartMessage.message = "";
            topicStartMessage.id = (int) topicId;
            topicStartMessage.peer_id = accountInstance.getMessagesController().getPeer(dialog_id);
            topicStartMessage.action = new TLRPC.TL_messageActionTopicCreate();
            topicStartMessage.action.title = "";
            replyToTopMsgId = new MessageObject(accountInstance.getCurrentAccount(), topicStartMessage, false, false);
        }

        accountInstance.getSendMessagesHelper().sendMessage(SendMessagesHelper.SendMessageParams.of(text.toString(), dialog_id, replyToMsgId, replyToTopMsgId, null, true, null, null, null, true, 0, 0, null, false));

        if (voiceMsgIds != null && voiceMsgIds.length > 0) {
            ArrayList<Integer> ids = new ArrayList<>(voiceMsgIds.length);
            for (int id : voiceMsgIds) ids.add(id);
            accountInstance.getMessagesStorage().markVoiceMessageContentAsRead(dialog_id, ids);
        }

        //TODO handle topics
        if (topicId == 0) {
            accountInstance.getMessagesController().markDialogAsRead(dialog_id, max_id, max_id, 0, false, topicId, 0, true, 0);
        }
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
