package io.github.odomu.honorduo.hook

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.odomu.honorduo.model.Prefs
import io.github.odomu.honorduo.model.TrioAppearance
import io.github.odomu.honorduo.model.TrioConfig
import io.github.odomu.honorduo.model.TrioState
import java.lang.ref.WeakReference
import java.util.ArrayList

/**
 * Manages low-level hooks on MagicOS SystemUI status-bar host views and containers.
 *
 * Responsibilities:
 * - Intercepts `HwSystemIcons` lifecycle (inflation, layout passes, capsule avoidance, detaching).
 * - Intercepts `HwStatusBarBatteryView` updates and lifecycle to coordinate glyph mounting.
 * - Suppresses native icons via `View.setFlags` visibility enforcement.
 * - Hooks `HwStatusbarContents` and `HwStatusBarClock` to extract system typeface and clock views.
 * - Listens for tint changes across status-bar containers to refresh glyph and clock colors.
 */
internal object SystemBarHook {

    /** Only visibility-related setFlags writes need the suppression pass. */
    private const val VISIBILITY_FLAGS = 0x0000000C

    /** CommandQueue 回调实现类（HonorDuo 7489aa8 同款hook点）。 */
    private const val TRANSIENT_CALLBACK =
        "com.android.systemui.statusbar.data.repository.StatusBarModePerDisplayRepositoryImpl\$commandQueueCallback\$1"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var transientDisplayId = -1

    /**
     * 横屏轻扫会把状态栏短暂亮出来（CommandQueue.showTransient），不走面板展开路径，
     * 时钟恢复不到——dispatch 之后补放一次恢复。只保留 displayId 基本类型，
     * 不持有 View、不注册重复定时器。
     */
    private val restoreTransientClock = Runnable {
        val a = TrioConfig.appearance()
        if (a.enabled) {
            val contents = StatusBarIconManager.contentsViewGroup
            if (contents?.display?.displayId == transientDisplayId) {
                val clock = contents.findViewById<View>(StatusBarIconManager.clockId) as? TextView
                if (clock != null) {
                    BarClockManager.noteNativeClock(clock)
                    BarClockManager.sync(a)
                }
            }
        }
    }

    private class PrivacyChipState(view: View) {
        val view = WeakReference(view)
        var hiddenVisibility: Int? = null
    }
    private val privacyChips = ArrayList<PrivacyChipState>()

    /**
     * Installs all status bar view and container hooks into the target ClassLoader.
     *
     * @param module Active Xposed module instance used to register hooks.
     * @param cl SystemUI ClassLoader containing target view classes.
     * @return Total count of successfully installed hooks.
     */
    fun install(module: XposedModule, cl: ClassLoader): Int {
        var hooked = 0
        hooked += hookRow(module, cl)
        hooked += hookBattery(module, cl)
        hooked += hookVisibility(module)
        hooked += hookContents(module, cl)
        hooked += hookClockFace(module, cl)
        hooked += hookTint(module, cl)
        hooked += hookPrivacyChip(module, cl)
        hooked += hookTransientStatusBar(module, cl)
        return hooked
    }

