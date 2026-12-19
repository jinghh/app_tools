package com.jhh.myapptools.gif

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.LogCallback
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.StatisticsCallback
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch

/**
 * FFmpegKit 同步执行封装：阻塞至会话结束，统一取消/进度/日志语义。
 * 视频转 GIF 引擎与 GIF 压缩模块共用，避免执行样板重复。
 *
 * 注意：FFmpegKit.cancel() 是进程级静态调用，本 App 同时只运行一个会话。
 */
internal object FfmpegRunner {

    sealed interface Outcome {
        data class Success(val elapsedMs: Long) : Outcome
        data class Cancelled(val elapsedMs: Long) : Outcome
        data class Error(val exitCode: Int, val logs: String, val elapsedMs: Long) : Outcome
    }

    /**
     * @param totalSec 进度分母（秒）。ffmpeg 日志的 time= 字段格式无歧义，优先于
     *                 Statistics.getTime()（其单位在文档中未明确）。
     */
    fun run(
        args: Array<String>,
        totalSec: Double,
        onProgress: (Float) -> Unit,
        onStage: (String) -> Unit = {},
    ): Outcome {
        val startedAt = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        val outcomeRef = java.util.concurrent.atomic.AtomicReference<Outcome?>(null)

        val logCallback = LogCallback { log ->
            parseProgress(log.message, totalSec)?.let { fraction ->
                onProgress(fraction.coerceIn(0f, 0.99f))
            }
        }

        // 统计回调仅展示帧率，不改写进度值
        val statisticsCallback = StatisticsCallback { stats ->
            onStage(String.format(Locale.US, "%.1f fps", stats.videoFps))
        }

        FFmpegKit.executeWithArgumentsAsync(
            args,
            { session ->
                val rc = session.returnCode
                val elapsed = System.currentTimeMillis() - startedAt
                outcomeRef.set(
                    when {
                        rc == null -> Outcome.Error(
                            -1,
                            session.failStackTrace ?: "未知错误",
                            elapsed,
                        )

                        ReturnCode.isCancel(rc) -> Outcome.Cancelled(elapsed)

                        ReturnCode.isSuccess(rc) -> Outcome.Success(elapsed)

                        else -> Outcome.Error(
                            rc.value,
                            buildString {
                                append(session.allLogsAsString)
                                session.failStackTrace?.let { append('\n').append(it) }
                            },
                            elapsed,
                        )
                    }
                )
                latch.countDown()
            },
            logCallback,
            statisticsCallback,
        )

        // 阻塞等待完成，使调用方可用统一的协程 IO 调度语义
        latch.await()

        // 回调一定会在取消/完成时触发；此分支仅为防御（不应到达）
        return outcomeRef.get() ?: Outcome.Cancelled(System.currentTimeMillis() - startedAt)
    }

    fun cancel() {
        FFmpegKit.cancel()
    }

    /**
     * 探测文件实际包含的音频/视频轨。合并后用它校验产物确实带声音——
     * FFmpegKit 返回成功只代表命令执行完，不代表 -map 到的音频流真的写进了输出。
     *
     * 用 `-i` 读 header（`-frames:v 0` 禁止解码）即可，解析 ffmpeg 打印的
     * `Stream #x:y: Audio:` / `Video:` 行，秒级、不读完整媒体。
     */
    fun probeStreams(file: File): StreamProbe {
        val logs = FFmpegKit.executeWithArguments(
            arrayOf("-hide_banner", "-i", file.path, "-frames:v", "0", "-f", "null", "-"),
        ).allLogsAsString.orEmpty()
        return StreamProbe(
            hasVideo = STREAM_VIDEO_REGEX.containsMatchIn(logs),
            hasAudio = STREAM_AUDIO_REGEX.containsMatchIn(logs),
            raw = logs,
        )
    }

    data class StreamProbe(val hasVideo: Boolean, val hasAudio: Boolean, val raw: String)

    private val STREAM_VIDEO_REGEX = Regex("""Stream #\d+:\d+[^\n]*?: Video:""")
    private val STREAM_AUDIO_REGEX = Regex("""Stream #\d+:\d+[^\n]*?: Audio:""")

    /**
     * 探测素材时长（毫秒），供 MediaMetadataRetriever 读不到时兜底。
     * 两级：① 读 header 的 `Duration:` 行，秒级、覆盖 mkv/webm/avi 等容器；
     * ② GIF 等无时长元数据的，完整解到 null 取最后 `time=`（GIF 通常很短）。
     * 读不到返回 0。
     */
    fun probeDurationMs(file: File): Long {
        val header = FFmpegKit.executeWithArguments(
            arrayOf("-hide_banner", "-i", file.path, "-frames:v", "0", "-f", "null", "-"),
        ).allLogsAsString.orEmpty()
        DURATION_REGEX.find(header)?.let { m ->
            val (h, min, s) = m.destructured
            return h.toLong() * 3600_000L + min.toLong() * 60_000L + (s.toDouble() * 1000.0).toLong()
        }

        // GIF 的 Duration 常为 N/A，完整解码一遍取最终时间戳；素材短，代价可接受
        val decoded = FFmpegKit.executeWithArguments(
            arrayOf("-hide_banner", "-i", file.path, "-f", "null", "-"),
        ).allLogsAsString.orEmpty()
        var lastMs = 0L
        PROGRESS_REGEX.findAll(decoded).forEach { m ->
            val (h, min, s) = m.destructured
            lastMs = h.toLong() * 3600_000L + min.toLong() * 60_000L + (s.toDouble() * 1000.0).toLong()
        }
        return lastMs
    }

    private val DURATION_REGEX = Regex("""Duration:\s*(\d+):(\d{2}):(\d{2}(?:\.\d+)?)""")
    private val PROGRESS_REGEX = Regex("""time=(\d+):(\d{2}):(\d{2}\.\d+)""")

    /** 解析 ffmpeg 进度行中的 time= 字段，返回 0..1 的进度；解析失败返回 null */
    private fun parseProgress(message: String, totalSec: Double): Float? {
        if (totalSec <= 0) return null
        val match = PROGRESS_REGEX.find(message) ?: return null
        val (h, m, s) = match.destructured
        val sec = h.toLong() * 3600 + m.toLong() * 60 + s.toDouble()
        if (sec <= 0) return null
        return (sec / totalSec).toFloat()
    }
}
