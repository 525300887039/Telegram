package org.telegram.ui.expressive

import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.telegram.messenger.*
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import java.io.File

private val TELEGRAM_EDIT_USERNAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]{4,31}$")

internal fun validateTelegramUsername(raw: String): String? {
    val clean = raw.trim().removePrefix("@")
    if (clean.isEmpty()) return null
    if (clean.length !in 5..32) return "用户名长度需为 5 到 32 个字符（留空可清空）。"
    if (!TELEGRAM_EDIT_USERNAME_REGEX.matches(clean)) {
        return "用户名仅支持字母、数字和下划线，且必须以字母开头。"
    }
    return null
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

@Composable
internal fun ExpressiveEditProfileScreen(
    accountSlot: Int,
    onProfileUpdated: () -> Unit
) {
    val context = LocalContext.current
    val imagePicker = LocalImageUriPicker.current
    val scope = rememberCoroutineScope()

    var avatarRefreshToken by remember(accountSlot) { mutableIntStateOf(0) }
    val userConfig = remember(accountSlot) { UserConfig.getInstance(accountSlot) }
    val controller = remember(accountSlot) { MessagesController.getInstance(accountSlot) }

    val initialUser = remember(accountSlot, avatarRefreshToken) { userConfig.currentUser }
    val initialFull = remember(accountSlot, avatarRefreshToken) {
        initialUser?.let { controller.getUserFull(it.id) }
    }
    val bioLimit = if (userConfig.isPremium) 140 else 70

    var firstName by remember(accountSlot) { mutableStateOf(initialUser?.first_name.orEmpty()) }
    var lastName by remember(accountSlot) { mutableStateOf(initialUser?.last_name.orEmpty()) }
    var bio by remember(accountSlot) { mutableStateOf(initialFull?.about.orEmpty()) }
    // P0-11: only send "about" once the real bio is known or the user edited it; never wipe an unloaded bio.
    var bioLoaded by remember(accountSlot) { mutableStateOf(initialFull != null) }
    var bioModified by remember(accountSlot) { mutableStateOf(false) }
    var username by remember(accountSlot) { mutableStateOf(initialUser?.username.orEmpty()) }

    var avatarFile by remember(accountSlot, avatarRefreshToken) {
        mutableStateOf(initialUser?.let { localAvatarFile(accountSlot, it) })
    }
    var busyAvatar by remember { mutableStateOf(false) }
    var busyProfile by remember { mutableStateOf(false) }
    var busyUsername by remember { mutableStateOf(false) }
    var usernameCheckNote by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    DisposableEffect(accountSlot, initialUser?.id) {
        initialUser?.let { u ->
            if (initialFull == null) {
                controller.loadUserInfo(u, false, 0)
            }
        }
        val nc = NotificationCenter.getInstance(accountSlot)
        val obs = NotificationCenter.NotificationCenterDelegate { id, _, _ ->
            if (id == NotificationCenter.mainUserInfoChanged || id == NotificationCenter.userInfoDidLoad) {
                avatarRefreshToken++
                userConfig.currentUser?.let { u ->
                    avatarFile = localAvatarFile(accountSlot, u)
                    val full = controller.getUserFull(u.id)
                    if (full != null && !bioModified && !bioLoaded) {
                        bio = full.about.orEmpty()
                    }
                    if (full != null) bioLoaded = true
                }
            }
        }
        nc.addObserver(obs, NotificationCenter.mainUserInfoChanged)
        nc.addObserver(obs, NotificationCenter.userInfoDidLoad)
        onDispose {
            nc.removeObserver(obs, NotificationCenter.mainUserInfoChanged)
            nc.removeObserver(obs, NotificationCenter.userInfoDidLoad)
        }
    }

    val displayName = ContactsController.formatName(firstName, lastName).ifBlank {
        initialUser?.username?.takeIf { it.isNotBlank() }?.let { "@$it" } ?: "账号 ${accountSlot + 1}"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        feedback?.let { note ->
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(note, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSecondaryContainer)
            }
        }
        error?.let { err ->
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.errorContainer) {
                Text(err, Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }

        SettingsCard("个人头像") {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                ExpressiveAvatar(displayName, initialUser?.id ?: 0L, PeerKind.User, avatarFile, size = 64.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    FilledTonalButton(
                        enabled = !busyAvatar && imagePicker != null,
                        onClick = {
                            if (imagePicker == null || busyAvatar) return@FilledTonalButton
                            busyAvatar = true
                            error = null
                            feedback = null
                            scope.launch {
                                try {
                                    check(UserConfig.selectedAccount == accountSlot && UserConfig.getInstance(accountSlot).isClientActivated) {
                                        "当前账号已切换，请返回后重试。"
                                    }
                                    val uri = imagePicker.invoke()
                                    if (uri != null) {
                                        val photoSize = withContext(Dispatchers.IO) {
                                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                                            val sample = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / 1024)
                                            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                                            val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                                                ?: error("无法解码所选图片。")
                                            // P0-11: honour EXIF rotation / mirroring before scaling.
                                            val orientation = runCatching {
                                                context.contentResolver.openInputStream(uri)?.use { AndroidUtilities.getImageOrientation(it) }
                                            }.getOrNull()
                                            val decoded = applyExifOrientation(raw, orientation?.first ?: 0, orientation?.second ?: 0)
                                            try {
                                                ImageLoader.scaleAndSaveImage(decoded, 800f, 800f, 80, false, 320, 320)
                                                    ?: error("头像缩放保存失败。")
                                            } finally {
                                                if (decoded !== raw) raw.recycle()
                                                decoded.recycle()
                                            }
                                        }
                                        controller.uploadAndApplyUserAvatar(photoSize.location)
                                        feedback = "新头像已提交上传，正在同步至服务器…"
                                        onProfileUpdated()
                                    }
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (failure: Exception) {
                                    error = failure.message ?: "更换头像失败。"
                                } finally {
                                    busyAvatar = false
                                }
                            }
                        },
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(if (busyAvatar) "正在处理头像…" else "更换头像")
                    }
                }
            }
        }

        SettingsCard("姓名与个人简介") {
            OutlinedTextField(
                value = firstName,
                onValueChange = { firstName = it.take(64) },
                label = { Text("名字（必填）") },
                singleLine = true,
                enabled = !busyProfile,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = lastName,
                onValueChange = { lastName = it.take(64) },
                label = { Text("姓氏（可选）") },
                singleLine = true,
                enabled = !busyProfile,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = bio,
                onValueChange = { bio = it.take(bioLimit); bioModified = true },
                label = { Text("个人简介（${bio.length}/$bioLimit）") },
                maxLines = 3,
                enabled = !busyProfile,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                enabled = !busyProfile && firstName.isNotBlank(),
                onClick = {
                    val cleanFirst = firstName.trim()
                    if (cleanFirst.isEmpty()) {
                        error = "名字不能为空。"
                        return@Button
                    }
                    busyProfile = true
                    error = null
                    feedback = null
                    scope.launch {
                        runCatching {
                            check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                            val includeBio = shouldIncludeBioInProfileUpdate(bioLoaded, bioModified)
                            val req = TL_account.updateProfile().apply {
                                flags = 1 or 2 or (if (includeBio) 4 else 0)
                                first_name = cleanFirst
                                last_name = lastName.trim()
                                if (includeBio) about = bio.trim()
                            }
                            (sendExpressiveRpc(accountSlot, req) as TLRPC.User) to includeBio
                        }.onSuccess { (updatedUser, includedBio) ->
                            controller.putUser(updatedUser, false)
                            userConfig.setCurrentUser(updatedUser)
                            userConfig.saveConfig(true)
                            if (includedBio) {
                                controller.getUserFull(updatedUser.id)?.let { full ->
                                    full.about = bio.trim()
                                }
                            }
                            NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
                            NotificationCenter.getInstance(accountSlot).postNotificationName(NotificationCenter.mainUserInfoChanged)
                            feedback = "个人资料已更新。"
                            onProfileUpdated()
                        }.onFailure { err ->
                            error = formatExpressiveRpcError(err, "更新个人资料失败")
                        }
                        busyProfile = false
                    }
                },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
            ) {
                Text(if (busyProfile) "正在保存…" else "保存姓名与简介")
            }
        }

        SettingsCard("用户名（@username）") {
            val validationError = remember(username) { validateTelegramUsername(username) }
            OutlinedTextField(
                value = username,
                onValueChange = {
                    username = it.trim().removePrefix("@").take(32)
                    usernameCheckNote = null
                },
                label = { Text("用户名（留空保存将清空）") },
                prefix = { Text("@") },
                singleLine = true,
                enabled = !busyUsername,
                isError = validationError != null,
                supportingText = validationError?.let { msg -> { Text(msg) } },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            )
            usernameCheckNote?.let { note ->
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    enabled = !busyUsername && validationError == null && username.isNotBlank(),
                    onClick = {
                        busyUsername = true
                        error = null
                        usernameCheckNote = null
                        val clean = username.trim().removePrefix("@")
                        scope.launch {
                            runCatching {
                                check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                                sendExpressiveRpc(accountSlot, TL_account.checkUsername().apply { this.username = clean })
                            }.onSuccess { res ->
                                val ok = res is TLRPC.TL_boolTrue
                                usernameCheckNote = if (ok) "@$clean 可以使用。" else "@$clean 已被占用或不可用。"
                            }.onFailure { err ->
                                error = formatExpressiveRpcError(err, "检查用户名失败")
                            }
                            busyUsername = false
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                ) { Text("检查可用性") }

                Button(
                    enabled = !busyUsername && validationError == null,
                    onClick = {
                        busyUsername = true
                        error = null
                        feedback = null
                        val clean = username.trim().removePrefix("@")
                        scope.launch {
                            runCatching {
                                check(UserConfig.selectedAccount == accountSlot) { "当前账号已切换，请重试。" }
                                sendExpressiveRpc(accountSlot, TL_account.updateUsername().apply { this.username = clean }) as TLRPC.User
                            }.onSuccess { updatedUser ->
                                controller.putUser(updatedUser, false)
                                userConfig.setCurrentUser(updatedUser)
                                userConfig.saveConfig(true)
                                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.mainUserInfoChanged)
                                NotificationCenter.getInstance(accountSlot).postNotificationName(NotificationCenter.mainUserInfoChanged)
                                username = updatedUser.username.orEmpty()
                                usernameCheckNote = null
                                feedback = if (clean.isEmpty()) "已清空用户名。" else "用户名已更新为 @$clean。"
                                onProfileUpdated()
                            }.onFailure { err ->
                                error = formatExpressiveRpcError(err, "更新用户名失败")
                            }
                            busyUsername = false
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                ) { Text(if (busyUsername) "提交中…" else "保存用户名") }
            }
        }
    }
}
