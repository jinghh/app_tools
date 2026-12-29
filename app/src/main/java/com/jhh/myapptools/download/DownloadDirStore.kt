package com.jhh.myapptools.download

import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.util.Locale

/**
 * 自定义下载目录（SAF `ACTION_OPEN_DOCUMENT_TREE`）。
 *
 * - 保存用户授权过的目录 Uri 与可读名称，权限随 App 持久化（不受缓存清理影响）；
 * - 下载及工具产物保存时写入该目录（下载还会保留一份在应用专属目录供转 GIF / 标题等工具使用）；
 * - 授权失效或复制失败时不阻断下载，只记录日志，由调用方回退默认目录。
 */
internal object DownloadDirStore {

    data class Target(val uri: Uri, val displayName: String)

    private const val PREFS_NAME = "download_dir"
    private const val KEY_URI = "tree_uri"
    private const val KEY_NAME = "display_name"

    /** 当前已授权的自定义目录；未设置或权限失效时返回 null（即使用默认目录） */
    fun current(context: Context): Target? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val uriString = prefs.getString(KEY_URI, null) ?: return null
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (!hasWritePermission(context, uri)) return null
        return Target(uri, prefs.getString(KEY_NAME, null) ?: friendlyName(uri))
    }

    /** 在 SAF 选择回调里调用：立即持久化读写权限并保存目录 */
    fun setTarget(context: Context, treeUri: Uri): Target? {
        val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val ok = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, takeFlags)
        }.isSuccess
        if (!ok || !hasWritePermission(context, treeUri)) return null
        val target = Target(treeUri, friendlyName(treeUri))
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_URI, treeUri.toString())
            .putString(KEY_NAME, target.displayName)
            .apply()
        return target
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** 把下载成品导出到自定义目录；返回人类可读的结果日志（每文件一条） */
    fun exportFiles(context: Context, files: List<File>): List<String> {
        val target = current(context) ?: return emptyList()
        val resolver = context.contentResolver
        val root = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(
                target.uri,
                DocumentsContract.getTreeDocumentId(target.uri),
            )
        }.getOrNull() ?: return listOf("自定义下载目录不可用，已回退应用默认目录")
        val existing = childNames(resolver, target.uri)

        return files.map { file ->
            val mime = mimeOf(file)
            val name = uniqueName(existing, file.name)
            val result = runCatching {
                val doc = DocumentsContract.createDocument(resolver, root, mime, name)
                    ?: error("createDocument 返回 null")
                resolver.openOutputStream(doc)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                } ?: error("openOutputStream 返回 null")
                existing.add(name)
                "已保存到所选目录：${target.displayName}/$name"
            }
            result.fold(
                onSuccess = { it },
                onFailure = { "导出到所选目录失败（${it.message ?: "未知错误"}），成品仍在应用默认目录" },
            )
        }
    }

    private fun hasWritePermission(context: Context, uri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { p: UriPermission ->
            p.uri == uri && p.isWritePermission && p.isReadPermission
        }

    private fun childNames(
        resolver: android.content.ContentResolver,
        treeUri: Uri,
    ): MutableSet<String> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri),
        )
        val names = mutableSetOf<String>()
        runCatching {
            resolver.query(
                children,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (idx >= 0) {
                    while (cursor.moveToNext()) cursor.getString(idx)?.let { names.add(it) }
                }
            }
        }
        return names
    }

    /** 同目录重名时追加 _1 / _2，避免覆盖用户之前下载的文件 */
    private fun uniqueName(existing: Set<String>, desired: String): String {
        if (desired !in existing) return desired
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var i = 1
        while (true) {
            val candidate = "${base}_$i$ext"
            if (candidate !in existing) return candidate
            i++
        }
    }

    private fun friendlyName(uri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        val path = docId?.substringAfter(':', docId)?.trimEnd('/')
        if (!path.isNullOrBlank()) return path.substringAfterLast('/')
        return uri.lastPathSegment ?: "已选目录"
    }

    private fun mimeOf(file: File): String = when (file.extension.lowercase(Locale.US)) {
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "mov", "m4v" -> "video/quicktime"
        else -> "video/mp4"
    }
}
