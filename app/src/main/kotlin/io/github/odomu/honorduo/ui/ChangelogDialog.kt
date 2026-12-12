/*
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, a fork of HyperDuo, released under the GNU
 * General Public License v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.odomu.honorduo.BuildConfig
import io.github.odomu.honorduo.R
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 更新日志弹窗的触发状态。
 *
 * 只记「已处理过的 versionCode」：首次安装写入当前版本且不弹窗；之后版本变化即弹。
 * 关闭弹窗（「不再提示」或返回/点外部）就写标记，同一版本不再弹；「重启作用域」
 * 成功后由调用方写标记。写盘用 commit 而不是 apply，保证随后被杀进程也不会丢。
 * 用独立的偏好文件，避免这些只属于设置 App 的计数被 [SettingsRepository] 同步给 SystemUI。
 */
internal object ChangelogGate {

    private const val PREFS = "changelog"
    private const val KEY_HANDLED_VERSION = "handled_version_code"

    /** 当前版本是否从未处理过；首次安装顺便写入版本，不弹窗。 */
    fun shouldShow(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = BuildConfig.VERSION_CODE
        if (!prefs.contains(KEY_HANDLED_VERSION)) {
            // 没有记录时：真·首次安装不打扰；从旧版本升上来（包括装上第一个带本
            // 功能的版本）则视为升级，弹出更新日志。不能用 versionCode 区分，
            // 改看安装时间与更新时间是否相同。
            if (isFreshInstall(context)) {
                prefs.edit().putInt(KEY_HANDLED_VERSION, current).commit()
                return false
            }
            return true
        }
        return prefs.getInt(KEY_HANDLED_VERSION, current) != current
    }

    private fun isFreshInstall(context: Context): Boolean = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.firstInstallTime == info.lastUpdateTime
    } catch (_: Throwable) {
        false
    }

    /** 诊断：已处理的 versionCode；-1 表示还没有记录（真·首次安装）。 */
    fun handledVersionCode(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(KEY_HANDLED_VERSION)) {
            prefs.getInt(KEY_HANDLED_VERSION, -1)
        } else {
            -1
        }
    }

    /** 诊断：下次启动是否仍会弹更新日志。判定与 [shouldShow] 相同，但绝不写盘。 */
    fun willPrompt(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val current = BuildConfig.VERSION_CODE
        if (!prefs.contains(KEY_HANDLED_VERSION)) return !isFreshInstall(context)
        return prefs.getInt(KEY_HANDLED_VERSION, current) != current
    }

    /**
     * 记为已处理：关闭弹窗（「不再提示」）或重启作用域成功后调用，本版本不再弹窗。
     *
     * 同步落盘（commit）：用户点完「不再提示」马上从最近任务划掉，异步的 apply
     * 可能还没写完就被杀，下次启动又会弹出来。
     */
    fun acknowledge(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_HANDLED_VERSION, BuildConfig.VERSION_CODE)
            .commit()
    }
}

/**
 * 更新日志弹窗。
 *
 * 正文是可滚动的内置文本 [R.string.changelog_body]，随 APK 一起打包。
 * 每次发版只需要整体替换 `res/values/changelog.xml` 与 `res/values-en/changelog.xml`
 * 里的那一段（只保留当前版本的日志，不做历史累积），不用改这里的代码。
 *
 * 底部「不再提示 / 重启作用域」固定在滚动区域之外，内容再长也不会被顶走。
 * 关掉弹窗本身就算处理过本版本：调用方在 [onDismiss] 里写 handledVersionCode。
 * 重启过程沿用 [RestartController] 的状态：运行中禁用按钮，失败时在按钮上方
 * 显示 shell 的原始信息，成功后由调用方关闭弹窗并记录版本。
 */
@Composable
internal fun ChangelogDialog(
    show: Boolean,
    restartState: RestartState,
    onRestart: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!show) return
    val running = restartState is RestartState.Running
    val windowHeight = with(LocalDensity.current) {
        LocalWindowInfo.current.containerSize.height.toDp()
    }

    OverlayDialog(
        show = true,
        title = stringResource(R.string.changelog_title),
        summary = stringResource(R.string.changelog_summary),
        onDismissRequest = { if (!running) onDismiss() },
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = windowHeight * 0.68f)) {
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.changelog_body),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }

            if (restartState is RestartState.Failed) {
                Text(
                    text = listOfNotNull(
                        stringResource(R.string.restart_failed),
                        restartState.detail?.takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(
                    text = stringResource(R.string.changelog_later),
                    onClick = onDismiss,
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onRestart,
                    enabled = !running,
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(
                            if (running) R.string.restart_running else R.string.changelog_restart,
                        ),
                    )
                }
            }
        }
    }
}
