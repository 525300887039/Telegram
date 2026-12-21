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

public class AutoMessageHeardReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        ApplicationLoader.postInitApplication();
        int currentAccount = ExpressiveEntryIntent.unlockedNotificationAccount(intent);
        if (currentAccount < 0) return;
        long dialogId = intent.getLongExtra("dialog_id", 0);
        long topicId = intent.getLongExtra("topic_id", 0);
        int maxId = intent.getIntExtra("max_id", 0);
        if (maxId <= 0 || !DialogObject.isUserDialog(dialogId) && !DialogObject.isChatDialog(dialogId)) return;
        AccountInstance account = AccountInstance.getInstance(currentAccount);
        ExpressiveEntryIntent.withNotificationPeer(this, intent, account, dialogId, () -> {
            if (ExpressiveEntryIntent.unlockedNotificationAccount(intent) != currentAccount) return;
            MessagesController controller = account.getMessagesController();
            if (controller.isMonoForum(dialogId)) {
                if (!DialogObject.isUserDialog(topicId) && !DialogObject.isChatDialog(topicId)) return;
            } else if (topicId < 0 || topicId > Integer.MAX_VALUE || controller.isForum(dialogId) && topicId == 0) {
                return;
            }
            // Only acknowledge the message range carried by this action.
            controller.markDialogAsRead(dialogId, maxId, maxId, 0, false, topicId, 0, true, 0);
        }, () -> {});
    }
}
