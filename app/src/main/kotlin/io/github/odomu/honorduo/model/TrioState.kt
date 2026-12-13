/*
 * Copyright (C) 2026 yixing233 and HyperDuo contributors
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.model

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.roundToInt
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.view.View
import android.widget.ImageView
import androidx.core.content.ContextCompat
import io.github.odomu.honorduo.hook.BatteryPresence
import io.github.odomu.honorduo.hook.ClockTicker
import io.github.odomu.honorduo.hook.FpsTicker
import io.github.odomu.honorduo.hook.HookReport
import io.github.odomu.honorduo.hook.Refl
import io.github.odomu.honorduo.hook.ScreenStateTracker
import io.github.odomu.honorduo.hook.TrioHooks
import io.github.odomu.honorduo.hook.WifiPresence
import io.github.odomu.honorduo.hook.WeatherManager
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Snapshot of everything the trio glyph needs: battery level and charge state,
 * the Wi-Fi and mobile signal levels, and the ink MagicOS is drawing the status
 * bar icons in.
 *
 * Every reading comes from a public field or method of the host, so nothing
 * here guesses:
 *
 * - battery state from `HwBatteryManager`, the singleton
 *   `HwStatusBarBatteryView.onBatteryUpdate` itself reads, so the glyph and the
 *   native battery artwork can never disagree;
 * - ink from the battery's border view (`BatteryTintView.mDefaultColor`), which is
 *   the colour `HwStatusbarContents.refreshTint` last handed to the native
 *   battery and therefore the colour the user is looking at;
 * - Wi-Fi and mobile levels from the two `setIconForView` entry points, the one
 *   call every signal icon on this ROM goes through;
 * - per-SIM levels from telephony, because the icons name no SIM.
 */
internal class TrioState(val host: View) {

    @JvmField
    var level = -1

    @JvmField
    var charging = false

    @JvmField
    var quickCharging = false

    @JvmField
    var low = false

    @JvmField
    var powerSave = false

    /** The ink this host's glyph is drawn with, resolved in [refresh]. */
    @JvmField
    var ink = 0

    /** 第一次绘制是否已经记过日志（每行一次）。 */
    private var inkDrawn = false

    @JvmField
    var wifiLevel = -1

    /**
     * The Wi-Fi level on the five-tier scale the reference glyph draws: 1..5 while
     * connected, -1 otherwise. [wifiLevel] keeps the 0..4 system scale.
     */
    @JvmField
    var wifiLevel5 = -1

    /** The Wi-Fi generation (`WifiInfo.getWifiStandard`), or 0 when unknown. */
    @JvmField
    var wifiStandard = 0

    /** Bluetooth earbud battery 0..100, or -1 when off / disconnected / unknown. */
    @JvmField
    var btBatteryLevel = -1

    /** Wi-Fi traffic direction flags from the TrafficStats delta sampler. */
    @JvmField
    var wifiTrafficUp = false

    @JvmField
    var wifiTrafficDown = false

    @JvmField
    var mobileLevel = -1

    @JvmField
    var wifiPresent = true

    @JvmField
    var mobileType = ""

    /** Pull-down morph progress, 0 collapsed .. 1 expanded; see [Prefs.KEY_TRIO_MORPH]. */
    @JvmField
    var morphFraction = 0f

    /** Per-card types by slot, each falling back to [mobileType] when empty. */
    @JvmField
    var slotTypes: Array<String> = arrayOf("", "")

    /** Per-SIM levels by slot; a fresh array each refresh, never mutated in place. */
    @JvmField
    var slotLevels = intArrayOf(-1, -1)

    /** How many of [slotLevels] carry a reading. */
    @JvmField
    var sims = 0

    /**
     * Re-reads every status value from the host. Cheap enough to call in onDraw.
     */
    fun refresh() {
        ensureHostFields(host.javaClass)
        ensureManager(host.javaClass.classLoader)

        val manager = manager()
        if (manager != null && mgrLevel != null) {
            level = Refl.getInt(mgrLevel, manager, level)
            // mIsCharging 在部分 MagicOS 版本上只在插入后的充电提示窗口里为真，
            // 5 秒后回落为 false，导致胶囊里的充电闪电随之消失；用电池广播的
            // 「已接电/充电中/已充满」兜住，充电件就能一直画到拔线为止。
            charging = Refl.getBool(mgrCharging, manager, charging) || sChargingAttached
            powerSave = Refl.getBool(mgrPowerSave, manager, powerSave)
            quickCharging = Refl.getBool(mgrQuick, manager, false) ||
                    Refl.getBool(mgrSuperQuick, manager, false) ||
                    Refl.getBool(mgrTurbo, manager, false)
        } else {
            level = Refl.getInt(hostLevel, host, level)
            charging = Refl.getBool(hostCharging, host, charging) || sChargingAttached
            powerSave = Refl.getBool(hostPowerSave, host, powerSave)
        }
        low = level >= 0 && level <= TrioConfig.appearance().lowThreshold
        sLastLevel = level
        sLastCharging = charging
        sLastQuick = quickCharging
        sLastPowerSave = powerSave

        resolvePending(resourcesOf(host))

        // 卡状态与信号由主线程的 2 秒采样器和卡状态广播更新；refresh 只读已发布的
        // 数组，onDraw 里不做 SubscriptionManager / getSimState / 反射调用。

        wifiLevel = sWifiLevel
        wifiLevel5 = sWifiLevel5
        wifiStandard = sWifiStandard
        // 只有排布页放下正方环组件、且勾了至少一种画法（弧线/数字）时才需要这个电量。
        val btUsed = TrioConfig.get().let { s ->
            s.ringZones.any { it.contains(Prefs.PART_BT_BATTERY) } &&
                (s.trioBtBattery and Prefs.TRIO_BT_MASK) != 0
        }
        btBatteryLevel = if (btUsed) sBtBatteryLevel else -1
        wifiTrafficUp = sWifiTrafficUp
        wifiTrafficDown = sWifiTrafficDown
        mobileLevel = sMobileLevel
        // 在位的卡全部停用：总信号不再沿用停用前的旧读数，按 0（整排轨道色）显示。
        if (sSlotPolled) {
            var anyPresent = false
            var anyEnabled = false
            for (i in 0 until SIM_SLOTS) {
                if (sSlotPresent.getOrNull(i) == true) {
                    anyPresent = true
                    if (sSlotDisabled.getOrNull(i) != true) anyEnabled = true
                }
            }
            if (anyPresent && !anyEnabled) mobileLevel = 0
        }
        wifiPresent = sWifiPresent
        // 制式以电话读数（含关 5G 后的全局降级）为准。图标名会把「5G 可用」
        // 直接报成 5G，关掉 5G 后也不回落——之前一直显示 5G 的真正原因。
        // 只有该卡没有任何电话读数时才退回图标名。飞行模式/无服务时无论旧读数
        // 是什么都显示 X，避免把上一秒的 5G 留在状态栏里。
        val radioType = sSlotTypes.getOrNull(if (sDataSlot in 0 until SIM_SLOTS) sDataSlot else 0)
            ?.takeIf { it.isNotEmpty() }
            ?: sSlotTypes.firstOrNull { it.isNotEmpty() }
        mobileType = if (sMobileOffline) "X" else (radioType ?: sMobileType)
        // 无服务时两排信号都只画轨道色：不是把读数删掉，而是明确「没有信号」。
        if (sMobileOffline) mobileLevel = 0
        morphFraction = TrioConfig.appearance().morphLive
            .let { if (it) sMorphFraction else 0f }
        val types = sSlotTypes
        if (!slotTypes.contentEquals(types)) {
            slotTypes = types.copyOf()
        }

        val slots = sSlotLevels
        val last = sSlotLastLevels
        for (i in 0 until SIM_SLOTS) {
            // 每槽的显示读数：停用排固定 0（整排轨道色）；本帧读不到就先用这张卡
            // 自己的历史读数，再退回总信号。停用槽不参与任何借数。
            slotLevels[i] = when {
                sSlotDisabled.getOrNull(i) == true -> 0
                sSlotPresent.getOrNull(i) != true -> -1
                (slots.getOrNull(i) ?: -1) >= 0 -> slots[i]
                (last.getOrNull(i) ?: -1) >= 0 -> last[i]
                else -> -1
            }
        }
        sims = (if (slots[0] >= 0) 1 else 0) + (if (slots[1] >= 0) 1 else 0)
        if (sMobileOffline) {
            for (i in 0 until SIM_SLOTS) {
                if (sSlotPresent.getOrNull(i) == true) slotLevels[i] = 0
            }
        }

        // Single row, no answer from the icon chain: the row still means "the SIM
        // that carries data", and the sampler resolved exactly which one that is.
        if (mobileLevel < 0 && sDataSlot in 0 until SIM_SLOTS && slots[sDataSlot] >= 0) {
            mobileLevel = slots[sDataSlot]
        }

        ink = resolveInk()
    }

    /**
     * The battery's own `mTintColor` first, the border's `mDefaultColor` second.
     *
     * `HwStatusbarContents.refreshTint()` writes `mTintColor` unconditionally, while the
     * `TintUtil.updateTintWithArea` pass that refreshes the border's tint list runs over
     * the battery's children - and the battery is GONE here. Preferring the border made
     * the glyph keep the previous background's ink across a light/dark switch until the
     * border happened to be repainted.
     */
    private fun resolveInk(): Int {
        // OS11 的 mTintColor 命中即返回：LightBarController、边框实况、TintUtil、时钟墨色、
        // 深色模式这五级一个都不执行，取值路径与加这些兜底之前完全相同。
        val field = Refl.getInt(hostTint, host, 0)
        if (field != 0) {
            var tint = field
            if (TrioConfig.get().magicos10Invert) {
                val a = tint and 0xFF000000.toInt()
                tint = a or (tint.inv() and 0x00FFFFFF)
            }
            noteInk(tint, if (TrioConfig.get().magicos10Invert) "inverted" else "resolved",
                field, 0, null, -1, 0, 0, 0, 0)
            sLastInkTint = tint
            return tint
        }
        // 以下是 OS10 路径：逐级都取一次并全部记进日志，真机上一眼能看出是哪一级给的白色。
        val lb = lightBarInk()
        val darkIcon = sLastDarkIcon
        val type = readTintType()
        val mapped = typeInk(type)
        val util = tintUtilInk()
        val border = borderInk()
        val clock = io.github.odomu.honorduo.hook.BarClockManager.nativeInk()
        val guessed = if (nightMode()) WHITE else DEFAULT_FOREGROUND

        // 顺序：mTintColor（OS11 首选，命中即止）→ LightBarController → 边框实况 tint →
        // TintUtil 现算 → 时钟墨色 → 深色模式。
        //
        // 真机日志（OS10, AAK-AN00）证明：`util` 恒为 0xf2ffffff（ROM 的默认白调色板），
        // 而边框 tint 会随壁纸下发 `0xb2000000`（70% 黑）/ `0xffffffff`，是唯一反映
        // 深浅的实况值。所以边框必须排在 TintUtil 之前，否则永远被白色抢先。
        var tint = field
        if (tint == 0) tint = lb
        if (tint == 0) tint = border
        if (tint == 0) tint = util
        if (tint == 0) tint = clock
        if (tint == 0) tint = guessed
        // MagicOS 10 反色兼容：部分 ROM 对状态栏系统图标做反色处理，自绘字形需跟随反色，
        // 否则颜色与原生图标相反。仅反 RGB，保留 alpha。
        if (TrioConfig.get().magicos10Invert) {
            val a = tint and 0xFF000000.toInt()
            tint = a or (tint.inv() and 0x00FFFFFF)
        }
        noteInk(
            tint,
            if (TrioConfig.get().magicos10Invert) "inverted" else "resolved",
            field, lb, darkIcon, type, mapped, util, border, clock,
        )
        sLastInkTint = tint
        return tint
    }

