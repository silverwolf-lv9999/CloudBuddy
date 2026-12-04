package cn.cloudbuddy.app.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import cn.cloudbuddy.app.data.agent.OutputMeter
import cn.cloudbuddy.app.data.agent.CustomModelConfig
import cn.cloudbuddy.app.data.agent.AgentTurn
import cn.cloudbuddy.app.data.agent.AgentMemory
import cn.cloudbuddy.app.data.agent.SummaryMemory
import cn.cloudbuddy.app.data.agent.TranscriptMemory
import cn.cloudbuddy.app.data.sandbox.SandboxExec
import cn.cloudbuddy.app.data.model.ChatRole

/**
 * 自定义会话的历史落盘时机。
 *
 * 这里锁的是「消息凭空消失」那个 bug：以前只在整轮成功结束时才把
 * 「提问 + 回答」一起写进历史，于是跑长任务（看仓库、装依赖）时用户
 * 退出去再进来，任务还没跑完、磁盘上什么都没有，会话看起来是空的。
 *
 * 现在的约定：
 * 1. 提问在发请求**之前**就落盘，任何中断都不会让它消失；
 * 2. 失败 / 被停止也要留一条记录，标成 error（显示给人看，不回放给模型）；
 * 3. 成功一轮恰好一条提问 + 一条回答，且回放时不会把同一句提问发两遍
 *    （提问已经进历史了，buildPrompt 要把它摘掉再单独追加）。
 */
class SessionAgentPersistenceTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `失败时提问与失败记录都留在历史里`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val memory = FakeMemory()

        val reply = agent(memory).send("帮我看看这个仓库")

        assertTrue("应当把失败原因带给用户", reply.answer.contains("失败"))
        assertEquals(2, memory.saved.size)
        assertTrue(memory.saved[0].fromUser)
        assertEquals("帮我看看这个仓库", memory.saved[0].text)
        assertFalse(memory.saved[1].fromUser)
        assertTrue("失败记录要标记成 error，回放时跳过", memory.saved[1].error)
    }

    @Test
    fun `成功一轮只有一条提问和一条回答`() = runBlocking {
        server.enqueue(answer("看完了，README 一共 120 行"))
        val memory = FakeMemory()

        agent(memory).send("看下 README 多少行")

        assertEquals(2, memory.saved.size)
        assertEquals(listOf(true, false), memory.saved.map { it.fromUser })
        assertEquals("看完了，README 一共 120 行", memory.saved[1].text)
        assertFalse(memory.saved[1].error)
    }

    @Test
    fun `回放时同一句提问不会发两遍`() = runBlocking {
        server.enqueue(answer("第一轮回答"))
        server.enqueue(answer("第二轮回答"))
        val memory = FakeMemory()
        val agent = agent(memory)

        agent.send("第一问")
        agent.send("第二问")

        val first = server.takeRequest().body.readUtf8()
        val second = server.takeRequest().body.readUtf8()
        assertEquals("首轮提问只能出现一次", 1, countOf(first, "第一问"))
        // 第二轮要带上历史，但「第二问」自己也只能出现一次。
        assertEquals(1, countOf(second, "第一问"))
        assertEquals(1, countOf(second, "第二问"))
    }

    @Test
    fun `上层已写过提问时不会再写第二条`() = runBlocking {
        // 仓储在发消息前先落盘（拿不到沙箱也不丢提问），agent 进来又写一次，
        // 这里验证去重：两条同样的 user 会让模型以为用户催了一遍。
        server.enqueue(answer("好的"))
        val memory = FakeMemory()
        memory.save("conv-persist", listOf(AgentTurn(fromUser = true, text = "看下 README")))

        agent(memory).send("看下 README")

        assertEquals(2, memory.saved.size)
        assertEquals(listOf(true, false), memory.saved.map { it.fromUser })
    }

    @Test
    fun `思考会通过回调冒出来，不只有最终答案`() = runBlocking {
        // 这条锁的是「思考强度调成中却什么都看不到」：`reasoning_content` 以流式
        // 增量下发（DeepSeek 及大量中转站的写法），自研引擎要边收边回调。
        server.enqueue(
            sse(
                """{"choices":[{"index":0,"delta":{"role":"assistant","content":"","reasoning_content":"先看目录，"}}]}""",
                """{"choices":[{"index":0,"delta":{"content":"","reasoning_content":"再数 README 的行数"}}]}""",
                """{"choices":[{"index":0,"delta":{"content":"120 行"}}]}""",
                """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            )
        )
        val thoughts = mutableListOf<String>()
        val deltas = mutableListOf<Pair<ChatRole, String>>()
        val memory = FakeMemory()

        val reply = agent(memory, onThought = { thoughts += it }, onDelta = { r, d -> deltas += r to d })
            .send("README 多少行")

        // 思考先逐段增量、收尾定稿一次；回答同样逐段增量。
        assertEquals("先看目录，再数 README 的行数", thoughts.single())
        assertTrue(deltas.contains(ChatRole.THOUGHT to "先看目录，"))
        assertTrue(deltas.contains(ChatRole.ASSISTANT to "120 行"))
        assertEquals("120 行", reply.answer)
        // 思考不该混进落盘的回答里：它是过程，展开折叠条时才看。
        assertEquals(2, memory.saved.size)
        assertEquals("120 行", memory.saved[1].text)
    }


    @Test
    fun `重试时告诉上层上一段正文作废`() = runBlocking {
        // 这条锁的是「同一段话在气泡里出现两遍」：第一次请求流到一半断了，
        // agent 重试，服务端把同一段话从头再说一遍。上层若只按增量追加，
        // 屏幕上就是「半截 + 全文」——用户看到的是模型把话说重复了。
        server.enqueue(MockResponse().setResponseCode(503).setBody("upstream busy"))
        server.enqueue(answer("当前工作区是 /workspace"))

        val restarts = mutableListOf<Pair<ChatRole, Boolean>>()
        val reply = agent(FakeMemory(), onStreamRestart = { r, d -> restarts += r to d })
            .send("看看工作区")

        assertEquals("当前工作区是 /workspace", reply.answer)
        // 第一次正常开段，第二次要作废（覆盖而不是接着写）。
        assertEquals(
            listOf(ChatRole.ASSISTANT to false, ChatRole.ASSISTANT to true),
            restarts,
        )
    }

    @Test
    fun `成功一轮只开一段正文`() = runBlocking {
        server.enqueue(answer("好的"))

        val restarts = mutableListOf<Pair<ChatRole, Boolean>>()
        agent(FakeMemory(), onStreamRestart = { r, d -> restarts += r to d }).send("在吗")

        assertEquals(listOf(ChatRole.ASSISTANT to false), restarts)
    }

    @Test
    fun `压缩摘要一定回放进上下文，不会被当成孤零零的回答裁掉`() = runBlocking {
        // 摘要是一条 assistant 记录，而回放窗口会把开头「不是提问」的消息丢掉
        // （免得模型看到一条没人接的回答）。摘要若不特殊对待就会被裁掉：
        // 压缩白做，模型看到的还是压之前那段残史。
        server.enqueue(answer("接着改"))
        val memory = FakeMemory()
        memory.save(
            "conv-persist",
            listOf(
                AgentTurn(fromUser = false, text = "前面几十轮的要点：README 要改成中英对照", summary = true),
                AgentTurn(fromUser = true, text = "上一问"),
                AgentTurn(fromUser = false, text = "上一答"),
            ),
        )

        agent(memory).send("接着改")

        val body = server.takeRequest().body.readUtf8()
        assertTrue("摘要必须出现在请求体里，实际=$body", body.contains("README 要改成中英对照"))
    }

    @Test
    fun `压缩期间回传「正在压缩」状态，压完清空`() = runBlocking {
        // 压缩是一次同步等模型的请求：那几十秒里界面上什么都没有。
        // 不把状态传上去，用户只能看着一个不动的光标，以为软件卡住了。
        val memory = FakeSummaryMemory()
        memory.save(
            "conv-persist",
            listOf(
                AgentTurn(fromUser = true, text = "把 README 改成中英对照"),
                AgentTurn(fromUser = false, text = "改好了"),
            ),
        )
        val meter = OutputMeter.Memory()
        repeat(100) { meter.bump("conv-persist") }
        server.enqueue(answer("前面几十轮的要点：README 已改成中英对照"))
        server.enqueue(answer("继续改第二章"))

        val notes = mutableListOf<String>()
        agent(memory, meter = meter, onCompacting = { notes += it }).send("继续")

        assertEquals("开始一次、结束一次", 2, notes.size)
        assertTrue("开始那一句要说清在压什么，实际=${notes[0]}", notes[0].contains("正在压缩上下文"))
        assertTrue("整段压缩要说清口径，实际=${notes[0]}", notes[0].contains("整体"))
        assertEquals("压完必须收回，否则界面永远显示「正在压缩」", "", notes[1])
    }

    @Test
    fun `不压缩的普通轮次不会闪出压缩状态`() = runBlocking {
        server.enqueue(answer("好的"))
        val memory = FakeMemory()
        val notes = mutableListOf<String>()

        agent(memory, onCompacting = { notes += it }).send("你好")

        assertTrue("没压就不该出现这一行，实际=$notes", notes.isEmpty())
    }

    @Test
    fun `模型输出次数到点后整体压缩，并把计数清零`() = runBlocking {
        // 中转站按「一个会话最多输出 N 次」限流，数的是**调了几次模型**。
        // 到点之后要的是最短的上下文，所以不是「压早期、留最近几轮」，而是整段压掉。
        val memory = FakeSummaryMemory()
        memory.save(
            "conv-persist",
            listOf(
                AgentTurn(fromUser = true, text = "把 README 改成中英对照"),
                AgentTurn(fromUser = false, text = "改好了"),
            ),
        )
        val meter = OutputMeter.Memory()
        repeat(100) { meter.bump("conv-persist") }
        // 第一个响应是压缩请求的，第二个才是这一轮真正的回答。
        server.enqueue(answer("前面几十轮的要点：README 已改成中英对照"))
        server.enqueue(answer("继续改第二章"))

        val reply = agent(memory, meter = meter).send("继续")

        assertEquals("继续改第二章", reply.answer)
        assertEquals(1, memory.saved.count { it.summary })
        // 摘要代表它之前的一切：派生出来的历史必须从它开始。
        assertTrue(memory.load("conv-persist").first().summary)
        // 压完清零：从这一轮自己的调用重新数（1 = 这一轮的请求），
        // 否则下一条消息立刻又压一次，白花一次请求。
        assertEquals(1, meter.count("conv-persist"))
        server.takeRequest()
        val second = server.takeRequest().body.readUtf8()
        assertTrue("压完之后的请求要带上摘要，实际=$second", second.contains("README 已改成中英对照"))
    }

    @Test
    fun `有工具调用时先收掉正文光标，再去执行工具`() = runBlocking {
        // 用户看到的是「工具卡片已经转起来了，上面那段过渡正文却还挂着打字光标」。
        // 原因：定稿只发生在「下一段正文开始」或「整轮结束」，而模型说完一句过渡话
        // 就去调工具了，工具可能跑几十秒——这段时间里光标一直不收。
        val queue = ArrayDeque<MockResponse>()
        var requests = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // 只有「问模型」的请求才取出队列：工具执行（exec）也打到这台机器上，
                // 它若把队列里的下一帧拿走，第二轮就会拿到 500。
                val llm = request.path.orEmpty().let {
                    it.contains("chat/completions") || it.contains("/responses")
                }
                if (!llm) return MockResponse().setResponseCode(500).setBody("{}")
                requests++
                return queue.removeFirstOrNull()
                    ?: MockResponse().setResponseCode(500).setBody("{}")
            }
        }
        queue.addLast(
            sse(
                """{"choices":[{"index":0,"delta":{"role":"assistant","content":"启动进程并验证："}}]}""",
                """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call-1","function":{"name":"run_shell","arguments":"{\"command\":\"ls\"}"}}]}}]}""",
                """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
            )
        )
        queue.addLast(answer("进程已启动"))

        // 回调发生在第几次请求之后：必须是在工具执行之前（此刻只发过第一次请求）。
        val seenAfterRequest = mutableListOf<Int>()
        val reply = agent(FakeMemory(), onContentEnd = { seenAfterRequest += requests }).send("启动")

        assertEquals("进程已启动", reply.answer)
        assertEquals("有工具调用就该收一次光标，实际=$seenAfterRequest", 1, seenAfterRequest.size)
        assertEquals(
            "要在工具执行之前收掉：再晚一步，用户看到的就是「工具在跑、正文还在写」",
            1,
            seenAfterRequest.single(),
        )
    }

    @Test
    fun `整轮结束时不再额外收一次光标`() = runBlocking {
        // 整轮结束由收尾逻辑统一定稿，那条路径上还要用气泡里的正文做对账
        // （[reconcileTurnLocal]）。这里再收一次会把最后一段清空，最终回答就丢了。
        server.enqueue(answer("好的"))

        val ends = mutableListOf<Int>()
        agent(FakeMemory(), onContentEnd = { ends += 1 }).send("在吗")

        assertTrue("没有工具调用就不该回调，实际=$ends", ends.isEmpty())
    }

    private fun countOf(body: String, word: String): Int =
        Regex(Regex.escape(word)).findAll(body).count()

    /** OpenAI 兼容的 SSE 响应体。 */
    private fun sse(vararg frames: String): MockResponse {
        val body = frames.joinToString("\n\n") { "data: $it" } + "\n\ndata: [DONE]\n\n"
        return MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body)
    }

    private fun answer(text: String): MockResponse = sse(
        """{"choices":[{"index":0,"delta":{"role":"assistant","content":"$text"}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
    )

    private fun agent(
        memory: AgentMemory,
        onThought: (String) -> Unit = {},
        onDelta: (ChatRole, String) -> Unit = { _, _ -> },
        onStreamRestart: (ChatRole, Boolean) -> Unit = { _, _ -> },
        meter: OutputMeter = OutputMeter.None,
        onCompacting: (String) -> Unit = {},
        onContentEnd: () -> Unit = {},
    ): SessionAgent {
        val base = server.url("/").toString().trimEnd('/')
        return SessionAgent(
            conversationId = "conv-persist",
            exec = SandboxExec(OkHttpClient(), ""),
            endpoint = base,
            token = "fake-token",
            config = CustomModelConfig(
                baseUrl = base,
                apiKey = "sk-test",
                modelId = "deepseek-chat",
            ),
            memory = memory,
            outputs = meter,
            onThought = onThought,
            onDelta = onDelta,
            onStreamRestart = onStreamRestart,
            onCompacting = onCompacting,
            onContentEnd = onContentEnd,
        )
    }

    /** 能存摘要的历史：压缩走的是 [SummaryMemory.appendSummary]。 */
    private class FakeSummaryMemory : SummaryMemory {
        var saved: List<AgentTurn> = emptyList()

        override fun load(conversationId: String): List<AgentTurn> {
            // 与 TranscriptMemory 一致：回放从最后一条摘要开始。
            val from = saved.indexOfLast { it.summary }
            return if (from >= 0) saved.subList(from, saved.size).toList() else saved.toList()
        }

        override fun save(conversationId: String, turns: List<AgentTurn>) {
            saved = turns.toList()
        }

        override fun clear(conversationId: String) {
            saved = emptyList()
        }

        override fun appendSummary(conversationId: String, text: String) {
            saved = saved + AgentTurn(fromUser = false, text = text, summary = true)
        }
    }

    /** 只存在于内存里的历史，方便断言落盘时机。 */
    private class FakeMemory : AgentMemory {
        var saved: List<AgentTurn> = emptyList()

        override fun load(conversationId: String): List<AgentTurn> = saved

        override fun save(conversationId: String, turns: List<AgentTurn>) {
            saved = turns.toList()
        }

        override fun clear(conversationId: String) {
            saved = emptyList()
        }
    }
}
