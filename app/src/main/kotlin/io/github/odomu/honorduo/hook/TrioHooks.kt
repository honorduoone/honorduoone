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

package io.github.odomu.honorduo.hook

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.odomu.honorduo.model.RomGen
import io.github.odomu.honorduo.model.TrioConfig
import io.github.odomu.honorduo.model.TrioState
import java.lang.reflect.Method

/**
 * Main Xposed hook coordinator and lifecycle dispatcher for MagicOS SystemUI.
 *
 * Dispatches hook installation and configuration updates to modular handlers:
 * - [SystemBarHook]: status-bar rows, battery, visibility suppression, and tint updates.
 * - [SignalIconHook]: cellular signal indicators and network type views.
 * - [StatusBarIconHook]: custom built-in Wi-Fi and system status icon replacements.
 * - [BarClockManager]: status-bar clock styling, dual-row date/weekday stacking, and positioning.
 * - [StatusBarRowManager]: container management, glyph views, capsule avoidance, and anti-burn-in.
 * - [PanelExpansionHook]: pull-down panel progress for the morph and native-icons switches.
 * - [CapsuleScaleHook]: keeps the bar unscaled while the capsule stays resident.
 * - [BtBatteryHook]: Bluetooth earphone battery level for the merged glyph.
 * - [SystemUiTweakHook]: hides the SIM 2 icon, the native network-type label, and
 *   the charging/hotspot/USB-debugging notifications.
 */
internal object TrioHooks {

    const val TAG = "HonorDuo"

    const val LOG_INFO = 4
    const val LOG_WARN = 5
    const val LOG_ERROR = 6

    @Volatile
    private var sModule: XposedModule? = null

    private var sScreenTrackerStarted = false

    fun install(module: XposedModule, cl: ClassLoader) {
        sModule = module
        // 先判代：后面的 hook 签名与取色链路都按代路由。判定只做一次并缓存。
        RomGen.attach(cl)
        RomGen.gen()
        // 诊断快照在这之后采集：hook 安装结果、堆叠探测、本轮日志都会写进
        // 远端偏好，设置页的「诊断信息」直接读它。
        HookReport.attach(module)
        TrioConfig.install(module)
        // 设置改动不热应用：改完（含恢复备份）需要重启 SystemUI 才生效。
        // 这里刻意不 addListener，TrioConfig 也只在进程启动时读一次。

        StatusBarRowManager.initFields(Refl.cls("com.android.systemui.statusbar.HwSystemIcons", cl) ?: Any::class.java)

        var hooked = 0
        hooked += SystemBarHook.install(module, cl)
        hooked += SignalIconHook.install(module, cl)
        hooked += BarClockManager.hookPivotXY(module, cl)
        hooked += StatusBarIconHook.install(module, cl)
        hooked += DualSignalHook.install(module, cl)
        hooked += SystemUiTweakHook.install(module, cl)
        hooked += CcVolumeHook.install(module, cl)
        hooked += ShadeHook.install(module, cl)
        hooked += PanelExpansionHook.install(module, cl)
        hooked += CapsuleScaleHook.install(module, cl)
        hooked += BtBatteryHook.install(module, cl)
        StackedSignalHook.install(module, cl)

        log(
            module,
            "HonorDuo installed, hooks=$hooked enabled=${TrioConfig.get().enabled}",
        )
        HookReport.finish()
        startStatusTicker()
    }

    /** 状态快照的节奏。值不变时 [HookReport.setStatus] 不写盘，稳态下几乎没有开销。 */
    private const val STATUS_TICK_MS = 10_000L

    private var sStatusTickerPosted = false

