package com.obs.chat.relay.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.obs.chat.relay.ui.theme.AccentBlue
import com.obs.chat.relay.ui.theme.BgDark
import com.obs.chat.relay.ui.theme.TextMuted

fun maskSensitive(value: String, revealed: Boolean, maxDots: Int = 20): String {
    if (revealed) return value
    if (value.isBlank()) return "••••••••"
    return "•".repeat(value.length.coerceIn(8, maxDots))
}

fun privacyVisualTransformation(revealed: Boolean): VisualTransformation =
    if (revealed) VisualTransformation.None else PasswordVisualTransformation('•')

@Composable
fun PrivacyEyeIconButton(
    revealed: Boolean,
    onToggle: () -> Unit,
    tint: Color = TextMuted,
    modifier: Modifier = Modifier
) {
    IconButton(onClick = onToggle, modifier = modifier.size(36.dp)) {
        Icon(
            imageVector = if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
            contentDescription = if (revealed) "Hide" else "Show",
            tint = if (revealed) AccentBlue else tint,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
fun PrivacyShowHidePill(
    revealed: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = BgDark,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.clickable { onToggle() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                contentDescription = if (revealed) "Hide" else "Show",
                tint = if (revealed) AccentBlue else TextMuted,
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = if (revealed) "Hide" else "Show",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (revealed) AccentBlue else TextMuted
            )
        }
    }
}
