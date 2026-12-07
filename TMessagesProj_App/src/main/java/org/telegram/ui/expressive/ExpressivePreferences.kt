package org.telegram.ui.expressive

import android.content.SharedPreferences
import org.telegram.messenger.MessagesController

internal const val EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND = "expressive_confirm_before_send"
internal const val EXPRESSIVE_PREF_AUTO_DOWNLOAD = "expressive_auto_download_media"
internal const val EXPRESSIVE_PREF_AUTO_MARK_READ = "expressive_auto_mark_read"

internal const val EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND = false
internal const val EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD = true
internal const val EXPRESSIVE_DEFAULT_AUTO_MARK_READ = true

internal fun readExpressiveConfirmBeforeSend(prefs: SharedPreferences): Boolean =
    prefs.getBoolean(EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND, EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND)

internal fun writeExpressiveConfirmBeforeSend(prefs: SharedPreferences, enabled: Boolean) {
    prefs.edit().putBoolean(EXPRESSIVE_PREF_CONFIRM_BEFORE_SEND, enabled).apply()
}

internal fun readExpressiveAutoDownload(prefs: SharedPreferences): Boolean =
    prefs.getBoolean(EXPRESSIVE_PREF_AUTO_DOWNLOAD, EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD)

internal fun writeExpressiveAutoDownload(prefs: SharedPreferences, enabled: Boolean) {
    prefs.edit().putBoolean(EXPRESSIVE_PREF_AUTO_DOWNLOAD, enabled).apply()
}

internal fun readExpressiveAutoMarkRead(prefs: SharedPreferences): Boolean =
    prefs.getBoolean(EXPRESSIVE_PREF_AUTO_MARK_READ, EXPRESSIVE_DEFAULT_AUTO_MARK_READ)

internal fun writeExpressiveAutoMarkRead(prefs: SharedPreferences, enabled: Boolean) {
    prefs.edit().putBoolean(EXPRESSIVE_PREF_AUTO_MARK_READ, enabled).apply()
}

internal fun readExpressiveConfirmBeforeSend(): Boolean = runCatching {
    readExpressiveConfirmBeforeSend(MessagesController.getGlobalMainSettings())
}.getOrDefault(EXPRESSIVE_DEFAULT_CONFIRM_BEFORE_SEND)

internal fun writeExpressiveConfirmBeforeSend(enabled: Boolean) {
    runCatching { writeExpressiveConfirmBeforeSend(MessagesController.getGlobalMainSettings(), enabled) }
}

internal fun readExpressiveAutoDownload(): Boolean = runCatching {
    readExpressiveAutoDownload(MessagesController.getGlobalMainSettings())
}.getOrDefault(EXPRESSIVE_DEFAULT_AUTO_DOWNLOAD)

internal fun writeExpressiveAutoDownload(enabled: Boolean) {
    runCatching { writeExpressiveAutoDownload(MessagesController.getGlobalMainSettings(), enabled) }
}

internal fun readExpressiveAutoMarkRead(): Boolean = runCatching {
    readExpressiveAutoMarkRead(MessagesController.getGlobalMainSettings())
}.getOrDefault(EXPRESSIVE_DEFAULT_AUTO_MARK_READ)

internal fun writeExpressiveAutoMarkRead(enabled: Boolean) {
    runCatching { writeExpressiveAutoMarkRead(MessagesController.getGlobalMainSettings(), enabled) }
}
