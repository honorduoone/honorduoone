/*
 * Copyright (C) 2026 odomu and HonorDuo contributors
 *
 * This file is part of HonorDuo, released under the GNU General Public License
 * v3.0. See the LICENSE file at the repository root, or
 * <https://www.gnu.org/licenses/gpl-3.0.html>.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package io.github.odomu.honorduo.ui

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 诊断日志包：一个可以直接分享的 zip，而不是一段要用户自己粘贴的文本。
 *
 * 包内固定三份内容，任何一份取不到也照常打包，并在文本里写明原因——空内容不是
 * 导出失败：
 *
 *  - `diagnostics.txt`：诊断页看到的那份（与页内导出同源同序）；
 *  - `module-log.txt`：SystemUI 侧写进快照的模块日志，没有就是「暂无日志」；
 *  - `systemui-logcat.txt`：SystemUI 进程的 logcat 片段；普通应用没有 READ_LOGS，
 *    取不到时把 stderr 一起写进去，方便判断是权限还是进程号缺失。
 */
internal object DiagnosticsBundle {

    private const val LOGCAT_LINES = 800
    private const val LOGCAT_TIMEOUT_SECONDS = 3L

    /** `HonorDuoOne-log-20261212-225949.zip`。 */
    fun fileName(now: Long = System.currentTimeMillis()): String =
        "HonorDuoOne-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now)) + ".zip"

    /** 打包成字节数组，交给 SAF 或分享面板，全程不依赖任何固定目录。 */
    fun build(diagnostics: ModuleDiagnostics, data: DiagnosticsData): ByteArray {
        val entries = LinkedHashMap<String, String>()
        entries["diagnostics.txt"] = diagnostics.exportText(data)
        entries["module-log.txt"] = moduleLog(data)
        entries["systemui-logcat.txt"] = systemUiLogcat(data.systemUiPid)
        return zip(entries)
    }

    /** 落到应用自己的 cache/logs 下，只给分享用；失败由调用方兜底提示。 */
    fun writeToCache(context: Context, bytes: ByteArray, name: String): File {
        val dir = File(context.cacheDir, "logs")
        dir.mkdirs()
        val file = File(dir, name)
        file.writeBytes(bytes)
        return file
    }

    private fun moduleLog(data: DiagnosticsData): String {
        if (data.logs.isEmpty()) {
            return "暂无日志。\n\n" +
                "模块在 SystemUI 里每分钟才落一次盘，且只有写盘成功时诊断页才看得到；" +
                "如果这里长期为空，同时 diagnostics.txt 显示快照缺失，问题在快照传输而不是模块没运行。\n"
        }
        return data.logs.joinToString("\n", postfix = "\n")
    }

    private fun systemUiLogcat(pid: Int?): String {
        if (pid == null || pid <= 0) {
            return "未附带：诊断里没有 SystemUI 的进程号（快照没写入，框架服务也没连上）。\n" +
                "可以在电脑上执行 adb logcat --pid=$(adb shell pidof com.android.systemui) 单独抓取。\n"
        }
        val header = "SystemUI pid=$pid\n\n"
        val output = runCatching {
            val process = ProcessBuilder(
                "logcat", "-d", "-v", "threadtime", "-t", LOGCAT_LINES.toString(), "--pid=$pid",
            ).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor(LOGCAT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            text
        }.getOrElse {
            "未附带：调用 logcat 失败（${it.javaClass.simpleName}: ${it.message}）。\n"
        }
        if (output.isBlank()) {
            return header +
                "未附带：logcat 没有返回内容。普通应用默认拿不到 READ_LOGS，这是权限限制，不是模块故障。\n"
        }
        return header + output
    }

    private fun zip(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
