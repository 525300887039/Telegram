package org.telegram.ui.expressive

import androidx.compose.runtime.Immutable
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.TLRPC
import java.io.File

internal const val ARCHIVE_FOLDER_ID = -1

@Immutable
internal data class DialogFolder(
    val id: Int,
    val title: String,
    val unreadCount: Int = 0,
    val isArchive: Boolean = false
)

internal fun formatDialogPreview(
    message: TLRPC.Message,
    ignoredRestrictionReasons: Set<String> = emptySet()
): String {
    val safe = cachedMessage(message, message.id, message.date, message.out, message.ttl_period, ignoredRestrictionReasons)
    val raw = if (safe.hasTextSpoiler && safe.source != null && !safe.source.message.isNullOrBlank()) {
        maskSpoilerText(safe.source.message, safe.source.entities)
    } else {
        safe.text
    }
    return raw.replace('\n', ' ').trim()
}

internal data class DialogAccount(val slot: Int, val userId: Long, val loginTime: Int = 0) {
    val key: String get() = "$slot:$userId:$loginTime"
    fun isCurrent(): Boolean = UserConfig.getInstance(slot).let { it.clientUserId == userId && it.loginTime == loginTime }
}

@Immutable
internal data class DialogRow(
    val id: Long,
    val name: String,
    val count: Int,
    val marked: Boolean,
    val preview: String = "",
    val time: String = "",
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val kind: PeerKind = PeerKind.User,
    val avatarFile: File? = null,
    val archived: Boolean = false
)
