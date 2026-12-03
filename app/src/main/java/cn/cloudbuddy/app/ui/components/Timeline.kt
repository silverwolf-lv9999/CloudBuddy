package cn.cloudbuddy.app.ui.components

import androidx.compose.runtime.Immutable
import cn.cloudbuddy.app.data.ChatMessage
import cn.cloudbuddy.app.data.ChatRole
import cn.cloudbuddy.app.data.FoldMode
import cn.cloudbuddy.app.data.ToolState

/**
 * 对话的渲染项。
 *
 * 一轮对话里，用户提问和正文始终可见；中间的思考、工具调用收进 [Steps]，
 * 默认折叠成一行摘要，点开才展开明细。
 *
 * 折叠粒度由 [FoldMode] 决定：整轮折叠时一轮只有一个 [Steps]（[ordinal] = 0），
 * 只折过程时一轮会有多个，夹在几段正文之间。
 */
/** 投影出来的渲染项，字段全不可变：给 Compose 一个稳定的参数类型，未变的项能直接跳过重组。 */
@Immutable
sealed interface ChatItem {
    val key: String

    data class Single(
        val message: ChatMessage,
        /**
         * 这一轮的**最终回答**（[FoldMode.BODY] 下即该轮最后一段正文）。
         *
         * 只有它带底部操作区（分隔线 + 「复制全部」）：过程中陆续输出的段落也算
         * [Single]，若每段都挂一条分隔线和复制入口，一条回答会被切成一截一截，
         * 复制入口也会重复出现。
         */
        val finalAnswer: Boolean = false,
    ) : ChatItem {
        override val key: String = "msg:${message.id}"
    }

    data class Steps(
        val turn: Int,
        val steps: List<ChatMessage>,
        /**
         * 同一轮里第几个折叠条。整轮折叠恒为 0；只折过程时按出现顺序递增，
         * 最终折叠条的身份是「轮次 + 序号」，不能用轮次单独做 key。
         */
        val ordinal: Int = 0
    ) : ChatItem {
        // 序号 0 沿用旧 key，历史测试与已存的展开状态都不受影响。
        override val key: String = if (ordinal == 0) "steps:$turn" else "steps:$turn:$ordinal"
    }
}

/**
 * 把消息列表投影成渲染项。
 *
 * [FoldMode.WHOLE]（整轮折叠）：
 * 1. 用户消息永远是独立项；
 * 2. 同一轮里**最后一条非空助手消息**是这一轮的最终回答，独立显示；
 * 3. 该轮其余消息合成一个 [ChatItem.Steps]，插在这轮第一条过程消息的位置；
 * 4. 还没有最终回答的轮次（正在执行）整轮都是步骤，摘要行显示进度。
 *
 * [FoldMode.BODY]（只折思考与工具）：
 * 5. 一轮里连续的思考 / 工具调用合成一个 [ChatItem.Steps]；
 * 6. 助手正文一律独立显示，包括任务过程中陆续输出的段落——这正是两种模式的差别。
 */
fun projectTimeline(
    messages: List<ChatMessage>,
    mode: FoldMode = FoldMode.WHOLE,
    /**
     * 最后一轮是否还在进行中（云端在跑 / 等用户回答）。
     *
     * 进行中的这一轮**没有最终回答**：它的最后一条正文只是过程叙述，
     * 后面还会接工具调用。标成最终回答的话，一条「我先查一下代码：」下面会挂出
     * 分隔线和「复制全部」，把这条回答从中间切断，复制到的也是半截话。
     */
    lastTurnRunning: Boolean = false,
): List<ChatItem> {
    if (messages.isEmpty()) return emptyList()
    val items = mutableListOf<ChatItem>()
    // 空白助手消息（流式刚起头的那一帧、或云端补的空分片）不占位，也不进步骤组。
    val visible = messages.filterNot { it.role == ChatRole.ASSISTANT && it.text.isBlank() }
    val groups = visible.groupBy { it.turn }
    val lastTurn = groups.keys.lastOrNull()
    for ((turn, turnMessages) in groups) {
        val finished = !(lastTurnRunning && turn == lastTurn)
        when (mode) {
            FoldMode.WHOLE -> projectWholeTurn(turnMessages, items, finished)
            FoldMode.BODY -> projectBodyPreservingTurn(turnMessages, items, finished)
        }
    }
    return items
}

