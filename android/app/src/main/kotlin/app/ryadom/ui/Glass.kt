package app.ryadom.ui

import android.app.ActivityManager
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Содержимое под стеклом. `null`: стекло рисуется плотным. */
val LocalGlass = staticCompositionLocalOf<Backdrop?> { null }

/** Как показывать стекло. Преломление умеют Android 13 и новее, размытие Android 12. */
enum class GlassLevel { Solid, Frosted, Liquid }

@Composable
fun rememberGlassLevel(): GlassLevel {
    val context = LocalContext.current
    return remember {
        val wantsContrast = Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1
        when {
            wantsContrast || Build.VERSION.SDK_INT < 31 || context.getSystemService(ActivityManager::class.java).isLowRamDevice -> GlassLevel.Solid
            Build.VERSION.SDK_INT < 33 -> GlassLevel.Frosted
            else -> GlassLevel.Liquid
        }
    }
}
val LocalGlassLevel = staticCompositionLocalOf { GlassLevel.Solid }

/**
 * Жидкое стекло: размывает и преломляет у краёв то, что под ним, с бликом по кромке.
 * Подкраска подобрана так, чтобы текст на стекле читался над любым содержимым.
 */
@Composable
fun Modifier.glass(shape: CornerBasedShape, tint: Color = Theme.colors.panel.copy(alpha = if (Theme.colors.isDark) .6f else .66f), pressed: () -> Float = { 0f }, exported: LayerBackdrop? = null): Modifier {
    val p = Theme.colors
    val source = LocalGlass.current
    val level = LocalGlassLevel.current
    if (source == null || level == GlassLevel.Solid) return shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = .3f), spotColor = Color.Black.copy(alpha = .3f)).background(if (tint.alpha > .5f) tint.copy(alpha = 1f) else tint.copy(alpha = maxOf(tint.alpha, .35f)), shape).border(1.dp, p.line, shape).clip(shape)
    val isLiquid = level == GlassLevel.Liquid
    return drawBackdrop(
        source, { shape },
        effects = {
            vibrancy()
            blur((if (isLiquid) 8.dp else 14.dp).toPx())
            if (isLiquid) lens(minOf(18.dp.toPx(), size.minDimension / 2.2f), minOf(36.dp.toPx(), size.minDimension * .8f), true, true)
        },
        highlight = { if (isLiquid) Highlight.Default.copy(alpha = if (p.isDark) .7f else 1f) else Highlight.Plain },
        shadow = { Shadow(radius = 18.dp, offset = DpOffset(0.dp, 5.dp), color = Color.Black.copy(alpha = if (p.isDark) .28f else .13f)) },
        innerShadow = if (isLiquid) { { InnerShadow(radius = 5.dp, offset = DpOffset(0.dp, 2.dp), color = Color.Black.copy(alpha = if (p.isDark) .25f else .10f)) } } else null,
        layerBlock = { val s = 1f + .07f * pressed(); scaleX = s; scaleY = s },
        exportedBackdrop = exported,
        onDrawSurface = {
            drawRect(if (isLiquid) tint else tint.copy(alpha = maxOf(tint.alpha, .8f)))
            if (pressed() > 0f) drawRect(Color.White.copy(alpha = .22f * pressed()))
        },
    ).clip(shape)
}

/** Круглая стеклянная кнопка. Под пальцем набухает и светлеет. */
@Composable
fun GlassAction(icon: ImageVector, title: String, modifier: Modifier = Modifier, size: Dp = 48.dp, glyph: Dp = 24.dp, shape: CornerBasedShape = CircleShape, tint: Color = Color.Unspecified, ink: Color = Theme.colors.link, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val depth = pressDepth(source)
    val glass = if (tint == Color.Unspecified) Modifier.glass(shape, pressed = { depth.value }) else Modifier.glass(shape, tint, { depth.value })
    Box(modifier.size(size).then(glass).clickable(source, null, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = title }, Alignment.Center) {
        Icon(icon, null, Modifier.size(glyph).alpha(if (enabled) 1f else .45f), tint = ink)
    }
}

@Composable
fun pressDepth(source: MutableInteractionSource): State<Float> {
    val pressed by source.collectIsPressedAsState()
    val haptic = LocalHapticFeedback.current
    LaunchedEffect(pressed) { if (pressed) haptic.performHapticFeedback(HapticFeedbackType.ContextClick) }
    return animateFloatAsState(if (pressed) 1f else 0f, if (LocalStill.current) snap() else spring(.45f, 420f), label = "нажатие")
}

