package app.ryadom.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import kotlin.math.abs
import android.graphics.Bitmap
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import app.ryadom.AppModel
import app.ryadom.Look
import app.ryadom.Photos
import app.ryadom.R

// Внешний вид «Рядом», общий с iPhone: светлые плоские экраны, синий только у действий.
// Стекло у плавающих элементов управления; под текстом сообщений всегда плотная подложка.

/** Значки, кольца, переключатели. */
val Accent = Color(0xFF3390EC)
/** Кнопки с белым текстом и счётчики. */
val Deep = Color(0xFF2481CC)
val Danger = Color(0xFFE5484D)
val Online = Color(0xFF34C759)
val Night = Color(0xFF17212B)

@Immutable
class Palette(
    val isDark: Boolean, val link: Color, val canvas: Color, val wall: Color, val field: Color, val panel: Color, val text: Color, val secondary: Color,
    val bubbleOwn: Color, val bubbleOwnDim: Color, val tick: Color, val highlight: Color, val line: Color, val warning: Color,
)

private val Light = Palette(false, Color(0xFF2481CC), Color.White, Color(0xFFF1F3F5), Color(0xFFF1F3F5), Color.White, Color(0xFF111827), Color(0xFF8A99A8),
    Color(0xFFDCEDFD), Color(0xFF5D7F9E), Color(0xFF2481CC), Accent.copy(alpha = .12f), Color(0x14111827), Color(0xFFB45309))
private val Dark = Palette(true, Color(0xFF6CB4F5), Night, Color(0xFF101922), Color(0xFF242F3D), Color(0xFF242F3D), Color(0xFFF4F7FA), Color(0xFF8A99A8),
    Color(0xFF2B5F93), Color(0xFFC3DDF5), Color(0xFFA9D5FF), Accent.copy(alpha = .22f), Color(0x14FFFFFF), Color(0xFFF5B25C))

private val LocalPalette = staticCompositionLocalOf { Light }
private val LocalPhotos = staticCompositionLocalOf<Photos?> { null }
/** Человек отключил анимации в настройках телефона. */
val LocalStill = staticCompositionLocalOf { false }

object Theme { val colors: Palette @Composable @ReadOnlyComposable get() = LocalPalette.current }

@OptIn(ExperimentalTextApi::class)
private val Inter = FontFamily(listOf(400, 500, 600, 700).map { Font(R.font.inter, FontWeight(it), FontStyle.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(it))) })

/** `isNight`: экран звонка тёмный при любой теме. */
@Composable
fun RyadomTheme(model: AppModel, isNight: Boolean = false, content: @Composable () -> Unit) {
    val dark = isNight || when (model.look.theme) { Look.Theme.Light -> false; Look.Theme.Dark -> true; Look.Theme.System -> isSystemInDarkTheme() }
    val p = if (dark) Dark else Light
    val context = LocalContext.current
    val activity = LocalActivity.current
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    LaunchedEffect(dark) {
        (activity as? ComponentActivity)?.window?.let { window ->
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(p.canvas.toArgb()))
            WindowCompat.getInsetsController(window, window.decorView).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark }
        }
    }
    val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        primary = Deep, onPrimary = Color.White, background = p.canvas, onBackground = p.text, surface = p.canvas, onSurface = p.text, onSurfaceVariant = p.secondary, error = Danger,
        surfaceContainerHigh = p.panel, surfaceContainer = p.panel, surfaceContainerHighest = p.field, secondaryContainer = p.highlight, onSecondaryContainer = p.link, outline = p.secondary, outlineVariant = p.line,
    )
    val base = TextStyle(fontFamily = Inter, fontSize = 16.sp, lineHeight = 22.sp)
    val type = Typography().run { copy(headlineSmall = headlineSmall.copy(fontFamily = Inter, fontSize = 20.sp, fontWeight = FontWeight.SemiBold), bodyMedium = base, bodyLarge = base, labelLarge = base.copy(fontWeight = FontWeight.Medium)) }
    val level = rememberGlassLevel().takeUnless { model.look.isPlain } ?: GlassLevel.Solid
    CompositionLocalProvider(LocalPalette provides p, LocalStill provides still, LocalGlassLevel provides level, LocalContrast provides rememberContrast(), LocalGlow provides rememberGlow(level == GlassLevel.Liquid && !still), LocalPhotos provides model.photos.takeUnless { model.look.isPlain }) {
        MaterialTheme(scheme, typography = type) { CompositionLocalProvider(LocalContentColor provides p.text, LocalTextStyle provides base, content = content) }
    }
}

