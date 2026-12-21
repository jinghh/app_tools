package com.jhh.myapptools.gif

import android.content.Context
import com.jhh.myapptools.media.VideoMetadata
import com.jhh.myapptools.ui.uniqueFile
import com.jhh.myapptools.util.formatBytes
import com.jhh.myapptools.util.safeBaseName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * GIF 转换任务中心（进程级单例）——与 [com.jhh.myapptools.download.DownloadCenter] 同构。
 *
 * 为什么必须把任务状态从 UI 提升到这里：
 * 1. MainActivity 用 `when(tab)` 分发页面，切走任意页签都会把 GifToolScreen 移出组合树；
 *    `rememberCoroutineScope()` 随之取消 → 正在跑的 encode 协程被 CancellationException 中断，
 *    切回来状态全部归零（用户反馈的「转 GIF 任务终止」）。
 * 2. 退到后台进入 cached 状态会被 Cached Apps Freezer SIGSTOP / 系统回收，需要前台服务保活
 *    （见 [GifConvertService]）。
 *
 * 因此：任务状态放 StateFlow、协程跑在进程级作用域、引擎单例跨任务复用。
 * UI 只做观察与发指令，重建后从 StateFlow 还原，看到的是**实时进度**而非冻结快照。
 */
object GifConvertCenter {

    /** 进程级作用域：随进程存活，不绑定任何 Activity / Compose 生命周期 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(GifConvertUiState())
    val state: StateFlow<GifConvertUiState> = _state.asStateFlow()

    /** FFmpeg 引擎单例：接口约定 encode 入口会复位内部状态，可跨任务复用 */
    private val engine: GifEngine = FfmpegGifEngine()

    /**
     * 任务世代号：每次 acceptInput / startEncode 递增。事件消费协程只接受与当前代号
     * 一致的事件，避免"取消旧任务后立即接收新视频"时，旧任务的 Cancelled/Success
     * 迟到写入 StateFlow 污染新任务状态（异步竞态）。
     */
    @Volatile
    private var generation = 0

    private const val MAX_LOGS = 60

    /** 接收下载/压缩直传或 SAF 导入的视频，重置本次任务的运行态但保留用户参数 */
    fun acceptInput(file: File, info: VideoMetadata.Info?) = resetForNewInput(file, info)

    /**
     * 命令式接收新视频（点"去转 GIF"时由 MainActivity 直接调用）。
     *
     * 关键：界面显示的视频来自本单例的 StateFlow，而它跨页面切换一直保留上一次的视频。
     * 旧实现靠 GifToolScreen 的 LaunchedEffect(preloadedVideo) 间接调用 acceptInput，
     * effect 内有 IO 挂起点且依赖 key 检测；一旦未触发，界面就会残留上一个视频。
     * 改为点击时同步替换 inputFile（立刻清掉旧视频与旧结果），元信息在进程级协程里读取后补充，
     * 彻底摆脱对 UI effect 时序的依赖。
     */
    fun acceptInputAsync(file: File) {
        resetForNewInput(file, null)
        val myGeneration = generation
        scope.launch {
            val info = withContext(Dispatchers.IO) { VideoMetadata.read(file) }
            // 期间又换了视频：丢弃这次元信息，避免覆盖新视频
            if (myGeneration != generation || _state.value.inputFile != file) return@launch
            _state.update { s ->
                s.copy(
                    videoInfo = info,
                    endSec = if (info != null && info.durationMs <= 30_000L) {
                        info.durationMs / 1000f
                    } else {
                        30f
                    },
                    logs = listOf(
                        if (info != null) {
                            "已接收视频：${file.name}（${info.durationMs / 1000}s " +
                                "${info.width}x${info.height}）"
                        } else {
                            "已接收视频，但无法解析元信息：${file.name}"
                        }
                    ),
                )
            }
        }
    }

    /** 同步重置为新输入：清掉旧视频、旧结果与失败态，但保留用户参数 */
    private fun resetForNewInput(file: File, info: VideoMetadata.Info?) {
        // 若上一任务仍在跑（例如通知里又直传了新视频），先取消，避免旧任务的事件
        // 在下面 reset 之后继续写入 StateFlow，污染新任务状态。
        if (_state.value.phase == GifConvertPhase.RUNNING) {
            generation++
            engine.cancel()
        }
        _state.update { s ->
            s.copy(
                inputFile = file,
                videoInfo = info,
                startSec = 0f,
                endSec = if (info != null && info.durationMs <= 30_000L) {
                    info.durationMs / 1000f
                } else {
                    30f
                },
                phase = GifConvertPhase.IDLE,
                result = null,
                errorText = null,
                diagnostics = null,
                logs = listOf(
                    if (info != null) {
                        "已接收视频：${file.name}（${info.durationMs / 1000}s " +
                            "${info.width}x${info.height}）"
                    } else {
                        "已接收视频：${file.name}，读取元信息中…"
                    }
                ),
            )
        }
    }

    /** 更新截取区间与编码参数（由 UI 在用户调整时调用，参数记忆由 UI 侧 GifToolPrefs 负责） */
    fun updateParams(
        startSec: Float? = null,
        endSec: Float? = null,
        fps: Int? = null,
        width: Int? = null,
        maxColors: Int? = null,
        dither: Boolean? = null,
    ) {
        _state.update { s ->
            s.copy(
                startSec = startSec ?: s.startSec,
                endSec = endSec ?: s.endSec,
                fps = fps ?: s.fps,
                width = width ?: s.width,
                maxColors = maxColors ?: s.maxColors,
                dither = dither ?: s.dither,
            )
        }
    }

