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

import org.telegram.tgnet.TLRPC;

public class AutoMessageHeardReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        ApplicationLoader.postInitApplication();
        int currentAccount = ExpressiveEntryIntent.unlockedNotificationAccount(intent);
        if (currentAccount < 0) return;
        long dialogId = intent.getLongExtra("dialog_id", 0);
        long topicId = intent.getLongExtra("topic_id", 0);
        int maxId = intent.getIntExtra("max_id", 0);
        if (dialogId == 0 || maxId <= 0 || topicId < 0 || DialogObject.isEncryptedDialog(dialogId)) return;
        AccountInstance accountInstance = AccountInstance.getInstance(currentAccount);
        MessagesController controller = accountInstance.getMessagesController();
        Runnable markRead = () -> {
            controller.markDialogAsRead(dialogId, maxId, maxId, 0, false, topicId, 0, true, 0);
            controller.markReactionsAsRead(dialogId, topicId);
        };
        if (DialogObject.isUserDialog(dialogId)) {
            TLRPC.User user = accountInstance.getMessagesController().getUser(dialogId);
            if (user == null) {
                Utilities.globalQueue.postRunnable(() -> {
                    TLRPC.User user1 = accountInstance.getMessagesStorage().getUserSync(dialogId);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (user1 == null || ExpressiveEntryIntent.unlockedNotificationAccount(intent) != currentAccount) return;
                        controller.putUser(user1, true);
                        markRead.run();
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
                        if (chat1 == null || ExpressiveEntryIntent.unlockedNotificationAccount(intent) != currentAccount) return;
                        controller.putChat(chat1, true);
                        markRead.run();
                    });
                });
                return;
            }
        }
        markRead.run();
    }
}
