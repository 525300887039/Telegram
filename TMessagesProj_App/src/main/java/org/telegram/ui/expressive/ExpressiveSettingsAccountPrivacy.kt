package org.telegram.ui.expressive

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import java.nio.charset.StandardCharsets

@Composable
internal fun ExpressiveSessionsSettingsScreen(accountSlot: Int) {
    val scope = rememberCoroutineScope()
    var sessions by remember(accountSlot) { mutableStateOf<List<TLRPC.TL_authorization>>(emptyList()) }
    var loading by remember(accountSlot) { mutableStateOf(true) }
    var loadFailure by remember(accountSlot) { mutableStateOf<String?>(null) }
    var busyHash by remember(accountSlot) { mutableStateOf<Long?>(null) }
    var endingAll by remember(accountSlot) { mutableStateOf(false) }
    val note = remember(accountSlot) { mutableStateOf<ActionNote?>(null) }
    var confirmSingle by remember { mutableStateOf<TLRPC.TL_authorization?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    var scannerOpen by remember { mutableStateOf(false) }
    var scannedToken by remember { mutableStateOf<ByteArray?>(null) }
    val pendingLogins = MessagesController.getInstance(accountSlot).unconfirmedAuthController

    fun loadSessions() {
        loading = true
        loadFailure = null
        scope.launch {
            runCatching {
                (sendExpressiveRpc(accountSlot, TL_account.getAuthorizations()) as TL_account.authorizations).authorizations.toList()
            }.onSuccess { sessions = it }.onFailure { error ->
                val text = failureText(error, ExSettings.failedToLoadActiveSessions)
                if (sessions.isEmpty()) loadFailure = text else note.value = ActionNote(text, failed = true)
            }
            loading = false
        }
    }

    /** Does something about the login [hash], or about all but this one. */
    fun act(hash: Long?, failure: String, request: suspend () -> Unit, onDone: () -> Unit) {
        if (hash != null) busyHash = hash else endingAll = true
        note.value = null
        scope.launch {
            runCatching { request() }.onSuccess { onDone() }
                .onFailure { note.value = ActionNote(failureText(it, failure), failed = true) }
            busyHash = null
            endingAll = false
        }
    }

    LaunchedEffect(accountSlot) { loadSessions() }

    // P2-B1: scan a desktop / web login QR and authorize it (auth.acceptLoginToken).
    if (scannerOpen) QrScannerDialog(
        onResult = { text ->
            scannerOpen = false
            val token = parseLoginTokenFromQr(text)
            if (token != null) scannedToken = token else note.value = ActionNote(ExSettings.thisIsNotATelegramLogin, failed = true)
        },
        onDismiss = { scannerOpen = false }
    )
    scannedToken?.let { token ->
        LoginTokenConfirmDialog(accountSlot, token) {
            scannedToken = null
            loadSessions()
        }
    }

    val current = remember(sessions) { sessions.firstOrNull { (it.flags and 1) != 0 || it.hash == 0L } }
    val others = remember(sessions, current) { sessions.filter { it !== current } }
    SettingsPage({
        ChatBarTools { BarButton(ExpressiveIcons.Refresh, ExSettings.refresh, enabled = !loading, onClick = ::loadSessions) }
        ActionNoteLine(note)
    }) {
        SettingsLine(ExSettings.scanQrToLogInOn, tint = MaterialTheme.colorScheme.primary) { scannerOpen = true }
        if (sessions.isEmpty()) loadFailure?.let { PageNote(it, onRetry = ::loadSessions) } ?: PageLoading()
        current?.let { SessionRow(it) }
        if (others.isNotEmpty()) {
            SettingsHeading(ExSettings.otherDevices(others.size))
            others.forEach { auth ->
                key(auth.hash) {
                    SessionRow(auth, busy = busyHash == auth.hash,
                        onConfirm = { act(auth.hash, ExSettings.loginConfirmationFailed, { confirmLogin(accountSlot, auth.hash) }, ::loadSessions) },
                        onEnd = { confirmSingle = auth })
                }
            }
            SettingsLine(
                if (endingAll) ExSettings.terminating else ExSettings.terminateAllOtherSessions, tint = MaterialTheme.colorScheme.error, enabled = !endingAll && busyHash == null
            ) { confirmAll = true }
        }
    }

    confirmSingle?.let { target ->
        AskDialog(ExSettings.terminate2(target.device_model.orEmpty().ifBlank { target.app_name.orEmpty() }), ExSettings.terminate, onAction = {
            confirmSingle = null
            act(target.hash, ExSettings.terminationFailed, { sendExpressiveRpc(accountSlot, TL_account.resetAuthorization().apply { hash = target.hash }) }) {
                sessions = sessions.filter { it.hash != target.hash }
                pendingLogins.forget(target.hash)
            }
        }, onDismiss = { confirmSingle = null }, dangerous = true) { Text(ExSettings.thisDeviceWillBeLoggedOut) }
    }
    if (confirmAll) AskDialog(ExSettings.terminateAllOtherSessions2, ExSettings.terminateAll, onAction = {
        confirmAll = false
        act(null, ExSettings.terminationFailed, { sendExpressiveRpc(accountSlot, TLRPC.TL_auth_resetAuthorizations()) }) {
            pendingLogins.auths.filter { !it.bot }.forEach { pendingLogins.forget(it.hash) }
            loadSessions()
        }
    }, onDismiss = { confirmAll = false }, dangerous = true) { Text(ExSettings.allOtherPhonesDesktopAndWeb) }
}

/** One device. Without [onEnd] it is this one. */
@Composable
private fun SessionRow(auth: TLRPC.TL_authorization, busy: Boolean = false, onConfirm: () -> Unit = {}, onEnd: (() -> Unit)? = null) {
    val active = remember(auth.date_active) { runCatching { LocaleController.formatDateTime(auth.date_active.toLong(), true) }.getOrDefault("") }
    Row(Modifier.fillMaxWidth().padding(horizontal = LINE_EDGE, vertical = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            val app = listOf(auth.app_name, auth.app_version).filterNot { it.isNullOrBlank() }.joinToString(" ")
            val where = listOf(
                listOf(auth.platform, auth.system_version).filterNot { it.isNullOrBlank() }.joinToString(" "),
                auth.country.orEmpty(), auth.region.orEmpty(), auth.ip.orEmpty()
            )
            Text(
                listOf(auth.device_model.orEmpty(), app).filter { it.isNotBlank() }.joinToString(" · ").ifEmpty { ExSettings.unknownDevice },
                style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis
            )
            Text(where.filter { it.isNotBlank() }.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                if (onEnd == null) ExSettings.thisDevice else ExSettings.lastActive(active), style = MaterialTheme.typography.labelSmall,
                color = if (onEnd == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (auth.unconfirmed && onEnd != null) {
                Text(ExSettings.newLoginAwaitingYourConfirmationTerminate, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                TextButton(onConfirm, enabled = !busy, contentPadding = PaddingValues(0.dp)) { Text(ExSettings.yesItSMe) }
            }
        }
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else if (onEnd != null) TextButton(onEnd) { Text(ExSettings.terminate, color = MaterialTheme.colorScheme.error) }
    }
}

private enum class PrivacyLevel(val label: String) {
    Everybody(ExSettings.everybody),
    Contacts(ExSettings.contactsOnly),
    Nobody(ExSettings.nobody)
}

private data class PrivacySettingItem(
    val rulesType: Int,
    val title: String,
    val keyFactory: () -> TLRPC.InputPrivacyKey
)

private val CORE_PRIVACY_ITEMS = listOf(
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_PHONE, ExSettings.phoneNumberVisibility) { TLRPC.TL_inputPrivacyKeyPhoneNumber() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_LASTSEEN, ExSettings.lastSeenOnline) { TLRPC.TL_inputPrivacyKeyStatusTimestamp() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_PHOTO, ExSettings.profilePhoto) { TLRPC.TL_inputPrivacyKeyProfilePhoto() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_FORWARDS, ExSettings.forwardedMessageLinks) { TLRPC.TL_inputPrivacyKeyForwards() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_CALLS, ExSettings.voiceVideoCalls) { TLRPC.TL_inputPrivacyKeyPhoneCall() },
    PrivacySettingItem(ContactsController.PRIVACY_RULES_TYPE_INVITE, ExSettings.whoCanAddMeToGroups) { TLRPC.TL_inputPrivacyKeyChatInvite() }
)

/** P0-11: null while the rules are not loaded yet (never render "Nobody" for unknown rules). */
private fun parsePrivacyLevel(rules: List<TLRPC.PrivacyRule>?): PrivacyLevel? {
    if (rules == null) return null
    rules.forEach { rule ->
        when (rule) {
            is TLRPC.TL_privacyValueAllowAll -> return PrivacyLevel.Everybody
            is TLRPC.TL_privacyValueAllowContacts -> return PrivacyLevel.Contacts
            is TLRPC.TL_privacyValueDisallowAll -> return PrivacyLevel.Nobody
        }
    }
    return PrivacyLevel.Nobody
}

/** User ids of allow/deny exception rules that the [isKnown] resolver cannot map to a TLRPC.User. */
internal fun findUnresolvedPrivacyUserIds(rules: List<TLRPC.PrivacyRule>?, isKnown: (Long) -> Boolean): List<Long> =
    rules.orEmpty().flatMap { rule ->
        when (rule) {
            is TLRPC.TL_privacyValueAllowUsers -> rule.users
            is TLRPC.TL_privacyValueDisallowUsers -> rule.users
            else -> emptyList()
        }
    }.distinct().filterNot(isKnown)

/**
 * P0-11: resolves exception users missing from memory via the local database before building the rule
 * set; aborts instead of silently dropping "always allow / never allow" users.
 */
private suspend fun buildPrivacyInputRulesSafely(
    accountSlot: Int,
    existingRules: List<TLRPC.PrivacyRule>?,
    target: PrivacyLevel,
    controller: MessagesController
): ArrayList<TLRPC.InputPrivacyRule> {
    val missing = findUnresolvedPrivacyUserIds(existingRules) { uid ->
        controller.getUser(uid)?.let { controller.getInputUser(it) !is TLRPC.TL_inputUserEmpty } == true
    }
    if (missing.isNotEmpty()) {
        val loaded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { MessagesStorage.getInstance(accountSlot).getUsers(ArrayList(missing)) }.getOrDefault(arrayListOf())
        }
        loaded.forEach { controller.putUser(it, true) }
        val stillMissing = findUnresolvedPrivacyUserIds(existingRules) { uid ->
            controller.getUser(uid)?.let { controller.getInputUser(it) !is TLRPC.TL_inputUserEmpty } == true
        }
        check(stillMissing.isEmpty()) {
            ExSettings.exceptionUsersArenTLoadedYet(stillMissing.size)
        }
    }
    return buildPrivacyInputRules(existingRules, target, controller)
}

private fun buildPrivacyInputRules(
    existingRules: List<TLRPC.PrivacyRule>?,
    target: PrivacyLevel,
    controller: MessagesController
): ArrayList<TLRPC.InputPrivacyRule> {
    val out = ArrayList<TLRPC.InputPrivacyRule>()
    existingRules.orEmpty().forEach { rule ->
        when (rule) {
            is TLRPC.TL_privacyValueAllowUsers -> if (target != PrivacyLevel.Everybody && rule.users.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueAllowUsers()
                rule.users.forEach { uid ->
                    controller.getUser(uid)?.let { u ->
                        val inputUser = controller.getInputUser(u)
                        if (inputUser !is TLRPC.TL_inputUserEmpty) r.users.add(inputUser)
                    }
                }
                if (r.users.isNotEmpty()) out.add(r)
            }
            is TLRPC.TL_privacyValueAllowChatParticipants -> if (target != PrivacyLevel.Everybody && rule.chats.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueAllowChatParticipants()
                r.chats.addAll(rule.chats)
                out.add(r)
            }
            is TLRPC.TL_privacyValueDisallowUsers -> if (target != PrivacyLevel.Nobody && rule.users.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueDisallowUsers()
                rule.users.forEach { uid ->
                    controller.getUser(uid)?.let { u ->
                        val inputUser = controller.getInputUser(u)
                        if (inputUser !is TLRPC.TL_inputUserEmpty) r.users.add(inputUser)
                    }
                }
                if (r.users.isNotEmpty()) out.add(r)
            }
            is TLRPC.TL_privacyValueDisallowChatParticipants -> if (target != PrivacyLevel.Nobody && rule.chats.isNotEmpty()) {
                val r = TLRPC.TL_inputPrivacyValueDisallowChatParticipants()
                r.chats.addAll(rule.chats)
                out.add(r)
            }
        }
    }
    out.add(
        when (target) {
            PrivacyLevel.Everybody -> TLRPC.TL_inputPrivacyValueAllowAll()
            PrivacyLevel.Contacts -> TLRPC.TL_inputPrivacyValueAllowContacts()
            PrivacyLevel.Nobody -> TLRPC.TL_inputPrivacyValueDisallowAll()
        }
    )
    return out
}

internal fun saveNewPasscode(accountSlot: Int, passcodeType: Int, rawSecret: String) {
    val salt = ByteArray(16)
    Utilities.random.nextBytes(salt)
    val passcodeBytes = rawSecret.toByteArray(StandardCharsets.UTF_8)
    val bytes = ByteArray(32 + passcodeBytes.size)
    System.arraycopy(salt, 0, bytes, 0, 16)
    System.arraycopy(passcodeBytes, 0, bytes, 16, passcodeBytes.size)
    System.arraycopy(salt, 0, bytes, passcodeBytes.size + 16, 16)
    SharedConfig.passcodeSalt = salt
    SharedConfig.passcodeHash = Utilities.bytesToHex(Utilities.computeSHA256(bytes, 0, bytes.size.toLong()))
    SharedConfig.passcodeType = passcodeType
    SharedConfig.allowScreenCapture = false
    SharedConfig.badPasscodeTries = 0
    SharedConfig.passcodeRetryInMs = 0
    SharedConfig.saveConfig()
    ExpressiveSecureState.bump()
    MediaDataController.getInstance(accountSlot).buildShortcuts()
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.didSetPasscode)
}

private sealed interface PasscodeModal {
    data object Enable : PasscodeModal
    data object VerifyChange : PasscodeModal
    data object SetNewAfterVerify : PasscodeModal
    data object VerifyDisable : PasscodeModal
}

/** What follows the rows of the block list. The server hands it out in pages. */
internal enum class BlockedListFooter { None, Empty, Loading, Retry, LoadMore }

/** [total] is negative until the server has answered once. */
internal fun blockedListFooter(shown: Int, total: Int, endReached: Boolean, loading: Boolean): BlockedListFooter = when {
    shown > 0 && total >= 0 && (endReached || shown >= total) -> BlockedListFooter.None
    loading -> BlockedListFooter.Loading
    total < 0 -> BlockedListFooter.Retry
    shown == 0 && (endReached || total == 0) -> BlockedListFooter.Empty
    else -> BlockedListFooter.LoadMore
}

@Composable
internal fun ExpressivePrivacySettingsScreen(
    accountSlot: Int,
    onOpenPeer: (ChatSelection) -> Unit = {},
    onPasscodeChanged: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    val note = remember(accountSlot) { mutableStateOf<ActionNote?>(null) }
    val blockOwner = remember(accountSlot) { DialogAccount.of(accountSlot) }
    val controller = remember(accountSlot) { MessagesController.getInstance(accountSlot) }
    val blockGeneration = remember(accountSlot) { controller.permissionLoginGeneration }
    var unblockingId by remember(accountSlot) { mutableStateOf<Long?>(null) }

    DisposableEffect(accountSlot) {
        ContactsController.getInstance(accountSlot).loadPrivacySettings(false)
        controller.getBlockedPeers(true)
        revision++
        val accCenter = NotificationCenter.getInstance(accountSlot)
        val global = NotificationCenter.getGlobalInstance()
        val obs = NotificationCenter.NotificationCenterDelegate { _, _, _ -> revision++ }
        accCenter.addObserver(obs, NotificationCenter.privacyRulesUpdated)
        accCenter.addObserver(obs, NotificationCenter.blockedUsersDidLoad)
        global.addObserver(obs, NotificationCenter.didSetPasscode)
        onDispose {
            accCenter.removeObserver(obs, NotificationCenter.privacyRulesUpdated)
            accCenter.removeObserver(obs, NotificationCenter.blockedUsersDidLoad)
            global.removeObserver(obs, NotificationCenter.didSetPasscode)
        }
    }

    val blockedIds = remember(accountSlot, revision) { controller.blockePeers.let { peers -> (0 until peers.size()).map(peers::keyAt) } }
    val blockedTotal = controller.totalBlockedCount
    val blockedFooter = blockedListFooter(blockedIds.size, blockedTotal, controller.blockedEndReached, controller.loadingBlockedPeers)
    var blockedAskedAt by remember(accountSlot) { mutableIntStateOf(-1) }
    fun loadBlocked() {
        controller.getBlockedPeers(controller.totalBlockedCount < 0)
        revision++
    }
    fun unblock(peerId: Long) {
        val target = PermissionTarget(ChatKey(blockOwner, peerId), blockGeneration)
        unblockingId = peerId
        note.value = null
        scope.launch {
            try {
                unblockAndVerifyPeer(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                note.value = ActionNote(failureText(failure, ExSettings.couldnTUnblock), failed = true)
                if (target.isCurrent()) controller.getBlockedPeers(true)
            } finally {
                unblockingId = null
                revision++
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        ActionNoteLine(note)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = SETTINGS_PADDING) {
            item("passcode") { PasscodeLines(accountSlot, revision) { revision++; onPasscodeChanged() } }
            item("two-step") { TwoStepPasswordLines(accountSlot, note) }
            item("rules") { PrivacyRuleLines(accountSlot, revision, note) { revision++ } }
            item("extras") { PrivacyExtrasLines(accountSlot, note) }
            item("blocked") {
                SettingsHeading(if (blockedTotal < 0 && blockedIds.isEmpty()) ExSettings.removedUsers else ExSettings.blockedUsers(maxOf(blockedTotal, blockedIds.size)))
            }
            items(blockedIds, key = { "blocked-${it}" }) { peerId ->
                val peer = remember(peerId, revision) { peerSelection(blockOwner, peerId) }
                PeerRow(peer.name, peerId, peer.kind, "", onClick = { onOpenPeer(peer) }, end = {
                    TextButton({ unblock(peerId) }, enabled = unblockingId == null) { Text(if (unblockingId == peerId) ExSettings.processing else ExSettings.unblock) }
                })
            }
            item("blocked-end") {
                when (blockedFooter) {
                    BlockedListFooter.None -> Unit
                    BlockedListFooter.Empty -> PageNote(ExSettings.blockListIsEmpty)
                    BlockedListFooter.Loading -> PageLoading()
                    BlockedListFooter.Retry -> PageNote(ExSettings.failedToLoadBlockList, onRetry = ::loadBlocked)
                    BlockedListFooter.LoadMore -> {
                        LaunchedEffect(blockedIds.size) {
                            // Scrolling here loads the next page, once per list size: after a failure the button is the way on.
                            if (blockedAskedAt != blockedIds.size) {
                                blockedAskedAt = blockedIds.size
                                loadBlocked()
                            }
                        }
                        Box(Modifier.fillMaxWidth(), Alignment.Center) { TextButton(::loadBlocked) { Text(Ex.loadMore) } }
                    }
                }
            }
        }
    }
}

private fun autoLockLabel(seconds: Int) = when {
    seconds == 0 -> Ex.close
    seconds < 3600 -> ExSettings.min(seconds / 60)
    else -> ExSettings.hr(seconds / 3600)
}

/** The lock of the app itself. */
@Composable
private fun PasscodeLines(accountSlot: Int, changes: Int, onChanged: () -> Unit) {
    var modal by remember { mutableStateOf<PasscodeModal?>(null) }
    val locked = remember(changes) { SharedConfig.passcodeHash.isNotEmpty() }
    SwitchLine(ExSettings.appPasscodeLock, locked) { modal = if (it) PasscodeModal.Enable else PasscodeModal.VerifyDisable }
    if (locked) {
        SettingsLine(ExSettings.changeAppPasscode) { modal = PasscodeModal.VerifyChange }
        SettingsLine(ExSettings.lockAppNow) {
            SharedConfig.appLocked = true
            SharedConfig.saveConfig()
            onChanged()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            var biometric by remember { mutableStateOf(SharedConfig.useFingerprintLock) }
            SwitchLine(ExSettings.unlockWithBiometrics, biometric) { SharedConfig.useFingerprintLock = it; SharedConfig.saveConfig(); biometric = it }
        }
        // A new passcode turns this off again.
        var capture by remember(changes) { mutableStateOf(SharedConfig.allowScreenCapture) }
        SwitchLine(ExSettings.allowScreenshotsAndRecentsPreview, capture) { SharedConfig.allowScreenCapture = it; SharedConfig.saveConfig(); ExpressiveSecureState.bump(); capture = it }
        var after by remember { mutableIntStateOf(SharedConfig.autoLockIn) }
        MenuLine(ExSettings.autoLock, listOf(0, 60, 300, 3600, 18000), after, ::autoLockLabel) { SharedConfig.autoLockIn = it; SharedConfig.saveConfig(); after = it }
    }
    modal?.let { asked ->
        PasscodeConfigDialog(asked, accountSlot, onDismiss = { modal = null }) { next ->
            modal = next
            if (next == null) onChanged()
        }
    }
}

/** Who can see what of this account, or reach it. */
@Composable
private fun PrivacyRuleLines(accountSlot: Int, changes: Int, note: MutableState<ActionNote?>, onSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    val contacts = remember(accountSlot) { ContactsController.getInstance(accountSlot) }
    val controller = remember(accountSlot) { MessagesController.getInstance(accountSlot) }
    var saving by remember(accountSlot) { mutableStateOf(emptySet<Int>()) }
    SettingsHeading(ExSettings.privacyVisibility)
    CORE_PRIVACY_ITEMS.forEach { item ->
        val known = remember(accountSlot, changes) { contacts.getPrivacyRules(item.rulesType) }
        val level = parsePrivacyLevel(known)
        MenuLine(item.title, PrivacyLevel.entries, level, PrivacyLevel::label, busy = item.rulesType in saving || level == null) { wanted ->
            saving = saving + item.rulesType
            note.value = null
            scope.launch {
                runCatching {
                    val answer = sendExpressiveRpc(accountSlot, TL_account.setPrivacy().apply {
                        key = item.keyFactory()
                        rules = buildPrivacyInputRulesSafely(accountSlot, known, wanted, controller)
                    }) as TL_account.privacyRules
                    controller.putUsers(answer.users, false)
                    controller.putChats(answer.chats, false)
                    contacts.setPrivacyRules(answer.rules, item.rulesType)
                }.onSuccess { onSaved() }.onFailure { note.value = ActionNote(failureText(it, ExSettings.failedToUpdate(item.title)), failed = true) }
                saving = saving - item.rulesType
            }
        }
    }
}

@Composable
private fun PasscodeConfigDialog(modal: PasscodeModal, accountSlot: Int, onDismiss: () -> Unit, onNext: (PasscodeModal?) -> Unit) {
    val verify = modal == PasscodeModal.VerifyChange || modal == PasscodeModal.VerifyDisable
    var type by remember(modal) { mutableIntStateOf(if (verify) SharedConfig.passcodeType else SharedConfig.PASSCODE_TYPE_PIN) }
    var secret by remember(modal) { mutableStateOf("") }
    var repeated by remember(modal) { mutableStateOf("") }
    var error by remember(modal) { mutableStateOf<String?>(null) }
    val pin = type == SharedConfig.PASSCODE_TYPE_PIN
    fun typed(raw: String) = if (pin) raw.filter(Char::isDigit).take(PIN_LENGTH) else raw.take(64)

    fun verifyTyped() {
        // P2-A6: verification shares the lock screen's brute-force limiter.
        val wait = currentPasscodeRetrySeconds()
        if (wait > 0) {
            error = ExSettings.tooManyAttemptsTryAgainIn(waitText(wait))
            return
        }
        if (!SharedConfig.checkPasscode(secret)) {
            SharedConfig.increaseBadPasscodeTries()
            secret = ""
            error = ExSettings.incorrectCurrentPasswordPleaseTryAgain
            return
        }
        SharedConfig.badPasscodeTries = 0
        if (modal == PasscodeModal.VerifyDisable) {
            SharedConfig.passcodeHash = ""
            SharedConfig.passcodeSalt = byteArrayOf()
            SharedConfig.appLocked = false
            SharedConfig.isWaitingForPasscodeEnter = false
            SharedConfig.passcodeRetryInMs = 0
        }
        SharedConfig.saveConfig()
        if (modal == PasscodeModal.VerifyDisable) {
            MediaDataController.getInstance(accountSlot).buildShortcuts()
            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.didSetPasscode)
            onNext(null)
        } else onNext(PasscodeModal.SetNewAfterVerify)
    }

    fun save() {
        error = when {
            pin && secret.length != PIN_LENGTH -> ExSettings.enterADigitNumericPin(PIN_LENGTH)
            secret.isEmpty() -> ExSettings.passwordCannotBeEmpty
            secret != repeated -> ExSettings.passwordsDonTMatch
            else -> null
        }
        if (pin && secret != repeated) repeated = "" // The digits cannot be seen, so they are typed anew.
        if (error == null) {
            saveNewPasscode(accountSlot, type, secret)
            onNext(null)
        }
    }

    val leave = askingToLeave(!verify && secret.isNotEmpty(), onDismiss)
    AlertDialog(
        onDismissRequest = leave,
        title = {
            Text(when (modal) {
                PasscodeModal.Enable -> ExSettings.enableAppPasscodeLock
                PasscodeModal.VerifyChange -> ExSettings.verifyCurrentPassword
                PasscodeModal.SetNewAfterVerify -> ExSettings.setNewPassword
                PasscodeModal.VerifyDisable -> ExSettings.turnOffAppPasscodeLock
            })
        },
        text = {
            val first = rememberTypingFocus(modal, type)
            val second = remember { FocusRequester() }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!verify) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    fun choose(next: Int) { type = next; secret = ""; repeated = ""; error = null }
                    ChoiceChip(ExSettings.digitPin(PIN_LENGTH), pin) { choose(SharedConfig.PASSCODE_TYPE_PIN) }
                    ChoiceChip(ExSettings.customPassword, !pin) { choose(SharedConfig.PASSCODE_TYPE_PASSWORD) }
                }
                SecretField(
                    secret, { raw ->
                        secret = typed(raw)
                        error = null
                        if (pin && secret.length == PIN_LENGTH) { if (verify) verifyTyped() else second.requestFocus() }
                    },
                    if (verify) ExSettings.currentPassword else ExSettings.newPassword, Modifier.focusRequester(first), digits = pin, onDone = if (verify) ::verifyTyped else null
                )
                if (!verify) SecretField(
                    repeated, { raw ->
                        repeated = typed(raw)
                        error = null
                        if (pin && repeated.length == PIN_LENGTH) save()
                    },
                    ExSettings.enterAgain, Modifier.focusRequester(second), digits = pin, onDone = ::save
                )
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val off = modal == PasscodeModal.VerifyDisable
            TextButton(
                if (verify) ::verifyTyped else ::save,
                colors = if (off) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors()
            ) { Text(if (off) ExSettings.turnOffPasscodeLock else if (verify) ExSettings.next else Ex.save) }
        },
        dismissButton = { TextButton(leave) { Text(Ex.cancel) } }
    )
}
