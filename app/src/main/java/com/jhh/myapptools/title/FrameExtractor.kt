package com.jhh.myapptools.title

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.jhh.myapptools.gif.FfmpegRunner
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.Locale

/** 一批可用于 AI 分析的关键帧。目录为 cacheDir 下的批次目录，页面退出/清理工具会回收 */
internal data class ExtractedFrames(
    val files: List<File>,
    val dir: File,
    val sourceName: String,
)

/**
 * 把视频或 GIF 均匀抽成 N 张 JPEG 关键帧。
 *
 * 为什么不把原视频/GIF 直接上传：
 * - 主流 OpenAI 兼容视觉接口接收的是图片，不是视频文件；
 * - GIF 是 256 色二次压缩产物，再上传等于降质两次；
 * - 8 张 640px JPEG 远小于原片，上传快、成本低、失败率也低。
 *
 * 正式抽帧始终走 FFmpeg（与转 GIF 共用 FfmpegRunner），保证时间点精确；
 * MediaMetadataRetriever 只用于读时长与拖动时的即时预览（[previewFrame]），不用于最终产物。
 */
internal class FrameExtractor(private val context: Context) {

    fun extract(source: File, count: Int, onProgress: (Float) -> Unit): ExtractedFrames {
        require(count in 1..MAX_FRAMES) { "帧数必须在 1..$MAX_FRAMES" }
        val dir = File(context.cacheDir, "title-frames/batch_${System.currentTimeMillis()}")
        check(dir.mkdirs() || dir.isDirectory) { "无法创建抽帧缓存目录" }

        val durationMs = readDurationMs(source)
        val isGif = source.name.endsWith(".gif", ignoreCase = true)
        // GIF 通常 ≤30s 且 MediaMetadataRetriever 读不到时长，用固定 1fps 覆盖前 8 秒
        val fps = when {
            isGif -> 1.0
            durationMs > 0 -> count.toDouble() / (durationMs / 1000.0)
            else -> 2.0
        }.coerceIn(0.02, 8.0)

        val args = mutableListOf("-y", "-i", source.path)
        args += listOf(
            "-vf",
            "fps=${String.format(Locale.US, "%.5f", fps)}," +
                "scale=640:640:force_original_aspect_ratio=decrease",
            "-frames:v", count.toString(),
            "-q:v", "4",
            File(dir, "frame_%02d.jpg").path,
        )

        when (val outcome = FfmpegRunner.run(args.toTypedArray(), durationMs / 1000.0 + 1.0, onProgress)) {
            is FfmpegRunner.Outcome.Success -> Unit
            is FfmpegRunner.Outcome.Cancelled -> throw CancellationException("抽帧已取消")
            is FfmpegRunner.Outcome.Error ->
                throw IllegalStateException(outcome.logs.take(300).ifBlank { "FFmpeg 退出码 ${outcome.exitCode}" })
        }

        val files = dir.listFiles { f -> f.name.endsWith(".jpg", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) throw IllegalStateException("未能从素材中抽取到画面，请确认文件可正常播放")

        pruneOldBatches(keep = dir)
        return ExtractedFrames(files = files, dir = dir, sourceName = source.name)
    }

    /**
     * 按用户指定的时间点逐个抽帧：每个时间点 seek 后取 1 帧，抽几帧完全由时间点个数决定。
     * 与 [extract] 共用缓存目录清理与 FFmpeg 执行器；时间点会被夹到素材时长内，避免越界抽空。
     */
    fun extractAt(
        source: File,
        timesSec: List<Double>,
        onProgress: (Float) -> Unit,
    ): ExtractedFrames {
        require(timesSec.isNotEmpty() && timesSec.size <= MAX_FRAMES) { "帧数必须在 1..$MAX_FRAMES" }
        require(timesSec.all { it >= 0.0 }) { "时间点不能为负数" }
        val dir = File(context.cacheDir, "title-frames/batch_${System.currentTimeMillis()}")
        check(dir.mkdirs() || dir.isDirectory) { "无法创建抽帧缓存目录" }

        val durationSec = readDurationMs(source) / 1000.0
        val upper = (durationSec - 0.05).coerceAtLeast(0.0)
        timesSec.forEachIndexed { index, rawSec ->
            val t = if (durationSec > 0) rawSec.coerceAtMost(upper) else rawSec
            val out = File(dir, String.format(Locale.US, "frame_%02d.jpg", index + 1))
            val args = mutableListOf("-y")
            // -ss 放在 -i 前走输入 seek，单帧抽取几乎瞬时；t=0 时省略以免部分封装报错
            if (t > 0) args += listOf("-ss", String.format(Locale.US, "%.3f", t))
            args += listOf(
                "-i", source.path,
                "-vf", "scale=640:640:force_original_aspect_ratio=decrease",
                "-frames:v", "1",
                "-q:v", "4",
                out.path,
            )

            when (val outcome = FfmpegRunner.run(
                args = args.toTypedArray(),
                totalSec = 1.0,
                onProgress = { fraction ->
                    onProgress((index + fraction.coerceIn(0f, 1f)) / timesSec.size)
                },
            )) {
                is FfmpegRunner.Outcome.Success -> Unit
                is FfmpegRunner.Outcome.Cancelled -> throw CancellationException("抽帧已取消")
                is FfmpegRunner.Outcome.Error ->
                    throw IllegalStateException(
                        outcome.logs.take(300).ifBlank { "FFmpeg 退出码 ${outcome.exitCode}" },
                    )
            }
        }

        val files = dir.listFiles { f -> f.name.endsWith(".jpg", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) throw IllegalStateException("未能从指定时间抽取到画面，请确认时间点在素材时长内")

        pruneOldBatches(keep = dir)
        return ExtractedFrames(files = files, dir = dir, sourceName = source.name)
    }

    /**
     * 拖动进度条时的即时预览：取最接近 [timeMs] 的关键帧并降采样到 [maxWidth] 宽。
     * 每帧新建 retriever 并在 finally 释放，避免拖动时并发/复用导致的状态错乱；
     * 只用于预览，最终产物仍走 [extractAt] 的 FFmpeg 精确抽帧。
     */
    internal fun previewFrame(
        file: File,
        timeMs: Long,
        maxWidth: Int = 480,
    ): ImageBitmap? {
        previewByRetriever(file, timeMs, maxWidth)?.let { return it }
        // GIF / 个别编码 retriever 取不到帧，回退 FFmpeg 单帧抽取
        return previewByFfmpeg(file, timeMs, maxWidth)
    }

    /** 系统解码器取帧：快，覆盖常见视频 */
    private fun previewByRetriever(file: File, timeMs: Long, maxWidth: Int): ImageBitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            val raw = retriever.getFrameAtTime(
                timeMs * 1000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            ) ?: return null
            scaleBitmap(raw, maxWidth).asImageBitmap()
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** FFmpeg 兜底取帧：-ss 精确 seek 抽 1 帧到复用缓存文件再解码，避免每次新建文件 */
    private fun previewByFfmpeg(file: File, timeMs: Long, maxWidth: Int): ImageBitmap? {
        val tmp = File(context.cacheDir, "title-frames/preview.jpg")
        runCatching { tmp.parentFile?.mkdirs() }
        val sec = timeMs / 1000.0
        val args = mutableListOf("-y")
        if (sec > 0) args += listOf("-ss", String.format(Locale.US, "%.3f", sec))
        args += listOf(
            "-i", file.path,
            "-frames:v", "1",
            "-q:v", "4",
            tmp.path,
        )
        val outcome = FfmpegRunner.run(args.toTypedArray(), 1.0, onProgress = {})
        if (outcome !is FfmpegRunner.Outcome.Success) return null
        val raw = runCatching { BitmapFactory.decodeFile(tmp.path) }.getOrNull() ?: return null
        return scaleBitmap(raw, maxWidth).asImageBitmap()
    }

    private fun scaleBitmap(raw: Bitmap, maxWidth: Int): Bitmap =
        if (raw.width > maxWidth && raw.height > 0) {
            Bitmap.createScaledBitmap(
                raw,
                maxWidth,
                maxOf(1, raw.height * maxWidth / raw.width),
                true,
            )
        } else {
            raw
        }

    fun cancel() = FfmpegRunner.cancel()

    internal fun readDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        val fromRetriever = try {
            retriever.setDataSource(file.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
        // mkv/webm/avi/GIF 等系统解码器读不到，回退 FFmpeg 探测
        return if (fromRetriever > 0L) fromRetriever else FfmpegRunner.probeDurationMs(file)
    }

    /** 只保留最近 3 批，防止反复「重新抽帧」把 cacheDir 撑满 */
    private fun pruneOldBatches(keep: File) {
        val parent = keep.parentFile ?: return
        parent.listFiles { f -> f.isDirectory && f.name.startsWith("batch_") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(3)
            ?.forEach { old ->
                old.walkBottomUp().forEach { runCatching { it.delete() } }
            }
    }

    internal companion object {
        const val MAX_FRAMES = 12
    }
}