@Composable
fun Backdrop(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit = {}) = Box(modifier.fillMaxSize().background(Theme.colors.canvas), content = content)

private const val WALL = "M18 22h28v32H18zM32 22v32M18 38h28M92 34v14a8 8 0 0 0 8 8h8a8 8 0 0 0 8-8V34zM116 38h4a5 5 0 0 1 0 10h-4M100 28c-3-4 3-5 0-9M108 28c-3-4 3-5 0-9M176 20v32M162 28l28 16M162 44l28-16M172 24l4 4 4-4M172 48l4-4 4 4M52 92c0-14 12-20 26-20 0 14-8 24-22 24M52 104c2-12 8-18 16-22M140 86a9 9 0 1 0 .1 0M147 101l16 16M157 111l5-5M196 84c-10-7-12-11-12-15a6 6 0 0 1 12-1 6 6 0 0 1 12 1c0 4-2 8-12 15zM16 140l16-14 16 14v20H16zM28 160v-10h8v10M88 134h34v22h-20l-8 7v-7h-6zM96 142h18M96 148h11M180 134a12 12 0 1 0 .1 0M180 140v7l5 3M44 192h26M57 179v26M48 183l18 18M66 183l-18 18M112 186c6-8 14-8 20 0s14 8 20 0M112 196c6-8 14-8 20 0s14 8 20 0M186 184h22v22h-22zM186 192h22M197 184v22"

/** Фон переписки с едва заметным рисунком: окна, чашки, снежинки, листья, ключи. */
@Composable
fun Modifier.chatWall(hasPattern: Boolean): Modifier {
    val p = Theme.colors
    if (!hasPattern) return background(p.wall)
    return drawWithCache {
        val side = 220.dp.roundToPx()
        val tile = ImageBitmap(side, side)
        Canvas(tile).apply {
            scale(side / 220f, side / 220f)
            drawPath(PathParser().parsePathString(WALL).toPath(), Paint().apply {
                color = if (p.isDark) Color.White else Color.Black
                style = PaintingStyle.Stroke
                strokeWidth = 1.5f
                strokeCap = StrokeCap.Round
                strokeJoin = StrokeJoin.Round
            })
        }
        val brush = ShaderBrush(ImageShader(tile, TileMode.Repeated, TileMode.Repeated))
        onDrawBehind { drawRect(p.wall); drawRect(brush, alpha = .05f) }
    }
}

/** Высота поиска и поля сообщения в одну строку. */
val FIELD = 44.dp
val CardShape = RoundedCornerShape(16.dp)
val PanelShape = RoundedCornerShape(20.dp)
/** Спокойная подложка для полей ввода и вставок. */
@Composable fun Modifier.card(): Modifier = background(Theme.colors.field, CardShape).clip(CardShape)
/** Содержимое экрана не растягивается на планшете. */
fun Modifier.column(): Modifier = widthIn(max = 640.dp).fillMaxWidth()

@Composable
private fun Modifier.press(source: MutableInteractionSource, depth: Float = .97f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(pressed) { if (pressed) haptic.performHapticFeedback(HapticFeedbackType.ContextClick) }
    val scale by animateFloatAsState(if (pressed && !LocalStill.current) depth else 1f, label = "нажатие")
    return scale(scale)
}

@Composable
fun BigButton(title: String, modifier: Modifier = Modifier, icon: ImageVector? = null, quiet: Boolean = false, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val p = Theme.colors
    val source = remember { MutableInteractionSource() }
    val color = if (danger) Danger else if (quiet) p.highlight else Deep
    val text = if (quiet && !danger) p.link else Color.White
    Row(
        modifier.fillMaxWidth().alpha(if (enabled) 1f else .45f).press(source).clip(CardShape).background(color)
            .clickable(source, LocalRipple.current, enabled, role = Role.Button, onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        Arrangement.Center, Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, Modifier.size(22.dp), tint = text); Spacer(Modifier.width(8.dp)) }
        Text(title, color = text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }
}

private val LocalRipple = androidx.compose.foundation.LocalIndication

