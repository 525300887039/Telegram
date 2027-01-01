package org.telegram.ui.expressive

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account

private val TELEGRAM_EDIT_USERNAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*$")

/** What is wrong with a username, as far as that can be told without the server. An empty one is right: it takes the username away. */
internal fun validateTelegramUsername(raw: String): String? {
    val clean = raw.trim().removePrefix("@")
    return when {
        clean.isEmpty() -> null
        !TELEGRAM_EDIT_USERNAME_REGEX.matches(clean) -> ExProfile.useOnlyLettersDigitsAndUnderscores
        clean.length < 5 -> ExProfile.tooShortAtLeast5Characters
        clean.length > 32 -> ExProfile.tooLongAtMost32Characters
        else -> null
    }
}

internal fun performExpressiveLogout(
    slot: Int,
    chatDrafts: ChatDraftStore,
    onCompleted: () -> Unit
) {
    if (!UserConfig.isValidAccount(slot) || !UserConfig.getInstance(slot).isClientActivated) {
        onCompleted()
        return
    }
    val controller = MessagesController.getInstance(slot)
    // P2-A6: an active call on this account must end before its session is destroyed.
    runCatching {
        org.telegram.messenger.voip.VoIPService.getSharedInstance()?.takeIf { it.account == slot }?.hangUp()
    }
    controller.performLogout(1)
    val remainingAccounts = (0 until UserConfig.MAX_ACCOUNT_COUNT).mapNotNull { s ->
        UserConfig.getInstance(s).let { cfg -> cfg.currentUser?.let { DialogAccount(s, it.id, cfg.loginTime) } }
    }
    chatDrafts.retainAccounts(remainingAccounts)
    if (remainingAccounts.isEmpty()) {
        // Last account gone: the local passcode would otherwise lock an empty app.
        SharedConfig.passcodeHash = ""
        SharedConfig.passcodeSalt = byteArrayOf()
        SharedConfig.appLocked = false
        SharedConfig.isWaitingForPasscodeEnter = false
        SharedConfig.badPasscodeTries = 0
        SharedConfig.passcodeRetryInMs = 0
        SharedConfig.saveConfig()
    } else {
        val next = remainingAccounts.firstOrNull { it.slot == UserConfig.selectedAccount } ?: remainingAccounts.first()
        if (UserConfig.selectedAccount != next.slot) {
            UserConfig.selectedAccount = next.slot
            UserConfig.getInstance(0).saveConfig(false)
        }
        if (!ApplicationLoader.mainInterfacePaused) {
            runCatching { org.telegram.tgnet.ConnectionsManager.getInstance(next.slot).setAppPaused(false, false) }
        }
    }
    ExpressiveBitmapCache.evictAll()
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.activeAccountChanged, UserConfig.selectedAccount)
    onCompleted()
}

/** What others see of an account. [about] is null as long as it is not known here. */
internal data class ProfileText(val first: String = "", val last: String = "", val about: String? = null, val username: String = "")

/** What is not the same any more, and nothing else goes to the server. Null is what stays as it is. */
internal data class ProfileChange(val name: Pair<String, String>?, val about: String?, val username: String?) {
    val any: Boolean get() = name != null || about != null || username != null
}

internal fun profileChange(saved: ProfileText, typed: ProfileText): ProfileChange = ProfileChange(
    name = (typed.first.trim() to typed.last.trim()).takeIf { it != saved.first to saved.last },
    // Before it is known what is there, an empty field does not mean that it should be empty.
    about = typed.about?.trim()?.takeIf { it != saved.about.orEmpty() },
    username = typed.username.takeIf { it != saved.username }
)

/** What stands under a username that was typed, and whether it could be saved like this. */
internal data class UsernameVerdict(val text: String, val usable: Boolean)

/** [check] asks the server for what stands against the name, or null if nothing does. */
internal suspend fun judgeUsername(name: String, check: suspend (String) -> String?): UsernameVerdict {
    if (name.isEmpty()) return UsernameVerdict(ExProfile.afterSavingYouWillHaveNo, usable = true)
    validateTelegramUsername(name)?.let { return UsernameVerdict(it, usable = false) }
    return try {
        val against = check(name)
        UsernameVerdict(against ?: ExProfile.available, usable = against == null)
    } catch (e: Exception) {
        // Nothing is known about it then. The server says so when it is saved.
        UsernameVerdict(failureText(e, ExProfile.couldnTCheck), usable = true)
    }
}

