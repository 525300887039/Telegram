package org.telegram.ui.expressive

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.telegram.messenger.MessagesController

internal const val EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND = "expressive_confirm_before_send"
internal const val EXPRESSIVE_PREF_AUTO_DOWNLOAD = "expressive_auto_download_media"
internal const val EXPRESSIVE_PREF_AUTO_MARK_READ = "expressive_auto_mark_read"

internal const val EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND = false
internal const val EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD = true
internal const val EXPRESSIVE_DEFAULT_AUTO_MARK_READ = true

internal data class ExpressivePrefsSnapshot(
    val confirmBeforeSend: Boolean = EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND,
    val autoDownloadMedia: Boolean = EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD,
    val autoMarkRead: Boolean = EXPRESSIVE_DEFAULT_AUTO_MARK_READ
)

private object ExpressivePrefsReactiveStore {
    @Volatile
    var syncedFromPlatform = false
    var confirmBeforeSend by mutableStateOf(EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND)
    var autoDownloadMedia by mutableStateOf(EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD)
    var autoMarkRead by mutableStateOf(EXPRESSIVE_DEFAULT_AUTO_MARK_READ)

    fun ensureLoaded() {
        if (syncedFromPlatform) return
        val prefs = runCatching { MessagesController.getGlobalMainSettings() }.getOrNull() ?: return
        confirmBeforeSend = readExpressiveConfirmBeforeSend(prefs)
        autoDownloadMedia = readExpressiveAutoDownload(prefs)
        autoMarkRead = readExpressiveAutoMarkRead(prefs)
        syncedFromPlatform = true
    }
}

internal fun resetExpressivePreferencesStoreForTest() {
    ExpressivePrefsReactiveStore.syncedFromPlatform = false
    ExpressivePrefsReactiveStore.confirmBeforeSend = EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND
    ExpressivePrefsReactiveStore.autoDownloadMedia = EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD
    ExpressivePrefsReactiveStore.autoMarkRead = EXPRESSIVE_DEFAULT_AUTO_MARK_READ
}

internal fun syncExpressivePreferencesFrom(prefs: SharedPreferences) {
    ExpressivePrefsReactiveStore.confirmBeforeSend = readExpressiveConfirmBeforeSend(prefs)
    ExpressivePrefsReactiveStore.autoDownloadMedia = readExpressiveAutoDownload(prefs)
    ExpressivePrefsReactiveStore.autoMarkRead = readExpressiveAutoMarkRead(prefs)
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
}

internal fun currentExpressivePreferencesSnapshot(): ExpressivePrefsSnapshot {
    ExpressivePrefsReactiveStore.ensureLoaded()
    return ExpressivePrefsSnapshot(
        confirmBeforeSend = ExpressivePrefsReactiveStore.confirmBeforeSend,
        autoDownloadMedia = ExpressivePrefsReactiveStore.autoDownloadMedia,
        autoMarkRead = ExpressivePrefsReactiveStore.autoMarkRead
    )
}

@Composable
internal fun rememberExpressivePreferences(): ExpressivePrefsSnapshot {
    ExpressivePrefsReactiveStore.ensureLoaded()
    return ExpressivePrefsSnapshot(
        confirmBeforeSend = ExpressivePrefsReactiveStore.confirmBeforeSend,
        autoDownloadMedia = ExpressivePrefsReactiveStore.autoDownloadMedia,
        autoMarkRead = ExpressivePrefsReactiveStore.autoMarkRead
    )
}

internal fun readExpressiveConfirmBeforeSend(prefs: SharedPreferences): Boolean =
    prefs.getBoolean(EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND, EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND)

internal fun writeExpressiveConfirmBeforeSend(prefs: SharedPreferences, enabled: Boolean) {
    prefs.edit().putBoolean(EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND, enabled).apply()
    ExpressivePrefsReactiveStore.confirmBeforeSend = enabled
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
}

internal fun readExpressiveAutoDownload(prefs: SharedPreferences): Boolean =
    prefs.getBoolean(EXPRESSIVE_PREF_AUTO_DOWNLOAD, EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD)

internal fun writeExpressiveAutoDownload(prefs: SharedPreferences, enabled: Boolean) {
    prefs.edit().putBoolean(EXPRESSIVE_PREF_AUTO_DOWNLOAD, enabled).apply()
    ExpressivePrefsReactiveStore.autoDownloadMedia = enabled
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
}

internal fun readExpressiveAutoMarkRead(prefs: SharedPreferences): Boolean =
    prefs.getBoolean(EXPRESSIVE_PREF_AUTO_MARK_READ, EXPRESSIVE_DEFAULT_AUTO_MARK_READ)

internal fun writeExpressiveAutoMarkRead(prefs: SharedPreferences, enabled: Boolean) {
    prefs.edit().putBoolean(EXPRESSIVE_PREF_AUTO_MARK_READ, enabled).apply()
    ExpressivePrefsReactiveStore.autoMarkRead = enabled
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
}

internal fun readExpressiveConfirmBeforeSend(): Boolean {
    ExpressivePrefsReactiveStore.ensureLoaded()
    return ExpressivePrefsReactiveStore.confirmBeforeSend
}

internal fun writeExpressiveConfirmBeforeSend(enabled: Boolean) {
    ExpressivePrefsReactiveStore.confirmBeforeSend = enabled
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
    runCatching { writeExpressiveConfirmBeforeSend(MessagesController.getGlobalMainSettings(), enabled) }
}

internal fun readExpressiveAutoDownload(): Boolean {
    ExpressivePrefsReactiveStore.ensureLoaded()
    return ExpressivePrefsReactiveStore.autoDownloadMedia
}

internal fun writeExpressiveAutoDownload(enabled: Boolean) {
    ExpressivePrefsReactiveStore.autoDownloadMedia = enabled
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
    runCatching { writeExpressiveAutoDownload(MessagesController.getGlobalMainSettings(), enabled) }
}

internal fun readExpressiveAutoMarkRead(): Boolean {
    ExpressivePrefsReactiveStore.ensureLoaded()
    return ExpressivePrefsReactiveStore.autoMarkRead
}

internal fun writeExpressiveAutoMarkRead(enabled: Boolean) {
    ExpressivePrefsReactiveStore.autoMarkRead = enabled
    ExpressivePrefsReactiveStore.syncedFromPlatform = true
    runCatching { writeExpressiveAutoMarkRead(MessagesController.getGlobalMainSettings(), enabled) }
}