    /**
     * 状态栏内容的「图标明暗类型」：OS10 的 `HwStatusbarContents.mTintType`。
     *
     * 先走 `TintUtil.getTintType(View)`（OS10 独有，内部向上找 HwStatusbarContents），
     * 找不到就沿父链读同名字段。返回 -1 表示两代都拿不到（OS11 已删掉这一层）。
     */
    private fun readTintType(): Int {
        if (!tintTypeResolved) {
            tintTypeResolved = true
            val loader = host.javaClass.classLoader
            val util = loader?.let { Refl.cls("com.android.systemui.tint.TintUtil", it) }
            tintTypeGetter = util?.let { Refl.method(it, "getTintType", View::class.java) }
            if (tintTypeGetter == null) {
                var v: View? = host
                var depth = 0
                while (v != null && depth++ < 8) {
                    val f = Refl.field(v.javaClass, "mTintType")
                    if (f != null) {
                        tintTypeField = f
                        break
                    }
                    v = v.parent as? View
                }
            }
        }
        tintTypeGetter?.let { m ->
            return (runCatching { m.invoke(null, host) }.getOrNull() as? Number)?.toInt() ?: -1
        }
        val f = tintTypeField ?: return -1
        var v: View? = host
        var depth = 0
        while (v != null && depth++ < 8) {
            if (f.declaringClass.isInstance(v)) return Refl.getInt(f, v, -1)
            v = v.parent as? View
        }
        return -1
    }

    /**
     * 明暗类型 → 前景色。
     *
     * 报告里 OS10 的 `TintUtil.ICONS_COLOR` 是 `1..4 → 0xF2FFFFFF`、`5 → 0xFFFFFFFF`——
     * 全表都是白色，只描述默认白图标的透明度，并不区分「深色图标 / 浅色图标」。真机上
     * `getDefaultTintColor` 也印证了这一点（浅色壁纸仍然返回白）。因此这里不做猜测：
     * 类型值只进日志，交给下一级的实况 tint（边框下发的 tint list）决定深浅。
     */
    private fun typeInk(type: Int): Int = 0

    /**
     * OS10 的现算取色：`TintUtil.getDefaultTintColor(View)`。
     *
     * 该方法只在 OS10 存在（OS11 改成了按 `HnStatusBarType` 取），所以在这里取不到
     * 方法就返回 0，OS11 的取色顺序与改动前完全一致。
     */
    private fun tintUtilInk(): Int {
        val loader = host.javaClass.classLoader ?: return 0
        val c = Refl.cls("com.android.systemui.tint.TintUtil", loader) ?: return 0
        val m = tintUtilColor ?: Refl.method(c, "getDefaultTintColor", View::class.java) ?: return 0
        tintUtilColor = m
        return (runCatching { m.invoke(null, host) }.getOrNull() as? Number)?.toInt() ?: 0
    }

    /**
     * 边框子 View **当前实际生效**的 tint。
     *
     * OS10 的边框是 `TintImageView`，它的 `setImageTintList` 不更新 `mDefaultColor`，
     * 那个字段一直停在初值 `0xF2FFFFFF`（91% 白）——这就是「浅色壁纸下胶囊仍是白」的
     * 直接原因。先读 tint list（ROM 真正下发给图标的颜色），再退回 `mDefaultColor`。
     */
    private fun borderInk(): Int {
        val border = Refl.get(hostBorder, host) ?: return 0
        val applied = runCatching {
            (border as? ImageView)?.imageTintList?.defaultColor ?: 0
        }.getOrDefault(0)
        if (applied != 0) return applied
        if (borderInk == null) borderInk = Refl.field(border.javaClass, "mDefaultColor")
        return Refl.getInt(borderInk, border, 0)
    }

    /**
     * 系统自己的图标 tint：`LightBarController.mIconTint`（ColorStateList）。
     *
     * 这是 ROM 真正下发给状态栏图标的那一支：浅色背景时它是黑色、深色背景时是白色，
     * 比 `TintUtil` / `mTintType` / 系统深色模式都可靠。控制器不是单例，按「静态
     * getInstance → 静态字段 → 视图链上同类型字段」的顺序找一次并缓存。
     */
    private fun lightBarInk(): Int {
        val c = lightBarClass() ?: return 0
        val controller = lightBarController(c) ?: return 0
        if (!lightBarIconTintResolved) {
            lightBarIconTintResolved = true
            lightBarIconTint = Refl.field(c, "mIconTint")
            darkIconField = Refl.field(c, "mDarkIcon") ?: Refl.field(c, "mIsDark")
        }
        sLastDarkIcon = darkIconField?.let { Refl.get(it, controller) as? Boolean }
        val list = lightBarIconTint?.let { Refl.get(it, controller) as? ColorStateList } ?: return 0
        return list.defaultColor
    }

    private fun lightBarClass(): Class<*>? = Refl.cls(
        "com.android.systemui.statusbar.phone.LightBarController",
        host.javaClass.classLoader ?: return null,
    )

    private fun lightBarController(c: Class<*>): Any? {
        lightBarCtl?.get()?.let { return it }
        if (!lightBarAccessorResolved) {
            lightBarAccessorResolved = true
            for (name in arrayOf("getInstance", "get", "getLightBarController")) {
                val m = Refl.method(c, name) ?: continue
                if (m.parameterCount == 0 && Modifier.isStatic(m.modifiers)) {
                    lightBarGet = m
                    break
                }
            }
            if (lightBarGet == null) {
                lightBarStatic = c.declaredFields.firstOrNull {
                    it.type == c && Modifier.isStatic(it.modifiers)
                }?.also { it.isAccessible = true }
            }
        }
        val found = lightBarGet?.let { m -> runCatching { m.invoke(null) }.getOrNull() }
            ?: lightBarStatic?.let { f -> runCatching { f.get(null) }.getOrNull() }
            ?: lightBarFromViewTree(c)
        if (found != null) lightBarCtl = WeakReference(found)
        return found
    }

    /** 控制器常常挂在某个视图/控制器字段上：沿状态栏内容视图的父链找同类型字段。 */
    private fun lightBarFromViewTree(c: Class<*>): Any? {
        var v: View? = io.github.odomu.honorduo.hook.StatusBarIconManager.contentsViewGroup ?: return null
        var depth = 0
        while (v != null && depth++ < 10) {
            val f = v.javaClass.declaredFields.firstOrNull { it.type == c }
            if (f != null) {
                f.isAccessible = true
                runCatching { f.get(v) }.getOrNull()?.let { return it }
            }
            v = v.parent as? View
        }
        return null
    }

    /** Records the resolved ink once per change, so a device log can be read off. */
    private fun noteInk(
        resolved: Int,
        source: String,
        tint: Int,
        lb: Int,
        darkIcon: Boolean?,
        type: Int,
        mapped: Int,
        util: Int,
        border: Int,
        clock: Int,
    ) {
        val note = "ink: tint=${hex(tint)} lb=${hex(lb)} darkIcon=$darkIcon tintType=$type " +
            "map=${hex(mapped)} util=${hex(util)} border=${hex(border)} clock=${hex(clock)} " +
            "-> $source ${hex(resolved)}"
        if (note == sLastInk) return
        sLastInk = note
        TrioHooks.log(TrioHooks.LOG_INFO, note)
    }

    private fun hex(value: Int): String = "0x" + Integer.toHexString(value)

    /** The plain icon colour: what MagicOS would paint the battery icon in. */
    fun foreground(): Int {
        // 第一次真正绘制时记一行：这行日志出现在 LSPosed 日志里，就说明 OS10 上
        // 这条电池行的自绘路径确实跑到了；不出现则问题在「没接管」，不在取色。
        if (!inkDrawn) {
            inkDrawn = true
            TrioHooks.log(TrioHooks.LOG_INFO, "ink: first draw ink=${hex(ink)}")
        }
        return if (ink != 0) ink else DEFAULT_FOREGROUND
    }

    private fun nightMode(): Boolean {
        val context = appContext() ?: return false
        return try {
            val uiMode = context.resources.configuration.uiMode
            uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        } catch (_: Throwable) {
            false
        }
    }

