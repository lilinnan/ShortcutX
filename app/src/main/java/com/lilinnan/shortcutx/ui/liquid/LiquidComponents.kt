package com.lilinnan.shortcutx.ui.liquid

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastCoerceAtMost
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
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
import com.kyant.capsule.ContinuousCapsule
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

internal val LocalLiquidBottomTabScale = staticCompositionLocalOf { { 1f } }

@Composable
fun RowScope.LiquidBottomTab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val scale = LocalLiquidBottomTabScale.current
    Column(
        modifier
            .clip(ContinuousCapsule)
            .clickable(
                interactionSource = null,
                indication = null,
                role = Role.Tab,
                onClick = onClick
            )
            .fillMaxHeight()
            .weight(1f)
            .graphicsLayer {
                val s = scale()
                scaleX = s
                scaleY = s
            },
        verticalArrangement = Arrangement.spacedBy(2f.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content
    )
}

/**
 * Official Kyant0/AndroidLiquidGlass LiquidBottomTabs (same library & optical architecture as CoolApk):
 * - Outer ContinuousCapsule bar with vibrancy + blur + 24dp SDF lens refraction + Highlight.Default + Shadow
 * - Hidden tinted Row recorded into tabsBackdrop
 * - Draggable magnifying Liquid Glass lens pill sampling rememberCombinedBackdrop(backdrop, tabsBackdrop)
 *   with chromatic aberration, inner shadow, spring damping, and velocity squash-and-stretch.
 */
