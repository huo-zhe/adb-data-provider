package com.huozhe.adbdata

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.webkit.MimeTypeMap
import moe.shizuku.server.IRemoteProcess
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * SAF 文档提供器：把「可调试应用的 /data/data/<包名>」暴露成一块存储。
 *
 * 设计要点（都是踩坑后的结论）：
 *  1. 目录必须通过 getDocumentType 返回 vnd.android.document/directory，
 *     否则 NP 管理器会把应用目录显示成「未知文件」；
 *  2. 查询必须**严格按调用方传入的 projection 返回列**，
 *     返回多余列会让部分管理器按索引读取时错位，表现为「授权目录不可访问」；
 *  3. 部分管理器会对目录调用 openDocument 做可用性探测，此时返回空流而不是抛异常。
 */
class DataDocumentsProvider : DocumentsProvider() {

    companion object {
        const val AUTHORITY = "com.huozhe.adbdata.documents"
        const val ROOT_ID = "apps"

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_AVAILABLE_BYTES,
            Root.COLUMN_SUMMARY,
        )

        private val DOC_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_SIZE,
            Document.COLUMN_FLAGS,
            Document.COLUMN_ICON,
        )

        private const val DIR_MIME = Document.MIME_TYPE_DIR

        private val DATE_FMT = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    }

    // ------------------------------------------------------------------ 基础

    private data class Loc(val pkg: String, val rel: String) {
        val abs: String
            get() = if (rel.isEmpty()) "/data/data/$pkg" else "/data/data/$pkg/$rel"

        val name: String
            get() = if (rel.isEmpty()) pkg else rel.substringAfterLast('/')
    }

    private fun idOf(pkg: String, rel: String): String =
        if (rel.isEmpty()) "pkg:$pkg" else "pkg:$pkg/$rel"

    private fun parse(id: String): Loc? {
        if (id == ROOT_ID) return null
        if (!id.startsWith("pkg:")) return null
        val rest = id.substring(4)
        if (rest.isEmpty()) return null
        val slash = rest.indexOf('/')
        return if (slash < 0) Loc(rest, "")
        else Loc(rest.substring(0, slash), rest.substring(slash + 1))
    }

    private fun parentOf(abs: String): String {
        val i = abs.lastIndexOf('/')
        return if (i <= 0) "/" else abs.substring(0, i)
    }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    private fun isIn(cols: Array<out String>, key: String): Boolean = cols.contains(key)

    private fun put(row: MatrixCursor.RowBuilder, cols: Array<out String>, key: String, value: Any?) {
        if (isIn(cols, key)) row.add(key, value)
    }

    // ------------------------------------------------------------------ ls 解析

    private data class LsEntry(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val mtimeMs: Long,
    )

    private val lsRegex = Regex(
        "^([-dlbcps])([rwxsStT-]{9})\\s+\\d+\\s+\\S+\\s+\\S+\\s+([\\d,]+)\\s+" +
            "(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2})\\s+(.*)$"
    )

    private fun parseLs(text: String): List<LsEntry> {
        val list = ArrayList<LsEntry>()
        for (raw in text.split('\n')) {
            val line = raw.trimEnd()
            if (line.isEmpty() || line.startsWith("total ")) continue
            val m = lsRegex.find(line) ?: continue
            var name = m.groupValues[6].trim()
            if (name == "." || name == ".." || name.isEmpty()) continue
            if (m.groupValues[1] == "l" && name.contains(" -> ")) {
                name = name.substringBefore(" -> ")
            }
            val size = m.groupValues[3].replace(",", "").toLongOrNull() ?: 0L
            val mtime = runCatching {
                DATE_FMT.parse(m.groupValues[4] + " " + m.groupValues[5])?.time ?: 0L
            }.getOrDefault(0L)
            list.add(LsEntry(name, m.groupValues[1] == "d", size, mtime))
        }
        return list
    }

    /** 用 `ls -lad <path>` 直接 stat 目标本身，不依赖父目录（/data/data 本身列不出来）。 */
    private fun statPath(pkg: String, abs: String): LsEntry? {
        val out = Shell.runAs(pkg, "ls -lad ${Shell.shellQuote(abs)}")
        if (!out.ok) return null
        return parseLs(out.stdout).firstOrNull()
    }

    // ------------------------------------------------------------------ 缓存
    // 文件管理器会逐条调用 queryDocument/getDocumentType，
    // 每次都跑一遍 run-as 会有明显卡顿，这里按短 TTL 缓存。

    private val cacheLock = Any()
    private val listCache = HashMap<String, Pair<Long, List<LsEntry>>>()
    private val statCache = HashMap<String, Pair<Long, LsEntry?>>()
    private val CACHE_TTL_MS = 30_000L

    private fun listCached(pkg: String, abs: String): List<LsEntry> {
        val key = "$pkg|$abs"
        synchronized(cacheLock) {
            listCache[key]?.let { (t, v) ->
                if (System.currentTimeMillis() - t < CACHE_TTL_MS) return v
            }
        }
        val out = Shell.runAs(pkg, "ls -la ${Shell.shellQuote(abs)}")
        val items = if (out.ok) parseLs(out.stdout) else emptyList()
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            listCache[key] = now to items
            // 关键：把本目录每个条目的属性一起建索引。
            // 管理器（如 NP）会对每个条目逐条 queryDocument/getDocumentType，
            // 建好索引后这些调用全部命中内存，不再产生任何 shell 往返。
            val base = abs.trimEnd('/')
            for (e in items) {
                statCache["$pkg|$base/${e.name}"] = now to e
            }
        }
        return items
    }

    private fun statCached(pkg: String, abs: String): LsEntry? {
        val key = "$pkg|$abs"
        synchronized(cacheLock) {
            statCache[key]?.let { (t, v) ->
                if (System.currentTimeMillis() - t < CACHE_TTL_MS) return v
            }
        }
        val st = statPath(pkg, abs)
        synchronized(cacheLock) { statCache[key] = System.currentTimeMillis() to st }
        return st
    }

    private fun invalidate(pkg: String?) {
        synchronized(cacheLock) {
            if (pkg == null) {
                listCache.clear(); statCache.clear()
            } else {
                val pre = "$pkg|"
                listCache.keys.removeAll { it.startsWith(pre) }
                statCache.keys.removeAll { it.startsWith(pre) }
            }
        }
    }

    // ------------------------------------------------------------------ Roots

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: ROOT_COLUMNS
        val cursor = MatrixCursor(cols)
        val row = cursor.newRow()
        put(row, cols, Root.COLUMN_ROOT_ID, ROOT_ID)
        put(row, cols, Root.COLUMN_DOCUMENT_ID, ROOT_ID)
        put(row, cols, Root.COLUMN_TITLE, "可调试应用数据")
        put(row, cols, Root.COLUMN_SUMMARY, "Shizuku · 可调试应用私有目录")
        put(row, cols, Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD)
        put(row, cols, Root.COLUMN_ICON, android.R.drawable.sym_def_app_icon)
        put(row, cols, Root.COLUMN_AVAILABLE_BYTES, -1L)
        return cursor
    }

    // ------------------------------------------------------------------ 查询

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val cols = projection ?: DOC_COLUMNS
        val cursor = MatrixCursor(cols)

        if (documentId == ROOT_ID) {
            addDoc(cursor, cols, ROOT_ID, "可调试应用数据", DIR_MIME, 0L, 0L,
                Document.FLAG_DIR_PREFERS_GRID)
            return cursor
        }

        val loc = parse(documentId) ?: throw FileNotFoundException(documentId)

        // 应用根目录一定是目录：不要用父目录判断（/data/data 本身 shell 列不出来）
        if (loc.rel.isEmpty()) {
            addDoc(cursor, cols, documentId, loc.pkg, DIR_MIME, 0L,
                AppCache.scanTime(context!!), Document.FLAG_DIR_PREFERS_GRID)
            return cursor
        }

        val st = statCached(loc.pkg, loc.abs) ?: throw FileNotFoundException(documentId)
        addDoc(cursor, cols, documentId, loc.name,
            if (st.isDir) DIR_MIME else mimeOf(loc.name), st.size, st.mtimeMs,
            flagsFor(st.isDir, false))
        return cursor
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cols = projection ?: DOC_COLUMNS
        val cursor = MatrixCursor(cols)

        if (parentDocumentId == ROOT_ID) {
            val ctx = context ?: return cursor
            for (pkg in AppCache.load(ctx)) {
                addDoc(cursor, cols, idOf(pkg, ""), pkg, DIR_MIME, 0L,
                    AppCache.scanTime(ctx), Document.FLAG_DIR_PREFERS_GRID)
            }
            return cursor
        }

        val loc = parse(parentDocumentId) ?: return cursor
        for (e in listCached(loc.pkg, loc.abs)) {
            val childRel = if (loc.rel.isEmpty()) e.name else loc.rel + "/" + e.name
            addDoc(cursor, cols, idOf(loc.pkg, childRel), e.name,
                if (e.isDir) DIR_MIME else mimeOf(e.name), e.size, e.mtimeMs,
                flagsFor(e.isDir, false))
        }
        return cursor
    }

    override fun querySearchDocuments(
        rootId: String,
        query: String,
        projection: Array<out String>?,
    ): Cursor = MatrixCursor(projection ?: DOC_COLUMNS)

    private fun flagsFor(isDir: Boolean, isPkgRoot: Boolean): Int {
        if (isDir) {
            var f = Document.FLAG_DIR_PREFERS_GRID
            if (!isPkgRoot) {
                f = f or Document.FLAG_DIR_SUPPORTS_CREATE or
                    Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
            }
            return f
        }
        return Document.FLAG_SUPPORTS_WRITE or
            Document.FLAG_SUPPORTS_DELETE or
            Document.FLAG_SUPPORTS_RENAME
    }

    private fun addDoc(
        cursor: MatrixCursor,
        cols: Array<out String>,
        id: String,
        name: String,
        mime: String,
        size: Long,
        mtime: Long,
        flags: Int,
    ) {
        val row = cursor.newRow()
        put(row, cols, Document.COLUMN_DOCUMENT_ID, id)
        put(row, cols, Document.COLUMN_DISPLAY_NAME, name)
        put(row, cols, Document.COLUMN_MIME_TYPE, mime)
        put(row, cols, Document.COLUMN_LAST_MODIFIED, mtime)
        put(row, cols, Document.COLUMN_SIZE, size)
        put(row, cols, Document.COLUMN_FLAGS, flags)
        put(row, cols, Document.COLUMN_ICON, android.R.drawable.sym_def_app_icon)
    }

    override fun getDocumentType(documentId: String): String {
        if (documentId == ROOT_ID) return DIR_MIME
        val loc = parse(documentId) ?: return "application/octet-stream"
        if (loc.rel.isEmpty()) return DIR_MIME
        val st = statCached(loc.pkg, loc.abs)
        if (st != null) return if (st.isDir) DIR_MIME else mimeOf(loc.name)
        return mimeOf(loc.name)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        if (parentDocumentId == ROOT_ID) return documentId.startsWith("pkg:")
        val p = parse(parentDocumentId) ?: return false
        val c = parse(documentId) ?: return false
        return c.pkg == p.pkg && (p.rel.isEmpty() || c.rel.startsWith(p.rel + "/"))
    }

    // ------------------------------------------------------------------ 读写

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val loc = parse(documentId) ?: throw FileNotFoundException(documentId)

        // 目录：部分管理器会 openDocument 做可用性探测，返回空流而非抛异常
        val isDir = loc.rel.isEmpty() || (statCached(loc.pkg, loc.abs)?.isDir ?: false)
        if (isDir) {
            val empty = ParcelFileDescriptor.createPipe()
            runCatching { empty[1].close() }
            return empty[0]
        }

        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]

        val writing = mode.contains('w') || mode.contains('a')

        if (writing) {
            val append = mode.contains('a')
            val redirect = (if (append) "cat >> " else "cat > ") + Shell.shellQuote(loc.abs)
            val script = "run-as ${Shell.shellQuote(loc.pkg)} sh -c ${Shell.shellQuote(redirect)}"

            Thread {
                var rp: IRemoteProcess? = null
                try {
                    val proc = Shell.start(script)
                    rp = proc
                    ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                        ParcelFileDescriptor.AutoCloseOutputStream(proc.getOutputStream()).use { output ->
                            input.copyTo(output)
                        }
                    }
                    proc.waitFor()
                } catch (_: Throwable) {
                } finally {
                    runCatching { rp?.destroy() }
                }
            }.apply { isDaemon = true }.start()

            return writeEnd
        }

        val script = "run-as ${Shell.shellQuote(loc.pkg)} sh -c " +
            Shell.shellQuote("cat " + Shell.shellQuote(loc.abs))

        Thread {
            var rp: IRemoteProcess? = null
            try {
                val proc = Shell.start(script)
                rp = proc
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { output ->
                    ParcelFileDescriptor.AutoCloseInputStream(proc.getInputStream()).use { input ->
                        input.copyTo(output)
                    }
                }
                proc.waitFor()
            } catch (_: Throwable) {
            } finally {
                runCatching { rp?.destroy() }
                runCatching { writeEnd.close() }
            }
        }.apply { isDaemon = true }.start()

        return readEnd
    }

    // ------------------------------------------------------------------ 增删改

    override fun createDocument(
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): String {
        val loc = parse(parentDocumentId) ?: throw FileNotFoundException(parentDocumentId)
        if (loc.rel.isEmpty()) throw UnsupportedOperationException("不能在应用根目录创建")
        val rel = loc.rel + "/" + displayName
        val abs = "/data/data/${loc.pkg}/$rel"
        val script = if (mimeType == DIR_MIME) {
            "mkdir -p ${Shell.shellQuote(abs)}"
        } else {
            ": > ${Shell.shellQuote(abs)}"
        }
        val out = Shell.runAs(loc.pkg, script)
        if (!out.ok) throw IllegalStateException(out.text)
        invalidate(loc.pkg)
        return idOf(loc.pkg, rel)
    }

    override fun deleteDocument(documentId: String) {
        val loc = parse(documentId) ?: throw FileNotFoundException(documentId)
        if (loc.rel.isEmpty()) throw UnsupportedOperationException("不能删除应用根目录")
        val out = Shell.runAs(loc.pkg, "rm -rf ${Shell.shellQuote(loc.abs)}")
        if (!out.ok) throw IllegalStateException(out.text)
        invalidate(loc.pkg)
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val loc = parse(documentId) ?: throw FileNotFoundException(documentId)
        if (loc.rel.isEmpty()) throw UnsupportedOperationException("不能重命名应用根目录")
        val newRel = if (loc.rel.contains('/')) {
            loc.rel.substringBeforeLast('/') + "/" + displayName
        } else {
            displayName
        }
        val newAbs = "/data/data/${loc.pkg}/$newRel"
        val out = Shell.runAs(
            loc.pkg,
            "mv -f ${Shell.shellQuote(loc.abs)} ${Shell.shellQuote(newAbs)}"
        )
        if (!out.ok) throw IllegalStateException(out.text)
        invalidate(loc.pkg)
        return idOf(loc.pkg, newRel)
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onCreate(): Boolean {
        // MT/NP 打开 SAF 时会创建本 provider；顺便把 WebDAV 也架起来，
        // 避免“必须先添加本地存储，WebDAV 才能用”的怪现象。
        runCatching { context?.let { DavServerManager.ensureStarted(it) } }
        return true
    }
}
