package io.github.odomu.honorduo.hook

import android.content.res.Resources
import android.content.res.TypedArray
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import io.github.libxposed.api.XposedModule
import io.github.odomu.honorduo.model.TrioConfig
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import androidx.core.graphics.drawable.toDrawable

/**
 * Replaces native status bar icons with custom built-in assets for Wi-Fi and system status indicators.
 *
 * Hooks:
 * - [Resources.getDrawableForDensity]: Intercepts density-specific drawable lookups.
 * - [Resources.getDrawable]: Intercepts standard drawable lookups.
 * - [TypedArray.getDrawable]: Intercepts style attribute drawable resolution for Wi-Fi icons.
 *
 * Assets:
 * - Packaged inside the module's own APK under `assets/wifi/` (59 icons) and `assets/icons/` (13 icons).
 * - Decoded with `inDensity = 480` to let Android automatically scale drawables to device screen density.
 * - Decoded bitmaps are cached by resource entry name in thread-safe [ConcurrentHashMap] instances.
 */
internal object StatusBarIconHook {

    private const val ASSET_WIFI_PREFIX = "assets/wifi/"
    private const val ASSET_STATUS_PREFIX = "assets/icons/"
    private const val BITMAP_IN_DENSITY = 480

    /**
     * The resource entries the alarm icon is drawn from.
     *
     * Matched by name rather than by view id: the status bar builds these icons from
     * drawables, and there is no `alarm` id in the icon row to compare against.
     */
    private val ALARM_ENTRIES = setOf("stat_sys_alarm", "stat_sys_alarm_dim")

    /** The resource entries the Bluetooth icon is drawn from. */
    private val BLUETOOTH_ENTRIES = setOf(
        "stat_sys_data_bluetooth",
        "stat_sys_data_bluetooth_connected",
    )

    /** Dynamic switch state for Wi-Fi icon replacement. */
    @Volatile
    private var sWifiEnabled = false

    /** Dynamic switch state for system status icon replacement. */
    @Volatile
    private var sStatusEnabled = false

    /** Dynamic switch state for hiding the alarm icon. */
    @Volatile
    private var sHideAlarm = false

    /** Dynamic switch state for hiding the Bluetooth icon. */
    @Volatile
    private var sHideBluetooth = false

    /** Path to module's own APK file, captured at install time to open assets zip. */
    @Volatile
    private var sModuleApkPath: String? = null

    /** Lazy-opened ZipFile handle for reading module assets directly from APK. */
    @Volatile
    private var sModuleZip: ZipFile? = null

    private val sWifiCache = ConcurrentHashMap<String, Bitmap>()
    private val sStatusCache = ConcurrentHashMap<String, Bitmap>()

    /** 诊断计数：每个资源名替换成功次数；不参与绘制路径的任何判断。 */
    private val sHits = ConcurrentHashMap<String, Int>()
    private val sMissing = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    @Volatile private var sLastWifiEntry = ""

    /** 模块提供替换件的状态位；缺失统计只针对这些名字。 */
    private val EXPECTED_STATUS = setOf(
        "ic_statusbar_eyecare", "ic_statusbar_nodistub",
        "stat_sys_alarm", "stat_sys_alarm_dim",
        "stat_sys_data_bluetooth", "stat_sys_data_bluetooth_connected",
        "stat_sys_hotspot", "stat_sys_location", "stat_sys_nfc", "stat_sys_no_sim",
        "stat_sys_ringer_silent", "stat_sys_ringer_vibrate", "stat_sys_vpn_ic",
    )

    /** 诊断用一行：开关、命中统计、缺失资源与 VPN 缩放。 */
    fun statusLines(): String {
        val top = sHits.entries.sortedByDescending { it.value }.take(6)
            .joinToString(",") { "${it.key}×${it.value}" }
        val missing = sMissing.take(6).joinToString(",")
        return "wifi=$sWifiEnabled status=$sStatusEnabled hideAlarm=$sHideAlarm hideBt=$sHideBluetooth " +
            "hit=${sHits.values.sum()} lastWifi=${sLastWifiEntry.ifEmpty { "none" }} " +
            "miss=${sMissing.size}${if (missing.isNotEmpty()) " missNames=$missing" else ""} " +
            "vpnScale=${ICON_ARTWORK_SCALE["stat_sys_vpn_ic"] ?: 1f} " +
            "top=${top.ifEmpty { "none" }}"
    }

