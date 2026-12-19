package com.jhh.myapptools.ui

import android.content.Context
import android.net.Uri
import android.os.Build
import android.widget.Toast
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jhh.myapptools.gif.GifConvertCenter
import com.jhh.myapptools.gif.GifToolPrefs
import com.jhh.myapptools.util.formatBytes
import com.jhh.myapptools.gif.GifEncodeResult
import com.jhh.myapptools.media.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * 视频转 GIF 主界面。
 * 引擎结论：纯 Java 编码已实测弃用（慢 29 倍），仅保留 FFmpeg 调色板链路。
 */
@Composable
fun GifToolScreen(
    modifier: Modifier = Modifier,
    /** 由下载模块直传的视频（已在私有目录，无需再经 SAF 导入） */
    preloadedVideo: File? = null,
    onPreloadConsumed: () -> Unit = {},
    /** 把转换结果直传给「GIF 压缩」页（免去手动保存再导入） */
    onSendToCompress: (File) -> Unit = {},
    /** GIF 结果 → 独立的「爆款标题」页 */
    onGenerateTitle: (File) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 任务状态全部放进程级 Center：切 tab 重建本页时从 StateFlow 还原实时进度，
    // 退后台/锁屏由 GifConvertService 保活（详见 GifConvertCenter 注释）。
    val state by GifConvertCenter.state.collectAsState()
    val inputFile = state.inputFile
    val videoInfo = state.videoInfo
    val startSec = state.startSec
    val endSec = state.endSec
    val fps = state.fps
    val width = state.width
    val maxColors = state.maxColors
    val dither = state.dither
    val running = state.running
    val progress = state.fraction
    val stage = state.stage
    val result = state.result
    val errorText = state.errorText
    val diagnostics = state.diagnostics
    val logs = state.logs
    val ffmpegCommand = state.ffmpegCommand

    // 参数记忆（P2-11）：首次进入用上次的偏好值初始化 Center；调整后立即写回偏好
    val gifPrefs = remember { GifToolPrefs(context) }
    LaunchedEffect(Unit) {
        GifConvertCenter.initParamsFromPrefs(
            fps = gifPrefs.fps(),
            width = gifPrefs.width(),
            maxColors = gifPrefs.maxColors(),
            dither = gifPrefs.dither(),
        )
    }

    /**
     * 把当前四项参数写入记忆（与预设/微调共用，保证「最后使用值」总是最新的）。
     * 必须从 Center.state.value 读：updateParams 是同步更新 StateFlow，但本 composable
     * 的局部 val（fps/width/...）要等下次重组才刷新，直接读会存进旧值。
     */
    fun persistParams() {
        val s = GifConvertCenter.state.value
        gifPrefs.save(s.fps, s.width, s.maxColors, s.dither)
    }

    fun appendLog(line: String) = GifConvertCenter.appendLog(line)

    // ---------- 接收下载模块直传的视频 ----------

    LaunchedEffect(preloadedVideo) {
        val file = preloadedVideo ?: return@LaunchedEffect
        val info = withContext(Dispatchers.IO) { VideoMetadata.read(file) }
        GifConvertCenter.acceptInput(file, info)
        onPreloadConsumed()
    }

    // ---------- SAF 导入 ----------

    val pickVideoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val copied = withContext(Dispatchers.IO) { copyVideoToCache(context, uri) }
                if (copied == null) {
                    GifConvertCenter.setError("导入失败：无法读取所选文件")
                    return@launch
                }
                val info = withContext(Dispatchers.IO) { VideoMetadata.read(copied) }
                GifConvertCenter.acceptInput(copied, info)
                appendLog(
                    if (info != null) {
                        "导入成功：${copied.name}（${info.durationMs / 1000}s " +
                            "${info.width}x${info.height}）"
                    } else {
                        "导入成功但无法解析视频元信息"
                    }
                )
            }
        }
    }

    // ---------- 结果导出 ----------

    var pendingSave by remember { mutableStateOf<GifEncodeResult?>(null) }
    val saveGifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/gif")
    ) { uri ->
        val target = pendingSave
        if (uri != null && target != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            target.file.inputStream().use { it.copyTo(out) }
                        } ?: error("openOutputStream 返回 null")
                    }.isSuccess
                }
                if (ok) {
                    Toast.makeText(context, "GIF 已保存成功", Toast.LENGTH_SHORT).show()
                    appendLog("已保存到：$uri")
                } else {
                    Toast.makeText(context, "保存失败，请重试", Toast.LENGTH_LONG).show()
                    appendLog("保存失败：$uri")
                }
            }
        }
    }

    // ---------- 编码执行 ----------

    /**
     * 一键保存到系统「下载」目录（MediaStore，API 29+ 免权限）；
     * SAF 保留为「另存为」入口（P2-6）。
     */
    fun quickSaveToDownloads(file: File) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                saveToPublicDownloads(context, file, mimeForFile(file))
            } != null
            if (ok) {
                Toast.makeText(context, "已保存到系统下载目录", Toast.LENGTH_SHORT).show()
                appendLog("已保存到系统下载目录：${file.name}")
            } else {
                Toast.makeText(context, "保存失败，可改用「另存为…」选择位置", Toast.LENGTH_LONG).show()
                appendLog("保存到下载目录失败：${file.name}")
            }
        }
    }

    fun startEncode() = GifConvertCenter.startEncode(context)

    // ---------- UI ----------

    var fullScreenGif by remember { mutableStateOf<File?>(null) }
    Box(modifier = modifier.fillMaxSize()) {
    ScreenScaffold(
        title = "视频转 GIF",
        titleExtra = {
            HelpIcon(
                title = "视频转 GIF",
                text = "从本地视频截取片段转成 GIF，可调帧率、宽度、颜色数与抖动。\n\n" +
                    "结果默认留在应用缓存里，完成后请点「保存 GIF」或「另存为」长期保留。",
            )
        },
    ) {
        // 导入视频
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("选择视频", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = { pickVideoLauncher.launch(arrayOf("video/*")) },
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("从本地导入（SAF）") }
                videoInfo?.let { info ->
                    Text(
                        "时长 ${info.durationMs / 1000}s · 分辨率 ${info.width}x${info.height}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (info.durationMs > 30_000L) {
                        Text(
                            "超过 30 秒：默认片段 0-30s，可手动调整",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                inputFile?.let { file ->
                    Text(
                        "已复制到私有目录：${file.name}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        // 2. 视频预览
        inputFile?.let { file ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("预览", style = MaterialTheme.typography.titleMedium)
                    VideoPreview(
                        file = file,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(220.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    )
                }
            }
        }

        // 3. 截取区间
        videoInfo?.let { info ->
            val durationSec = info.durationMs / 1000f
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("截取区间", style = MaterialTheme.typography.titleMedium)
                    Text("起点：${startSec.toInt()}s", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = startSec.coerceIn(0f, (endSec - 1f).coerceAtLeast(0f)),
                        onValueChange = { GifConvertCenter.updateParams(startSec = it) },
                        valueRange = 0f..durationSec,
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("终点：${endSec.toInt()}s", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = endSec.coerceIn(0f, durationSec),
                        onValueChange = { value ->
                            GifConvertCenter.updateParams(
                                endSec = value
                                    .coerceAtLeast(startSec + 1f)
                                    .coerceAtMost(durationSec)
                            )
                        },
                        valueRange = 0f..durationSec,
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "预计片段时长：${(endSec - startSec).toInt()}s",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        // 4. 编码参数与引擎选择
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("编码参数", style = MaterialTheme.typography.titleMedium)

                // 画质预设（P2-12）：一键写入四项参数（随之被参数记忆保存），之后仍可单独微调
                Text("画质预设", style = MaterialTheme.typography.bodyMedium)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        "小体积" to GifPreset(8, 360, 64, dither = false),
                        "平衡" to GifPreset(12, 480, 128, dither = true),
                        "高画质" to GifPreset(15, 640, 256, dither = true),
                    ).forEach { (label, preset) ->
                        FilterChip(
                            selected = false,
                            onClick = {
                                GifConvertCenter.updateParams(
                                    fps = preset.fps,
                                    width = preset.width,
                                    maxColors = preset.maxColors,
                                    dither = preset.dither,
                                )
                                persistParams()
                            },
                            enabled = !running,
                            label = { Text(label) },
                        )
                    }
                }

                ChipRow(
                    label = "帧率 FPS",
                    options = listOf(6, 8, 10, 12, 15, 20),
                    current = fps,
                    enabled = !running,
                ) { GifConvertCenter.updateParams(fps = it); persistParams() }

                ChipRow(
                    label = "输出宽度 px（保持宽高比，不放大）",
                    options = listOf(240, 320, 360, 480, 640),
                    current = width,
                    enabled = !running,
                ) { GifConvertCenter.updateParams(width = it); persistParams() }

                ChipRow(
                    label = "调色板颜色数（压缩模块将按此级联降参）",
                    options = listOf(256, 128, 64, 32),
                    current = maxColors,
                    enabled = !running,
                ) { GifConvertCenter.updateParams(maxColors = it); persistParams() }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Bayer 抖动", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = dither,
                        onCheckedChange = { GifConvertCenter.updateParams(dither = it); persistParams() },
                        enabled = !running,
                    )
                }
            }
        }

        // 执行
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("执行", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = { startEncode() },
                    enabled = !running && inputFile != null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("开始转换") }
                if (running) {
                    OutlinedButton(
                        onClick = { GifConvertCenter.cancel() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("取消（放弃等待）") }
                }
                if (running) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "$stage · ${(progress * 100).toInt()}%",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        // 实际执行的命令（排查用）已并入底部「诊断与日志」折叠区

        // 结果
        result?.let { r ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("结果", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "文件 ${r.file.name}\n" +
                            "大小 ${formatBytes(r.bytes)}\n" +
                            "尺寸 ${r.width}x${r.height}\n" +
                            "帧数 ${r.frameCount}\n" +
                            "耗时 ${r.elapsedMs}ms",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    GifPreview(
                        file = r.file,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { fullScreenGif = r.file },
                    )
                    Text(
                        "点击预览可全屏查看（GIF 会继续播放）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            Button(
                                onClick = { quickSaveToDownloads(r.file) },
                                modifier = Modifier.weight(1f),
                            ) { Text("保存 GIF", maxLines = 1) }
                            OutlinedButton(
                                onClick = {
                                    pendingSave = r
                                    saveGifLauncher.launch(r.file.name)
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("另存为", maxLines = 1) }
                        } else {
                            Button(
                                onClick = {
                                    pendingSave = r
                                    saveGifLauncher.launch(r.file.name)
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("保存 GIF", maxLines = 1) }
                        }
                    }
                    OutlinedButton(
                        onClick = { onSendToCompress(r.file) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("压缩") }
                    FilledTonalButton(
                        onClick = { onGenerateTitle(r.file) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("生成爆款标题", maxLines = 1) }
                }
            }
        }

        // 错误与诊断
        errorText?.let { err ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("错误", style = MaterialTheme.typography.titleMedium)
                    Text(err, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        // 命令 / 诊断 / 日志统一收进折叠区，展开后每块限高，不再把整页撑长
        val logText = remember(logs) { logs.joinToString("\n") }
        val diagBlocks = buildList {
            if (ffmpegCommand.isNotEmpty()) {
                add(DiagnosticsBlock("ffmpeg 命令", "ffmpeg $ffmpegCommand"))
            }
            diagnostics?.let { add(DiagnosticsBlock("诊断信息", it.takeLast(4000))) }
            if (logText.isNotEmpty()) add(DiagnosticsBlock("日志", logText))
        }
        DiagnosticsSection(
            blocks = diagBlocks,
            summary = "命令 / 诊断 / 日志，共 ${diagBlocks.size} 项",
        )
    }
    fullScreenGif?.let { file ->
        FullScreenViewer(file = file, isGif = true) { fullScreenGif = null }
    }
    }
}

@Composable
private fun ChipRow(
    label: String,
    options: List<Int>,
    current: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        // FlowRow 自适应换行：选项超出可用宽度时自动折行，避免最后一个 Chip 被挤压变形
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                FilterChip(
                    selected = option == current,
                    onClick = { onSelect(option) },
                    enabled = enabled,
                    label = { Text(option.toString()) },
                    // 选中态统一成「视频压缩」页倍速/预设的样式（primary 实心 + onPrimary 文字），
                    // 默认的 secondaryContainer 与其它页面不一致
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primary,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                )
            }
        }
    }
}

/** SAF 导入的视频复制到私有缓存；「视频转 GIF」与「视频压缩」共用 */
internal fun copyVideoToCache(context: Context, uri: Uri): File? =
    copyUriToCache(context, uri, subDir = "video-input", fallbackExt = "mp4")

/** 画质预设（P2-12）：一键写入的参数组合；写入后仍可单独微调 */
private data class GifPreset(val fps: Int, val width: Int, val maxColors: Int, val dither: Boolean)
