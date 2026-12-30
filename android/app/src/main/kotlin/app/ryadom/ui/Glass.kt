package app.ryadom.ui

import android.app.ActivityManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.PowerManager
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
import androidx.lifecycle.compose.LifecycleStartEffect
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.colorControls
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.highlight.HighlightStyle
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Содержимое под стеклом. `null`: стекло рисуется плотным. */
val LocalGlass = staticCompositionLocalOf<Backdrop?> { null }

/** Как показывать стекло. Преломление умеют Android 13 и новее, размытие Android 12. */
enum class GlassLevel { Solid, Frosted, Liquid }

/** Человек включил «Контрастный текст»: стекло остаётся, но подкраска под буквами плотнее. */
val LocalContrast = staticCompositionLocalOf { false }

@Composable
fun rememberContrast(): Boolean {
    val context = LocalContext.current
    return remember { Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1 }
}

@Composable
fun rememberGlassLevel(): GlassLevel {
    val context = LocalContext.current
    return remember {
        when {
            Build.VERSION.SDK_INT < 31 || context.getSystemService(ActivityManager::class.java).isLowRamDevice -> GlassLevel.Solid
            Build.VERSION.SDK_INT < 33 -> GlassLevel.Frosted
            else -> GlassLevel.Liquid
        }
    }
}
val LocalGlassLevel = staticCompositionLocalOf { GlassLevel.Solid }

/** Откуда падает свет на кромку, в градусах. Меняется вместе с наклоном телефона. */
val LocalGlow = staticCompositionLocalOf<State<Float>> { mutableFloatStateOf(REST) }
private const val REST = 60f

