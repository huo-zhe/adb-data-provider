package com.huozhe.adbdata

import android.content.Context

/**
 * WebDAV 服务实例管理（进程内单例）。
 *
 * 关键点：不要让 WebDAV 的可用性依赖“用户先打开 App / 先点启动服务”。
 * 只要本进程被拉起（Activity、DocumentsProvider 被系统创建等），
 * 就调用 ensureStarted() 把服务架起来，MT/NP 连 127.0.0.1 时就能用。
 */
object DavServerManager {

    @Volatile
    private var server: WebDavServer? = null

    @Volatile
    var port: Int = 0
        private set

    val running: Boolean get() = server != null

    @Synchronized
    fun ensureStarted(ctx: Context): Boolean {
        if (server != null) return true
        val p = WebDavService.loadPort(ctx)
        val s = WebDavServer(p, ctx.applicationContext)
        return try {
            s.start(30000, false)
            server = s
            port = p
            true
        } catch (t: Throwable) {
            runCatching { s.stop() }
            false
        }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.stop() }
        server = null
        port = 0
    }
}
