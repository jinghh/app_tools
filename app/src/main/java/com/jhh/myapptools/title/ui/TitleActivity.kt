package com.jhh.myapptools.title.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.jhh.myapptools.ai.AiChatClient
import com.jhh.myapptools.ai.AiConfigStore
import com.jhh.myapptools.ai.ui.AiSettingsActivity
import com.jhh.myapptools.title.ExtractedFrames
import com.jhh.myapptools.title.FrameExtractor
import com.jhh.myapptools.title.GenerateOutcome
import com.jhh.myapptools.title.PromptDefaults
import com.jhh.myapptools.title.PromptStore
import com.jhh.myapptools.title.TitleBatch
import com.jhh.myapptools.title.TitleGenerator
import com.jhh.myapptools.title.TitleParams
import com.jhh.myapptools.ui.FullScreenViewer
import com.jhh.myapptools.ui.ScreenScaffold
import com.jhh.myapptools.ui.copyUriToCache
import com.jhh.myapptools.ui.queryDisplayName
import com.jhh.myapptools.ui.theme.AppTheme
import com.jhh.myapptools.util.preTitleFromFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 爆款标题页：
 * - 由下载/GIF 结果卡片带素材进入；
 * - 也可直接打开（无 extra），在页内用 SAF 选择视频或 GIF。
 * 作为独立 Activity 使用时显示「返回」；嵌在「更多」导航的页签里时不显示。
 */
class TitleActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_SOURCE_PATH)
        val source = path?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
        if (path != null && source == null) {
            Toast.makeText(this, "素材不存在或已被清理，请重新选择", Toast.LENGTH_SHORT).show()
        }
        enableEdgeToEdge()
        setContent {
            AppTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding(),
                ) {
                    TitleScreen(
                        initialSource = source,
                        onBack = { finish() },
                        onOpenSettings = {
                            startActivity(Intent(this@TitleActivity, AiSettingsActivity::class.java))
                        },
                    )
                }
            }
        }
    }

    companion object {
        const val EXTRA_SOURCE_PATH = "extra_source_path"

        fun start(context: Context, source: File) {
            context.startActivity(
                Intent(context, TitleActivity::class.java).putExtra(EXTRA_SOURCE_PATH, source.path),
            )
        }

        /** 直接打开标题页，进入后由用户自己选择资源 */
        fun start(context: Context) {
            context.startActivity(Intent(context, TitleActivity::class.java))
        }
    }
}

private class TitleDependencies(context: Context) {
    val extractor = FrameExtractor(context)
    val client = AiChatClient()
    val promptStore = PromptStore(context)
    // 每次生成时读一次模板：保存后无需重建 generator，下一次生成立即生效
    val generator = TitleGenerator(client, templateProvider = { promptStore.load() })
    val configStore = AiConfigStore(context)
}