    companion object {

        /** Latest resolved signal levels; shared by every trio host. */
        @Volatile
        @JvmField
        var sWifiLevel = -1

        /**
         * The Wi-Fi level on the glyph's five-tier scale: 1..5 while connected, -1
         * otherwise. Sampled from the link's RSSI in [WifiPresence], not from the icon
         * chain, so the five arcs are never coarser than the stock icon.
         */
        @Volatile
        @JvmField
        var sWifiLevel5 = -1

        /**
         * The link's raw `WifiInfo.getWifiStandard`, or 0 when unknown.
         *
         * These are 802.11 values, not marketing generations: 11AX is 6, 11AC is
         * 5 and 11BE (Wi-Fi 7) is 8 on API 33+. The renderer maps them to the
         * digit its badge shows.
         */
        @Volatile
        @JvmField
        var sWifiStandard = 0

        /**
         * The earbud battery level last reported by the Bluetooth controller hook,
         * 0..100, or -1 while unknown. Written only by
         * [io.github.odomu.honorduo.hook.BtBatteryHook].
         */
        @Volatile
        @JvmField
        var sBtBatteryLevel = -1

        /** Wi-Fi traffic direction flags from [WifiPresence]'s TrafficStats sampler. */
        @Volatile
        @JvmField
        var sWifiTrafficUp = false

        @Volatile
        @JvmField
        var sWifiTrafficDown = false

        /**
         * Whether the notification or control panel is currently expanded.
         *
         * Written by [io.github.odomu.honorduo.hook.PanelExpansionHook]; read by the
         * icon manager (panel native icons) and the morph driver.
         */
        @Volatile
        @JvmField
        var sPanelExpanded = false

        /**
         * The morph progress the glyph draws with, 0 collapsed .. 1 expanded.
         *
         * Written by [io.github.odomu.honorduo.hook.PanelExpansionHook] from the panel's
         * own fraction channels, or by the debug slider when it is not -1.
         */
        @Volatile
        @JvmField
        var sMorphFraction = 0f

        @Volatile
        @JvmField
        var sMobileLevel = -1

        /**
         * Whether the status bar is showing a Wi-Fi indicator at all.
         *
         * The level alone is not enough: the icon chain only reports a level
         * while Wi-Fi is connected, so switching Wi-Fi off would leave the last
         * level behind and the arcs would never disappear.
         */
        @Volatile
        @JvmField
        var sWifiPresent = true

        /**
         * Mobile network type as the status bar itself renders it: "5G", "5GA",
         * "4G"... Empty when there is nothing to show.
         */
        @Volatile
        @JvmField
        var sMobileType = ""

        /** 红色 X 的取色；见 [sMobileOffline]。 */
        @JvmField
        val OFFLINE_INK = 0xFFFF3B30.toInt()

        /**
         * 飞行模式或移动网络确实无服务。
         *
         * 由飞行模式广播、ConnectivityManager 网络回调、电话服务状态回调和 2 秒
         * 采样共同刷新。只看制式字符串无法区分「5G 图标还没更新」和「真的没网」，
         * 所以这里以系统服务状态为准。
         */
        @Volatile
        @JvmField
        var sMobileOffline = false

        @JvmStatic
        fun mobileOffline(): Boolean = sMobileOffline

        /**
         * Per-card types by slot.
         *
         * The icon hook sees each card's own type icon, and the card it sits in is the
         * slot, so the two can be recorded together - one table, one source, per card
         * rather than one value standing for both.
         */
        @Volatile
        private var sSlotTypes = arrayOf("", "")

        /**
         * The clock string the capsule arrangement draws: "19:41", or "9:41" where
         * the locale's own time format says so.
         *
         * Kept here rather than sampled in the renderer because the renderer
         * also serves the settings preview, which must not tick.
         */
        @Volatile
        @JvmField
        var sClockText = ""

        /** The date the settings preview stacks above its clock sample (preview only). */
        @Volatile
        @JvmField
        var sClockDate = ""

        /** The time the clock sheet's own sample draws; unlike [sClockText] it has seconds. */
        @Volatile
        @JvmField
        var sClockBarText = ""
        
        @Volatile
        @JvmField
        var sClockWeekday = ""

        @Volatile
        @JvmField
        var sClockLunar = ""
        @Volatile
        @JvmField
        var sWeather = ""

        @Volatile
        @JvmField
        var sDataActivity = 0

        /**
         * Joins the date and the weekday into the one line above the time.
         *
         * @return null when neither is on, which keeps the clock a single line.
         */
        @JvmStatic
        fun clockDateLine(date: String?, weekday: String?): String? {
            val d = date.orEmpty()
            val w = weekday.orEmpty()
            return when {
                d.isEmpty() -> w.takeIf { it.isNotEmpty() }
                w.isEmpty() -> d
                else -> "$d $w"
            }
        }

        /**
         * Whether an external power source is attached at all.
         *
         * Not the same question as [charging]: at 100 % the platform stops
         * pushing current, and a readout that vanished there would disappear
         * exactly where a user looks for it.
         */
        @Volatile
        @JvmField
        var sChargingAttached = false

        /** 插电后闪电保留的时长：与原生充电提示同一个 5 秒窗口。 */
        private const val BOLT_PROMPT_MS = 5000L
        private var sBoltWindowStart = 0L
        private var sBoltWasCharging = false

        /**
         * 闪电是否还该出现：只在刚插上的 5 秒里画。
         *
         * 宿主原生的闪电同样是跟着充电提示出现 5 秒，之后只剩电量。之前用「已接电」
         * 兜住之后闪电就一直挂着；这里用插电时刻给它一个窗口，拔线后窗口重置，
         * 下次插电重新计时。
         */
        @JvmStatic
        fun boltPromptShown(charging: Boolean): Boolean {
            if (charging && !sBoltWasCharging) sBoltWindowStart = SystemClock.elapsedRealtime()
            sBoltWasCharging = charging
            return charging && SystemClock.elapsedRealtime() - sBoltWindowStart < BOLT_PROMPT_MS
        }

        /**
         * 闪电窗口还剩多少毫秒；不在窗口里（没充、或 5 秒已过）返回 0。
         *
         * 给 GlyphView 约到点重绘用的：没有充电动画和呼吸填充时，插电后没有任何
         * 东西推动重绘，闪电会一直挂到下一次状态变化才消失。
         */
        @JvmStatic
        fun boltPromptRemainingMs(charging: Boolean): Long {
            if (!charging || !sBoltWasCharging) return 0L
            val left = BOLT_PROMPT_MS - (SystemClock.elapsedRealtime() - sBoltWindowStart)
            return if (left > 0L) left else 0L
        }

        /**
         * The power going into the battery, in watts, or [POWER_UNKNOWN] until a
         * source answers. Defaults to "unknown" rather than 0: a module that never
         * managed to read the current must not print "0.0W" as if it had.
         */
        @Volatile
        @JvmField
        var sChargePowerW = POWER_UNKNOWN

        /** No temperature reading has arrived yet; draw nothing rather than "0". */
        const val TEMP_UNKNOWN = Int.MIN_VALUE

        /**
         * The platform would not say how much power is going in; draw nothing
         * rather than "0.0W". A NaN so that a comparison against it reads as "is a
         * reading".
         */
        const val POWER_UNKNOWN = Float.NaN

        /** The battery temperature in whole degrees Celsius, or [TEMP_UNKNOWN]. */
        @Volatile
        @JvmField
        var sBatteryTempC = TEMP_UNKNOWN

        /** The display's current refresh rate in whole hertz, or 0 before it is read. */
        @Volatile
        @JvmField
        var sFps = 0

        /** 诊断用的最近一次电池读数；由 [refresh] 顺带写入，不额外采样。 */
        @Volatile @JvmField var sLastLevel = -1
        @Volatile @JvmField var sLastCharging = false
        @Volatile @JvmField var sLastQuick = false
        @Volatile @JvmField var sLastPowerSave = false
        @Volatile @JvmField var sLastInkTint = 0

        /** 每槽 ROM 制式表的原始判定（"5G"/"5GA"/"4G"…），诊断用。 */
        @Volatile @JvmField var sSlotRomTypes = arrayOf("", "")

        /** 本帧 5GA 的判定来源：override100 / rom100 / dataType / icon / 空。 */
        @Volatile @JvmField var sFiveGaSource = ""

        /** 系统当前生效的信号列数（4 或 5），与 [sLevelCount] 同步。 */
        @Volatile @JvmField var sSystemColumns = 4

        /**
         * 诊断：Wi-Fi / 蓝牙读数。
         *
         * 只读 [refresh] 与采样线程已经发布到内存里的字段，不触发任何新的扫描或
         * 反射调用；[TrioHooks] 的低频状态快照按固定节奏把它写进诊断。
         */
        @JvmStatic
        fun wifiStatusLine(): String {
            val traffic = buildString {
                if (sWifiTrafficUp) append("up")
                if (sWifiTrafficDown) append("down")
            }
            return "present=$sWifiPresent level=$sWifiLevel level5=$sWifiLevel5 " +
                "standard=$sWifiStandard traffic=${traffic.ifEmpty { "none" }} bt=$sBtBatteryLevel"
        }

        /** 诊断：电池、充电与功率读数；全部来自已有字段，不额外采样。 */
        @JvmStatic
        fun batteryStatusLine(): String {
            val power = if (sChargePowerW.isNaN()) "未知"
            else String.format(java.util.Locale.US, "%.1fW", sChargePowerW)
            val temp = if (sBatteryTempC == TEMP_UNKNOWN) "未知" else "${sBatteryTempC}°C"
            return "level=$sLastLevel charging=$sLastCharging quick=$sLastQuick " +
                "powerSave=$sLastPowerSave power=$power temp=$temp " +
                "ink=#${Integer.toHexString(sLastInkTint)} fps=$sFps"
        }

        /** How many SIM slots the reading covers. */
        const val SIM_SLOTS = 2

        /** Signal level per slot, or -1 where that slot has no reading. */
        @Volatile
        @JvmField
        var sSlotLevels = intArrayOf(-1, -1)

        /**
         * 卡槽里到底有没有卡。
         *
         * 和读数分开存：读数为 -1 只说明这一帧取不到信号，卡可能好端端在槽里。
         * 把两者混成一件事，卡在但暂时读不到时整排点阵就会消失。
         */
        @Volatile
        @JvmField
        var sSlotPresent = booleanArrayOf(true, true)

        /**
         * 这张卡是否被停用（设置在 SIM 卡管理里关掉）。
         *
         * 三态里的第三态：在位不等于启用。停用排保留位置与行高，只把整排点换成
         * 轨道色，所以渲染只要读这个标志，不必区分「停用」和「信号为零」。
         */
        @Volatile
        @JvmField
        var sSlotDisabled = booleanArrayOf(false, false)

        /**
         * 每张卡最近一次真实读数（只记 >=0 的值，停用/读不到时保留旧值）。
         *
         * 这一帧某个启用槽读不到信号时先借这张卡自己的历史值，再借总信号：
         * 既不会因为一次读取失败画灰，也不会把另一张卡的亮度借过来。
         */
        @Volatile
        @JvmField
        var sSlotLastLevels = intArrayOf(-1, -1)

        /**
         * 原生信号格数：4 或 5（msc.config.show_5_sigbar / hn_show_five_signal）。
         *
         * 0 表示还没探测过；绘制侧通过 [systemColumns] 懒探测，不会把 0 当读数上限。
         */
        @Volatile
        private var sLevelCount = 0

        /** 「在位但不在 active 卡表」连续成立的采样次数；连续两拍才确证停用。 */
        private var sSlotAbsentStreak = intArrayOf(0, 0)

        /** 「卡表为空但卡在位」连续成立的采样次数；连续两拍才判「全部停用」。 */
        private var sAllInactiveStreak = 0

        /** `SubscriptionInfo#areUiccApplicationsEnabled()`，只解析一次。 */
        private var uiccMethod: Method? = null
        private var uiccTried = false

        /** The default-data SIM's slot, or -1 when unknown. */
        @Volatile
        @JvmField
        var sDataSlot = -1

        /** 是否已经成功读过一次卡槽：没读过之前不做「拔卡」判断，免得开机空白。 */
        @Volatile
        @JvmField
        var sSlotPolled = false

        /** 这个卡槽是否在读到的卡表里；还没读过时一律算在。 */
        @JvmStatic
        fun slotPresent(slot: Int): Boolean {
            if (!sSlotPolled) return true
            return sSlotPresent.getOrNull(slot) == true
        }

        /**
         * 这个卡槽是否被停用；卡槽本来就不在时一律 false。
         *
         * 与 [slotPresent] 一样只读已发布的数组，绘制热路径可以直接调用。
         */
        @JvmStatic
        fun slotDisabled(slot: Int): Boolean {
            if (!sSlotPolled) return false
            return sSlotDisabled.getOrNull(slot) == true
        }

        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val DEFAULT_FOREGROUND = WHITE

        private const val PENDING_MAX = 8

        private const val C_IGNORE = -1
        private const val C_CLEAR = -2
        private const val C_TYPE = -3
        /** 四格信号：10 + level，五格信号：20 + level；100 以上留给 Wi-Fi。 */
        private const val C_SIGNAL_BASE = 10
        private const val C_FIVE_SIGNAL_BASE = 20
        private const val C_WIFI_BASE = 100

        private val PENDING = ArrayList<Int>()
        private val CLASSIFIED = ConcurrentHashMap<Int, Int>()

        /**
         * The application context, captured from the first hooked view.
         *
         * Held weakly on purpose: this object is a process-wide singleton inside
         * SystemUI, and a strong `Context` field there is the leak the platform's own
         * lint warns about. The application is alive for the whole process regardless,
         * so the reference never actually clears in practice.
         */
        @Volatile
        private var sContextRef: java.lang.ref.WeakReference<Context>? = null

        private fun appContext(): Context? = sContextRef?.get()

        @Volatile
        private var sLastInk = ""

        // Battery manager (com.android.systemui.battery.HwBatteryManager).
        private var mgrGetInstance: java.lang.reflect.Method? = null
        private var mgrLevel: Field? = null
        private var mgrCharging: Field? = null
        private var mgrPowerSave: Field? = null
        private var mgrQuick: Field? = null
        private var mgrSuperQuick: Field? = null
        private var mgrTurbo: Field? = null
        private var mgrTried = false

        // Host fields, used when the singleton cannot be reached.
        private var hostLevel: Field? = null
        private var hostCharging: Field? = null
        private var hostPowerSave: Field? = null
        private var hostTint: Field? = null
        private var hostBorder: Field? = null
        private var borderInk: Field? = null

        /** OS10 的 `TintUtil.getDefaultTintColor(View)`；OS11 上找不到，保持为空。 */
        private var tintUtilColor: Method? = null

        /** OS10 的 `TintUtil.getTintType(View)` 与 `mTintType` 字段，只查一次。 */
        private var tintTypeGetter: Method? = null
        private var tintTypeField: Field? = null
        private var tintTypeResolved = false

        /** 系统图标 tint 的来源：LightBarController 实例与它的 `mIconTint`。 */
        private var lightBarCtl: WeakReference<Any>? = null
        private var lightBarGet: Method? = null
        private var lightBarStatic: Field? = null
        private var lightBarAccessorResolved = false
        private var lightBarIconTint: Field? = null
        private var lightBarIconTintResolved = false
        private var darkIconField: Field? = null
        private var sLastDarkIcon: Boolean? = null
        private var hostFieldsReady = false

        /**
         * Captures the context telephony needs, from a view the module already has.
         *
         * SystemUI is `android.uid.systemui` with READ_PRIVILEGED_PHONE_STATE,
         * and this module runs inside it, so the framework answers these calls
         * without the module's own manifest asking for anything.
         */
        @JvmStatic
        fun attachContext(context: Context?) {
            if (context == null || sContextRef != null) return
            try {
                val app = context.applicationContext ?: context
                sContextRef = java.lang.ref.WeakReference(app)
                WifiPresence.start(app)
                // The battery broadcast is not routed through the hooked views, so
                // it needs a receiver of its own.
                BatteryPresence.start(app)
                // The one reading with no event behind it: the clock is correct
                // until the minute rolls over, so it has to wake itself up.
                ClockTicker.start(app)
                WeatherManager.start(app)
                // The one reading with no event behind it either: the panel's refresh rate
                // moves on its own schedule, so it is sampled rather than pushed. The
                // ticker reports through this callback, so it never has to know what a new
                // rate repaints.
                FpsTicker.onSample = { fps ->
                    sFps = fps
                    TrioHooks.invalidateHosts()
                }
                FpsTicker.start(app)
                startDataActivityListener(app)
                startDataActivitySampler(app)
                // 和原生 SystemUI 一样：在线状态、信号强度、卡变更全部走系统回调，
                // 不再用定时器兜底。回调只在亮屏时注册，见 ensureTelephonyListeners。
                updateMobileOffline(app)
                ensureTelephonyListeners()
            } catch (_: Throwable) {
                // Leave it null; the reading stays on the single-row fallback.
            }
        }

        /**
         * Records a signal icon resource id - the id every signal icon on this ROM
         * is applied through.
         *
         * Names look like `stat_sys_signal_five_3_small` (the five-bar layout),
         * `stat_sys_signal_3` (four-bar), `stat_sys_wifi_signal_2` or
         * `stat_sys_data_connected_5g` (the network type). Ids seen before a
         * Resources handle exists are buffered and resolved on the next draw.
         */
        @JvmStatic
        fun noteSignalIcon(res: Resources?, resId: Int) {
            if (resId == 0) return
            if (res == null) {
                synchronized(PENDING) {
                    if (PENDING.size >= PENDING_MAX) PENDING.removeAt(0)
                    PENDING.add(resId)
                }
                return
            }
            absorb(res, resId)
        }

        /** Records Wi-Fi presence and reports whether it changed. */
        @JvmStatic
        fun setWifiPresent(present: Boolean): Boolean {
            val resolved = WifiPresence.resolve(present, -1)
            if (sWifiPresent == resolved) return false
            sWifiPresent = resolved
            return true
        }

        /**
         * Records one card's type. Empty clears it.
         *
         * @param fromIcon `true` when the label was read off the card's own type icon,
         *   `false` when telephony reported it. Telephony decides the family and the
         *   icon may only refine it: Honor draws `stat_sys_data_connected_5g_cust_available`
         *   on an LTE cell whose carrier merely advertises NR as available, and taking
         *   that name at face value claimed a 5G network the card was not on. An icon
         *   whose family agrees with the radio still wins, which is what keeps "5GA"
         *   and "4G+" - refinements the radio has no word for.
         */
        @JvmStatic
        fun setSlotType(slot: Int, type: String?, fromIcon: Boolean = true) {
            if (slot !in 0 until SIM_SLOTS) return
            // 飞行模式/无服务期间，旧图标仍可能把上一张 5G 图标重新贴上来。
            if (sMobileOffline) return
            val next = type ?: ""
            var resolved = next
            if (fromIcon) {
                val radio = sRadioTypes[slot]
                // 图标与无线电不同族时：只有图标代际更低（关 5G 后无线电仍报 NSA 5G）
                // 才采纳，这是要修的降级；图标更高则仍是 honor 的 5G「可用」宣传图标。
                if (radio.isNotEmpty() && !next.startsWith(radio) &&
                    generation(next) >= generation(radio)
                ) return
                val icons = sIconTypes.copyOf()
                icons[slot] = next
                sIconTypes = icons
            } else {
                val radios = sRadioTypes.copyOf()
                radios[slot] = next
                sRadioTypes = radios
                // 无线电是家族的最终答案（已含关 5G 后的全局降级）：只要它报了
                // 一句，就以它为准；此前图标报过更高的 5G 也不再压住这个 4G。
                // 无线电没读数时才退回图标读数。
                if (next.isEmpty()) {
                    resolved = sIconTypes[slot]
                }
            }
            if (resolved.isEmpty()) {
                if (sSlotTypes[slot].isEmpty()) return
            } else if (sSlotTypes[slot] == resolved) {
                return
            }
            val copy = sSlotTypes.copyOf()
            copy[slot] = resolved
            sSlotTypes = copy
        }

        /**
         * What telephony last said about each card's family.
         *
         * Kept beside the published labels so the icon path can be checked against it:
         * the icon is the refinement, the radio is the answer.
         */
        private var sRadioTypes = arrayOf("", "")

        /**
         * What each card's native type icon last said, per slot.
         *
         * 原生图标是用户眼前实际看到的制式，一旦有答案就以它为准；为空表示这一格
         * 还没有图标读数，此时才让无线电上报的制式顶上。
         */
        private var sIconTypes = arrayOf("", "")

        /** 制式所属代际：5=5G 家族，4=4G，3=3G，2=2G，1=1X，0=未知。 */
        private fun generation(type: String): Int = when {
            type.isEmpty() -> 0
            type.startsWith("5") -> 5
            type.startsWith("4") -> 4
            type.startsWith("3") || type.startsWith("H") -> 3
            type.startsWith("2") || type == "E" || type == "G" -> 2
            type.startsWith("1") -> 1
            else -> 0
        }

        /** The type an icon id names, or null when it names none. Cached per id. */
        @JvmStatic
        fun typeOfIcon(res: Resources?, resId: Int): String? {
            if (res == null || resId <= 0) return null
            synchronized(TYPE_NAMES) {
                if (TYPE_NAMES.containsKey(resId)) {
                    return TYPE_NAMES[resId]?.ifEmpty { null }
                }
                val name = runCatching { res.getResourceEntryName(resId) }.getOrNull()
                val type = name?.let { typeOfName(it) }
                TYPE_NAMES[resId] = type ?: ""
                return type?.ifEmpty { null }
            }
        }

        /** Resource ids already classified as a type label; "" is "not a type". */
        private val TYPE_NAMES = HashMap<Int, String>()

        /** Records the network type label and reports whether it changed. */
        @JvmStatic
        fun setMobileType(type: String?): Boolean {
            if (sMobileOffline) return false
            val next = type ?: ""
            if (next == sMobileType) return false
            sMobileType = next
            return true
        }

        /**
         * Re-reads the per-SIM levels right away and reports whether anything moved.
         *
         * Called from the signal-icon hook, which is an event-driven refresh
         * rather than a per-frame one, so the frame-rate guard is not what protects
         * that path.
         */
        @JvmStatic
        fun pollSimsNow(): Boolean {
            val context = appContext() ?: return false
            // 图标回调可能在高亮/动画里连发；500ms 内只采一次，避免每次 setIcon 都查卡。
            val now = SystemClock.elapsedRealtime()
            if (now - sLastPollAt < 500L) return false
            sLastPollAt = now
            val before = sSlotLevels
            val beforeData = sDataSlot
            sampleSims(context)
            val after = sSlotLevels
            return beforeData != sDataSlot || before[0] != after[0] || before[1] != after[1]
        }

        private fun ensureManager(cl: ClassLoader?) {
            if (mgrTried) return
            mgrTried = true
            val c =
                Refl.cls("com.android.systemui.battery.HwBatteryManager", cl ?: return) ?: return
            mgrGetInstance = Refl.method(c, "getInstance")
            mgrLevel = Refl.field(c, "mLevel")
            mgrCharging = Refl.field(c, "mIsCharging")
            mgrPowerSave = Refl.field(c, "mIsPowerSave")
            mgrQuick = Refl.field(c, "mIsQuickStatus")
            mgrSuperQuick = Refl.field(c, "mIsSuperQuickStatus")
            mgrTurbo = Refl.field(c, "mIsTurboCharging")
        }

        /**
         * The battery-manager singleton.
         *
         * `HwBatteryManager.getInstance()` is the object
         * `HwStatusBarBatteryView.onBatteryUpdate` reads its state from, so a glyph
         * fed from the same object cannot show a level the native battery
         * disagrees with.
         */
        private fun manager(): Any? = Refl.invoke(mgrGetInstance, Unit)

        private fun ensureHostFields(c: Class<*>) {
            if (hostFieldsReady) return
            hostLevel = Refl.field(c, "mLevel")
            hostCharging = Refl.field(c, "mIsCharging")
            hostPowerSave = Refl.field(c, "mIsPowerSave")
            hostTint = Refl.field(c, "mTintColor")
            hostBorder = Refl.field(c, "mBorderView")
            hostFieldsReady = hostLevel != null
        }

        private fun resourcesOf(v: View): Resources? = try {
            v.resources
        } catch (_: Throwable) {
            null
        }

        /** 亮屏或设置变更后注册系统回调并读一次；重复调用无副作用。 */
        @JvmStatic
        fun ensureTelephonyListeners() {
            if (!ScreenStateTracker.isScreenOn) return
            val ctx = appContext() ?: return
            try {
                startSimStateListener(ctx)
                syncTelephonyCallbacks(ctx)
                if (sampleSims(ctx)) TrioHooks.invalidateHosts()
            } catch (_: Throwable) {
            }
        }

        /** 熄屏后撤销所有电话回调，避免基带事件把进程反复唤醒。 */
        @JvmStatic
        fun onScreenHidden() {
            try {
                stopSimStateListener()
                stopTelephonyCallbacks()
                sRecoveryAttempt = 0
                sSimEventHandler.removeCallbacks(sEventRefresh)
            } catch (_: Throwable) {
            }
        }

        /**
         * Reads one signal level per SIM slot straight from telephony.
         *
         * Why not the icons: `setIconForView` names neither a SIM nor a slot, so
         * the icons cannot say which SIM a level belongs to. The framework can, and
         * [SubscriptionInfo] is the one place that maps a subscription to its slot.
         *
         * Every step is defensive: a missing permission or a dead radio leaves that slot
         * at -1 and the caller falls back to a single row.
         */
        private fun sampleSims(source: Context?): Boolean {
            val context = source ?: return false
            // 先更新「有没有服务」：飞行模式打开时电话读数可能还留着上一帧的 5G，
            // 这一步把它挡住，并让恢复时的采样从干净状态开始。
            updateMobileOffline(context)
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_PHONE_STATE,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            val levels = intArrayOf(-1, -1)
            refreshLevelCount(context)
            val present = booleanArrayOf(false, false)
            val disabled = booleanArrayOf(false, false)
            val diag = StringBuilder()
            val romTypes = arrayOf("", "")
            var fiveGaSource = ""
            var dataSlot = -1
            var lastNext: IntArray? = null
            try {
                val subs = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE)
                        as? SubscriptionManager
                val tel = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                if (subs == null || tel == null) return false
                // 卡表读不到（没权限/服务异常）就整帧不发布：否则一次失败会把两个卡槽
                // 都记成「没卡」，点阵从此不显示。
                val active = subs.activeSubscriptionInfoList ?: return false
                // 物理状态每槽问一次。UNKNOWN 是读取失败，原样保留上一帧的在位判断；
                // NOT_READY 是停用卡最常见的样子，也算在位。
                val states = intArrayOf(0, 0)
                val inserted = booleanArrayOf(false, false)
                var insertedCount = 0
                for (slot in 0 until SIM_SLOTS) {
                    val state = simState(tel, slot)
                    states[slot] = state
                    inserted[slot] = state != TelephonyManager.SIM_STATE_ABSENT &&
                        state != TelephonyManager.SIM_STATE_UNKNOWN
                    if (inserted[slot]) insertedCount++
                }
                val activeSlots = booleanArrayOf(false, false)
                // 1 = 启用，0 = 停用，-1 = 读不到。
                val uicc = intArrayOf(-1, -1)
                val dataSubId = SubscriptionManager.getDefaultDataSubscriptionId()
                active.forEach { info ->
                    val subId = info.subscriptionId
                    // 槽位只认 SubscriptionInfo.simSlotIndex，不按列表顺序推：
                    // 停用或切默认卡后列表顺序会变，按顺序推就会把两张卡画反。
                    val slot = info.simSlotIndex
                    if (subId == dataSubId) dataSlot = slot
                    if (slot in 0 until SIM_SLOTS) {
                        activeSlots[slot] = true
                        levels[slot] = levelOf(tel, subId)
                        diag.append("sub").append(subId).append('@').append(slot)
                            .append('=').append(levels[slot]).append(' ')
                        uicc[slot] = uiccEnabled(info)
                        // The radio decides the family; the icon only refines it, and is replaced when stale.
                        // The ROM's own per-slot answer first: it already folded in the
                        // NSA override, and it is the value its icon was chosen from.
                        // 制式以「无线电实际上报」为准：手机设置里关掉 5G 后，ROM 的
                        // per-slot 表可能仍留着 NR（NSA 锚点/未及时刷新），继续信它就会
                        // 一直画 5G。dataNetworkType 为 UNKNOWN 时 typeOf 内部已回退
                        // networkType，保证关 5G 能落到 4G；ROM 表只在取不到时兜底。
                        val rom = romSlotType(slot, subId)
                        romTypes[slot] = rom.orEmpty()
                        val radio = if (sMobileOffline) null else {
                            // DisplayInfo(100) 与 ROM 表的 100 都是 5GA 的原生答案；
                            // 只有普通 5G 表值才让 dataNetworkType 决定是否已降级。
                            overrideType(slot) ?: if (rom == "5GA") rom
                            else typeOf(tel, subId) ?: rom
                        }
                        if (radio == "5GA") {
                            fiveGaSource = when {
                                overrideType(slot) == "5GA" -> "override100"
                                rom == "5GA" -> "rom100"
                                else -> "dataType"
                            }
                        }
                        if (radio != null) {
                            setSlotType(slot, radio, fromIcon = false)
                        }
                    }
                }
                // 空卡表且一个槽都读不到在位：这是「未知」（权限/服务/开机瞬态），
                // 保留上一帧，绝不发布全灰。两个槽都明确 ABSENT 才是真没卡。
                if (active.isEmpty() && insertedCount == 0) {
                    val noCard = states[0] == TelephonyManager.SIM_STATE_ABSENT &&
                        states[1] == TelephonyManager.SIM_STATE_ABSENT
                    if (!noCard) return false
                }
                // 停用判据，按可信度从高到低：
                // 1. 卡表里重新出现该槽 → 系统明确启用；
                // 2. 有订阅记录（可用卡表）却不在 active 表 → 明确停用；
                // 3. 在位且明确缺席 active 表，连续两拍 → 停用（UNKNOWN 不算）；
                // 4. 都不是 → 保留上一帧的结论（粘性：抖动、空表、广播延迟都不翻回启用）。
                // 反射只在「至少一张卡明确报启用」时才可信：1.1.12 里它可能对所有正常
                // 卡都返回 false，那种情况整批不信，避免重现全灰。
                val crossCheckTrue = uicc[0] == 1 || uicc[1] == 1
                val evidence = activeSlots[0] || activeSlots[1]
                // 两张卡都停用时卡表是空的：把所有在位槽都判成停用，但要求连续两拍，
                // 免得开机那几秒「卡在、卡表还没装好」把正常卡判灰。一旦确证，靠粘性
                // 一直保持，直到某张卡重新出现在卡表里。
                if (active.isEmpty() && insertedCount > 0) {
                    sAllInactiveStreak++
                } else {
                    sAllInactiveStreak = 0
                }
                val allInactiveConfirmed = active.isEmpty() && insertedCount > 0 &&
                    sAllInactiveStreak >= 2
                val prevPresent = sSlotPresent
                val prevDisabled = sSlotDisabled
                for (slot in 0 until SIM_SLOTS) {
                    present[slot] = inserted[slot] || activeSlots[slot] ||
                        (states[slot] == TelephonyManager.SIM_STATE_UNKNOWN &&
                            prevPresent.getOrNull(slot) == true)
                    val absentFromActive = evidence && !activeSlots[slot] && inserted[slot]
                    if (absentFromActive) {
                        sSlotAbsentStreak[slot]++
                    } else {
                        sSlotAbsentStreak[slot] = 0
                    }
                    disabled[slot] = when {
                        !present[slot] -> false
                        activeSlots[slot] -> uicc[slot] == 0 && crossCheckTrue
                        allInactiveConfirmed && inserted[slot] -> true
                        absentFromActive && sSlotAbsentStreak[slot] >= 2 -> true
                        else -> prevDisabled.getOrNull(slot) == true
                    }
                }
                // 每张卡自己的历史读数：停用/读不到的帧不清零，供下次缺读数时借用。
                // 停用排保留位置与行高，整排用轨道色：读数置 0，既不会误点亮，
                // 也不会被当成「这一格没读数」而整排消失。制式在调用侧留空。
                val last = sSlotLastLevels
                val nextLast = intArrayOf(-1, -1)
                for (slot in 0 until SIM_SLOTS) {
                    val prevLast = last.getOrNull(slot) ?: -1
                    nextLast[slot] = if (!disabled[slot] && levels[slot] >= 0) {
                        levels[slot]
                    } else {
                        prevLast
                    }
                    if (disabled[slot]) levels[slot] = 0
                }
                // The aggregate reading comes from the data subscription rather than from
                // the icon that happens to carry it. 停用卡的 0 不参与汇总。
                if (dataSlot in 0 until SIM_SLOTS && !disabled[dataSlot] && levels[dataSlot] >= 0) {
                    sMobileLevel = levels[dataSlot]
                }
                lastNext = nextLast
            } catch (_: Throwable) {
                // keep whatever the previous poll found.
                return false
            }
            // 变化才返回 true，采样器据此决定要不要重画：没变化就不刷状态栏。
            val lastPub = lastNext ?: sSlotLastLevels
            val changed = !sSlotPolled ||
                sDataSlot != dataSlot ||
                !sSlotLevels.contentEquals(levels) ||
                !sSlotPresent.contentEquals(present) ||
                !sSlotDisabled.contentEquals(disabled) ||
                !sSlotLastLevels.contentEquals(lastPub)
            // Published only once the whole reading is consistent, so a frame never
            // pairs SIM 1's level with SIM 2's from a different poll.
            sSlotLevels = levels
            sSlotPresent = present
            sSlotDisabled = disabled
            sSlotLastLevels = lastPub
            sDataSlot = dataSlot
            sSlotPolled = true
            sSlotRomTypes = romTypes
            sFiveGaSource = fiveGaSource
            val displayType = sSlotTypes.getOrNull(if (sDataSlot in 0 until SIM_SLOTS) sDataSlot else 0)
                ?.takeIf { it.isNotEmpty() }
                ?: sSlotTypes.firstOrNull { it.isNotEmpty() }
                ?: sMobileType
            HookReport.setSignal(
                "subs=${diag.toString().trim().ifEmpty { "none" }} " +
                    "levels=${levels.joinToString(",")} " +
                    "disabled=${disabled.joinToString(",")} offline=$sMobileOffline " +
                    "override=${sOverrideTypes.joinToString(",")} " +
                    "callbacks=${sCallbackSubIds.joinToString(",")} " +
                    "rom=${romTypes.joinToString(",")} " +
                    "display=${displayType.ifEmpty { "none" }} " +
                    "dataSlot=$dataSlot cols=${sLevelCount}/${TrioConfig.appearance().signalColumns} " +
                    "5ga=${if (fiveGaSource.isNotEmpty()) fiveGaSource else if (sMobileType == "5GA") "icon" else "none"}",
            )
            return changed
        }

