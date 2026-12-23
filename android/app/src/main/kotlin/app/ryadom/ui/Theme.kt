package app.ryadom.ui

import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy

// Внешний вид «Рядом», общий с iPhone: тёплый рассвет над тёмной хвоей. Стекло только у плавающих
// элементов управления; под текстом всегда плотная подложка, чтобы его было легко читать.

@Immutable
class Palette(
    val accent: Color, val onAccent: Color, val bubbleOwn: Color, val bubbleOther: Color, val surface: Color, val callEnd: Color, val warning: Color,
    val ground: Color, val dawn: Color, val moss: Color, val text: Color, val secondary: Color,
)

private val Light = Palette(Color(0xFF0B6E5D), Color.White, Color(0xFF0B6E5D), Color.White, Color.White, Color(0xFFD63A2F), Color(0xFFB45309),
    Color(0xFFF3F5EF), Color(0xFFFFD9B8), Color(0xFFBFE3D6), Color(0xFF14211E), Color(0xFF55645F))
private val Dark = Palette(Color(0xFF57D3B4), Color(0xFF04231C), Color(0xFF12594C), Color(0xFF24302E), Color(0xFF1A2523), Color(0xFFE5493D), Color(0xFFF5B25C),
    Color(0xFF0B1412), Color(0xFF5A3420), Color(0xFF0F4A3E), Color(0xFFEAF2EF), Color(0xFFA5B5B0))

private val LocalPalette = staticCompositionLocalOf { Light }
/** Содержимое под стеклом. `null`: стекло рисуется плотным. */
val LocalGlass = staticCompositionLocalOf<Backdrop?> { null }
/** Человек отключил анимации в настройках телефона. */
val LocalStill = staticCompositionLocalOf { false }

object Theme { val colors: Palette @Composable @ReadOnlyComposable get() = LocalPalette.current }

@Composable
fun RyadomTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val p = if (dark) Dark else Light
    val context = LocalContext.current
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = p.accent, onPrimary = p.onAccent, background = p.ground, onBackground = p.text, surface = p.surface, onSurface = p.text,
        onSurfaceVariant = p.secondary, error = p.callEnd, surfaceContainerHigh = p.surface, surfaceContainer = p.surface,
    )
    CompositionLocalProvider(LocalPalette provides p, LocalStill provides still) {
        MaterialTheme(colorScheme = scheme) {
            CompositionLocalProvider(LocalContentColor provides p.text, LocalTextStyle provides TextStyle(fontSize = 18.sp, lineHeight = 25.sp), content = content)
        }
    }
}

@Composable
fun Backdrop(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit = {}) {
    val p = Theme.colors
    Box(modifier.fillMaxSize().drawBehind {
        drawRect(p.ground)
        drawRect(Brush.radialGradient(listOf(p.dawn.copy(alpha = .8f), p.dawn.copy(alpha = 0f)), Offset(size.width * .95f, size.height * .02f), size.width * .95f))
        drawRect(Brush.radialGradient(listOf(p.moss.copy(alpha = .8f), p.moss.copy(alpha = 0f)), Offset(size.width * .05f, size.height * .95f), size.width))
    }, content = content)
}

/** Преломление на Android 13 и новее, размытие на 12, плотная подложка на более старых. */
@Composable
fun Modifier.glass(shape: CornerBasedShape = CircleShape, tint: Color? = null): Modifier {
    val p = Theme.colors
    val source = LocalGlass.current
    if (source == null || android.os.Build.VERSION.SDK_INT < 31) return background(tint ?: p.surface.copy(alpha = .97f), shape).clip(shape)
    return drawBackdrop(source, { shape }, effects = {
        vibrancy()
        blur(10.dp.toPx())
        lens(12.dp.toPx(), 24.dp.toPx())
    }, onDrawSurface = { drawRect(tint?.copy(alpha = .9f) ?: p.surface.copy(alpha = .62f)) }).clip(shape)
}

val CardShape = RoundedCornerShape(26.dp)
@Composable fun Modifier.card(): Modifier = background(Theme.colors.surface.copy(alpha = .9f), CardShape).clip(CardShape)

@Composable
private fun Modifier.press(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(pressed) { if (pressed) haptic.performHapticFeedback(HapticFeedbackType.ContextClick) }
    val scale by animateFloatAsState(if (pressed && !LocalStill.current) .97f else 1f, label = "нажатие")
    return scale(scale)
}

