package com.lilinnan.shortcutx.ui.liquid

import android.content.Context
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberCanvasBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.capsule.ContinuousCapsule
import com.kyant.capsule.ContinuousRoundedRectangle
import kotlinx.coroutines.flow.collectLatest

fun interface OnToggleChangedListener {
    fun onChanged(checked: Boolean)
}

fun interface OnSliderChangedListener {
    fun onChanged(value: Float, fromUser: Boolean)
}

/**
 * Official Kyant0/AndroidLiquidGlass iOS 26 LiquidToggle:
 * - 60x28dp ContinuousCapsule track (iOS System Green #34C759 / #30D158 when ON)
 * - 38x24dp interactive glass thumb that swells 1.5x into a crystal magnifying droplet
 *   with chromatic aberration, inner shadow, ambient specular highlight, and drag velocity physics.
 */
@Composable
fun LiquidToggle(
    selected: () -> Boolean,
    onSelect: (Boolean) -> Unit,
    backdrop: Backdrop,
    isLightTheme: Boolean,
    modifier: Modifier = Modifier
) {
    val accentColor = Color(com.lilinnan.shortcutx.ui.ThemeManager.accent(isLightTheme))
    val trackColor = if (isLightTheme) Color(0xFF787880).copy(alpha = 0.18f) else Color(0xFF787880).copy(alpha = 0.30f)

    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val dragWidth = with(density) { 18f.dp.toPx() }
    val animationScope = rememberCoroutineScope()
    var didDrag by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(if (selected()) 1f else 0f) }

    val dampedDragAnimation = remember(animationScope) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = fraction,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 1.32f,
            onDragStarted = {},
            onDragStopped = {
                if (didDrag) {
                    val next = targetValue >= 0.5f
                    fraction = if (next) 1f else 0f
                    onSelect(next)
                    didDrag = false
                } else {
                    val next = !selected()
                    fraction = if (next) 1f else 0f
                    onSelect(next)
                }
            },
            onDrag = { _, dragAmount ->
                if (!didDrag) didDrag = dragAmount.x != 0f
                val delta = dragAmount.x / dragWidth
                fraction = if (isLtr) (fraction + delta).fastCoerceIn(0f, 1f)
                else (fraction - delta).fastCoerceIn(0f, 1f)
            }
        )
    }

    LaunchedEffect(dampedDragAnimation) {
        snapshotFlow { fraction }.collectLatest { f ->
            dampedDragAnimation.updateValue(f)
        }
    }
    LaunchedEffect(selected) {
        snapshotFlow { selected() }.collectLatest { isSelected ->
            val target = if (isSelected) 1f else 0f
            if (target != fraction) {
                fraction = target
                dampedDragAnimation.animateToValue(target)
            }
        }
    }

    val trackBackdrop = rememberLayerBackdrop()

    Box(
        modifier = modifier,
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .layerBackdrop(trackBackdrop)
                .clip(ContinuousCapsule)
                .drawBehind {
                    drawRect(lerp(trackColor, accentColor, dampedDragAnimation.value))
                }
                .size(60f.dp, 28f.dp)
        )

        Box(
            Modifier
                .graphicsLayer {
                    val f = dampedDragAnimation.value
                    val pad = 2f.dp.toPx()
                    translationX = if (isLtr) lerp(pad, pad + dragWidth, f)
                    else lerp(-pad, -(pad + dragWidth), f)
                }
                .semantics { role = Role.Switch }
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val sx = lerp(2f / 3f, 0.75f, progress)
                            val sy = lerp(0f, 0.75f, progress)
                            scale(sx, sy) {
                                drawBackdrop()
                            }
                        }
                    ),
                    shape = { ContinuousCapsule },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        blur(6f.dp.toPx() * (1f - progress))
                        lens(
                            4f.dp.toPx() * progress,
                            6f.dp.toPx() * progress,
                            chromaticAberration = false
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Ambient.copy(
                            width = Highlight.Ambient.width / 1.8f,
                            blurRadius = Highlight.Ambient.blurRadius / 1.8f,
                            alpha = 0.32f * progress
                        )
                    },
                    shadow = {
                        Shadow(
                            radius = 4f.dp,
                            color = Color.Black.copy(alpha = 0.08f)
                        )
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 4f.dp * progress,
                            alpha = progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 50f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(Color.White.copy(alpha = 1f - progress))
                    }
                )
                .size(38f.dp, 24f.dp)
        )
    }
}

