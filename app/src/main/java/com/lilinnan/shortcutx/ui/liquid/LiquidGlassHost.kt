package com.lilinnan.shortcutx.ui.liquid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.lilinnan.shortcutx.ui.ThemeManager

/**
 * Action descriptor for TopAppBar buttons (Material 3 style).
 */
data class HeaderAction @JvmOverloads constructor(
    val label: String?,
    val iconType: Int = -1,
    val textColor: Int = 0,
    val fillTint: Int = 0,
    val bold: Boolean = false,
    val onClick: () -> Unit
) {
    companion object {
        @JvmStatic
        fun text(label: String, textColor: Int, bold: Boolean, onClick: Runnable): HeaderAction =
            HeaderAction(label = label, textColor = textColor, bold = bold, onClick = { onClick.run() })

        @JvmStatic
        fun primary(label: String, fillTint: Int, onClick: Runnable): HeaderAction =
            HeaderAction(label = label, textColor = 0xFFFFFFFF.toInt(), fillTint = fillTint, bold = true, onClick = { onClick.run() })

        @JvmStatic
        fun icon(iconType: Int, tintColor: Int, onClick: Runnable): HeaderAction =
            HeaderAction(label = null, iconType = iconType, textColor = tintColor, onClick = { onClick.run() })
    }
}

fun interface InsetsCallback {
    fun onInsets(statusBarTopPx: Int, navBarBottomPx: Int, imeBottomPx: Int, imeVisible: Boolean)
}

fun interface TabSelectedCallback {
    fun onTabSelected(index: Int)
}

/**
 * Wraps an Android View tree so every scroll / invalidation of any descendant
 * notifies Compose's LayerBackdrop draw phase (60/120fps live refraction behind LiquidBottomTabs).
 */
private class BackdropCaptureFrameLayout(
    context: Context,
    private val onContentDirty: () -> Unit
) : FrameLayout(context) {

    private var inDispatchDraw = false
    private var dirtyPosted = false
    private val notifyRunnable = Runnable {
        dirtyPosted = false
        onContentDirty()
    }

    override fun dispatchDraw(canvas: Canvas) {
        inDispatchDraw = true
        try {
            super.dispatchDraw(canvas)
        } finally {
            inDispatchDraw = false
        }
    }

    @Deprecated("Overrides deprecated ViewGroup method")
    @Suppress("DEPRECATION")
    override fun invalidateChildInParent(location: IntArray?, dirty: Rect?): ViewParent? {
        notifyDirtyIfIdle()
        return super.invalidateChildInParent(location, dirty)
    }

    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        notifyDirtyIfIdle()
    }

    private fun notifyDirtyIfIdle() {
        if (!inDispatchDraw && !dirtyPosted) {
            dirtyPosted = true
            postOnAnimation(notifyRunnable)
        }
    }
}

/**
 * Controller for MainActivity's Material 3 shell + Kyant0 Liquid Glass bottom dock.
 */
class MainShellController internal constructor(
    initialLight: Boolean,
    initialTab: Int,
    initialTitle: String,
    initialAccentArgb: Int
) {
    internal var isLight by mutableStateOf(initialLight)
    internal var selectedTab by mutableIntStateOf(initialTab)
    internal var title by mutableStateOf(initialTitle)
    internal var accentArgb by mutableIntStateOf(initialAccentArgb)
    internal var headerActions by mutableStateOf<List<HeaderAction>>(emptyList())
    internal val backdropDirtyTick = mutableIntStateOf(0)

    fun setLightMode(light: Boolean) {
        isLight = light
        accentArgb = ThemeManager.accent(light)
        backdropDirtyTick.intValue++
    }

    fun setAccentColor(argb: Int) {
        accentArgb = argb
    }

    fun setTheme(light: Boolean, accent: Int) {
        isLight = light
        accentArgb = accent
        backdropDirtyTick.intValue++
    }

    fun setSelectedTab(index: Int) {
        selectedTab = index
    }

    fun setTitle(text: String) {
        title = text
    }

    fun setHeaderActions(actions: List<HeaderAction>) {
        headerActions = actions.toList()
    }

    fun notifyContentChanged() {
        backdropDirtyTick.intValue++
    }
}

/**
 * Controller for subpage Activities (TriggerConfigActivity, ScriptEditorActivity, SettingsDetailActivity, AppPickerActivity).
 */
