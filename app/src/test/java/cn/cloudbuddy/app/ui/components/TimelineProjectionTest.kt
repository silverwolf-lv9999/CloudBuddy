package cn.cloudbuddy.app.ui.components

import cn.cloudbuddy.app.data.model.ChatMessage
import cn.cloudbuddy.app.data.model.ChatRole
import cn.cloudbuddy.app.data.agent.FoldMode
import cn.cloudbuddy.app.data.model.ToolState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 折叠的是「中间步骤」，不是正文：
 * 投影后只剩用户提问 + 本轮最终回答，其余合并进一个可展开的组。
 */
class TimelineProjectionTest {

    private fun msg(
        id: String,
        role: ChatRole,
        text: String = "x",
        turn: Int = 0,
        toolState: ToolState = ToolState.NONE,
        streaming: Boolean = false
    ) = ChatMessage(id, role, text, toolState, streaming, turn)

    @Test
    fun `user and final answer stay visible while steps are grouped`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "帮我做个页面", turn = 0),
            msg("t0", ChatRole.THOUGHT, "先看目录", turn = 0),
            msg("c0", ChatRole.TOOL, "Read", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "中间说明", turn = 0),
            msg("a1", ChatRole.ASSISTANT, "这是最终回答", turn = 0)
        )

        val items = projectTimeline(messages)

        assertEquals(3, items.size)
        assertTrue(items[0] is ChatItem.Single)
        assertEquals("u0", (items[0] as ChatItem.Single).message.id)

        val steps = items[1] as ChatItem.Steps
        assertEquals(listOf("t0", "c0", "a0"), steps.steps.map { it.id })

        assertTrue(items[2] is ChatItem.Single)
        assertEquals("a1", (items[2] as ChatItem.Single).message.id)
    }

    @Test
    fun `each turn is grouped on its own`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "第一个问题", turn = 0),
            msg("c0", ChatRole.TOOL, "Bash", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "第一个回答", turn = 0),
            msg("u1", ChatRole.USER, "第二个问题", turn = 1),
            msg("c1", ChatRole.TOOL, "Read", turn = 1),
            msg("a1", ChatRole.ASSISTANT, "第二个回答", turn = 1)
        )

        val items = projectTimeline(messages)

        assertEquals(6, items.size)
        assertEquals(
            listOf("msg:u0", "steps:0", "msg:a0", "msg:u1", "steps:1", "msg:a1"),
            items.map { it.key }
        )
        assertEquals(
            listOf("c0"),
            (items[1] as ChatItem.Steps).steps.map { it.id }
        )
        assertEquals(
            listOf("c1"),
            (items[4] as ChatItem.Steps).steps.map { it.id }
        )
    }

    @Test
    fun `turn without a final answer is all steps`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "开始", turn = 0),
            msg("t0", ChatRole.THOUGHT, "思考中", turn = 0),
            msg("c0", ChatRole.TOOL, "Bash", turn = 0, toolState = ToolState.RUNNING)
        )

        val items = projectTimeline(messages)

        assertEquals(2, items.size)
        assertTrue(items[0] is ChatItem.Single)
        val steps = items[1] as ChatItem.Steps
        assertEquals(listOf("t0", "c0"), steps.steps.map { it.id })
        assertTrue(stepsRunning(steps.steps))
    }

    @Test
    fun `streaming answer is shown standalone while it grows`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "写点东西", turn = 0),
            msg("c0", ChatRole.TOOL, "Write", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "正在输出", turn = 0, streaming = true)
        )

        val items = projectTimeline(messages)

        assertTrue(items.last() is ChatItem.Single)
        assertEquals("a0", (items.last() as ChatItem.Single).message.id)
    }

    @Test
    fun `user message is never swallowed by a step group`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "一", turn = 0),
            msg("u1", ChatRole.USER, "二", turn = 0)
        )

        val items = projectTimeline(messages)

        assertEquals(2, items.size)
        assertTrue(items.all { it is ChatItem.Single })
    }

    @Test
    fun `blank assistant text does not count as the final answer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "问题", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "真的回答", turn = 0),
            msg("a1", ChatRole.ASSISTANT, "   ", turn = 0)
        )

        val items = projectTimeline(messages)

        // 空白消息既不占位，也不该把真正的回答挤进步骤组。
        assertEquals(2, items.size)
        assertTrue(items.last() is ChatItem.Single)
        assertEquals("a0", (items.last() as ChatItem.Single).message.id)
    }

    @Test
    fun `summary counts tools thoughts and notes`() {
        val steps = listOf(
            msg("t0", ChatRole.THOUGHT, turn = 0),
            msg("c0", ChatRole.TOOL, turn = 0),
            msg("c1", ChatRole.TOOL, turn = 0),
            msg("a0", ChatRole.ASSISTANT, turn = 0)
        )
        assertEquals("4 个步骤 · 2 次工具调用 · 1 段思考 · 1 段过程说明", stepsSummary(steps))
    }

    @Test
    fun `failed tool is surfaced even when collapsed`() {
        val steps = listOf(msg("c0", ChatRole.TOOL, turn = 0, toolState = ToolState.FAILED))
        assertTrue(stepsFailed(steps))
        assertEquals("1 个步骤 · 1 次工具调用", stepsSummary(steps))
    }

    /**
     * 折叠状态下组内工具行不可见，摘要必须自己说清「这轮读了什么、跑了什么」。
     * 认不出类别的（标题是文件名之类）只计入总数，不进括号，免得摘要里出现「工具 2」。
     */
    @Test
    fun `整轮折叠只有最终回答带底栏标记`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "问题", turn = 0),
            msg("c0", ChatRole.TOOL, "读取文件 a.txt", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "过程中说一句", turn = 0),
            msg("a1", ChatRole.ASSISTANT, "最终回答", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.WHOLE)
        val singles = items.filterIsInstance<ChatItem.Single>()

        // 过程中的段落进了折叠组，只有最后那条正文是独立项且带标记
        assertTrue(singles.none { it.message.id == "a0" })
        assertEquals(listOf("a1"), singles.filter { it.finalAnswer }.map { it.message.id })
        // 用户提问永远不铺底栏
        assertTrue(singles.first { it.message.role == ChatRole.USER }.finalAnswer.not())
    }

    @Test
    fun `只折过程时中间段落独立显示但不带底栏标记`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "问题", turn = 0),
            msg("c0", ChatRole.TOOL, "运行 npm install", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "先装依赖", turn = 0),
            msg("c1", ChatRole.TOOL, "运行 npm test", turn = 0),
            msg("a1", ChatRole.ASSISTANT, "都通过了", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.BODY)
        val singles = items.filterIsInstance<ChatItem.Single>()

        // 两段正文都露出来（这是 BODY 模式的意义），但只有最后一段挂底栏
        assertEquals(listOf("u0", "a0", "a1"), singles.map { it.message.id })
        assertEquals(listOf("a1"), singles.filter { it.finalAnswer }.map { it.message.id })
    }

    @Test
    fun `summary names tool kinds by their titles`() {
        val steps = listOf(
            msg("t0", ChatRole.THOUGHT, "想了想", turn = 0),
            msg("c0", ChatRole.TOOL, "读取文件 config.json", turn = 0),
            msg("c1", ChatRole.TOOL, "运行 npm install", turn = 0),
            msg("c2", ChatRole.TOOL, "读取文件 README.md", turn = 0),
            msg("c3", ChatRole.TOOL, "report.md", turn = 0)
        )
        assertEquals(
            "5 个步骤 · 4 次工具调用（读 2 · 运行 1） · 1 段思考",
            stepsSummary(steps)
        )
    }

    @Test
    fun `empty input projects to empty list`() {
        assertTrue(projectTimeline(emptyList()).isEmpty())
    }

    // ---------- 只折思考与工具（FoldMode.BODY） ----------

    @Test
    fun `body mode keeps every paragraph and folds only thoughts and tools`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "帮我做个页面", turn = 0),
            msg("t0", ChatRole.THOUGHT, "先看目录", turn = 0),
            msg("c0", ChatRole.TOOL, "Read", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "正文1", turn = 0),
            msg("t1", ChatRole.THOUGHT, "再改样式", turn = 0),
            msg("c1", ChatRole.TOOL, "Write", turn = 0, toolState = ToolState.DONE),
            msg("a1", ChatRole.ASSISTANT, "正文2", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.BODY)

        // 顺序：提问 → 折叠条 → 正文1 → 折叠条 → 正文2
        assertEquals(5, items.size)
        assertEquals(listOf("msg:u0", "steps:0", "msg:a0", "steps:0:1", "msg:a1"), items.map { it.key })
        val singles = items.filterIsInstance<ChatItem.Single>().map { it.message.id }
        assertEquals(listOf("u0", "a0", "a1"), singles)
        val groups = items.filterIsInstance<ChatItem.Steps>()
        assertEquals(2, groups.size)
        assertEquals(listOf("t0", "c0"), groups[0].steps.map { it.id })
        assertEquals(listOf("t1", "c1"), groups[1].steps.map { it.id })
    }

    @Test
    fun `body mode keeps consecutive paragraphs separate with no step between`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "讲讲思路", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "第一段", turn = 0),
            msg("a1", ChatRole.ASSISTANT, "第二段", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.BODY)

        assertEquals(listOf("msg:u0", "msg:a0", "msg:a1"), items.map { it.key })
        assertTrue(items.none { it is ChatItem.Steps })
    }

    @Test
    fun `body mode still folds a trailing run without final answer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "跑一下", turn = 0),
            msg("t0", ChatRole.THOUGHT, "在想", turn = 0),
            msg("c0", ChatRole.TOOL, "Bash", turn = 0, toolState = ToolState.RUNNING)
        )

        val items = projectTimeline(messages, FoldMode.BODY)

        assertEquals(listOf("msg:u0", "steps:0"), items.map { it.key })
        val group = items.last() as ChatItem.Steps
        assertTrue(stepsRunning(group.steps))
    }

    @Test
    fun `whole mode collapses the same turn into a single group`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "帮我做个页面", turn = 0),
            msg("t0", ChatRole.THOUGHT, "先看目录", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "正文1", turn = 0),
            msg("t1", ChatRole.THOUGHT, "再改样式", turn = 0),
            msg("a1", ChatRole.ASSISTANT, "正文2", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.WHOLE)

        // 整轮折叠：中间那段正文也被收进折叠条，只剩最后一条回答。
        assertEquals(listOf("msg:u0", "steps:0", "msg:a1"), items.map { it.key })
        assertEquals(3, (items[1] as ChatItem.Steps).steps.size)
    }

    // ---------- 长会话开窗 ----------

    /** 三轮对话，每轮三条消息（提问 + 工具 + 回答）。 */
    private fun threeTurns(): List<ChatMessage> = (0..2).flatMap { turn ->
        listOf(
            msg("u$turn", ChatRole.USER, "问题$turn", turn = turn),
            msg("c$turn", ChatRole.TOOL, "Tool$turn", turn = turn, toolState = ToolState.DONE),
            msg("a$turn", ChatRole.ASSISTANT, "回答$turn", turn = turn)
        )
    }

    @Test
    fun `window keeps only the last turns`() {
        val window = windowTimeline(threeTurns(), turns = 2)

        assertEquals(1, window.hiddenTurns)
        assertEquals(3, window.hiddenMessages)
        assertTrue(window.hasMore)
        assertEquals(listOf("msg:u1", "steps:1", "msg:a1", "msg:u2", "steps:2", "msg:a2"),
            window.items.map { it.key })
    }

    @Test
    fun `window never splits a step group`() {
        val window = windowTimeline(threeTurns(), turns = 1)

        val steps = window.items.filterIsInstance<ChatItem.Steps>()
        assertEquals(listOf(2), steps.map { it.turn })
        assertEquals(listOf("c2"), steps.single().steps.map { it.id })
    }

    @Test
    fun `zero turns means everything stays visible`() {
        val window = windowTimeline(threeTurns(), turns = 0)

        assertEquals(0, window.hiddenTurns)
        assertEquals(0, window.hiddenMessages)
        assertTrue(!window.hasMore)
        assertEquals(9, window.items.size)
    }

    @Test
    fun `short conversation is not windowed`() {
        val window = windowTimeline(threeTurns(), turns = 50)

        assertEquals(0, window.hiddenTurns)
        assertEquals(9, window.items.size)
    }

    @Test
    fun `blank assistant frames do not count as hidden messages`() {
        val messages = threeTurns() + msg("blank", ChatRole.ASSISTANT, " ", turn = 2)
        val window = windowTimeline(messages, turns = 2)

        // 空白分片本来就不渲染，也不该被算进「还有 N 条未加载」。
        assertEquals(3, window.hiddenMessages)
    }

    @Test
    fun `steps page keeps the tail and reports what is hidden`() {
        val steps = (0 until 30).map { msg("t$it", ChatRole.TOOL, "Read $it", toolState = ToolState.DONE) }

        val page = pageSteps(steps, showAll = false, size = 24)

        assertEquals(24, page.rows.size)
        assertEquals(6, page.hidden)
        assertTrue(page.hasMore)
        // 铺的是最近的一页：最新的那条必须在，最旧的那条被压住。
        assertEquals("t29", page.rows.last().id)
        assertEquals("t6", page.rows.first().id)
    }

    @Test
    fun `short steps list is not paged`() {
        val steps = (0 until 5).map { msg("t$it", ChatRole.TOOL, "Read $it", toolState = ToolState.DONE) }

        val page = pageSteps(steps, showAll = false, size = 24)

        assertEquals(5, page.rows.size)
        assertEquals(0, page.hidden)
        assertTrue(!page.hasMore)
    }

    @Test
    fun `asking for all steps drops the page boundary`() {
        val steps = (0 until 30).map { msg("t$it", ChatRole.TOOL, "Read $it", toolState = ToolState.DONE) }

        val page = pageSteps(steps, showAll = true, size = 24)

        assertEquals(30, page.rows.size)
        assertEquals(0, page.hidden)
    }

    // ---------- 底栏只属于「这一轮已经结束的最终回答」 ----------

    /** 截图里那一幕：过程叙述后面紧跟工具调用，中间不许出现分隔线和「复制全部」。 */
    @Test
    fun `running turn does not mark its mid prose as final answer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "重试一下", turn = 0),
            msg("c0", ChatRole.TOOL, "运行 curl", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "用 502 重试后成功。同时我先查找当前本地 agent 框架的代码：", turn = 0),
            msg("c1", ChatRole.TOOL, "搜索 LocalAgent", turn = 0, toolState = ToolState.RUNNING)
        )

        val items = projectTimeline(messages, FoldMode.BODY, lastTurnRunning = true)
        val singles = items.filterIsInstance<ChatItem.Single>()

        // 正文照常露出来（用户正在读它），只是不挂底栏
        assertEquals(listOf("u0", "a0"), singles.map { it.message.id })
        assertTrue("进行中的轮次不该有最终回答", singles.none { it.finalAnswer })
    }

    @Test
    fun `same messages get a final answer once the turn is over`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "跑一下", turn = 0),
            msg("c0", ChatRole.TOOL, "运行测试", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "都通过了", turn = 0)
        )

        val running = projectTimeline(messages, FoldMode.BODY, lastTurnRunning = true)
        assertTrue(running.filterIsInstance<ChatItem.Single>().none { it.finalAnswer })

        // 云端报完成后重算，同一批消息才挂上底栏
        val done = projectTimeline(messages, FoldMode.BODY, lastTurnRunning = false)
        assertEquals(
            listOf("a0"),
            done.filterIsInstance<ChatItem.Single>().filter { it.finalAnswer }.map { it.message.id }
        )
    }

    /** 整轮折叠下，进行中那一轮的最后一段正文仍要露出来（否则被折进组里看不见），只是不带底栏。 */
    @Test
    fun `whole mode keeps the streaming paragraph visible without footer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "写个总结", turn = 0),
            msg("t0", ChatRole.THOUGHT, "先想", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "正在写的正文", turn = 0, streaming = true)
        )

        val items = projectTimeline(messages, FoldMode.WHOLE, lastTurnRunning = true)
        val singles = items.filterIsInstance<ChatItem.Single>()

        assertEquals(listOf("u0", "a0"), singles.map { it.message.id })
        assertTrue(singles.none { it.finalAnswer })
        assertEquals(1, (items.filterIsInstance<ChatItem.Steps>().single()).steps.size)
    }

    /** 整轮以工具调用收尾（失败 / 被中断）：没有最终回答，也就没有复制入口。 */
    @Test
    fun `turn ending with a tool call has no final answer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "部署", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "我先看一下配置", turn = 0),
            msg("c0", ChatRole.TOOL, "运行 deploy.sh", turn = 0, toolState = ToolState.FAILED)
        )

        for (mode in listOf(FoldMode.WHOLE, FoldMode.BODY)) {
            val items = projectTimeline(messages, mode)
            val singles = items.filterIsInstance<ChatItem.Single>()
            assertTrue("$mode 下不该有最终回答", singles.none { it.finalAnswer })
            // 正文不能被折进组里看不见
            assertTrue("$mode 下正文应仍然露出", singles.any { it.message.id == "a0" })
        }
    }

    /** 流式中的正文不铺底栏：每个分片都在重排，操作区会跟着上下跳。 */
    @Test
    fun `streaming paragraph never gets a footer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "继续", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "正在输出", turn = 0, streaming = true)
        )

        val items = projectTimeline(messages, FoldMode.BODY)
        assertTrue(items.filterIsInstance<ChatItem.Single>().none { it.finalAnswer })
    }

    /** 只有最后一轮在跑时，前面已完成的轮次照样保留自己的最终回答。 */
    @Test
    fun `earlier finished turns keep their footer while the last one runs`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "第一问", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "第一答", turn = 0),
            msg("u1", ChatRole.USER, "第二问", turn = 1),
            msg("c1", ChatRole.TOOL, "运行命令", turn = 1, toolState = ToolState.RUNNING)
        )

        val items = projectTimeline(messages, FoldMode.BODY, lastTurnRunning = true)
        val finals = items.filterIsInstance<ChatItem.Single>().filter { it.finalAnswer }

        assertEquals(listOf("a0"), finals.map { it.message.id })
    }
    /**
     * 顺序就是数据：服务端把 reasoning 放在文本之后发，思考就显示在回答之后。
     *
     * 曾经这里会把这条思考提到回答上方，好让它看起来像「先想、再答」。那是显示层
     * 对位置的**推断**，而消息流里只有到达顺序、没有「这条思考属于哪一步」——
     * 推断落到「正文 → 思考 → 工具」这种材料上，就把下一步的推理搬到了上一句正文
     * 之前（1.7.4）。现在一律不搬：真实顺序是什么样，界面就是什么样。
     */
    @Test
    fun `thought arriving after the answer stays after it`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "测试", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "收到，测试正常。", turn = 0),
            msg("t0", ChatRole.THOUGHT, "先检查一下环境", turn = 0)
        )

        for (mode in listOf(FoldMode.WHOLE, FoldMode.BODY)) {
            val items = projectTimeline(messages, mode)
            val singleAt = items.indexOfFirst { it is ChatItem.Single && it.message.id == "a0" }
            val stepsAt = items.indexOfFirst { it is ChatItem.Steps }
            assertTrue("$mode 下应当有折叠条", stepsAt >= 0)
            assertTrue("$mode 下折叠条应在回答之后，实际 $items", stepsAt > singleAt)
            assertEquals("a0", (items[singleAt] as ChatItem.Single).message.id)
            // 最终回答的判定不受尾部思考影响：它后面没有工具，这轮就是答完了。
            assertTrue("$mode 下回答仍是最终回答", (items[singleAt] as ChatItem.Single).finalAnswer)
            assertEquals(
                listOf("t0"),
                (items[stepsAt] as ChatItem.Steps).steps.map { it.id }
            )
        }
    }

    /**
     * 工具调用与它后面那段思考都留在正文之后——这就是真实发生的顺序。
     *
     * 早先这里会把尾部思考无条件提到正文上方，于是「正文 → 工具 → 下一步的思考」
     * 被显示成「思考 → 正文 → 工具」：点开那段思考，里面讲的是接下来要跑的命令，
     * 位置却在这句正文之前（1.7.4）。现在显示层不做任何移动。
     */
    @Test
    fun `tool calls keep their place after the answer`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "部署", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "我先看一下", turn = 0),
            msg("c0", ChatRole.TOOL, "运行命令", turn = 0, toolState = ToolState.DONE),
            msg("t0", ChatRole.THOUGHT, "想一下", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.BODY)
        val ids = items.map { item ->
            when (item) {
                is ChatItem.Single -> item.message.id
                is ChatItem.Steps -> item.steps.map { it.id }.joinToString(",")
            }
        }
        // 思考与工具留在正文之后，顺序都是它们真实发生的顺序
        assertEquals(listOf("u0", "a0", "c0,t0"), ids)
    }

    /**
     * 正文后面紧跟「下一步」的思考与工具：三者保持真实顺序。
     *
     * 服务端把 reasoning 放在 content 之后发，所以落库顺序是
     * 「工具 → 正文 → 思考 → 工具」。这段思考是为最后那次调用而想的，
     * 显示顺序必须原样是「正文 → 思考 → 工具」。
     */
    @Test
    fun `正文后面那一步的思考留在正文下方`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "装环境", turn = 0),
            msg("c0", ChatRole.TOOL, "运行命令 · time curl", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "网络情况：镜像可用，开始装 SDK", turn = 0),
            msg("t0", ChatRole.THOUGHT, "接着量一下下载延迟", turn = 0),
            msg("c1", ChatRole.TOOL, "运行命令 · time curl", turn = 0, toolState = ToolState.RUNNING),
        )

        val items = projectTimeline(messages, FoldMode.BODY)
        val ids = items.map { item ->
            when (item) {
                is ChatItem.Single -> item.message.id
                is ChatItem.Steps -> item.steps.map { it.id }.joinToString(",")
            }
        }
        assertEquals(listOf("u0", "c0", "a0", "t0,c1"), ids)
    }

    /**
     * 正文已经不止一段时，尾部那段思考留在原地。
     *
     * 它讲的是**接下来要干什么**，位置紧跟着它前面那句正文。
     * 早先「思考晚到要上提」的规则在这里会把下一步的想法搬到上一句正文之前。
     */
    @Test
    fun `多段正文之后的思考留在原地`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "装环境", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "我先看看网络", turn = 0),
            msg("c0", ChatRole.TOOL, "运行命令 · curl", turn = 0, toolState = ToolState.DONE),
            msg("a1", ChatRole.ASSISTANT, "网络情况：镜像可用，开始装 SDK", turn = 0),
            msg("t0", ChatRole.THOUGHT, "接着量一下下载延迟", turn = 0),
        )

        val items = projectTimeline(messages, FoldMode.BODY)
        val ids = items.map { item ->
            when (item) {
                is ChatItem.Single -> item.message.id
                is ChatItem.Steps -> item.steps.map { it.id }.joinToString(",")
            }
        }
        assertEquals(listOf("u0", "a0", "c0", "a1", "t0"), ids)
    }

    /** 整轮折叠只折过程、不排顺序：组内是真实发生顺序，组落在它第一个成员的位置。 */
    @Test
    fun `整轮折叠时组内顺序保持真实发生顺序`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "装环境", turn = 0),
            msg("c0", ChatRole.TOOL, "运行命令 · time curl", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "网络情况：镜像可用，开始装 SDK", turn = 0),
            msg("t0", ChatRole.THOUGHT, "接着量一下下载延迟", turn = 0),
            msg("c1", ChatRole.TOOL, "运行命令 · time curl", turn = 0, toolState = ToolState.RUNNING),
        )

        val items = projectTimeline(messages, FoldMode.WHOLE)
        val steps = items.filterIsInstance<ChatItem.Steps>().single()
        assertEquals(listOf("c0", "t0", "c1"), steps.steps.map { it.id })
        val single = items.filterIsInstance<ChatItem.Single>().last()
        assertEquals("a0", single.message.id)
    }

    /**
     * 云端会话的典型材料：中间几句过渡正文，最后一段才是结论。
     *
     * 实时态与结束态必须给同一套分组。旧实现在实时态把 displayIndex 落在中间那段
     * 正文上，于是「正文之后的思考」被提到它上方、并进了上一组；结束时最后一段正文
     * 成了 displayIndex，那段思考才回到原位——用户看到的就是「输出时错位、
     * 任务结束恢复正常」。云端与自定义 API 共用这个投影，所以两边一起中招。
     */
    @Test
    fun `云端会话结束前后分组一致`() {
        val running = listOf(
            msg("u0", ChatRole.USER, "装环境", turn = 0),
            msg("c0", ChatRole.TOOL, "读取文件 · build.gradle", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "先看依赖，然后装 SDK", turn = 0),
            msg("t0", ChatRole.THOUGHT, "接下来量下载延迟", turn = 0),
            msg("c1", ChatRole.TOOL, "运行命令 · curl", turn = 0, toolState = ToolState.RUNNING),
        )
        val done = running + msg("a1", ChatRole.ASSISTANT, "环境装好了", turn = 0)

        fun ids(items: List<ChatItem>) = items.map { item ->
            when (item) {
                is ChatItem.Single -> item.message.id
                is ChatItem.Steps -> item.steps.map { it.id }.joinToString(",")
            }
        }

        // 实时：正文之后的思考留在正文下方，与它要触发的工具同组
        assertEquals(
            listOf("u0", "c0", "a0", "t0,c1"),
            ids(projectTimeline(running, FoldMode.BODY))
        )
        // 结束：最后一段正文才是结论，中间的分组一个都不能变
        assertEquals(
            listOf("u0", "c0", "a0", "t0,c1", "a1"),
            ids(projectTimeline(done, FoldMode.BODY))
        )
    }

    /**
     * 一轮以失败收尾时，那句错误说明必须露出来。
     *
     * 它不满足 `isAnswerText`（failed），早先只能靠「最后一段正文」兜底；
     * 而「模型连不上」这种轮次里根本没有正文，整轮就被折进「N 个步骤」——
     * 用户当场什么都看不到，退出再进来它又独立成一条，看着像消息迟到。
     */
    @Test
    fun `整轮以失败收尾时错误说明不折进步骤里`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "跑一下", turn = 0),
            msg("c0", ChatRole.TOOL, "执行命令", turn = 0, toolState = ToolState.FAILED),
            ChatMessage(
                id = "e0",
                role = ChatRole.ASSISTANT,
                text = "调用自定义模型失败：401",
                turn = 0,
                failed = true
            )
        )

        val items = projectTimeline(messages, FoldMode.WHOLE)
        val singles = items.filterIsInstance<ChatItem.Single>()

        assertEquals(listOf("u0", "e0"), singles.map { it.message.id })
        // 出现归出现，但它不是模型说的话，不挂「复制全部」。
        assertTrue(singles.none { it.finalAnswer })
    }

    /** 有正常正文时仍以正文为准：失败留痕留在步骤组里，不抢最终回答的位置。 */
    @Test
    fun `有正文时失败留痕不抢最终回答`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "跑一下", turn = 0),
            msg("a0", ChatRole.ASSISTANT, "我先看一眼目录", turn = 0),
            ChatMessage(id = "e0", role = ChatRole.ASSISTANT, text = "调用失败", turn = 0, failed = true)
        )

        val items = projectTimeline(messages, FoldMode.WHOLE)
        val singles = items.filterIsInstance<ChatItem.Single>()

        assertEquals(listOf("u0", "a0"), singles.map { it.message.id })
    }

    /**
     * 压缩摘要不是「步骤」，整轮折叠时也得摆在外面。
     *
     * 它是一整段历史的概括：折进「N 个步骤」里，用户看到的就是「压缩中消失了、
     * 列表里什么也没多」，而退出重进又冒出来一条。
     */
    @Test
    fun `压缩摘要整轮折叠时也单独露出`() {
        val messages = listOf(
            msg("u0", ChatRole.USER, "继续", turn = 0),
            ChatMessage(
                id = "s0",
                role = ChatRole.ASSISTANT,
                text = "前几十轮的摘要",
                turn = 0,
                summary = true
            ),
            msg("t0", ChatRole.THOUGHT, "先看目录", turn = 0),
            msg("c0", ChatRole.TOOL, "Read", turn = 0, toolState = ToolState.DONE),
            msg("a0", ChatRole.ASSISTANT, "最终回答", turn = 0)
        )

        val items = projectTimeline(messages, FoldMode.WHOLE)
        val singles = items.filterIsInstance<ChatItem.Single>()
        val steps = items.filterIsInstance<ChatItem.Steps>().single()

        assertEquals(listOf("u0", "s0", "a0"), singles.map { it.message.id })
        // 摘要在组里不能再出现一次
        assertEquals(listOf("t0", "c0"), steps.steps.map { it.id })
    }
}
