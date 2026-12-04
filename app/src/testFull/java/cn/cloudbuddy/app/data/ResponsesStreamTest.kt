package cn.cloudbuddy.app.data

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import cn.cloudbuddy.app.data.agent.CustomModelConfig

/**
 * Responses 协议（`/v1/responses`）的请求体与流事件解析。
 *
 * 为什么值得单独一组测试：它和 Chat Completions **没有一处形状相同**
 * （`input` vs `messages`、扁平 tools、`function_call_output`、
 * `response.output_text.delta` 事件流）。以前只把地址改成 `/v1/responses`，
 * body 还是 chat 的，服务端统一回 400——用户看到的就是「端点填对了也调不通」。
 *
 * 这里覆盖三件最容易错的事：
 * 1. 事件流里文本 / 推理 / 工具参数三种增量各自归位，不与彼此混淆；
 * 2. 工具调用的 `call_id` 与 `item id` 不混用（回传 `function_call_output` 要的是前者）；
 * 3. `store=false` 时下一轮必须把 `function_call` 与 reasoning item 一起带回。
 */
class ResponsesStreamTest {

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

    private fun cfg(path: String = "/v1", model: String = "gpt-5-codex", protocol: String = "") =
        CustomModelConfig(
            baseUrl = server.url(path).toString().trimEnd('/'),
            apiKey = "sk-test",
            modelId = model,
            protocol = protocol,
        )

