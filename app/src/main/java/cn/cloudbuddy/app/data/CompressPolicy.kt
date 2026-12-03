package cn.cloudbuddy.app.data

/**
 * 自动压缩上下文的策略。
 *
 * ## 为什么需要它
 *
 * 本机会话每调一次工具就要把**整段上下文重发一遍**：系统提示 + 历史 + 全部工具输出。
 * 跑一个长任务（读十几个文件、跑几轮构建）之后，单次请求能涨到十几万 token——
 * 上游会先限流（HTTP 429），再往后就是直接超上下文窗口。压缩是唯一能长期跑下去的办法。
 *
 * ## 三个阈值分别管什么
 *
 * | 维度 | 什么时候用 | 调大了会怎样 |
 * | --- | --- | --- |
 * | [turns] 轮数 | 长会话跨轮累积（今天问一句、明天接着问） | 历史更连贯，但每轮都在为旧内容付 token |
 * | [chars] 上下文长度 | 单轮里工具输出把上下文撑爆（读文件、跑构建） | 能扛住更大的单次任务，撞限流的概率也更高 |
 * | [steps] 输出次数 | 一轮里模型来回几十步，中途就该收一收 | 少压几次、更连贯，但每步都更贵 |
 *
 * 三者**任一**触发就压缩；填 0 表示不看这个维度。
 *
 * ## 与 [CustomModelConfig.contextTurns] 的区别
 *
 * `contextTurns` 是「回放几轮」，到点直接**丢掉**更早的历史——用户看不到，模型也想不起来。
 * 压缩是「把更早的历史换成一份摘要」——信息密度更高，而且摘要是落在消息流里的，
 * 重进会话照样在。
 */
data class CompressPolicy(
    val enabled: Boolean = true,
    /** 历史超过这么多轮就压缩；0 表示不按轮数触发。 */
    val turns: Int = 20,
    /** 回放文本超过这么多字符就压缩（中文按 1 字≈1 token 估）；0 表示不按长度触发。 */
    val chars: Int = 40_000,
    /** 单轮里模型输出的步数（一次工具调用算一步）超过这么多就压缩；0 表示不按步数触发。 */
    val steps: Int = 24,
    /** 压缩时保留最近几轮原文：全压会让模型连「刚才说到哪」都不知道。 */
    val keepTurns: Int = 2,
) {
    /** 三个维度全关，等于不压缩。 */
    val inert: Boolean get() = turns <= 0 && chars <= 0 && steps <= 0
}

/**
 * 阈值判断与体积估算。
 *
 * 抽成纯函数是为了能在 JVM 单测里直接跑：压缩逻辑一旦算错，表现是「模型忽然失忆」，
 * 不会抛异常，光靠真机试是试不出来的。
 */
object ContextBudget {

    /**
     * 估算回放文本的体积。
     *
     * 不接 tokenizer：各家分词器都不一样，为估算引一个几十 KB 的词表不划算。
     * 按字符数估——中文 1 字≈1 token、英文 4 字符≈1 token，取偏保守的一侧即可，
     * 反正触发压缩只需要一个数量级正确的判断。
     */
    fun estimateChars(turns: List<AgentTurn>): Int =
        turns.sumOf { it.text.length + (it.note?.length ?: 0) + 16 }

    /** 历史是否已经该压了。 */
    fun overHistory(policy: CompressPolicy, turns: List<AgentTurn>): Boolean {
        if (!policy.enabled || policy.inert) return false
        val turnsCount = turns.size / 2
        if (policy.turns > 0 && turnsCount > policy.turns) return true
        if (policy.chars > 0 && estimateChars(turns) > policy.chars) return true
        return false
    }

    /** 单轮中途是否该压了（[step] 是这一轮已经执行的工具步数）。 */
    fun overSteps(policy: CompressPolicy, step: Int): Boolean =
        policy.enabled && policy.steps > 0 && step >= policy.steps

    /**
     * 挑出要被摘要替换的那一段：留下最近 [CompressPolicy.keepTurns] 轮，
     * 更早的全部压掉；切点必须落在**提问**上，否则留下的第一条是孤零零的回答。
     */
    fun slice(turns: List<AgentTurn>, keepTurns: Int): Pair<List<AgentTurn>, List<AgentTurn>>? {
        if (turns.isEmpty()) return null
        val keep = (keepTurns.coerceAtLeast(1) * 2).coerceAtMost(turns.size - 1)
        if (keep <= 0) return null
        var cut = turns.size - keep
        // 往前挪到最近的提问：留下的那截必须从用户说话开始。
        while (cut > 0 && !turns[cut].fromUser) cut--
        if (cut <= 0) return null
        return turns.subList(0, cut) to turns.subList(cut, turns.size)
    }
}

/**
 * 压缩摘要的提示词。
 *
 * 结构照 rikkahub 的 `CompressPrompt`（它是这套做法的成熟实现），但改了两处：
 * 1. 明说「用对话本身的语言写」，而不是按系统语言——中文用户和英文模型混着用时，
 *    摘要跟着对话走才不会被模型自己翻译一遍；
 * 2. 加了「不要调用工具」和「只输出摘要」两道约束。压缩请求带不带工具表都可能，
 *    模型一旦在压缩时发起工具调用，这一轮就彻底乱了。
 */
object CompressPrompt {

    fun build(midTurn: Boolean): String = buildString {
        appendLine(
            """
            请停止当前任务，把到目前为止的对话写成一份结构化摘要。这份摘要会**替换**之前的对话历史，
            作为继续任务的唯一上下文——没有写进摘要的内容都会丢失。

            不要调用任何工具，只输出摘要本身，严格按下面的 Markdown 结构（没有内容的段落整段省略）：

            ## 用户目标
            用户想达成什么，包括他的要求在对话中怎么变的。

            ## 关键背景
            用户说过或已经确认的事实、约束、偏好，包括对话开头那份更早的摘要里的要点。

            ## 已定的决定与结论
            做过的选择、得出的答案，以及理由。

            ## 工具结果与产物
            继续任务需要的细节：文件路径、执行的命令、代码片段、数据、链接、搜索结果。
            要引用**原值**，不要写成"改了某个文件"这种描述。

            ## 出错与修复
            出现过的问题、怎么解决的，或者仍未解决。

            ## 未完成的事
            还没做完的任务、待确认的问题、用户在等的东西。

            ## 当前状态
            写这份摘要之前正在做什么，下一步如果明确也写出来。

            要求：
            - 用**这段对话本身的语言**写，不要翻译成别的语言
            - 具体到名字和数值，不要写笼统的描述
            - 摘要之外不要任何解释、寒暄或前缀
            """.trimIndent()
        )
        if (midTurn) {
            appendLine()
            appendLine(
                """
                注意：这是任务执行**中途**的压缩，任务还没结束。上面「当前状态」和「未完成的事」两段最重要——
                接下来要接着做，所以「下一步该干什么」必须写清楚。
                """.trimIndent()
            )
        }
    }
}