    /**
     * 状态栏替换图标的光学尺寸校正。
     *
     * VPN 原图的墨迹是 58×44、画布 71×60，粗外框几乎占满整高，放进状态栏后比
     * 同组其它图标（墨迹普遍 44×44 左右）显得偏大。这里按同组视觉尺寸等比缩到
     * 85%，仍画回原画布，状态栏分配的槽位宽度不变，只收小图案本身。
     */
    private val ICON_ARTWORK_SCALE = mapOf("stat_sys_vpn_ic" to 0.85f)

    /**
     * Installs resource drawable hooks into the target ClassLoader.
     *
     * @param module Active Xposed module instance used to register hooks.
     * @param cl SystemUI ClassLoader containing Resources and TypedArray.
     * @return Total count of successfully installed hooks.
     */
    fun install(module: XposedModule, cl: ClassLoader): Int {
        val a = TrioConfig.appearance()
        sWifiEnabled = a.replaceWifiIcon
        sStatusEnabled = a.replaceStatusIcon
        sHideAlarm = a.hideAlarmIcon
        sHideBluetooth = a.hideBluetoothIcon
        sModuleApkPath = module.moduleApplicationInfo.sourceDir

        var hooked = 0
        val resClass = Refl.cls("android.content.res.Resources", cl) ?: Resources::class.java
        val taClass = Refl.cls("android.content.res.TypedArray", cl) ?: TypedArray::class.java

        // Hook Resources.getDrawableForDensity(int, int, Theme)
        val mDensity = Refl.method(
            resClass,
            "getDrawableForDensity",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Resources.Theme::class.java,
        )
        hooked += TrioHooks.hook(module, mDensity, "honorduo-icon-drawable-density") { chain ->
            val result = chain.proceed()
            val res = chain.thisObject as? Resources ?: return@hook result
            val resId = chain.getArg(0) as? Int ?: return@hook result
            val replacement = lookup(res, resId, wifiOnly = false)
            replacement ?: result
        }

        // Hook Resources.getDrawable(int, Theme)
        val mDrawable = Refl.method(
            resClass,
            "getDrawable",
            Int::class.javaPrimitiveType!!,
            Resources.Theme::class.java,
        )
        hooked += TrioHooks.hook(module, mDrawable, "honorduo-icon-drawable") { chain ->
            val result = chain.proceed()
            val res = chain.thisObject as? Resources ?: return@hook result
            val resId = chain.getArg(0) as? Int ?: return@hook result
            val replacement = lookup(res, resId, wifiOnly = false)
            replacement ?: result
        }

        // Hook TypedArray.getDrawable(int) for styled Wi-Fi indicators
        val mTypedArray = Refl.method(
            taClass,
            "getDrawable",
            Int::class.javaPrimitiveType!!,
        )
        hooked += TrioHooks.hook(module, mTypedArray, "honorduo-icon-ta-drawable") { chain ->
            val result = chain.proceed()
            val ta = chain.thisObject as? TypedArray ?: return@hook result
            val index = chain.getArg(0) as? Int ?: return@hook result
            val resId = runCatching { ta.getResourceId(index, 0) }.getOrNull() ?: 0
            if (resId == 0 || !sWifiEnabled) return@hook result
            val replacement = lookup(ta.resources, resId, wifiOnly = true)
            replacement ?: result
        }

        return hooked
    }

    /**
     * Updates replacement enablement dynamically on configuration change without requiring reboot.
     */
    fun updateConfig(
        replaceWifi: Boolean,
        replaceStatus: Boolean,
        hideAlarm: Boolean,
        hideBluetooth: Boolean,
    ) {
        sWifiEnabled = replaceWifi
        sStatusEnabled = replaceStatus
        sHideAlarm = hideAlarm
        sHideBluetooth = hideBluetooth
    }

