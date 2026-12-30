package app.ryadom.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.Permissions.Kind

/**
 * Одно разрешение на весь экран: значок, зачем оно нужно, одна кнопка.
 * `isRefused`: телефон больше не спрашивает, поэтому кнопка ведёт в настройки.
 */
@Composable
fun PermissionScreen(kind: Kind, isRefused: Boolean, onContinue: () -> Unit, onSettings: () -> Unit, onSkip: () -> Unit) = Backdrop {
    Column(Modifier.align(Alignment.TopCenter).widthIn(max = 480.dp).fillMaxSize().systemBarsPadding().padding(horizontal = 28.dp, vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.Center, Alignment.CenterHorizontally) {
            Box(Modifier.size(112.dp).background(Theme.colors.highlight, CircleShape), Alignment.Center) { Icon(kind.icon, null, Modifier.size(52.dp), tint = Theme.colors.link) }
            Spacer(Modifier.height(28.dp))
            Title(kind.title)
            Text(kind.reason, Modifier.padding(top = 10.dp), fontSize = 19.sp, lineHeight = 27.sp, textAlign = TextAlign.Center)
            if (isRefused) Text("Раньше это было запрещено. Включите в настройках.", Modifier.padding(top = 18.dp), fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, color = Theme.colors.warning)
        }
        val hint = when {
            isRefused -> kind.path
            kind == Kind.FullScreen -> "Откроются настройки. Включите переключатель и вернитесь назад."
            // Так называется эта кнопка в вопросах о микрофоне и камере начиная с Android 11.
            Build.VERSION.SDK_INT >= 30 && (kind == Kind.Microphone || kind == Kind.Camera) -> "Телефон сейчас спросит разрешение. Нажмите «При использовании приложения»."
            else -> "Телефон сейчас спросит разрешение. Нажмите «Разрешить»."
        }
        Text(hint, Modifier.padding(vertical = 16.dp), fontSize = 16.sp, lineHeight = 22.sp, textAlign = TextAlign.Center, color = Theme.colors.text.copy(alpha = .7f))
        if (isRefused) {
            BigButton("Открыть настройки", onClick = onSettings)
            Spacer(Modifier.height(10.dp))
            BigButton("Не сейчас", quiet = true, onClick = onSkip)
        } else BigButton("Продолжить", onClick = onContinue)
    }
}

private val Kind.icon get() = when (this) {
    Kind.Notifications -> Glyphs.Bell
    Kind.Microphone -> Glyphs.Mic
    Kind.Camera -> Glyphs.Camera
    Kind.FullScreen -> Glyphs.Phone
    Kind.Background -> Glyphs.Clock
}

/** Что нажать на открывшейся странице. */
private val Kind.path get() = when (this) {
    Kind.Microphone -> "Нажмите «Разрешения», затем «Микрофон», и разрешите доступ."
    Kind.Camera -> "Нажмите «Разрешения», затем «Камера», и разрешите доступ."
    else -> "Включите переключатель и вернитесь назад."
}
