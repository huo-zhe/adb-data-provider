package com.huozhe.adbdata

import android.net.Uri
import fi.iki.elonen.NanoHTTPD
import java.io.InputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 极简 WebDAV 服务：把「可调试应用的 /data/data」以 WebDAV 形式暴露给
 * NP 管理器等支持 WebDAV 的客户端。
 *
 * 为什么需要它：
 *   部分管理器（NP）在 SAF 下会对每个条目单独发一次 Binder 调用，
 *   几千个文件的目录会长时间转圈；WebDAV 一次 PROPFIND 拿整个目录，
 *   没有逐条 IPC，大目录也能秒开。
 *
 * 路径映射：
 *   /                -> 可调试应用列表（虚拟目录）
 *   /<包名>          -> /data/data/<包名>
 *   /<包名>/<相对路径> -> /data/data/<包名>/<相对路径>
 */
class WebDavServer(port: Int, private val ctx: android.content.Context) : NanoHTTPD(port) {

    companion object {
        private val DATE_FMT = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
        private const val DAV_XML_HEADER =
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
    }

    private data class Target(val pkg: String, val rel: String) {
        val abs: String get() = if (rel.isEmpty()) "/data/data/$pkg" else "/data/data/$pkg/$rel"
    }

    private data class LsEntry(val name: String, val isDir: Boolean, val size: Long, val mtimeMs: Long)

    private val lsRegex = Regex(
        "^([-dlbcps])([rwxsStT-]{9})\\s+\\d+\\s+\\S+\\s+\\S+\\s+([\\d,]+)\\s+" +
            "(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2})\\s+(.*)$"
    )
    private val parseFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    // ------------------------------------------------------------------ 工具

    private fun decodePath(uri: String): String = uri

    private fun resolve(rawUri: String): Target? {
        var p = decodePath(rawUri)
        if (p.startsWith("/")) p = p.substring(1)
        p = p.trimEnd('/')
        if (p.isEmpty()) return null
        val seg = p.split("/", limit = 2)
        val pkg = seg[0]
        if (pkg.isEmpty()) return null
        val rel = if (seg.size > 1) seg[1] else ""
        return Target(pkg, rel)
    }

    private fun hrefFor(t: Target, isDir: Boolean): String {
        val sb = StringBuilder("/")
        sb.append(Uri.encode(t.pkg))
        if (t.rel.isNotEmpty()) {
            for (seg in t.rel.split('/')) {
                if (seg.isEmpty()) continue
                sb.append('/').append(Uri.encode(seg))
            }
        }
        if (isDir) sb.append('/')
        return sb.toString()
    }

