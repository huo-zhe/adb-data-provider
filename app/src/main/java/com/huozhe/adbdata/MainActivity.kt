package com.huozhe.adbdata

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var infoView: TextView
    private lateinit var addrView: TextView
    private lateinit var lanView: TextView
    private lateinit var portEdit: EditText
    private val ui = Handler(Looper.getMainLooper())

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, grant ->
        ui.post {
            renderStatus()
            if (grant == PackageManager.PERMISSION_GRANTED) {
                toast("Shizuku 已授权")
                refreshApps()
                autoStartDav()
            } else {
                toast("Shizuku 权限被拒绝")
            }
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        ui.post { renderStatus(); autoStartDav() }
    }

    private val binderDead = Shizuku.OnBinderDeadListener {
        ui.post { renderStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    override fun onResume() {
        super.onResume()
        runCatching {
            Shizuku.addRequestPermissionResultListener(permListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceived)
            Shizuku.addBinderDeadListener(binderDead)
        }
        renderStatus()
        autoStartDav()
    }

    override fun onPause() {
        runCatching {
            Shizuku.removeRequestPermissionResultListener(permListener)
            Shizuku.removeBinderReceivedListener(binderReceived)
            Shizuku.removeBinderDeadListener(binderDead)
        }
        super.onPause()
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "可调试数据目录"
            textSize = 22f
            gravity = Gravity.START
        })

        root.addView(TextView(this).apply {
            text = "把「可调试应用」的 /data/data 提供给 MT / NP 等文件管理器使用。"
            textSize = 14f
            setPadding(0, dp(8), 0, dp(12))
        })

        statusView = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(statusView)

        root.addView(button("① 请求 Shizuku 权限") { requestShizuku() })
        root.addView(button("② 刷新可调试应用列表") { refreshApps() })
        root.addView(button("③ 允许后台常驻（电池优化白名单）") { requestIgnoreBattery() })

        // --- WebDAV 地址行（可直接选中复制） ---
        root.addView(TextView(this).apply {
            text = "本地地址："
            textSize = 14f
            setPadding(0, dp(14), 0, dp(4))
        })

        addrView = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(0xFFF0F0F0.toInt())
        }
        root.addView(addrView)

        val addrRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addrRow.addView(buttonInRow("复制本机地址") { copyAddress(addrView.text.toString()) }, weight(1f))
        addrRow.addView(buttonInRow("应用新端口") { applyPort() }, weight(1f))
        root.addView(addrRow)

        root.addView(TextView(this).apply {
            text = "局域网地址："
            textSize = 14f
            setPadding(0, dp(12), 0, dp(4))
        })
        lanView = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(0xFFF0F0F0.toInt())
        }
        root.addView(lanView)
        root.addView(buttonInRow("复制局域网地址") {
            val t = lanView.text.toString()
            if (t.startsWith("http")) copyAddress(t) else toast("当前没有局域网地址")
        })

        root.addView(TextView(this).apply {
            text = "端口（可改，默认 ${WebDavService.DEFAULT_PORT}）："
            textSize = 13f
            setPadding(0, dp(10), 0, dp(4))
        })
        portEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(WebDavService.loadPort(this@MainActivity).toString())
        }
        root.addView(portEdit)

        infoView = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(16), 0, 0)
        }
        root.addView(infoView)

        root.addView(TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(16), 0, 0)
            text = """
                使用步骤：
                1. 手机装好 Shizuku 并通过「无线调试」或 root 启动它；
                2. 本应用点「请求 Shizuku 权限」并允许；
                3. 点「刷新可调试应用列表」；
                4. MT 管理器：添加本地存储 → 选「可调试应用数据」→ 授权；
                   NP 管理器：添加存储 → WebDAV → 填入上面的地址（可点「复制地址」）。

                说明：
                · 只能访问 android:debuggable=true 的应用（release 包不行）；
                · 无 root 时这是系统限制，任何工具都无法绕过；
                · NP 管理器的「本地存储(SAF)」模式对 /data/data 支持有问题（大目录会卡住），
                  请让 NP 用上面的 WebDAV 地址；MT 用本地存储(SAF) 即可。
            """.trimIndent()
        })

        return ScrollView(this).apply { addView(root) }
    }

    private fun weight(w: Float) = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w)
        .apply { marginStart = dp(4); marginEnd = dp(4) }

    private fun button(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

    private fun buttonInRow(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------------------------ 逻辑

    private fun requestShizuku() {
        if (!Shell.binderAlive()) {
            toast("Shizuku 未运行：请先打开 Shizuku 并用无线调试/root 启动")
            return
        }
        if (Shell.hasPermission()) {
            toast("已有 Shizuku 权限")
            renderStatus()
            autoStartDav()
            return
        }
        runCatching { Shizuku.requestPermission(0) }
            .onFailure { toast("请求失败：${it.message}") }
    }

    private fun refreshApps() {
        if (!Shell.hasPermission()) {
            toast("请先授予 Shizuku 权限")
            return
        }
        infoView.text = "正在扫描可调试应用…"
        thread {
            val list = runCatching { AppCache.scan() }.getOrDefault(emptyList())
            if (list.isNotEmpty()) AppCache.save(this, list)
            ui.post {
                infoView.text = if (list.isEmpty())
                    "没有找到可调试应用。\n（只有 android:debuggable=true 的包才能被访问）"
                else
                    "已缓存 ${list.size} 个可调试应用：\n" + list.joinToString("\n") { "· $it" }
                toast("扫描完成：${list.size} 个")
            }
        }
    }

    /** 打开应用即自动启动 WebDAV（无启停按钮） */
    private fun autoStartDav() {
        if (!Shell.hasPermission()) return
        // 先保证进程内有服务实例（即使前台服务启动失败也能用）
        runCatching { DavServerManager.ensureStarted(this) }
        if (WebDavService.running) {
            ui.postDelayed({ renderStatus() }, 300)
            return
        }
        val i = Intent(this, WebDavService::class.java)
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(i)
            } else {
                startService(i)
            }
        }
        ui.postDelayed({ renderStatus() }, 600)
    }

    /** 让系统不要杀掉本应用，保证 WebDAV 常驻可用 */
    private fun requestIgnoreBattery() {
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("已在电池优化白名单中")
            return
        }
        val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(android.net.Uri.parse("package:$packageName"))
        runCatching { startActivity(i) }.onFailure {
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.onFailure { toast("无法打开电池优化设置") }
        }
    }

    private fun copyAddress(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("WebDAV 地址", text))
        toast("已复制：$text")
    }

    private fun applyPort() {
        val p = portEdit.text.toString().trim().toIntOrNull()
        if (p == null || p !in 1024..65535) {
            toast("端口需在 1024-65535 之间")
            return
        }
        WebDavService.savePort(this, p)
        // 重启服务让新端口生效
        stopService(Intent(this, WebDavService::class.java))
        DavServerManager.stop()
        ui.postDelayed({
            autoStartDav()
            toast("端口已改为 $p")
        }, 400)
    }

    private fun renderStatus() {
        val alive = Shell.binderAlive()
        val granted = Shell.hasPermission()
        val cached = AppCache.load(this).size
        val port = WebDavService.loadPort(this)
        val davOn = WebDavService.running && WebDavService.activePort == port
        addrView.text = "http://127.0.0.1:$port/"
        val lan = lanIpv4()
        lanView.text = if (lan != null) "http://$lan:$port/" else "未连接到局域网（请先连 Wi-Fi）"
        statusView.text = buildString {
            append("Shizuku：").append(if (alive) "已连接" else "未运行").append('\n')
            append("权限：").append(if (granted) "已授权" else "未授权").append('\n')
            append("已缓存可调试应用：").append(cached).append(" 个").append('\n')
            append("WebDAV：").append(if (davOn) "运行中" else "未启动")
        }
    }

    /** 取手机当前的局域网 IPv4（Wi-Fi/热点） */
    private fun lanIpv4(): String? {
        return runCatching {
            for (ni in java.net.NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr.address.size == 4) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("127.") || ip.startsWith("169.254.")) continue
                        return@runCatching ip
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
