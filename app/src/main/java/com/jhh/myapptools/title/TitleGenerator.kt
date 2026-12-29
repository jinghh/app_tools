package com.jhh.myapptools.title

import com.jhh.myapptools.ai.AiChatClient
import com.jhh.myapptools.ai.ChatOutcome
import com.jhh.myapptools.ai.ChatRequest
import com.jhh.myapptools.ai.ProviderConfig
import com.jhh.myapptools.util.preTitleFromFileName
import org.json.JSONArray
import java.io.File

internal data class TitleParams(
    val minChars: Int,
    val maxChars: Int,
    /** 预标题（默认文件名，用户可改写）；为空时直接按画面生成 */
    val preTitle: String,
)

internal data class TitleItem(
    val text: String,
    /** 去除标点与空白后的字符数（汉字/字母/数字/emoji 各算 1） */
    val charCount: Int,
    val valid: Boolean,
)

internal data class TitleBatch(
    val items: List<TitleItem>,
    val round: Int,
)

internal sealed interface GenerateOutcome {
    data class Success(val batch: TitleBatch) : GenerateOutcome
    data class Failure(val message: String) : GenerateOutcome
    data object Cancelled : GenerateOutcome
}

/** 字数统计：标点（中英文）与空白不计，emoji 按 1 个 codePoint 计 */
internal object TitleTextCount {
    private val PUNCT_TYPES: Set<Int> = setOf(
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
    )

    fun count(text: String): Int = text.codePoints()
        .filter { cp -> !Character.isWhitespace(cp) && Character.getType(cp) !in PUNCT_TYPES }
        .count()
        .toInt()
}

/**
 * 爆款标题生成：prompt 组装 → API 调用 → JSON 解析 → 字数校验。
 *
 * 本类为阻塞调用，调用方必须放到 IO 线程（与 GifEngine 的约定一致）。
 * 只在「全部不达标」时追加一次修正请求，避免为凑字数反复付费。
 */