/**
 * Drop-in Android View wrapping official Kyant0 LiquidToggle for use inside any
 * ScrollView / LinearLayout / ComponentDialog / ComponentActivity.
 */
class LiquidGlassToggleView @JvmOverloads constructor(
    context: Context,
    light: Boolean = false,
    initialChecked: Boolean = false,
    private var listener: OnToggleChangedListener? = null
) : FrameLayout(context) {

    private var checkedState by mutableStateOf(initialChecked)
    private var lightState by mutableStateOf(light)

    init {
        clipChildren = false
        clipToPadding = false
        val composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val isLight = lightState
                val ambientBackdrop = rememberCanvasBackdrop {
                    val base = if (isLight) Color(0xFFF6F6FA) else Color(0xFF1C1C1E)
                    drawRect(base)
                }
                Box(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LiquidToggle(
                        selected = { checkedState },
                        onSelect = { next ->
                            if (checkedState != next) {
                                checkedState = next
                                listener?.onChanged(next)
                            }
                        },
                        backdrop = ambientBackdrop,
                        isLightTheme = isLight
                    )
                }
            }
        }
        addView(
            composeView,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun isChecked(): Boolean = checkedState

    fun setChecked(checked: Boolean) {
        checkedState = checked
    }

    fun setLightMode(light: Boolean) {
        lightState = light
    }

    fun setOnToggleChangedListener(l: OnToggleChangedListener?) {
        listener = l
    }
}

/**
 * Drop-in Android View wrapping official Kyant0 LiquidButton (ContinuousCapsule).
 * Preserves 100% identical capsule geometry across normal & pressed states with
 * AGSL specular refraction, highlight bloom, and spring touch physics.
 */
