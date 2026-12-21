package org.telegram.messenger;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import org.telegram.tgnet.TLRPC;

/**
 * Cross-module entry point resolver from :TMessagesProj to standalone Compose host
 * {@code org.telegram.ui.expressive.ExpressiveActivity} in :TMessagesProj_App.
 */
public final class ExpressiveEntryIntent {

    public static final String EXPRESSIVE_ACTIVITY_CLASS = "org.telegram.ui.expressive.ExpressiveActivity";

    private ExpressiveEntryIntent() {
    }

    public static Intent createMainIntent(Context context) {
        Context ctx = context != null ? context : ApplicationLoader.applicationContext;
        Intent intent = new Intent();
        if (ctx != null) {
            intent.setClassName(ctx.getPackageName(), EXPRESSIVE_ACTIVITY_CLASS);
        } else {
            intent.setClassName("org.telegram.messenger", EXPRESSIVE_ACTIVITY_CLASS);
        }
        return intent;
    }

    // The launcher is exported. Only this process can issue an answer action for its live call.
    private static final String ANSWER_TOKEN = java.util.UUID.randomUUID().toString();

    public static Intent createCallAnswerIntent(Context context, int account, long callId) {
        return createMainIntent(context).setAction("voip_answer")
                .putExtra("currentAccount", account).putExtra("call_id", callId)
                .putExtra("expressiveAnswerToken", ANSWER_TOKEN);
    }

    public static boolean isCallAnswerIntent(Intent intent) {
        return "voip_answer".equals(intent.getAction()) && ANSWER_TOKEN.equals(intent.getStringExtra("expressiveAnswerToken"));
    }

    /** Bind notification taps to the login that posted them, not just its reusable slot. */
    public static void putNotificationTarget(Intent intent, int slot, long userId, int loginTime, int messageId, long topicId) {
        intent.putExtra("currentAccount", slot);
        intent.putExtra("expressiveAccountKey", slot + ":" + userId + ":" + loginTime);
        if (intent.hasExtra("storyId") || intent.hasExtra("oauth_url")) return;
        if (intent.hasExtra("chatId") && topicId > 0) intent.putExtra("topicId", topicId);
        if (messageId > 0 && (intent.hasExtra("chatId") || intent.hasExtra("userId"))) {
            intent.putExtra("messageId", messageId);
        }
    }

    // PendingIntent ignores extras when matching actions. Keep a reply bound to the row that offered it.
    static void bindNotificationAction(Intent intent, int slot, long userId, int loginTime, long dialogId, long topicId, int messageId) {
        putNotificationTarget(intent, slot, userId, loginTime, 0, 0);
        intent.setData(Uri.parse("tg-notification:" + slot + ":" + userId + ":" + loginTime + ":" + dialogId + ":" + topicId + ":" + messageId));
    }

    static boolean matchesNotificationOwner(Intent intent, int slot, long userId, int loginTime) {
        return userId > 0 && intent.getIntExtra("currentAccount", -1) == slot &&
                (slot + ":" + userId + ":" + loginTime).equals(intent.getStringExtra("expressiveAccountKey"));
    }

    static int notificationAccount(Intent intent) {
        int slot = intent == null ? -1 : intent.getIntExtra("currentAccount", -1);
        if (!UserConfig.isValidAccount(slot)) return -1;
        UserConfig user = UserConfig.getInstance(slot);
        return matchesNotificationOwner(intent, slot, user.getClientUserId(), user.loginTime) ? slot : -1;
    }

    static boolean isAppLocked() {
        return SharedConfig.appLocked || SharedConfig.isWaitingForPasscodeEnter || AndroidUtilities.needShowPasscode(false);
    }

    static int unlockedNotificationAccount(Intent intent) {
        return isAppLocked() ? -1 : notificationAccount(intent);
    }

    /** A short peer lookup must finish before the receiver can be reclaimed. All callbacks run on the UI thread. */
    static void withNotificationPeer(BroadcastReceiver receiver, Intent intent, AccountInstance account, long dialogId,
                                     Runnable ready, Runnable unavailable) {
        MessagesController controller = account.getMessagesController();
        boolean user = DialogObject.isUserDialog(dialogId);
        if (user ? controller.getUser(dialogId) != null : controller.getChat(-dialogId) != null) {
            ready.run();
            return;
        }
        BroadcastReceiver.PendingResult pending = receiver.goAsync();
        class Lookup {
            boolean finished;
            final Runnable timeout = () -> finish(null, null);

            void finish(TLRPC.User storedUser, TLRPC.Chat storedChat) {
                if (finished) return;
                finished = true;
                AndroidUtilities.cancelRunOnUIThread(timeout);
                try {
                    if (notificationAccount(intent) != account.getCurrentAccount()) return;
                    if (user && storedUser != null && storedUser.id == dialogId) {
                        controller.putUser(storedUser, true);
                    } else if (!user && storedChat != null && storedChat.id == -dialogId) {
                        controller.putChat(storedChat, true);
                    } else {
                        unavailable.run();
                        return;
                    }
                    ready.run();
                } finally {
                    if (pending != null) pending.finish();
                }
            }
        }
        Lookup lookup = new Lookup();
        AndroidUtilities.runOnUIThread(lookup.timeout, 5000);
        MessagesStorage storage = account.getMessagesStorage();
        if (!storage.getStorageQueue().postRunnable(() -> {
            TLRPC.User storedUser = user ? storage.getUser(dialogId) : null;
            TLRPC.Chat storedChat = user ? null : storage.getChat(-dialogId);
            AndroidUtilities.runOnUIThread(() -> lookup.finish(storedUser, storedChat));
        })) lookup.timeout.run();
    }

    @SuppressWarnings("unchecked")
    public static Class<? extends Activity> getMainActivityClass() {
        try {
            Class<?> cls = Class.forName(EXPRESSIVE_ACTIVITY_CLASS);
            if (Activity.class.isAssignableFrom(cls)) {
                return (Class<? extends Activity>) cls;
            }
        } catch (Throwable ignore) {
        }
        return Activity.class;
    }
}