@Composable
internal fun TitleScreen(
    modifier: Modifier = Modifier,
    initialSource: File? = null,
    /** 独立 Activity 使用时传返回回调；嵌在页签里时留空 */
    onBack: (() -> Unit)? = null,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deps = remember { TitleDependencies(context) }

    // 路径存进 savedState：切换页签/旋转后仍能恢复用户选过的素材
    var sourcePath by rememberSaveable { mutableStateOf(initialSource?.path) }
    var source by remember { mutableStateOf(sourcePath?.let(::File)?.takeIf { it.isFile }) }
    var frames by remember { mutableStateOf<List<File>>(emptyList()) }
    var frameCount by remember { mutableIntStateOf(8) }
    // 抽帧模式：均匀铺满全片 / 拖动预览后手动打点
    var customMode by remember { mutableStateOf(false) }
    // 打点取到的时间点（毫秒），按打点顺序；抽帧时按时间升序交给 extractor
    var markedMs by remember { mutableStateOf<List<Long>>(emptyList()) }
    // 进度条当前位置（毫秒）与该位置的即时预览帧
    var scrubMs by remember { mutableLongStateOf(0L) }
    var preview by remember { mutableStateOf<ImageBitmap?>(null) }
    var sourceDurationMs by remember { mutableLongStateOf(0L) }
    // 是否把关键帧发送给模型；关闭后仅凭文件名+描述生成
    var sendFrames by remember { mutableStateOf(true) }
    // 预标题：默认取资源文件名并剥掉开头用户名，用户可改写；清空则按画面生成
    var preTitle by rememberSaveable {
        mutableStateOf(initialSource?.name?.let(::preTitleFromFileName) ?: "")
    }
    var minChars by rememberSaveable { mutableIntStateOf(30) }
    var maxChars by rememberSaveable { mutableIntStateOf(100) }
    var promptExpanded by remember { mutableStateOf(false) }
    var promptDraft by remember { mutableStateOf(deps.promptStore.load()) }
    var promptCustomized by remember { mutableStateOf(deps.promptStore.isCustomized()) }
    var fullScreenFrame by remember { mutableStateOf<File?>(null) }
    var batch by remember { mutableStateOf<TitleBatch?>(null) }
    var status by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(0f) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var extracting by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }
    var hasKey by remember { mutableStateOf(false) }
    var extractJob by remember { mutableStateOf<Job?>(null) }
    var genJob by remember { mutableStateOf<Job?>(null) }

    val pickLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val displayName = queryDisplayName(context, uri)
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
            val isGif = mime?.contains("gif", ignoreCase = true) == true ||
                displayName?.endsWith(".gif", ignoreCase = true) == true
            val copied = withContext(Dispatchers.IO) {
                copyUriToCache(context, uri, "title-input", if (isGif) "gif" else "mp4")
            }
            if (copied == null) {
                errorText = "无法读取所选资源，请换一个文件"
                return@launch
            }
            sourcePath = copied.path
            source = copied
            preTitle = preTitleFromFileName(copied.name)
            batch = null
            frames = emptyList()
            errorText = null
            status = "已选择：${copied.name}"
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasKey = deps.configStore.hasKey()
    }

    DisposableEffect(Unit) {
        onDispose {
            extractJob?.cancel()
            genJob?.cancel()
            deps.extractor.cancel()
            deps.client.cancel()
        }
    }

    fun runExtract() {
        val current = source ?: return
        extractJob?.cancel()
        deps.extractor.cancel()
        errorText = null
        status = "正在抽取关键帧…"
        progress = 0f
        extracting = true
        frames = emptyList()

        // 自定义模式：按打点时间升序抽帧；尚未打点时只提示，不报错（选片后自动抽帧会走到这里）
        val markedTimes = if (customMode) markedMs.sorted().map { it / 1000.0 } else null
        if (customMode && markedTimes.isNullOrEmpty()) {
            extracting = false
            status = "拖动进度条预览画面，点击「打点取帧」选定关键帧后再抽帧"
            return
        }
        val requested = frameCount
        extractJob = scope.launch {
            // IO 回调 -> Channel -> 主线程写 Compose state，避免跨线程写状态
            val events = Channel<Float>(Channel.CONFLATED)
            val work = async(Dispatchers.IO) {
                try {
                    runCatching {
                        if (markedTimes != null) {
                            deps.extractor.extractAt(current, markedTimes) { events.trySend(it) }
                        } else {
                            deps.extractor.extract(current, requested) { events.trySend(it) }
                        }
                    }
                } finally {
                    events.close()
                }
            }
            for (p in events) progress = p
            val outcome = work.await()
            extracting = false
            progress = 1f
            outcome.fold(
                onSuccess = { extracted: ExtractedFrames ->
                    frames = extracted.files
                    status = if (markedTimes != null) {
                        "已按 ${markedTimes.size} 个打点抽取 ${extracted.files.size} 张关键帧，可预览"
                    } else {
                        "已生成 ${extracted.files.size} 张关键帧，可预览"
                    }
                },
                onFailure = { e ->
                    if (e !is CancellationException) {
                        errorText = e.message ?: "抽帧失败"
                        status = ""
                    }
                },
            )
        }
    }

    fun runGenerate(nextRound: Int) {
        val current = source ?: return
        // 关闭发送时不要求抽帧，仅凭文件名+描述生成
        val snapshot = if (sendFrames) frames.toList() else emptyList()
        if (sendFrames && snapshot.isEmpty()) {
            errorText = "请先抽取关键帧，或关闭「发送关键帧」"
            return
        }
        if (!deps.configStore.hasKey()) {
            errorText = "请先在「模型设置」中配置 DeepSeek API Key"
            return
        }
        if (minChars < 1 || maxChars > TITLE_MAX || minChars > maxChars) {
            errorText = "字数范围必须为 1~$TITLE_MAX，且最小值不大于最大值"
            return
        }
        genJob?.cancel()
        deps.client.cancel()
        errorText = null
        status = "正在生成标题…"
        generating = true
        val config = deps.configStore.load()
        val params = TitleParams(
            minChars = minChars,
            maxChars = maxChars,
            preTitle = preTitle.trim(),
        )
        val sourceName = current.name
        genJob = scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                deps.generator.generate(config, snapshot, sourceName, params, nextRound)
            }
            generating = false
            when (outcome) {
                is GenerateOutcome.Success -> {
                    batch = outcome.batch
                    status = "第 ${outcome.batch.round + 1} 批 · ${outcome.batch.items.size} 条标题"
                }
                is GenerateOutcome.Failure -> {
                    errorText = outcome.message
                    status = ""
                }
                GenerateOutcome.Cancelled -> status = ""
            }
        }
    }

    fun cancelRunning() {
        extractJob?.cancel()
        genJob?.cancel()
        deps.extractor.cancel()
        deps.client.cancel()
        extracting = false
        generating = false
        status = "已取消"
    }

    fun copyText(text: String, label: String = "标题") {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(source) {
        val current = source
        if (current != null) {
            sourceDurationMs = withContext(Dispatchers.IO) { deps.extractor.readDurationMs(current) }
            scrubMs = 0L
            preview = null
            // 仅在开启「发送关键帧」时自动抽帧；关闭时只取时长供预览，不白白抽帧
            if (sendFrames) runExtract()
        }
    }

    // 拖动进度条：节流后加载当前帧预览；scrubMs 变化会取消上一次请求，避免竞态与 GIF 走 FFmpeg 时频繁起会话
    LaunchedEffect(customMode, scrubMs, source) {
        val current = source
        if (!customMode || current == null) return@LaunchedEffect
        delay(80L)
        preview = withContext(Dispatchers.IO) {
            deps.extractor.previewFrame(current, scrubMs)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
    ScreenScaffold(
        title = "爆款标题",
        onBack = onBack,
        titleExtra = {
            TextButton(onClick = onOpenSettings) { Text("模型设置") }
        },
    ) {
        if (source == null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("选择视频或 GIF", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "App 会从素材中抽取关键帧供 AI 分析。原始文件不会上传，只会发送压缩后的关键帧。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = { pickLauncher.launch(arrayOf("video/*", "image/gif")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("从本机选择资源") }
                }
            }
            errorText?.let { Text("错误：$it", color = MaterialTheme.colorScheme.error) }
        } else {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("素材：${source?.name ?: ""}", style = MaterialTheme.typography.bodyMedium)

                    // 「发送关键帧给 AI」上移到截取关键帧区域之上：
                    // 开启才显示抽帧区域，关闭则隐藏（仅凭预标题生成，不上传画面）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("发送关键帧给 AI", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "关闭后只用预标题生成，不上传任何画面",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = sendFrames,
                            onCheckedChange = { checked ->
                                sendFrames = checked
                                if (!checked) {
                                    // 隐藏抽帧区域时取消进行中的抽帧，避免隐藏的 extracting 卡住生成按钮
                                    extractJob?.cancel()
                                    deps.extractor.cancel()
                                    extracting = false
                                    status = ""
                                } else if (frames.isEmpty() && !extracting && source != null) {
                                    // 重新开启且还没有关键帧时，自动补抽一次
                                    runExtract()
                                }
                            },
                            enabled = !extracting && !generating,
                        )
                    }

                    if (sendFrames) {
                        Text("抽帧方式", style = MaterialTheme.typography.titleSmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = !customMode,
                                onClick = {
                                    if (customMode) {
                                        customMode = false
                                        frames = emptyList()
                                        status = ""
                                    }
                                },
                                label = { Text("全片均匀") },
                                enabled = !extracting && !generating,
                            )
                            FilterChip(
                                selected = customMode,
                                onClick = {
                                    if (!customMode) {
                                        customMode = true
                                        frames = emptyList()
                                        status = ""
                                    }
                                },
                                label = { Text("指定时间点") },
                                enabled = !extracting && !generating,
                            )
                        }
                        if (customMode) {
                            val durationSec = sourceDurationMs / 1000.0
                            if (sourceDurationMs > 0L) {
                                // 当前帧预览 + 时间轴
                                Text(
                                    "拖动定位到画面，点击「打点取帧」把它加入列表",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(160.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val frame = preview
                                    if (frame != null) {
                                        Image(
                                            bitmap = frame,
                                            contentDescription = "当前时间画面预览",
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Fit,
                                        )
                                    } else {
                                        Text("当前位置无画面", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                                Slider(
                                    value = scrubMs.toFloat().coerceIn(0f, sourceDurationMs.toFloat()),
                                    onValueChange = { scrubMs = it.toLong() },
                                    valueRange = 0f..sourceDurationMs.toFloat(),
                                    enabled = !extracting && !generating,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "当前 ${formatClipTime(scrubMs)} / ${formatClipTime(sourceDurationMs)}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    Text(
                                        "已打点 ${markedMs.size}/${FrameExtractor.MAX_FRAMES}",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(
                                        onClick = {
                                            if (markedMs.size >= FrameExtractor.MAX_FRAMES) {
                                                errorText = "最多打点 ${FrameExtractor.MAX_FRAMES} 帧"
                                                return@FilledTonalButton
                                            }
                                            markedMs = markedMs + scrubMs
                                            status = "已打点 ${formatClipTime(scrubMs)}"
                                        },
                                        enabled = !extracting && !generating && preview != null,
                                        modifier = Modifier.weight(1f),
                                    ) { Text("打点取帧", maxLines = 1) }
                                    OutlinedButton(
                                        onClick = { markedMs = emptyList() },
                                        enabled = markedMs.isNotEmpty() && !extracting && !generating,
                                        modifier = Modifier.weight(1f),
                                    ) { Text("清空打点", maxLines = 1) }
                                }
                                if (markedMs.isNotEmpty()) {
                                    Text(
                                        "打点列表（按时间顺序取帧，点 × 移除）",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        markedMs.forEachIndexed { index, ms ->
                                            MarkedPointChip(
                                                index = index + 1,
                                                timeMs = ms,
                                                onRemove = { markedMs = markedMs.filterIndexed { i, _ -> i != index } },
                                            )
                                        }
                                    }
                                    Text(
                                        "选完后点下方「重新抽帧」生成关键帧",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                Text("无法读取素材时长，请更换视频后重试", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            Text("关键帧数量", style = MaterialTheme.typography.titleSmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(4, 6, 8, 12).forEach { n ->
                                    FilterChip(
                                        selected = frameCount == n,
                                        onClick = { frameCount = n },
                                        label = { Text("${n} 张") },
                                        enabled = !extracting && !generating,
                                    )
                                }
                            }
                        }
                        if (extracting) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (frames.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                frames.forEach { f ->
                                    FrameThumbnail(f) { fullScreenFrame = f }
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { pickLauncher.launch(arrayOf("video/*", "image/gif")) },
                            enabled = !extracting && !generating,
                            modifier = Modifier.weight(1f),
                        ) { Text("更换资源", maxLines = 1) }
                        if (sendFrames) {
                            FilledTonalButton(
                                onClick = { runExtract() },
                                enabled = !extracting && !generating,
                                modifier = Modifier.weight(1f),
                            ) { Text("重新抽帧", maxLines = 1) }
                        }
                    }
                    Text(status, style = MaterialTheme.typography.bodySmall)
                }
            }

            OutlinedTextField(
                value = preTitle,
                onValueChange = { preTitle = it },
                label = { Text("预标题（可选，默认取文件名并去用户名）") },
                placeholder = { Text("填你想好的标题雏形，AI 会据此优化；留空则直接按画面生成") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 5,
                trailingIcon = {
                    Text(
                        "${preTitle.length} 字",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = { preTitle = "" },
                    enabled = preTitle.isNotBlank(),
                ) { Text("一键清空") }
                TextButton(
                    onClick = { copyText(preTitle, "预标题") },
                    enabled = preTitle.isNotBlank(),
                ) { Text("复制预标题") }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("标题字数（去标点后）", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = minChars.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { minChars = it } },
                            label = { Text("最少") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                        OutlinedTextField(
                            value = maxChars.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { maxChars = it } },
                            label = { Text("最多（默认 100）") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { runGenerate(0) },
                            enabled = !generating && !extracting && (!sendFrames || frames.isNotEmpty()),
                            modifier = Modifier.weight(1f),
                        ) { Text("生成爆款标题", maxLines = 1) }
                        OutlinedButton(
                            onClick = { batch?.let { runGenerate(it.round + 1) } },
                            enabled = !generating && !extracting && batch != null,
                            modifier = Modifier.weight(1f),
                        ) { Text("换一批", maxLines = 1) }
                    }
                    Text(
                        if (sendFrames) {
                            "点击生成会把 ${frames.size} 张关键帧、预标题与文件名发送到你配置的服务商；" +
                                "原始视频/GIF 不上传。"
                        } else {
                            "点击生成只会把预标题与文件名发送到你配置的服务商；不上传任何画面。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (generating || extracting) {
                        OutlinedButton(onClick = { cancelRunning() }, modifier = Modifier.fillMaxWidth()) {
                            Text("取消")
                        }
                    }
                    if (!hasKey) {
                        TextButton(onClick = onOpenSettings) { Text("尚未配置 API Key，点此配置") }
                    }
                }
            }

            // 提示词设置：默认收起（非高频），点击展开页内编辑，避免弹窗里编辑长文本体验差
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = {
                            if (!promptExpanded) promptDraft = deps.promptStore.load()
                            promptExpanded = !promptExpanded
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "提示词设置（${if (promptCustomized) "已自定义" else "默认"}）" +
                                if (promptExpanded) "  ▲" else "  ▼",
                        )
                    }
                    if (promptExpanded) {
                        Text(
                            "可修改文案与示例；{{...}} 为动态变量，生成时会自动替换，请勿删除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = promptDraft,
                            onValueChange = { promptDraft = it },
                            label = { Text("提示词模板") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 8,
                            maxLines = 20,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = {
                                    promptDraft = PromptDefaults.TEMPLATE
                                    deps.promptStore.reset()
                                    promptCustomized = false
                                    Toast.makeText(context, "已恢复默认提示词", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("恢复默认", maxLines = 1) }
                            Button(
                                onClick = {
                                    if (promptDraft.isBlank()) {
                                        errorText = "提示词不能为空"
                                        return@Button
                                    }
                                    deps.promptStore.save(promptDraft)
                                    promptCustomized = true
                                    promptExpanded = false
                                    Toast.makeText(context, "提示词已保存", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f),
                            ) { Text("保存", maxLines = 1) }
                        }
                    }
                }
            }

            errorText?.let { Text("错误：$it", color = MaterialTheme.colorScheme.error) }

            batch?.let { current ->
                Text("生成结果 · 点击复制", style = MaterialTheme.typography.titleMedium)
                current.items.forEach { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.text, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${item.charCount} 字" + if (item.valid) "" else " · 字数超出设定范围",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (item.valid) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                )
                            }
                            TextButton(onClick = { copyText(item.text) }) { Text("复制") }
                        }
                    }
                }
            }
        }
    }
    fullScreenFrame?.let { file ->
        FullScreenViewer(file = file, isGif = false) { fullScreenFrame = null }
    }
    }
}

@Composable
private fun FrameThumbnail(file: File, onClick: () -> Unit) {
    // inSampleSize=2：640px 缩到 320px 用于 80dp 预览，避免 8 张大图常驻内存
    val bitmap = remember(file.path) {
        runCatching {
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 2 })
                ?.asImageBitmap()
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = "关键帧",
            modifier = Modifier
                .size(80.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onClick),
        )
    }
}

/** 已打点的可删除标签：序号 + 时间点 */
@Composable
private fun MarkedPointChip(index: Int, timeMs: Long, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$index · ${formatClipTime(timeMs)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        IconButton(onClick = onRemove, modifier = Modifier.size(24.dp)) {
            Icon(
                Icons.Filled.Close,
                contentDescription = "移除打点",
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/** 时间轴显示：mm:ss */
private fun formatClipTime(ms: Long): String {
    val totalSec = ms / 1000L
    return String.format(java.util.Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L)
}

private const val TITLE_MAX = 200
