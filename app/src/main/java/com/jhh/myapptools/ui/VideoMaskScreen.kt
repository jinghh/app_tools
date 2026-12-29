package com.jhh.myapptools.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.jhh.myapptools.media.VideoMetadata
import com.jhh.myapptools.util.formatBytes
import com.jhh.myapptools.video.VideoMaskEvent
import com.jhh.myapptools.video.VideoMaskMode
import com.jhh.myapptools.video.VideoMaskProcessor
import com.jhh.myapptools.video.VideoMaskRegion
import com.jhh.myapptools.video.VideoMaskResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 视频打码 / 去水印页。
 *
 * 交互：导入视频（或从下载页直传）→ 进入全屏标注弹窗框选区域 → 为每个区域指定模式
 * （局部模糊 / 马赛克 / 色块 / 修复去水印 / 裁边）→ 处理 → 保存或转 GIF。
 *
 * 所有区域共用归一化坐标，坐标与 [VideoMetadata.Info.displayWidth] 对应的显示画面对齐；
 * 具体滤镜链见 [VideoMaskProcessor]。
 */
@Composable
fun VideoMaskScreen(
    modifier: Modifier = Modifier,
    /** 下载页直传的视频（已在私有目录，无需再经 SAF 导入） */
    preloadedVideo: File? = null,
    onPreloadConsumed: () -> Unit = {},
    /** 处理完成后直传给「视频转 GIF」页 */
    onSendToGif: (File) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val processor = remember { VideoMaskProcessor() }

    var inputFile by remember { mutableStateOf<File?>(null) }
    var inputInfo by remember { mutableStateOf<VideoMetadata.Info?>(null) }
    var regions by remember { mutableStateOf<List<VideoMaskRegion>>(emptyList()) }
    var defaultMode by remember { mutableStateOf(VideoMaskMode.MOSAIC) }
    var showEditor by remember { mutableStateOf(false) }

    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var result by remember { mutableStateOf<VideoMaskResult?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var logs by remember { mutableStateOf(listOf<String>()) }

    fun appendLog(line: String) {
        logs = (logs + line).takeLast(60)
    }

    fun loadVideo(file: File, info: VideoMetadata.Info?) {
        inputFile = file
        inputInfo = info
        // 换视频时旧区域的归一化坐标已失去意义，必须清空
        regions = emptyList()
        showEditor = false
        result = null
        errorText = null
        if (info == null) {
            errorText = "无法解析视频信息（时长/分辨率），请换一个视频重试"
        }
        appendLog(
            if (info != null) {
                "已载入：${file.name}（${formatBytes(file.length())}，" +
                    "${info.durationMs / 1000}s，${info.displayWidth}x${info.displayHeight}）"
            } else {
                "已载入：${file.name}，但无法解析元信息"
            }
        )
    }

    // ---------- 接收下载页直传 ----------
    LaunchedEffect(preloadedVideo) {
        val file = preloadedVideo ?: return@LaunchedEffect
        val info = withContext(Dispatchers.IO) { VideoMetadata.read(file) }
        loadVideo(file, info)
        onPreloadConsumed()
    }

    val pickVideoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val copied = withContext(Dispatchers.IO) { copyVideoToCache(context, uri) }
            if (copied == null) {
                errorText = "导入失败：无法读取所选文件"
                return@launch
            }
            val info = withContext(Dispatchers.IO) { VideoMetadata.read(copied) }
            loadVideo(copied, info)
        }
    }

    /** 统一保存：优先用「设置」中的保存目录，否则写入系统下载目录 */
    fun quickSaveToDownloads(file: File) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                saveOutputs(context, listOf(file), toPictures = false) { "video/mp4" }
            }
            Toast.makeText(context, result.toast, if (result.saved == result.total) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
            appendLog(result.log)
        }
    }

    fun startProcess() {
        val input = inputFile ?: return
        if (regions.isEmpty()) {
            errorText = "请先在视频预览上拖框，选择至少一个处理区域"
            return
        }
        running = true
        progress = 0f
        result = null
        errorText = null
        appendLog(
            "开始处理：${regions.size} 个区域 · " +
                regions.joinToString("；") { r ->
                    "${r.mode.label} [${(r.left * 100).toInt()}%,${(r.top * 100).toInt()}% - " +
                        "${(r.right * 100).toInt()}%,${(r.bottom * 100).toInt()}%]"
                }
        )

        val events = Channel<VideoMaskEvent>(Channel.UNLIMITED)
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    processor.process(
                        input = input,
                        regions = regions,
                        outDir = File(context.cacheDir, OUTPUT_DIR),
                        tempDir = File(context.cacheDir, TEMP_DIR),
                        onEvent = { events.trySend(it) },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    events.trySend(
                        VideoMaskEvent.Failure(
                            "处理引擎异常：${e.message ?: e.javaClass.simpleName}",
                            e.stackTraceToString(),
                        )
                    )
                } finally {
                    events.close()
                }
            }
        }
        scope.launch {
            try {
                for (event in events) {
                    when (event) {
                        is VideoMaskEvent.Progress -> progress = event.fraction.coerceIn(0f, 0.99f)

                        is VideoMaskEvent.Success -> {
                            result = event.result
                            progress = 1f
                            running = false
                            appendLog(
                                "完成：${formatBytes(event.result.outputBytes)}" +
                                    "（原 ${formatBytes(event.result.originalBytes)}），" +
                                    "编码器 ${event.result.encoder}，用时 ${event.result.elapsedMs}ms"
                            )
                        }

                        is VideoMaskEvent.Failure -> {
                            errorText = event.error
                            event.diagnostics?.let { appendLog(it.takeLast(1200)) }
                            running = false
                            appendLog("失败：${event.error}")
                        }

                        VideoMaskEvent.Cancelled -> {
                            running = false
                            appendLog("已取消")
                        }
                    }
                }
            } finally {
                // 通道异常关闭（未收到任何终态事件）时也不能让页面卡在「处理中」
                if (running) {
                    running = false
                    if (errorText == null) errorText = "处理意外中断，请重试"
                }
            }
        }
    }

    ScreenScaffold(
        modifier = modifier,
        title = "打码 / 去水印",
        titleExtra = {
            HelpIcon(
                title = "视频打码 / 去水印",
                text = "在预览画面上框选区域，每个区域可独立选择模式：\n" +
                    "· 局部模糊 / 马赛克 / 色块：遮挡人脸或敏感信息，效果确定；\n" +
                    "· 去水印·修复：用周边像素插值修复固定位置的小水印，复杂背景会发糊且处理较慢；\n" +
                    "· 裁掉边缘：直接裁去边缘水印，画质无损但改变构图。\n\n" +
                    "标注操作：空白处按住拖动新建框；点选框后可拖动移动、拖四角缩放、切换模式或删除。\n" +
                    "时段控制：模糊 / 马赛克 / 色块可把播放进度停在某处，点「起点=当前进度」「终点=当前进度」" +
                    "限定只在该时段出现；去水印·修复与裁边作用于全片。\n" +
                    "处理需重编码视频轨，音频统一转 AAC；原视频不会被覆盖。\n" +
                    "请仅处理自有或已获授权的内容。",
            )
        },
    ) {
        // 1. 选择视频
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
                inputInfo?.let { info ->
                    Text(
                        "原始大小 ${formatBytes(inputFile?.length() ?: 0L)}\n" +
                            "时长 ${info.durationMs / 1000}s · 尺寸 ${info.displayWidth}x${info.displayHeight}" +
                            (if (info.rotation != 0) "（已按旋转显示）" else ""),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        // 2. 标注区域（全屏弹窗）
        val file = inputFile
        val info = inputInfo
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("框选区域", style = MaterialTheme.typography.titleMedium)
                FilledTonalButton(
                    onClick = { showEditor = true },
                    enabled = !running && file != null && info != null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        if (regions.isEmpty()) "进入全屏标注" else "进入全屏标注（已选 ${regions.size} 个区域）"
                    )
                }
                if (regions.isEmpty()) {
                    Text(
                        "进入全屏标注后：空白处拖动新建框；点选框可移动、拖四角缩放、切换模式或删除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("已选区域（${regions.size}）", style = MaterialTheme.typography.titleSmall)
                        TextButton(
                            onClick = { regions = emptyList() },
                            enabled = !running,
                        ) { Text("清空") }
                    }
                    val durationForLabel = info?.durationMs ?: 0L
                    regions.forEachIndexed { index, region ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "区域 ${index + 1} · " +
                                            "${(region.widthFraction * 100).toInt()}% × " +
                                            "${(region.heightFraction * 100).toInt()}%\n" +
                                            "显示时段：${region.rangeLabel(durationForLabel)}",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    TextButton(
                                        onClick = { regions = regions.filterIndexed { i, _ -> i != index } },
                                        enabled = !running,
                                    ) { Text("删除") }
                                }
                                ModeSelector(
                                    selected = region.mode,
                                    enabled = !running,
                                    onSelect = { picked ->
                                        regions = regions.mapIndexed { i, r ->
                                            if (i == index) r.copy(mode = picked) else r
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 全屏标注弹窗：仅在用户主动打开时组合，退出即释放 ExoPlayer。
        // 「完成」才把草稿写回主页面，「取消」/返回键直接丢弃本次修改。
        if (showEditor && file != null && info != null) {
            MaskEditorDialog(
                file = file,
                info = info,
                regions = regions,
                defaultMode = defaultMode,
                onApply = { updated -> regions = updated },
                onDefaultModeChange = { defaultMode = it },
                onDismiss = { showEditor = false },
            )
        }

        // 4. 执行
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("执行", style = MaterialTheme.typography.titleMedium)
                Button(
                    onClick = { startProcess() },
                    enabled = !running && inputFile != null && regions.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("开始处理") }
                if (running) {
                    OutlinedButton(
                        onClick = { processor.cancel() },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("取消（放弃等待）") }
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "处理中 · ${(progress * 100).toInt()}%",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }

        // 5. 结果
        result?.let { r ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("处理结果", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "文件 ${r.file.name}\n" +
                            "大小 ${formatBytes(r.outputBytes)}（原 ${formatBytes(r.originalBytes)}）\n" +
                            "尺寸 ${r.width}x${r.height} · 时长 ${formatSeconds(r.durationMs / 1000.0)}\n" +
                            "区域 ${r.regionCount} 个 · 编码器 ${r.encoder} · 用时 ${r.elapsedMs}ms",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (r.usedRemovelogo) {
                        Text(
                            "使用了「去水印·修复」：若背景复杂出现模糊块，可改选「色块 / 马赛克 / 裁掉边缘」。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text("效果预览（可拖动进度条检查各时段）", style = MaterialTheme.typography.titleSmall)
                    MaskResultPreview(file = r.file)
                    OutlinedButton(
                        onClick = { showEditor = true },
                        enabled = !running,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("继续调整标注") }
                    Button(
                        onClick = { quickSaveToDownloads(r.file) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("存到下载", maxLines = 1) }
                    FilledTonalButton(
                        onClick = { onSendToGif(r.file) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("转 GIF") }
                }
            }
        }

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

        val logText = remember(logs) { logs.joinToString("\n") }
        DiagnosticsSection(
            blocks = buildList {
                if (logText.isNotEmpty()) add(DiagnosticsBlock("处理日志", logText))
            },
            summary = "处理日志 ${logs.size} 条",
        )
    }
}

/** 处理结果内嵌预览：带系统播放控制条，方便反复检查各时段效果 */
@Composable
private fun MaskResultPreview(file: File) {
    val context = LocalContext.current
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            playWhenReady = false
            prepare()
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    AndroidView(
        modifier = Modifier
            .fillMaxWidth()
            .height(260.dp),
        factory = { ctx ->
            PlayerView(ctx).apply {
                useController = true
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                this.player = player
            }
        },
        update = { it.player = player },
    )
}

/** 模式选择按钮组；FlowRow 自适应换行，避免长标签被挤成两行 */
@Composable
private fun ModeSelector(
    selected: VideoMaskMode,
    enabled: Boolean,
    onSelect: (VideoMaskMode) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        VideoMaskMode.entries.forEach { mode ->
            val contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
            if (mode == selected) {
                Button(
                    onClick = { onSelect(mode) },
                    enabled = enabled,
                    contentPadding = contentPadding,
                ) { Text(mode.label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium) }
            } else {
                OutlinedButton(
                    onClick = { onSelect(mode) },
                    enabled = enabled,
                    contentPadding = contentPadding,
                ) { Text(mode.label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium) }
            }
        }
    }
}

/**
 * 全屏标注弹窗。
 *
 * 编辑在本地草稿（draft）上进行，并维护快照撤销栈；点「完成」才通过 [onApply] 写回主页面，
 * 点「取消」或返回键直接丢弃，避免"取消却保留了修改"。
 * PlayerView 关闭默认控制栏（useController = false），播放/暂停与进度条放在画面下方。
 */
@Composable
private fun MaskEditorDialog(
    file: File,
    info: VideoMetadata.Info,
    regions: List<VideoMaskRegion>,
    defaultMode: VideoMaskMode,
    onApply: (List<VideoMaskRegion>) -> Unit,
    onDefaultModeChange: (VideoMaskMode) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            playWhenReady = false
            volume = 0f
            prepare()
        }
    }
    var playing by remember(file) { mutableStateOf(false) }
    var positionMs by remember(file) { mutableLongStateOf(0L) }
    var durationMs by remember(file) { mutableLongStateOf(info.durationMs) }
    var draft by remember(file) { mutableStateOf(regions) }
    val undoStack = remember(file) { mutableStateListOf<List<VideoMaskRegion>>() }
    var selectedIndex by remember(file) { mutableIntStateOf(-1) }
    var newMode by remember(file) { mutableStateOf(defaultMode) }

    fun pushUndo(before: List<VideoMaskRegion>) {
        undoStack.add(before)
        if (undoStack.size > UNDO_LIMIT) undoStack.removeAt(0)
    }

    fun undo() {
        val previous = undoStack.removeLastOrNull() ?: return
        draft = previous
        if (selectedIndex >= previous.size) selectedIndex = previous.lastIndex
    }

    fun updateSelected(transform: (VideoMaskRegion) -> VideoMaskRegion) {
        val idx = selectedIndex
        if (idx !in draft.indices) return
        val before = draft
        val updated = transform(before[idx])
        if (updated == before[idx]) return
        pushUndo(before)
        draft = before.mapIndexed { i, r -> if (i == idx) updated else r }
    }

    /** 暂停并取当前播放进度（毫秒），用于把当前进度设为区域起止时间 */
    fun captureCurrentPosition(): Long {
        if (playing) player.pause()
        val p = player.currentPosition.coerceAtLeast(0L).coerceAtMost(durationMs.coerceAtLeast(0L))
        positionMs = p
        return p
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && player.duration > 0L) {
                    durationMs = player.duration
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
            delay(200)
        }
    }
    // 退出弹窗时把「新框默认模式」同步回主页面（避免 onDispose 捕获旧值）
    val newModeState by rememberUpdatedState(newMode)
    val onDefaultModeChangeState by rememberUpdatedState(onDefaultModeChange)
    DisposableEffect(Unit) {
        onDispose { onDefaultModeChangeState(newModeState) }
    }

    val editingIndex = selectedIndex.takeIf { it in draft.indices }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 顶部操作栏：取消 / 标题 / 撤销 / 清空 / 完成
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Text(
                        "标注区域（${draft.size}）",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { undo() },
                        enabled = undoStack.isNotEmpty(),
                    ) { Text("撤销") }
                    TextButton(
                        onClick = {
                            if (draft.isNotEmpty()) {
                                pushUndo(draft)
                                draft = emptyList()
                                selectedIndex = -1
                            }
                        },
                        enabled = draft.isNotEmpty(),
                    ) { Text("清空") }
                    Button(
                        onClick = {
                            onApply(draft)
                            onDismiss()
                        },
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) { Text("完成") }
                }

                // 模式选择：选中区域时修改该区域模式，未选中时设置「新框默认模式」
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        VideoMaskMode.entries.forEach { mode ->
                            val selected = if (editingIndex != null) {
                                draft[editingIndex].mode == mode
                            } else {
                                newMode == mode
                            }
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    val idx = selectedIndex
                                    if (idx in draft.indices) {
                                        if (draft[idx].mode != mode) {
                                            pushUndo(draft)
                                            draft = draft.mapIndexed { i, r ->
                                                if (i == idx) r.copy(mode = mode) else r
                                            }
                                        }
                                    } else {
                                        newMode = mode
                                    }
                                },
                                label = { Text(mode.label, maxLines = 1) },
                            )
                        }
                    }
                    if (editingIndex != null) {
                        TextButton(
                            onClick = {
                                pushUndo(draft)
                                draft = draft.filterIndexed { i, _ -> i != editingIndex }
                                selectedIndex = -1
                            },
                        ) { Text("删除") }
                    }
                }

                val hintMode = editingIndex?.let { draft[it].mode } ?: newMode
                Text(
                    text = if (editingIndex != null) {
                        "已选中区域 ${editingIndex + 1}（${hintMode.label}）：拖动移动、拖四角缩放" +
                            if (hintMode.supportsTimeRange) "，在下方设置出现时段 · ${hintMode.hint}" else " · ${hintMode.hint}"
                    } else {
                        "空白处按住拖动新建框（${hintMode.label}）；点选已有框可移动、缩放、改模式或删除"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    maxLines = 2,
                )

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    val scale = minOf(
                        maxWidth / info.displayWidth.coerceAtLeast(1),
                        maxHeight / info.displayHeight.coerceAtLeast(1),
                    )
                    MaskSelectionCanvas(
                        modifier = Modifier
                            .width(scale * info.displayWidth)
                            .height(scale * info.displayHeight),
                        player = player,
                        regions = draft,
                        selectedIndex = selectedIndex,
                        newMode = newMode,
                        playheadMs = positionMs,
                        onSelectIndex = { selectedIndex = it },
                        onPause = { if (playing) player.pause() },
                        onPreviewChange = { index, updated ->
                            draft = draft.mapIndexed { i, r -> if (i == index) updated else r }
                        },
                        onEditCommitted = { before -> pushUndo(before) },
                        onRegionCreated = { region ->
                            pushUndo(draft)
                            draft = draft + region
                            // 新建后自动选中，方便立刻调整大小、位置或改模式
                            selectedIndex = draft.lastIndex
                        },
                    )
                }

                // 选中区域且模式支持时段时，显示「出现时段」控制
                editingIndex?.let { idx ->
                    val region = draft[idx]
                    if (region.mode.supportsTimeRange) {
                        val total = durationMs.coerceAtLeast(1L)
                        val start = region.startMs.coerceIn(0L, total)
                        val end = min(region.endMs, total).coerceAtLeast(start)
                        val full = region.isFullRange(total)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (full) {
                                        "显示时段：全片（${formatTimeMs(total)}）"
                                    } else {
                                        "显示时段：${formatTimeMs(start)} – ${formatTimeMs(end)}" +
                                            "（持续 ${formatSeconds((end - start) / 1000.0)}）"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                )
                                if (!full) {
                                    TextButton(
                                        onClick = {
                                            updateSelected {
                                                it.copy(startMs = 0L, endMs = Long.MAX_VALUE)
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) { Text("恢复全片", style = MaterialTheme.typography.labelMedium) }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        val p = captureCurrentPosition()
                                        updateSelected { r ->
                                            val effectiveEnd = min(r.endMs, total)
                                            if (p >= effectiveEnd) {
                                                // 起点晚于原终点：终点自动延到片尾
                                                r.copy(
                                                    startMs = p.coerceAtMost((total - 200L).coerceAtLeast(0L)),
                                                    endMs = Long.MAX_VALUE,
                                                )
                                            } else {
                                                r.copy(startMs = p)
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        "起点=当前进度",
                                        maxLines = 1,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        val p = captureCurrentPosition()
                                        updateSelected { r ->
                                            if (p <= r.startMs) {
                                                // 终点不晚于起点：起点自动提前到片头
                                                r.copy(
                                                    startMs = 0L,
                                                    endMs = p.coerceAtLeast(min(500L, total)),
                                                )
                                            } else {
                                                r.copy(endMs = p)
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        "终点=当前进度",
                                        maxLines = 1,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                }

                // 播放控制条
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(onClick = {
                        if (playing) player.pause() else player.play()
                    }) { Text(if (playing) "暂停" else "播放") }
                    Text(
                        "${formatTimeMs(positionMs)} / ${formatTimeMs(durationMs)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val maxMs = durationMs.coerceAtLeast(1L).toFloat()
                    Slider(
                        value = positionMs.toFloat().coerceIn(0f, maxMs),
                        onValueChange = {
                            positionMs = it.toLong()
                            player.seekTo(it.toLong())
                        },
                        valueRange = 0f..maxMs,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** 四角拖拽手柄 */
private enum class DragCorner { TOP_LEFT, TOP_RIGHT, BOTTOM_RIGHT, BOTTOM_LEFT }

/**
 * 预览画面 + 标注覆盖层。
 *
 * 所有手势统一在同一个 `awaitEachGesture` 中分发（之前 tap 与 drag 分成两个 pointerInput，
 * tap 检测器会消费按下事件，导致拖框手势根本收不到事件）：
 * - 命中选中区域四角手柄 → 缩放；
 * - 命中已有区域内部 → 选中并移动；
 * - 空白处按下拖动 → 新建区域；
 * - 点击已有区域 → 选中；点击空白 → 取消选中。
 * 拖拽/缩放过程中实时更新草稿，松手后才记录一次撤销快照。
 */
@Composable
private fun MaskSelectionCanvas(
    modifier: Modifier,
    player: ExoPlayer,
    regions: List<VideoMaskRegion>,
    selectedIndex: Int,
    newMode: VideoMaskMode,
    playheadMs: Long,
    onSelectIndex: (Int) -> Unit,
    onPause: () -> Unit,
    onPreviewChange: (Int, VideoMaskRegion) -> Unit,
    onEditCommitted: (List<VideoMaskRegion>) -> Unit,
    onRegionCreated: (VideoMaskRegion) -> Unit,
) {
    var creating by remember { mutableStateOf<VideoMaskRegion?>(null) }
    // pointerInput(Unit) 的协程不会因 key 重启，用 updatedState 避免捕获旧状态
    val regionsState by rememberUpdatedState(regions)
    val selectedState by rememberUpdatedState(selectedIndex)
    val playheadState by rememberUpdatedState(playheadMs)
    val newModeState by rememberUpdatedState(newMode)
    val onSelectState by rememberUpdatedState(onSelectIndex)
    val onPauseState by rememberUpdatedState(onPause)
    val onPreviewState by rememberUpdatedState(onPreviewChange)
    val onEditCommittedState by rememberUpdatedState(onEditCommitted)
    val onCreatedState by rememberUpdatedState(onRegionCreated)

    val textMeasurer = rememberTextMeasurer()

    Box(modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    this.player = player
                }
            },
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(Unit) {
                    val handleRadius = 22.dp.toPx()
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        if (w <= 0f || h <= 0f) return@awaitEachGesture

                        onPauseState()
                        val before = regionsState
                        val now = playheadState
                        val sel = selectedState.takeIf { it in before.indices && before[it].isActiveAt(now) }
                        val corner = sel?.let { cornerAt(before[it], down.position, w, h, handleRadius) }
                        val hitRegion = if (corner != null) {
                            sel
                        } else {
                            val nx = down.position.x / w
                            val ny = down.position.y / h
                            before.indexOfLast { it.isActiveAt(now) && it.containsPoint(nx, ny) }
                                .takeIf { it >= 0 }
                        }

                        if (hitRegion != null) {
                            // 选中并进入移动/缩放模式
                            onSelectState(hitRegion)
                            val original = before[hitRegion]
                            val start = down.position
                            down.consume()
                            var moved = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val pos = change.position
                                if ((pos - start).getDistance() > touchSlop) moved = true
                                if (moved) {
                                    val nx = (pos.x / w).coerceIn(0f, 1f)
                                    val ny = (pos.y / h).coerceIn(0f, 1f)
                                    val updated = if (corner != null) {
                                        original.resizedTo(corner, nx, ny)
                                    } else {
                                        original.movedBy((pos.x - start.x) / w, (pos.y - start.y) / h)
                                    }
                                    onPreviewState(hitRegion, updated)
                                }
                                change.consume()
                                if (!change.pressed) break
                            }
                            if (moved) onEditCommittedState(before)
                        } else {
                            // 空白处拖动新建区域
                            onSelectState(-1)
                            val startNx = (down.position.x / w).coerceIn(0f, 1f)
                            val startNy = (down.position.y / h).coerceIn(0f, 1f)
                            down.consume()
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                val nx = (change.position.x / w).coerceIn(0f, 1f)
                                val ny = (change.position.y / h).coerceIn(0f, 1f)
                                val left = min(startNx, nx)
                                val top = min(startNy, ny)
                                val right = max(startNx, nx)
                                val bottom = max(startNy, ny)
                                creating = if (right - left >= MIN_REGION_FRACTION && bottom - top >= MIN_REGION_FRACTION) {
                                    VideoMaskRegion(left, top, right, bottom, newModeState)
                                } else {
                                    null
                                }
                                change.consume()
                                if (!change.pressed) break
                            }
                            val created = creating
                            creating = null
                            if (created != null) {
                                onCreatedState(created)
                            }
                        }
                    }
                },
        ) {
            val labelTextStyle = TextStyle(
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
            val handleColor = Color.White
            Canvas(modifier = Modifier.matchParentSize()) {
                val normalStroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                val selectedStroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                val dashedStroke = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12.dp.toPx(), 8.dp.toPx())),
                )
                regions.forEachIndexed { index, region ->
                    // 不在当前播放时段的区域完全隐藏，既不绘制也不响应触摸，
                    // 标注界面所见即所得（播放到该时段才出现）
                    if (!region.isActiveAt(playheadMs)) return@forEachIndexed
                    val isSelected = index == selectedIndex
                    val color = region.mode.displayColor()
                    drawRegion(
                        region = region,
                        fill = color.copy(alpha = if (isSelected) 0.26f else 0.14f),
                        border = color,
                        stroke = when {
                            isSelected -> selectedStroke
                            region.mode == VideoMaskMode.CROP_EDGE -> dashedStroke
                            else -> normalStroke
                        },
                    )
                    if (region.mode == VideoMaskMode.CROP_EDGE) {
                        drawCropEdgeIndicator(region, color)
                    }
                    drawRegionLabel(
                        index = index,
                        region = region,
                        color = color,
                        textMeasurer = textMeasurer,
                        textStyle = labelTextStyle,
                    )
                    if (isSelected) {
                        drawCornerHandles(region, handleColor, color)
                    }
                }
                // 正在拖出的新框
                creating?.let { preview ->
                    val color = preview.mode.displayColor()
                    drawRegion(
                        preview,
                        fill = color.copy(alpha = 0.20f),
                        border = color,
                        stroke = normalStroke,
                    )
                }
            }
        }
    }
}

private fun VideoMaskRegion.containsPoint(nx: Float, ny: Float): Boolean =
    nx >= left && nx <= right && ny >= top && ny <= bottom

private fun VideoMaskRegion.movedBy(dx: Float, dy: Float): VideoMaskRegion {
    val w = (right - left).coerceAtLeast(MIN_REGION_FRACTION)
    val h = (bottom - top).coerceAtLeast(MIN_REGION_FRACTION)
    val nl = (left + dx).coerceIn(0f, (1f - w).coerceAtLeast(0f))
    val nt = (top + dy).coerceIn(0f, (1f - h).coerceAtLeast(0f))
    return copy(left = nl, top = nt, right = nl + w, bottom = nt + h)
}

private fun VideoMaskRegion.resizedTo(corner: DragCorner, nx: Float, ny: Float): VideoMaskRegion {
    var l = left
    var t = top
    var r = right
    var b = bottom
    when (corner) {
        DragCorner.TOP_LEFT -> { l = nx; t = ny }
        DragCorner.TOP_RIGHT -> { r = nx; t = ny }
        DragCorner.BOTTOM_RIGHT -> { r = nx; b = ny }
        DragCorner.BOTTOM_LEFT -> { l = nx; b = ny }
    }
    val rawLeft = min(l, r).coerceIn(0f, 1f)
    val rawRight = max(l, r).coerceIn(0f, 1f)
    val rawTop = min(t, b).coerceIn(0f, 1f)
    val rawBottom = max(t, b).coerceIn(0f, 1f)
    val w = (rawRight - rawLeft).coerceAtLeast(MIN_REGION_FRACTION).coerceAtMost(1f)
    val h = (rawBottom - rawTop).coerceAtLeast(MIN_REGION_FRACTION).coerceAtMost(1f)
    val newLeft = rawLeft.coerceAtMost(1f - w)
    val newTop = rawTop.coerceAtMost(1f - h)
    return copy(left = newLeft, top = newTop, right = newLeft + w, bottom = newTop + h)
}

private fun cornerAt(
    region: VideoMaskRegion,
    pos: Offset,
    w: Float,
    h: Float,
    radius: Float,
): DragCorner? = listOf(
    DragCorner.TOP_LEFT to Offset(region.left * w, region.top * h),
    DragCorner.TOP_RIGHT to Offset(region.right * w, region.top * h),
    DragCorner.BOTTOM_RIGHT to Offset(region.right * w, region.bottom * h),
    DragCorner.BOTTOM_LEFT to Offset(region.left * w, region.bottom * h),
)
    .map { (corner, point) -> corner to (point - pos).getDistance() }
    .filter { it.second <= radius }
    .minByOrNull { it.second }
    ?.first

private fun VideoMaskMode.displayColor(): Color = when (this) {
    VideoMaskMode.MOSAIC -> Color(0xFF4FC3F7)
    VideoMaskMode.BLUR -> Color(0xFF81C784)
    VideoMaskMode.SOLID -> Color(0xFFE57373)
    VideoMaskMode.REMOVE_LOGO -> Color(0xFFBA68C8)
    VideoMaskMode.CROP_EDGE -> Color(0xFFFFB74D)
}

private fun DrawScope.drawRegion(
    region: VideoMaskRegion,
    fill: Color,
    border: Color,
    stroke: Stroke,
) {
    val topLeft = Offset(region.left * size.width, region.top * size.height)
    val rectSize = Size(region.widthFraction * size.width, region.heightFraction * size.height)
    drawRect(color = fill, topLeft = topLeft, size = rectSize)
    drawRect(color = border, topLeft = topLeft, size = rectSize, style = stroke)
}

/** 裁边模式：在会被裁掉的那条边上画粗线提示 */
private fun DrawScope.drawCropEdgeIndicator(region: VideoMaskRegion, color: Color) {
    val left = min(region.left, region.right)
    val right = max(region.left, region.right)
    val top = min(region.top, region.bottom)
    val bottom = max(region.top, region.bottom)
    val cx = (left + right) / 2f
    val cy = (top + bottom) / 2f
    val edge = listOf(cx, 1f - cx, cy, 1f - cy).indexOf(minOf(cx, 1f - cx, cy, 1f - cy))
    val thickness = 5.dp.toPx()
    when (edge) {
        0 -> drawLine(
            color, Offset(0f, top * size.height), Offset(0f, bottom * size.height), thickness,
        )
        1 -> drawLine(
            color, Offset(size.width, top * size.height), Offset(size.width, bottom * size.height), thickness,
        )
        2 -> drawLine(
            color, Offset(left * size.width, 0f), Offset(right * size.width, 0f), thickness,
        )
        else -> drawLine(
            color, Offset(left * size.width, size.height), Offset(right * size.width, size.height), thickness,
        )
    }
}

/** 区域左上角编号 + 模式名标签；区域太窄放不下时退化为只显示编号 */
private fun DrawScope.drawRegionLabel(
    index: Int,
    region: VideoMaskRegion,
    color: Color,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    textStyle: TextStyle,
) {
    val padX = 4.dp.toPx()
    val padY = 2.dp.toPx()
    val rectLeft = region.left * size.width
    val rectTop = region.top * size.height
    val rectWidth = region.widthFraction * size.width
    val fullLabel = "${index + 1} ${region.mode.label}"
    var layout = textMeasurer.measure(fullLabel, textStyle)
    if (rectWidth < layout.size.width + padX * 2) {
        layout = textMeasurer.measure("${index + 1}", textStyle)
    }
    if (rectWidth < layout.size.width + padX * 2) return
    val bgLeft = rectLeft.coerceIn(0f, (size.width - layout.size.width - padX * 2).coerceAtLeast(0f))
    val bgTop = rectTop.coerceIn(0f, (size.height - layout.size.height - padY * 2).coerceAtLeast(0f))
    drawRoundRect(
        color = color.copy(alpha = 0.88f),
        topLeft = Offset(bgLeft, bgTop),
        size = Size(layout.size.width + padX * 2, layout.size.height + padY * 2),
        cornerRadius = CornerRadius(4.dp.toPx()),
    )
    drawText(
        textLayoutResult = layout,
        topLeft = Offset(bgLeft + padX, bgTop + padY),
    )
}

private fun DrawScope.drawCornerHandles(region: VideoMaskRegion, handleColor: Color, borderColor: Color) {
    val radius = 5.dp.toPx()
    val stroke = Stroke(width = 1.5.dp.toPx())
    val corners = listOf(
        Offset(region.left * size.width, region.top * size.height),
        Offset(region.right * size.width, region.top * size.height),
        Offset(region.right * size.width, region.bottom * size.height),
        Offset(region.left * size.width, region.bottom * size.height),
    )
    corners.forEach { c ->
        drawCircle(color = handleColor, radius = radius, center = c)
        drawCircle(color = borderColor, radius = radius, center = c, style = stroke)
    }
}

/** 区域在主页面卡片的显示时段文案 */
private fun VideoMaskRegion.rangeLabel(durationMs: Long): String = when {
    !mode.supportsTimeRange -> "作用于全片（该模式不支持时段）"
    isFullRange(durationMs) -> "全片"
    else -> {
        val end = min(endMs, durationMs)
        "${formatTimeMs(startMs)} – ${formatTimeMs(end)}" +
            "（持续 ${formatSeconds((end - startMs) / 1000.0)}）"
    }
}

private fun formatSeconds(seconds: Double): String =
    if (seconds <= 0.0) "--" else String.format(Locale.US, "%.1fs", seconds)

private fun formatTimeMs(ms: Long): String =
    String.format(Locale.US, "%d:%02d", ms / 60_000L, (ms / 1_000L) % 60L)

private const val OUTPUT_DIR = "video-mask-output"
private const val TEMP_DIR = "video-mask-temp"
private const val MIN_REGION_FRACTION = 0.02f
private const val UNDO_LIMIT = 30