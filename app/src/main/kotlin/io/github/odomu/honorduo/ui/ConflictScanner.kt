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

package io.github.odomu.honorduo.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 一个勾选了「系统界面」作用域的 LSPosed 模块。 */
internal data class ConflictModule(
    val packageName: String,
    val label: String,
)

/** 一次冲突检测的结果。 */
internal sealed interface ConflictScan {
    data object Loading : ConflictScan
    data object Empty : ConflictScan
    data class Found(val modules: List<ConflictModule>) : ConflictScan
    data class Failed(val detail: String?) : ConflictScan
}

/**
 * 直接读 LSPosed 的模块配置库，列出所有勾选了「系统界面」作用域的模块。
 *
 * 设置 App 没有 root，但本 App 的「重启作用域」本来就走 `su`，所以这里也用同一条
 * 通道读取配置库。
 *
 * 不同 LSPosed 版本/分支的库位置与表结构并不统一（列名、是否有 `enabled` 列都会
 * 变），因此这里不写死路径或列名：
 *   1. 先用 root shell 探测 `/data/adb` 下各分支 config 目录里真实存在的 `.db`；
 *   2. 逐个打开副本，用 `PRAGMA table_info` 读实际列名再拼查询；
 *   3. 找不到启用状态列时退化为「只要出现在 scope 表里就算」，不把整次检测判死。
 */
internal object ConflictScanner {

    private const val ROOT_SHELL = "su"
    private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    private const val CACHE_PREFIX = "conflict_scope_"

    private const val PROBE_DATABASES =
        "for f in /data/adb/*/config/*.db /data/adb/*/*/config/*.db; do " +
            "[ -f \"\$f\" ] && echo \"\$f\"; done 2>/dev/null; exit 0"

    suspend fun scan(context: Context, selfPackage: String): ConflictScan =
        withContext(Dispatchers.IO) {
            val result = runCatching { scanBlocking(context, selfPackage) }
                .getOrElse { ConflictScan.Failed(it.message ?: it.javaClass.simpleName) }
            lastScanAt = System.currentTimeMillis()
            when (result) {
                is ConflictScan.Found -> {
                    lastScanOk = true
                    lastScanFound = result.modules.size
                    lastScanDetail = result.modules.joinToString(", ") { it.label }
                }
                ConflictScan.Empty -> {
                    lastScanOk = true
                    lastScanFound = 0
                    lastScanDetail = ""
                }
                is ConflictScan.Failed -> {
                    lastScanOk = false
                    lastScanFound = 0
                    lastScanDetail = result.detail?.take(200).orEmpty()
                }
                ConflictScan.Loading -> Unit
            }
            result
        }

    /** 最近一次冲突检测的结果，供诊断页显示；只存本进程内存。 */
    @Volatile
    var lastScanAt: Long = 0L
        private set

    @Volatile
    var lastScanOk: Boolean = false
        private set

    @Volatile
    var lastScanFound: Int = 0
        private set

    @Volatile
    var lastScanDetail: String = ""
        private set

