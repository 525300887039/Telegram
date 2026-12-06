package org.telegram.messenger;

import android.app.Activity;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * Lightweight standalone host bridge connecting :TMessagesProj services/controllers
 * to the active :TMessagesProj_App host Activity without any org.telegram.ui dependency.
 */
public final class ExpressiveHostBridge {

    private static volatile WeakReference<Activity> currentActivityRef = new WeakReference<>(null);
    private static volatile boolean darkTheme;

    private ExpressiveHostBridge() {
    }

    public static void setCurrentActivity(Activity activity) {
        currentActivityRef = new WeakReference<>(activity);
    }

    public static void clearCurrentActivity(Activity activity) {
        Activity existing = currentActivityRef.get();
        if (existing == null || existing == activity) {
            currentActivityRef = new WeakReference<>(null);
        }
    }

    public static Activity getCurrentActivity() {
        Activity activity = currentActivityRef.get();
        if (activity != null && (activity.isFinishing() || activity.isDestroyed())) {
            return null;
        }
        return activity;
    }

    public static boolean isForeground() {
        ForegroundDetector detector = ForegroundDetector.getInstance();
        return detector != null && detector.isForeground() && !ApplicationLoader.mainInterfacePaused;
    }

    public static boolean isDarkTheme() {
        return darkTheme;
    }

    public static void setDarkTheme(boolean dark) {
        darkTheme = dark;
        ThemePalette.setCurrentThemeDark(dark);
    }

    public static void showToast(CharSequence text) {
        if (text == null || text.length() == 0) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (ApplicationLoader.applicationContext != null) {
                Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
