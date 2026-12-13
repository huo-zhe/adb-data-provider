package com.huozhe.adbdata

import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 通过 Shizuku（shell uid 2000）执行命令。
 *
 * 性能要点：
 *  - 每次 newProcess 都有几十毫秒到数百毫秒开销，文件管理器会**逐条**调用
 *    queryDocument/getDocumentType，所以文本命令复用**常驻 shell 会话**；
 *  - 二进制读写（cat）仍然每个文件单独起进程，避免污染会话。
 */
object Shell {

    fun binderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean {
        if (!binderAlive()) return false
        return runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    private fun service(): IShizukuService =
        IShizukuService.Stub.asInterface(Shizuku.getBinder())

    fun start(script: String): IRemoteProcess =
        service().newProcess(arrayOf("sh", "-c", script), null, "/")

    fun out(rp: IRemoteProcess): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(rp.getInputStream())

    fun err(rp: IRemoteProcess): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(rp.getErrorStream())

    // ------------------------------------------------------------------ 常驻会话

    private val session = ShellSession()

    /** 用一个常驻 sh 会话执行文本命令，返回 (输出, 退出码)；失败返回 null。 */
    fun text(script: String, timeoutMs: Long = 15_000): Pair<String, Int>? =
        session.exec(script, timeoutMs)

    // ------------------------------------------------------------------ 一次性执行

    data class Out(val code: Int, val stdout: String, val stderr: String) {
        val ok: Boolean get() = code == 0
        val text: String get() = if (stdout.isNotEmpty()) stdout else stderr
    }

    fun exec(script: String): Out {
        var rp: IRemoteProcess? = null
        return try {
            val proc = start(script)
            rp = proc
            val bout = ByteArrayOutputStream()
            val berr = ByteArrayOutputStream()
            val t1 = Thread { runCatching { out(proc).use { it.copyTo(bout) } } }
            val t2 = Thread { runCatching { err(proc).use { it.copyTo(berr) } } }
            t1.isDaemon = true
            t2.isDaemon = true
            t1.start()
            t2.start()
            val code = proc.waitFor()
            t1.join(3000)
            t2.join(3000)
            Out(code, bout.toString("UTF-8"), berr.toString("UTF-8"))
        } catch (t: Throwable) {
            Out(-1, "", t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { rp?.destroy() }
        }
    }

    fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 以可调试应用身份运行命令。
     * 优先走常驻会话（快）；会话不可用时退回一次性进程。
     */
    fun runAs(pkg: String, script: String): Out {
        val cmd = "run-as ${shellQuote(pkg)} sh -c ${shellQuote(script)}"
        val r = text(cmd)
        if (r != null) return Out(r.second, r.first, "")
        return exec(cmd)
    }

    fun isDebuggable(pkg: String): Boolean =
        runAs(pkg, "true").ok

    // ------------------------------------------------------------------

    private class ShellSession {
        private var proc: IRemoteProcess? = null
        private var reader: BufferedReader? = null
        private var writer: BufferedWriter? = null
        private var seq = 0
        private val lock = Any()
        private val pool = Executors.newSingleThreadExecutor { r ->
            Thread(r, "shizuku-sh").apply { isDaemon = true }
        }

        private fun ensure(): Boolean {
            if (proc != null) return true
            return try {
                val p = IShizukuService.Stub.asInterface(Shizuku.getBinder())
                    .newProcess(arrayOf("sh"), null, "/")
                proc = p
                reader = BufferedReader(InputStreamReader(
                    ParcelFileDescriptor.AutoCloseInputStream(p.getInputStream()), "UTF-8"))
                writer = BufferedWriter(OutputStreamWriter(
                    ParcelFileDescriptor.AutoCloseOutputStream(p.getOutputStream()), "UTF-8"))
                // 把 stderr 合并到 stdout，避免 stderr 缓冲写满导致卡死
                writer!!.write("exec 2>&1\n")
                writer!!.flush()
                true
            } catch (t: Throwable) {
                close()
                false
            }
        }

        fun exec(cmd: String, timeoutMs: Long): Pair<String, Int>? = synchronized(lock) {
            if (!ensure()) return null
            val id = ++seq
            val marker = "__END_${id}__"
            return try {
                val future = pool.submit<Pair<String, Int>?> {
                    val w = writer ?: return@submit null
                    val r = reader ?: return@submit null
                    w.write(cmd + "\n")
                    w.write("echo ${marker}\$?\n")
                    w.flush()
                    val sb = StringBuilder()
                    var code = -1
                    while (true) {
                        val line = r.readLine() ?: return@submit null
                        if (line.startsWith(marker)) {
                            code = line.substring(marker.length).trim().toIntOrNull() ?: 0
                            break
                        }
                        sb.append(line).append('\n')
                    }
                    Pair(sb.toString(), code)
                }
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                close()
                null
            }
        }

        fun close() {
            runCatching { writer?.close() }
            runCatching { reader?.close() }
            runCatching { proc?.destroy() }
            proc = null
            reader = null
            writer = null
        }
    }
}