/** Кнопка из одного значка. Без `fill` она прозрачная. */
@Composable
fun IconAction(icon: ImageVector, title: String, modifier: Modifier = Modifier, size: Dp = 48.dp, glyph: Dp = 24.dp, shape: CornerBasedShape = CardShape, fill: Color = Color.Transparent, tint: Color = Theme.colors.link,
               /** Насколько круг `fill` меньше места для касания. */ inset: Dp = 0.dp, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(
        modifier.size(size).alpha(if (enabled) 1f else .45f).press(source, .93f).clip(shape).then(if (inset > 0.dp) Modifier.drawBehind { drawCircle(fill, this.size.minDimension / 2 - inset.toPx()) } else Modifier.background(fill))
            .clickable(source, LocalRipple.current, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = title },
        Alignment.Center,
    ) { Icon(icon, null, Modifier.size(glyph), tint = tint) }
}

/** Строка с контурным значком: настройки и профиль. */
@Composable
fun InfoRow(icon: ImageVector, title: String, detail: String? = null, value: String? = null, tint: Color = Theme.colors.link, trailing: @Composable (() -> Unit)? = null, onClick: (() -> Unit)? = null) =
    Row(
        Modifier.fillMaxWidth().clip(CardShape).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier.semantics(mergeDescendants = true) {})
            .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = tint)
        Column(Modifier.weight(1f)) {
            Text(title, color = if (tint == Danger) Danger else Theme.colors.text)
            if (detail != null) Small(detail)
        }
        if (value != null) Secondary(value)
        trailing?.invoke()
    }

@Composable
fun Wordmark(size: Int, modifier: Modifier = Modifier) = Text("Рядом", modifier, color = Theme.colors.link, fontSize = size.sp, lineHeight = (size * 1.2).sp, letterSpacing = (-.025).em, fontWeight = FontWeight.Bold)

private val Avatars = listOf(0xFF3F8FD6, 0xFF7B6BD0, 0xFF2F9C95, 0xFFDB7F45, 0xFFD0618A, 0xFF4E9F63).map(::Color)
/** Тот же расчёт, что на iPhone: у человека везде один цвет. */
fun personColor(id: String): Color = Avatars[(id.toByteArray().fold(7u) { n, b -> n * 31u + b.toUByte() } % Avatars.size.toUInt()).toInt()]
fun initials(name: String): String = name.split(" ").filter { it.isNotEmpty() }.take(2).joinToString("") { it.take(Character.charCount(it.codePointAt(0))) }.uppercase()
fun personBrush(id: String): Brush = personColor(id).let { Brush.verticalGradient(listOf(lerp(it, Color.White, .18f), it)) }

/** Фото человека или `null`, пока его нет. */
@Composable
fun photoOf(id: String, large: Boolean = false): Bitmap? {
    val photos = LocalPhotos.current ?: return null
    val version = photos.version(id)
    val photo by produceState(photos.ready(id, large), id, version, large) { value = photos.load(id, large) }
    LaunchedEffect(id, large) { photos.refresh(id, isOpen = large) }
    return photo
}

