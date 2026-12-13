package com.huozhe.adbdata

import android.app.Application
import kotlin.concurrent.thread

/**
 * 进程一启动就：① 架好 WebDAV ② 预热 Shizuku 会话。
 *
 * 这样不依赖“先打开界面/先点一次目录”，MT/NP 随时连 127.0.0.1 都能用。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()

        // 1) 先起 WebDAV（纯进程内，不依赖前台服务是否成功）
        runCatching { DavServerManager.ensureStarted(this) }

        // 2) 后台预热 Shizuku 会话，避免第一次请求因冷启动超时
        thread {
            runCatching {
                if (Shell.hasPermission()) {
                    Shell.runAs("com.android.shell", "true")
                }
            }
        }

        // 3) 顺便拉起前台服务，提升存活率
        runCatching { WebDavService.startQuiet(this) }
    }
}