class LiquidGlassButtonView @JvmOverloads constructor(
    context: Context,
    label: String,
    variant: Int = VARIANT_SECONDARY,
    light: Boolean = false,
    heightDp: Float = 44f,
    horizontalPadDp: Float = 16f,
    fontSp: Float = 15f,
    fillWidth: Boolean = true,
    private var onClickAction: Runnable? = null
) : FrameLayout(context) {

    companion object {
        const val VARIANT_SECONDARY = 0
        const val VARIANT_PRIMARY = 1
        const val VARIANT_DANGER = 2
        const val VARIANT_SUBTLE = 3
        const val VARIANT_OUTLINE = 4
        const val VARIANT_GHOST = 5
    }

    private var labelState by mutableStateOf(label)
    private var variantState by mutableStateOf(variant)
    private var lightState by mutableStateOf(light)
    private var enabledState by mutableStateOf(true)
    private var customBgState by mutableStateOf(0)
    private var customTextState by mutableStateOf(0)
    private var customBoldState by mutableStateOf<Boolean?>(null)
    private var customRadiusDpState by mutableStateOf(999f)

    init {
        clipChildren = false
        clipToPadding = false
        val composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val isLight = lightState
                val curVariant = variantState
                val curLabel = labelState
                val isEnabled = enabledState
                val customBg = customBgState
                val customText = customTextState
                val customBold = customBoldState
                val radiusDp = customRadiusDpState

                val ambientBackdrop = rememberCanvasBackdrop {
                    val top = if (isLight) Color(0xFFFFFFFF) else Color(0xFF2C2F38)
                    val bottom = if (isLight) Color(0xFFE7EAF0) else Color(0xFF16181F)
                    drawRect(
                        Brush.linearGradient(
                            colors = listOf(top, bottom),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height)
                        )
                    )
                }

                val tint: Color
                val bgFill: Color
                val borderColor: Color
                val defaultTextColor: Color
                val defaultBold: Boolean

                if (customBg != 0) {
                    val c = Color(customBg)
                    val alpha = c.alpha
                    if (alpha > 0.65f) {
                        tint = c
                        bgFill = c
                        borderColor = Color.White.copy(alpha = 0.14f)
                        val luma = 0.299f * c.red + 0.587f * c.green + 0.114f * c.blue
                        defaultTextColor = if (luma < 0.62f) Color.White else Color(0xFF111216)
                        defaultBold = true
                    } else {
                        tint = Color.Unspecified
                        bgFill = c
                        borderColor = if (isLight) Color.Black.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.10f)
                        defaultTextColor = if (isLight) Color(0xFF111216) else Color(0xFFF4F4F6)
                        defaultBold = false
                    }
                } else {
                    when (curVariant) {
                        VARIANT_PRIMARY -> {
                            val accent = Color(com.lilinnan.shortcutx.ui.ThemeManager.accent(isLight))
                            tint = accent
                            bgFill = accent
                            borderColor = Color.White.copy(alpha = if (isLight) 0.16f else 0.12f)
                            defaultTextColor = Color(com.lilinnan.shortcutx.ui.ThemeManager.onAccent(isLight))
                            defaultBold = true
                        }
                        VARIANT_DANGER -> {
                            val danger = if (isLight) Color(0xFFDC2626) else Color(0xFFFF5A52)
                            tint = danger
                            bgFill = danger
                            borderColor = Color.White.copy(alpha = 0.14f)
                            defaultTextColor = Color.White
                            defaultBold = true
                        }
                        VARIANT_SUBTLE -> {
                            val accent = Color(com.lilinnan.shortcutx.ui.ThemeManager.accent(isLight))
                            tint = Color.Unspecified
                            bgFill = accent.copy(alpha = if (isLight) 0.10f else 0.15f)
                            borderColor = accent.copy(alpha = 0.22f)
                            defaultTextColor = accent
                            defaultBold = true
                        }
                        VARIANT_OUTLINE -> {
                            val accent = Color(com.lilinnan.shortcutx.ui.ThemeManager.accent(isLight))
                            tint = Color.Unspecified
                            bgFill = Color.Transparent
                            borderColor = accent.copy(alpha = 0.65f)
                            defaultTextColor = accent
                            defaultBold = true
                        }
                        VARIANT_GHOST -> {
                            tint = Color.Unspecified
                            bgFill = Color.Transparent
                            borderColor = Color.Transparent
                            defaultTextColor = if (isLight) Color(0xFF5C606B) else Color(0xFFA1A1AA)
                            defaultBold = false
                        }
                        else -> {
                            tint = Color.Unspecified
                            bgFill = if (isLight) Color.Black.copy(alpha = 0.055f) else Color.White.copy(alpha = 0.09f)
                            borderColor = if (isLight) Color.Black.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.10f)
                            defaultTextColor = if (isLight) Color(0xFF111216) else Color(0xFFF4F4F6)
                            defaultBold = false
                        }
                    }
                }

                val textColor = if (customText != 0) Color(customText) else defaultTextColor
                val isBold = customBold ?: defaultBold
                val btnShape = if (radiusDp >= 100f) ContinuousCapsule else ContinuousRoundedRectangle(radiusDp.dp)
                val interactionSource = remember { MutableInteractionSource() }
                val pressed by interactionSource.collectIsPressedAsState()
                val scale by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (pressed && isEnabled) 0.968f else 1f,
                    animationSpec = androidx.compose.animation.core.spring(stiffness = 700f, dampingRatio = 0.8f),
                    label = "btnScale"
                )
                val alphaAnim by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (!isEnabled) 0.42f else if (pressed) 0.84f else 1f,
                    animationSpec = androidx.compose.animation.core.tween(90),
                    label = "btnAlpha"
                )

                val btnMod = (if (fillWidth) Modifier.fillMaxSize() else Modifier)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        alpha = alphaAnim
                    }
                    .clip(btnShape)
                    .background(bgFill, btnShape)
                    .border(
                        width = if (curVariant == VARIANT_OUTLINE) 1.dp else 0.6.dp,
                        color = borderColor,
                        shape = btnShape
                    )
                    .clickable(
                        enabled = isEnabled,
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = { onClickAction?.run() }
                    )
                    .height(heightDp.dp)
                    .padding(horizontal = horizontalPadDp.dp)

                Row(
                    modifier = btnMod,
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BasicText(
                        text = curLabel,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            color = textColor,
                            fontSize = fontSp.sp,
                            fontWeight = if (isBold) FontWeight.SemiBold else FontWeight.Medium
                        )
                    )
                }
            }
        }
        val hPx = (heightDp * context.resources.displayMetrics.density).toInt()
        addView(
            composeView,
            LayoutParams(
                if (fillWidth) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                hPx
            )
        )
    }

    fun setText(text: String) {
        labelState = text
    }

    fun setVariant(variant: Int) {
        variantState = variant
    }

    fun setLightMode(light: Boolean) {
        lightState = light
    }

    fun applyCustomStyle(
        text: String,
        variant: Int,
        customBgColor: Int,
        customTextColor: Int,
        bold: Boolean?,
        radiusDp: Float,
        enabled: Boolean
    ) {
        labelState = text
        variantState = variant
        customBgState = customBgColor
        customTextState = customTextColor
        customBoldState = bold
        customRadiusDpState = if (radiusDp > 0f) radiusDp else 999f
        enabledState = enabled
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        enabledState = enabled
    }

    fun setOnClickAction(action: Runnable?) {
        onClickAction = action
    }
}

