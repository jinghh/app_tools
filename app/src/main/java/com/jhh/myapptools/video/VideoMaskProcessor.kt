package com.jhh.myapptools.video

import com.jhh.myapptools.gif.FfmpegRunner
import com.jhh.myapptools.media.VideoMetadata
import com.jhh.myapptools.util.safeBaseName
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 视频打码 / 去水印处理器。
 *
 * 基于 `ffmpeg-kit-min`（实测 `libavfilter.so` 中的滤镜）：
 * - 打码：`drawbox`（色块）、`crop + gblur + overlay`（局部模糊）、
 *   `crop + scale(neighbor) + overlay`（马赛克）；
 * - 去水印：`removelogo`（P5 灰度 PGM mask + 周边像素插值，适合固定位置小水印）、
 *   `crop`（裁掉边缘水印，零画质损失但改变构图）。
 *
 * **不含 `delogo` / `drawtext` / `inpaint` / `dnn_*`**：min 变体未编入，
 * 因此「修复型去水印」只提供 `removelogo` 一条路径，且复杂背景会发糊。
 *
 * 所有区域坐标使用归一化 0..1，按视频**显示尺寸**（应用旋转矩阵后）换算为像素；
 * 与 ExoPlayer 预览画面一致。视频轨必须重编码，音频统一转 AAC（与视频压缩模块一致）。
 */
class VideoMaskProcessor {

    fun cancel() {
        FfmpegRunner.cancel()
    }

    /**
     * @param input 源视频（只读，不会覆盖）
     * @param regions 处理区域列表；为空时直接报错
     * @param outDir 输出目录（调用方管理清理）
     * @param tempDir mask 临时文件目录，方法结束（含失败/取消）时清理本次生成的文件
     */
    fun process(
        input: File,
        regions: List<VideoMaskRegion>,
        outDir: File,
        tempDir: File,
        onEvent: (VideoMaskEvent) -> Unit,
    ) {
        val startedAt = System.currentTimeMillis()
        val originalBytes = input.length()
        if (regions.isEmpty()) {
            onEvent(VideoMaskEvent.Failure("请至少框选一个处理区域"))
            return
        }
        val info = VideoMetadata.read(input)
        if (info == null || info.durationMs <= 0L) {
            onEvent(VideoMaskEvent.Failure("无法解析视频信息（时长/分辨率）"))
            return
        }
        val width = info.displayWidth
        val height = info.displayHeight
        if (width < 8 || height < 8) {
            onEvent(VideoMaskEvent.Failure("视频分辨率过小，无法处理"))
            return
        }

        outDir.mkdirs()
        tempDir.mkdirs()
        val output = uniqueOutput(outDir, "${safeBaseName(input.name)}_masked.mp4")
        val logoRegions = regions.filter { it.mode == VideoMaskMode.REMOVE_LOGO }
        var maskFile: File? = null

        try {
            val extraInputs = if (logoRegions.isEmpty()) {
                emptyList()
            } else {
                val file = File(tempDir, "logo_mask_${System.currentTimeMillis()}.pgm")
                writeMask(file, width, height, logoRegions)
                maskFile = file
                listOf(file)
            }

            val filter = buildFilterGraph(regions, width, height, maskFile?.absolutePath)
            // 按原片估算视频码率，使输出体积接近原片；音频直接 copy，无需为其预留码率
            // 下限设低（150kbps），避免低码率小视频被抬高码率导致「打完码反而变大」
            val durationSec = info.durationMs / 1000.0
            val totalKbps = originalBytes * 8.0 / durationSec / 1000.0
            val videoKbps = totalKbps
                .coerceIn(MIN_VIDEO_KBPS.toDouble(), MAX_VIDEO_KBPS.toDouble())
                .roundToInt()

            var lastLogs: String? = null
            var usedEncoder = ENCODERS.first().ffmpegName
            for (encoder in ENCODERS) {
                if (output.exists()) runCatching { output.delete() }
                val args = buildArgs(
                    input = input,
                    output = output,
                    filter = filter,
                    videoKbps = videoKbps,
                    encoder = encoder.ffmpegName,
                )
                val outcome = FfmpegRunner.run(
                    args = args,
                    totalSec = durationSec,
                    onProgress = { fraction -> onEvent(VideoMaskEvent.Progress(fraction)) },
                )
                when (outcome) {
                    is FfmpegRunner.Outcome.Cancelled -> {
                        cleanup(output)
                        onEvent(VideoMaskEvent.Cancelled)
                        return
                    }

                    is FfmpegRunner.Outcome.Success -> {
                        usedEncoder = encoder.ffmpegName
                        break
                    }

                    is FfmpegRunner.Outcome.Error -> {
                        lastLogs = outcome.logs
                        // 硬件编码器在部分机型/分辨率不可用 → 换软件编码器重试同一命令
                    }
                }
            }

            if (!output.exists() || output.length() <= 0L) {
                cleanup(output)
                val summary = extractFfmpegError(lastLogs)
                onEvent(
                    VideoMaskEvent.Failure(
                        if (summary != null) "处理失败：$summary" else "处理失败：未产生有效输出",
                        lastLogs,
                    )
                )
                return
            }

            // 裁边会改变输出尺寸，结果页按裁切后的实际尺寸展示
            val cropPlan = planCrop(
                regions.filter { it.mode == VideoMaskMode.CROP_EDGE },
                width,
                height,
            )
            val outWidth = cropPlan?.w ?: width
            val outHeight = cropPlan?.h ?: height

            onEvent(
                VideoMaskEvent.Success(
                    VideoMaskResult(
                        file = output,
                        originalBytes = originalBytes,
                        outputBytes = output.length(),
                        width = outWidth,
                        height = outHeight,
                        durationMs = info.durationMs,
                        regionCount = regions.size,
                        encoder = usedEncoder,
                        elapsedMs = System.currentTimeMillis() - startedAt,
                        usedRemovelogo = logoRegions.isNotEmpty(),
                    )
                )
            )
        } catch (e: Exception) {
            cleanup(output)
            onEvent(
                VideoMaskEvent.Failure(
                    "处理引擎异常：${e.message ?: e.javaClass.simpleName}",
                    e.stackTraceToString(),
                )
            )
        } finally {
            cleanup(maskFile)
        }
    }