private fun projectWholeTurn(
    turnMessages: List<ChatMessage>,
    items: MutableList<ChatItem>,
    finished: Boolean,
) {
    // 「露出的正文」和「最终回答」是两件事，必须分开算：
    // 前者决定哪一段不折进组里（否则正文会被藏进折叠条），
    // 后者决定要不要挂底部操作区。进行中的那一轮只满足前者。
    val footerIndex = finalAnswerIndex(turnMessages, finished)
    val displayIndex = if (footerIndex >= 0) {
        footerIndex
    } else {
        turnMessages.indexOfLast { it.isAnswerText() }
    }
    // 有些服务端把 reasoning 放在正文之后发（见 [liftTrailingThoughts]），
    // 落库顺序就是「答完了才想」，显示顺序在这里按语义纠正。
    val ordered = liftTrailingThoughts(turnMessages, displayIndex)
    val answerId = displayIndex.takeIf { it >= 0 }?.let { turnMessages[it].id }
    val footerId = footerIndex.takeIf { it >= 0 }?.let { turnMessages[it].id }
    var stepsEmitted = false
    ordered.forEach { message ->
        when {
            message.role == ChatRole.USER -> items += ChatItem.Single(message)
            message.id == answerId ->
                items += ChatItem.Single(message, finalAnswer = message.id == footerId)
            stepsEmitted -> Unit
            else -> {
                val steps = ordered.filter { it.id != answerId && it.role != ChatRole.USER }
                items += ChatItem.Steps(message.turn, steps)
                stepsEmitted = true
            }
        }
    }
}

private fun projectBodyPreservingTurn(
    turnMessages: List<ChatMessage>,
    items: MutableList<ChatItem>,
    finished: Boolean,
) {
    // 这一轮的最后一段正文才是「最终回答」：底部操作区只给它，中间段落照常显示
    // 但不挂分隔线与复制入口，否则一条回答被切成好几截。
    val finalIndex = finalAnswerIndex(turnMessages, finished)
    val lastAnswer = if (finalIndex >= 0) finalIndex else turnMessages.indexOfLast { it.isAnswerText() }
    val ordered = liftTrailingThoughts(turnMessages, lastAnswer)
    val finalId = finalIndex.takeIf { it >= 0 }?.let { turnMessages[it].id }
    var buffer = mutableListOf<ChatMessage>()
    var ordinal = 0
    fun flush() {
        if (buffer.isEmpty()) return
        items += ChatItem.Steps(turnMessages.first().turn, buffer.toList(), ordinal++)
        buffer = mutableListOf()
    }
    ordered.forEach { message ->
        when (message.role) {
            // 用户消息与正文都要露出来；正文之前的思考/工具先结算成一条折叠条。
            ChatRole.USER -> {
                flush()
                items += ChatItem.Single(message)
            }
            ChatRole.ASSISTANT -> if (message.interim) {
                // 过程性正文（调工具前说的那半段）不是结论：它跟着步骤走。
                // 「正文都露出来」说的是模型正式说的话，不是干活途中的自言自语。
                buffer += message
            } else {
                flush()
                items += ChatItem.Single(message, finalAnswer = message.id == finalId)
            }
            ChatRole.THOUGHT, ChatRole.TOOL -> buffer += message
        }
    }
    flush()
}