        /**
         * 卡槽的原始 SIM 状态，只在 2 秒采样里调用，不参与任何绘制路径。
         *
         * 读不到时返回 UNKNOWN：这是「未知」，不是「没卡」，更不是「停用」。
         */
        private fun simState(tel: TelephonyManager, slot: Int): Int = try {
            tel.getSimState(slot)
        } catch (_: Throwable) {
            TelephonyManager.SIM_STATE_UNKNOWN
        }

        /**
         * `SubscriptionInfo#areUiccApplicationsEnabled()`：1 启用，0 停用，-1 读不到。
         *
         * 只在采样线程调用，Method 只解析一次。这个值单独不可信（1.1.12 里正常卡也会
         * 返回 false，那批全灰就是这么来的），调用侧用 `crossCheckTrue` 兜住：只有当
         * 至少一张卡明确报启用时，才采信另一张的 false。
         */
        private fun uiccEnabled(info: SubscriptionInfo): Int {
            if (!uiccTried) {
                uiccTried = true
                uiccMethod = try {
                    SubscriptionInfo::class.java.getMethod("areUiccApplicationsEnabled")
                } catch (_: Throwable) {
                    null
                }
            }
            val method = uiccMethod ?: return -1
            return try {
                if (method.invoke(info) as? Boolean == true) 1 else 0
            } catch (_: Throwable) {
                -1
            }
        }