@Composable
fun BigButton(title: String, modifier: Modifier = Modifier, icon: ImageVector? = null, quiet: Boolean = false, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val p = Theme.colors
    val source = remember { MutableInteractionSource() }
    val color = if (danger) p.callEnd else if (quiet) p.surface else p.accent
    val text = if (danger) Color.White else if (quiet) p.text else p.onAccent
    Row(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else .5f).press(source).clip(CircleShape).background(color)
            .clickable(source, LocalIndication.current, enabled, role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        Arrangement.Center, Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, Modifier.size(22.dp), tint = text); Spacer(Modifier.width(8.dp)) }
        Text(title, color = text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
}

@Composable
fun RoundButton(icon: ImageVector, title: String, modifier: Modifier = Modifier, size: Dp = 72.dp, tint: Color? = null, foreground: Color = Theme.colors.text, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier.size(size).alpha(if (enabled) 1f else .5f).press(source).glass(CircleShape, tint)
            .clickable(source, LocalIndication.current, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = title },
        Alignment.Center,
    ) { Icon(icon, null, Modifier.size(size * .42f), tint = foreground) }
}

private val LocalIndication = androidx.compose.foundation.LocalIndication

@Composable
fun Wordmark(size: Int, modifier: Modifier = Modifier) {
    val accent = Theme.colors.accent
    // Две буквы «я» и «о» светлее: два окна, где горит свет.
    Text(buildAnnotatedString {
        "Рядом".forEach { if (it == 'я' || it == 'о') withStyle(SpanStyle(accent)) { append(it) } else append(it) }
    }, modifier, fontSize = size.sp, fontWeight = FontWeight.Bold)
}

private val Avatars = listOf(0xFF0B6E5D to 0xFF4FB79A, 0xFFB4532A to 0xFFE9965F, 0xFF3D5A98 to 0xFF7FA0DB, 0xFF7A4B86 to 0xFFBA87C6, 0xFF8A6A1E to 0xFFCFA74A, 0xFFA63D55 to 0xFFDD7C90)

@Composable
fun Avatar(name: String, id: String, size: Dp = 56.dp, modifier: Modifier = Modifier) {
    // Тот же расчёт, что на iPhone: у человека везде один цвет.
    val hash = id.toByteArray().fold(7u) { n, b -> n * 31u + b.toUByte() }
    val (deep, light) = Avatars[(hash % Avatars.size.toUInt()).toInt()]
    val initials = name.split(" ").filter { it.isNotEmpty() }.take(2).joinToString("") { it.take(1) }.uppercase()
    Box(modifier.size(size).clip(CircleShape).background(Brush.linearGradient(listOf(Color(light), Color(deep)))).clearAndSetSemantics {}, Alignment.Center) {
        Text(initials, color = Color.White, fontSize = (size.value * .38f / LocalDensityScale()).sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Буквы в портрете не растут вместе с крупным шрифтом системы, иначе они не поместятся в круг. */
@Composable private fun LocalDensityScale() = androidx.compose.ui.platform.LocalDensity.current.fontScale

@Composable fun Title(text: String, modifier: Modifier = Modifier) = Text(text, modifier.semantics { heading() }, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold)
@Composable fun Secondary(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = Theme.colors.secondary, fontSize = 16.sp, lineHeight = 22.sp)
@Composable fun Problem(text: String) = Text(text, color = Theme.colors.callEnd, fontSize = 17.sp)

@Composable
fun BigField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, keyboard: androidx.compose.foundation.text.KeyboardOptions = androidx.compose.foundation.text.KeyboardOptions.Default,
             style: TextStyle = LocalTextStyle.current, singleLine: Boolean = false) {
    TextField(value, onChange, modifier.fillMaxWidth(), placeholder = { Text(hint, Modifier.fillMaxWidth(), style = style, color = Theme.colors.secondary) }, textStyle = style, singleLine = singleLine,
        keyboardOptions = keyboard, shape = CardShape,
        colors = TextFieldDefaults.colors(focusedContainerColor = Theme.colors.surface, unfocusedContainerColor = Theme.colors.surface,
            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
}

@Composable
fun Confirm(title: String, text: String?, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss, title = { Text(title) }, text = text?.let { { Text(it) } },
    confirmButton = { TextButton({ onDismiss(); onConfirm() }) { Text(action, color = Theme.colors.callEnd, fontSize = 17.sp) } },
    dismissButton = { TextButton(onDismiss) { Text("Отмена", fontSize = 17.sp) } },
)
