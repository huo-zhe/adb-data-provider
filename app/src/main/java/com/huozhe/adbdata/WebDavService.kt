package com.huozhe.adbdata

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 前台服务：常驻 WebDAV 服务，供 NP 管理器等客户端连接。
 * 端口可在界面里修改并持久化。
 */
class WebDavService : Service() {

    companion object {
        const val DEFAULT_PORT = 18888
        private const val PREFS = "davcfg"
        private const val KEY_PORT = "port"
        private const val CHANNEL_ID = "webdav"
        private const val NOTIFICATION_ID = 1001

        val running: Boolean get() = DavServerManager.running

        val activePort: Int get() = DavServerManager.port

        fun loadPort(ctx: Context): Int =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_PORT, DEFAULT_PORT)

        /** 静默启动（App 启动时调用） */
        fun startQuiet(ctx: Context) {
            val i = Intent(ctx, WebDavService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            }
        }

        fun savePort(ctx: Context, port: Int) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_PORT, port).apply()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        startServer()
    }

    private fun startServer() {
        DavServerManager.ensureStarted(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startServer()
        return START_STICKY
    }

    override fun onDestroy() {
        // 不主动停服务：WebDAV 由 DavServerManager 托管，
        // 服务被系统回收后，进程内仍可继续提供访问。
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "WebDAV 服务", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val port = if (running) activePort else loadPort(this)
        return builder
            .setContentTitle("可调试数据目录 · WebDAV")
            .setContentText("http://127.0.0.1:$port/")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
    }
}
