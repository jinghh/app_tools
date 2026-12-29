package com.jhh.myapptools.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.jhh.myapptools.ai.AiConfigStore
import com.jhh.myapptools.ai.ui.AiSettingsContent
import com.jhh.myapptools.download.DownloadCenter
import com.jhh.myapptools.download.DownloadDirStore
import com.jhh.myapptools.util.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 统一设置页：保存目录、清理缓存、模型设置集中在此处理。
 *
 * 保存目录用 SAF 授权目录并持久化写权限，统一控制下载与工具产物的落盘位置；
 * 清理缓存沿用 [AppStorage] 的「保留最近结果」语义；
 * 模型设置复用 [AiSettingsContent]，与独立 [com.jhh.myapptools.ai.ui.AiSettingsActivity] 保持同一份实现。
 */
@Composable
internal fun SettingsScreen(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloadState by DownloadCenter.state.collectAsState()
    val aiConfigStore = remember { AiConfigStore(context) }
    val aiInitial = remember { aiConfigStore.load() }

    var downloadDir by remember { mutableStateOf(DownloadDirStore.current(context)) }
    var storageBytes by remember { mutableLongStateOf(0L) }
    var aiSummary by remember { mutableStateOf("${aiInitial.name} · ${aiInitial.model}") }

    val pickDirLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val target = DownloadDirStore.setTarget(context, uri)
        downloadDir = target
        Toast.makeText(
            context,
            if (target != null) "保存目录已设为：${target.displayName}"
            else "目录授权失败，请重新选择",
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun refreshStorage() {
        scope.launch {
            storageBytes = withContext(Dispatchers.IO) { AppStorage.totalBytes(context) }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        downloadDir = DownloadDirStore.current(context)
        refreshStorage()
    }

    ScreenScaffold(modifier = modifier, title = "设置") {
        // 1. 下载目录
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("保存目录", style = MaterialTheme.typography.titleMedium)
                Text(
                    "当前：${downloadDir?.displayName ?: "默认（系统下载目录 / 相册，由各工具页一键保存）"}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { pickDirLauncher.launch(null) },
                        enabled = !downloadState.running,
                        modifier = Modifier.weight(1f),
                    ) { Text("选择目录", maxLines = 1) }
                    OutlinedButton(
                        onClick = {
                            DownloadDirStore.clear(context)
                            downloadDir = null
                            Toast.makeText(context, "已恢复默认保存目录", Toast.LENGTH_SHORT).show()
                        },
                        enabled = !downloadState.running && downloadDir != null,
                        modifier = Modifier.weight(1f),
                    ) { Text("恢复默认", maxLines = 1) }
                }
                Text(
                    "选定目录后，下载完成及各工具点「存到下载 / 保存 GIF / 存到相册」时，" +
                        "都会保存到该目录（同名自动加序号）；下载还会在应用内保留一份供「转 GIF」「生成爆款标题」使用。" +
                        "复制失败不阻断下载。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 2. 清理缓存
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("清理缓存", style = MaterialTheme.typography.titleMedium)
                Text(
                    "缓存与产物共占用 ${formatBytes(storageBytes)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val freed = withContext(Dispatchers.IO) { AppStorage.clean(context) }
                            DownloadCenter.refreshResumable(context)
                            Toast.makeText(
                                context,
                                "已释放 ${formatBytes(freed)}",
                                Toast.LENGTH_SHORT,
                            ).show()
                            refreshStorage()
                        }
                    },
                    enabled = !downloadState.running,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("清理缓存（保留最近结果）") }
                Text(
                    "清理范围：下载残留与成品、转 GIF / 压缩产物、导入的临时副本；" +
                        "每个目录保留最新的一份。下载进行中不可用；下载记录与自定义目录不受影响。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 3. 模型设置（收起时只显示摘要，避免设置页过长）
        CollapsibleSection(
            title = "模型设置",
            summary = "服务商：$aiSummary",
        ) {
            AiSettingsContent(
                initial = aiInitial,
                onSave = { config ->
                    runCatching { aiConfigStore.save(config) }
                        .onSuccess {
                            aiSummary = "${config.name} · ${config.model}"
                            Toast.makeText(context, "已保存模型配置", Toast.LENGTH_SHORT).show()
                        }
                        .onFailure { e ->
                            Toast.makeText(
                                context,
                                "保存失败（Key 不会明文保存）：${e.message ?: "设备不支持安全存储"}",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                },
            )
        }
    }
}