/** Asks about the username once the typing has come to a rest. Null as long as there is nothing to say. */
@Composable
private fun rememberUsernameVerdict(name: String, saved: String, check: suspend (String) -> String?): UsernameVerdict? {
    var verdict by remember { mutableStateOf<UsernameVerdict?>(null) }
    LaunchedEffect(name, saved) {
        verdict = null
        // Capital letters do not make it another name. The server would say that it is taken, by oneself.
        if (name.equals(saved, ignoreCase = true)) return@LaunchedEffect
        delay(500)
        verdict = judgeUsername(name, check)
    }
    return verdict
}

/** What the page of the own profile has done for it. */
internal class ProfileEditor(
    val checkUsername: suspend (String) -> String? = { null },
    val save: suspend (ProfileChange) -> Unit = {},
    /** Lets another picture be chosen, and comes back once others see it. */
    val changePicture: (suspend () -> Unit)? = null
)

@Composable
internal fun ExpressiveEditProfileScreen(accountSlot: Int, onProfileUpdated: () -> Unit, onLeave: () -> Unit) {
    val context = LocalContext.current
    val pickImage = LocalImageUriPicker.current
    val controller = MessagesController.getInstance(accountSlot)
    val revision = rememberNotificationRevision(accountSlot, NotificationCenter.mainUserInfoChanged, NotificationCenter.userInfoDidLoad)
    val user = remember(accountSlot, revision) { UserConfig.getInstance(accountSlot).currentUser } ?: return
    val saved = remember(accountSlot, revision) {
        ProfileText(
            user.first_name.orEmpty(), user.last_name.orEmpty(), controller.getUserFull(user.id)?.let { it.about.orEmpty() },
            UserObject.getPublicUsername(user, true).orEmpty()
        )
    }
    val pictureId = remember(accountSlot, revision) { user.photo?.photo_id ?: 0L }
    LaunchedEffect(accountSlot) { if (saved.about == null) controller.loadUserInfo(user, false, 0) }
    key(accountSlot) {
        EditProfilePage(
            user.id, pictureId, saved, controller.aboutLimit,
            ProfileEditor(
                checkUsername = { usernameTaken(accountSlot, it) },
                // Something can be saved already when the rest of it fails.
                save = { try { saveProfile(accountSlot, it) } finally { onProfileUpdated() } },
                changePicture = if (pickImage == null) null else ({
                    pickImage()?.let { sendOwnPicture(context, accountSlot, it); onProfileUpdated() }
                })
            ),
            onLeave
        )
    }
}

private val NO_ANSWER: String get() = ExProfile.networkDidnTRespondPleaseTry

private suspend fun usernameTaken(slot: Int, name: String): String? = try {
    val free = sendTimedExpressiveRpc(slot, TL_account.checkUsername().apply { username = name }, NO_ANSWER) is TLRPC.TL_boolTrue
    if (free) null else ExProfile.alreadyTaken
} catch (e: ExpressiveRpcException) {
    // This is an answer as well.
    if ("USERNAME_" in e.rpcText) failureText(e, ExProfile.unavailable) else throw e
}

private fun checkOwnAccount(slot: Int) =
    check(UserConfig.selectedAccount == slot && UserConfig.getInstance(slot).isClientActivated) { ExProfile.activeAccountSwitchedPleaseGoBack }

private suspend fun saveProfile(slot: Int, change: ProfileChange) {
    checkOwnAccount(slot)
    val controller = MessagesController.getInstance(slot)
    if (change.name != null || change.about != null) {
        val user = sendTimedExpressiveRpc(slot, TL_account.updateProfile().apply {
            change.name?.let { (first, last) -> flags = flags or 1 or 2; first_name = first; last_name = last }
            change.about?.let { flags = flags or 4; about = it }
        }, NO_ANSWER) as TLRPC.User
        if (change.about != null) controller.getUserFull(user.id)?.let { it.about = change.about } ?: controller.loadUserInfo(user, true, 0)
        keepOwnUser(slot, user)
    }
    if (change.username != null) {
        keepOwnUser(slot, sendTimedExpressiveRpc(slot, TL_account.updateUsername().apply { username = change.username }, NO_ANSWER) as TLRPC.User)
    }
}

private fun keepOwnUser(slot: Int, user: TLRPC.User) {
    MessagesController.getInstance(slot).putUser(user, false)
    UserConfig.getInstance(slot).run { setCurrentUser(user); saveConfig(true) }
    NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
    NotificationCenter.getInstance(slot).postNotificationName(NotificationCenter.mainUserInfoChanged)
}