    /**
     * Hooks `HwSystemIcons` container methods to manage module view lifecycle and capsule collision.
     */
    private fun hookRow(module: XposedModule, cl: ClassLoader): Int {
        val rowClass = Refl.cls("com.android.systemui.statusbar.HwSystemIcons", cl) ?: return 0
        var n = 0

        // Intercept container inflation to register the row with StatusBarRowManager.
        n += TrioHooks.hook(module, Refl.method(rowClass, "onFinishInflate"), "honorduo-row-inflate") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                StatusBarRowManager.register(self)
            }
            result
        }

        // Intercept layout passes to synchronize custom components and check capsule encroachment.
        n += TrioHooks.hook(
            module, Refl.method(
                rowClass, "onLayout",
                Boolean::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ),
            "honorduo-row-layout",
        ) { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                val row = StatusBarRowManager.find(self)
                if (row != null) {
                    StatusBarRowManager.requestSync(row)
                }
                StatusBarRowManager.checkCapsuleAvoidance(self)
                // Capsule-no-scale fallback for animation-less scale paths; the main
                // restore path is CapsuleScaleHook riding the system's own spring.
                if (TrioConfig.appearance().capsuleNoScale) {
                    runCatching { CapsuleScaleHook.resetSubtreeScale(self) }
                }
            }
            result
        }

        // Intercept icon alpha updates triggered by SystemUI animation controllers.
        n += TrioHooks.hook(module, TrioHooks.methodNamed(rowClass, "updateIconsAlpha", 0), "honorduo-update-icons-alpha") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                StatusBarRowManager.checkCapsuleAvoidance(self)
                StatusBarRowManager.restoreIconAlpha(self)
            }
            result
        }

        // Intercept the fixed icon width to drop the fixed horizontal padding,
        // letting the row pack its icons closer ("compact row").
        //
        // 顺序：先按老签名 0 参数找（只有老 ROM 才有），再按 OS10/OS11 实际的
        // `static int initIconWidth(ViewGroup,int)` 找。两代这一处签名一致，所以
        // 两代的集合相同，判定只影响日志里试过的清单。
        val compactSigs = arrayOf(
            TrioHooks.sigArity(rowClass, "initIconWidth", 0),
            TrioHooks.sig(rowClass, "initIconWidth", ViewGroup::class.java, Int::class.java),
        )
        n += TrioHooks.hookGen(
            module,
            "honorduo-compact-row",
            compactSigs,
            compactSigs,
        ) { chain ->
            val result = chain.proceed()
            if (!TrioConfig.appearance().trioCompactRow) {
                result
            } else {
                val orig = (result as? Number)?.toInt() ?: 0
                if (orig <= 0) {
                    result
                } else {
                    // 静态版没有 this：容器（参数 0）的父级就是 HwSystemIcons 本身，
                    // 老版仍从 thisObject 取，两条路径读到的是同一个实例。
                    val host = chain.thisObject as? View
                        ?: runCatching { (chain.getArg(0) as? View)?.parent as? View }.getOrNull()
                    val pad = host?.let { h ->
                        Refl.field(h.javaClass, "mIconHorizontalPadding")
                            ?.let { f -> (Refl.get(f, h) as? Number)?.toInt()?.times(2) }
                    } ?: 0
                    // Floor at 60% of the original width so the host layout survives.
                    (orig - pad).coerceAtLeast(orig * 3 / 5)
                }
            }
        }

        // Intercept dynamic capsule area notification boundaries (5-arg overload).
        n += TrioHooks.hook(module, TrioHooks.methodNamed(rowClass, "setCapsuleArea", 5), "honorduo-capsule-area") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                val isShown = chain.getArg(1) as? Boolean ?: false
                val right = (chain.getArg(2) as? Number)?.toInt() ?: 0
                StatusBarRowManager.handleCapsuleAvoidance(self, isShown, right)
            }
            result
        }

        // Intercept dynamic capsule area notification boundaries (6-arg overload).
        //
        // 6 参数版本从来没有出现在 `HwSystemIcons`（OS10/OS11 都是 5 参数）：它是两个
        // 避让控制器的入口，参数是 (left, right, operateWidth, batteryNeedHideWidth,
        // isRtl, isNeedDuration)。这里先保留老探测顺序，再按报告改挂控制器。
        val capsuleAvoidHooker: XposedInterface.Hooker = { chain ->
            val result = chain.proceed()
            runCatching {
                val left = (chain.getArg(0) as? Number)?.toInt() ?: 0
                val right = (chain.getArg(1) as? Number)?.toInt() ?: 0
                val row = StatusBarRowManager.firstRowView() ?: return@runCatching
                StatusBarRowManager.handleCapsuleAvoidance(row, right > left && right > 0, right)
            }
            result
        }
        // 按代分开：11 只试 HwSystemIcons 的 6 参数（老探测），10 只试两个避让控制器
        // （真机日志已命中前者）。UNKNOWN 仍是「行类 → 控制器 A → 控制器 B」的旧顺序。
        val rowCapsuleSig = TrioHooks.sigArity(rowClass, "setCapsuleArea", 6).apply {
            // 老 ROM 上若真有 6 参数版，参数语义仍是 (left, isShown, right, …)。
            own = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val self = chain.thisObject
                if (self is ViewGroup) {
                    val isShown = chain.getArg(1) as? Boolean ?: false
                    val right = (chain.getArg(2) as? Number)?.toInt() ?: 0
                    StatusBarRowManager.handleCapsuleAvoidance(self, isShown, right)
                }
                result
            }
        }
        val avoidOne = TrioHooks.sigArity(
            Refl.cls("com.android.systemui.statusbar.phone.HnStatusBarIconAvoidCapsuleAnimController", cl),
            "setCapsuleArea",
            6,
        ).apply { own = capsuleAvoidHooker }
        val avoidTwo = TrioHooks.sigArity(
            Refl.cls("com.android.systemui.statusbar.phone.HnKeyguardStatusIconAvoidController", cl),
            "setCapsuleArea",
            6,
        ).apply { own = capsuleAvoidHooker }
        n += TrioHooks.hookGen(
            module,
            "honorduo-capsule-area-6",
            arrayOf(rowCapsuleSig),
            arrayOf(avoidOne, avoidTwo, rowCapsuleSig),
        ) { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                val isShown = chain.getArg(1) as? Boolean ?: false
                val right = (chain.getArg(2) as? Number)?.toInt() ?: 0
                StatusBarRowManager.handleCapsuleAvoidance(self, isShown, right)
            }
            result
        }

        // Intercept window attachment to track live container instances.
        n += TrioHooks.hook(module, Refl.method(rowClass, "onAttachedToWindow"), "honorduo-row-attach") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                StatusBarRowManager.register(self)
                // 生效范围需要一个 Context 才能监听锁屏；行挂上窗口就是最早的稳定时机。
                ScopeTracker.start(self.context)
            }
            result
        }

        // Intercept window detachment to clean up registered rows and prevent leaks.
        n += TrioHooks.hook(module, Refl.method(rowClass, "onDetachedFromWindow"), "honorduo-row-detach") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                StatusBarRowManager.drop(self)
            }
            result
        }

        return n
    }

    /**
     * Hooks native battery view updates to sync battery state and hide the stock icon when requested.
     */
    private fun hookBattery(module: XposedModule, cl: ClassLoader): Int {
        val battery = Refl.cls("com.android.systemui.battery.HwStatusBarBatteryView", cl) ?: return 0
        var n = 0

        // Intercept stock battery update events to sync glyph state and hide stock icon.
        n += TrioHooks.hook(module, Refl.method(battery, "onBatteryUpdate"), "honorduo-battery-update") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is View) {
                // 熄屏（含 AOD）期间宿主自己会把电池重挂到息屏容器：这里既不隐藏、
                // 也不刷新行、更不重绘状态栏，否则 AOD 电量图标会再次被藏掉，
                // 且每次电量更新都白白触发一轮全量重绘（后台功耗）。
                // 用户关掉「息屏时使用原生状态栏」后息屏也是本模块在画，照常走。
                if (ScreenStateTracker.isScreenOn || !TrioConfig.appearance().aodNativeBar) {
                    if (StatusBarIconManager.isOwned(self.id, TrioConfig.appearance())) {
                        StatusBarIconManager.hide(self)
                    }
                    val row = StatusBarRowManager.rowOfBattery(self)
                    if (row != null) {
                        StatusBarRowManager.syncRow(row, false)
                    }
                    TrioHooks.invalidateHosts()
                } else {
                    // 熄屏交接后的充电/电量变化：这颗电池此刻归宿主，任何一方把它
                    // 藏起来都没有下一帧来接，所以顺手确认它是可见的。
                    StatusBarIconManager.release(self)
                }
            }
            result
        }

        // Intercept battery view inflation to obtain a valid Context and start screen state tracking.
        n += TrioHooks.hook(module, Refl.method(battery, "onFinishInflate"), "honorduo-battery-inflate") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is View) {
                TrioState.attachContext(self.context)
                TrioHooks.ensureScreenStateTracker(self.context)
            }
            result
        }

        return n
    }

    /**
     * Enforces visibility suppression on stock icons via View.setFlags interception.
     */
    private fun hookVisibility(module: XposedModule): Int {
        val method = Refl.method(
            View::class.java, "setFlags",
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
        ) ?: return 0
        return TrioHooks.hook(module, method, "honorduo-visibility") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            val mask = (chain.getArg(1) as? Number)?.toInt() ?: 0
            if (self is View && (mask and VISIBILITY_FLAGS) != 0) {
                StatusBarIconManager.enforceSuppression(self)
            }
            result
        }
    }

    /**
     * Hooks `HwStatusbarContents` window attachment to monitor parent status-bar container.
     */
    private fun hookContents(module: XposedModule, cl: ClassLoader): Int {
        val contents = Refl.cls("com.android.systemui.statusbar.HwStatusbarContents", cl) ?: return 0
        return TrioHooks.hook(module, Refl.method(contents, "onAttachedToWindow"), "honorduo-contents-attach") { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is ViewGroup) {
                StatusBarIconManager.contents = WeakReference(self)
                StatusBarIconManager.applyIconVisibility(TrioConfig.appearance())
            }
            result
        }
    }

    /**
     * 接管 `HwStatusBarClock` 自己的 measure/draw，并沿用它的系统字面。
     *
     * 时钟 View 不再被替换：本模块只在它的 `onMeasure`/`onDraw` 里就地绘制日期、
     * 星期、农历与天气，时间串仍取宿主自己的文本（HonorDuo 798782b 路线）。
     */
    private fun hookClockFace(module: XposedModule, cl: ClassLoader): Int {
        val candidates = arrayOf(
            "com.android.systemui.time.HwStatusBarClock",
            "com.android.systemui.time.HnStatusBarClock",
            "com.android.systemui.statusbar.phone.HnStatusBarClock",
            "com.android.systemui.statusbar.views.HwStatusBarClock",
            "com.android.systemui.statusbar.policy.Clock",
        )
        val clock = candidates.firstNotNullOfOrNull { Refl.cls(it, cl) } ?: return 0
        return BarClockManager.install(module, clock)
    }

    /**
     * Hooks tint refresh calls to invalidate custom components when system switches dark/light mode.
     */
    private fun hookTint(module: XposedModule, cl: ClassLoader): Int {
        var hooked = 0
        val contents = Refl.cls("com.android.systemui.statusbar.HwStatusbarContents", cl)
        if (contents != null) {
            val refreshMethod = Refl.method(contents, "refreshTint")
            if (refreshMethod != null) {
                hooked += TrioHooks.hook(module, refreshMethod, "honorduo-contents-tint") { chain ->
                    val result = chain.proceed()
                    TrioHooks.invalidateForTint()
                    result
                }
            }
        }
        val cluster = Refl.cls("com.android.systemui.statusbar.SignalClusterView", cl)
        if (cluster != null) {
            val method = Refl.method(
                cluster, "onDarkChanged",
                ArrayList::class.java, Float::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
            )
            if (method != null) {
                hooked += TrioHooks.hook(module, method, "honorduo-tint") { chain ->
                    val result = chain.proceed()
                    TrioHooks.invalidateForTint()
                    result
                }
            }
        }
        return hooked
    }

    /**
     * 按当前面板 / 锁屏状态重算「模块生效范围」，决定整行是否让位给宿主。
     *
     * 只在状态跳变时调用（面板切换、锁屏开合、启动兜底），不是每帧 —— 里面会做一次
     * 逐行 sync，跑在每次下拉动画上就会把下拉拖卡。
     */
    fun updateEffectiveScopeState() {
        ScopeTracker.refreshKeyguard()
        val a = TrioConfig.appearance()
        val scope = a.effectiveScope
        val excluded = a.enabled && scope != Prefs.SCOPE_ALL && (
            ((scope and Prefs.SCOPE_BIT_CC) != 0 && ScopeTracker.controlCenterActive) ||
                ((scope and Prefs.SCOPE_BIT_SHADE) != 0 && ScopeTracker.shadeActive) ||
                ((scope and Prefs.SCOPE_BIT_KEYGUARD) != 0 && ScopeTracker.lockscreenActive)
            )
        StatusBarRowManager.setSuppressed(excluded)
    }

    /**
     * Hooks `HwNotchStatusBar.togglePrivacyChip` to hide the green camera/mic
     * indicator when the user asked for it.
     */
    private fun hookPrivacyChip(module: XposedModule, cl: ClassLoader): Int {
        val bar = Refl.cls("com.android.systemui.statusbar.phone.HwNotchStatusBar", cl) ?: return 0
        val toggle = TrioHooks.methodNamed(bar, "togglePrivacyChip", 2) ?: return 0
        return TrioHooks.hook(module, toggle, "honorduo-privacy-chip") { chain ->
            chain.proceed()
            val chip = chain.getArg(0) as? View
            val show = chain.getArg(1) as? Boolean ?: false
            if (chip != null) updatePrivacyChip(chip, show)
            null
        }
    }

    /** Records only live show events; release our visibility before the host reuses a chip. */
    private fun updatePrivacyChip(chip: View, show: Boolean) {
        for (i in privacyChips.indices.reversed()) {
            val state = privacyChips[i]
            val view = state.view.get()
            if (view == null) {
                privacyChips.removeAt(i)
            } else if (view === chip) {
                if (show) {
                    setPrivacyChipHidden(state, chip, TrioConfig.appearance().hidePrivacyChip)
                } else {
                    setPrivacyChipHidden(state, chip, false)
                    privacyChips.removeAt(i)
                }
                return
            }
        }
        if (show) {
            val state = PrivacyChipState(chip)
            privacyChips.add(state)
            setPrivacyChipHidden(state, chip, TrioConfig.appearance().hidePrivacyChip)
        }
    }

    /** Applies settings to all shown chip instances, including master-switch hand-back. */
    fun applyPrivacyChipVisibility(a: TrioAppearance) {
        for (i in privacyChips.indices.reversed()) {
            val state = privacyChips[i]
            val chip = state.view.get()
            if (chip == null) privacyChips.removeAt(i)
            else setPrivacyChipHidden(state, chip, a.hidePrivacyChip)
        }
    }

    private fun setPrivacyChipHidden(state: PrivacyChipState, chip: View, hide: Boolean) {
        if (hide) {
            if (chip.visibility != View.GONE) {
                if (state.hiddenVisibility == null) state.hiddenVisibility = chip.visibility
                chip.visibility = View.GONE
            }
        } else {
            val previous = state.hiddenVisibility ?: return
            state.hiddenVisibility = null
            if (chip.visibility == View.GONE) chip.visibility = previous
        }
    }

    /**
     * 横屏轻扫（CommandQueue.showTransient）会把状态栏短暂亮出来而不展开面板，
     * 这条路径到不了时钟恢复逻辑，角落会一直空着。在 repository dispatch 之后
     * 补放一次恢复。（移植自 HonorDuo 7489aa8）
     */
    private fun hookTransientStatusBar(module: XposedModule, cl: ClassLoader): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0
        val callback = Refl.cls(TRANSIENT_CALLBACK, cl) ?: return 0
        val displayField = Refl.field(callback, "\$thisDisplayId") ?: return 0
        val showTransient = TrioHooks.methodNamed(callback, "showTransient", 3) ?: return 0
        return TrioHooks.hook(module, showTransient, "honorduo-transient-status-bar") { chain ->
            val result = chain.proceed()
            val displayId = (chain.getArg(0) as? Number)?.toInt()
            val types = (chain.getArg(1) as? Number)?.toInt() ?: 0
            val targetDisplay = (Refl.get(displayField, chain.thisObject) as? Number)?.toInt()
            if (displayId != null && displayId == targetDisplay &&
                (types and WindowInsets.Type.statusBars()) != 0
            ) {
                transientDisplayId = displayId
                mainHandler.removeCallbacks(restoreTransientClock)
                mainHandler.post(restoreTransientClock)
            }
            result
        }
    }
}
