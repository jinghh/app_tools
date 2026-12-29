package com.jhh.myapptools.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.jhh.myapptools.download.DownloadCenter
import com.jhh.myapptools.download.DownloadHistory
import com.jhh.myapptools.util.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 下载记录页：展示已记录的下载链接，误删成品后可一键重新下载。
 *
 * 记录由 [DownloadCenter] 在下载开始/成功时写入 [DownloadHistory]，
 * 本页只读并在 ON_RESUME 刷新，不持有长期状态。
 */
@Composable
internal fun DownloadHistoryScreen(
    modifier: Modifier = Modifier,
    onRedownload: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloadState by DownloadCenter.state.collectAsState()
    var entries by remember { mutableStateOf(emptyList<DownloadHistory.Entry>()) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            entries = withContext(Dispatchers.IO) { DownloadHistory.list(context) }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    val filtered = remember(entries, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            entries
        } else {
            entries.filter { it.url.contains(q, ignoreCase = true) || it.fileName.contains(q, ignoreCase = true) }
        }
    }

    fun copyLink(url: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            Toast.makeText(context, "无法访问剪贴板", Toast.LENGTH_SHORT).show()
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("下载链接", url))
        Toast.makeText(context, "链接已复制", Toast.LENGTH_SHORT).show()
    }

    fun removeEntry(url: String) {
        scope.launch {
            withContext(Dispatchers.IO) { DownloadHistory.remove(context, url) }
            refresh()
        }
    }

    ScreenScaffold(
        modifier = modifier,
        title = "下载记录",
        titleExtra = {
            HelpIcon(
                title = "下载记录",
                text = "每次开始下载都会自动记下链接，下载成功后补全文件名与大小；" +
                    "同一链接只保留最新一条，最多 200 条。\n\n" +
                    "记录保存在应用私有目录，不受「清理临时文件」影响。" +
                    "如果误删了成品，点对应记录的「重新下载」即可再次获取；" +
                    "站点如需登录态，请先在「视频下载」里导入对应 Cookie。",
            )
        },
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "共 ${entries.size} 条记录（按最近下载排序）",
                    style = MaterialTheme.typography.titleSmall,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索链接或文件名") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Filled.Clear, contentDescription = "清除搜索")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { refresh() }) { Text("刷新") }
                    TextButton(
                        onClick = { confirmClear = true },
                        enabled = entries.isNotEmpty(),
                    ) { Text("清空记录") }
                }
            }
        }

        if (filtered.isEmpty()) {
            Text(
                if (entries.isEmpty()) "暂无下载记录，下载任意视频后会自动记录链接"
                else "没有匹配的记录",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
            )
        }

        filtered.forEach { entry ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        entry.fileName.ifBlank { "下载未完成" },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            DownloadHistory.formatTime(entry.timeMillis),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (entry.sizeBytes > 0L) {
                            Text(
                                formatBytes(entry.sizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        entry.url,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { onRedownload(entry.url) },
                            enabled = !downloadState.running,
                            modifier = Modifier.weight(1f),
                        ) { Text("重新下载", maxLines = 1) }
                        OutlinedButton(
                            onClick = { copyLink(entry.url) },
                            modifier = Modifier.weight(1f),
                        ) { Text("复制链接", maxLines = 1) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { removeEntry(entry.url) }) { Text("删除此条") }
                    }
                }
            }
        }

        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("清空下载记录") },
                text = { Text("将删除全部 ${entries.size} 条链接记录，已下载的文件不受影响。确定清空吗？") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmClear = false
                        scope.launch {
                            withContext(Dispatchers.IO) { DownloadHistory.clear(context) }
                            refresh()
                        }
                    }) { Text("清空") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmClear = false }) { Text("取消") }
                },
            )
        }
    }
}
