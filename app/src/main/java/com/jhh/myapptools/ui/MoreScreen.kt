package com.jhh.myapptools.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.jhh.myapptools.MainActivity
import com.jhh.myapptools.R

/**
 * 聚合页：把低频工具收进来，底部导航不再受 5 项上限约束。
 * 后续新功能优先加在这里，只有真正高频的才提升到主导航。
 */
@Composable
internal fun MoreScreen(
    modifier: Modifier = Modifier,
    onOpenTab: (Int) -> Unit,
) {
    ScreenScaffold(modifier = modifier, title = "更多") {
        Text("工具", style = MaterialTheme.typography.titleMedium)

        MoreItem(
            title = "GIF 压缩",
            subtitle = "减小 GIF 体积，可保留原文件名",
            icon = { Icon(painterResource(R.drawable.ic_tab_image), contentDescription = null) },
            onClick = { onOpenTab(MainActivity.TAB_COMPRESS) },
        )
        MoreItem(
            title = "视频压缩",
            subtitle = "按目标大小压缩视频，支持倍速",
            icon = { Icon(painterResource(R.drawable.ic_tab_image), contentDescription = null) },
            onClick = { onOpenTab(MainActivity.TAB_VIDEO_COMPRESS) },
        )
        MoreItem(
            title = "视频打码 / 去水印",
            subtitle = "框选区域打码、修复或裁去水印",
            icon = { Icon(painterResource(R.drawable.ic_tab_image), contentDescription = null) },
            onClick = { onOpenTab(MainActivity.TAB_VIDEO_MASK) },
        )
        MoreItem(
            title = "图片压缩",
            subtitle = "批量压缩图片，支持有损/无损",
            icon = { Icon(painterResource(R.drawable.ic_tab_image), contentDescription = null) },
            onClick = { onOpenTab(MainActivity.TAB_IMAGE_COMPRESS) },
        )
        MoreItem(
            title = "下载记录",
            subtitle = "已下载链接自动留存，误删可一键重新下载",
            icon = { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null) },
            onClick = { onOpenTab(MainActivity.TAB_DOWNLOAD_HISTORY) },
        )

        Text("设置", style = MaterialTheme.typography.titleMedium)
        MoreItem(
            title = "设置",
            subtitle = "保存目录、清理缓存、模型设置",
            icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
            onClick = { onOpenTab(MainActivity.TAB_SETTINGS) },
        )
    }
}

@Composable
private fun MoreItem(
    title: String,
    subtitle: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            icon()
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("›", style = MaterialTheme.typography.headlineSmall)
        }
    }
}
