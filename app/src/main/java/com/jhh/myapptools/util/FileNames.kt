package com.jhh.myapptools.util

/**
 * 从素材文件名生成安全的产物基名：去掉扩展名、消毒非法字符、截断长度。
 *
 * 转 GIF / GIF 压缩 / 视频压缩共用，保证产物带上原素材名，
 * 供「爆款标题」页把文件名作为内容上下文。
 */
internal fun safeBaseName(name: String): String {
    val base = name.substringBeforeLast('.', name)
    val cleaned = base.replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").trim()
    return (cleaned.ifEmpty { "input_${System.currentTimeMillis()}" }).take(80)
}

/**
 * 从素材文件名提取「爆款标题」页的预标题：去扩展名，并剥掉开头的用户名前缀。
 *
 * 下载的文件名常形如「守护（互fo） - 孩子摔倒，爸爸冷漠走开…」，
 * 第一段是作者名、分隔符后才是视频内容标题；作者名不该作为标题素材。
 * 仅当存在明确的「作者名 + 分隔符 + 内容」结构时剥离，避免误伤正文中的标点。
 */
internal fun preTitleFromFileName(name: String): String {
    val base = name.substringBeforeLast('.', name).trim()
    val match = LEADING_AUTHOR_PREFIX.matchEntire(base) ?: return base
    val author = match.groupValues[1]
    val rest = match.groupValues[2].trim()
    // 纯数字前缀（如「2026 - 年度总结」）或剥完几乎没内容时，认为是正文而非作者名
    if (DIGITS_ONLY.matches(author) || rest.length < 2) return base
    return rest
}

private val LEADING_AUTHOR_PREFIX = Regex(
    """^\s*([^，。！？!?、；：:#\n\s][^，。！？!?、；：:#\n]{0,29}?)(?:\s*[-–—]\s+|\s+[-–—]\s*|\s*[|｜]\s*)(.+)$""",
)
private val DIGITS_ONLY = Regex("""[\d\s]+""")
