package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.CustomModelConfig
import cn.cloudbuddy.app.data.agent.AgentTurn
import cn.cloudbuddy.app.data.agent.CompressPrompt

/**
 * 把一段历史压成摘要。
 *
 * 压缩请求用的就是对话自己的模型与端点：换一个"便宜的模型"要用户再填一套地址与 Key，
 * 而这台设备上唯一的模型就是用户选的那个。代价是压缩本身也要花 token——
 * 所以阈值不能设得太激进（每压一次都是额外一次请求，还可能是最大的一次）。
 *
 * 失败一律返回 null，由调用方**放弃压缩、照常继续**：压缩是优化，不是这一轮的必经步骤。
 * 尤其不能因为压缩撞了限流（429）就把整轮对话判失败——那样用户会觉得"加了压缩反而更容易坏"。
 */
class ContextCompressor(private val client: () -> OpenAiStreamClient) {

    /**
     * @param history 要被替换掉的那一段（不含保留区）
     * @param midTurn 是否是任务中途的压缩（提示词要强调「下一步做什么」）
     * @return 摘要正文；模型没给出内容或请求失败时返回 null
     */
    suspend fun summarize(
        config: CustomModelConfig,
        history: List<AgentTurn>,
        midTurn: Boolean,
    ): String? {
        if (history.isEmpty()) return null
        val msgs = ArrayList<ChatMsg>(history.size + 2)
        // 单独给一句系统提示：压缩请求的 system 不该带原对话那套「你有这些工具、按清单做事」，
        // 那会让模型以为还要继续干活，于是在摘要里发起工具调用。
        msgs.add(ChatMsg.System("你负责把对话压缩成结构化摘要，只输出摘要本身。"))
        for (t in history) {
            if (t.fromUser) {
                msgs.add(ChatMsg.User(t.text))
            } else {
                val body = if (t.note.isNullOrBlank()) t.text else "（调用过：${t.note}）\n${t.text}"
                if (body.isNotBlank()) msgs.add(ChatMsg.Assistant(body))
            }
        }
        msgs.add(ChatMsg.User(CompressPrompt.build(midTurn)))

        val text = runCatching {
            // 复用调用方那个客户端实例（连接池、协议学习结果都在里面），不要在这里新建再关掉。
            // 温度压低：摘要是「复述事实」，不是创作。工具表一并不下发（见上面的说明）。
            client().stream(
                config.copy(temperature = 0.2, enableTools = false),
                msgs,
                emptyList(),
            ).content
        }.getOrNull().orEmpty().trim()

        // 空摘要等于把历史删了：宁可不压。
        if (text.isBlank()) return null
        return text
    }
}
