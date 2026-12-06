package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

import org.telegram.ui.LaunchActivity;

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

    @SuppressWarnings("unchecked")
    public static Class<? extends Activity> getMainActivityClass() {
        try {
            Class<?> cls = Class.forName(EXPRESSIVE_ACTIVITY_CLASS);
            if (Activity.class.isAssignableFrom(cls)) {
                return (Class<? extends Activity>) cls;
            }
        } catch (Throwable ignore) {
        }
        return LaunchActivity.class;
    }
}