        /**
         * The 0..4 level the bar draws for one subscription, or -1.
         *
         * AOSP's `SignalStrength.getLevel()` answers 0..4 on every level count,
         * including MagicOS' five-bar layout, so it is the one reading that matches
         * the dot row regardless of how many bars the ROM draws.
         */
        /**
         * The network type of one subscription, in the module's own label vocabulary.
         *
         * Empty for an unknown or absent radio; the caller keeps whatever the icon
         * reported in that case.
         */
        /**
         * The network type the ROM itself is showing for one slot, or null.
         *
         * `HwSignalUtil.sCurrentNetWorkTypes[slot]` is the table SystemUI fills in
         * `HwMobileSignalController.notifyListeners` from `TelephonyDisplayInfo`, and
         * every per-card type icon is derived from it. Reading the same table means the
         * module cannot disagree with the bar about what a card is on - including the NSA
         * override, which `TelephonyManager.dataNetworkType` does not carry.
         *
         * @return the module's own label, or null when the ROM has not written that slot
         */
        private fun romSlotType(slot: Int, subId: Int): String? {
            val table = romTypeTable() ?: return null
            val perSlot = table.getOrNull(slot) as? Map<*, *> ?: return null
            val raw = perSlot[subId] as? Number ?: return null
            return labelOfNetworkType(raw.toInt())
        }

