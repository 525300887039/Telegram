package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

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