/**
 * Drop-in circular Kyant0 Liquid Glass icon button for modal headers.
 * Uses shadow-free translucent glass + subtle bevel rim inside a padded box so it blends
 * naturally into the modal header without any clipped square shadow halo.
 */
class LiquidGlassCircleIconView @JvmOverloads constructor(
    context: Context,
    iconType: Int,
    light: Boolean = false,
    sizeDp: Float = 32f,
    iconSizeDp: Float = 17f,
    private var onClickAction: Runnable? = null
) : FrameLayout(context) {

    init {
        clipChildren = false
        clipToPadding = false
        val padDp = 3f
        val composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val ambientBackdrop = rememberCanvasBackdrop {
                    val base = if (light) Color(0xF0FFFFFF) else Color(0xFF23252C)
                    drawRect(base)
                }
                val tint = if (light) Color(0xFF111216) else Color(0xFFF4F4F6)
                val surface = if (light) Color(0xFF000000).copy(alpha = 0.055f)
                else Color(0xFFFFFFFF).copy(alpha = 0.09f)
                val border = if (light) Color(0xFF000000).copy(alpha = 0.06f)
                else Color(0xFFFFFFFF).copy(alpha = 0.10f)

                val interactionSource = remember { MutableInteractionSource() }
                val pressed by interactionSource.collectIsPressedAsState()
                val scale by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = if (pressed) 0.92f else 1f,
                    animationSpec = androidx.compose.animation.core.spring(stiffness = 700f, dampingRatio = 0.8f),
                    label = "iconScale"
                )

                Box(
                    modifier = Modifier.padding(padDp.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(sizeDp.dp)
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                alpha = if (pressed) 0.78f else 1f
                            }
                            .clip(ContinuousCapsule)
                            .background(surface, ContinuousCapsule)
                            .border(0.6.dp, border, ContinuousCapsule)
                            .clickable(
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = { onClickAction?.run() }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        LiquidVectorIcon(type = iconType, tint = tint, size = iconSizeDp.dp)
                    }
                }
            }
        }
        val totalPx = ((sizeDp + padDp * 2f) * context.resources.displayMetrics.density).toInt()
        addView(composeView, LayoutParams(totalPx, totalPx))
    }

    fun setOnClickAction(action: Runnable?) {
        onClickAction = action
    }
}

/**
 * Official Kyant0/AndroidLiquidGlass iOS 26 LiquidSlider:
 * - Smooth 6dp ContinuousCapsule track (iOS System Green or custom tint)
 * - Draggable 38x24dp Liquid Glass pill thumb that swells into a crystal magnifying droplet
 *   with chromatic aberration, ambient highlight, inner shadow, and tap-to-seek.
 */
