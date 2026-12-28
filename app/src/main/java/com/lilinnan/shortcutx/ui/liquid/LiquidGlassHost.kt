package com.lilinnan.shortcutx.ui.liquid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
 * Action descriptor for the floating Kyant0 Liquid Glass top header buttons.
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
 * notifies Compose's LayerBackdrop draw phase (zero recomposition, 60/120fps live refraction).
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
 * Controller for MainActivity's Kyant0 Liquid Glass shell.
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
        backdropDirtyTick.intValue++
    }

    fun setTheme(light: Boolean, accent: Int) {
        isLight = light
        accentArgb = accent
        backdropDirtyTick.intValue++
    }

    fun setSelectedTab(index: Int) {
        selectedTab = index
        backdropDirtyTick.intValue++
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
 * Controller for subpage Activities (TriggerConfigActivity, ScriptEditorActivity, AppPickerActivity).
 */
class SubpageShellController internal constructor(
    initialLight: Boolean,
    initialTitle: String
) {
    internal var isLight by mutableStateOf(initialLight)
    internal var title by mutableStateOf(initialTitle)
    internal var headerActions by mutableStateOf<List<HeaderAction>>(emptyList())
    internal val backdropDirtyTick = mutableIntStateOf(0)

    fun setLightMode(light: Boolean) {
        isLight = light
        backdropDirtyTick.intValue++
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
 * Java-friendly entry point to host official Kyant0/AndroidLiquidGlass shells
 * around existing ShortcutX View hierarchies.
 */
object LiquidGlassHost {

    private val MAIN_TAB_LABELS = arrayOf("快捷键", "脚本", "日志", "设置")
    private val MAIN_TAB_ICONS = intArrayOf(
        LiquidIcon.SHORTCUT,
        LiquidIcon.SCRIPT,
        LiquidIcon.LOG,
        LiquidIcon.SETTINGS
    )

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
                MainLiquidShellContent(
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
                SubpageLiquidShellContent(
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
private fun MainLiquidShellContent(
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
    val imeThresholdPx = with(density) { 110.dp.roundToPx() }
    val imeVisible = imeBottomPx > imeThresholdPx

    LaunchedEffect(statusTopPx, navBottomPx, imeVisible) {
        // AndroidView uses Modifier.imePadding(), so pass 0 for imeBottomPx to avoid double padding.
        onInsets.onInsets(statusTopPx, navBottomPx, 0, imeVisible)
    }

    // Ensure backdrop refreshes immediately on theme or accent change (no stale cached dock tint)
    LaunchedEffect(isLight, controller.accentArgb) {
        controller.backdropDirtyTick.intValue++
    }

    // Real Kyant0 LayerBackdrop capturing the live Android View hierarchy
    val backdrop = rememberLayerBackdrop {
        // Observe draw-only dirty tick so ScrollView scrolling re-captures at 60/120fps
        val tick = controller.backdropDirtyTick.intValue
        drawRect(fallbackBg)
        if (tick >= 0) {
            drawContent()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // 1. Live scrollable View content recorded into Kyant0 LayerBackdrop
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

        // 2. Top bar with feathered fade + floating Kyant0 Liquid Glass action pills
        LiquidTopHeader(
            title = controller.title,
            isLightTheme = isLight,
            backdrop = backdrop,
            showBack = false,
            actions = controller.headerActions,
            modifier = Modifier.align(Alignment.TopCenter)
        )

        // 3. Official Kyant0/AndroidLiquidGlass draggable magnifying LiquidBottomTabs dock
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
private fun SubpageLiquidShellContent(
    controller: SubpageShellController,
    contentView: View,
    onBack: Runnable,
    onInsets: InsetsCallback
) {
    val isLight = controller.isLight
    val fallbackBg = if (isLight) Color(0xFFF5F5F7) else Color(0xFF0B0B0E)

    val density = LocalDensity.current
    val statusTopPx = WindowInsets.statusBars.getTop(density)
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeThresholdPx = with(density) { 110.dp.roundToPx() }
    val imeVisible = imeBottomPx > imeThresholdPx

    LaunchedEffect(statusTopPx, navBottomPx, imeVisible) {
        // AndroidView uses Modifier.imePadding(), so pass 0 for imeBottomPx to avoid double padding.
        onInsets.onInsets(statusTopPx, navBottomPx, 0, imeVisible)
    }

    val backdrop = rememberLayerBackdrop {
        val tick = controller.backdropDirtyTick.intValue
        drawRect(fallbackBg)
        if (tick >= 0) {
            drawContent()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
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

        LiquidTopHeader(
            title = controller.title,
            isLightTheme = isLight,
            backdrop = backdrop,
            showBack = true,
            onBack = { onBack.run() },
            actions = controller.headerActions,
            modifier = Modifier.align(Alignment.TopCenter)
        )
    }
}