    /**
     * 低频状态快照：把已经发布到内存里的读数抄进诊断页。
     *
     * 这里不新增任何采样或反射调用，只读 [TrioState] 的静态字段和各 hook 自己维护的
     * 计数器；Wi-Fi/电池/行布局/图标替换/天气侧状态因此不需要为诊断多跑一遍宿主。
     */
    private fun startStatusTicker() {
        if (sStatusTickerPosted) return
        sStatusTickerPosted = true
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable {
            override fun run() {
                runCatching { reportStatus() }
                handler.postDelayed(this, STATUS_TICK_MS)
            }
        })
    }

    private fun reportStatus() {
        HookReport.setStatus("wifi", TrioState.wifiStatusLine())
        HookReport.setStatus("battery", TrioState.batteryStatusLine())
        HookReport.setStatus("rows", StatusBarRowManager.statusLines().joinToString(" | "))
        HookReport.setStatus("icons", StatusBarIconHook.statusLines())
        HookReport.setStatus("weather", WeatherManager.statusLine())
    }

    private fun applyConfigChange() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { applyConfigChange() }
            return
        }
        val a = TrioConfig.appearance()
        if (debugLog()) {
            log(LOG_INFO, "config changed, rows=${StatusBarRowManager.rowsCount()} enabled=${a.glyph} style=${a.style}")
        }
        StatusBarRowManager.syncAll(a, force = true)
        BarClockManager.sync(a)
        StatusBarIconManager.applyIconVisibility(a)
        SystemBarHook.applyPrivacyChipVisibility(a)
        StatusBarIconHook.updateConfig(
            a.replaceWifiIcon,
            a.replaceStatusIcon,
            a.hideAlarmIcon,
            a.hideBluetoothIcon,
        )
        DualSignalHook.updateConfig(a.dualSignal, a.dualSignalLabel)
        SystemUiTweakHook.updateConfig(
            a.hideSim2,
            a.hideNetType,
            a.notifHideCharging,
            a.notifHideHotspot,
            a.notifHideUsb,
        )
        FpsTicker.onConfigChanged()
        BatteryPresence.onConfigChanged()
        TrioState.ensureDataActivitySampler()
        TrioState.ensureTelephonyListeners()
    }

    fun ensureScreenStateTracker(context: Context) {
        if (sScreenTrackerStarted) return
        sScreenTrackerStarted = true
        ScreenStateTracker.start(context)
        ScreenStateTracker.addListener { screenOn ->
            val handler = Handler(Looper.getMainLooper())
            handler.post { onScreenStateChanged(screenOn) }
        }
    }

    private fun onScreenStateChanged(screenOn: Boolean) {
        // 顺序有意义：先翻可见性判定，再让行同步。
        //
        // 行同步的熄屏分支会把电池置回 VISIBLE，而这次写入要过 setFlags 钩子再问一次
        // isOwned；若那时判定里还留着「亮屏」的旧值，刚交还的电池会当场被再藏一次。
        // 藏它的若是宿主机在 AOD 里新膨胀出来的那个电池实例，登记表里没有它，后面
        // 就没人把它接回来——表现正是息屏电量时有时无，取决于这次写入和 AOD 布局
        // 谁先跑到。
        StatusBarIconManager.onScreenStateChanged(screenOn)
        StatusBarRowManager.onScreenStateChanged(screenOn)
        BarClockManager.onScreenStateChanged(screenOn)
        if (screenOn) {
            TrioState.ensureDataActivitySampler()
            // 亮屏才注册电话回调并读一次；熄屏撤销，避免无谓的基带唤醒。
            TrioState.ensureTelephonyListeners()
            invalidateHosts()
            StatusBarIconManager.applyIconVisibility()
        } else {
            TrioState.onScreenHidden()
        }
    }

    fun invalidateHosts() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { invalidateHosts() }
            return
        }
        StatusBarRowManager.invalidateAll()
        BarClockManager.sync(TrioConfig.appearance())
    }

    /**
     * 只重画字形，不碰时钟：蓝牙电量这类「只有一格在变」的读数走这里。
     *
     * [invalidateHosts] 会顺手 [BarClockManager.sync]，而 sync 每次都会重算时钟排版并
     * 对时钟和它的父容器 requestLayout —— 一旦电量每几秒跳一格（TWS 左右耳+仓各自
     * 上报），整条状态栏就被反复重排，下拉明显掉帧。字形自己在 onDraw 里重读
     * TrioState，单独 invalidate 就够了。
     */
    fun invalidateGlyphs() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { invalidateGlyphs() }
            return
        }
        StatusBarRowManager.invalidateGlyphs()
    }

    /**
     * 反色变化走这里：重画行内视图 + 时钟换墨水色，但不跑时钟解算/排版。
     *
     * 下拉过程 refreshTint / onDarkChanged 逐帧回调；若走 [invalidateHosts]，
     * [BarClockManager.sync] 会因墨水色变化逐帧 solve + requestLayout 时钟和它的
     * 父容器，整条状态栏跟着逐帧重排——下拉必卡。颜色不影响排版，只换色重画。
     */
    fun invalidateForTint() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { invalidateForTint() }
            return
        }
        StatusBarRowManager.invalidateAll()
        BarClockManager.refreshInk()
    }

    fun hook(
        module: XposedModule,
        m: Method?,
        id: String,
        hooker: XposedInterface.Hooker,
    ): Int {
        if (m == null) {
            val reason = HookReport.missingReason()
            log(module, "skip $id: method not found ($reason)")
            HookReport.record(id, "", false, reason)
            return 0
        }
        val target = "${m.declaringClass.name}#${m.name}"
        return try {
            module.hook(m).setId(id).intercept { chain ->
                // 模块总开关是真正的「全部功能失效」闸门：关闭时所有 hook 一律透传，
                // 原生状态栏保持原样，设置里的其它改动也不会被任何 hook 采纳。
                if (!TrioConfig.appearance().enabled) {
                    chain.proceed()
                } else {
                    hooker.intercept(chain)
                }
            }
            HookReport.record(id, target, true)
            1
        } catch (t: Throwable) {
            log(module, "skip $id: $t")
            HookReport.record(id, target, false, "挂载异常：${t.javaClass.simpleName}: ${t.message}")
            0
        }
    }

    fun methodNamed(c: Class<*>?, name: String, arity: Int): Method? {        val found = if (c == null) {
            null
        } else {
            try {
                c.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.size == arity }
                    ?.also { it.isAccessible = true }
            } catch (ignored: Throwable) {
                null
            }
        }
        // 记下这次查找：hook() 没拿到方法时据此区分「类不存在」与「签名不匹配」。
        HookReport.noteMethod(c?.name, name, arity, found != null)
        return found
    }

    /**
     * 一个候选签名：`label` 只用于日志与诊断页，`find` 负责真正取方法。
     *
     * MagicOS 10 与 11 在同一处换了方法签名甚至换了类，单签名匹配必然有一代找不到。
     * 顺序固定为「先 OS11 现有签名、再 OS10 签名」，[hookAny] 逐个尝试。
     */
    class Sig(val label: String, val find: () -> Method?) {
        /**
         * 这个候选专用的回调；为空时用 [hookAny] 的默认回调。
         *
         * 参数语义随签名一起变的 hook（例如胶囊 5 参数版与避让控制器 6 参数版）需要
         * 各自解释参数，但仍然是同一个 hook id、同一次「全失败才 skip」。
         */
        var own: XposedInterface.Hooker? = null
    }

    /** 按声明类 + 方法名 + 精确参数类型匹配。 */
    fun sig(c: Class<*>?, name: String, vararg types: Class<*>): Sig {
        val label = buildString {
            append(c?.simpleName ?: "?").append('#').append(name).append('(')
            append(types.joinToString(",") { it.simpleName })
            append(')')
        }
        return Sig(label) {
            c?.declaredMethods?.firstOrNull { m ->
                m.name == name && m.parameterTypes.size == types.size &&
                    m.parameterTypes.indices.all { m.parameterTypes[it] == types[it] }
            }?.also { it.isAccessible = true }
        }
    }

    /** 只按参数个数匹配：参数类型在各代 ROM 上换了包名/类名（如 HwImageView）时用。 */
    fun sigArity(c: Class<*>?, name: String, arity: Int): Sig {
        val label = "${c?.simpleName ?: "?"}#$name($arity 个参数)"
        return Sig(label) {
            c?.declaredMethods?.firstOrNull { it.name == name && it.parameterTypes.size == arity }
                ?.also { it.isAccessible = true }
        }
    }

    /**
     * 多签名匹配：按顺序尝试 [sigs]，第一个命中即挂上；全部失败才记一条 skip，
     * 并把试过的每个签名写进原因，下次看日志就知道这一代 ROM 换成了什么。
     *
     * 顺序约定：调用方把 OS11 的现有签名排在前面，OS10 的兼容签名排在后面，
     * 因此在 OS11 上「第一个候选就命中」，行为与只有单签名时完全一致。
     */
    /**
     * 按 ROM 代次选择签名集合：[os11] 只给 11，[os10] 只给 10。
     *
     * [RomGen.Gen.UNKNOWN] 时把两组按「11 先、10 后」拼起来，等价于引入判定之前的
     * 逐个尝试行为，所以判定失败也不会让已有设备变差。
     */
    fun hookGen(
        module: XposedModule,
        id: String,
        os11: Array<Sig>,
        os10: Array<Sig>,
        hooker: XposedInterface.Hooker,
    ): Int {
        val sigs = when (RomGen.gen()) {
            RomGen.Gen.OS11 -> os11
            RomGen.Gen.OS10 -> os10
            RomGen.Gen.UNKNOWN -> os11 + os10
        }
        return hookAny(module, id, *sigs, hooker = hooker)
    }

    fun hookAny(
        module: XposedModule,
        id: String,
        vararg sigs: Sig,
        hooker: XposedInterface.Hooker,
    ): Int {
        val tried = ArrayList<String>(sigs.size)
        for (sig in sigs) {
            val m = try {
                sig.find()
            } catch (_: Throwable) {
                null
            }
            if (m == null) {
                tried += "✗ ${sig.label}"
                continue
            }
            if (hook(module, m, id, sig.own ?: hooker) > 0) {
                if (tried.isNotEmpty()) {
                    log(module, "hit $id: ${sig.label}（先试过：${tried.joinToString("，")}）")
                }
                return 1
            }
            // 方法找到了但挂不上：hook() 已经记过失败原因，不再继续试下一个。
            return 0
        }
        val reason = "所有签名都不匹配：" + tried.joinToString("；")
        log(module, "skip $id: $reason")
        HookReport.record(id, "", false, reason)
        return 0
    }

    fun log(module: XposedModule, msg: String) {        HookReport.appendLog(msg)
        try {
            module.log(LOG_INFO, TAG, msg)
        } catch (ignored: Throwable) {
            // logging must never break hook installation.
        }
    }

    /** Logs through the handle captured at install time. */
    fun log(priority: Int, msg: String) {
        HookReport.appendLog(msg)
        val module = sModule ?: return
        try {
            module.log(priority, TAG, msg)
        } catch (ignored: Throwable) {
            // logging must never break a config change.
        }
    }

    /** True when the user asked for verbose logging. */
    fun debugLog(): Boolean = TrioConfig.debugLog()
}