    private fun parseLs(text: String): List<LsEntry> {
        val out = ArrayList<LsEntry>()
        for (raw in text.split('\n')) {
            val line = raw.trimEnd()
            if (line.isEmpty() || line.startsWith("total ")) continue
            val m = lsRegex.find(line) ?: continue
            var name = m.groupValues[6].trim()
            if (name == "." || name == ".." || name.isEmpty()) continue
            if (m.groupValues[1] == "l" && name.contains(" -> ")) name = name.substringBefore(" -> ")
            val size = m.groupValues[3].replace(",", "").toLongOrNull() ?: 0L
            val t = runCatching {
                parseFmt.parse(m.groupValues[4] + " " + m.groupValues[5])?.time ?: 0L
            }.getOrDefault(0L)
            out.add(LsEntry(name, m.groupValues[1] == "d", size, t))
        }
        return out
    }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "txt", "log" -> "text/plain"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "apk" -> "application/vnd.android.package-archive"
            "db", "sqlite" -> "application/octet-stream"
            else -> "application/octet-stream"
        }
    }

    private fun entryOf(t: Target): LsEntry? {
        val out = Shell.runAs(t.pkg, "ls -lad ${Shell.shellQuote(t.abs)}")
        if (!out.ok) return null
        return parseLs(out.stdout).firstOrNull()?.copy(name = t.rel.substringAfterLast('/').ifEmpty { t.pkg })
    }

    private fun childrenOf(t: Target): List<LsEntry> {
        val out = Shell.runAs(t.pkg, "ls -la ${Shell.shellQuote(t.abs)}")
        if (!out.ok) return emptyList()
        return parseLs(out.stdout)
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    // ------------------------------------------------------------------ 入口

    override fun serve(session: IHTTPSession): Response {
        return try {
            when (session.method) {
                Method.OPTIONS -> options()
                Method.PROPFIND -> { drainBody(session); propfind(session) }
                Method.GET -> get(session)
                Method.HEAD -> head(session)
                Method.PUT -> put(session)
                Method.DELETE -> delete(session)
                Method.MKCOL -> { drainBody(session); mkcol(session) }
                Method.MOVE -> moveCopy(session, move = true)
                Method.COPY -> moveCopy(session, move = false)
                Method.PROPPATCH -> { drainBody(session); xmlResponse(Response.Status.OK, "") }
                else -> simple(Response.Status.METHOD_NOT_ALLOWED, "unsupported")
            }
        } catch (t: Throwable) {
            simple(Response.Status.INTERNAL_ERROR, "error: " + (t.message ?: ""))
        }
    }

    /** 把请求体读掉（PROPFIND/PROPPATCH 常带 XML body，NanoHTTPD 不会自动消费）。 */
    private fun drainBody(session: IHTTPSession) {
        val len = session.headers["content-length"]?.toLongOrNull() ?: 0L
        if (len <= 0) return
        runCatching {
            val input = session.inputStream
            var remain = len
            val buf = ByteArray(8 * 1024)
            while (remain > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remain).toInt())
                if (n <= 0) break
                remain -= n
            }
        }
    }

    private fun options(): Response {
        val r = simple(Response.Status.OK, "")
        r.addHeader("DAV", "1, 2")
        r.addHeader("Allow", "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, MKCOL, MOVE, COPY, PROPPATCH")
        r.addHeader("MS-Author-Via", "DAV")
        return r
    }

    private fun simple(status: Response.Status, body: String): Response {
        val r = newFixedLengthResponse(status, "text/plain; charset=utf-8", body)
        r.addHeader("DAV", "1, 2")
        return r
    }

    private fun xmlResponse(status: Response.Status, xml: String): Response {
        val r = newFixedLengthResponse(status, "application/xml; charset=utf-8", xml)
        r.addHeader("DAV", "1, 2")
        return r
    }

    @Suppress("EnumEntryName")
    private fun xmlResponse(code: Int, xml: String): Response {
        val r = newFixedLengthResponse(Response.Status.lookup(code) ?: Response.Status.OK,
            "application/xml; charset=utf-8", xml)
        r.addHeader("DAV", "1, 2")
        return r
    }

    // ------------------------------------------------------------------ PROPFIND

    private fun propfind(session: IHTTPSession): Response {
        val rawUri = session.uri
        val depth = session.headers["depth"] ?: "1"

        if (rawUri == "/" || rawUri.isEmpty()) {
            return propfindRoot(depth)
        }
        val t = resolve(rawUri) ?: return simple(Response.Status.NOT_FOUND, "not found")
        val self = entryOf(t) ?: return simple(Response.Status.NOT_FOUND, "not found")

        val sb = StringBuilder()
        sb.append(DAV_XML_HEADER)
        sb.append("<D:multistatus xmlns:D=\"DAV:\">")
        appendResponse(sb, t, self)
        if (self.isDir && depth != "0") {
            for (e in childrenOf(t)) {
                val childRel = if (t.rel.isEmpty()) e.name else t.rel + "/" + e.name
                appendResponse(sb, Target(t.pkg, childRel), e)
            }
        }
        sb.append("</D:multistatus>")
        return xmlResponse(207, sb.toString())
    }

    private fun propfindRoot(depth: String): Response {
        val sb = StringBuilder()
        sb.append(DAV_XML_HEADER)
        sb.append("<D:multistatus xmlns:D=\"DAV:\">")
        // 根
        sb.append(responseBlock("/", "可调试应用数据", true, 0L, 0L))
        if (depth != "0") {
            for (pkg in AppCache.load(ctx)) {
                sb.append(responseBlock("/" + Uri.encode(pkg) + "/", pkg, true, 0L, 0L))
            }
        }
        sb.append("</D:multistatus>")
        return xmlResponse(207, sb.toString())
    }

    private fun responseBlock(href: String, name: String, isDir: Boolean, size: Long, mtime: Long): String {
        val sb = StringBuilder()
        sb.append("<D:response><D:href>").append(xmlEscape(href)).append("</D:href>")
        sb.append("<D:propstat><D:prop>")
        sb.append("<D:displayname>").append(xmlEscape(name)).append("</D:displayname>")
        if (isDir) {
            sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
            sb.append("<D:getcontentlength>0</D:getcontentlength>")
        } else {
            sb.append("<D:resourcetype/>")
            sb.append("<D:getcontentlength>").append(size).append("</D:getcontentlength>")
            sb.append("<D:getcontenttype>").append(mimeOf(name)).append("</D:getcontenttype>")
        }
        // 必须始终带 getlastmodified：部分客户端会直接 new Date(该值) 并 NPE
        val ms = if (mtime > 0) mtime else 0L
        sb.append("<D:getlastmodified>").append(DATE_FMT.format(Date(ms))).append("</D:getlastmodified>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
        sb.append("</D:response>")
        return sb.toString()
    }

    private fun appendResponse(sb: StringBuilder, t: Target, e: LsEntry) {
        val href = hrefFor(t, e.isDir)
        sb.append("<D:response><D:href>").append(xmlEscape(href)).append("</D:href>")
        sb.append("<D:propstat><D:prop>")
        sb.append("<D:displayname>").append(xmlEscape(e.name)).append("</D:displayname>")
        if (e.isDir) {
            sb.append("<D:resourcetype><D:collection/></D:resourcetype>")
            sb.append("<D:getcontentlength>0</D:getcontentlength>")
        } else {
            sb.append("<D:resourcetype/>")
            sb.append("<D:getcontentlength>").append(e.size).append("</D:getcontentlength>")
            sb.append("<D:getcontenttype>").append(mimeOf(e.name)).append("</D:getcontenttype>")
        }
        val ms = if (e.mtimeMs > 0) e.mtimeMs else 0L
        sb.append("<D:getlastmodified>").append(DATE_FMT.format(Date(ms))).append("</D:getlastmodified>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
        sb.append("</D:response>")
    }

    // ------------------------------------------------------------------ 读写

    private fun get(session: IHTTPSession): Response {
        val t = resolve(session.uri) ?: return simple(Response.Status.NOT_FOUND, "not found")
        val e = entryOf(t) ?: return simple(Response.Status.NOT_FOUND, "not found")
        if (e.isDir) return propfind(session)

        val rp = Shell.start("run-as ${Shell.shellQuote(t.pkg)} sh -c " +
            Shell.shellQuote("cat " + Shell.shellQuote(t.abs)))
        val input: InputStream = Shell.out(rp)
        return newFixedLengthResponse(Response.Status.OK, mimeOf(e.name), input, e.size)
    }

    private fun head(session: IHTTPSession): Response {
        val t = resolve(session.uri) ?: return simple(Response.Status.NOT_FOUND, "")
        val e = entryOf(t) ?: return simple(Response.Status.NOT_FOUND, "")
        val r = simple(Response.Status.OK, "")
        r.addHeader("Content-Length", if (e.isDir) "0" else e.size.toString())
        if (!e.isDir) r.addHeader("Content-Type", mimeOf(e.name))
        return r
    }

    private fun put(session: IHTTPSession): Response {
        val t = resolve(session.uri) ?: return simple(Response.Status.FORBIDDEN, "bad path")
        val len = session.headers["content-length"]?.toLongOrNull() ?: -1L

        val rp = Shell.start("run-as ${Shell.shellQuote(t.pkg)} sh -c " +
            Shell.shellQuote("cat > " + Shell.shellQuote(t.abs)))
        try {
            val out = rp.getOutputStream()
            val os = android.os.ParcelFileDescriptor.AutoCloseOutputStream(out)
            val input = session.inputStream
            if (len >= 0) {
                var remain = len
                val buf = ByteArray(64 * 1024)
                while (remain > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remain).toInt())
                    if (n <= 0) break
                    os.write(buf, 0, n)
                    remain -= n
                }
            } else {
                input.copyTo(os)
            }
            os.close()
            rp.waitFor()
        } finally {
            runCatching { rp.destroy() }
        }
        return simple(Response.Status.CREATED, "")
    }

    private fun delete(session: IHTTPSession): Response {
        val t = resolve(session.uri) ?: return simple(Response.Status.FORBIDDEN, "bad path")
        if (t.rel.isEmpty()) return simple(Response.Status.FORBIDDEN, "cannot delete package root")
        val out = Shell.runAs(t.pkg, "rm -rf ${Shell.shellQuote(t.abs)}")
        return if (out.ok) simple(Response.Status.NO_CONTENT, "")
        else simple(Response.Status.INTERNAL_ERROR, out.text)
    }

    private fun mkcol(session: IHTTPSession): Response {
        val t = resolve(session.uri) ?: return simple(Response.Status.FORBIDDEN, "bad path")
        val out = Shell.runAs(t.pkg, "mkdir -p ${Shell.shellQuote(t.abs)}")
        return if (out.ok) simple(Response.Status.CREATED, "")
        else simple(Response.Status.INTERNAL_ERROR, out.text)
    }

    private fun moveCopy(session: IHTTPSession, move: Boolean): Response {
        val src = resolve(session.uri) ?: return simple(Response.Status.FORBIDDEN, "bad src")
        val destHeader = session.headers["destination"] ?: return simple(Response.Status.BAD_REQUEST, "no dest")
        val destPath = runCatching {
            val uri = java.net.URI(destHeader)
            uri.path ?: destHeader
        }.getOrDefault(destHeader)
        val dst = resolve(destPath) ?: return simple(Response.Status.FORBIDDEN, "bad dest")
        if (src.pkg != dst.pkg) return simple(Response.Status.FORBIDDEN, "cross-package move not supported")

        val cmd = if (move) "mv -f" else "cp -rf"
        val out = Shell.runAs(src.pkg, "$cmd ${Shell.shellQuote(src.abs)} ${Shell.shellQuote(dst.abs)}")
        return if (out.ok) simple(if (move) Response.Status.CREATED else Response.Status.CREATED, "")
        else simple(Response.Status.INTERNAL_ERROR, out.text)
    }
}