        /** The ROM's per-slot type table, resolved once. */
        private fun romTypeTable(): Array<*>? {
            if (romTried) return romTypes
            romTried = true
            romTypes = try {
                val loader = appContext()?.classLoader ?: return null
                val c = Refl.cls("com.android.systemui.utils.HwSignalUtil", loader)
                Refl.field(c, "sCurrentNetWorkTypes")?.get(null) as? Array<*>
            } catch (_: Throwable) {
                null
            }
            return romTypes
        }

        private var romTried = false
        private var romTypes: Array<*>? = null

        /**
         * The module's label for a raw `TelephonyManager` network type.
         *
         * The same families the status bar's own icons use: 20 is NR and is also what
         * the ROM stores for an NSA override, 19 is LTE carrier aggregation, which Honor
         * draws as "4G+".
         */
        private fun labelOfNetworkType(type: Int): String? = when (type) {
            100 -> "5GA"
            20 -> "5G"
            19 -> "4G+"
            13, 14 -> "4G"
            3, 5, 6, 8, 9, 10, 12, 15, 17 -> "3G"
            1, 2, 4, 7, 11, 16 -> "2G"
            else -> null
        }

        /**
         * The label the native DisplayInfo override implies.
         *
         * 只有 MagicOS 的私有值 100 是 5GA。AOSP 的 5 只是普通 NR，`getNetworkTypeByTelephonyDisplayInfo`
         * 也把它映射成 20；3/4 是 NSA 的 5G，1/2 是 4G+。真实 5G 绝不能落到 5GA。
         */
        private fun overrideType(slot: Int): String? = when (sOverrideTypes.getOrNull(slot)) {
            100 -> "5GA"
            3, 4, 5 -> "5G"
            1, 2 -> "4G+"
            else -> null
        }