/** Наклон телефона двигает блик. Датчик слушаем, только пока экран виден, и не в режиме энергосбережения. */
@Composable
fun rememberGlow(isOn: Boolean): State<Float> {
    val context = LocalContext.current
    val angle = remember { mutableFloatStateOf(REST) }
    LifecycleStartEffect(isOn) {
        val sensors = context.getSystemService(SensorManager::class.java)
        val sensor = if (isOn && !context.getSystemService(PowerManager::class.java).isPowerSaveMode) sensors?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
        val listener = object : SensorEventListener {
            var smooth = REST
            override fun onSensorChanged(event: SensorEvent) {
                val target = REST - event.values[0] / SensorManager.GRAVITY_EARTH * 110f + (event.values[1] / SensorManager.GRAVITY_EARTH - .6f) * 45f
                smooth += (target - smooth) * .25f
                // Дрожь руки не перерисовывает экран.
                if (abs(smooth - angle.floatValue) > 1.5f) angle.floatValue = smooth
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (sensor != null) sensors?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onStopOrDispose { sensors?.unregisterListener(listener) }
    }
    return angle
}

/** Подкраска стекла. Под подписями она плотнее, под одним значком почти прозрачна. */
object GlassTint {
    val panel: Color @Composable get() = Theme.colors.panel.copy(alpha = if (LocalContrast.current) .85f else if (Theme.colors.isDark) .16f else .18f)
    val button: Color @Composable get() = Theme.colors.panel.copy(alpha = if (LocalContrast.current) .85f else if (Theme.colors.isDark) .08f else .06f)
}

/**
 * Жидкое стекло: содержимое под ним видно, у краёв оно изгибается, как в толстой линзе, а по кромке бежит блик.
 * Подкраска подобрана так, чтобы текст на стекле читался над любым содержимым.
 */
@Composable
fun Modifier.glass(shape: CornerBasedShape, tint: Color = GlassTint.panel, pressed: () -> Float = { 0f }, exported: LayerBackdrop? = null, haze: Dp = 5.dp): Modifier {
    val p = Theme.colors
    val source = LocalGlass.current
    val level = LocalGlassLevel.current
    val glow = LocalGlow.current
    val adapts = tint == GlassTint.panel || tint == GlassTint.button
    if (source == null || level == GlassLevel.Solid) return shadow(6.dp, shape, ambientColor = Color.Black.copy(alpha = .3f), spotColor = Color.Black.copy(alpha = .3f)).background(if (adapts || tint.alpha > .5f) tint.copy(alpha = 1f) else tint.copy(alpha = .35f), shape).border(1.dp, p.line, shape).clip(shape)
    val isLiquid = level == GlassLevel.Liquid
    // Белый блик на белом экране не виден, поэтому край очерчен ещё и тенью самого стекла.
    val rim = remember(p.isDark) {
        if (p.isDark) Brush.verticalGradient(listOf(Color.White.copy(alpha = .12f), Color.White.copy(alpha = .04f), Color.White.copy(alpha = .07f)))
        else Brush.verticalGradient(listOf(Color.Black.copy(alpha = .05f), Color.Black.copy(alpha = .07f), Color.Black.copy(alpha = .14f)))
    }
    return drawBackdrop(
        source, { shape },
        effects = {
            // Под тёмными буквами фон светлеет, под белыми темнеет: стекло прозрачно, а подписи читаются над любым фото.
            if (!adapts) vibrancy() else if (p.isDark) colorControls(-.17f, .62f, 1.6f) else colorControls(.11f, .78f, 1.6f)
            blur((if (isLiquid) haze else 14.dp).toPx())
            if (isLiquid) lens(minOf(24.dp.toPx(), size.minDimension / 2f), minOf(52.dp.toPx(), size.minDimension * .95f) * (1f + .35f * pressed()), true, true)
        },
        highlight = {
            if (isLiquid) Highlight(width = .7.dp, blurRadius = .5.dp, alpha = if (p.isDark) .26f else .36f, style = HighlightStyle.Default(Color.White, angle = glow.value, falloff = 2.2f))
            else Highlight.Plain
        },
        shadow = { Shadow(radius = 20.dp, offset = DpOffset(0.dp, 6.dp), color = Color.Black.copy(alpha = if (p.isDark) .34f else .16f)) },
        innerShadow = if (isLiquid) { { InnerShadow(radius = 7.dp, offset = DpOffset(0.dp, 3.dp), color = Color.Black.copy(alpha = if (p.isDark) .30f else .10f)) } } else null,
        layerBlock = { val s = 1f + .09f * pressed(); scaleX = s; scaleY = s },
        exportedBackdrop = exported,
        onDrawSurface = {
            drawRect(if (isLiquid || !adapts) tint else tint.copy(alpha = .8f))
            if (isLiquid) drawRect(Brush.verticalGradient(0f to Color.White.copy(alpha = if (p.isDark) .05f else .16f), .4f to Color.Transparent, 1f to Color.White.copy(alpha = if (p.isDark) .02f else .06f)))
            if (pressed() > 0f) drawRect(Brush.radialGradient(listOf(Color.White.copy(alpha = .5f * pressed()), Color.White.copy(alpha = .08f * pressed())), radius = maxOf(size.maxDimension * .6f, 1f)))
        },
    ).border(.75.dp, rim, shape).clip(shape)
}

/** Круглая стеклянная кнопка. Под пальцем набухает и светлеет. */
@Composable
fun GlassAction(icon: ImageVector, title: String, modifier: Modifier = Modifier, size: Dp = 48.dp, glyph: Dp = 24.dp, shape: CornerBasedShape = CircleShape, tint: Color = Color.Unspecified, ink: Color = Theme.colors.link, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val depth = pressDepth(source)
    val glass = Modifier.glass(shape, if (tint == Color.Unspecified) GlassTint.button else tint, { depth.value }, haze = 3.dp)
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
        .background(Brush.verticalGradient(listOf(color.copy(alpha = .82f), color.copy(alpha = .38f), color.copy(alpha = 0f)).let { if (isTop) it else it.reversed() })),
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
    val glow = LocalGlow.current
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
            effects = { lens(14.dp.toPx() * lift, 26.dp.toPx() * lift, true, true) },
            highlight = { Highlight(width = 1.4.dp, blurRadius = .7.dp, alpha = lift, style = HighlightStyle.Default(Color.White.copy(alpha = .9f), angle = glow.value)) },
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
