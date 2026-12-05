package cn.cloudbuddy.app.ui.components

import androidx.compose.runtime.Immutable
import cn.cloudbuddy.app.data.model.ChatMessage
import cn.cloudbuddy.app.data.model.ChatRole
import cn.cloudbuddy.app.data.agent.FoldMode
import cn.cloudbuddy.app.data.model.ToolState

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
 *
 * **显示顺序一律等于消息顺序**：这里的投影只做「露出还是折叠」的取舍，不移动任何消息。
 * 曾经有过一次例外（把尾部思考提到正文上方），是为了掩盖「服务端把 reasoning 放在
 * 文本之后发」的观感问题；但消息流里只有到达顺序、没有「这条思考属于哪一步」，
 * 一旦要挪就只能靠推断，而推断在流式乱序到达时必然出错：下一步的推理被搬到上一句
 * 正文上方（1.7.4）。现在顺序就是数据本身，不再猜。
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
        // 没有正常正文时退一步，让**失败留痕**露出来：一轮直接报错（模型连不上、
        // 额度用尽、用户中途停掉）时，这句说明是用户唯一能看到的结论，折进
        // 「N 个步骤」里等于什么都没说——重进会话时它反而独立成一条，于是就成了
        // 「当场看不见、退出再进来才出现」。
        val answer = turnMessages.indexOfLast { it.isAnswerText() }
        if (answer >= 0) {
            answer
        } else {
            turnMessages.indexOfLast { it.role == ChatRole.ASSISTANT && it.text.isNotBlank() }
        }
    }
    val answerId = displayIndex.takeIf { it >= 0 }?.let { turnMessages[it].id }
    val footerId = footerIndex.takeIf { it >= 0 }?.let { turnMessages[it].id }
    var stepsEmitted = false
    turnMessages.forEach { message ->
        when {
            message.role == ChatRole.USER -> items += ChatItem.Single(message)
            // 压缩摘要永远单独露出：它是一整段历史的概括，不是「这一步做了什么」，
            // 折进步骤组等于把上下文的状态藏起来——重进会话时它又独立成一条，
            // 于是就成了「当场看不见、退出再进来才出现」。
            message.summary -> items += ChatItem.Single(message)
            message.id == answerId ->
                items += ChatItem.Single(message, finalAnswer = message.id == footerId)
            stepsEmitted -> Unit
            else -> {
                val steps = turnMessages.filter {
                    it.id != answerId && it.role != ChatRole.USER && !it.summary
                }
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
    val finalId = finalIndex.takeIf { it >= 0 }?.let { turnMessages[it].id }
    var buffer = mutableListOf<ChatMessage>()
    var ordinal = 0
    fun flush() {
        if (buffer.isEmpty()) return
        items += ChatItem.Steps(turnMessages.first().turn, buffer.toList(), ordinal++)
        buffer = mutableListOf()
    }
    turnMessages.forEach { message ->
        when (message.role) {
            // 用户消息与正文都要露出来；正文之前的思考/工具先结算成一条折叠条。
            ChatRole.USER, ChatRole.ASSISTANT -> {
                flush()
                items += ChatItem.Single(message, finalAnswer = message.id == finalId)
            }
            ChatRole.THOUGHT, ChatRole.TOOL -> buffer += message
        }
    }
    flush()
}

/** 这是一段要露出来的正文（不是失败留痕）。流式中的也算，用户要看着它长出来。 */
private fun ChatMessage.isAnswerText(): Boolean =
    role == ChatRole.ASSISTANT && text.isNotBlank() && !failed

/**
 * 这一轮里哪一条才是「最终回答」，没有则返回 -1。
 *
 * 判断只依赖**消息顺序本身**，不做任何位置推断：这一轮最后一段正文就是结论，
 * 尾部拖着的思考不改变这个事实——它只说明服务端把 reasoning 事件放在了文本之后，
 * 那是真实顺序，不该被搬走（搬错了就是 1.7.4 那个"下一步的思考跑到上一句正文上方"）。
 *
 * 三个条件缺一不可：
 * 1. **这一轮已经结束**——进行中的那一轮最后一段正文只是过程叙述，
 *    给它挂「复制全部」，用户复制到的是半截话（见 [projectTimeline] 的说明）；
 * 2. **它之后没有工具调用、也没有失败留痕**——后面还有工具说明模型当时在干活，
 *    这句话不是结论；失败留痕说明这轮没跑完（整轮以工具调用 / 失败收尾时也不该有复制入口）；
 * 3. **它不是流式、不是失败留痕、不是摘要**——流式期间正文每个分片都在变，
 *    操作区会跟着上下跳；失败留痕是错误提示，不是模型说的话；摘要长得像回答，
 *    但它是「之前几十轮的概括」，给它挂「复制全部」会把一份摘要当成模型刚说的话复制走。
 */
private fun finalAnswerIndex(turnMessages: List<ChatMessage>, finished: Boolean): Int {
    if (!finished) return -1
    val index = turnMessages.indexOfLast { it.isAnswerText() }
    if (index < 0) return -1
    val answer = turnMessages[index]
    if (answer.streaming || answer.summary) return -1
    val rest = turnMessages.subList(index + 1, turnMessages.size)
    if (rest.any { it.role == ChatRole.TOOL || it.failed }) return -1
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
