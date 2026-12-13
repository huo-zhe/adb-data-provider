package com.huozhe.adbdata

import android.content.Context

/** 可调试应用列表缓存（首次扫描较慢，之后直接用缓存） */
object AppCache {

    private const val PREFS = "adbdata_cache"
    private const val KEY_PKGS = "debuggable_pkgs"
    private const val KEY_TIME = "scan_time"

    fun load(ctx: Context): List<String> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PKGS, "") ?: ""
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun scanTime(ctx: Context): Long =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_TIME, 0L)

    fun save(ctx: Context, pkgs: List<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PKGS, pkgs.joinToString("\n"))
            .putLong(KEY_TIME, System.currentTimeMillis())
            .apply()
    }

    /**
     * 扫描所有「可调试」的第三方应用。
     * 逐个 run-as 探测，500 个包大约十几秒，所以只应在后台线程调用一次并缓存。
     */
    fun scan(): List<String> {
        if (!Shell.hasPermission()) return emptyList()
        val script = """
            pm list packages -3 2>/dev/null | sed 's/^package://' | while IFS= read -r p; do
              run-as "${'$'}p" true >/dev/null 2>&1 && echo "${'$'}p"
            done
        """.trimIndent()
        val out = Shell.exec(script)
        return out.stdout.split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
    }
}