    private fun buildArgs(
        input: File,
        output: File,
        filter: String,
        videoKbps: Int,
        encoder: String,
    ): Array<String> = buildList {
        add("-hide_banner")
        add("-nostdin")
        add("-y")
        add("-i"); add(input.absolutePath)
        add("-filter_complex"); add(filter)
        add("-map"); add("[vout]")
        add("-map"); add("0:a?")
        add("-c:v"); add(encoder)
        add("-b:v"); add("${videoKbps}k")
        // 统一转 AAC：与视频压缩模块一致，避免源音频编码（如 Opus/PCM）无法直接 copy 进 MP4
        add("-c:a"); add("aac")
        add("-b:a"); add("128k")
        add("-movflags"); add("+faststart")
        add(output.absolutePath)
    }.toTypedArray()

    /**
     * 构建滤镜图。裁边会改变画面尺寸，因此放在最后；
     * removelogo 的 mask 是一次性合并所有修复区域后统一应用。
     *
     * **每条 filterchain 之间必须用 `;` 连接**（同一 chain 内的滤镜才用 `,`）：
     * 之前把下一条链直接拼在上一条链的 `[vN]` 后面，FFmpeg 会报
     * `Trailing garbage after a filter / Error parsing filterchain`，导致所有模式都处理失败。
     */
    private fun buildFilterGraph(
        regions: List<VideoMaskRegion>,
        width: Int,
        height: Int,
        maskPath: String?,
    ): String {
        val chains = mutableListOf<String>()
        var current = "[0:v]"
        var step = 0

        fun emit(filter: String) {
            val out = "[v${++step}]"
            chains += "$current$filter$out"
            current = out
        }

        for (region in regions) {
            val (x, y, w, h) = pixelRect(region, width, height)
            val enable = if (region.mode.supportsTimeRange) enableExpression(region) else null
            val enableOption = enable?.let { ":enable='$it'" }.orEmpty()
            when (region.mode) {
                VideoMaskMode.SOLID -> {
                    emit("drawbox=x=$x:y=$y:w=$w:h=$h:color=black@0.85:t=fill$enableOption")
                }

                VideoMaskMode.BLUR -> {
                    val sigma = String.format(Locale.US, "%.1f", (minOf(w, h) / 12.0).coerceIn(4.0, 24.0))
                    val tag = step + 1
                    val out = "[v$tag]"
                    chains += "${current}split[a$tag][b$tag]"
                    chains += "[b$tag]crop=$w:$h:$x:$y,gblur=sigma=$sigma[blur$tag]"
                    chains += "[a$tag][blur$tag]overlay=$x:$y$enableOption$out"
                    current = out
                    step = tag
                }

                VideoMaskMode.MOSAIC -> {
                    val smallW = (w / 12).coerceAtLeast(1)
                    val smallH = (h / 12).coerceAtLeast(1)
                    val tag = step + 1
                    val out = "[v$tag]"
                    chains += "${current}split[a$tag][b$tag]"
                    chains += "[b$tag]crop=$w:$h:$x:$y," +
                        "scale=$smallW:$smallH:flags=neighbor,scale=$w:$h:flags=neighbor[px$tag]"
                    chains += "[a$tag][px$tag]overlay=$x:$y$enableOption$out"
                    current = out
                    step = tag
                }

                // removelogo 统一合并进 PGM mask；裁边统一放到链尾（二者均作用于全片）
                VideoMaskMode.REMOVE_LOGO, VideoMaskMode.CROP_EDGE -> Unit
            }
        }
        if (maskPath != null) {
            // removelogo 是单输入滤镜，通过 f= 加载 PGM mask；且要求 yuv420p
            emit("format=yuv420p,removelogo=f=${escapeFilterOption(maskPath)}")
        }
        planCrop(
            regions.filter { it.mode == VideoMaskMode.CROP_EDGE },
            width,
            height,
        )?.let { plan ->
            emit("crop=${plan.w}:${plan.h}:${plan.x}:${plan.y}")
        }
        // 统一输出 yuv420p，保证 h264_mediacodec / mpeg4 均可接受
        chains += "${current}format=yuv420p[vout]"
        return chains.joinToString(";")
    }