class SubpageShellController internal constructor(
    initialLight: Boolean,
    initialTitle: String
) {
    internal var isLight by mutableStateOf(initialLight)
    internal var title by mutableStateOf(initialTitle)
    internal var headerActions by mutableStateOf<List<HeaderAction>>(emptyList())

    fun setLightMode(light: Boolean) {
        isLight = light
    }

    fun setTitle(text: String) {
        title = text
    }

    fun setHeaderActions(actions: List<HeaderAction>) {
        headerActions = actions.toList()
    }

    fun notifyContentChanged() {
        // No-op in flat Material 3 shell
    }
}

/**
 * Java-friendly Material 3 shell host wrapping ShortcutX View hierarchies.
 */
object LiquidGlassHost {

    private val MAIN_TAB_LABELS = arrayOf("快捷键", "脚本", "日志", "设置")

    @JvmStatic
    fun attachMainShell(
        activity: ComponentActivity,
        contentView: View,
        initialLight: Boolean,
        initialTab: Int,
        onTabSelected: TabSelectedCallback,
        onInsets: InsetsCallback
    ): MainShellController {
        val controller = MainShellController(
            initialLight = initialLight,
            initialTab = initialTab,
            initialTitle = MAIN_TAB_LABELS.getOrElse(initialTab) { MAIN_TAB_LABELS[0] },
            initialAccentArgb = ThemeManager.accent(activity, initialLight)
        )
        val composeView = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                MaterialMainShell(
                    controller = controller,
                    contentView = contentView,
                    onTabSelected = onTabSelected,
                    onInsets = onInsets
                )
            }
        }
        activity.setContentView(composeView)
        return controller
    }

    @JvmStatic
    fun attachSubpageShell(
        activity: ComponentActivity,
        contentView: View,
        initialLight: Boolean,
        initialTitle: String,
        onBack: Runnable,
        onInsets: InsetsCallback
    ): SubpageShellController {
        val controller = SubpageShellController(
            initialLight = initialLight,
            initialTitle = initialTitle
        )
        val composeView = ComposeView(activity).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                MaterialSubpageShell(
                    controller = controller,
                    contentView = contentView,
                    onBack = onBack,
                    onInsets = onInsets
                )
            }
        }
        activity.setContentView(composeView)
        return controller
    }
}

@Composable
private fun MaterialTopBar(
    title: String,
    isLight: Boolean,
    accentArgb: Int,
    showBack: Boolean,
    onBack: (() -> Unit)? = null,
    actions: List<HeaderAction>
) {
    val bg = Color(ThemeManager.surface(isLight))
    val titleColor = Color(ThemeManager.textPrimary(isLight))
    val dividerColor = Color(ThemeManager.outlineVariant(isLight))
    val chipFill = Color(ThemeManager.surfaceContainer(isLight))
    val accent = Color(accentArgb)
    val onAccent = Color(ThemeManager.onAccent(isLight))

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showBack && onBack != null) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(chipFill)
                        .clickable { onBack() },
                    contentAlignment = Alignment.Center
                ) {
                    LiquidVectorIcon(
                        type = LiquidIcon.BACK,
                        tint = titleColor,
                        filled = false,
                        size = 20.dp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
            }

            BasicText(
                text = title,
                style = TextStyle(
                    color = titleColor,
                    fontSize = if (showBack) 19.sp else 22.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.2).sp
                ),
                modifier = Modifier.weight(1f)
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (act in actions) {
                    val isPrimary = act.fillTint != 0
                    val pillBg = if (isPrimary) Color(act.fillTint) else chipFill
                    val fg = if (isPrimary) onAccent else (if (act.textColor != 0) Color(act.textColor) else accent)
                    if (act.label != null) {
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(pillBg)
                                .clickable { act.onClick() }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            BasicText(
                                text = act.label,
                                style = TextStyle(
                                    color = fg,
                                    fontSize = 13.sp,
                                    fontWeight = if (act.bold || isPrimary) FontWeight.SemiBold else FontWeight.Medium
                                )
                            )
                        }
                    } else if (act.iconType >= 0) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(pillBg)
                                .clickable { act.onClick() },
                            contentAlignment = Alignment.Center
                        ) {
                            LiquidVectorIcon(
                                type = act.iconType,
                                tint = fg,
                                filled = false,
                                size = 19.dp
                            )
                        }
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.75.dp)
                .background(dividerColor)
        )
    }
}

