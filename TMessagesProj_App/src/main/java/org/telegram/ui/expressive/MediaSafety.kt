package org.telegram.ui.expressive

import java.io.File

/** FileLoader has one set of directories for the process. Path mappings do not prove exclusive ownership. */
internal fun cacheScopeProblem(
    owner: DialogAccount, selectedSlot: Int, current: DialogAccount, otherAccount: Boolean, locked: Boolean
): String? = when {
    locked -> ExMedia.unlockFirstBeforeClearingCache
    owner.userId <= 0L || selectedSlot != owner.slot || current != owner -> ExMedia.accountChangedPleaseReopenStorageSettings
    otherAccount -> ExMedia.multipleAccountsShareTheMediaFolder
    else -> null
}

// FileLoadOperation can write a .temp file while the loader tracks the final name.
private val partialDownload = Regex("""(?:-?\d+_-?\d+|[a-fA-F0-9]{32})\.temp""")

internal fun protectedCacheName(name: String): Boolean =
    name == ".nomedia" || name.startsWith("cache4.db") || name.startsWith("tgnet.dat") ||
        name == "expressive-attachments" || name == "expressive-camera" || name == "expressive-share" ||
        // ImageLoader creates these before the outgoing row, including album members and thumbnails.
        name.startsWith("${Int.MIN_VALUE}_") || name.endsWith(".enc") || name.endsWith(".key") ||
        name.endsWith(".iv") || name.endsWith(".pt") || name.endsWith(".preload") ||
        name.contains("_temp.") || name.endsWith(".temp.gz") || partialDownload.matches(name)

/** Scan and deletion share the same boundary. Only direct files of explicit private buckets qualify. */
internal suspend fun queuedAttachmentPathsForActiveAccounts(): Set<String>? {
    val paths = linkedSetOf<String>()
    for (slot in 0 until org.telegram.messenger.UserConfig.MAX_ACCOUNT_COUNT) {
        val config = org.telegram.messenger.UserConfig.getInstance(slot)
        if (!config.isClientActivated) continue
        val account = DialogAccount.of(slot)
        val queued = readStorage<Set<String>?>(ChatKey(account, account.userId), null) { db ->
            queuedAttachmentPaths(db, account.userId)
        } ?: return null
        if (!account.isCurrent()) return null
        paths += queued
    }
    return paths
}

internal fun hasActiveOutgoingTransfer(slot: Int): Boolean =
    org.telegram.messenger.SendMessagesHelper.getInstance(slot).hasPendingMedia() ||
        org.telegram.messenger.FileLoader.getInstance(slot).hasActiveUploads()

internal fun visitMediaCache(
    directory: File, privateRoots: Set<File>, publicRoots: Set<File>, queuedPaths: Set<String>,
    inUse: (File) -> Boolean, visit: (File) -> Unit
) {
    if (!directory.isDirectory || protectedCacheName(directory.name)) return
    val root = directory.canonicalFile
    if (root != File(directory.parentFile?.canonicalFile, directory.name)) return
    if (privateRoots.none { root == it || root.path.startsWith(it.path + File.separator) }) return
    if (publicRoots.any { root == it || root.path.startsWith(it.path + File.separator) }) return
    for (file in directory.listFiles() ?: return) {
        if (protectedCacheName(file.name) || !file.isFile) continue
        val actual = file.canonicalFile
        if (actual != File(root, file.name) || actual.path in queuedPaths || inUse(file)) continue
        visit(actual)
    }
}