@Composable
fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    isLightTheme: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    val containerColor =
        if (isLightTheme) Color(0xFFFFFFFF).copy(alpha = 0.48f)
        else Color(0xFF2C2C36).copy(alpha = 0.44f)
    val outerHairline =
        if (isLightTheme) Color(0xFF000000).copy(alpha = 0.08f)
        else Color(0xFFFFFFFF).copy(alpha = 0.16f)
    val restingHighlight = if (isLightTheme) 0.24f else 0.20f
    val pillColor =
        if (isLightTheme) Color.Black.copy(alpha = 0.07f)
        else Color.White.copy(alpha = 0.14f)
    val pillBorder =
        if (isLightTheme) Color.Black.copy(alpha = 0.04f)
        else Color.White.copy(alpha = 0.10f)

    BoxWithConstraints(
        modifier,
        contentAlignment = Alignment.CenterStart
    ) {
        val density = LocalDensity.current
        val boundedMaxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 320.dp.roundToPx() }
        val tabWidth = with(density) {
            ((boundedMaxWidth.toFloat() - 8f.dp.toPx()) / tabsCount).coerceAtLeast(1f)
        }

        val offsetAnimation = remember { Animatable(0f) }
        val panelOffset by remember(density, boundedMaxWidth) {
            derivedStateOf {
                val fraction = (offsetAnimation.value / boundedMaxWidth.coerceAtLeast(1)).fastCoerceIn(-1f, 1f)
                with(density) {
                    4f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                }
            }
        }

        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()
        var currentIndex by remember(selectedTabIndex) {
            mutableIntStateOf(selectedTabIndex())
        }
        val dampedDragAnimation = remember(animationScope) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedTabIndex().toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 78f / 56f,
                onDragStarted = {},
                onDragStopped = {
                    val targetIndex = targetValue.fastRoundToInt().fastCoerceIn(0, tabsCount - 1)
                    currentIndex = targetIndex
                    animateToValue(targetIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                    }
                },
                onDrag = { _, dragAmount ->
                    updateValue(
                        (targetValue + dragAmount.x / tabWidth * if (isLtr) 1f else -1f)
                            .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                    )
                    animationScope.launch {
                        offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                    }
                }
            )
        }
        LaunchedEffect(selectedTabIndex) {
            snapshotFlow { selectedTabIndex() }
                .collectLatest { index ->
                    currentIndex = index
                }
        }
        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { currentIndex }
                .drop(1)
                .collectLatest { index ->
                    dampedDragAnimation.animateToValue(index.toFloat())
                    onTabSelected(index)
                }
        }

        val interactiveHighlight = remember(animationScope) {
            InteractiveHighlight(
                animationScope = animationScope,
                position = { size, _ ->
                    Offset(
                        if (isLtr) (dampedDragAnimation.value + 0.5f) * tabWidth + panelOffset
                        else size.width - (dampedDragAnimation.value + 0.5f) * tabWidth + panelOffset,
                        size.height / 2f
                    )
                }
            )
        }

        // 1. Base frosted glass dock + tab icons/labels captured together into barAndTabsBackdrop
        val barAndTabsBackdrop = rememberLayerBackdrop()
        Box(
            Modifier
                .layerBackdrop(barAndTabsBackdrop)
                .height(62f.dp)
                .fillMaxWidth()
        ) {
            // 1a. Outer frosted glass capsule bar (blurs/refracts scrolling page content behind the dock)
            Box(
                Modifier
                    .graphicsLayer {
                        translationX = panelOffset
                    }
                    .drawBackdrop(
                        backdrop = backdrop,
                        shape = { ContinuousCapsule },
                        effects = {
                            vibrancy()
                            blur(14f.dp.toPx())
                            lens(10f.dp.toPx(), 14f.dp.toPx())
                        },
                        highlight = {
                            Highlight.Default.copy(alpha = restingHighlight)
                        },
                        shadow = {
                            Shadow(
                                radius = 12f.dp,
                                color = Color.Black.copy(alpha = if (isLightTheme) 0.08f else 0.18f)
                            )
                        },
                        layerBlock = {
                            val progress = dampedDragAnimation.pressProgress
                            val scale = lerp(1f, 1f + 8f.dp.toPx() / size.width.coerceAtLeast(1f), progress)
                            scaleX = scale
                            scaleY = scale
                        },
                        onDrawSurface = { drawRect(containerColor) }
                    )
                    .border(0.6.dp, outerHairline, ContinuousCapsule)
                    .then(interactiveHighlight.modifier)
                    .height(62f.dp)
                    .fillMaxWidth()
            )

            // 1b. Tab icons & labels inside the dock (captured into barAndTabsBackdrop so the lens pill
            //     above refracts & magnifies "快捷键 / 脚本 / 日志 / 设置" instead of the page underneath)
            Row(
                Modifier
                    .graphicsLayer {
                        translationX = panelOffset
                    }
                    .then(interactiveHighlight.gestureModifier)
                    .then(dampedDragAnimation.modifier)
                    .height(62f.dp)
                    .fillMaxWidth()
                    .padding(4f.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = content
            )
        }

        // 2. Sliding Liquid Glass lens pill ON TOP of the tabs — samples barAndTabsBackdrop so
        //    sliding/pressing optically refracts & magnifies the tab icons and labels themselves!
        Box(
            Modifier
                .padding(horizontal = 4f.dp)
                .graphicsLayer {
                    translationX =
                        if (isLtr) dampedDragAnimation.value * tabWidth + panelOffset
                        else size.width - (dampedDragAnimation.value + 1f) * tabWidth + panelOffset
                }
                .drawBackdrop(
                    backdrop = barAndTabsBackdrop,
                    shape = { ContinuousCapsule },
                    effects = {
                        val press = dampedDragAnimation.pressProgress
                        vibrancy()
                        lens(
                            refractionHeight = lerp(7f, 16f, press).dp.toPx(),
                            refractionAmount = lerp(8f, 28f, press).dp.toPx(),
                            chromaticAberration = press > 0.05f
                        )
                    },
                    highlight = {
                        val press = dampedDragAnimation.pressProgress
                        Highlight.Default.copy(alpha = lerp(0.28f, 0.68f, press))
                    },
                    shadow = {
                        val press = dampedDragAnimation.pressProgress
                        if (press > 0.01f) {
                            Shadow(
                                radius = 14f.dp * press,
                                color = Color.Black.copy(alpha = (if (isLightTheme) 0.14f else 0.34f) * press)
                            )
                        } else null
                    },
                    innerShadow = {
                        val press = dampedDragAnimation.pressProgress
                        if (press > 0.01f) {
                            InnerShadow(
                                radius = 6f.dp * press,
                                alpha = (if (isLightTheme) 0.12f else 0.26f) * press
                            )
                        } else null
                    },
                    layerBlock = {
                        val press = dampedDragAnimation.pressProgress
                        val vel = dampedDragAnimation.velocity / 14f
                        val scale = lerp(1f, 1.24f, press)
                        scaleX = scale / (1f - (vel * 0.45f).fastCoerceIn(-0.14f, 0.14f))
                        scaleY = scale * (1f - (vel * 0.18f).fastCoerceIn(-0.12f, 0.12f))
                    },
                    onDrawSurface = {
                        val press = dampedDragAnimation.pressProgress
                        drawRect(pillColor.copy(alpha = pillColor.alpha * (1f - press * 0.85f)))
                    }
                )
                .height(54f.dp)
                .fillMaxWidth(1f / tabsCount)
        )
    }
}