/** Comes back once the new picture is the one of the account. The core does not tell when the server refuses it, so there is a limit to the wait. */
private suspend fun sendOwnPicture(context: Context, slot: Int, uri: Uri) {
    checkOwnAccount(slot)
    val location = withContext(Dispatchers.IO) { prepareAvatarPhotoSize(context, uri) }.location
    fun shown(): Long = UserConfig.getInstance(slot).currentUser?.photo?.photo_id ?: 0L
    val before = shown()
    val sent = CompletableDeferred<Boolean>()
    val observer = NotificationCenter.NotificationCenterDelegate { id, _, args ->
        if (id == NotificationCenter.mainUserInfoChanged) { if (shown() != before) sent.complete(true) }
        else if ((args.firstOrNull() as? String)?.endsWith("/${location.volume_id}_${location.local_id}.jpg") == true) sent.complete(false)
    }
    val center = NotificationCenter.getInstance(slot)
    val events = listOf(NotificationCenter.mainUserInfoChanged, NotificationCenter.fileUploadFailed)
    events.forEach { center.addObserver(observer, it) }
    try {
        MessagesController.getInstance(slot).uploadAndApplyUserAvatar(location)
        check(withTimeoutOrNull(60_000) { sent.await() } == true) { ExProfile.photoWasnTUpdatedPleaseTry }
    } finally {
        events.forEach { center.removeObserver(observer, it) }
    }
}

@Composable
internal fun EditProfilePage(userId: Long, pictureId: Long, saved: ProfileText, aboutLimit: Int, editor: ProfileEditor, onLeave: () -> Unit) {
    // Null is what was not touched. It shows what is saved, also if that comes in later.
    var first by rememberSaveable { mutableStateOf<String?>(null) }
    var last by rememberSaveable { mutableStateOf<String?>(null) }
    var about by rememberSaveable { mutableStateOf<String?>(null) }
    var username by rememberSaveable { mutableStateOf<String?>(null) }
    val typed = ProfileText(first ?: saved.first, last ?: saved.last, about, username ?: saved.username)
    val change = profileChange(saved, typed)
    val verdict = rememberUsernameVerdict(typed.username, saved.username, editor.checkUsername)
    val saving = rememberPageTask()
    val picture = rememberPageTask()
    AskBeforeLeaving(change.any, onLeave)
    if (change.any) FinishButton(saving.busy) {
        val nameFits = change.username == null || validateTelegramUsername(typed.username) == null && verdict?.usable != false
        IconButton(
            { saving.run(ExProfile.saveFailed) { editor.save(change); first = null; last = null; about = null; username = null; null } },
            enabled = typed.first.isNotBlank() && nameFits, colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.primary)
        ) { Icon(ExpressiveIcons.Check, contentDescription = Ex.save) }
    }
    PageTaskNote(saving)
    PageTaskNote(picture)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = PAGE_EDGE, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            OwnPicture(saved.first, userId, pictureId, picture.busy, editor.changePicture?.let { choose -> { picture.run(ExProfile.photoWasnTUpdated) { choose(); null } } })
            Column(Modifier.weight(1f), Arrangement.spacedBy(8.dp)) {
                FormField(ExProfile.firstName, typed.first, { first = it.take(64) }, enabled = !saving.busy)
                FormField(ExProfile.lastNameOptional, typed.last, { last = it.take(64) }, enabled = !saving.busy)
            }
        }
        val words = about ?: saved.about.orEmpty()
        FormField(if (words.isEmpty()) ExProfile.bio else ExProfile.bio2(words.length, aboutLimit), words, { about = it.take(aboutLimit) }, enabled = !saving.busy, lines = 3)
        FormField(
            ExProfile.username, typed.username, { username = it.trim().removePrefix("@").take(32) }, enabled = !saving.busy, prefix = "@",
            note = verdict?.text, wrong = verdict?.usable == false, keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)
        )
    }
}

/** A tap chooses another one. The ring stays until others see the new one. */
@Composable
private fun OwnPicture(name: String, userId: Long, pictureId: Long, sending: Boolean, onChange: (() -> Unit)?) = Box(
    Modifier.clip(CircleShape).clickable(enabled = onChange != null && !sending, role = Role.Button) { onChange?.invoke() }.semantics { contentDescription = ExProfile.changePhoto }
) {
    // It looks for the picture of somebody once only.
    key(pictureId) { ExpressiveAvatar(name, userId, size = 80.dp) }
    val over = Color.Black.copy(alpha = 0.45f)
    if (sending) Box(Modifier.matchParentSize().background(over), Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), Color.White, 3.dp) }
    else if (onChange != null) Box(Modifier.align(Alignment.BottomCenter).size(80.dp, 24.dp).background(over), Alignment.Center) {
        Icon(ExpressiveIcons.Image, contentDescription = null, modifier = Modifier.size(15.dp), tint = Color.White)
    }
}