    /** 用偏好设置里的「上次使用值」初始化参数（首次进入 GIF 页时调用一次） */
    fun initParamsFromPrefs(fps: Int, width: Int, maxColors: Int, dither: Boolean) {
        _state.update { s ->
            if (s.paramsInitialized) s else s.copy(
                fps = fps,
                width = width,
                maxColors = maxColors,
                dither = dither,
                paramsInitialized = true,
            )
        }
    }

    fun appendLog(line: String) {
        _state.update { s -> s.copy(logs = (s.logs + line).takeLast(MAX_LOGS)) }
    }

    /** 导入等 UI 侧动作失败时上报错误提示 */
    fun setError(message: String) {
        _state.update { it.copy(errorText = message) }
    }

    /**
     * 启动编码。必须传 applicationContext：单例持有引用不能泄漏 Activity。
     * 先拉起前台服务（Android 12+ 要求从前台启动），再在进程级作用域跑任务。
     */
    fun startEncode(context: Context) {
        val s = _state.value
        val input = s.inputFile ?: return
        if (s.videoInfo == null) return
        if (s.phase == GifConvertPhase.RUNNING) return

        val startMs = (s.startSec * 1000).toLong()
        val durationMs = ((s.endSec - s.startSec) * 1000).toLong()
        if (durationMs <= 0L) {
            _state.update { it.copy(errorText = "片段时长必须大于 0 秒") }
            return
        }

        val appContext = context.applicationContext
        val outDir = File(appContext.cacheDir, "gif-output").apply { mkdirs() }
        // 产物沿用视频文件名（去掉原扩展名），供后续「爆款标题」页读取原视频标题作为上下文
        val outFile = uniqueFile(outDir, "${safeBaseName(input.name)}.gif")
        val params = GifEncodeParams(
            startMs = startMs,
            durationMs = durationMs,
            fps = s.fps,
            width = s.width,
            maxColors = s.maxColors,
            dither = s.dither,
        )

        _state.update {
            it.copy(
                phase = GifConvertPhase.RUNNING,
                fraction = 0f,
                stage = "准备中",
                result = null,
                errorText = null,
                diagnostics = null,
                ffmpegCommand = FfmpegGifEngine.buildArgs(
                    input, outFile, params, startMs / 1000.0, durationMs / 1000.0
                ).joinToString(" "),
            )
        }
        appendLog("开始编码：ffmpeg fps=${params.fps} 宽=${params.width}px 片段=${durationMs}ms")

        // 前台服务保活：必须在 App 前台时调用（此处由按钮点击触发）
        runCatching { GifConvertService.start(appContext) }

        // 引擎回调可能在任意线程；用 Channel 汇回进程级协程处理
        val events = Channel<GifEncodeEvent>(Channel.UNLIMITED)
        val myGeneration = generation
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    engine.encode(input, outFile, params) { events.trySend(it) }
                } catch (e: CancellationException) {
                    // 主动取消：用户点了取消；不把它当失败
                    throw e
                } catch (e: Exception) {
                    // 原生库缺失等异常不得崩溃，转成失败事件
                    events.trySend(
                        GifEncodeEvent.Failure(
                            "引擎异常：${e.message ?: e.javaClass.simpleName}",
                            e.stackTraceToString(),
                        )
                    )
                } finally {
                    events.close()
                }
            }
        }
        scope.launch {
            for (event in events) {
                // 世代号已变（期间接收了新视频/重启了任务）：丢弃过期事件，防止污染新状态
                if (myGeneration != generation) continue
                when (event) {
                    is GifEncodeEvent.Progress -> _state.update {
                        it.copy(fraction = event.fraction, stage = event.stage)
                    }

                    is GifEncodeEvent.Success -> {
                        _state.update {
                            it.copy(
                                phase = GifConvertPhase.SUCCESS,
                                fraction = 1f,
                                stage = "完成",
                                result = event.result,
                            )
                        }
                        appendLog(
                            "完成：${formatBytes(event.result.bytes)}，" +
                                "${event.result.frameCount} 帧，" +
                                "${event.result.width}x${event.result.height}，" +
                                "耗时 ${event.result.elapsedMs}ms"
                        )
                    }

                    is GifEncodeEvent.Failure -> {
                        _state.update {
                            it.copy(
                                phase = GifConvertPhase.FAILED,
                                stage = "失败",
                                errorText = event.error,
                                diagnostics = event.diagnostics,
                            )
                        }
                        appendLog("失败：${event.error}")
                    }

                    GifEncodeEvent.Cancelled -> {
                        _state.update {
                            it.copy(phase = GifConvertPhase.CANCELLED, stage = "已取消")
                        }
                        appendLog("已取消")
                    }
                }
            }
        }
    }

    /** 协作式取消（FFmpegKit cancel 是进程级静态调用） */
    fun cancel() {
        engine.cancel()
    }
}

enum class GifConvertPhase { IDLE, RUNNING, SUCCESS, FAILED, CANCELLED }

data class GifConvertUiState(
    val inputFile: File? = null,
    val videoInfo: VideoMetadata.Info? = null,
    val startSec: Float = 0f,
    val endSec: Float = 0f,
    val fps: Int = 12,
    val width: Int = 480,
    val maxColors: Int = 256,
    val dither: Boolean = true,
    val paramsInitialized: Boolean = false,
    val phase: GifConvertPhase = GifConvertPhase.IDLE,
    val fraction: Float = 0f,
    val stage: String = "",
    val result: GifEncodeResult? = null,
    val errorText: String? = null,
    val diagnostics: String? = null,
    val logs: List<String> = emptyList(),
    val ffmpegCommand: String = "",
) {
    val running: Boolean get() = phase == GifConvertPhase.RUNNING
}
