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

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.libxposed.api.XposedModule
import io.github.odomu.honorduo.model.Prefs
import io.github.odomu.honorduo.model.TrioAppearance
import io.github.odomu.honorduo.model.TrioConfig
import io.github.odomu.honorduo.render.TrioGeometry
import io.github.odomu.honorduo.render.TrioRenderer
import io.github.odomu.honorduo.render.WeatherIconDrawer
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Calendar
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 状态栏时钟：在原生时钟的盒子里加一行附加内容（星期/日期/农历/天气）。
 *
 * 路线与 HonorDuo 798782b 一致：hook 原生时钟自己的 `onMeasure`/`onDraw`，
 * 盒子沿用它的 padding 与宽度，就地绘制。区别在于**时间由宿主自己画**：
 *
 * - `onMeasure` 先让原生时钟量完自己，再在原高度上加一行附加内容、按需要加宽；
 *   第一帧布局就是「时间行 + 附加行」的完整高度，不存在先窄后宽的二次布局。
 * - `onDraw` 调原生绘制，时间用的是宿主自己的文本、typeface、textSize、
 *   textScaleX、letterSpacing、颜色，一个参数都不改、一点缩放都不做；只把
 *   画布平移回它本来的位置，再把附加行画在时间上方。
 * - `clockSize` / `clockWeight` 只作用于附加行，时间不受影响。
 */
internal object BarClockManager {

    private const val BAR_CLOCK_CLIP_DEPTH = 3
    private const val BAR_CLOCK_WIDTH_SHARE = 0.35f

    /**
     * Gap between the pieces of the caption row - date, lunar, weekday, weather - as a
     * share of their text size.
     */
    private const val BAR_CLOCK_WORD_GAP = 0.16f
    private const val BAR_CLOCK_LINE_SPACING = 0.86f
    private const val BAR_CLOCK_MINUTE_LAG_MS = 250L
    private const val BAR_CLOCK_PERIOD_MS = 60_000L

    /** 诊断日志开关：定位完「收起控制中心后附加行晚一帧」后置回 false。 */
    private const val CLOCK_LOG = false
    private const val CLOCK_TAG = "HonorDuoClock"
    private var sLastMeasureLog = ""
    private var sLastDrawKey = ""
    private var sAttachCount = 0

    private fun clockMeasureLog(msg: String) {
        if (!CLOCK_LOG) return
        if (msg == sLastMeasureLog) return
        sLastMeasureLog = msg
        android.util.Log.i(CLOCK_TAG, msg)
    }

    private fun clockDrawLog(key: String) {
        if (!CLOCK_LOG) return
        if (key == sLastDrawKey) return
        sLastDrawKey = key
        android.util.Log.i(CLOCK_TAG, key)
    }

    /** 每颗原生时钟一份渲染器：它只算附加行，时间仍由原生时钟自己画。 */
    private val sClocks = WeakHashMap<TextView, BarClockRenderer>()

    /** 被本模块放开裁剪的父容器，以及它们原来的裁剪标志。 */
    private val sClipped = WeakHashMap<ViewGroup, BooleanArray>()

    private val sHandler = Handler(Looper.getMainLooper())
    private val sTick = Runnable { sync() }

    private var sClockClass: Class<*>? = null
    private var sSetMeasuredDimension: Method? = null

    private var sOperatorWidth: Field? = null
    private var sPaddingLeft: Field? = null
    private var sPaddingRight: Field? = null

    /** 日期/星期/农历在同一个分钟内的复用，避免每次 measure 都重新格式化。 */
    private var sTexts: Array<String>? = null
    private var sTextsBucket = Long.MIN_VALUE
    private var sTextsKey = -1

