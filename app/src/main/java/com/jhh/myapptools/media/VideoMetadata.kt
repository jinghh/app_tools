package com.jhh.myapptools.media

import android.media.MediaMetadataRetriever
import java.io.File

/** 视频元信息读取（时长/分辨率） */
object VideoMetadata {

    data class Info(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        /** 显示旋转角（0/90/180/270）；[displayWidth]/[displayHeight] 已按它交换 */
        val rotation: Int = 0,
    ) {
        /** FFmpeg 默认 autorotate 后的画面尺寸，与 ExoPlayer 显示一致 */
        val displayWidth: Int get() = if (rotation == 90 || rotation == 270) height else width
        val displayHeight: Int get() = if (rotation == 90 || rotation == 270) width else height
    }

    fun read(file: File): Info? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?: return null
            val width = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()
                ?: 0
            val height = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()
                ?: 0
            val rotation = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()
                ?: 0
            Info(durationMs, width, height, rotation)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }
}