    /** 归一化坐标 → 偶数对齐的像素矩形（x, y, w, h），避免色度抽样时的奇数边界问题 */
    private fun pixelRect(region: VideoMaskRegion, width: Int, height: Int): IntArray {
        val left = region.left.coerceIn(0f, 1f)
        val top = region.top.coerceIn(0f, 1f)
        val right = region.right.coerceIn(0f, 1f)
        val bottom = region.bottom.coerceIn(0f, 1f)
        val x = even((minOf(left, right) * width).roundToInt().coerceIn(0, width - 4))
        val y = even((minOf(top, bottom) * height).roundToInt().coerceIn(0, height - 4))
        val x2 = even((maxOf(left, right) * width).roundToInt().coerceIn(x + 4, width))
        val y2 = even((maxOf(top, bottom) * height).roundToInt().coerceIn(y + 4, height))
        return intArrayOf(x, y, (x2 - x).coerceAtLeast(4), (y2 - y).coerceAtLeast(4))
    }

    /**
     * 合并所有裁边区域为一次 crop：每个区域按中心离哪条边最近决定裁哪侧，
     * 同一侧有多个区域时取最大裁切量。多次链式 crop 会互相改变坐标基准，故一次性完成。
     * 返回 null 表示没有裁边区域。
     */
    private fun planCrop(
        regions: List<VideoMaskRegion>,
        width: Int,
        height: Int,
    ): CropPlan? {
        if (regions.isEmpty()) return null
        var cutLeft = 0
        var cutRight = 0
        var cutTop = 0
        var cutBottom = 0
        for (region in regions) {
            val left = minOf(region.left, region.right).coerceIn(0f, 1f)
            val right = maxOf(region.left, region.right).coerceIn(0f, 1f)
            val top = minOf(region.top, region.bottom).coerceIn(0f, 1f)
            val bottom = maxOf(region.top, region.bottom).coerceIn(0f, 1f)
            val cx = (left + right) / 2f
            val cy = (top + bottom) / 2f
            val nearestEdge = listOf(
                cx to 0,          // 左
                (1f - cx) to 1,   // 右
                cy to 2,          // 上
                (1f - cy) to 3,   // 下
            ).minBy { it.first }.second
            when (nearestEdge) {
                0 -> cutLeft = maxOf(cutLeft, even((right * width).roundToInt()))
                1 -> cutRight = maxOf(cutRight, even(((1f - left) * width).roundToInt()))
                2 -> cutTop = maxOf(cutTop, even((bottom * height).roundToInt()))
                else -> cutBottom = maxOf(cutBottom, even(((1f - top) * height).roundToInt()))
            }
        }
        // 至少保留 8px，并尽量保持偶数尺寸（yuv420p 色度抽样要求）
        cutLeft = even(cutLeft.coerceIn(0, width - 8).coerceAtLeast(0))
        cutRight = even(cutRight.coerceIn(0, width - 8).coerceAtLeast(0))
        cutTop = even(cutTop.coerceIn(0, height - 8).coerceAtLeast(0))
        cutBottom = even(cutBottom.coerceIn(0, height - 8).coerceAtLeast(0))
        if (cutLeft == 0 && cutRight == 0 && cutTop == 0 && cutBottom == 0) return null
        val availW = (even(width - 8)).coerceAtLeast(2)
        val availH = (even(height - 8)).coerceAtLeast(2)
        if (cutLeft + cutRight > availW) {
            val total = (cutLeft + cutRight).coerceAtLeast(1)
            val scaled = even((cutLeft.toLong() * availW / total).toInt()).coerceIn(0, availW)
            cutLeft = scaled
            cutRight = even(availW - scaled)
        }
        if (cutTop + cutBottom > availH) {
            val total = (cutTop + cutBottom).coerceAtLeast(1)
            val scaled = even((cutTop.toLong() * availH / total).toInt()).coerceIn(0, availH)
            cutTop = scaled
            cutBottom = even(availH - scaled)
        }
        val outW = even(width - cutLeft - cutRight).coerceAtLeast(2)
        val outH = even(height - cutTop - cutBottom).coerceAtLeast(2)
        val x = cutLeft.coerceIn(0, (width - outW).coerceAtLeast(0))
        val y = cutTop.coerceIn(0, (height - outH).coerceAtLeast(0))
        return CropPlan(x, y, outW, outH)
    }