    fun install(module: XposedModule, clockClass: Class<*>): Int {
        sClockClass = clockClass
        seedStatus()
        val measure = clockMethod(clockClass, "onMeasure", 2)
        val draw = clockMethod(clockClass, "onDraw", 1)
        sSetMeasuredDimension = Refl.method(
            View::class.java, "setMeasuredDimension",
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
        )
        var count = 0
        // 两个方法必须成对接管：只加高度不改绘制会留下一条空带，只改绘制不加高度
        // 则附加行会被原生盒子裁掉。
        if (measure != null && draw != null && sSetMeasuredDimension != null) {
            count += TrioHooks.hook(module, measure, "honorduo-clock-measure") { chain ->
                val result = chain.proceed()
                val native = chain.thisObject as? TextView
                val a = TrioConfig.appearance()
                if (native != null && isBarClock(native) && usesRenderer(native, a)) {
                    val widthSpec = (chain.getArg(0) as? Number)?.toInt() ?: return@hook result
                    val heightSpec = (chain.getArg(1) as? Number)?.toInt() ?: return@hook result
                    val renderer = sClocks.getOrPut(native) { BarClockRenderer() }
                    allowOverflow(native)
                    renderer.apply(a, native)
                    val nativeH = native.measuredHeight
                    renderer.measure(native, View.MeasureSpec.getSize(widthSpec))
                    // 高度直接沿用原生测量结果：不向父容器要更多高度，过渡期被
                    // EXACTLY 夹短也不会把附加行夹掉。
                    invokeSetMeasured(native, renderer.boxWidth, nativeH)
                    clockMeasureLog(
                        "measure ${View.MeasureSpec.toString(heightSpec)} " +
                            "native=${native.measuredWidth}x$nativeH " +
                            "box=${renderer.boxWidth}x${renderer.boxHeight} " +
                            "overflow=${renderer.overflowWidth} " +
                            "text=${native.textSize} capSize=${renderer.debugCaptionSize} " +
                            "capLine=${renderer.debugCaptionLine}",
                    )
                }
                result
            }
            count += TrioHooks.hook(module, draw, "honorduo-clock-draw") { chain ->
                val native = chain.thisObject as? TextView
                if (native == null || !isBarClock(native)) {
                    chain.proceed()
                } else {
                    val a = TrioConfig.appearance()
                    val renderer = if (usesRenderer(native, a)) sClocks[native] else null
                    val canvas = chain.getArg(0) as? Canvas
                    if (renderer != null && canvas != null) {
                        clockDrawLog(
                            "draw caption capSize=${renderer.debugCaptionSize} " +
                                "line=${renderer.debugCaptionLine} h=${native.height}",
                        )
                        // 时间仍由宿主画：平移画布只挪位置（补偿加宽的对齐差 + 用户设的
                        // 水平位移），字号、字重、字宽、字距与文字本身都不变。
                        val save = canvas.save()
                        try {
                            canvas.translate(renderer.drawDx(native) + renderer.timeShift(), 0f)
                            chain.proceed()
                        } finally {
                            canvas.restoreToCount(save)
                        }
                        renderer.drawCaption(canvas, native)
                        null
                    } else {
                        clockDrawLog("draw native only")
                        chain.proceed()
                    }
                }
            }
        }
        count += TrioHooks.hook(
            module, TrioHooks.methodNamed(clockClass, "onAttachedToWindow", 0),
            "honorduo-clock-face",
        ) { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is TextView) {
                if (!StatusBarIconManager.idsResolved) {
                    StatusBarIconManager.resolveIds(self.resources)
                }
                if (self.id == StatusBarIconManager.clockId) {
                    if (self.typeface != null) {
                        TrioRenderer.adoptSystemTypeface(self.typeface)
                        TrioHooks.invalidateHosts()
                    }
                    sAttachCount++
                    if (CLOCK_LOG) {
                        android.util.Log.i(
                            CLOCK_TAG,
                            "attach #$sAttachCount id=${self.id} text=${self.textSize} " +
                                "w=${self.width} h=${self.height}",
                        )
                    }
                    noteNativeClock(self)
                    sync(TrioConfig.appearance())
                }
            }
            result
        }
        count += TrioHooks.hook(
            module, TrioHooks.methodNamed(clockClass, "onDetachedFromWindow", 0),
            "honorduo-clock-detach",
        ) { chain ->
            val result = chain.proceed()
            val self = chain.thisObject
            if (self is TextView) {
                val removed = sClocks.remove(self)
                if (removed != null && sClocks.isEmpty()) restoreOverflow()
                if (removed != null) scheduleTick()
            }
            result
        }
        return count
    }

    /** 供诊断页确认「时钟接管有没有跑起来」：先写一条未挂载的底，sync 后再更新。 */
    fun seedStatus() {
        HookReport.setStatus("clock", "mounted=0 caption=off")
    }

    /**
     * 在时钟类及其父类里找方法，但**不越过 `View`**。
     *
     * 接管 measure/draw 必须落在时钟类自己或 `TextView` 上；一路走到 `View`
     * 就成了「系统界面里每一个 View 的 measure 都过一遍模块」。找不到就一个都
     * 不挂，保持原生时钟。
     */
    private fun clockMethod(cls: Class<*>, name: String, arity: Int): Method? {
        var k: Class<*>? = cls
        while (k != null && k != View::class.java && k != Any::class.java) {
            val found = k.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.size == arity
            }
            if (found != null) {
                found.isAccessible = true
                return found
            }
            k = k.superclass
        }
        return null
    }

    private fun invokeSetMeasured(view: View, width: Int, height: Int) {
        try {
            sSetMeasuredDimension?.invoke(view, width, height)
        } catch (_: Throwable) {
        }
    }

    private fun isBarClock(clock: TextView): Boolean {
        val cls = sClockClass ?: return false
        return cls.isInstance(clock) && clock.id == StatusBarIconManager.clockId
    }

    fun hookPivotXY(module: XposedModule, cl: ClassLoader): Int {
        val controllerCls = Refl.cls("com.android.systemui.statusbar.phone.HnPhoneStatusBarAnimController", cl)
            ?: return 0
        val contentsCls = Refl.cls("com.android.systemui.statusbar.HwStatusbarContents", cl)
        val method = TrioHooks.methodNamed(controllerCls, "setPivotXY", 3) ?: return 0
        sOperatorWidth = Refl.field(controllerCls, "mOperatorViewWidth")
        sPaddingLeft = Refl.field(contentsCls, "mCurrentPaddingLeft")
        sPaddingRight = Refl.field(contentsCls, "mCurrentPaddingRight")
        return TrioHooks.hook(module, method, "honorduo-pivot") { chain ->
            val first = chain.getArg(0) as? ViewGroup
            val second = chain.getArg(1) as? ViewGroup
            if (first != null && second != null) {
                setPivotXY(
                    chain.thisObject, first, second,
                    chain.getArg(2) as? Boolean ?: false,
                )
            }
            null
        }
    }

    private fun setPivotXY(controller: Any?, a: ViewGroup, b: ViewGroup, operator: Boolean) {
        val res = a.resources
        val rtl = b.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val clockId = StatusBarIconManager.clockId
        val clock = if (clockId != 0) b.findViewById<View>(clockId) else null
        val left = if (rtl) (Refl.get(sPaddingLeft, b) as? Number)?.toInt() ?: 0 else clock?.left ?: 0
        val right = if (rtl) clock?.right ?: 0 else b.width - ((Refl.get(sPaddingRight, b) as? Number)?.toInt() ?: 0)
        val operatorId = res.getIdentifier("operator_name_container", "id", b.context.packageName)
        val systemIconId = res.getIdentifier("system_icon_area", "id", b.context.packageName)
        val operatorWidth = (Refl.get(sOperatorWidth, controller) as? Number)?.toFloat() ?: 0f

        val count = min(a.childCount, b.childCount)
        for (i in 0 until count) {
            val from = a.getChildAt(i) ?: continue
            val to = b.getChildAt(i) ?: continue
            val mirrored = (to.layoutDirection == View.LAYOUT_DIRECTION_RTL) == (systemIconId != 0 && to.id == systemIconId)
            from.pivotX = when {
                !mirrored && operator && operatorId != 0 && from.id == operatorId -> operatorWidth
                !mirrored -> (right - to.left).toFloat()
                operator && operatorId != 0 && from.id == operatorId -> 0f
                else -> (left - to.left).toFloat()
            }
            from.pivotY = to.height / 2f
        }
    }

    fun noteNativeClock(clock: TextView) {
        if (!StatusBarIconManager.idsResolved) {
            StatusBarIconManager.resolveIds(clock.resources)
        }
        if (clock.id != StatusBarIconManager.clockId) return
        sClocks.getOrPut(clock) { BarClockRenderer() }
    }

    /**
     * 原生时钟此刻的文字颜色，即这条状态栏的「墨色」。
     *
     * 电池那条取色链（`mTintColor` → 边框 `mDefaultColor`）在 MagicOS 10 上整条断掉
     * 时，这是仍然有效的同源读数：时钟就在同一条栏里，反色时和图标一起变色。0 表示
     * 还没拿到时钟。
     */
    fun nativeInk(): Int {
        val clock = sClocks.keys.firstOrNull { it.isAttachedToWindow } ?: return 0
        return try {
            clock.currentTextColor
        } catch (_: Throwable) {
            0
        }
    }

    fun sync(a: TrioAppearance = TrioConfig.appearance()) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { sync(a) }
            return
        }
        try {
            syncNow(a)
        } catch (_: Throwable) {}
    }

    /** 反色只换墨水色：不重新解算、不 requestLayout。 */
    fun refreshInk() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { refreshInk() }
            return
        }
        val a = TrioConfig.appearance()
        for ((native, renderer) in sClocks) {
            val ink = native.currentTextColor
            val isDark = TrioRenderer.isDarkBackground(ink)
            renderer.refreshInk(
                ink,
                weekdayColor = if (isDark) a.clockWeekdayColorOnDark else a.clockWeekdayColorOnLight,
                dateColor = if (isDark) a.clockDateColorOnDark else a.clockDateColorOnLight,
                lunarColor = if (isDark) a.clockLunarColorOnDark else a.clockLunarColorOnLight,
                weatherColor = if (isDark) a.clockWeatherColorOnDark else a.clockWeatherColorOnLight,
            )
        }
    }

    private fun syncNow(a: TrioAppearance) {
        val detached = ArrayList<TextView>()
        for ((native, renderer) in sClocks) {
            if (!native.isAttachedToWindow) {
                detached.add(native)
                continue
            }
            if (usesRenderer(native, a)) {
                if (renderer.apply(a, native)) native.requestLayout()
            }
            native.invalidate()
        }
        for (native in detached) {
            sClocks.remove(native)
        }
        if (sClocks.isEmpty()) restoreOverflow()
        reportClockStatus(a)
        scheduleTick()
    }

    /** 诊断页的一行：挂载了几颗原生时钟、附加行此刻是否在画。 */
    private fun reportClockStatus(a: TrioAppearance) {
        val mounted = sClocks.keys.count { it.isAttachedToWindow }
        val caption = a.enabled && !StatusBarRowManager.suppressed && !a.barClockHidden &&
            a.drawsBarClock() && !(a.glyph && a.hidesStatusClock())
        HookReport.setStatus(
            "clock",
            "mounted=$mounted caption=${if (caption) "on" else "off"}",
        )
    }

    fun onScreenStateChanged(screenOn: Boolean) {
        if (!screenOn) {
            sHandler.removeCallbacks(sTick)
        } else {
            sync(TrioConfig.appearance())
        }
    }

    /** 行布局时的一次兜底：时钟已在树里但还没登记（例如宿主换了时钟类实例）。 */
    fun requestOnLayout(a: TrioAppearance = TrioConfig.appearance()) {
        if (!a.enabled || a.barClockHidden || !a.drawsBarClock() ||
            StatusBarRowManager.suppressed || (a.glyph && a.hidesStatusClock())
        ) {
            return
        }
        if (sClocks.keys.any { it.isAttachedToWindow }) return
        val clockId = StatusBarIconManager.clockId
        if (clockId == 0) return
        val clock = StatusBarIconManager.contentsViewGroup?.findViewById<View>(clockId) as? TextView
        if (clock != null) {
            noteNativeClock(clock)
            sync(a)
        }
    }

    private fun usesRenderer(clock: TextView, a: TrioAppearance): Boolean =
        a.enabled && !StatusBarRowManager.suppressed && !a.barClockHidden &&
            a.drawsBarClock() && !(a.glyph && a.hidesStatusClock()) && isBarClock(clock)

    private fun allowOverflow(view: View) {
        var parent = view.parent as? ViewGroup
        var depth = 0
        while (parent != null && depth < BAR_CLOCK_CLIP_DEPTH) {
            if (!sClipped.containsKey(parent)) {
                sClipped[parent] = booleanArrayOf(parent.clipChildren, parent.clipToPadding)
            }
            parent.clipChildren = false
            parent.clipToPadding = false
            parent = parent.parent as? ViewGroup
            depth++
        }
    }

    private fun restoreOverflow() {
        for ((group, flags) in sClipped) {
            group.clipChildren = flags[0]
            group.clipToPadding = flags[1]
        }
        sClipped.clear()
    }

    private fun scheduleTick() {
        sHandler.removeCallbacks(sTick)
        if (!ScreenStateTracker.isScreenOn) return
        val a = TrioConfig.appearance()
        if (!a.enabled || !a.drawsBarClock()) return
        if (sClocks.keys.none { it.isAttachedToWindow && usesRenderer(it, a) }) return
        sHandler.postDelayed(sTick, millisToNextMinute())
    }

    private fun millisToNextMinute(): Long {
        val now = Calendar.getInstance()
        val elapsed = now.get(Calendar.SECOND) * 1000L + now.get(Calendar.MILLISECOND)
        return max(1L, BAR_CLOCK_PERIOD_MS - elapsed + BAR_CLOCK_MINUTE_LAG_MS)
    }

    /** 日期/星期/农历，同一分钟内复用：行布局与下拉动画都可能反复来问。 */
    private fun barTexts(a: TrioAppearance): Array<String> {
        val bucket = System.currentTimeMillis() / BAR_CLOCK_PERIOD_MS
        val key = (if (a.clockDate) 1 else 0) or
            (if (a.clockWeekday) 2 else 0) or
            (if (a.clockLunar) 4 else 0) or
            (a.clockDateFormat shl 3) or (a.clockWeekdayFormat shl 6)
        val cached = sTexts
        if (cached != null && bucket == sTextsBucket && key == sTextsKey) return cached
        val texts = ClockTicker.barTexts(
            a.clockDate, a.clockWeekday, a.clockDateFormat, a.clockWeekdayFormat,
            lunar = a.clockLunar,
        )
        sTexts = texts
        sTextsBucket = bucket
        sTextsKey = key
        return texts
    }

    /**
     * 一颗时钟的附加行：文本、颜色、尺寸与它当前的原生盒子。
     *
     * 时间不在这里画，也不在这里量——所有接口要么只产出附加行的尺寸，要么只
     * 计算原生绘制需要的平移量。
     */
    private class BarClockRenderer {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        private val FONT_METRICS = Paint.FontMetrics()
        private val bounds = Rect()

        private var date = ""
        private var weekday = ""
        private var lunar = ""
        private var weatherCondition = ""
        private var weatherTemp = ""
        private var weatherStyle = Prefs.DEF_CLOCK_WEATHER_STYLE
        private var weight = Prefs.DEF_CLOCK_WEIGHT
        private var ink = 0
        private var weekdayColor = 0
        private var dateColor = 0
        private var lunarColor = 0
        private var weatherColor = 0

        private var hostTypeface: Typeface? = null
        private var hostScaleX = 1f
        private var hostLetterSpacing = 0f

        /** 附加行字号：原生时钟字号 × 行比例 × 用户时钟字号设置。 */
        private var baseSize = 0f
        private var lunarGap = 0f
        private var rowGap = 0f

        /** 时间自身的水平位移（px）。只挪绘制，不改布局、不改字号。 */
        private var timeDx = 0f

        /** 附加行（日期/星期/农历/天气）整行的水平位移（px）。时间行不受影响。 */
        private var captionDx = 0f

        private var captionSize = 0f
        private var captionLine = 0f
        private var captionWidth = 0f

        /** 原生时钟自己量出来的盒子，用来算额外宽度与绘制补偿。 */
        private var nativeW = 0
        private var nativeH = 0

        var boxWidth = 0
            private set
        var boxHeight = 0
            private set

        /** 附加行相对盒子宽出的像素：绘制时向右溢出这一段（盒子本身不因此变宽）。 */
        var overflowWidth = 0
            private set

        /** 诊断读口。 */
        val debugCaptionSize: Float get() = captionSize
        val debugCaptionLine: Float get() = captionLine

        private fun applyHostFace() {
            paint.typeface = TrioRenderer.typefaceFor(weight, hostTypeface, weight == Prefs.DEF_CLOCK_WEIGHT)
            paint.textScaleX = hostScaleX
            paint.letterSpacing = hostLetterSpacing
        }

        fun refreshInk(ink: Int, weekdayColor: Int, dateColor: Int, lunarColor: Int, weatherColor: Int) {
            if (this.ink == ink && this.weekdayColor == weekdayColor &&
                this.dateColor == dateColor && this.lunarColor == lunarColor &&
                this.weatherColor == weatherColor
            ) {
                return
            }
            this.ink = ink
            this.weekdayColor = weekdayColor
            this.dateColor = dateColor
            this.lunarColor = lunarColor
            this.weatherColor = weatherColor
        }

        fun apply(a: TrioAppearance, native: TextView): Boolean {
            val texts = barTexts(a)
            val ink = native.currentTextColor
            val isDark = TrioRenderer.isDarkBackground(ink)
            val density = native.resources.displayMetrics.density
            val wData = if (a.clockWeather) WeatherManager.data else null
            val userScale = a.clockSize / Prefs.DEF_CLOCK_SIZE.toFloat()
            // 过渡期宿主可能短暂把 textSize 归零；这时保留上一次的字号，
            // 否则附加行会跟着消失一帧。
            val baseSize = if (native.textSize > 0f) {
                native.textSize * ClockTicker.BAR_DATE_SCALE * userScale
            } else {
                this.baseSize
            }
            val date = texts[1]
            val weekday = texts[2]
            val lunar = texts[3]
            val condition = wData?.condition.orEmpty()
            val temp = wData?.tempText().orEmpty()
            val style = a.clockWeatherStyle
            val weight = a.clockWeight
            val weekdayColor = if (isDark) a.clockWeekdayColorOnDark else a.clockWeekdayColorOnLight
            val dateColor = if (isDark) a.clockDateColorOnDark else a.clockDateColorOnLight
            val lunarColor = if (isDark) a.clockLunarColorOnDark else a.clockLunarColorOnLight
            val weatherColor = if (isDark) a.clockWeatherColorOnDark else a.clockWeatherColorOnLight
            val face = native.typeface
            val scaleX = native.textScaleX
            val spacing = native.letterSpacing
            val lunarGap = a.clockLunarGap * density
            val rowGap = a.clockRowGap * density
            val timeDx = a.clockTimeOffsetX * density
            val captionDx = a.clockTopOffsetX * density
            if (this.baseSize == baseSize && this.date == date && this.weekday == weekday &&
                this.lunar == lunar && this.weatherCondition == condition &&
                this.weatherTemp == temp && this.weatherStyle == style &&
                this.weight == weight && this.ink == ink &&
                this.weekdayColor == weekdayColor && this.dateColor == dateColor &&
                this.lunarColor == lunarColor && this.weatherColor == weatherColor &&
                this.hostTypeface === face && this.hostScaleX == scaleX &&
                this.hostLetterSpacing == spacing && this.lunarGap == lunarGap &&
                this.rowGap == rowGap && this.timeDx == timeDx &&
                this.captionDx == captionDx
            ) {
                return false
            }
            this.baseSize = baseSize
            this.date = date
            this.weekday = weekday
            this.lunar = lunar
            this.weatherCondition = condition
            this.weatherTemp = temp
            this.weatherStyle = style
            this.weight = weight
            this.ink = ink
            this.weekdayColor = weekdayColor
            this.dateColor = dateColor
            this.lunarColor = lunarColor
            this.weatherColor = weatherColor
            this.hostTypeface = face
            this.hostScaleX = scaleX
            this.hostLetterSpacing = spacing
            this.lunarGap = lunarGap
            this.rowGap = rowGap
            this.timeDx = timeDx
            this.captionDx = captionDx
            return true
        }

        /**
         * 只算宽度；高度就是原生时钟的高度，一律不向父容器多要。
         *
         * 附加行画在时间上方那条既有空白里（见 [drawCaption]），所以过渡期父容器
         * 用 EXACTLY 把高度夹到状态栏高度时，附加行不会因为「没申请到额外高度」
         * 而消失——它的存在与高度 spec 完全无关。
         */
        fun measure(native: TextView, availableWidth: Int) {
            nativeW = native.measuredWidth
            nativeH = native.measuredHeight
            val padH = native.paddingLeft + native.paddingRight
            captionSize = baseSize
            captionLine = lineHeight(captionSize)
            captionWidth = measureRow(captionSize)
            val cap = if (availableWidth > 0) availableWidth else 0
            val budget = if (cap > 0) (cap - padH).coerceAtLeast(0) else 0
            if (budget > 0 && captionWidth > budget) {
                captionSize *= budget / captionWidth
                captionLine = lineHeight(captionSize)
                captionWidth = measureRow(captionSize)
            }
            val wanted = max(nativeW, ceil(captionWidth).toInt() + padH)
            // 时间自己的宽度是下限：空间再紧也只缩附加行，绝不把时间压窄。
            // 盒子宽度**恒等于原生宽度**：附加行比时间宽时不再把时钟 TextView 撑宽。
            // 撑宽会让这一行在 LinearLayout 里多占一段，后面的图标区被整体推远——
            // 真机截图里时钟右侧那一大片空白就是这么来的。附加行改为纯绘制层溢出。
            boxWidth = nativeW
            boxHeight = nativeH
            fitCaptionIntoBox(native)
            if (wanted > boxWidth) {
                // 只用于日志：真正的溢出发生在绘制阶段，由 drawCaption 决定起点。
                overflowWidth = wanted - boxWidth
            } else {
                overflowWidth = 0
            }
        }

        /**
         * 附加行画在时间上方；盒子不增高，所以只用「时间上方本来就有的空白」。
         *
         * 这段空白装不下时按比例缩附加行（不低于原字号的 3/4，避免缩成看不清的
         * 小字）；再装不下就保持原字号，画布上方溢出——溢出是稳定的，与父容器
         * 给的 heightMeasureSpec 无关，不会出现「过渡期没有、稳态才有」。
         */
        private fun fitCaptionIntoBox(native: TextView) {
            if (captionLine <= 0f) return
            val padT = native.compoundPaddingTop
            val padB = native.compoundPaddingBottom
            val lineH = lineHeightOf(native)
            val timeTop = padT + vOffset(nativeH - padT - padB, lineH, native.gravity)
            val room = timeTop - rowGap
            if (room <= 0f || captionLine <= room) return
            val fitted = captionSize * (room / captionLine)
            if (fitted < captionSize * 0.75f) return
            captionSize = fitted
            captionLine = lineHeight(captionSize)
            captionWidth = measureRow(captionSize)
        }

        /**
         * 原生时间画布的水平补偿。
         *
         * 盒子加宽后 `TextView` 会按自己的 gravity 重新对齐文字；这里把它平移回
         * 单行状态下的位置。行是顺序布局，前缘不动，所以只需要抵消视图内的对齐差。
         */
        fun drawDx(native: TextView): Float {
            val gravity = native.gravity
            val padH = native.compoundPaddingLeft + native.compoundPaddingRight
            val lineW = lineWidth(native)
            val oldX = hOffset(nativeW - padH, lineW, gravity)
            val newX = hOffset(native.width - padH, lineW, gravity)
            return (oldX - newX).toFloat()
        }

        /** 用户设定的时间水平位移（px）：时间与附加行一起平移，相对关系不变。 */
        fun timeShift(): Float = timeDx

        private fun lineWidth(native: TextView): Float {
            val layout = native.layout
            val text = native.text?.toString().orEmpty()
            return try {
                if (layout != null) layout.getLineWidth(0) else native.paint.measureText(text)
            } catch (_: Throwable) {
                native.paint.measureText(text)
            }
        }

        private fun lineHeightOf(native: TextView): Int {
            val layout = native.layout
            if (layout != null) return layout.height
            native.paint.getFontMetrics(FONT_METRICS)
            return ceil((FONT_METRICS.descent - FONT_METRICS.ascent).toDouble()).toInt()
        }

        private fun hOffset(contentW: Int, lineW: Float, gravity: Int): Float = when (gravity and Gravity.HORIZONTAL_GRAVITY_MASK) {
            Gravity.CENTER_HORIZONTAL -> max(0f, (contentW - lineW) / 2f)
            Gravity.END, Gravity.RIGHT -> max(0f, contentW - lineW)
            else -> 0f
        }

        private fun vOffset(contentH: Int, lineH: Int, gravity: Int): Int = when (gravity and Gravity.VERTICAL_GRAVITY_MASK) {
            Gravity.CENTER_VERTICAL -> max(0, (contentH - lineH) / 2)
            Gravity.BOTTOM -> max(0, contentH - lineH)
            else -> 0
        }

        /** True for the styles that draw the module's own vector icon. */
        private fun vectorWeather(): Boolean =
            weatherStyle == Prefs.WEATHER_STYLE_ICON || weatherStyle == Prefs.WEATHER_STYLE_ICON_TEXT

        /** True for the styles that use the system's weather glyph instead. */
        private fun symbolWeather(): Boolean =
            weatherStyle == Prefs.WEATHER_STYLE_SYMBOL || weatherStyle == Prefs.WEATHER_STYLE_SYMBOL_TEXT

        private fun weatherLabel(): String {
            if (weatherTemp.isEmpty()) return ""
            if (weatherStyle == Prefs.WEATHER_STYLE_ICON || weatherStyle == Prefs.WEATHER_STYLE_SYMBOL) {
                return weatherTemp
            }
            return if (weatherCondition.isNotEmpty()) "$weatherCondition $weatherTemp" else weatherTemp
        }

        private fun weatherWidth(sz: Float): Float {
            val txt = weatherLabel()
            if (txt.isEmpty()) return 0f
            paint.textSize = sz
            val iconW = when {
                vectorWeather() -> sz * TrioGeometry.WEATHER_ICON_SCALE + sz * 0.25f
                symbolWeather() -> paint.measureText(WeatherIconDrawer.glyphFor(weatherCondition)) + sz * 0.25f
                else -> 0f
            }
            return iconW + paint.measureText(txt)
        }

        private fun measureRow(sz: Float): Float {
            if (sz <= 0f) return 0f
            applyHostFace()
            paint.textSize = sz
            val step = wordGap(sz)
            val dateLunarGap = max(lunarGap, step)
            var width = 0f
            var drawn = 0
            fun add(w: Float, gap: Float) {
                if (w <= 0f) return
                if (drawn > 0) width += gap
                width += w
                drawn++
            }
            add(if (date.isEmpty()) 0f else paint.measureText(date), dateLunarGap)
            add(if (lunar.isEmpty()) 0f else paint.measureText(lunar), dateLunarGap)
            add(if (weekday.isEmpty()) 0f else paint.measureText(weekday), step)
            add(weatherWidth(sz), step)
            return width
        }

        private fun lineHeight(size: Float): Float {
            if (size <= 0f) return 0f
            applyHostFace()
            paint.textSize = size
            paint.getFontMetrics(FONT_METRICS)
            return (FONT_METRICS.descent - FONT_METRICS.ascent) * BAR_CLOCK_LINE_SPACING
        }

        private fun wordGap(size: Float): Float = size * BAR_CLOCK_WORD_GAP

        /**
         * 把附加行画在时间上方。
         *
         * 位置由时间本帧的实际落点反推：先算出宿主画完时间后那一行的顶端，再往上
         * 留出 rowGap 与附加行自身高度。不改变时间的绘制，也不依赖盒子高度。
         */
        fun drawCaption(canvas: Canvas, native: TextView) {
            if (captionSize <= 0f || captionWidth <= 0f) return
            applyHostFace()
            paint.textSize = captionSize
            paint.textAlign = Paint.Align.LEFT
            val currentInk = ink
            val wkDrawColor = if (weekdayColor != 0) weekdayColor else currentInk
            val dtDrawColor = if (dateColor != 0) dateColor else currentInk
            val lnDrawColor = if (lunarColor != 0) lunarColor else currentInk
            val wtDrawColor = if (weatherColor != 0) weatherColor else currentInk

            val gravity = native.gravity
            val padV = native.compoundPaddingTop + native.compoundPaddingBottom
            val padH = native.compoundPaddingLeft + native.compoundPaddingRight
            val lineH = lineHeightOf(native)
            val timeTop = native.compoundPaddingTop +
                vOffset(native.height - padV, lineH, gravity)
            val gap = rowGap
            val captionTop = timeTop - gap - captionLine
            paint.getFontMetrics(FONT_METRICS)
            val baseline = captionTop + (captionLine - (FONT_METRICS.descent - FONT_METRICS.ascent)) / 2f -
                FONT_METRICS.ascent

            val step = wordGap(captionSize)
            val dateLunarGap = max(lunarGap, step)
            val dtW = if (date.isEmpty()) 0f else paint.measureText(date)
            val lnW = if (lunar.isEmpty()) 0f else paint.measureText(lunar)
            val wkW = if (weekday.isEmpty()) 0f else paint.measureText(weekday)
            val wtW = weatherWidth(captionSize)
            var rowW = 0f
            var pieces = 0
            if (dtW > 0f) { rowW += dtW; pieces++ }
            if (lnW > 0f) { if (pieces > 0) rowW += dateLunarGap; rowW += lnW; pieces++ }
            if (wkW > 0f) { if (pieces > 0) rowW += step; rowW += wkW; pieces++ }
            if (wtW > 0f) { if (pieces > 0) rowW += step; rowW += wtW; pieces++ }
            if (pieces == 0) return

            val innerW = (native.width - padH).toFloat()
            // 附加行比时间宽时向右溢出：起点固定在时间行的左缘，只往右画，不再
            // 两侧对称外扩，也就不会把字压到屏幕左缘外或盖到时间左侧的留白上。
            //
            // 「时间水平位置」只移动原生时间那一行：附加行按原生基准排，不随 [timeDx]
            // 平移；附加行自己的水平位移来自「上层偏移」([captionDx])，整行一起走，
            // 居中与右溢规则仍以时间所在的盒子为准。
            val centered = native.compoundPaddingLeft + (innerW - rowW) / 2f
            var x = if (rowW > innerW) native.compoundPaddingLeft.toFloat() else centered
            x += captionDx

            if (dtW > 0f) {
                paint.color = dtDrawColor
                canvas.drawText(date, x, baseline, paint)
                x += dtW + dateLunarGap
            }
            if (lnW > 0f) {
                paint.color = lnDrawColor
                canvas.drawText(lunar, x, baseline, paint)
                x += lnW + step
            }
            if (wkW > 0f) {
                paint.color = wkDrawColor
                canvas.drawText(weekday, x, baseline, paint)
                x += wkW + step
            }
            drawWeatherAt(canvas, x, baseline, wtDrawColor)
        }

        private fun drawWeatherAt(canvas: Canvas, startX: Float, yBaseline: Float, color: Int) {
            val txt = weatherLabel()
            if (txt.isEmpty()) return
            var x = startX
            paint.textSize = captionSize
            paint.getTextBounds("0", 0, 1, bounds)
            val inkCentre = yBaseline + (bounds.top + bounds.bottom) * 0.5f
            when {
                vectorWeather() -> {
                    val iconSz = captionSize * TrioGeometry.WEATHER_ICON_SCALE
                    WeatherIconDrawer.drawWeatherIcon(
                        canvas, WeatherIconDrawer.parseWeatherType(weatherCondition),
                        x, inkCentre - iconSz * 0.5f, iconSz, color,
                    )
                    x += iconSz + captionSize * 0.25f
                }
                symbolWeather() -> {
                    val glyph = WeatherIconDrawer.glyphFor(weatherCondition)
                    paint.color = color
                    canvas.drawText(glyph, x, yBaseline, paint)
                    x += paint.measureText(glyph) + captionSize * 0.25f
                }
            }
            paint.color = color
            canvas.drawText(txt, x, yBaseline, paint)
        }
    }
}