    private fun scanBlocking(context: Context, selfPackage: String): ConflictScan {
        val paths = probeDatabasePaths()
        if (paths.isEmpty()) {
            return ConflictScan.Failed("未找到 LSPosed 配置库（/data/adb/*/config/*.db）")
        }

        // 上一次扫描被取消时它的 IO 可能还在跑；每次用独立目录，避免两轮扫描互相
        // 删掉对方的库副本（那会表现成 SQLite 的 "No such file or directory"）。
        context.cacheDir.listFiles { file -> file.name.startsWith(CACHE_PREFIX) }
            ?.forEach { it.deleteRecursively() }
        val token = "${System.currentTimeMillis()}_${System.nanoTime()}"

        val packages = linkedSetOf<String>()
        val notes = mutableListOf<String>()
        var schemaRead = false

        paths.forEachIndexed { index, path ->
            when (val result = readOne(context, path, "$token-$index")) {
                is DbResult.Ok -> {
                    schemaRead = true
                    packages += result.packages
                }
                is DbResult.Skip -> notes += "${path.substringAfterLast('/')}: ${result.detail}"
            }
        }
        if (!schemaRead) {
            return ConflictScan.Failed(
                notes.firstOrNull()?.take(1600) ?: "LSPosed 配置库无法解析",
            )
        }

        val packageManager = context.packageManager
        val modules = packages
            .asSequence()
            .filter { it.isNotBlank() && it != selfPackage }
            .distinct()
            .mapNotNull { pkg ->
                // 库里的行可能对应已经卸载/停用的 APK；这种模块不会真的加载进
                // SystemUI，报出来只会制造幽灵冲突。
                val info = runCatching {
                    packageManager.getApplicationInfo(pkg, 0)
                }.getOrNull() ?: return@mapNotNull null
                if (!info.enabled) return@mapNotNull null
                val label = runCatching {
                    packageManager.getApplicationLabel(info).toString()
                }.getOrDefault(pkg)
                ConflictModule(pkg, label)
            }
            .sortedBy { it.label.lowercase() }
            .toList()

        return if (modules.isEmpty()) ConflictScan.Empty else ConflictScan.Found(modules)
    }

    // ---- 路径探测 ----

    /**
     * 用 root 列出现存的配置库。文件名优先取带 `module` 的；如果探测结果里一个
     * 都不带，就退回全部 `.db`，避免分支把库改名后直接漏掉。
     */
    private fun probeDatabasePaths(): List<String> {
        val output = runRoot(PROBE_DATABASES)?.toString(Charsets.UTF_8).orEmpty()
        val found = output.lineSequence()
            .map { it.trim() }
            .filter { it.endsWith(".db", ignoreCase = true) }
            .distinct()
            .toList()
        val modulesOnly = found.filter { it.contains("module", ignoreCase = true) }
        return (if (modulesOnly.isNotEmpty()) modulesOnly else found)
            .sortedByDescending { it.contains("modules_config", ignoreCase = true) }
    }

    // ---- 单个库的读取与查询 ----

    private sealed interface DbResult {
        data class Ok(val packages: Set<String>) : DbResult
        data class Skip(val detail: String) : DbResult
    }