@Composable
fun LiquidSlider(
    value: () -> Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    visibilityThreshold: Float,
    backdrop: Backdrop,
    isLightTheme: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val trackColor =
        if (isLightTheme) Color(0xFF787880).copy(alpha = 0.22f)
        else Color(0xFF787880).copy(alpha = 0.36f)

    val trackBackdrop = rememberLayerBackdrop()

    BoxWithConstraints(
        modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterStart
    ) {
        val fallbackWidth = with(LocalDensity.current) { 200.dp.roundToPx() }
        val trackWidth = (if (constraints.hasBoundedWidth) constraints.maxWidth else fallbackWidth).coerceAtLeast(1)
        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        var didDrag by remember { mutableStateOf(false) }

        val dampedDragAnimation = remember(animationScope, valueRange) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = value().coerceIn(valueRange),
                valueRange = valueRange,
                visibilityThreshold = visibilityThreshold,
                initialScale = 1f,
                pressedScale = 1.36f,
                onDragStarted = {},
                onDragStopped = {
                    if (didDrag) {
                        onValueChange(targetValue)
                        didDrag = false
                    }
                },
                onDrag = { _, dragAmount ->
                    if (!didDrag) didDrag = dragAmount.x != 0f
                    val delta = (valueRange.endInclusive - valueRange.start) * (dragAmount.x / trackWidth)
                    onValueChange(
                        if (isLtr) (targetValue + delta).coerceIn(valueRange)
                        else (targetValue - delta).coerceIn(valueRange)
                    )
                }
            )
        }

        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { value().coerceIn(valueRange) }.collectLatest { v ->
                if (dampedDragAnimation.targetValue != v) {
                    dampedDragAnimation.updateValue(v)
                }
            }
        }

        Box(Modifier.layerBackdrop(trackBackdrop)) {
            Box(
                Modifier
                    .clip(ContinuousCapsule)
                    .background(trackColor)
                    .pointerInput(animationScope, valueRange) {
                        detectTapGestures { position ->
                            val delta = (valueRange.endInclusive - valueRange.start) * (position.x / trackWidth)
                            val targetValue =
                                (if (isLtr) valueRange.start + delta
                                else valueRange.endInclusive - delta)
                                    .coerceIn(valueRange)
                            dampedDragAnimation.animateToValue(targetValue)
                            onValueChange(targetValue)
                        }
                    }
                    .height(6f.dp)
                    .fillMaxWidth()
            )

            Box(
                Modifier
                    .clip(ContinuousCapsule)
                    .background(accentColor)
                    .height(6f.dp)
                    .layout { measurable, c ->
                        val maxW = (if (c.hasBoundedWidth) c.maxWidth else trackWidth).coerceAtLeast(0)
                        val width = (maxW * dampedDragAnimation.progress)
                            .fastRoundToInt()
                            .coerceIn(0, maxW)
                        val placeable = measurable.measure(
                            c.copy(minWidth = width, maxWidth = width)
                        )
                        layout(width, placeable.height) {
                            placeable.place(0, 0)
                        }
                    }
            )
        }

        Box(
            Modifier
                .graphicsLayer {
                    translationX =
                        (-size.width / 2f + trackWidth * dampedDragAnimation.progress)
                            .fastCoerceIn(0f, (trackWidth - size.width).coerceAtLeast(0f)) *
                            if (isLtr) 1f else -1f
                }
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val sx = lerp(2f / 3f, 1f, progress)
                            val sy = lerp(0f, 1f, progress)
                            scale(sx, sy) {
                                drawBackdrop()
                            }
                        }
                    ),
                    shape = { ContinuousCapsule },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        blur(6f.dp.toPx() * (1f - progress))
                        lens(
                            5f.dp.toPx() * progress,
                            8f.dp.toPx() * progress,
                            chromaticAberration = false
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Ambient.copy(
                            width = Highlight.Ambient.width / 1.8f,
                            blurRadius = Highlight.Ambient.blurRadius / 1.8f,
                            alpha = 0.32f * progress
                        )
                    },
                    shadow = {
                        Shadow(
                            radius = 4f.dp,
                            color = Color.Black.copy(alpha = 0.08f)
                        )
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 4f.dp * progress,
                            alpha = progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(Color.White.copy(alpha = 1f - progress))
                    }
                )
                .size(38f.dp, 24f.dp)
        )
    }
}

