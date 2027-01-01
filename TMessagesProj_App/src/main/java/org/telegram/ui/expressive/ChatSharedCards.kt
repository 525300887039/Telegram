package org.telegram.ui.expressive

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.telegram.tgnet.TLRPC
import java.util.Locale

// What a message can share besides files: a place, which a map shows, and a person, whom one can look up, call or keep.

internal class SharedPlace(latitude: Double, longitude: Double, name: String) {
    private val point = String.format(Locale.ROOT, "%.6f,%.6f", latitude, longitude)

    /** For an app with maps. */
    val mapUri: String = "geo:${point}?q=${point}" + if (name.isBlank()) "" else "(${Uri.encode(name)})"

    /** For a browser, if there is no such app. */
    val webUri: String = point.split(',').let { (lat, lon) -> "https://www.openstreetmap.org/?mlat=${lat}&mlon=${lon}#map=16/${lat}/${lon}" }
}

internal class SharedContact(val name: String, val phone: String, val userId: Long)

internal fun sharedPlace(media: TLRPC.MessageMedia?): SharedPlace? =
    media?.geo?.takeIf { it !is TLRPC.TL_geoPointEmpty }?.let { SharedPlace(it.lat, it._long, media.title.orEmpty()) }

internal fun sharedContact(media: TLRPC.MessageMedia?): SharedContact? = (media as? TLRPC.TL_messageMediaContact)?.let {
    SharedContact(
        listOfNotNull(it.first_name, it.last_name).filter(String::isNotBlank).joinToString(" "),
        contactPhone(it.phone_number.orEmpty(), ofAccount = it.user_id != 0L),
        it.user_id
    )
}

/** The number of a Telegram account comes without the plus that a phone needs to call it. One from an address book is as it was there. */
internal fun contactPhone(number: String, ofAccount: Boolean): String =
    number.trim().let { if (ofAccount && it.firstOrNull() in '1'..'9') "+${it}" else it }

/** Opens the place or the person in [message]. False if it has neither. */
internal fun ChatScreenState.openShared(context: Context, message: CachedMessage): Boolean {
    val media = message.source?.media
    when (message.media?.kind) {
        MediaKind.Location -> {
            val place = sharedPlace(media)
            if (place == null || listOf(place.mapUri, place.webUri).none { context.open(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }) {
                feedback = if (place == null) ExMedia.thisMessageHasNoLocation else ExMedia.noMapsAppAvailable
            }
        }
        MediaKind.Contact -> contactCard = sharedContact(media)
        else -> return false
    }
    return true
}

private fun Context.open(intent: Intent): Boolean = runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

@Composable
internal fun SharedContactDialog(contact: SharedContact, onOpenProfile: ((Long) -> Unit)?, onFeedback: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        title = { Text(contact.name.ifBlank { Ex.tabContacts }) },
        text = {
            Column {
                if (contact.phone.isNotBlank()) Text(contact.phone, Modifier.padding(bottom = 8.dp), style = MaterialTheme.typography.bodyLarge)
                if (contact.userId != 0L && onOpenProfile != null) ContactAction(ExpressiveIcons.Contacts, ExMedia.viewProfile) {
                    onDismiss()
                    onOpenProfile(contact.userId)
                }
                if (contact.phone.isNotBlank()) {
                    ContactAction(ExpressiveIcons.Phone, ExMedia.call) {
                        onDismiss()
                        val number = contact.phone.filter { it.isDigit() || it == '+' }
                        if (!context.open(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${number}")))) onFeedback(ExMedia.noDialerAppAvailable)
                    }
                    ContactAction(ExpressiveIcons.Add, ExMedia.saveToPhoneContacts) {
                        onDismiss()
                        val entry = Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
                            .putExtra(ContactsContract.Intents.Insert.NAME, contact.name)
                            .putExtra(ContactsContract.Intents.Insert.PHONE, contact.phone)
                        if (!context.open(entry)) onFeedback(ExMedia.noAppAvailableToSaveContacts)
                    }
                    ContactAction(ExpressiveIcons.Copy, ExMedia.copyNumber) {
                        onDismiss()
                        copyTextToClipboard(context, contact.phone)
                        copiedNote(ExMedia.numberCopied)?.let(onFeedback)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(Ex.close) } }
    )
}

@Composable
private fun ContactAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}