    private fun readOne(context: Context, path: String, token: String): DbResult {
        val base = runRoot("cat $path") ?: return DbResult.Skip("cannot read")
        if (base.isEmpty()) return DbResult.Skip("empty")

        val dir = File(context.cacheDir, "$CACHE_PREFIX$token")
        dir.deleteRecursively()
        if (!dir.mkdirs() && !dir.isDirectory) return DbResult.Skip("cannot create cache")

        try {
            File(dir, "modules.db").writeBytes(base)
            copyIfPresent("$path-wal", File(dir, "modules.db-wal"))
            copyIfPresent("$path-shm", File(dir, "modules.db-shm"))

            val dbFile = File(dir, "modules.db")
            var database = openCopy(dbFile)
            if (database == null) {
                // 只删 -shm，让 SQLite 用现有 -wal 重建共享内存；直接连 WAL 一起删
                // 会丢掉最近写入的启停/作用域改动。
                File(dir, "modules.db-shm").delete()
                database = openCopy(dbFile)
            }
            if (database == null) {
                // -wal 本身与主库快照不一致时才是真的打不开，此时退回只读主库快照。
                File(dir, "modules.db-wal").delete()
                database = openCopy(dbFile)
            }
            database ?: return DbResult.Skip("database unreadable")

            try {
                val schema = detectSchema(database)
                if (schema == null) {
                    // 认不出结构时把现场拼进错误：用户截图就能看到真实表名与列名。
                    return DbResult.Skip(describeSchema(database, path, base.size))
                }
                return try {
                    DbResult.Ok(queryScopedPackages(database, schema))
                } catch (t: Throwable) {
                    DbResult.Skip(
                        describeSchema(database, path, base.size) +
                            " | query: ${t.message ?: t.javaClass.simpleName}",
                    )
                }
            } finally {
                database.close()
            }
        } catch (t: Throwable) {
            return DbResult.Skip(t.message ?: t.javaClass.simpleName)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun copyIfPresent(source: String, target: File) {
        val bytes = runRoot("cat $source") ?: return
        if (bytes.isNotEmpty()) runCatching { target.writeBytes(bytes) }
    }

    /** 打开复制出来的库副本；可读写以便 SQLite 能重建 `-shm` 或回放 `-wal`。 */
    private fun openCopy(file: File): SQLiteDatabase? = runCatching {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
    }.getOrNull()

    // ---- 表结构探测 ----

    private data class Schema(
        val modulesTable: String,
        val modulePackage: String,
        val moduleJoin: String?,
        val enabledColumn: String?,
        val scopeTable: String,
        val scopeJoin: String?,
        val scopePackage: String,
    )

    private fun detectSchema(db: SQLiteDatabase): Schema? = detectExplicitSchema(db) ?: detectHeuristicSchema(db)

    /** 官方 LSPosed 结构：modules(mid, module_pkg_name, enabled) + scope(mid, app_pkg_name)。 */
    private fun detectExplicitSchema(db: SQLiteDatabase): Schema? {
        val tables = tableNames(db)
        val modulesTable = pickTable(tables, listOf("modules", "module"), "module")
            ?: return null
        val scopeTable = pickTable(tables, listOf("scope", "scopes"), "scope")
            ?: return null

        val moduleColumns = columns(db, modulesTable)
        val scopeColumns = columns(db, scopeTable)

        val modulePackage = firstPresent(
            moduleColumns,
            "module_pkg_name", "module_package_name", "pkg_name", "package_name", "module_name",
        ) ?: return null
        val moduleMid = firstPresent(moduleColumns, "mid", "id", "module_id") ?: return null
        val scopeMid = firstPresent(scopeColumns, "mid", "id", "module_id") ?: return null
        val scopePackage = firstPresent(
            scopeColumns,
            "app_pkg_name", "app_package_name", "pkg_name", "package_name", "app_name",
        ) ?: return null
        val enabledColumn = firstPresent(moduleColumns, "enabled", "enable", "is_enabled")

        return Schema(
            modulesTable = modulesTable,
            modulePackage = modulePackage,
            moduleJoin = moduleMid,
            enabledColumn = enabledColumn,
            scopeTable = scopeTable,
            scopeJoin = scopeMid,
            scopePackage = scopePackage,
        )
    }

    /**
     * 不要求表名必须叫 modules/scope。
     *
     * 按「表名或列名里含 module / scope / app / pkg」给候选表打分，再找两张表共用的
     * 关联列（mid、module_id、id 等）。同一张表同时存模块包名与作用域包名时也可以
     * 直接查，不需要 join。
     */
    private fun detectHeuristicSchema(db: SQLiteDatabase): Schema? {
        val tables = tableNames(db)
        if (tables.isEmpty()) return null
        val info = tables.associateWith { table -> columns(db, table) }

        data class Candidate(val table: String, val columns: List<String>, val score: Int)

        val moduleCandidates = info.mapNotNull { (table, cols) ->
            modulePackageColumn(cols) ?: return@mapNotNull null
            val nameScore = if (table.contains("module", ignoreCase = true)) 3 else 0
            val joinScore = if (joinableColumns(cols).isNotEmpty()) 1 else 0
            Candidate(table, cols, nameScore + 2 + joinScore)
        }.sortedByDescending { it.score }

        val scopeCandidates = info.mapNotNull { (table, cols) ->
            appPackageColumn(cols) ?: return@mapNotNull null
            val nameScore = if (table.contains("scope", ignoreCase = true)) 3 else 0
            val joinScore = if (joinableColumns(cols).isNotEmpty()) 1 else 0
            Candidate(table, cols, nameScore + 2 + joinScore)
        }.sortedByDescending { it.score }

        // 先试不同表 + 公共关联列，再试同一张表。
        for (module in moduleCandidates) {
            for (scope in scopeCandidates) {
                if (module.table == scope.table) continue
                val (moduleJoin, scopeJoin) = sharedJoin(module.columns, scope.columns) ?: continue
                return Schema(
                    modulesTable = module.table,
                    modulePackage = modulePackageColumn(module.columns)!!,
                    moduleJoin = moduleJoin,
                    enabledColumn = enabledColumn(module.columns),
                    scopeTable = scope.table,
                    scopeJoin = scopeJoin,
                    scopePackage = appPackageColumn(scope.columns)!!,
                )
            }
        }
        for (module in moduleCandidates) {
            val scopePkg = appPackageColumn(module.columns) ?: continue
            return Schema(
                modulesTable = module.table,
                modulePackage = modulePackageColumn(module.columns)!!,
                moduleJoin = null,
                enabledColumn = enabledColumn(module.columns),
                scopeTable = module.table,
                scopeJoin = null,
                scopePackage = scopePkg,
            )
        }
        return null
    }

    private fun normalizeColumn(name: String): String =
        name.lowercase().filter { it.isLetterOrDigit() }

    private fun modulePackageColumn(columns: List<String>): String? =
        columns.firstOrNull {
            val n = normalizeColumn(it)
            n.contains("module") && (n.contains("pkg") || n.contains("package") || n == "module")
        } ?: columns.firstOrNull {
            val n = normalizeColumn(it)
            (n.contains("pkg") || n.contains("package")) && !n.contains("app") && !n.contains("scope")
        }

    private fun appPackageColumn(columns: List<String>): String? =
        columns.firstOrNull {
            val n = normalizeColumn(it)
            n.contains("app") && (n.contains("pkg") || n.contains("package") || n == "app")
        } ?: columns.firstOrNull {
            val n = normalizeColumn(it)
            (n.contains("pkg") || n.contains("package")) && !n.contains("module")
        } ?: columns.firstOrNull {
            val n = normalizeColumn(it)
            n == "app" || n == "scope"
        }

    private fun enabledColumn(columns: List<String>): String? =
        firstPresent(columns, "enabled", "enable", "is_enabled", "module_enabled")

    private fun joinableColumns(columns: List<String>): List<String> =
        columns.filter {
            val n = normalizeColumn(it)
            n == "mid" || n == "id" || n.contains("moduleid") || n.endsWith("id")
        }

    /**
     * 两表共用的关联列。排除 `user_id`：模块表和作用域表都有这一列，但按用户 join
     * 会把所有模块连到所有作用域上。
     */
    private fun sharedJoin(moduleColumns: List<String>, scopeColumns: List<String>): Pair<String, String>? {
        val moduleByName = moduleColumns.groupBy(::normalizeColumn)
        val scopeByName = scopeColumns.groupBy(::normalizeColumn)
        val common = moduleByName.keys.filter { key ->
            key != "userid" && key != "user" && scopeByName.containsKey(key)
        }
        if (common.isEmpty()) return null
        // 先认关联列；有些分支的 scope 表直接存模块包名，那就按包名列 join。
        val joinLike = common.filter {
            it == "mid" || it == "moduleid" || it == "id" || it.endsWith("id")
        }
        val candidates = joinLike.ifEmpty {
            common.filter { it.contains("module") && (it.contains("pkg") || it.contains("package")) }
        }
        if (candidates.isEmpty()) return null
        val key = candidates.firstOrNull { it == "mid" }
            ?: candidates.firstOrNull { it == "moduleid" }
            ?: candidates.firstOrNull { it == "id" }
            ?: candidates.first()
        val moduleColumn = moduleByName.getValue(key).first()
        val scopeColumn = scopeByName.getValue(key).first()
        return moduleColumn to scopeColumn
    }

    /** 认不出结构时的现场快照：路径、大小、每张表和列名，截断到可截图长度。 */
    private fun describeSchema(db: SQLiteDatabase, path: String, size: Int): String {
        val builder = StringBuilder()
        builder.append(path).append(" (").append(size).append(" bytes); ")
        val tables = tableNames(db)
        if (tables.isEmpty()) {
            builder.append("no tables")
        } else {
            tables.take(16).forEachIndexed { index, table ->
                if (index > 0) builder.append("; ")
                builder.append(table).append('[')
                builder.append(columns(db, table).take(24).joinToString(","))
                builder.append(']')
            }
        }
        val text = builder.toString()
        return if (text.length > 1600) text.take(1600) + "…" else text
    }

    private fun tableNames(db: SQLiteDatabase): List<String> {
        val names = mutableListOf<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }?.let(names::add)
            }
        }
        return names
    }

    private fun pickTable(tables: List<String>, preferred: List<String>, pattern: String): String? {
        preferred.firstOrNull { name -> tables.any { it.equals(name, ignoreCase = true) } }
            ?.let { name -> return tables.first { it.equals(name, ignoreCase = true) } }
        return tables.firstOrNull { it.contains(pattern, ignoreCase = true) }
    }

    private fun columns(db: SQLiteDatabase, table: String): List<String> {
        val columns = mutableListOf<String>()
        db.rawQuery("PRAGMA table_info(\"$table\")", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            if (nameIndex >= 0) {
                while (cursor.moveToNext()) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let(columns::add)
                }
            }
        }
        return columns
    }

    /** 列名比较统一忽略大小写，返回库里真实的那一个拼写。 */
    private fun firstPresent(columns: List<String>, vararg candidates: String): String? {
        candidates.forEach { candidate ->
            columns.firstOrNull { it.equals(candidate, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    private fun queryScopedPackages(db: SQLiteDatabase, schema: Schema): Set<String> {
        // 部分分支没有 enabled 列：此时不筛启用状态，只要模块出现在 scope 表里就报，
        // 比因为一列缺失而整页显示「未检测到」更符合用户预期。
        val enabledPredicate = schema.enabledColumn?.let {
            if (schema.modulesTable == schema.scopeTable) {
                " AND CAST(\"$it\" AS INTEGER) = 1"
            } else {
                " AND CAST(m.\"$it\" AS INTEGER) = 1"
            }
        }.orEmpty()

        val sql = if (schema.modulesTable == schema.scopeTable) {
            "SELECT DISTINCT \"${schema.modulePackage}\" " +
                "FROM \"${schema.modulesTable}\" " +
                "WHERE \"${schema.scopePackage}\" = ?$enabledPredicate"
        } else {
            "SELECT DISTINCT m.\"${schema.modulePackage}\" " +
                "FROM \"${schema.modulesTable}\" m " +
                "INNER JOIN \"${schema.scopeTable}\" s " +
                "ON s.\"${schema.scopeJoin}\" = m.\"${schema.moduleJoin}\" " +
                "WHERE s.\"${schema.scopePackage}\" = ?$enabledPredicate"
        }

        val packages = mutableSetOf<String>()
        db.rawQuery(sql, arrayOf(SYSTEM_UI_PACKAGE)).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }?.let(packages::add)
            }
        }
        return packages
    }

    // ---- root ----

    /**
     * 通过 `su -c` 执行一条只读命令并取回 stdout。
     *
     * 失败时返回 null 而不是抛异常：没有 root 是常见情况，调用方要能把它显示成
     * 「读取失败」而不是让整张卡片崩掉。
     */
    private fun runRoot(command: String): ByteArray? {
        val process = runCatching {
            ProcessBuilder(ROOT_SHELL, "-c", command).start()
        }.getOrNull() ?: return null
        val bytes = process.inputStream.use { it.readBytes() }
        process.errorStream.use { it.readBytes() }
        val exit = process.waitFor()
        return if (exit == 0 && bytes.isNotEmpty()) bytes else null
    }
}