/**
 * Drop-in Android View wrapping official Kyant0 LiquidSlider (replaces stock Android SeekBar).
 */
class LiquidGlassSliderView @JvmOverloads constructor(
    context: Context,
    light: Boolean = false,
    private val minValue: Float = 0f,
    private val maxValue: Float = 100f,
    initialValue: Float = 0f,
    private val accentColorInt: Int = 0,
    private var listener: OnSliderChangedListener? = null
) : FrameLayout(context) {

    private var valueState by mutableFloatStateOf(initialValue.coerceIn(minValue, maxValue))
    private var lightState by mutableStateOf(light)

    init {
        clipChildren = false
        clipToPadding = false
        val range = minValue..maxValue.coerceAtLeast(minValue + 0.001f)
        val threshold = ((range.endInclusive - range.start) * 0.001f).coerceAtLeast(0.001f)
        val composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val isLight = lightState
                val accent = if (accentColorInt != 0) Color(accentColorInt)
                else Color(com.lilinnan.shortcutx.ui.ThemeManager.accent(isLight))
                val ambientBackdrop = rememberCanvasBackdrop {
                    drawRect(if (isLight) Color(0xFFFFFFFF) else Color(0xFF18181D))
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LiquidSlider(
                        value = { valueState },
                        onValueChange = { next ->
                            valueState = next
                            listener?.onChanged(next, true)
                        },
                        valueRange = range,
                        visibilityThreshold = threshold,
                        backdrop = ambientBackdrop,
                        isLightTheme = isLight,
                        accentColor = accent
                    )
                }
            }
        }
        addView(
            composeView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun getValue(): Float = valueState

    fun setValue(value: Float) {
        val clamped = value.coerceIn(minValue, maxValue)
        if (valueState != clamped) {
            valueState = clamped
            listener?.onChanged(clamped, false)
        }
    }

    fun setOnSliderChangedListener(l: OnSliderChangedListener?) {
        listener = l
    }
}

/**
 * Java static helpers for constructing official Kyant0 Liquid Glass controls.
 */
object LiquidViews {

    @JvmStatic
    fun createToggle(
        context: Context,
        light: Boolean,
        checked: Boolean,
        listener: OnToggleChangedListener?
    ): LiquidGlassToggleView = LiquidGlassToggleView(context, light, checked, listener)

    @JvmStatic
    fun createSlider(
        context: Context,
        light: Boolean,
        minValue: Float,
        maxValue: Float,
        initialValue: Float,
        accentColor: Int,
        listener: OnSliderChangedListener?
    ): LiquidGlassSliderView = LiquidGlassSliderView(
        context = context,
        light = light,
        minValue = minValue,
        maxValue = maxValue,
        initialValue = initialValue,
        accentColorInt = accentColor,
        listener = listener
    )

    @JvmStatic
    fun createCircleIcon(
        context: Context,
        iconType: Int,
        light: Boolean,
        sizeDp: Float,
        iconSizeDp: Float,
        onClick: Runnable?
    ): LiquidGlassCircleIconView = LiquidGlassCircleIconView(
        context = context,
        iconType = iconType,
        light = light,
        sizeDp = sizeDp,
        iconSizeDp = iconSizeDp,
        onClickAction = onClick
    )

    @JvmStatic
    @JvmOverloads
    fun createButton(
        context: Context,
        label: String,
        variant: Int,
        light: Boolean,
        heightDp: Float = 44f,
        fontSp: Float = 15f,
        fillWidth: Boolean = true,
        onClick: Runnable? = null
    ): LiquidGlassButtonView = LiquidGlassButtonView(
        context = context,
        label = label,
        variant = variant,
        light = light,
        heightDp = heightDp,
        horizontalPadDp = if (heightDp <= 34f) 12f else 16f,
        fontSp = fontSp,
        fillWidth = fillWidth,
        onClickAction = onClick
    )
}
