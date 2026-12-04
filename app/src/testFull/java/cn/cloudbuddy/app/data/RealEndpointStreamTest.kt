package cn.cloudbuddy.app.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import cn.cloudbuddy.app.data.net.ApiProtocol
import cn.cloudbuddy.app.data.agent.CustomModelConfig

/**
 * 真实端点返回流的回归测试。
 *
 * 这里的三个事件流不是手写的，是对 `api.xingchiapi.com` 真跑一次抓下来、
 * 原样存进 `src/testFull/resources/responses/` 的（该网关只提供 Responses，
 * 填 `/v1/chat/completions` 会回 `chat_completions_disabled`）。
 *
 * 为什么要单列一组：手写的流是「按规范应该长什么样」，抓包是「真实长什么样」，
 * 两者差得最远的地方恰恰是最容易线上翻车的地方——
 *
 * 1. 有推理的那一轮，网关会先发一个**只含空格的 message item**，正文其实在后面
 *    那个 item 里。照收的话每轮回答都带一个前导空格；
 * 2. reasoning item 只给 `encrypted_content`，没有 `summary`、也没有任何
 *    `reasoning_*_text.delta`，所以「有没有思考」不能靠 summary 非空来判断；
 * 3. `response.metadata` 是这家自定义的事件，解析器必须安静跳过。
 */
class RealEndpointStreamTest {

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

    /** 抓包文件原样返回：连 `event:` 行一起给，真实客户端收到的就是这样。 */
    private fun fixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/responses/$name")
            ?: error("缺少测试资源 /responses/$name")
        return stream.use { it.readBytes().decodeToString() }
    }

    private fun answer(name: String): ChatStreamResult = runBlocking {
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(fixture(name))
        )
        OpenAiStreamClient().use {
            it.stream(
                CustomModelConfig(
                    baseUrl = server.url("/v1/responses").toString().trimEnd('/'),
                    apiKey = "sk-test",
                    modelId = "gpt-6.1-sol",
                ),
                listOf(ChatMsg.User("hi")),
            )
        }
    }

    @Test
    fun `带推理的一轮不会以空格开头`() {
        val result = answer("xingchi-simple.sse")
        // 抓包里前 6 个事件属于一个只含空格的 message item，真答案在下一个 item
        assertEquals("1+1 等于 2。", result.content)
        assertEquals("stop", result.finishReason)
        // 这家只给 encrypted_content，没有可显示的推理文本
        assertEquals("", result.reasoning)
        // 但 reasoning item 本身必须留住：store=false 时下一轮要原样回传
        assertEquals(1, result.rawItems.size)
        assertTrue(result.rawItems[0].contains("encrypted_content"))
    }

    @Test
    fun `工具调用取 call_id 而不是 item id`() {
        val result = answer("xingchi-tool.sse")
        assertEquals("我会执行 `ls /tmp`，然后列出结果。", result.content)
        assertEquals("tool_calls", result.finishReason)
        assertEquals(1, result.toolCalls.size)

        val call = result.toolCalls[0]
        // call_ 开头的是配对键（回传 function_call_output 用它），fc_ 开头是 item id
        assertTrue("call_id 应当以 call_ 开头，实际 " + call.id, call.id.startsWith("call_"))
        assertTrue("itemId 应当以 fc_ 开头，实际 " + call.itemId, call.itemId.startsWith("fc_"))
        assertEquals("run_shell", call.name)
        assertEquals("""{"command":"ls /tmp"}""", call.arguments)
    }

    @Test
    fun `工具结果回传后的第二轮只有正文`() {
        val result = answer("xingchi-turn2.sse")
        assertTrue("应当有回答，实际 " + result.content, result.content.contains("stream.txt"))
        assertTrue(result.content.contains("/tmp"))
        assertTrue("这一轮不该再有工具调用", result.toolCalls.isEmpty())
        // 正文里本来就有换行与列表，不能被「段首去空白」误伤
        assertTrue(result.content.contains("\n-"))
    }

    /**
     * 这个网关停用了 chat/completions（body 里明说「请改用 /v1/responses」）。
     *
     * 用户填的地址 `https://.../v1` 本身没错，错的是协议：自动模式下按结尾判断
     * 只能得出 Chat。既然服务端已经把答案写在 400 里，就照它说的改一次，
     * 而不是把 400 丢给用户去猜哪里填错了。
     */
    @Test
    fun `端点停用 chat 时自动改用 responses`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"error":{"code":"chat_completions_disabled","message":"本站已停用 /v1/chat/completions 接口，请改用 /v1/responses（Responses API）","type":"invalid_request_error"}}"""
            )
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(fixture("xingchi-simple.sse"))
        )

        var learned: ApiProtocol? = null
        val result = OpenAiStreamClient().use {
            it.stream(
                CustomModelConfig(
                    baseUrl = server.url("/v1").toString().trimEnd('/'),
                    apiKey = "sk-test",
                    modelId = "gpt-6.1-sol",
                ),
                listOf(ChatMsg.User("hi")),
                onProtocolLearned = { p -> learned = p },
            )
        }

        assertEquals("1+1 等于 2。", result.content)
        // 学到的结论要回传上层：写进提供商配置后，重启也不用再撞一次 400
        assertEquals(ApiProtocol.RESPONSES, learned)

        val first = server.takeRequest().path.orEmpty()
        val second = server.takeRequest().path.orEmpty()
        assertTrue("第一次应当走 chat/completions，实际 $first", first.endsWith("/chat/completions"))
        assertTrue("重试应当走 responses，实际 $second", second.endsWith("/responses"))
    }

    /** 反过来：Responses 端点不认回传的 reasoning item 时，去掉再试一次。 */
    @Test
    fun `服务端拒绝回传 item 时去掉后重试`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"error":{"message":"Item with id 'rs_1' not found","type":"invalid_request_error"}}"""
            )
        )
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/event-stream").setBody(fixture("xingchi-simple.sse"))
        )
        val messages = listOf(
            ChatMsg.User("再答一次"),
            ChatMsg.Assistant(
                content = "（上一轮）",
                toolCalls = emptyList(),
                rawItems = listOf("""{"type":"reasoning","id":"rs_1","encrypted_content":"cipher"}"""),
            ),
        )

        val result = OpenAiStreamClient().use {
            it.stream(
                CustomModelConfig(
                    baseUrl = server.url("/v1/responses").toString().trimEnd('/'),
                    apiKey = "sk-test",
                    modelId = "gpt-6.1-sol",
                ),
                messages,
            )
        }

        assertEquals("1+1 等于 2。", result.content)
        server.takeRequest()
        val retried = server.takeRequest().body.readUtf8()
        assertTrue("重试时不该再带 reasoning item", !retried.contains("cipher"))
        // 但对话本身不能丢
        assertTrue(retried.contains("再答一次"))
    }
}