        private fun typeOf(tel: TelephonyManager, subId: Int): String? = try {
            val sub = tel.createForSubscriptionId(subId) ?: return null
            // dataNetworkType can keep reporting UNKNOWN for a while after 5G is
            // switched off on some builds; the deprecated networkType still
            // answers there, so it is the fallback rather than losing the type.
            val dnt = sub.dataNetworkType
            @Suppress("DEPRECATION")
            val legacy = sub.networkType
            // 关掉 5G 后 per-sub 仍可能报 NR（NSA 锚点残留），而数据卡上的全局读数
            // 已经落到 LTE。全局读数与 bar 的做法一致：只要它明确不是 NR，
            // 任何一格报上来的 NR 都是残留，按全局降级。
            val global = try {
                tel.dataNetworkType
            } catch (_: Throwable) {
                TelephonyManager.NETWORK_TYPE_UNKNOWN
            }
            val raw = when {
                dnt == TelephonyManager.NETWORK_TYPE_NR &&
                    global != TelephonyManager.NETWORK_TYPE_UNKNOWN &&
                    global != TelephonyManager.NETWORK_TYPE_NR -> global
                dnt != TelephonyManager.NETWORK_TYPE_UNKNOWN -> dnt
                global != TelephonyManager.NETWORK_TYPE_UNKNOWN -> global
                else -> legacy
            }
            when (raw) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G"
                TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                TelephonyManager.NETWORK_TYPE_HSPAP,
                TelephonyManager.NETWORK_TYPE_HSDPA,
                TelephonyManager.NETWORK_TYPE_HSUPA,
                TelephonyManager.NETWORK_TYPE_UMTS,
                -> "3G"
                TelephonyManager.NETWORK_TYPE_EDGE,
                TelephonyManager.NETWORK_TYPE_GPRS,
                TelephonyManager.NETWORK_TYPE_GSM,
                -> "2G"
                else -> null
            }
        } catch (_: SecurityException) {
            // READ_PHONE_STATE can be revoked while the process lives; the icon-borne
            // label (when there is one) is still on screen, so fall through to it.
            null
        } catch (_: Throwable) {
            null
        }

        private fun levelOf(tel: TelephonyManager, subId: Int): Int = try {
            val raw = tel.createForSubscriptionId(subId)?.signalStrength?.level ?: -1
            // MagicOS 五格时框架会给 0..5；旧实现只收 0..4，level=5 直接被丢掉。
            val max = if (raw == 5) 5 else sLevelCount.coerceIn(4, 5)
            if (raw !in 0..max) -1 else scaleLevel(raw, max, moduleColumns())
        } catch (_: Throwable) {
            -1
        }

        /** 原生 4/5 格读数映射到模块当前绘制列数（4 或 5）。 */
        @JvmStatic
        fun scaleLevel(raw: Int, nativeMax: Int, columns: Int): Int {
            if (raw <= 0) return 0
            val max = nativeMax.coerceIn(4, 5)
            val target = columns.coerceIn(4, 5)
            return ((raw.toFloat() * target / max).roundToInt()).coerceIn(0, target)
        }

        /** 模块当前绘制的列数：设置里强制 4/5 时用设置值，否则跟随系统。 */
        private fun moduleColumns(): Int =
            displayColumns(TrioConfig.appearance().signalColumns)

        /**
         * 设置值解析成实际绘制列数：4 / 5 为强制，其它（默认 0）跟随系统。
         *
         * 绘制热路径每帧调用，[systemColumns] 探测到结果后只读缓存。
         */
        @JvmStatic
        fun displayColumns(configured: Int): Int =
            if (configured == 4 || configured == 5) configured else systemColumns()

        /** 设置页用的版本：带上 Context 可以同时读 Settings.System 的开关。 */
        @JvmStatic
        fun displayColumns(configured: Int, context: Context?): Int =
            if (configured == 4 || configured == 5) configured else systemColumns(context)

        /**
         * ROM 当前的信号柱数：Settings.System 的 `hn_show_five_signal` 优先，
         * 其次 `msc.config.show_5_sigbar`（两者都没有时按 MagicOS 默认的 5 格）。
         */
        @JvmStatic
        fun systemColumns(context: Context? = null): Int {
            if (context != null) {
                val setting = readFiveSignalSetting(context)
                if (setting == 4 || setting == 5) return setting
            }
            val known = sLevelCount
            if (known == 4 || known == 5) return known
            val count = if (systemPropertyFive()) 5 else 4
            sLevelCount = count
            return count
        }

        /** `hn_show_five_signal`：4 / 5，读不到时 0。 */
        private fun readFiveSignalSetting(context: Context): Int = try {
            when (Settings.System.getInt(context.contentResolver, "hn_show_five_signal", -1)) {
                0 -> 4
                1 -> 5
                else -> 0
            }
        } catch (_: Throwable) {
            0
        }

        private fun systemPropertyFive(): Boolean = try {
            val cls = Class.forName("android.os.SystemProperties")
            val get = cls.getMethod(
                "getBoolean", String::class.java, java.lang.Boolean.TYPE,
            )
            get.invoke(null, "msc.config.show_5_sigbar", true) as? Boolean ?: true
        } catch (_: Throwable) {
            true
        }

        /** 采样线程每拍刷新一次，保证跟随系统时能跟上 ROM 设置的切换。 */
        private fun refreshLevelCount(context: Context) {
            val setting = readFiveSignalSetting(context)
            sLevelCount = if (setting == 4 || setting == 5) {
                setting
            } else {
                if (systemPropertyFive()) 5 else 4
            }
            sSystemColumns = sLevelCount
        }

        private var sDataActivityStarted = false
        private var sDataActivitySampler = false

        /**
         * Polls the modem's data-activity counter.
         *
         * The telephony callback is the precise source, but on this ROM it is delivered
         * to the default subscription only and silently stops when the data SIM changes
         * or a privileged listener is refused - which showed up as arrows that never lit.
         * This one-second poll is the fallback: cheap, and it keeps the state honest even
         * when the callback never arrives.
         */
        private fun startDataActivitySampler(context: Context) {
            if (sDataActivitySampler) return
            val tm = context.getSystemService(TelephonyManager::class.java) ?: return
            // 反射方法只查一次：原来每秒 getMethod 一次，是熄屏空转时的固定开销。
            val method = try {
                tm.javaClass.getMethod("getDataActivity")
            } catch (_: Throwable) {
                null
            } ?: return
            sDataActivitySampler = true
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val tick = object : Runnable {
                override fun run() {
                    // 熄屏停摆，亮屏后由外部重新拉起。流量箭头现在是可放置的组件，
                    // 不再由旧开关决定是否采样，所以这里只按屏幕状态判断。
                    if (!ScreenStateTracker.isScreenOn) {
                        sDataActivitySampler = false
                        return
                    }
                    try {
                        val direction = (method.invoke(tm) as? Number)?.toInt() ?: 0
                        if (sDataActivity != direction) {
                            sDataActivity = direction
                            TrioHooks.invalidateHosts()
                        }
                    } catch (_: Throwable) {
                        // Hidden on some builds; the callback above still covers those.
                    }
                    main.postDelayed(this, DATA_ACTIVITY_POLL_MS)
                }
            }
            main.postDelayed(tick, DATA_ACTIVITY_POLL_MS)
        }

        /** 亮屏或打开流量箭头后重新拉起轮询（幂等）。 */
        @JvmStatic
        fun ensureDataActivitySampler() {
            val ctx = appContext() ?: return
            try {
                startDataActivitySampler(ctx)
            } catch (_: Throwable) {
            }
        }

        private const val DATA_ACTIVITY_POLL_MS = 1000L

        private var sSimStateStarted = false
        private var sSimReceiver: BroadcastReceiver? = null
        private val sSimEventHandler = Handler(Looper.getMainLooper())
        private val sTelephonyCallbacks = mutableListOf<Any>()
        private val sTelephonyManagers = mutableListOf<TelephonyManager>()
        private var sCallbackSubIds = emptySet<Int>()
        private var sRecoveryAttempt = 0
        private var sLastPollAt = 0L
        /** Per-slot TelephonyDisplayInfo.overrideNetworkType; -1 = not received. */
        private var sOverrideTypes = intArrayOf(-1, -1)
        private val RECOVERY_DELAYS = longArrayOf(300L, 400L, 500L, 600L, 700L)
        private val sEventRefresh = Runnable { refreshFromEvent() }

        /**
         * 系统事件驱动的单次刷新。
         *
         * 原生 SystemUI 的 MobileSignalController 也是完全由 ServiceState /
         * SignalStrengths 回调推着走，不做补偿轮询。这里同样不在回调里排队
         * 0/800/2500ms 的延时采样。
         */
        private fun postEventRefresh() {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                sEventRefresh.run()
            } else {
                sSimEventHandler.post(sEventRefresh)
            }
        }

        private fun refreshFromEvent() {
            if (!ScreenStateTracker.isScreenOn) return
            val ctx = appContext() ?: return
            val wasOffline = sMobileOffline
            val changed = sampleSims(ctx)
            if (changed || wasOffline != sMobileOffline) TrioHooks.invalidateHosts()
            // 采样可能仍读到 0；再按订阅主动读一次，有效值立即覆盖并重绘。
            readSignalLevelsNow(ctx)
            if (sRecoveryAttempt > 0) {
                if (recoveryMissing()) {
                    sRecoveryAttempt++
                    scheduleNextRecovery()
                } else {
                    sRecoveryAttempt = 0
                    sSimEventHandler.removeCallbacks(sEventRefresh)
                }
            } else if (wasOffline && !sMobileOffline && recoveryMissing()) {
                startRecoveryIfNeeded()
            }
        }

        private fun recoveryMissing(): Boolean =
            sMobileOffline || (sMobileLevel <= 0 && sSlotLevels.all { it <= 0 })

        /** 关飞行模式后 300/700/1200/1800/2500ms 各补读一次，读到有效值立即停。 */
        private fun startRecoveryIfNeeded() {
            if (!recoveryMissing()) {
                sRecoveryAttempt = 0
                return
            }
            sRecoveryAttempt = 1
            scheduleNextRecovery()
        }

        private fun scheduleNextRecovery() {
            val index = sRecoveryAttempt - 1
            if (index !in RECOVERY_DELAYS.indices) {
                sRecoveryAttempt = 0
                return
            }
            sSimEventHandler.removeCallbacks(sEventRefresh)
            sSimEventHandler.postDelayed(sEventRefresh, RECOVERY_DELAYS[index])
        }

        /**
         * 关闭飞行模式时主动读一次每张卡的原始 SignalStrength。
         *
         * 不经过 2 秒采样里那套卡状态/停用推断，也不等 SignalStrengths 回调；
         * 只要某张卡的 level > 0 就立即写入并重绘。读回 0 视为「基带还没就绪」，
         * 不覆盖，避免刚关飞行模式那几秒又把点阵压成灰色。
         */
        private fun readSignalLevelsNow(context: Context) {
            if (!ScreenStateTracker.isScreenOn) return
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_PHONE_STATE,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val tel = context.getSystemService(TelephonyManager::class.java) ?: return
            val subs = try {
                context.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList
            } catch (_: Throwable) {
                null
            } ?: return
            if (subs.isEmpty()) return

            val dataSubId = SubscriptionManager.getDefaultDataSubscriptionId()
            val levels = sSlotLevels.copyOf(SIM_SLOTS)
            val present = sSlotPresent.copyOf(SIM_SLOTS)
            val disabled = sSlotDisabled.copyOf(SIM_SLOTS)
            val last = sSlotLastLevels.copyOf(SIM_SLOTS)
            var changed = false
            val diag = StringBuilder()
            for (info in subs) {
                val slot = info.simSlotIndex
                if (slot !in 0 until SIM_SLOTS) continue
                val raw = try {
                    tel.createForSubscriptionId(info.subscriptionId).signalStrength?.level ?: -1
                } catch (_: Throwable) {
                    -1
                }
                diag.append("sub").append(info.subscriptionId).append('@').append(slot)
                    .append('=').append(raw).append(' ')
                if (raw > 0) {
                    if (levels[slot] != raw) changed = true
                    levels[slot] = raw
                    last[slot] = raw
                    present[slot] = true
                    disabled[slot] = false
                    if (info.subscriptionId == dataSubId) {
                        sDataSlot = slot
                        if (sMobileLevel != raw) {
                            sMobileLevel = raw
                            changed = true
                        }
                    }
                }
            }
            if (changed) {
                sSlotLevels = levels
                sSlotPresent = present
                sSlotDisabled = disabled
                sSlotLastLevels = last
                TrioHooks.invalidateHosts()
            }
            HookReport.setSignal(
                "now subs=${diag.toString().trim().ifEmpty { "none" }} " +
                    "levels=${levels.joinToString(",")} disabled=${disabled.joinToString(",")} " +
                    "offline=$sMobileOffline",
            )
        }

        /**
         * 以系统状态而非制式字符串判断「有没有服务」。
         *
         * 飞行模式直接看设置；其余情况看 TelephonyManager 的 ServiceState。这样
         * 5G 图标晚一拍更新、或者 NSA 锚点残留时，不会继续把旧制式当成在线。
         */
        private fun updateMobileOffline(context: Context?): Boolean {
            val ctx = context ?: return false
            val airplane = try {
                Settings.Global.getInt(
                    ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0,
                ) == 1
            } catch (_: Throwable) {
                false
            }
            val service = try {
                ctx.getSystemService(TelephonyManager::class.java)?.serviceState?.state
            } catch (_: Throwable) {
                null
            }
            val noService = service == ServiceState.STATE_OUT_OF_SERVICE ||
                service == ServiceState.STATE_EMERGENCY_ONLY ||
                service == ServiceState.STATE_POWER_OFF
            val offline = airplane || noService
            val changed = sMobileOffline != offline
            sMobileOffline = offline
            if (offline) {
                // 制式一律清空，绘制侧只显示 X；旧图标再贴 5G 也会被 setSlotType 挡住。
                sMobileType = ""
                sRadioTypes = arrayOf("", "")
                sIconTypes = arrayOf("", "")
                sSlotTypes = arrayOf("", "")
                sMobileLevel = 0
                sOverrideTypes = intArrayOf(-1, -1)
            } else if (changed) {
                // 恢复时把离线期间留下的 0 全部清掉：总信号、每槽读数、停用标记、
                // 上一次有效读数都要重新建立，否则绘制侧会继续用 0 画整排轨道色。
                sMobileLevel = -1
                sMobileType = ""
                sOverrideTypes = intArrayOf(-1, -1)
                sSlotLevels = intArrayOf(-1, -1)
                sSlotDisabled = booleanArrayOf(false, false)
                sSlotLastLevels = intArrayOf(-1, -1)
                sSlotPolled = false
                sAllInactiveStreak = 0
                sSlotAbsentStreak = intArrayOf(0, 0)
            }
            return changed
        }

        /**
         * 卡状态广播：停用/启用、拔插、切默认卡、飞行模式。
         *
         * 和原生一致，广播只负责「该重新读一次了」；不在广播里做延时补偿采样。
         * 卡列表变化后会同步重挂每张卡的信号/服务回调。
         */
        private fun startSimStateListener(context: Context) {
            if (sSimStateStarted) return
            try {
                val filter = IntentFilter().apply {
                    // 拔插卡与卡就绪
                    addAction("android.intent.action.SIM_STATE_CHANGED")
                    // 卡的启用状态变化：设置里停用/启用 SIM 时发出
                    addAction("android.telephony.action.SIM_CARD_STATE_CHANGED")
                    addAction("android.telephony.action.SIM_APPLICATIONS_UPDATED")
                    // 切默认卡 / 默认数据卡
                    addAction("android.telephony.action.DEFAULT_SUBSCRIPTION_CHANGED")
                    addAction("android.telephony.action.DEFAULT_DATA_SUBSCRIPTION_CHANGED")
                    // 飞行模式
                    addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                }
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, intent: Intent?) {
                        var airplaneOff = false
                        // 部分 ROM 在飞行模式后会静默丢掉旧的 TelephonyCallback。
                        // 订阅号没变时 sync 会直接返回，所以这里强制重挂一次。
                        if (intent?.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) {
                            stopTelephonyCallbacks()
                            // 关闭飞行模式后基带要重新注册，ServiceState 回调可能比
                            // 系统设置晚好几秒。这个窗口里补采，直到读到有效信号为止。
                            val airplaneOn = try {
                                Settings.Global.getInt(
                                    c?.contentResolver,
                                    Settings.Global.AIRPLANE_MODE_ON,
                                    0,
                                ) == 1
                            } catch (_: Throwable) {
                                true
                            }
                            if (airplaneOn) {
                                sRecoveryAttempt = 0
                                sSimEventHandler.removeCallbacks(sEventRefresh)
                            } else {
                                sRecoveryAttempt = 0
                                airplaneOff = true
                            }
                        }
                        if (c != null) syncTelephonyCallbacks(c)
                        postEventRefresh()
                        // 采样可能仍读到 0；再主动按订阅读一次，拿到有效值就立即覆盖并重绘。
                        if (airplaneOff && c != null) {
                            readSignalLevelsNow(c)
                            startRecoveryIfNeeded()
                        }
                    }
                }
                ContextCompat.registerReceiver(
                    context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                sSimReceiver = receiver
                sSimStateStarted = true
            } catch (_: Throwable) {
                // 注册失败时仍有电话回调；两者都失败就保持上一次读数。
            }
        }

        private fun stopSimStateListener() {
            val receiver = sSimReceiver ?: return
            try {
                appContext()?.unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
            sSimReceiver = null
            sSimStateStarted = false
        }

        /**
         * 按当前卡列表重挂回调：每张卡一个 ServiceState + SignalStrengths。
         *
         * 卡列表没变就直接返回，避免 SIM_STATE_CHANGED 连发时反复注销/注册。
         * 没有卡时挂到默认 TelephonyManager 上，保证飞行模式关闭后仍能收到
         * 服务状态恢复事件。
         */
        private fun syncTelephonyCallbacks(context: Context) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_PHONE_STATE,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val tel = context.getSystemService(TelephonyManager::class.java) ?: return
            val subs = try {
                context.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList.orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            val active = subs.map { it.subscriptionId }.toSet()
            val target = if (active.isEmpty()) {
                setOf(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            } else {
                active
            }
            if (target == sCallbackSubIds && sTelephonyCallbacks.isNotEmpty()) return
            stopTelephonyCallbacks()
            // 卡表变了/重挂回调时丢掉旧卡的 DisplayInfo，避免新卡沿用上一张的 5GA。
            sOverrideTypes = intArrayOf(-1, -1)
            for (subId in target) {
                try {
                    registerTelephonyCallback(context, tel, subId)
                } catch (_: Throwable) {
                }
            }
            sCallbackSubIds = target
        }

        private fun slotForSubId(context: Context, subId: Int): Int {
            if (subId < 0) return -1
            return try {
                context.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList
                    ?.firstOrNull { it.subscriptionId == subId }
                    ?.simSlotIndex ?: -1
            } catch (_: Throwable) {
                -1
            }
        }

        private fun registerTelephonyCallback(
            context: Context,
            tel: TelephonyManager,
            subId: Int,
        ) {
            val tm = if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                tel
            } else {
                tel.createForSubscriptionId(subId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object : TelephonyCallback(),
                    TelephonyCallback.ServiceStateListener,
                    TelephonyCallback.SignalStrengthsListener,
                    TelephonyCallback.DisplayInfoListener {
                    override fun onServiceStateChanged(serviceState: ServiceState) {
                        postEventRefresh()
                    }

                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                        postEventRefresh()
                    }

                    // 与原生 HwMobileSignalController 同源：NSA / 5G-A 这类
                    // 状态不在 dataNetworkType 里，只在 DisplayInfo 的 override 字段。
                    override fun onDisplayInfoChanged(displayInfo: TelephonyDisplayInfo) {
                        val slot = slotForSubId(context, subId)
                        if (slot in 0 until SIM_SLOTS) {
                            val next = displayInfo.overrideNetworkType
                            if (sOverrideTypes[slot] != next) {
                                val copy = sOverrideTypes.copyOf()
                                copy[slot] = next
                                sOverrideTypes = copy
                            }
                        }
                        postEventRefresh()
                    }
                }
                tm.registerTelephonyCallback(context.mainExecutor, callback)
                sTelephonyManagers += tm
                sTelephonyCallbacks += callback
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onServiceStateChanged(serviceState: ServiceState) {
                        postEventRefresh()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                        postEventRefresh()
                    }
                }
                @Suppress("DEPRECATION")
                tm.listen(
                    listener,
                    PhoneStateListener.LISTEN_SERVICE_STATE or
                        PhoneStateListener.LISTEN_SIGNAL_STRENGTHS,
                )
                sTelephonyManagers += tm
                sTelephonyCallbacks += listener
            }
        }

        private fun stopTelephonyCallbacks() {
            for (i in sTelephonyCallbacks.indices) {
                val tm = sTelephonyManagers.getOrNull(i) ?: continue
                try {
                    when (val callback = sTelephonyCallbacks[i]) {
                        is TelephonyCallback -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                tm.unregisterTelephonyCallback(callback)
                            }
                        }

                        is PhoneStateListener -> {
                            @Suppress("DEPRECATION")
                            tm.listen(callback, PhoneStateListener.LISTEN_NONE)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            sTelephonyCallbacks.clear()
            sTelephonyManagers.clear()
            sCallbackSubIds = emptySet()
        }

        private fun startDataActivityListener(context: Context) {
            if (sDataActivityStarted) return
            try {
                val tm = context.getSystemService(TelephonyManager::class.java) ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val executor = context.mainExecutor
                    tm.registerTelephonyCallback(
                        executor,
                        object : android.telephony.TelephonyCallback(),
                            android.telephony.TelephonyCallback.DataActivityListener {
                            override fun onDataActivity(direction: Int) {
                                if (sDataActivity != direction) {
                                    sDataActivity = direction
                                    TrioHooks.invalidateHosts()
                                }
                            }
                        }
                    )
                    sDataActivityStarted = true
                }
            } catch (_: Throwable) {
            }
        }

        private fun resolvePending(res: Resources?) {
            if (res == null) return
            synchronized(PENDING) {
                if (PENDING.isEmpty()) return
                PENDING.forEach { absorb(res, it) }
                PENDING.clear()
            }
        }

        private fun absorb(res: Resources, resId: Int) {
            // Classification is a pure function of the resource id, and this runs on
            // the hot icon path, so it is cached.
            val code = CLASSIFIED[resId] ?: classify(res, resId).also { CLASSIFIED[resId] = it }
            when {
                code == C_IGNORE || code == C_TYPE -> Unit
                code == C_CLEAR -> sMobileLevel = 0
                code >= C_WIFI_BASE -> sWifiLevel = code - C_WIFI_BASE
                code >= C_FIVE_SIGNAL_BASE -> sMobileLevel = scaleLevel(
                    code - C_FIVE_SIGNAL_BASE, 5, moduleColumns(),
                )
                code >= C_SIGNAL_BASE -> sMobileLevel = scaleLevel(
                    code - C_SIGNAL_BASE, 4, moduleColumns(),
                )
            }
        }

        private fun classify(res: Resources, resId: Int): Int {
            val code = computeCode(res, resId)
            CLASSIFIED[resId] = code
            return code
        }

        private fun computeCode(res: Resources, resId: Int): Int {
            val name = try {
                res.getResourceEntryName(resId)
            } catch (_: Throwable) {
                return C_IGNORE
            } ?: return C_IGNORE
            if (name.contains("activity_inout")) {
                sDataActivity = 3
            } else if (name.contains("activity_in")) {
                sDataActivity = 1
            } else if (name.contains("activity_out")) {
                sDataActivity = 2
            }

            // A network-type icon is not a level, but it is the reading the glyph draws when it owns the label - so it is sampled here rather than from a second hook.
            typeOfName(name)?.let { type ->
                setMobileType(type)
                return C_TYPE
            }

            val wifi = name.startsWith("stat_sys_wifi_signal") ||
                    (name.startsWith("stat_sys_wifi2") && name.contains("_signal_"))
            if (!wifi && !name.startsWith("stat_sys_signal")) return C_IGNORE

            val value = parseLevel(name)
            if (value < 0) {
                // Decoration rather than a level change: keep the last level.
                return if (name == "stat_sys_signal_null" || name == "stat_sys_signal_flightmode") {
                    C_CLEAR
                } else {
                    C_IGNORE
                }
            }
            if (wifi) return C_WIFI_BASE + value
            val five = isFiveSignalName(name)
            sLevelCount = if (five) 5 else 4
            return if (five) C_FIVE_SIGNAL_BASE + value else C_SIGNAL_BASE + value
        }

        private fun isFiveSignalName(name: String): Boolean {
            val parts = name.split("_")
            for (i in 0 until parts.size - 1) {
                if (parts[i] == "signal" && parts[i + 1] == "five") return true
            }
            return false
        }

        /**
         * The raw level an icon name carries, in the icon family's own scale:
         * `stat_sys_signal_N` is 0..4, `stat_sys_signal_five_N` is 0..5.
         */
        private fun parseLevel(name: String): Int {
            val parts = name.split("_")
            for (i in 0 until parts.size - 1) {
                if (parts[i] != "signal") continue
                val five = parts[i + 1] == "five"
                val raw = when {
                    five -> parts.getOrNull(i + 2)
                    else -> parts[i + 1]
                }
                if (raw == null || raw.length != 1 || raw[0] !in '0'..'9') return -1
                val max = if (five) 5 else 4
                val value = raw[0] - '0'
                if (value > max) return -1
                return value
            }
            return -1
        }

        /**
         * The network type an icon name names, or `null` when it names none.
         *
         * MagicOS' own `MobileMappings` picks `stat_sys_data_connected_*` for the
         * connected state and `stat_sys_data_fully_connected_*` for the
         * fully-connected one; both families carry the same suffixes, so one table
         * covers them.
         */
        @JvmStatic
        fun typeOfName(name: String): String? {
            if (!name.startsWith("stat_sys_data_")) return null
            if (name.contains("disabled")) return ""
            // Roaming is drawn as its own marker; the type behind it is unchanged.
            if (name.contains("roam")) return null
            return when {
                // 真机资源名里 5GA 只有 `_5ga`；`_5g_plus_cust` 同时被普通 5G+ 和
                // 运营商配置=3 的 5GA 使用，不能靠名字判定 5GA，制式由 override 100
                // 或 ROM 的 100 表值决定。
                name.contains("_5ga") -> "5GA"
                name.contains("_5point5g") -> "5.5G"
                name.contains("_4point5g_plus") -> "4.5G+"
                name.contains("_4point5g") -> "4.5G"
                name.contains("_5g_plus_cust") || name.contains("_5g_plus") ||
                    name.contains("_5gplus") -> "5G+"
                name.contains("_5g") -> "5G"
                name.contains("_4gplus") || name.contains("_4g_plus") ||
                    name.contains("_lte_plus") || name.contains("_lteplus") ||
                    name.contains("_4glte_plus") -> "4G+"
                name.contains("_4g") -> "4G"
                name.contains("_3gplus") || name.contains("_3g_plus") -> "3G+"
                name.contains("_3g") -> "3G"
                name.contains("_2g") -> "2G"
                name.contains("_hplus") -> "H+"
                name.endsWith("_h") -> "H"
                name.endsWith("_e") -> "E"
                name.endsWith("_g") || name.contains("_g_for_gsm_gprs") -> "G"
                name.contains("_1x") || name.contains("_cdma") -> "1X"
                else -> null
            }
        }
    }
}
