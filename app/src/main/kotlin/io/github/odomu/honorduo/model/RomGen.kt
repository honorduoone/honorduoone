/*
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.model

import io.github.odomu.honorduo.hook.Refl
import io.github.odomu.honorduo.hook.TrioHooks

/**
 * 宿主是 MagicOS 10 还是 11。
 *
 * 两代在 SystemUI 里的差异不是「新旧」而是「平行改造」：同一件事换了个类或方法，
 * 靠逐个签名去猜会在两代上都留一条失败路径。先在 SystemUI 里判一次代，再把
 * hook 签名与取色链路按代分开，猜错的可能性就只剩「判定本身错」这一处。
 *
 * 判定取三个独立来源投票，两票及以上一致才下结论；平票或都拿不到就是 [Gen.UNKNOWN]，
 * 而 UNKNOWN 走的分支与引入本判定之前完全相同，所以判定失败不会改变现有行为。
 */
internal object RomGen {

    enum class Gen { OS10, OS11, UNKNOWN }

    @Volatile
    private var sGen: Gen? = null

    @Volatile
    private var sLoader: ClassLoader? = null

    /** 记录判定依据，供诊断与日志展示。 */
    @Volatile
    var detail: String = ""
        private set

    /** SystemUI 侧的 ClassLoader，安装时给一次。 */
    fun attach(cl: ClassLoader) {
        sLoader = cl
    }

    fun gen(): Gen {
        sGen?.let { return it }
        synchronized(this) {
            sGen?.let { return it }
            val cl = sLoader
            val decided = if (cl == null) Gen.UNKNOWN else detect(cl)
            sGen = decided
            TrioHooks.log(TrioHooks.LOG_INFO, "gen: $decided ($detail)")
            return decided
        }
    }

    /** MagicOS 版本串，与诊断页「MagicOS」一行同源。 */
    fun magicVersion(): String? {
        for (key in MAGIC_KEYS) {
            val v = prop(key)
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private val MAGIC_KEYS = arrayOf(
        "ro.build.version.magic",
        "ro.build.version.magicos",
        "ro.build.version.emui",
        "ro.build.display.id",
    )

    private fun detect(cl: ClassLoader): Gen {
        val sdk = android.os.Build.VERSION.SDK_INT
        val magic = magicVersion()
        val magicMajor = magic?.substringBefore('.')?.toIntOrNull()

        // ROM 特征：10 有 TintUtil 而没有电池 mTintColor，11 正相反。
        val hasTintUtil = Refl.cls("com.android.systemui.tint.TintUtil", cl) != null
        val batteryField = Refl.cls("com.android.systemui.battery.HwStatusBarBatteryView", cl)
            ?.let { Refl.field(it, "mTintColor") } != null

        var ten = 0
        var eleven = 0
        when {
            sdk >= 37 -> eleven++
            sdk == 36 -> ten++
        }
        when (magicMajor) {
            11 -> eleven++
            10 -> ten++
        }
        if (hasTintUtil && !batteryField) ten++
        if (!hasTintUtil && batteryField) eleven++

        detail = "sdk=$sdk magic=${magic ?: "?"} tintUtil=$hasTintUtil batteryTint=$batteryField " +
            "votes=$ten/$eleven"

        return when {
            ten >= 2 && ten > eleven -> Gen.OS10
            eleven >= 2 && eleven > ten -> Gen.OS11
            else -> Gen.UNKNOWN
        }
    }

    private fun prop(name: String): String? {
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val two = runCatching {
                cls.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, name, "") as? String
            }.getOrNull()
            if (!two.isNullOrEmpty()) return two
            val one = cls.getMethod("get", String::class.java).invoke(null, name) as? String
            one?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }
}