    /**
     * 生成滤镜时间轴 enable 表达式（单位秒）：
     * 全片返回 null；只设了起点用 gte；设置终点用 between（首尾均包含）。
     * 起止相同时给一个极短窗口，避免滤镜因非法区间解析失败。
     */
    private fun enableExpression(region: VideoMaskRegion): String? {
        val startMs = region.startMs.coerceAtLeast(0L)
        val endMs = region.endMs
        if (startMs == 0L && endMs == Long.MAX_VALUE) return null
        val start = String.format(Locale.US, "%.3f", startMs / 1000.0)
        if (endMs == Long.MAX_VALUE) return "gte(t,$start)"
        val safeEndMs = if (endMs <= startMs) startMs + 50 else endMs
        val end = String.format(Locale.US, "%.3f", safeEndMs / 1000.0)
        return "between(t,$start,$end)"
    }

    private data class CropPlan(val x: Int, val y: Int, val w: Int, val h: Int)

    /** 生成 removelogo 所需的 P5 灰度 mask：白色 = 需要修复的区域，黑色 = 保留 */
    private fun writeMask(file: File, width: Int, height: Int, regions: List<VideoMaskRegion>) {
        val header = "P5\n$width $height\n255\n".toByteArray(Charsets.US_ASCII)
        val row = ByteArray(width)
        file.outputStream().buffered().use { out ->
            out.write(header)
            repeat(height) { y ->
                val py = (y + 0.5f) / height
                val active = regions.filter { py in minOf(it.top, it.bottom)..maxOf(it.top, it.bottom) }
                java.util.Arrays.fill(row, 0)
                active.forEach { r ->
                    val x0 = (minOf(r.left, r.right) * width).roundToInt().coerceIn(0, width)
                    val x1 = (maxOf(r.left, r.right) * width).roundToInt().coerceIn(x0, width)
                    java.util.Arrays.fill(row, x0, x1, 255.toByte())
                }
                out.write(row)
            }
        }
    }

