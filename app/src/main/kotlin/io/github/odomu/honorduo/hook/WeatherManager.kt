/*
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.github.odomu.honorduo.model.TrioConfig
import io.github.odomu.honorduo.model.TrioState
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Manages real-time weather query from the MagicOS weather app.
 *
 * 数据来源是天气 App（包名 `com.hihonor.android.totemweather`）的 ContentProvider，
 * 它的 authority 是 `com.hihonor.android.weather`；两者不要混用。Provider 的
 * readPermission 是 signatureOrSystem 的 `ACCESS_WEATHERCLOCK_PROVIDER`，广播也带
 * 这个权限发送，而本模块只运行在 SystemUI（system uid）里，所以调用和接收都在
 * 有权限的进程内；接收器必须用 RECEIVER_EXPORTED 注册，否则 WEATHER_CHANGE 静默收不到。
 *
 * 下拉面板里的原生天气卡来自 SmartSpace 插件（`BcSmartspaceDataPlugin`），不是这个
 * Provider；本模块自己的状态栏/面板渲染继续走 Provider，刻意不去读 SmartSpace。
 */
internal object WeatherManager {

    private val WEATHER_AUTHORITY = "com.hihonor.android.weather"
    private val WEATHER_URI = "content://$WEATHER_AUTHORITY/weatherInfo".toUri()
    private val WEATHER_CALL_URIS = arrayOf(
        "content://$WEATHER_AUTHORITY".toUri(),
        WEATHER_URI,
    )
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "HonorDuo-Weather").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    private const val ACTION_WEATHER_CHANGE = "com.hihonor.android.action.WEATHER_CHANGE"
    private const val ACTION_WIDGET_CHANGE = "com.hihonor.android.action.WIDGET_CHANGE"
    private const val ACTION_CITYINFO_CHANGE = "com.hihonor.android.action.CITYINFO_CHANGE"
    private const val ACTION_CITYINFO_ADD = "com.hihonor.android.action.CITYINFO_ADD"
    private const val ACTION_CITYINFO_DELETE = "com.hihonor.android.action.CITYINFO_DELETE"
    private const val ACTION_TEMPERATURE_FORMAT_CHANGE =
        "com.hihonor.android.action.TEMPERATURE_FORMAT_CHANGE"

    private val WEATHER_KEYWORDS = arrayOf(
        "雷阵雨", "冰雹", "暴雨", "大雨", "中雨", "小雨", "雨夹雪", "阵雨", "雨",
        "暴雪", "大雪", "中雪", "小雪", "阵雪", "雪",
        "沙尘暴", "浮尘", "扬沙", "大雾", "雾", "霾", "阴", "多云", "晴",
    )

    data class WeatherData(val condition: String, val tempC: Int) {
        fun text(): String = "$condition ${tempC}°C"
        fun tempText(): String = "${tempC}°C"
    }

    @Volatile
    var data: WeatherData? = null
        private set

    @Volatile
    var currentWeather: String = ""
        private set

    @Volatile private var started = false
    @Volatile private var appContext: Context? = null

    /**
     * 最近一次查询尝试（本地时间）。失败后的重试节奏由它决定，不再借用数据时间戳。
     */
    @Volatile private var lastAttemptMs = 0L

    /** 最近一次成功拿到数据的本地时间；没有 observation_time 时用它判断过期。 */
    @Volatile private var fetchedAtMs = 0L

    /** JSON `observation_time` 解析出的毫秒时间戳；0 表示供应商没给。 */
    @Volatile private var observedAtMs = 0L

    /** 最近一次查询结果，写进诊断页。 */
    @Volatile private var probeStatus = "尚未查询"

    /**
     * 过期判定完全由我们自己算：优先 `observation_time`，没有就用本地取到数据的时间。
     * 这版 SystemUI 的 `isOverFourHours` 只有定义没有调用点，不能再依赖供应商的 TTL。
     */
    private const val CACHE_EXPIRY_MS = 4 * 60 * 60 * 1000L

    /** 还没有任何数据时的重试间隔：别让一次失败把天气锁死几个小时。 */
    private const val EMPTY_RETRY_MS = 10 * 60 * 1000L

    /** 非强制查询的最小间隔，避免观测时间过旧时被面板反复拉起。 */
    private const val RETRY_MIN_GAP_MS = 60_000L

    /** 面板/状态栏自行兜底刷新：供应商不 notify 时也能拿到新数据。 */
    private const val AUTO_REFRESH_MS = 15 * 60 * 1000L
    private const val SHADE_REFRESH_MIN_GAP_MS = 5 * 60 * 1000L
    @Volatile private var lastShadeRefresh = 0L
    @Volatile private var autoRefreshPosted = false

    /** 供应商连续 notify 的合并窗口：一串通知只查一次。 */
    private const val NOTIFY_DEBOUNCE_MS = 500L

    /**
     * 查询开始后的静默窗口。窗口内到达的通知以前是直接丢掉，结果就是：天气 App
     * 刚更新完、恰好撞上我们自己的一次查询，真正的 WEATHER_CHANGE 被吞掉，状态栏
     * 只能停在旧值直到 4 小时 TTL 或 15 分钟兜底。现在改成挂起，窗口结束补查一次。
     */
    private const val NOTIFY_SUPPRESS_MS = 1_500L

    /**
     * 广播触发的补查如果拿到的还是同一份数据，判定为「查询→notify→查询」的回响，
     * 30 秒内不再为通知重查；真实天气变化的间隔远大于这个窗口。
     */
    private const val ECHO_BACKOFF_MS = 30_000L

    @Volatile private var notifyScheduled = false
    @Volatile private var pendingNotify = false
    @Volatile private var suppressNotifyUntil = 0L
    @Volatile private var queryInFlight = false
    @Volatile private var lastBroadcastMs = 0L
    @Volatile private var lastBroadcastDetail = "未收到"
    @Volatile private var lastQueryChanged = false

    /** 诊断：接收器注册结果（UserHandle.ALL / 当前用户 / 失败原因）。 */
    @Volatile private var registration = "未注册"

    /** 诊断：最近一次查询的触发来源（启动/广播/面板/定时/亮屏/设置）。 */
    @Volatile private var lastTrigger = "无"

    /** 诊断：隐私声明当前是否被判定为未同意。 */
    @Volatile private var privacyBlocked = false

    /** 诊断：下拉面板最近一次应用天气的时间。 */
    @Volatile private var lastShadeWeatherMs = 0L

    fun start(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext ?: context
        appContext = app

        try {
            app.contentResolver.registerContentObserver(WEATHER_URI, true, object : ContentObserver(main) {
                override fun onChange(selfChange: Boolean) {
                    onProviderChanged(app)
                }
            })
        } catch (_: Throwable) {}

        try {
            val filter = IntentFilter().apply {
                addAction(ACTION_WEATHER_CHANGE)
                addAction(ACTION_WIDGET_CHANGE)
                addAction(ACTION_CITYINFO_CHANGE)
                addAction(ACTION_CITYINFO_ADD)
                addAction(ACTION_CITYINFO_DELETE)
                addAction(ACTION_TEMPERATURE_FORMAT_CHANGE)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    val action = intent?.action
                    val status = if (intent?.hasExtra("status") == true) {
                        intent.getIntExtra("status", -1)
                    } else {
                        null
                    }
                    // 先记下「到底有没有收到」，诊断页据此判断是收不到还是重查被挡。
                    lastBroadcastMs = System.currentTimeMillis()
                    lastBroadcastDetail = buildString {
                        append(action?.substringAfterLast('.') ?: "null")
                        if (status != null) append(" status=").append(status)
                    }
                    // WEATHER_CHANGE 带 status，只有 1 表示真实更新；其它是中间态。
                    if (action == ACTION_WEATHER_CHANGE && status != null && status != 1) {
                        return
                    }
                    onProviderChanged(app)
                }
            }
            // 天气 App 的广播可能以其它用户身份发出；SystemUI 是 system uid，
            // 优先注册 UserHandle.ALL，失败再退回当前用户。
            // Provider 的 readPermission / 广播权限是 signatureOrSystem 的
            // ACCESS_WEATHERCLOCK_PROVIDER，只在 SystemUI 进程内才能收到；注册必须用
            // RECEIVER_EXPORTED，否则系统会把它按「未导出」处理而静默丢掉 WEATHER_CHANGE。
            val registered = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val all = UserHandle::class.java.getField("ALL").get(null) as UserHandle
                    val userContext = Context::class.java.getMethod(
                        "createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType,
                    ).invoke(app, all, 0) as Context
                    ContextCompat.registerReceiver(
                        userContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED,
                    )
                    registration = "UserHandle.ALL / RECEIVER_EXPORTED"
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            if (!registered) {
                ContextCompat.registerReceiver(
                    app, receiver, filter, ContextCompat.RECEIVER_EXPORTED,
                )
                registration = "当前用户 / RECEIVER_EXPORTED"
            }
        } catch (t: Throwable) {
            registration = "注册失败：${t.javaClass.simpleName}: ${t.message}"
        }

        ScreenStateTracker.addListener { on ->
            if (on) onScreenOn(app)
        }

        fetchAsync(app, force = true, trigger = "启动")
        scheduleAutoRefresh()
    }

    /**
     * MagicOS 的天气供应商只在天气 App 自己拉取数据时 notify；模块不能假设它
     * 会主动推送。这里保持一条很轻的定时兜底（15 分钟、仅亮屏），没有通知也
     * 能重新读取供应商缓存，避免面板停在上一次打开天气 App 时的数据。
     */
    private fun scheduleAutoRefresh() {
        if (autoRefreshPosted) return
        autoRefreshPosted = true
        main.postDelayed(object : Runnable {
            override fun run() {
                if (!started) return
                val app = appContext
                if (app != null && ScreenStateTracker.isScreenOn) {
                    fetchAsync(app, trigger = "定时")
                }
                main.postDelayed(this, AUTO_REFRESH_MS)
            }
        }, AUTO_REFRESH_MS)
    }

    /**
     * 面板日期行重建时调用。打开下拉面板/通知中心后最多 5 分钟触发一次强制查询，
     * 让用户不必先点进天气 App 才能看到新数据。
     */
    fun onShadeDateLine() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastShadeRefresh < SHADE_REFRESH_MIN_GAP_MS) return
        val app = appContext ?: return
        if (!ScreenStateTracker.isScreenOn) return
        lastShadeRefresh = now
        fetchAsync(app, trigger = "面板")
    }

    /**
     * 供应商数据变化的唯一入口（内容观察 + 广播都走这里）。
     *
     * 与 ROM 原生 SystemUI 对齐：收到 WEATHER_CHANGE(status=1) 就重查 Provider，
     * 不能被 4 小时 TTL 或「一分钟一次」挡住。这里只保留两个轻量保护：
     *
     * 1. 500ms 合并窗口，一串通知只查一次；
     * 2. 查询进行中、或刚结束 1.5 秒内到达的通知挂起，窗口结束补查一次，而不是丢弃。
     *
     * 补查如果仍是同一份数据，判定为「查询 → notify → 查询」的回响，退避 30 秒。
     */
    private fun onProviderChanged(app: Context) {
        if (!ScreenStateTracker.isScreenOn) return
        if (notifyScheduled) {
            pendingNotify = true
            return
        }
        val now = SystemClock.elapsedRealtime()
        val quiet = suppressNotifyUntil - now
        // 长退避期（上一条通知已被判定为回响）直接忽略；短静默期挂起补查。
        if (quiet > NOTIFY_SUPPRESS_MS + 500L) return
        val wait = if (quiet > 0L) quiet + 50L else NOTIFY_DEBOUNCE_MS
        notifyScheduled = true
        main.postDelayed({
            notifyScheduled = false
            if (!ScreenStateTracker.isScreenOn) return@postDelayed
            if (queryInFlight) {
                pendingNotify = true
                return@postDelayed
            }
            pendingNotify = false
            // 供应商明确说数据变了：强制重查，绕过 TTL 与最小间隔。
            fetchAsync(app, force = true, fromBroadcast = true, trigger = "广播")
        }, wait)
    }

    fun onScreenOn(context: Context) {
        if (isStale(System.currentTimeMillis())) {
            fetchAsync(context, force = false, trigger = "亮屏")
        }
    }

    /**
     * 是否该重新查询。
     *
     * 有数据时按 `observation_time`（缺失时按本地取到数据的时间）计算 4 小时过期；
     * 没有数据时按「上次尝试」10 分钟重试。一分钟内的重复调用一律跳过，避免面板
     * 重建时把同一次查询打成串。
     */
    private fun isStale(now: Long): Boolean {
        if (now - lastAttemptMs < RETRY_MIN_GAP_MS) return false
        if (data == null) return now - lastAttemptMs >= EMPTY_RETRY_MS
        val reference = if (observedAtMs > 0L) observedAtMs else fetchedAtMs
        return now - reference >= CACHE_EXPIRY_MS
    }

    fun fetchAsync(
        context: Context,
        force: Boolean = false,
        fromBroadcast: Boolean = false,
        trigger: String = "面板",
    ) {
        // Suspend weather queries during screen-off to eliminate battery drain
        if (!ScreenStateTracker.isScreenOn) return
        val a = TrioConfig.appearance()
        if (!a.enabled || (!a.clockWeather && !a.shadeWeather)) return
        val now = System.currentTimeMillis()
        if (!force && !isStale(now)) return
        lastAttemptMs = now
        lastTrigger = trigger
        queryInFlight = true
        executor.execute {
            if (!ScreenStateTracker.isScreenOn) {
                queryInFlight = false
                return@execute
            }
            // 查询本身可能让供应商再 notify 一次：先开静默窗口，回响不再触发查询。
            suppressNotifyUntil = SystemClock.elapsedRealtime() + NOTIFY_SUPPRESS_MS
            val probe = try {
                queryWeather(context)
            } catch (t: Throwable) {
                Probe(null, detail = "异常：${t.javaClass.simpleName}")
            }
            val stamp = System.currentTimeMillis()
            probeStatus = probe.detail
            val queried = probe.data
            if (queried != null) {
                observedAtMs = probe.observedAt
                fetchedAtMs = stamp
                lastQueryChanged = queried != data
                if (lastQueryChanged) {
                    data = queried
                    currentWeather = queried.text()
                    TrioState.sWeather = queried.text()
                    main.post {
                        val a = TrioConfig.appearance()
                        // 只有状态栏时钟会用天气参与字形排版；只开通知中心天气时再跑
                        // 一遍 sync，等于在面板动画里白排一次整条状态栏。
                        if (a.clockWeather) BarClockManager.sync(a)
                        ShadeHook.onWeatherChanged()
                    }
                }
            }
            // 广播驱动的补查拿到的还是同一份数据：按回响处理，退避一段时间再接收通知，
            // 避免供应商在每次读取后都 notify 时形成循环。
            if (fromBroadcast && queried != null && !lastQueryChanged) {
                suppressNotifyUntil = SystemClock.elapsedRealtime() + ECHO_BACKOFF_MS
            }
            // null 只表示「这次没取到」，不代表没有天气：保留上一份数据，并把原因
            // 写进诊断页（隐私声明未同意 / AMS 协议未确认 / Provider 返回空）。
            HookReport.setWeather(diagnosticLine(context))
            queryInFlight = false
            // 查询期间到达的通知没有丢：补一次。
            if (pendingNotify) {
                pendingNotify = false
                main.postDelayed({ onProviderChanged(context) }, 200L)
            }
        }
    }

    /** 诊断页的一行：结果、当前数据、观测时间、最后广播/成功查询时间，以及进程/uid。 */
    private fun diagnosticLine(context: Context): String {
        val d = data
        val dataPart = if (d == null) "无数据" else d.text()
        val obs = if (observedAtMs > 0L) formatTime(observedAtMs) else "无 observation_time"
        val reference = if (observedAtMs > 0L) observedAtMs else fetchedAtMs
        val age = if (reference <= 0L) "未知" else ageText(reference)
        val broadcast = if (lastBroadcastMs > 0L) {
            "${formatTime(lastBroadcastMs)}（$lastBroadcastDetail）"
        } else {
            "未收到"
        }
        val query = if (fetchedAtMs > 0L) formatTime(fetchedAtMs) else "无成功查询"
        val panel = if (lastShadeWeatherMs > 0L) formatTime(lastShadeWeatherMs) else "未应用"
        val a = TrioConfig.appearance()
        val switches = "clock=${if (a.clockWeather) "on" else "off"} " +
            "shade=${if (a.shadeWeather) "on" else "off"}"
        val self = "${context.packageName}(${android.os.Process.myUid()})"
        return "$probeStatus · 数据=$dataPart · obs=$obs · 年龄=$age · 广播=$broadcast · " +
            "查询=$query · 注册=$registration · 触发=$lastTrigger · 开关=$switches · " +
            "隐私=${if (privacyBlocked) "未同意" else "ok"} · 面板=$panel · 进程=$self"
    }

    /** 数据年龄，粗到分钟就够：判断的是「是不是几小时前的旧值」。 */
    private fun ageText(reference: Long): String {
        val minutes = (System.currentTimeMillis() - reference).coerceAtLeast(0L) / 60_000L
        return when {
            minutes < 1L -> "<1m"
            minutes < 60L -> "${minutes}m"
            else -> "${minutes / 60}h${minutes % 60}m"
        }
    }

    /** 下拉面板把天气拼进日期行时调用；只记时间，供诊断页判断面板侧是否拿到数据。 */
    fun onShadeWeatherApplied() {
        lastShadeWeatherMs = System.currentTimeMillis()
    }

    /**
     * 不触发查询也能看到的天气侧状态。
     *
     * 由 [TrioHooks] 的低频状态快照调用：注册结果、最近触发来源、两个开关、隐私
     * 声明与面板最近应用时间都在注册/查询时已经写好，这里只做字符串拼接。
     */
    fun statusLine(): String {
        val a = TrioConfig.appearance()
        val panel = if (lastShadeWeatherMs > 0L) formatTime(lastShadeWeatherMs) else "未应用"
        return "enabled=${a.enabled} clock=${a.clockWeather} shade=${a.shadeWeather} " +
            "注册=$registration · 触发=$lastTrigger · " +
            "隐私=${if (privacyBlocked) "未同意" else "ok"} · 面板=$panel"
    }

    private fun formatTime(millis: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date(millis))

    /**
     * Re-reads the weather after a settings change that could turn the feature on.
     */
    fun onConfigChanged(context: Context) {
        val a = TrioConfig.appearance()
        if (a.enabled && (a.clockWeather || a.shadeWeather)) {
            fetchAsync(context, force = true, trigger = "设置")
        }
    }

    /** 一次查询的结果：数据 + 观测时间 + 失败原因，失败时 data 为 null。 */
    private data class Probe(
        val data: WeatherData?,
        val observedAt: Long = 0L,
        val detail: String,
    )

    /**
     * Provider 在两种情况下会直接返回 null 且不广播：用户没同意天气隐私声明
     * （`weather_secret_notify_remind` == 1），以及 AMS 协议未确认。前者可以提前
     * 判定，后者只能从「call 返回 null」推断；两种都保留上一份数据，并把原因写进诊断。
     */
    private fun queryWeather(context: Context): Probe {
        val declined = privacyDeclined(context)
        privacyBlocked = declined
        if (declined) {
            return Probe(null, detail = "null · 天气隐私声明未同意（weather_secret_notify_remind=1）")
        }
        val call = queryFromCall(context)
        if (call.data != null) return call
        val cursor = queryFromCursor(context)
        if (cursor.data != null) return cursor
        return Probe(null, detail = "${call.detail}；${cursor.detail}")
    }

    private fun privacyDeclined(context: Context): Boolean = try {
        android.provider.Settings.Secure.getInt(
            context.contentResolver, "weather_secret_notify_remind", 0,
        ) == 1
    } catch (_: Throwable) {
        false
    }

    /**
     * Queries weather via the system weather provider's `call` method (MagicOS
     * standard). Some ROMs expose current weather only through this call and leave
     * the cursor table empty, so the call is tried first.
     */
    private fun queryFromCall(context: Context): Probe {
        val cr = context.contentResolver ?: return Probe(null, detail = "无 ContentResolver")
        var detail = "call 返回 null（AMS 协议未确认或 Provider 未就绪）"
        for (uri in WEATHER_CALL_URIS) {
            for (cityType in intArrayOf(10, 15)) {
                val bundle = runCatching {
                    val extras = android.os.Bundle().apply {
                        putInt("city_type", cityType)
                        putInt("dayAndNightWeather", 1)
                    }
                    cr.call(uri, "query_home_city_weather", null, extras)
                }.getOrNull() ?: continue
                val json = bundle.getString("key_home_city_weather")
                    ?.takeIf { it.isNotEmpty() }
                    ?: run {
                        detail = "call 无 key_home_city_weather"
                        continue
                    }
                val parsed = parseCallJson(json)
                if (parsed.data != null) return parsed
                detail = parsed.detail
            }
        }
        return Probe(null, detail = detail)
    }

    private fun parseCallJson(json: String): Probe {
        val root = runCatching { org.json.JSONObject(json) }.getOrNull()
            ?: return Probe(null, detail = "JSON 解析失败")
        val days = root.optJSONArray("weather")
            ?: return Probe(null, detail = "JSON 无 weather 数组")
        val dayItems = (0 until days.length()).mapNotNull { days.optJSONObject(it) }
        val today = dayItems.firstOrNull { it.optInt("day_index") == 1 }
            ?: return Probe(null, detail = "JSON 无 day_index=1")

        val now = System.currentTimeMillis()
        val sunrise = today.optLong("sunrise_time")
        val sunset = today.optLong("sunset_time")
        val isNight = sunrise > 0L && sunset > 0L && (now < sunrise || now > sunset)
        val prefix = if (isNight) "night_" else ""

        val temp = today.optDouble("${prefix}current_temperature", Double.NaN)
            .takeIf { !it.isNaN() }
            ?: return Probe(null, detail = "JSON 无当前温度")
        val fahrenheit = root.optString("temp_unit").equals("F", true)
        val condition = today.optString("${prefix}weather_native_des").trim()
            .takeIf { it.isNotEmpty() }
            ?: mapIconToCondition(today.optInt("${prefix}weather_icon", -1))

        val tempC = if (fahrenheit) ((temp - 32.0) * 5.0 / 9.0).roundToInt() else temp.roundToInt()
        return Probe(WeatherData(condition, tempC), observationOf(root, today), "ok")
    }

    /** `observation_time`：秒或毫秒都见过，统一成毫秒；没有时返回 0。 */
    private fun observationOf(root: org.json.JSONObject, today: org.json.JSONObject): Long {
        val raw = root.optLong("observation_time", 0L).takeIf { it > 0L }
            ?: today.optLong("observation_time", 0L)
        if (raw <= 0L) return 0L
        return if (raw < 100_000_000_000L) raw * 1000L else raw
    }

    /** Fallback query via ContentProvider table cursor. */
    private fun queryFromCursor(context: Context): Probe {
        val cr = context.contentResolver ?: return Probe(null, detail = "cursor 不可用")
        val cursor = runCatching {
            cr.query(
                WEATHER_URI,
                arrayOf("temperature", "weather_text", "weather_icon", "mobile_link", "update_time"),
                null, null,
                "update_time DESC LIMIT 1",
            )
        }.getOrNull() ?: return Probe(null, detail = "cursor 查询失败")
        cursor.use {
            if (!it.moveToFirst()) return Probe(null, detail = "cursor 无数据")
            val tempIdx = it.getColumnIndex("temperature")
            val iconIdx = it.getColumnIndex("weather_icon")
            val textIdx = it.getColumnIndex("weather_text")
            val linkIdx = it.getColumnIndex("mobile_link")
            val timeIdx = it.getColumnIndex("update_time")

            val tempVal = if (tempIdx >= 0 && !it.isNull(tempIdx)) it.getFloat(tempIdx) else Float.NaN
            if (tempVal.isNaN()) return Probe(null, detail = "cursor 无温度")

            val tempC = if (tempVal > 45f) {
                ((tempVal - 32f) * 5f / 9f).roundToInt()
            } else {
                tempVal.roundToInt()
            }

            var condition: String? = null
            if (textIdx >= 0 && !it.isNull(textIdx)) {
                val t = it.getString(textIdx)
                if (!t.isNullOrBlank()) condition = t.trim()
            }

            if (condition == null && linkIdx >= 0 && !it.isNull(linkIdx)) {
                condition = parseConditionFromLink(it.getString(linkIdx))
            }

            if (condition == null && iconIdx >= 0 && !it.isNull(iconIdx)) {
                condition = mapIconToCondition(it.getInt(iconIdx))
            }

            val observed = if (timeIdx >= 0 && !it.isNull(timeIdx)) {
                observationOf(it.getLong(timeIdx))
            } else {
                0L
            }

            return Probe(WeatherData(condition ?: "晴", tempC), observed, "ok")
        }
    }

    private fun observationOf(raw: Long): Long {
        if (raw <= 0L) return 0L
        return if (raw < 100_000_000_000L) raw * 1000L else raw
    }

    private fun parseConditionFromLink(link: String?): String? {
        if (link == null) return null
        val idx = link.indexOf("diffSummary=")
        if (idx < 0) return null
        val start = idx + 12
        var end = link.indexOf('&', start)
        if (end < 0) end = link.length
        val decoded = runCatching { URLDecoder.decode(link.substring(start, end), "UTF-8") }.getOrNull() ?: return null
        return WEATHER_KEYWORDS.firstOrNull { decoded.contains(it) }
    }

    private fun mapIconToCondition(icon: Int): String = when (icon) {
        1, 2, 33 -> "晴"
        3, 4, 34, 47 -> "多云"
        7, 8, 35, 46 -> "阴"
        11, 45 -> "雾"
        in 14..15 -> "雷阵雨"
        in 16..20, 12, 13, 75 -> "雨"
        in 21..25 -> "雪"
        in 26..29 -> "沙尘"
        in 30..32 -> "霾"
        else -> "晴"
    }
}