    private fun sse(vararg frames: String): MockResponse {
        val body = frames.joinToString("\n\n") { "data: $it" } + "\n\ndata: [DONE]\n\n"
        return MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body)
    }

    // ---- 流解析 ----

    @Test
    fun `output_text 增量逐字推给界面且只推一条气泡`() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"response.created","response":{"id":"resp_1","status":"in_progress"}}""",
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"msg_1","role":"assistant","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"你"}""",
                """{"type":"response.output_text.delta","item_id":"msg_1","output_index":0,"content_index":0,"delta":"好"}""",
                """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"output_text","text":"你好"}]}}""",
                """{"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"output_text","text":"你好"}]}]}}""",
            )
        )
        val texts = mutableListOf<String>()
        val deltas = mutableListOf<String>()
        val result = OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList(), {}, { d -> deltas += d },
                onContentFinal = { full -> texts += full },
            )
        }
        // item.done 里也有整段文本，不能被当成第二份追加进来
        assertEquals("你好", result.content)
        assertEquals("stop", result.finishReason)
        // 界面用的通道是「这一条气泡现在是这个文本」（逐字推进，整段替换），
        // 不是「再追加一段」：两条通道并存时谁覆盖谁说不清，正文就会说两遍。
        assertEquals(listOf("你", "你好"), texts)
        assertTrue("Responses 不再走增量追加通道", deltas.isEmpty())
    }

    @Test
    fun `delta 只发了开头时用 done 的全文补全`() = runBlocking {
        // 真实网关（api.xingchiapi.com）的毛病：加粗的 `**` 单独当一个 delta 发出来，
        // 正文其余部分只在 output_text.done 里给。只按增量拼，屏幕上就永远停在 `**`。
        server.enqueue(
            sse(
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"m1","role":"assistant","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"**"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"**完整回答**"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val final = mutableListOf<String>()
        val result = OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList(),
                onContentFinal = { full -> final += full },
            )
        }
        assertEquals("**完整回答**", result.content)
        // 界面拿到的必须是「整段替换」，不是「再追加一份」。
        assertEquals("**完整回答**", final.last())
        assertTrue(final.none { it.contains("****") })
    }

    @Test
    fun `done 比增量短时不截断`() = runBlocking {
        // 反过来也有可能：done 是旧值（网关先落盘再补发）。手里的增量更全就不能退回去。
        server.enqueue(
            sse(
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"一二三"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"一"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("一二三", result.content)
    }

    @Test
    fun `每一段的 done 只纠正自己那段`() = runBlocking {
        // 一次请求里可能有两段正文（模型在两次工具调用之间各说一段）。第二段的 done
        // 若把整份 content 换掉，第一段就凭空消失了；更常见的是把整份推给界面——
        // 第二条消息于是以第一段的全文开头，看起来就是「同一段正文说了两遍」。
        server.enqueue(
            sse(
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"m1","role":"assistant","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"第一段"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"第一段"}""",
                """{"type":"response.output_item.added","output_index":1,"item":{"type":"message","id":"m2","role":"assistant","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"m2","output_index":1,"delta":"第二"}""",
                """{"type":"response.output_text.done","item_id":"m2","output_index":1,"text":"第二段"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val finals = mutableListOf<String>()
        var breaks = 0
        val result = OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList(),
                onContentFinal = { full -> finals += full },
                onContentBreak = { breaks++ },
            )
        }
        // 两段都被记下来（回放给模型时不能丢内容），但推给界面的永远是「这一条气泡」的文本。
        assertEquals("第一段第二段", result.content)
        assertEquals("第二段", finals.last())
        // 第二段是另一段话：界面要另起一条，而不是把第一段贴在它开头。
        assertEquals(1, breaks)
    }

    @Test
    fun `拆成两个 item 且开头重复时仍只算一段`() = runBlocking {
        // 用户实测的那一屏：界面上先出现一条「当前」，紧接着一条「当前沙箱概况：…」，
        // 退出重进后变成开头重复两个字。真实网关在工具调用那一轮会把同一段正文
        // 拆成两个 message item：先吐开头两个字符，再从第一个字重说一遍。
        server.enqueue(
            sse(
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"m1","role":"assistant","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"当前"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"当前"}""",
                """{"type":"response.output_item.added","output_index":1,"item":{"type":"message","id":"m2","role":"assistant","phase":"final_answer","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"m2","output_index":1,"delta":"当前沙箱"}""",
                """{"type":"response.output_text.delta","item_id":"m2","output_index":1,"delta":"概况：\n\n- Linux"}""",
                """{"type":"response.output_text.done","item_id":"m2","output_index":1,"text":"当前沙箱概况：\n\n- Linux"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","id":"m1","role":"assistant","content":[{"type":"output_text","text":"当前"}]},{"type":"message","id":"m2","role":"assistant","content":[{"type":"output_text","text":"当前沙箱概况：\n\n- Linux"}]}]}}""",
            )
        )
        val finals = mutableListOf<String>()
        var breaks = 0
        val result = OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList(),
                onContentFinal = { full -> finals += full },
                onContentBreak = { breaks++ },
            )
        }
        // 全文只有一份：`当前` 是它的开头，不是另一段话。
        assertEquals("当前沙箱概况：\n\n- Linux", result.content)
        assertEquals(0, breaks)
        assertEquals("当前沙箱概况：\n\n- Linux", finals.last())
        // 中途任何一个时刻，推给界面的都不能是「当前当前沙箱…」
        assertTrue(finals.none { it.startsWith("当前当前") })
    }

    @Test
    fun `先吐两个字再来全文不重复`() = runBlocking {
        // 同一个 item 内的版本：delta 只发了开头，done 给全文。
        server.enqueue(
            sse(
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"当前"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"当前沙箱概况"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("当前沙箱概况", result.content)
    }

    @Test
    fun `多段各自的 delta 归到各自的段`() = runBlocking {
        // 有的网关不发 output_item.added，只靠 item_id 区分段。段位若退化成
        // 「一个全局缓冲区」，第二段的 done 会把第一段吞掉。
        server.enqueue(
            sse(
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"甲"}""",
                """{"type":"response.output_text.delta","item_id":"m2","output_index":1,"delta":"乙"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"甲甲"}""",
                """{"type":"response.output_text.done","item_id":"m2","output_index":1,"text":"乙乙"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("甲甲乙乙", result.content)
    }

    @Test
    fun `done 之后重发的增量不再收`() = runBlocking {
        // 网关重试（或 done 与 delta 交错）时，同一段会再被完整发一遍。
        // 收下来就是界面上「正文说了两遍」：一遍来自 done，一遍来自重发的增量。
        server.enqueue(
            sse(
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","id":"m1","role":"assistant","content":[]}}""",
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"当前沙箱运行在 Linux x86_64 上。"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"当前沙箱运行在 Linux x86_64 上。"}""",
                // 同一段重发
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"当前沙箱运行在 Linux x86_64 上。"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val finals = mutableListOf<String>()
        val result = OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList(),
                onContentFinal = { full -> finals += full },
            )
        }
        assertEquals("当前沙箱运行在 Linux x86_64 上。", result.content)
        assertTrue(finals.all { it == "当前沙箱运行在 Linux x86_64 上。" })
    }

    @Test
    fun `没有 started 的段也能被 done 纠正一次`() = runBlocking {
        // 段首只发了一个 `**`，其余在 done 里；done 之后再没有增量。
        // 这条锁住「不完全发增量」的网关不会停在开头几个字符上。
        server.enqueue(
            sse(
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"**"}""",
                """{"type":"response.output_text.done","item_id":"m1","output_index":0,"text":"**完整回答**"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("**完整回答**", result.content)
    }

    @Test
    fun `拒答增量也当正文显示`() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"response.refusal.delta","item_id":"m1","output_index":0,"delta":"我不能帮忙"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("我不能帮忙", result.content)
    }

    @Test
    fun `推理摘要走 reasoning 通道`() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning","id":"rs_1","summary":[]}}""",
                """{"type":"response.reasoning_summary_text.delta","item_id":"rs_1","output_index":0,"summary_index":0,"delta":"先想"}""",
                """{"type":"response.reasoning_summary_text.delta","item_id":"rs_1","output_index":0,"summary_index":0,"delta":"一下"}""",
                """{"type":"response.output_text.delta","item_id":"msg_1","output_index":1,"delta":"答案"}""",
                """{"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs_1","encrypted_content":"cipher","summary":[{"type":"summary_text","text":"先想一下"}]}}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("先想一下", result.reasoning)
        assertEquals("答案", result.content)
        // reasoning item 要留给下一轮原样回传
        assertEquals(1, result.rawItems.size)
        assertTrue(result.rawItems[0].contains("cipher"))
    }

    @Test
    fun `工具调用用 call_id 配对而不是 item id`() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_abc","name":"read_file","arguments":""}}""",
                """{"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,"delta":"{\"path\":"}""",
                """{"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,"delta":"\"a.md\"}"}""",
                """{"type":"response.function_call_arguments.done","item_id":"fc_1","output_index":0,"name":"read_file","arguments":"{\"path\":\"a.md\"}"}""",
                """{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_abc","name":"read_file","arguments":"{\"path\":\"a.md\"}"}}""",
                """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","id":"fc_1","call_id":"call_abc","name":"read_file","arguments":"{\"path\":\"a.md\"}"}]}}""",
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("tool_calls", result.finishReason)
        assertEquals(1, result.toolCalls.size)
        assertEquals("call_abc", result.toolCalls[0].id)
        assertEquals("fc_1", result.toolCalls[0].itemId)
        assertEquals("read_file", result.toolCalls[0].name)
        assertEquals("{\"path\":\"a.md\"}", result.toolCalls[0].arguments)
    }

    @Test
    fun `只发 completed 不发 delta 时从 output 兜底`() = runBlocking {
        // 有些兼容实现是「假流式」：一次性把成品塞在 completed 里。
        server.enqueue(
            sse(
                """{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","id":"m1","role":"assistant","content":[{"type":"output_text","text":"整段回答"}]}]}}"""
            )
        )
        val result = OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("整段回答", result.content)
    }

    @Test
    fun `response_failed 抛出带原因的异常`() = runBlocking {
        server.enqueue(
            sse(
                """{"type":"response.output_text.delta","item_id":"m1","output_index":0,"delta":"半截"}""",
                """{"type":"response.failed","response":{"status":"failed","error":{"code":"server_error","message":"模型炸了"}}}""",
            )
        )
        val e = runCatching {
            OpenAiStreamClient().use {
                it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
            }
        }.exceptionOrNull()
        assertTrue("应当抛异常，实际：$e", e is ChatStreamException)
        assertTrue(e!!.message!!.contains("模型炸了"))
    }

    @Test
    fun `地址自动识别时请求打到 responses`() = runBlocking {
        server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
        OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("/v1/responses", server.takeRequest().path)
    }

    @Test
    fun `显式选 Responses 时裸域名也补全为 v1 responses`() = runBlocking {
        server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
        OpenAiStreamClient().use {
            it.stream(cfg("/v1", protocol = "responses"), listOf(ChatMsg.User("hi")), emptyList())
        }
        assertEquals("/v1/responses", server.takeRequest().path)
    }

    // ---- 请求体 ----

    @Test
    fun `请求体用 instructions 与 input`() = runBlocking {
        server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
        val tools = listOf(
            buildJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    put("name", "read_file")
                    put("description", "读文件")
                    putJsonObject("parameters") { put("type", "object") }
                }
            }
        )
        OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses", model = "gpt-5-codex"),
                listOf(ChatMsg.System("sys"), ChatMsg.User("hi")),
                tools,
            )
        }
        val obj = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("sys", obj["instructions"]!!.jsonPrimitive.content)
        assertEquals(false, obj["store"]!!.jsonPrimitive.content.toBoolean())
        val input = obj["input"] as JsonArray
        assertEquals(1, input.size)
        assertEquals("user", input[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("hi", input[0].jsonObject["content"]!!.jsonPrimitive.content)
        // tools 是扁平形状：name 与 parameters 直接挂在 item 上，没有嵌套的 function
        val tool = (obj["tools"] as JsonArray)[0].jsonObject
        assertEquals("function", tool["type"]!!.jsonPrimitive.content)
        assertEquals("read_file", tool["name"]!!.jsonPrimitive.content)
        assertNull(tool["function"])
        // 推理模型带 reasoning.effort；temperature 会直接 400，不能发
        assertEquals("medium", obj["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertNull(obj["temperature"])
        assertNull(obj["messages"])
    }

    @Test
    fun `普通模型不发 reasoning 也不发 temperature`() = runBlocking {
        server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
        OpenAiStreamClient().use {
            it.stream(cfg("/v1/responses", model = "deepseek-chat"), listOf(ChatMsg.User("hi")), emptyList())
        }
        val obj = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertNull(obj["reasoning"])
        assertNull(obj["temperature"])
    }

    @Test
    fun `第二轮把 function_call 与 reasoning item 一起回传`() = runBlocking {
        server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
        val messages = listOf(
            ChatMsg.System("sys"),
            ChatMsg.User("看一下 a.md"),
            ChatMsg.Assistant(
                content = "",
                toolCalls = listOf(ChatToolCall("call_abc", "read_file", "{\"path\":\"a.md\"}", "fc_1")),
                rawItems = listOf("""{"type":"reasoning","id":"rs_1","encrypted_content":"cipher"}"""),
            ),
            ChatMsg.ToolResult("call_abc", "文件内容"),
        )
        OpenAiStreamClient().use { it.stream(cfg("/v1/responses"), messages, emptyList()) }

        val input = (Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["input"] as JsonArray)
            .map { it.jsonObject }
        assertEquals(4, input.size)
        assertEquals("user", input[0]["role"]!!.jsonPrimitive.content)
        // reasoning 必须原样带回：store=false 时服务端没有它
        assertEquals("reasoning", input[1]["type"]!!.jsonPrimitive.content)
        assertEquals("cipher", input[1]["encrypted_content"]!!.jsonPrimitive.content)
        // 历史工具调用：function_call item，配对键是 call_id
        assertEquals("function_call", input[2]["type"]!!.jsonPrimitive.content)
        assertEquals("call_abc", input[2]["call_id"]!!.jsonPrimitive.content)
        assertEquals("fc_1", input[2]["id"]!!.jsonPrimitive.content)
        // 工具结果：不是 {role:tool}，而是 function_call_output
        assertEquals("function_call_output", input[3]["type"]!!.jsonPrimitive.content)
        assertEquals("call_abc", input[3]["call_id"]!!.jsonPrimitive.content)
        assertEquals("文件内容", input[3]["output"]!!.jsonPrimitive.content)
    }

    @Test
    fun `读图消息用 input_text 与 input_image`() = runBlocking {
        server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
        OpenAiStreamClient().use {
            it.stream(
                cfg("/v1/responses"),
                listOf(ChatMsg.User("这是什么", listOf("data:image/png;base64,aGVsbG8="))),
                emptyList(),
            )
        }
        val input = (Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject["input"] as JsonArray)
        val content = input[0].jsonObject["content"] as JsonArray
        assertEquals("input_text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("这是什么", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("input_image", content[1].jsonObject["type"]!!.jsonPrimitive.content)
        // responses 的 image_url 是字符串，不是 chat 的 {url: ...}
        assertEquals(
            "data:image/png;base64,aGVsbG8=",
            content[1].jsonObject["image_url"]!!.jsonPrimitive.content
        )
    }
}