/** Содержимое у края экрана растворяется, чтобы не спорить с плавающими кнопками и часами телефона. */
@Composable
fun BoxScope.EdgeFade(color: Color, height: Dp, isTop: Boolean) = Box(
    Modifier.align(if (isTop) Alignment.TopCenter else Alignment.BottomCenter).fillMaxWidth().height(height)
        .background(Brush.verticalGradient(listOf(color.copy(alpha = .94f), color.copy(alpha = .7f), color.copy(alpha = 0f)).let { if (isTop) it else it.reversed() })),
)

class GlassTab(val title: String, val icon: ImageVector, val badge: Int)

/** Панель вкладок. Капля под выбранной вкладкой перетекает к новой, её можно вести пальцем. */
@Composable
fun GlassTabs(tabs: List<GlassTab>, selected: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    val p = Theme.colors
    val still = LocalStill.current
    val isLiquid = LocalGlassLevel.current == GlassLevel.Liquid && LocalGlass.current != null
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val place = remember { Animatable(selected.toFloat()) }
    var isDragging by remember { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    val panel = rememberLayerBackdrop()
    val labels = rememberLayerBackdrop()
    val under = rememberCombinedBackdrop(panel, labels)
    val select by rememberUpdatedState(onSelect)
    LaunchedEffect(selected) { if (still) place.snapTo(selected.toFloat()) else place.animateTo(selected.toFloat(), spring(.72f, Spring.StiffnessMediumLow)) }
    // Пока капля движется, она поднимается над панелью и преломляет значки под собой.
    val lift by animateFloatAsState(if (!still && (isDragging || place.isRunning)) 1f else 0f, spring(.7f, 500f), label = "капля")
    val near = place.value.roundToInt().coerceIn(tabs.indices)

    Box(modifier.glass(CircleShape, exported = panel.takeIf { isLiquid }).padding(5.dp).height(IntrinsicSize.Min)
        .pointerInput(tabs.size) {
            fun settle() { isDragging = false; val to = place.value.roundToInt().coerceIn(tabs.indices); select(to); scope.launch { place.animateTo(to.toFloat(), spring(.72f, Spring.StiffnessMediumLow)) } }
            detectHorizontalDragGestures({ isDragging = true; haptic.performHapticFeedback(HapticFeedbackType.ContextClick) }, ::settle, ::settle) { change, dx ->
                change.consume()
                if (width > 0) scope.launch { place.snapTo((place.value + dx * tabs.size / width).coerceIn(-.12f, tabs.lastIndex + .12f)) }
            }
        }) {
        val step = with(density) { (width / tabs.size).toDp() }
        val drop = Modifier.offset { IntOffset((place.value * width / tabs.size).roundToInt(), 0) }.width(step).fillMaxHeight()
        if (!isLiquid || lift == 0f) Box(drop.background(p.highlight, CircleShape))
        Row(Modifier.fillMaxWidth().then(if (isLiquid) Modifier.layerBackdrop(labels) else Modifier).onSizeChanged { width = it.width }) {
            tabs.forEachIndexed { i, tab ->
                val color = if (i == near) p.link else p.text
                Column(
                    Modifier.weight(1f).clip(CircleShape).clickable(remember { MutableInteractionSource() }, null, role = Role.Tab) { onSelect(i) }
                        .semantics { this.selected = selected == i }.heightIn(min = 54.dp).padding(vertical = 6.dp),
                    Arrangement.Center, Alignment.CenterHorizontally,
                ) {
                    BadgedBox({ if (tab.badge > 0) Badge(containerColor = Danger, contentColor = Color.White) { Text(if (tab.badge > 99) "99+" else "${tab.badge}", fontSize = 11.sp) } }) { Icon(tab.icon, null, Modifier.size(24.dp), tint = color) }
                    Text(tab.title, color = color, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, softWrap = false, fontWeight = FontWeight.Medium)
                }
            }
        }
        if (isLiquid && lift > 0f) Box(drop.drawBackdrop(
            under, { CircleShape },
            effects = { lens(12.dp.toPx() * lift, 18.dp.toPx() * lift, true, true) },
            highlight = { Highlight.Default.copy(alpha = lift) },
            shadow = { Shadow(radius = 14.dp, offset = DpOffset(0.dp, 4.dp), color = Color.Black.copy(alpha = .22f * lift)) },
            innerShadow = { InnerShadow(radius = 7.dp, offset = DpOffset(0.dp, 3.dp), color = Color.Black.copy(alpha = .16f), alpha = lift) },
            layerBlock = {
                val stretch = (abs(place.velocity) / 40f).coerceAtMost(.22f)
                scaleX = 1f + (.10f + stretch) * lift
                scaleY = 1f + (.14f - stretch * .5f) * lift
            },
            onDrawSurface = { drawRect(p.highlight.copy(alpha = p.highlight.alpha * (1f - .45f * lift))) },
        ))
    }
}