internal class TitleGenerator(
    private val client: AiChatClient,
    /** 提示词模板提供者：默认实现返回内置模板，可接入 PromptStore 的用户自定义模板 */
    private val templateProvider: () -> String = { PromptDefaults.TEMPLATE },
) {

    fun generate(
        config: ProviderConfig,
        frameFiles: List<File>,
        sourceName: String,
        params: TitleParams,
        round: Int,
    ): GenerateOutcome {
        val first = request(config, frameFiles, sourceName, params, round, fixItems = emptyList())
        val texts = when (first) {
            is ChatOutcome.Success -> parseTitles(first.content)
            is ChatOutcome.Cancelled -> return GenerateOutcome.Cancelled
            is ChatOutcome.Failure -> return GenerateOutcome.Failure(first.message)
        }
        if (texts.isEmpty()) return GenerateOutcome.Failure("模型未返回可解析的标题，请重试或换一批")

        var items = texts.take(10).map { it.toItem(params) }

        // 只要有任意一条字数不达标就批量重写（最多 2 次），不能把一堆红字直接交给用户
        repeat(2) {
            val badIndices = items.indices.filter { !items[it].valid }
            if (badIndices.isEmpty()) return@repeat
            val badItems = badIndices.map { items[it] }
            val fix = request(config, frameFiles, sourceName, params, round, fixItems = badItems)
            val fixedTexts = when (fix) {
                is ChatOutcome.Success -> parseTitles(fix.content)
                is ChatOutcome.Cancelled -> return GenerateOutcome.Cancelled
                is ChatOutcome.Failure -> return@repeat
            }
            if (fixedTexts.isEmpty()) return@repeat
            items = if (fixedTexts.size >= badItems.size) {
                items.toMutableList().apply {
                    badIndices.forEachIndexed { k, idx -> this[idx] = fixedTexts[k].toItem(params) }
                }
            } else {
                items
            }
        }
        return GenerateOutcome.Success(TitleBatch(items, round))
    }

    fun cancel() = client.cancel()

    private fun request(
        config: ProviderConfig,
        frameFiles: List<File>,
        sourceName: String,
        params: TitleParams,
        round: Int,
        fixItems: List<TitleItem>,
    ): ChatOutcome = client.chat(
        config,
        ChatRequest(
            prompt = buildPrompt(frameFiles, sourceName, params, round, fixItems),
            images = frameFiles,
            temperature = 0.9,
            // 10 条 × 最多 100 字，中文 token 较密，留足输出额度（关思考后不会浪费在推理上）
            maxTokens = 4000,
        ),
    )

    private fun buildPrompt(
        frameFiles: List<File>,
        sourceName: String,
        params: TitleParams,
        round: Int,
        fixItems: List<TitleItem>,
    ): String {
        // 预标题默认来自文件名（已剥掉开头用户名），此时不再重复传一份，避免模型当成两条不同信息；
        // 即使用户清空或改写了预标题，也不把作者名通过文件名行重新带进 prompt
        val cleanName = preTitleFromFileName(sourceName)
        val fileLine = if (cleanName.length >= 3 &&
            params.preTitle.contains(cleanName, ignoreCase = true)
        ) {
            ""
        } else {
            "原视频标题/文件名：$cleanName\n"
        }

        // 生成策略：有预标题时以"优化预标题"为核心，画面只作补充；留空时直接按画面生成
        val strategySection = if (params.preTitle.isBlank()) {
            buildString {
                append("【生成策略：按画面创作】\n")
                append("预标题为空。请直接根据画面内容创作标题，文件名仅作参考。\n")
                append("重点写画面里能具体看到的东西，不要凭空编造。\n")
            }
        } else {
            buildString {
                append("【生成策略：优化预标题】\n")
                append("预标题是主素材，你的核心任务是把它优化成更吸引人的标题，")
                append("保留它表达的人事物和主题，不要改写成毫不相干的内容。\n")
                append("画面只作为内容补充：用来确认预标题讲的是什么、补足细节，")
                append("不要抛开预标题单纯描述画面。\n")
            }
        }

        // 多风格要求：覆盖不同风格，避免一个腔调（条数不限定，改写场景同样适用）
        val styleSection = buildString {
            append("\n【这些标题要覆盖多种不同风格，不要全是同一个腔调】\n")
            append("- 幽默风趣：好笑、有画面感，但不硬抖机灵\n")
            append("- 调侃吐槽：善意调侃、轻微吐槽，带点人味\n")
            append("- 互动提问：抛个能让人想答的问题，引导评论\n")
            append("- 玩梗：用大众熟知的梗或热词，自然不尴尬\n")
            append("- 平实叙述：老老实实把事情说清楚，简单直接\n")
            append("上面的输出条数里尽量让每种风格都出现，风格之间要明显不同；")
            append("无论哪种风格，都要遵守下面的「真人味」要求。\n")
        }

        val fixSection = if (fixItems.isEmpty()) {
            ""
        } else {
            buildString {
                append("\n【上一轮字数不达标，必须重写】\n")
                fixItems.forEachIndexed { i, item ->
                    append("${i + 1}. [当前 ${item.charCount} 字] ${item.text}\n")
                }
                append("请把它们重写成每条 ${params.minChars}~${params.maxChars} 字的标题，")
                append("保持原有的口语风格和风格差异，不要 AI 味。\n")
            }
        }
        val outputLine = if (fixItems.isEmpty()) {
            "\n只输出一个 JSON 字符串数组，不要 markdown、不要解释，共 10 条。\n"
        } else {
            "只输出重写后的 JSON 字符串数组，条数和顺序与上面列出的条目一致。\n"
        }
        val roundLine = if (round > 0) {
            "这是第 ${round + 1} 次生成，请勿重复上一轮的措辞和套路。\n"
        } else {
            ""
        }

        // 关闭发送时明确告知模型"无画面"，避免它按文字凭空描述画面；
        // FRAME_COUNT 仍替换，兼容用户此前保存的旧模板
        val frameLine = if (frameFiles.isEmpty()) {
            "本次不提供画面关键帧。"
        } else {
            "关键帧共 ${frameFiles.size} 张，按时间顺序排列，仅用于补充理解内容。"
        }
        val template = templateProvider()
        // 用户此前保存的自定义模板没有新增占位符：把新策略与多风格要求追加到末尾，
        // 保证「优化预标题」的新策略对旧模板同样生效，同时不改动用户已有的文案。
        val legacySuffix = if ("{{STRATEGY_SECTION}}" !in template) {
            "\n" + strategySection + styleSection
        } else {
            ""
        }
        return template
            .replace("{{FILE_LINE}}", fileLine)
            .replace("{{DESCRIPTION}}", params.preTitle.ifBlank { "无" })
            .replace("{{PRE_TITLE}}", params.preTitle.ifBlank { "无" })
            .replace("{{FRAME_LINE}}", frameLine)
            .replace("{{FRAME_COUNT}}", frameFiles.size.toString())
            .replace("{{MIN_CHARS}}", params.minChars.toString())
            .replace("{{MAX_CHARS}}", params.maxChars.toString())
            .replace("{{STRATEGY_SECTION}}", strategySection)
            .replace("{{STYLE_SECTION}}", styleSection)
            .replace("{{FIX_SECTION}}", fixSection)
            .replace("{{OUTPUT_LINE}}", outputLine)
            .replace("{{ROUND_LINE}}", roundLine)
            .plus(legacySuffix)
    }

    private fun String.toItem(params: TitleParams): TitleItem {
        val n = TitleTextCount.count(this)
        return TitleItem(text = this, charCount = n, valid = n in params.minChars..params.maxChars)
    }

    private fun parseTitles(raw: String): List<String> {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('[')
        val end = cleaned.lastIndexOf(']')
        if (start >= 0 && end > start) {
            runCatching {
                val arr = JSONArray(cleaned.substring(start, end + 1))
                return (0 until arr.length()).mapNotNull { i ->
                    arr.optString(i, null)?.trim()?.takeIf { it.isNotBlank() }
                }
            }
        }
        // 降级：模型没按 JSON 输出时，按行解析并剥掉序号
        return cleaned.lines()
            .map { it.replace(Regex("^\\s*\\d+\\s*[.、)]\\s*"), "").trim() }
            .filter { it.isNotBlank() }
    }
}
