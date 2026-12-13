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

import android.os.SystemClock
import io.github.libxposed.api.XposedModule
import io.github.odomu.honorduo.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 诊断快照：在 SystemUI 进程里把「每条 hook 挂没挂上、为什么没挂上、堆叠信号的探测
 * 结果、最近的日志」写进模块自己的远端偏好，设置 App 的「诊断信息」页直接读同一份
 * 文件，用来给用户和开发排查问题。
 *
 * 为什么必须走远端偏好：hook 跑在 com.android.systemui 进程（system uid），设置页跑在
 * 模块自己的进程，两边内存互不可见。libxposed 的 `getRemotePreferences` 就是为这种
 * 「目标进程写、模块 App 读」的通道准备的，文件落在模块的 shared_prefs 下。
 *
 * 开销：只在 SystemUI 启动时完整采集一次（本来就要跑的那些 hook 安装），日志只是
 * 把已有的 log 调用抄进一个环形缓冲；写盘按 [FLUSH_GAP_MS] 节流，默认关闭调试日志时
 * 几乎不会触发。设置页打开时**不再**触发任何 hook 侧动作，只读文件。
 */
internal object HookReport {

    /** 远端偏好组名，设置页读 `shared_prefs/diagnostics.xml` 用的就是它。 */
    const val PREFS = "diagnostics"

    /** 快照格式。两端的解析逻辑都以这个值为准，改格式要一起改。 */
    const val FORMAT = "1"

    const val KEY_FORMAT = "format"
    const val KEY_STAMP = "stamp"
    const val KEY_PID = "pid"
    const val KEY_INSTALLED = "installed"
    const val KEY_HOOKS = "hooks"
    const val KEY_STACKED = "stacked"
    const val KEY_LOGS = "logs"
    const val KEY_SIGNAL = "signal"
    const val KEY_WEATHER = "weather"

    /** SystemUI 侧的低频状态快照：Wi-Fi、电池、行布局、图标命中、天气开关等。 */
    const val KEY_STATUS = "status"

    /** 每条 hook 分组是否出现：OK / FAIL / 未尝试。 */
    const val KEY_HOOK_SUMMARY = "hook_summary"

    /** hook 行内的分隔符；类名/方法名里不会出现制表符。 */
    const val SEP = "\t"

    private const val MAX_LOGS = 200
    private const val FLUSH_GAP_MS = 15_000L

    private val lock = Any()

    @Volatile
    private var module: XposedModule? = null

    private val hooks = ArrayList<String>()
    private val stacked = ArrayList<String>()
    private val logs = ArrayDeque<String>()

    /** 最近一次信号采样的现场，单独一行给诊断页看。 */
    private var signalLine: String? = null

    /** 最近一次天气查询的现场：结果、数据、观测时间与失败原因。 */
    private var weatherLine: String? = null

    /** 低频状态快照；键是分组名，值是一行 `k=v k=v`。 */
    private val statusLines = LinkedHashMap<String, String>()

    /**
     * 每个 hook 分组「本应出现」的 id 前缀。诊断页据此把「ROM 不支持（FAIL）」
     * 和「根本没尝试（未尝试）」分开，而不是只看到一份缺项的列表。
     */
    private val EXPECTED_GROUPS = linkedMapOf(
        "honorduo-row" to "状态栏行",
        "honorduo-battery" to "电池",
        "honorduo-signal" to "信号图标",
        "honorduo-unit" to "制式单元",
        "honorduo-icon" to "状态图标",
        "honorduo-dual" to "双排信号",
        "honorduo-ccvol" to "音量条",
        "honorduo-shade" to "下拉面板",
        "honorduo-panel" to "面板展开",
        "honorduo-capsule" to "胶囊",
        "honorduo-bt" to "蓝牙电量",
        "stacked" to "堆叠信号",
    )

    /** 安装阶段调用过的 hook 数（含失败）。 */
    private var attempted = 0

    private var lastFlushAt = 0L
    private var flushQueued = false
    private var urgentFlushQueued = false
    private var retryScheduled = false

    /** 首次成功落盘是否已经记过日志，避免每次刷新都刷屏。 */
    private var wroteOnce = false

