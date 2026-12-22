package com.andy.helm.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.andy.helm.Prefs

val Accent = Color(0xFF8B7CFF)
val Bg = Color(0xFF0E0F13)
val Card = Color(0xFF181920)
val CardHi = Color(0xFF22232C)
val Muted = Color(0xFF9A9BA8)
val Good = Color(0xFF4ADE80)
val Warn = Color(0xFFFBBF24)
val Bad = Color(0xFFF87171)

private val scheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    secondary = Accent,
    background = Bg,
    surface = Bg,
    surfaceVariant = Card,
    surfaceContainer = Card,
    surfaceContainerHigh = CardHi,
    surfaceContainerHighest = CardHi,
    surfaceContainerLow = Card,
    onSurface = Color(0xFFECECF1),
    onSurfaceVariant = Muted,
    outline = Color(0xFF3A3B46),
    secondaryContainer = Color(0xFF2E2A55),
    onSecondaryContainer = Color.White,
)

@Composable
fun HelmTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Room for side-by-side layouts: an unfolded foldable or a tablet. Phones and cover screens are not. */
@Composable
fun isRoomy(): Boolean = LocalConfiguration.current.let { it.screenWidthDp >= 600 && it.screenHeightDp >= 480 }

/** A phone (or cover screen) turned sideways: wide, but too short to stack anything. */
@Composable
fun isPhoneLandscape(): Boolean =
    LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp && it.screenHeightDp < 480 }

fun HapticFeedback.tick() {
    if (Prefs.haptics) performHapticFeedback(HapticFeedbackType.TextHandleMove)
}

fun HapticFeedback.thunk() {
    if (Prefs.haptics) performHapticFeedback(HapticFeedbackType.LongPress)
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp, modifier = modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp)
    )
}

@Composable
fun StatCard(icon: ImageVector, label: String, value: String, sub: String = "", modifier: Modifier = Modifier) {
    Surface(color = Card, shape = RoundedCornerShape(16.dp), modifier = modifier) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(icon, null, tint = Accent, modifier = Modifier.size(16.dp))
                Text(label, color = Muted, fontSize = 12.sp)
            }
            Text(value, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
            if (sub.isNotEmpty()) Text(sub, color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
fun Dot(color: Color) {
    Box(Modifier.size(8.dp).background(color, RoundedCornerShape(50)))
}

@Composable
fun FullWidth(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth()) { content() }
}