/**
 * Official Kyant0 LiquidButton (refracting capsule glass pill with touch-stretch physics).
 */
@Composable
fun LiquidButton(
    onClick: () -> Unit,
    backdrop: Backdrop,
    modifier: Modifier = Modifier,
    height: Dp = 38.dp,
    horizontalPadding: Dp = 14.dp,
    shape: Shape = ContinuousCapsule,
    isInteractive: Boolean = true,
    drawShadow: Boolean = false,
    highlightAlpha: Float = 0.22f,
    tint: Color = Color.Unspecified,
    surfaceColor: Color = Color.Unspecified,
    content: @Composable RowScope.() -> Unit
) {
    val animationScope = rememberCoroutineScope()
    val interactiveHighlight = remember(animationScope) {
        InteractiveHighlight(animationScope = animationScope)
    }

    Row(
        modifier
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur(10f.dp.toPx())
                    lens(6f.dp.toPx(), 10f.dp.toPx())
                },
                highlight = {
                    Highlight.Default.copy(alpha = highlightAlpha.coerceIn(0f, 0.35f))
                },
                shadow = {
                    if (drawShadow) Shadow(radius = 8.dp, color = Color.Black.copy(alpha = 0.10f)) else null
                },
                layerBlock = if (isInteractive) {
                    {
                        val width = size.width.coerceAtLeast(1f)
                        val h = size.height.coerceAtLeast(1f)
                        val progress = interactiveHighlight.pressProgress
                        val scale = lerp(1f, 0.97f, progress)

                        val maxOffset = 1.5f.dp.toPx()
                        val initialDerivative = 0.03f
                        val offset = interactiveHighlight.offset
                        translationX = maxOffset * tanh(initialDerivative * offset.x / maxOffset)
                        translationY = maxOffset * tanh(initialDerivative * offset.y / maxOffset)

                        scaleX = scale
                        scaleY = scale
                    }
                } else {
                    null
                },
                onDrawSurface = {
                    if (tint.isSpecified) {
                        drawRect(tint.copy(alpha = 0.92f))
                    }
                    if (surfaceColor.isSpecified) {
                        drawRect(surfaceColor)
                    }
                }
            )
            .clickable(
                interactionSource = null,
                indication = if (isInteractive) null else LocalIndication.current,
                role = Role.Button,
                onClick = onClick
            )
            .then(
                if (isInteractive) {
                    Modifier
                        .then(interactiveHighlight.modifier)
                        .then(interactiveHighlight.gestureModifier)
                } else {
                    Modifier
                }
            )
            .height(height)
            .padding(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(6f.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

/**
 * Circular Liquid Glass icon button (e.g. Back button, "+" button) matching iOS 26 / CoolApk.
 */
@Composable
fun LiquidCircleIconButton(
    iconType: Int,
    tint: Color,
    isLightTheme: Boolean,
    backdrop: Backdrop,
    onClick: () -> Unit,
    size: Dp = 38.dp,
    iconSize: Dp = 20.dp,
    drawShadow: Boolean = false,
    highlightAlpha: Float = 0.22f,
    surfaceOverride: Color = Color.Unspecified,
    modifier: Modifier = Modifier
) {
    val surfaceColor = if (surfaceOverride.isSpecified) {
        surfaceOverride
    } else if (isLightTheme) {
        Color(0xFFFFFFFF).copy(alpha = 0.72f)
    } else {
        Color(0xFF1A1A20).copy(alpha = 0.72f)
    }

    LiquidButton(
        onClick = onClick,
        backdrop = backdrop,
        modifier = modifier.size(size),
        height = size,
        horizontalPadding = 0.dp,
        drawShadow = drawShadow,
        highlightAlpha = highlightAlpha,
        surfaceColor = surfaceColor
    ) {
        LiquidVectorIcon(type = iconType, tint = tint, size = iconSize)
    }
}

/**
 * Top bar with soft feathered gradient veil + floating Kyant0 Liquid Glass title/action pills.
 */
@Composable
fun LiquidTopHeader(
    title: String,
    isLightTheme: Boolean,
    backdrop: Backdrop,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    actions: List<HeaderAction> = emptyList(),
    modifier: Modifier = Modifier
) {
    val veilTop = if (isLightTheme) Color(0xFAF5F5F7) else Color(0xFA0B0B0E)
    val veilMid = if (isLightTheme) Color(0xCCF5F5F7) else Color(0xCC0B0B0E)
    val textPrimary = if (isLightTheme) Color(0xFF111216) else Color(0xFFF4F4F6)
    val pillSurface = if (isLightTheme) Color(0xFFFFFFFF).copy(alpha = 0.76f) else Color(0xFF1C1C22).copy(alpha = 0.76f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    0.0f to veilTop,
                    0.68f to veilMid,
                    1.0f to Color.Transparent
                )
            )
            .statusBarsPadding()
            .padding(
                start = if (showBack) 12.dp else 18.dp,
                end = 14.dp,
                top = 8.dp,
                bottom = 14.dp
            )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (showBack && onBack != null) {
                LiquidCircleIconButton(
                    iconType = LiquidIcon.BACK,
                    tint = textPrimary,
                    isLightTheme = isLightTheme,
                    backdrop = backdrop,
                    onClick = onBack,
                    size = 38.dp,
                    iconSize = 20.dp
                )
            }

            BasicText(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    color = textPrimary,
                    fontSize = if (showBack) 18.sp else 26.sp,
                    fontWeight = FontWeight.Bold
                ),
                modifier = Modifier.weight(1f)
            )

            actions.forEach { action ->
                if (action.iconType >= 0 && action.label.isNullOrEmpty()) {
                    LiquidCircleIconButton(
                        iconType = action.iconType,
                        tint = if (action.textColor != 0) Color(action.textColor) else textPrimary,
                        isLightTheme = isLightTheme,
                        backdrop = backdrop,
                        onClick = action.onClick,
                        size = 36.dp,
                        iconSize = 19.dp
                    )
                } else {
                    val isFilled = action.fillTint != 0
                    LiquidButton(
                        onClick = action.onClick,
                        backdrop = backdrop,
                        height = 36.dp,
                        horizontalPadding = 13.dp,
                        tint = if (isFilled) Color(action.fillTint) else Color.Unspecified,
                        surfaceColor = if (isFilled) Color.Unspecified else pillSurface
                    ) {
                        BasicText(
                            text = action.label.orEmpty(),
                            maxLines = 1,
                            style = TextStyle(
                                color = if (action.textColor != 0) Color(action.textColor)
                                else if (isFilled) Color.White else textPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (action.bold || isFilled) FontWeight.SemiBold else FontWeight.Medium
                            )
                        )
                    }
                }
            }
        }
    }
}
