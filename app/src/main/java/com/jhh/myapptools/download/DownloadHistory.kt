package com.jhh.myapptools.download

import android.content.Context
import android.text.format.DateFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Date

/**
 * 下载链接历史：每次开始下载即记下链接，成功后补全文件名与大小。
 *
 * - 落在 `filesDir`（不是 cacheDir），不受「清理临时文件」影响，误删成品后仍可重新下载；
 * - 按 URL 去重，重复下载同一链接只更新记录并置顶，最多保留 [MAX_ENTRIES] 条；
 * - 只存链接与文件名等普通信息，不触碰 Cookie / 凭证。
 */
internal object DownloadHistory {

    data class Entry(
        val url: String,
        /** 下载成功后的文件名；未完成时为空 */
        val fileName: String,
        val timeMillis: Long,
        val sizeBytes: Long,
    )

    private const val FILE_NAME = "download_history.json"
    private const val MAX_ENTRIES = 200
    private val lock = Any()

    fun list(context: Context): List<Entry> = synchronized(lock) {
        readLocked(context)
    }

    /** 开始下载时记录：已存在则仅置顶，不覆盖上次成功的文件名 */
    fun recordStart(context: Context, rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isBlank()) return
        synchronized(lock) {
            val current = readLocked(context)
            val existing = current.firstOrNull { it.url == url }
            val next = if (existing != null) {
                buildList {
                    add(existing.copy(timeMillis = System.currentTimeMillis()))
                    addAll(current.filterNot { it.url == url })
                }
            } else {
                listOf(Entry(url, "", System.currentTimeMillis(), 0L)) + current
            }
            writeLocked(context, next)
        }
    }

    /** 下载成功时补全文件名与大小并置顶 */
    fun recordSuccess(context: Context, rawUrl: String, fileName: String, sizeBytes: Long) {
        val url = rawUrl.trim()
        if (url.isBlank()) return
        synchronized(lock) {
            val current = readLocked(context).filterNot { it.url == url }
            val entry = Entry(url, fileName, System.currentTimeMillis(), sizeBytes.coerceAtLeast(0L))
            writeLocked(context, listOf(entry) + current)
        }
    }

    fun remove(context: Context, url: String) {
        synchronized(lock) {
            val current = readLocked(context)
            val next = current.filterNot { it.url == url }
            if (next.size != current.size) writeLocked(context, next)
        }
    }

    fun clear(context: Context) {
        synchronized(lock) { writeLocked(context, emptyList()) }
    }

    /** 展示用时间：yyyy-MM-dd HH:mm（用系统缓存的格式化器，避免每次重组新建） */
    fun formatTime(timeMillis: Long): String =
        DateFormat.format("yyyy-MM-dd HH:mm", Date(timeMillis)).toString()

    private fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    private fun readLocked(context: Context): List<Entry> {
        val f = file(context)
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = obj.optString("url").trim()
                if (url.isBlank()) null else Entry(
                    url = url,
                    fileName = obj.optString("fileName"),
                    timeMillis = obj.optLong("timeMillis"),
                    sizeBytes = obj.optLong("sizeBytes"),
                )
            }.sortedByDescending { it.timeMillis }.take(MAX_ENTRIES)
        }.getOrDefault(emptyList())
    }

    private fun writeLocked(context: Context, entries: List<Entry>) {
        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        val text = runCatching {
            val arr = JSONArray()
            entries.take(MAX_ENTRIES).forEach { e ->
                arr.put(
                    JSONObject()
                        .put("url", e.url)
                        .put("fileName", e.fileName)
                        .put("timeMillis", e.timeMillis)
                        .put("sizeBytes", e.sizeBytes)
                )
            }
            arr.toString()
        }.getOrNull() ?: return
        runCatching {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                // 个别文件系统不允许 renameTo 覆盖已存在文件，回退直接写
                target.writeText(text, Charsets.UTF_8)
            }
        }.also { runCatching { tmp.delete() } }
    }
}