    private fun uniqueOutput(dir: File, name: String): File {
        val candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        var index = 1
        while (true) {
            val next = File(dir, "${base}_$index.mp4")
            if (!next.exists()) return next
            index++
        }
    }

    private fun cleanup(file: File?) {
        runCatching { if (file?.exists() == true) file.delete() }
    }

    /** 从 FFmpeg 日志中提取最能说明问题的错误行，避免把滤镜/参数错误误报成「编码器不可用」 */
    private fun extractFfmpegError(logs: String?): String? {
        if (logs.isNullOrBlank()) return null
        val lines = logs.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        val keywords = listOf(
            "no such filter", "error", "invalid", "failed", "cannot", "could not",
            "unable to", "not found", "unsupported", "mandatory",
            "trailing garbage", "filterchain", "no option", "option not found",
        )
        val hits = lines.takeLast(80).filter { line ->
            keywords.any { line.contains(it, ignoreCase = true) }
        }
        return (hits.takeLast(2).ifEmpty { lines.takeLast(1) })
            .joinToString(" | ")
            .take(300)
    }

    /**
     * filtergraph 单引号字面量转义：引号内所有字符按字面处理（包括 `:`），
     * 但单引号本身需用 `'\''` 写法拼接。Windows 风格反斜杠统一换为正斜杠。
     */
    private fun escapeFilterOption(value: String): String =
        "'" + value.replace("\\", "/").replace("'", "'\\''") + "'"

    private fun even(value: Int): Int = value and 1.inv()

    private enum class Encoder(val ffmpegName: String) {
        H264_MEDIACODEC("h264_mediacodec"),
        MPEG4("mpeg4"),
    }

    private companion object {
        const val MIN_VIDEO_KBPS = 150
        const val MAX_VIDEO_KBPS = 16_000
        val ENCODERS = listOf(Encoder.H264_MEDIACODEC, Encoder.MPEG4)
    }
}

/**
 * 处理模式；每个区域可独立选择，便于同时给一处打码、给另一处去水印。
 * [supportsTimeRange] 表示该模式是否支持「只在指定时段显示」（removelogo / crop 作用于全片）。
 */
enum class VideoMaskMode(val label: String, val hint: String, val supportsTimeRange: Boolean) {
    BLUR("局部模糊", "高斯模糊选区，适合遮挡人脸/敏感信息", true),
    MOSAIC("马赛克", "像素化选区，打码效果最直观", true),
    SOLID("色块", "半透明黑色实心遮挡，完全不可读", true),
    REMOVE_LOGO("去水印·修复", "周边像素插值修复，适合固定位置小水印；复杂背景会发糊，处理较慢（作用于全片）", false),
    CROP_EDGE("裁掉边缘", "直接裁去水印所在边缘，画质无损但改变构图（作用于全片）", false),
}

/**
 * 归一化坐标（0..1）区域；UI 框选时按预览比例换算。
 * 时段 [startMs, endMs] 仅对支持时间轴的模式生效；endMs = Long.MAX_VALUE 表示一直到片尾。
 */
data class VideoMaskRegion(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val mode: VideoMaskMode,
    val startMs: Long = 0L,
    val endMs: Long = Long.MAX_VALUE,
) {
    val widthFraction: Float get() = (right - left).coerceAtLeast(0f)
    val heightFraction: Float get() = (bottom - top).coerceAtLeast(0f)

    /** 在给定视频总时长下是否覆盖全片 */
    fun isFullRange(durationMs: Long): Boolean =
        startMs <= 0L && endMs >= durationMs.coerceAtLeast(0L)

    /** 播放到 [positionMs] 时该区域是否该出现 */
    fun isActiveAt(positionMs: Long): Boolean =
        positionMs >= startMs && positionMs <= endMs
}

data class VideoMaskResult(
    val file: File,
    val originalBytes: Long,
    val outputBytes: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val regionCount: Int,
    val encoder: String,
    val elapsedMs: Long,
    val usedRemovelogo: Boolean,
)

sealed interface VideoMaskEvent {
    data class Progress(val fraction: Float) : VideoMaskEvent
    data class Success(val result: VideoMaskResult) : VideoMaskEvent
    data class Failure(val error: String, val diagnostics: String? = null) : VideoMaskEvent
    data object Cancelled : VideoMaskEvent
}
