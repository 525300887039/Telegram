package org.telegram.ui.expressive

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal class ExpressiveHostCallbacks(
    val onFinishHost: () -> Unit = {},
    val onSwitchAccount: (Int) -> Unit = {},
    val onStartCall: (ChatSelection, Boolean) -> Unit = { _, _ -> },
    val onAnswerIncomingCall: (ExpressiveIncomingAction.VoipCall) -> Unit = {},
    val onOpenUrl: (String) -> Unit = {},
    val onDarkThemeChanged: (Boolean) -> Unit = {},
    val onMarkHealthy: () -> Unit = {}
)

@Composable
internal fun DemoBubble(text: String, mine: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 22.dp,
                topEnd = 22.dp,
                bottomEnd = if (mine) 6.dp else 22.dp,
                bottomStart = if (mine) 22.dp else 6.dp
            ),
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
            contentColor = if (mine) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.widthIn(max = 320.dp)
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(text, style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (mine) "09:41 · 已发送" else "09:38",
                    Modifier.align(Alignment.End).padding(top = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (mine) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f)
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