/**
 * 把「拖在正文后面的思考」挪到这段正文之前。
 *
 * 正常顺序是「先想、再答」，但 Responses 协议下 reasoning 事件何时发由服务端决定：
 * 有些实现（以及一部分中转）把 reasoning delta 放在文本 delta 之后统一发。
 * 数据层按到达顺序落库，界面上就成了「回答已经写完，思考才转出来」——
 * 折叠条跑到最终回答**下面**，看起来像是下一轮的步骤，而这一轮的过程凭空消失了。
 *
 * 只挪思考、不挪工具：工具调用的顺序就是执行顺序，挪了会让时间轴说谎；
 * 而思考的位置只表达「答之前想了什么」，前置是它本来的语义。
 * 只改显示，不动落库数据。
 */
private fun liftTrailingThoughts(list: List<ChatMessage>, answerIndex: Int): List<ChatMessage> {
    if (answerIndex < 0 || answerIndex >= list.lastIndex) return list
    val tail = list.subList(answerIndex + 1, list.size)
    val thoughts = tail.filter { it.role == ChatRole.THOUGHT }
    if (thoughts.isEmpty()) return list
    return buildList {
        addAll(list.subList(0, answerIndex))
        addAll(thoughts)
        add(list[answerIndex])
        tail.filterTo(this) { it.role != ChatRole.THOUGHT }
    }
}

/** 这是一段要露出来的正文（不是失败留痕）。流式中的也算，用户要看着它长出来。 */
private fun ChatMessage.isAnswerText(): Boolean =
    role == ChatRole.ASSISTANT && text.isNotBlank() && !failed && !interim

/**
 * 这一轮里哪一条才是「最终回答」，没有则返回 -1。
 *
 * 三个条件缺一不可：
 * 1. **这一轮已经结束**——进行中的那一轮最后一段正文只是过程叙述，
 *    给它挂「复制全部」，用户复制到的是半截话（见 [projectTimeline] 的说明）；
 * 2. **它是这一轮的最后一个条目**——后面还跟着工具调用，说明模型当时还在干活，
 *    这句话不是结论；整轮以工具调用收尾（失败 / 被中断）时也不该有复制入口；
 * 3. **它不是流式、不是失败留痕**——流式期间正文每个分片都在重排，
 *    操作区会跟着上下跳；失败留痕是错误提示，不是模型说的话。
 */
private fun finalAnswerIndex(turnMessages: List<ChatMessage>, finished: Boolean): Int {
    if (!finished) return -1
    // 尾部拖着的思考不算「最后一个条目」：它既不是回答，也不代表模型还在干活。
    // 有些服务端（Responses 的一部分实现 / 中转）把 reasoning 事件放在文本之后发，
    // 用 last() 判断会让这一轮白白丢掉最终回答——正文下面既没有分隔线也没有复制入口。
    val index = turnMessages.indexOfLast { it.role != ChatRole.THOUGHT }
    if (index < 0) return -1
    val last = turnMessages[index]
    if (last.role != ChatRole.ASSISTANT) return -1
    if (last.failed || last.streaming || last.text.isBlank() || last.interim) return -1
    return index
}

/**
 * 时间线的可视窗口。
 *
 * 长会话一次性铺开几千条消息，Compose 首次布局就要测量全部项，打开会话会明显
 * 卡顿。这里按「轮」截取尾部窗口：默认只渲染最近若干轮，往上按需展开——
 * 对用户来说等价于「不一次性加载所有消息」。
 */
data class TimelineWindow(
    val items: List<ChatItem>,
    /** 被挡在上面的轮数。 */
    val hiddenTurns: Int,
    /** 被挡在上面的消息条数（含步骤）。 */
    val hiddenMessages: Int
) {
    val hasMore: Boolean get() = hiddenTurns > 0
}

/**
 * 取时间线尾部窗口。[turns] <= 0 表示全部渲染。
 *
 * 先在消息层面裁剪再投影：一轮的步骤组必须完整，按条裁剪会把折叠组切碎。
 */