@Composable
private fun MaterialMainShell(
    controller: MainShellController,
    contentView: View,
    onTabSelected: TabSelectedCallback,
    onInsets: InsetsCallback
) {
    val isLight = controller.isLight
    val fallbackBg = if (isLight) Color(0xFFF5F5F7) else Color(0xFF0B0B0E)
    val accentColor = Color(controller.accentArgb)
    val idleContentColor = if (isLight) Color(0xFF6B707B) else Color(0xFF8A8A94)

    val density = LocalDensity.current
    val statusTopPx = WindowInsets.statusBars.getTop(density)
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > with(density) { 110.dp.roundToPx() }

    LaunchedEffect(statusTopPx, navBottomPx, imeVisible) {
        // Full-screen Box root so layerBackdrop & LiquidBottomTabs share exact (0,0) coordinates
        onInsets.onInsets(statusTopPx, navBottomPx, 0, imeVisible)
    }

    LaunchedEffect(isLight, controller.accentArgb, controller.selectedTab) {
        controller.backdropDirtyTick.intValue++
    }

    val backdrop = rememberLayerBackdrop {
        val tick = controller.backdropDirtyTick.intValue
        drawRect(fallbackBg)
        if (tick >= 0) {
            drawContent()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
    ) {
        // 1. Full-screen scrollable Android View content captured into Kyant0 LayerBackdrop
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .layerBackdrop(backdrop),
            factory = { ctx ->
                (contentView.parent as? ViewGroup)?.removeView(contentView)
                BackdropCaptureFrameLayout(ctx) {
                    controller.backdropDirtyTick.intValue++
                }.apply {
                    addView(
                        contentView,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                }
            }
        )

        // 2. Crisp Material 3 TopAppBar anchored at top
        Box(modifier = Modifier.align(Alignment.TopCenter)) {
            MaterialTopBar(
                title = controller.title,
                isLight = isLight,
                accentArgb = controller.accentArgb,
                showBack = false,
                actions = controller.headerActions
            )
        }

        // 3. Floating Kyant0 Liquid Glass draggable magnifying bottom tab dock
        if (!imeVisible) {
            val tabLabels = arrayOf("快捷键", "脚本", "日志", "设置")
            val tabIcons = intArrayOf(
                LiquidIcon.SHORTCUT,
                LiquidIcon.SCRIPT,
                LiquidIcon.LOG,
                LiquidIcon.SETTINGS
            )
            LiquidBottomTabs(
                selectedTabIndex = { controller.selectedTab },
                onTabSelected = { idx ->
                    if (controller.selectedTab != idx) {
                        controller.selectedTab = idx
                    }
                    onTabSelected.onTabSelected(idx)
                },
                backdrop = backdrop,
                tabsCount = tabLabels.size,
                isLightTheme = isLight,
                accentColor = accentColor,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .fillMaxWidth()
            ) {
                for (i in tabLabels.indices) {
                    val selected = controller.selectedTab == i
                    val tint = if (selected) accentColor else idleContentColor
                    LiquidBottomTab(
                        onClick = {
                            if (controller.selectedTab != i) {
                                controller.selectedTab = i
                                onTabSelected.onTabSelected(i)
                            }
                        }
                    ) {
                        LiquidVectorIcon(
                            type = tabIcons[i],
                            tint = tint,
                            filled = selected,
                            size = 21.dp
                        )
                        BasicText(
                            text = tabLabels[i],
                            style = TextStyle(
                                color = tint,
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MaterialSubpageShell(
    controller: SubpageShellController,
    contentView: View,
    onBack: Runnable,
    onInsets: InsetsCallback
) {
    val isLight = controller.isLight
    val density = LocalDensity.current
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > with(density) { 110.dp.roundToPx() }

    LaunchedEffect(navBottomPx, imeVisible) {
        onInsets.onInsets(0, navBottomPx, 0, imeVisible)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(ThemeManager.surface(isLight)))
            .imePadding()
    ) {
        MaterialTopBar(
            title = controller.title,
            isLight = isLight,
            accentArgb = ThemeManager.accent(isLight),
            showBack = true,
            onBack = { onBack.run() },
            actions = controller.headerActions
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    (contentView.parent as? ViewGroup)?.removeView(contentView)
                    FrameLayout(ctx).apply {
                        addView(
                            contentView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                }
            )
        }
    }
}