    /** 最近一次写盘失败的原因；写不进去时设置页读不到，所以同时进模块日志。 */
    private var lastWriteError: String? = null

    /** 安装结束后补写快照的延迟：足够让远端偏好就绪，又不至于让用户等太久。 */
    private const val RETRY_DELAY_MS = 5_000L

    private val worker by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "HonorDuoDiagnostics").apply { isDaemon = true }
        }
    }

    /** 最近一次反射查找的结果，用来判定 hook 没挂上的具体原因。 */
    private class Lookup(
        val className: String?,
        val classFound: Boolean,
        val methodName: String?,
        val arity: Int,
        val methodFound: Boolean,
    )

    private val lastLookup = ThreadLocal<Lookup?>()

    /** SystemUI 进程启动、开始装 hook 之前调用：清掉上一轮的记录。 */
    fun attach(module: XposedModule) {
        synchronized(lock) {
            this.module = module
            hooks.clear()
            stacked.clear()
            logs.clear()
            signalLine = null
            weatherLine = null
            statusLines.clear()
            attempted = 0
            lastFlushAt = 0L
            flushQueued = false
        }
        appendLog("attach pid=${android.os.Process.myPid()} ver=${BuildConfig.VERSION_NAME}")
    }

    fun noteClass(name: String, found: Boolean) {
        if (module == null) return
        lastLookup.set(Lookup(name, found, null, -1, false))
    }

    fun noteMethod(className: String?, name: String, arity: Int, found: Boolean) {
        if (module == null) return
        lastLookup.set(Lookup(className, className != null, name, arity, found))
    }

    /** 记录一条 hook 的最终结果。[target] 形如 `类名#方法名`。 */
    fun record(id: String, target: String, ok: Boolean, reason: String = "") {
        if (module == null) return
        val line = if (ok) {
            "OK$SEP$id$SEP$target"
        } else {
            "FAIL$SEP$id$SEP$target$SEP${reason.replace('\n', ' ').replace('\t', ' ')}"
        }
        synchronized(lock) {
            attempted++
            hooks.add(line)
        }
    }

    /**
     * 记录一组状态快照（低频调用，值不变时不写盘）。
     *
     * 快照只读取已经发布到内存里的字段，不额外采样；写入仍走 15 秒通用节流，
     * 不会因为电量百分比或 Wi-Fi 等级变化增加 hook 侧开销。
     */
    fun setStatus(section: String, line: String) {
        if (module == null) return
        val changed = synchronized(lock) {
            if (statusLines[section] == line) {
                false
            } else {
                statusLines[section] = line
                true
            }
        }
        if (changed) maybeFlush()
    }

    /** [TrioHooks.hook] 没拿到方法时，用上一次查找结果推出原因。 */
    fun missingReason(): String {
        val lookup = lastLookup.get() ?: return "未定位到目标方法"
        val className = lookup.className ?: return "未定位到目标类"
        if (!lookup.classFound) return "类不存在：$className"
        val methodName = lookup.methodName ?: return "方法不存在：$className"
        if (!lookup.methodFound) {
            return "方法签名不匹配：$className#$methodName(${lookup.arity} 个参数)"
        }
        return "未定位到目标方法"
    }

    fun addStacked(line: String) {
        if (module == null) return
        synchronized(lock) { stacked.add(line) }
    }

    /** 记录最近一次信号采样：订阅号、每槽原始 level、是否离线。 */
    fun setSignal(line: String) {
        if (module == null) return
        val changed = synchronized(lock) {
            if (signalLine == line) {
                false
            } else {
                signalLine = line
                true
            }
        }
        // 这一行是用户在诊断页要直接看的，不能等 15 秒的通用日志节流。
        if (changed) flushUrgent()
    }

    /** 记录最近一次天气查询：成功/失败原因、当前数据、观测时间。 */
    fun setWeather(line: String) {
        if (module == null) return
        val changed = synchronized(lock) {
            if (weatherLine == line) {
                false
            } else {
                weatherLine = line
                true
            }
        }
        if (changed) flushUrgent()
    }

    private fun flushUrgent() {
        synchronized(lock) {
            if (module == null || urgentFlushQueued) return
            urgentFlushQueued = true
        }
        worker.execute {
            try {
                flushNow()
            } catch (_: Throwable) {
                // 诊断写盘失败不能影响 hook 本身
            } finally {
                synchronized(lock) { urgentFlushQueued = false }
            }
        }
    }

    /** 日志环形缓冲。传入的文本已经是最终一行，不再附加时间。 */
    fun appendLog(message: String) {
        if (module == null) return
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(lock) {
            logs.addLast("$stamp $message")
            while (logs.size > MAX_LOGS) logs.removeFirst()
        }
        maybeFlush()
    }

    /** 安装流程结束：无视节流，立刻落一次盘；5 秒后再补一次。 */
    fun finish() {
        if (module == null) return
        worker.execute {
            runCatching { flushNow() }
        }
        // 部分 ROM 上刚注入时远端偏好还不可用（写盘静默失败），第一次落盘会丢。
        // 进程刚启动时没有别的写盘来源，这里补一次，保证快照不会整份缺席。
        if (retryScheduled) return
        retryScheduled = true
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            worker.execute { runCatching { flushNow() } }
        }, RETRY_DELAY_MS)
    }

    private fun maybeFlush() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (module == null || flushQueued) return
            if (now - lastFlushAt < FLUSH_GAP_MS) return
            flushQueued = true
        }
        worker.execute {
            try {
                flushNow()
            } catch (_: Throwable) {
                // 诊断写盘失败不能影响 hook 本身
            } finally {
                synchronized(lock) { flushQueued = false }
            }
        }
    }

    private fun flushNow() {
        val m = module ?: return
        val hookLines: String
        val stackedLines: String
        val logLines: String
        val signalText: String
        val weatherText: String
        val statusText: String
        val hookSummary: String
        val stamp: Long
        synchronized(lock) {
            hookLines = hooks.joinToString("\n")
            stackedLines = (stacked + StackedSignalHook.statsLines()).joinToString("\n")
            logLines = logs.joinToString("\n")
            signalText = signalLine.orEmpty()
            weatherText = weatherLine.orEmpty()
            statusText = statusLines.entries.joinToString("\n") { "${it.key}=${it.value}" }
            hookSummary = buildString {
                append("尝试=").append(attempted)
                EXPECTED_GROUPS.forEach { (prefix, label) ->
                    val state = hooks.firstOrNull { it.contains("\t$prefix") }
                        ?.substringBefore('\t') ?: "未尝试"
                    append(' ').append(label).append('=').append(state)
                }
            }
            stamp = System.currentTimeMillis()
            lastFlushAt = SystemClock.elapsedRealtime()
        }
        runCatching {
            val prefs = m.getRemotePreferences(PREFS)
            prefs.edit().apply {
                putString(KEY_FORMAT, FORMAT)
                putString(KEY_STAMP, stamp.toString())
                putString(KEY_PID, android.os.Process.myPid().toString())
                putString(KEY_INSTALLED, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                putString(KEY_HOOKS, hookLines)
                putString(KEY_STACKED, stackedLines)
                putString(KEY_LOGS, logLines)
                putString(KEY_SIGNAL, signalText)
                putString(KEY_WEATHER, weatherText)
                putString(KEY_STATUS, statusText)
                putString(KEY_HOOK_SUMMARY, hookSummary)
            }.commit()
        }.onSuccess {
            // 第一次成功落盘留一行：诊断页与 LSPosed 日志都能确认通道是通的。
            if (!wroteOnce) {
                wroteOnce = true
                TrioHooks.log(TrioHooks.LOG_INFO, "snapshot written, hooks=${hookLines.lineSequence().count()}")
            }
        }.onFailure {
            // 远端偏好失败以前完全静默，诊断页只会显示「全员为空」，看不出是哪一级
            // 断的；打进模块日志后，LSPosed 日志包里直接能看到异常类型。
            val detail = "${it.javaClass.simpleName}: ${it.message}"
            if (detail != lastWriteError) {
                lastWriteError = detail
                TrioHooks.log(TrioHooks.LOG_ERROR, "snapshot write failed: $detail")
            }
        }
    }
}