fun windowTimeline(
    messages: List<ChatMessage>,
    turns: Int,
    mode: FoldMode = FoldMode.WHOLE,
    lastTurnRunning: Boolean = false,
): TimelineWindow {
    if (messages.isEmpty()) return TimelineWindow(emptyList(), 0, 0)
    val visible = messages.filterNot { it.role == ChatRole.ASSISTANT && it.text.isBlank() }
    val order = visible.map { it.turn }.distinct()
    if (turns <= 0 || order.size <= turns) {
        return TimelineWindow(projectTimeline(visible, mode, lastTurnRunning), 0, 0)
    }
    val keepFrom = order[order.size - turns]
    val head = visible.filter { it.turn < keepFrom }
    val tail = visible.filter { it.turn >= keepFrom }
    return TimelineWindow(
        items = projectTimeline(tail, mode, lastTurnRunning),
        hiddenTurns = order.count { it < keepFrom },
        hiddenMessages = head.size
    )
}

/** 展开态一次最多铺多少条明细。 */
const val STEPS_PAGE_SIZE = 24

/** 展开态的分页结果：[rows] 是这一屏要铺的明细，[hidden] 是被压在上面的条数。 */
data class StepsPage(val rows: List<ChatMessage>, val hidden: Int) {
    val hasMore: Boolean get() = hidden > 0
}

/**
 * 折叠组展开时按页取尾部。
 *
 * 一轮长任务能攒上百步（读一个文件、跑一条命令都各算一步）。LazyColumn 的单个 item
 * 里没有懒加载，全量铺开等于一次性组合几十上百个卡片，首帧测量必然掉一帧；
 * 先铺最近的一页，更早的压进顶部一行里按需补出来。
 */
fun pageSteps(
    steps: List<ChatMessage>,
    showAll: Boolean,
    size: Int = STEPS_PAGE_SIZE
): StepsPage =
    if (showAll || size <= 0 || steps.size <= size) {
        StepsPage(steps, 0)
    } else {
        StepsPage(steps.subList(steps.size - size, steps.size), steps.size - size)
    }

/** 摘要行文案，例如「5 个步骤 · 3 次工具调用（读 2 · 运行 1） · 2 段思考」。 */
fun stepsSummary(steps: List<ChatMessage>): String {
    if (steps.isEmpty()) return "过程"
    val tools = steps.count { it.role == ChatRole.TOOL }
    val thoughts = steps.count { it.role == ChatRole.THOUGHT }
    val notes = steps.count { it.role == ChatRole.ASSISTANT }
    // 折叠状态下看不到组内的工具行，摘要里带上类别才知道这轮干了什么（读文件？跑命令？）。
    // 按数量降序、最多列三类，再多就只留个数——摘要行只有一行，不能自己变成正文。
    val kinds = steps.asSequence()
        .filter { it.role == ChatRole.TOOL }
        .map { toolKindOf(it.text.lineSequence().firstOrNull().orEmpty()) }
        .filter { it != ToolKind.OTHER }
        .groupingBy { it }
        .eachCount()
        .entries
        .sortedByDescending { it.value }
        .take(3)
        .joinToString(" · ") { "${it.key.short} ${it.value}" }
    val parts = buildList {
        add("${steps.size} 个步骤")
        if (tools > 0) add(if (kinds.isBlank()) "$tools 次工具调用" else "$tools 次工具调用（$kinds）")
        if (thoughts > 0) add("$thoughts 段思考")
        if (notes > 0) add("$notes 段过程说明")
    }
    return parts.joinToString(" · ")
}

/** 组内是否有还在跑的工具调用——摘要行据此显示转圈而不是静态图标。 */
fun stepsRunning(steps: List<ChatMessage>): Boolean =
    steps.any { it.role == ChatRole.TOOL && it.toolState == ToolState.RUNNING }

/** 组内是否有失败的工具调用——摘要行据此把颜色改成错误色，避免失败被折叠藏起来。 */
fun stepsFailed(steps: List<ChatMessage>): Boolean =
    steps.any { it.role == ChatRole.TOOL && it.toolState == ToolState.FAILED }