@Composable
fun Avatar(name: String, id: String, size: Dp = 54.dp, modifier: Modifier = Modifier) {
    val photo = photoOf(id)
    Box(modifier.size(size).clip(CircleShape).background(remember(id) { personBrush(id) }).clearAndSetSemantics {}, Alignment.Center) {
        // Буквы не растут вместе с крупным шрифтом системы, иначе они не поместятся в круг.
        if (photo != null) Image(photo.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium)
        else Text(initials(name), color = Color.White, fontSize = (size.value * .36f / LocalDensity.current.fontScale).sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Человек с зелёным кружком, пока он онлайн. */
@Composable
fun LiveAvatar(model: AppModel, name: String, user: String, size: Dp, ring: Color = Theme.colors.canvas) = Box {
    Avatar(name, user, size)
    if (model.isOnline(user)) Box(Modifier.align(Alignment.BottomEnd).size(size * .3f).background(ring, CircleShape).padding(2.dp).background(Online, CircleShape).semantics { contentDescription = "Онлайн" })
}

@Composable fun Title(text: String, modifier: Modifier = Modifier) = Text(text, modifier.semantics { heading() }, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-.01).em, fontWeight = FontWeight.Bold)
@Composable fun Name(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified) =
    Text(text, modifier, color = color, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
@Composable fun Secondary(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = Theme.colors.secondary, fontSize = 15.sp, lineHeight = 21.sp)
@Composable fun Small(text: String, modifier: Modifier = Modifier) = Text(text, modifier, color = Theme.colors.secondary, fontSize = 13.sp, lineHeight = 18.sp)
@Composable fun Problem(text: String) = Text(text, color = Danger)
@Composable fun SectionTitle(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.fillMaxWidth().padding(start = 12.dp, top = 16.dp, bottom = 4.dp).semantics { heading() }, color = Theme.colors.secondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)

@Composable
fun BigField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier, keyboard: KeyboardOptions = KeyboardOptions.Default, style: TextStyle = LocalTextStyle.current, singleLine: Boolean = false, prefix: String? = null) =
    TextField(value, onChange, modifier.fillMaxWidth(), prefix = prefix?.let { { Text(it, style = style) } }, placeholder = { Text(hint, Modifier.fillMaxWidth(), style = style, color = Theme.colors.secondary) }, textStyle = style, singleLine = singleLine, keyboardOptions = keyboard,
        shape = CardShape, colors = fieldColors())

@Composable
private fun fieldColors() = TextFieldDefaults.colors(focusedContainerColor = Theme.colors.field, unfocusedContainerColor = Theme.colors.field, cursorColor = Accent,
    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent)

/** Поиск. Такая же капсула, как поле сообщения. */
@Composable
fun SearchField(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier, hint: String = "Найти") {
    val ink = LocalTextStyle.current.copy(color = Theme.colors.text, fontSize = 16.sp, lineHeight = 20.sp)
    BasicTextField(value, onChange, modifier.fillMaxWidth(), textStyle = ink, singleLine = true, cursorBrush = SolidColor(Accent), decorationBox = { inner ->
        Row(Modifier.fillMaxWidth().background(Theme.colors.field, CircleShape).heightIn(min = FIELD).padding(start = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Icon(Glyphs.Search, null, Modifier.size(20.dp), tint = Theme.colors.secondary)
                Box(Modifier.weight(1f).padding(vertical = 8.dp)) { if (value.isEmpty()) Text(hint, style = ink, color = Theme.colors.secondary); inner() }
                if (value.isNotEmpty()) Box(Modifier.size(FIELD).clip(CircleShape).clickable(role = Role.Button) { onChange("") }.semantics { contentDescription = "Очистить" }, Alignment.Center) { Icon(Glyphs.Close, null, Modifier.size(16.dp), tint = Theme.colors.secondary) }
        }
    })
}

/** Убирает клавиатуру, когда палец ведут вниз, а если `anyWay`, то и вверх. Списку и полю движение тоже достаётся. */
@Composable
fun Modifier.dropsKeyboard(anyWay: Boolean): Modifier {
    val keyboard = LocalSoftwareKeyboardController.current
    val both by rememberUpdatedState(anyWay)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, PointerEventPass.Initial)
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                val moved = change.position - down.position
                if (moved.getDistance() <= viewConfiguration.touchSlop) { if (change.uptimeMillis - down.uptimeMillis > viewConfiguration.longPressTimeoutMillis) break else continue } // держит: выделяет текст или пишет голосовое
                if (abs(moved.y) > abs(moved.x) && (moved.y > 0 || both)) keyboard?.hide()
                break
            }
        }
    }
}

/** Пустой список: крупный значок, одна мысль и, если есть, одно действие. */
@Composable
fun Empty(icon: ImageVector, title: String, text: String?, action: String? = null, onClick: () -> Unit = {}) =
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 56.dp), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(52.dp), tint = Theme.colors.secondary)
        Text(title, fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        if (text != null) Text(text, color = Theme.colors.secondary, textAlign = TextAlign.Center)
        if (action != null) BigButton(action, Modifier.padding(top = 10.dp).widthIn(max = 280.dp), onClick = onClick)
    }

@Composable
fun Confirm(title: String, text: String?, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss, title = { Text(title) }, text = text?.let { { Text(it) } }, shape = PanelShape,
    confirmButton = { TextButton({ onDismiss(); onConfirm() }) { Text(action, color = Danger) } },
    dismissButton = { TextButton(onDismiss) { Text("Отмена", color = Theme.colors.link) } },
)

@Composable
fun Notice(text: String, onDismiss: () -> Unit) =
    AlertDialog(onDismiss, { TextButton(onDismiss) { Text("Понятно", color = Theme.colors.link) } }, text = { Text(text) }, shape = PanelShape)