    /**
     * Look up replacement drawable by matching resource entry name against asset catalogs.
     */
    private fun lookup(resources: Resources, resId: Int, wifiOnly: Boolean): Drawable? {
        // The name below costs a reflective call, and this hook sees every drawable the
        // host resolves, so the switches are checked before it.
        if (!sWifiEnabled && !sStatusEnabled && !sHideAlarm && !sHideBluetooth) return null
        val entry = runCatching { resources.getResourceEntryName(resId) }.getOrNull() ?: return null

        // A hidden icon is handed back as a transparent drawable: the status bar draws
        // whatever this returns, and one with no intrinsic size collapses the slot
        // instead of leaving a gap where the icon was.
        if (!wifiOnly) {
            val hide = (sHideAlarm && entry in ALARM_ENTRIES) ||
                (sHideBluetooth && entry in BLUETOOTH_ENTRIES)
            if (hide) return ColorDrawable(Color.TRANSPARENT)
        }

        if (!sWifiEnabled && !sStatusEnabled) return null

        if (sWifiEnabled) {
            getIcon(ASSET_WIFI_PREFIX, entry, sWifiCache)?.let {
                sHits.merge(entry, 1, Int::plus)
                if (entry.startsWith("stat_sys_wifi")) sLastWifiEntry = entry
                return it.toDrawable(resources)
            }
        }

        if (!wifiOnly && sStatusEnabled) {
            getIcon(ASSET_STATUS_PREFIX, entry, sStatusCache)?.let {
                sHits.merge(entry, 1, Int::plus)
                return it.toDrawable(resources)
            }
        }

        // 只统计我们确实提供替换件的状态位，避免把普通通知图标也算成「资源缺失」。
        if (entry in EXPECTED_STATUS) sMissing.add(entry)
        return null
    }

    /**
     * Decodes icon bitmap from module APK asset zip or returns from cache.
     */
    private fun getIcon(prefix: String, entry: String, cache: ConcurrentHashMap<String, Bitmap>): Bitmap? {
        cache[entry]?.let { return it }
        val zip = ensureZip() ?: return null
        return runCatching {
            val ze: ZipEntry? = zip.getEntry("$prefix$entry.png")
            ze?.let {
                zip.getInputStream(it).use { input ->
                    val opts = BitmapFactory.Options().apply { inDensity = BITMAP_IN_DENSITY }
                    BitmapFactory.decodeStream(input, null, opts)?.let { decoded ->
                        scaleArtwork(decoded, entry).also { scaled ->
                            cache[entry] = scaled
                        }
                    }
                }
            }
        }.getOrNull()
    }

    /**
     * 按 [ICON_ARTWORK_SCALE] 把图案等比缩小并重新居中到原画布。
     *
     * 画布尺寸保持不变，BitmapDrawable 的固有尺寸就和同组图标一致，状态栏不会
     * 因为某张图更宽而改变槽位；只有图标的可见墨迹变小。
     */
    private fun scaleArtwork(src: Bitmap, entry: String): Bitmap {
        val scale = ICON_ARTWORK_SCALE[entry] ?: return src
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        // 保持原密度：BitmapDrawable 的固有尺寸按密度换算，画布不变的承诺靠这一行。
        out.density = src.density
        val w = src.width * scale
        val h = src.height * scale
        val left = (src.width - w) / 2f
        val top = (src.height - h) / 2f
        Canvas(out).drawBitmap(
            src,
            null,
            RectF(left, top, left + w, top + h),
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
        )
        src.recycle()
        return out
    }

    /**
     * Lazily opens the module APK zip file safely using double-checked locking.
     */
    private fun ensureZip(): ZipFile? {
        sModuleZip?.let { return it }
        synchronized(this) {
            sModuleZip?.let { return it }
            val path = sModuleApkPath ?: return null
            return runCatching {
                if (File(path).exists()) ZipFile(path) else null
            }.getOrNull()?.also { sModuleZip = it }
        }
    }
}
