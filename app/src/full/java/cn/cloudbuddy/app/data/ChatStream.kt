package cn.cloudbuddy.app.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.readUTF8Line
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import cn.cloudbuddy.app.data.net.ApiProtocol
import cn.cloudbuddy.app.data.net.EndpointResolver
import cn.cloudbuddy.app.data.agent.ThinkingEffort
import cn.cloudbuddy.app.data.agent.ThinkingParams
import cn.cloudbuddy.app.data.agent.CustomModelConfig
import cn.cloudbuddy.app.data.agent.OverlapText

/**
 * 自研的 OpenAI 兼容流式客户端——本机会话的对话引擎，**不再借道 Koog**。
 *
 * 为什么必须自研（这段是血泪史，删之前想清楚）：
 * 1. Koog 0.6.0 的 OpenAI 客户端**根本不解析 `reasoning_content`**——
 *    在它的 jar 里搜不到这个字符串（2026-11 实测）。DeepSeek / 大量中转站
 *    的思考内容恰恰是用这个字段下发的，于是上一轮套的 ReasoningTee
 *    建立在错误前提上：Koog 上游就没收到过思考，装饰器自然抄不出来。
 * 2. 思考参数（reasoning_effort 这类）Koog 的 LLMParams 塞不进请求体
 *    （additionalProperties 会被序列化成嵌套对象），只能靠 OkHttp 拦截器改 body，
 *    一半参数在 Koog 里一半在拦截器里，谁也说不清最终发出了什么。
 * 3. 参照 rikkahub 的做法：自研协议层（OkHttp/SSE + kotlinx.serialization），
 *    `reasoning_content ?: reasoning` 双字段兜底，请求体自己拼，每个字段都可控。
 *
 * 支持两套协议（见 [ApiProtocol]）：Chat Completions 与 Responses。
 * 它们的**请求体与流事件没有任何一处相同**，所以不是「换个地址」的事：
 * 把路径改成 `/v1/responses` 而 body 还是 `messages`，服务端只会回 400。
 */
sealed interface ChatMsg {
    data class System(val content: String) : ChatMsg

    /**
     * 用户消息。[images] 非空时走多模态形状：content 变成数组
     * （chat 是 `{type:text}` + `image_url`，responses 是 `input_text` + `input_image`），
     * 图片是 data URL（base64）或 http(s) 直链——读图模型直发，文本模型仍只有文本部分。
     */
    data class User(val content: String, val images: List<String> = emptyList()) : ChatMsg

    /**
     * assistant 消息。[toolCalls] 非空表示这是一条「要求调工具」的中间消息：
     * 协议要求它和对应的 tool 结果一起回传，模型才能接着干活。
     *
     * [rawItems] 是 Responses 协议下服务端下发的原始 item JSON（主要是 `reasoning`）。
     * 我们发 `store=false`，服务端不替我们保存上下文，推理模型的加密推理内容
     * 必须由客户端原样带回，少一个下一轮就可能 400。
     */
    data class Assistant(
        val content: String,
        val toolCalls: List<ChatToolCall> = emptyList(),
        val rawItems: List<String> = emptyList(),
    ) : ChatMsg

    data class ToolResult(val toolCallId: String, val content: String) : ChatMsg
}

/**
 * 一次工具调用请求（由模型发起）。[arguments] 是尚未解析的 JSON 文本。
 *
 * [id] 是**回传时要配对的那个 id**：chat 协议里是 `tool_call_id`，
 * Responses 协议里是 `call_id`（两者不是同一个东西，别混用）。
 * [itemId] 只有 Responses 有（`fc_...`），回传历史 item 时带上更忠实。
 */
data class ChatToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    val itemId: String = "",
)

/** 一次流式请求收尾后的汇总。 */
data class ChatStreamResult(
    val content: String,
    val reasoning: String,
    val toolCalls: List<ChatToolCall>,
    val finishReason: String?,
    /** Responses 下需要下一轮原样回传的 item（推理内容）。chat 协议恒为空。 */
    val rawItems: List<String> = emptyList(),
)

/**
 * 流式客户端。一个实例一个 HttpClient（连接池跨轮复用），
 * 会话结束时上层负责 close。
 *
 * 引擎只认「已经拼好的 tool schema」而不认工具对象：工具怎么执行、
 * 要不要审批、结果怎么截断，全是上层 agent 循环的事。这样换工具框架
 * （Koog → 自研 [cn.cloudbuddy.app.data.agent.AgentTool]）不用碰协议层。
 */
class OpenAiStreamClient : java.io.Closeable {

    private val http = HttpClient(OkHttp) {
        engine {
            config {
                readTimeout(java.time.Duration.ofSeconds(300))
                connectTimeout(java.time.Duration.ofSeconds(30))
            }
        }
        expectSuccess = false
    }

    /**
     * 发起一次流式对话并读完整个响应。
     *
     * [onReasoningDelta] / [onContentDelta] 逐段回调原始增量，
     * 上层用它做实时显示；返回值是拼好的全文与工具调用列表。
     */
    suspend fun stream(
        config: CustomModelConfig,
        messages: List<ChatMsg>,
        toolSpecs: List<JsonObject> = emptyList(),
        onReasoningDelta: (String) -> Unit = {},
        onContentDelta: (String) -> Unit = {},
        onProtocolLearned: (ApiProtocol) -> Unit = {},
        onContentFinal: (String) -> Unit = {},
        /**
         * 这一段正文说完了，后面的话要另起一条（一次请求里模型可以先后说两段，
         * 中间夹着工具调用）。上层靠它把上一条定稿、新的一条另起。
         */
        onContentBreak: () -> Unit = {},
    ): ChatStreamResult {
        val requested = config.effectiveProtocol
        return try {
            attempt(
                config, requested, messages, toolSpecs,
                onReasoningDelta, onContentDelta, onContentFinal = onContentFinal,
                onContentBreak = onContentBreak,
            )
        } catch (e: ChatStreamException) {
            /*
             * 按服务端的**原话**纠正请求，而不是把 400 原样丢给用户。
             *
             * 两种真实遇到的 400：
             * 1. 网关停用了 chat/completions，body 里写着「请改用 /v1/responses」。
             *    这时候客户端配置（地址结尾是 /v1）完全没错，是协议选错了 ——
             *    用户看着「地址和 Key 都对」却永远调不通，改什么都是 400。
             * 2. Responses 端点不接受回传的 reasoning item。store=false 时我们
             *    必须原样带回，但有些中转会拒（它自己没存过那条 item）。去掉再试一次，
             *    代价只是丢掉上一轮的隐藏推理，好过整轮报错。
             */
            when {
                requested == ApiProtocol.CHAT && e.expectsResponses() -> {
                    val result = attempt(
                        config.copy(protocol = ApiProtocol.RESPONSES.key),
                        ApiProtocol.RESPONSES, messages, toolSpecs,
                        onReasoningDelta, onContentDelta, onContentFinal = onContentFinal,
                        onContentBreak = onContentBreak,
                    )
                    // 记住了下次就不用再撞一次 400。
                    runCatching { onProtocolLearned(ApiProtocol.RESPONSES) }
                    result
                }

                requested == ApiProtocol.RESPONSES && e.rejectsEchoedItems() ->
                    attempt(
                        config, ApiProtocol.RESPONSES, messages, toolSpecs,
                        onReasoningDelta, onContentDelta, echoItems = false,
                        onContentFinal = onContentFinal, onContentBreak = onContentBreak,
                    )

                else -> throw e
            }
        }
    }

    /** 发一次请求。协议由调用方定，不做任何猜测——猜测只发生在 [stream] 的 catch 里。 */
    private suspend fun attempt(
        config: CustomModelConfig,
        protocol: ApiProtocol,
        messages: List<ChatMsg>,
        toolSpecs: List<JsonObject>,
        onReasoningDelta: (String) -> Unit,
        onContentDelta: (String) -> Unit,
        echoItems: Boolean = true,
        onContentFinal: (String) -> Unit = {},
        onContentBreak: () -> Unit = {},
    ): ChatStreamResult {
        val url = config.streamUrl
        val body = when (protocol) {
            ApiProtocol.RESPONSES -> ResponsesRequest.build(config, messages, toolSpecs, echoItems)
            else -> ChatRequest.build(config, messages, toolSpecs)
        }

        val acc = StreamAccumulator()
        http.preparePost(url) {
            applyCommon(config)
            header(HttpHeaders.ContentType, "application/json")
            header(HttpHeaders.Accept, "text/event-stream")
            setBody(body)
        }.execute { response: HttpResponse ->
            if (!response.status.isSuccess()) {
                val err = runCatching { response.bodyAsText() }.getOrNull().orEmpty()
                throw ChatStreamException(describeHttpError(response.status.value, err), response.status.value, err)
            }
            readEvents(response) { obj ->
                if (protocol == ApiProtocol.RESPONSES) {
                    acc.onResponsesEvent(
                        obj, onReasoningDelta, onContentDelta,
                        onContentFinal = onContentFinal,
                        onContentBreak = onContentBreak,
                    )
                } else {
                    acc.onChatEvent(obj, onReasoningDelta, onContentDelta)
                }
            }
        }
        return acc.toResult(protocol)
    }

    /** 拉取端点的模型列表（GET /models）。失败抛 [ChatStreamException]。 */
    suspend fun listModels(config: CustomModelConfig): List<String> {
        val url = EndpointResolver.modelsUrl(config.baseUrl, config.effectiveProtocol)
        val resp = http.get(url) { bearerAuth(config.apiKey) }
        if (!resp.status.isSuccess()) {
            throw ChatStreamException("拉取模型列表失败：HTTP ${resp.status.value}")
        }
        val root = runCatching { Json.parseToJsonElement(resp.bodyAsText()).jsonObject }.getOrNull()
            ?: throw ChatStreamException("模型列表响应不是 JSON")
        val data = root["data"]?.jsonArray ?: return emptyList()
        return data.mapNotNull { raw ->
            val o = raw.jsonObject
            o["id"]?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotBlank() }
        }
    }

    /**
     * 鉴权与自定义头。两套协议共用：网关按 UA / Referer 放行时，
     * 它们看的是 HTTP 头，与 body 用哪套协议无关。
     */
    private fun HttpRequestBuilder.applyCommon(config: CustomModelConfig) {
        bearerAuth(config.apiKey)
        // UA 先写，自定义请求头后写：用户在 headers 里显式给了 User-Agent 时以他为准。
        if (config.userAgent.isNotBlank()) header(HttpHeaders.UserAgent, config.userAgent)
        // 提供商的自定义请求头（中转站常要 Referer / X-Title 之类），覆盖默认值时放后面生效。
        config.extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) header(k, v)
        }
    }

    /** 逐行读 SSE。两套协议都是 `data: {json}` + 结尾 `[DONE]`，区别只在 JSON 里。 */
    private suspend fun readEvents(response: HttpResponse, onEvent: (JsonObject) -> Unit) {
        val channel = response.bodyAsChannel()
        while (true) {
            val line = channel.readUTF8Line() ?: break
            if (line.isBlank() || line.startsWith(":")) continue
            if (!line.startsWith("data:")) continue
            val payload = line.removePrefix("data:").trim()
            if (payload == "[DONE]") break
            val obj = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull() ?: continue
            onEvent(obj)
        }
    }

    /** delta 里的字段可能缺失或为 null；只接受真正的字符串基本量。 */
    private val JsonElement?.jsonPrimitiveOrNull: JsonPrimitive?
        get() = this as? JsonPrimitive

    private fun describeHttpError(code: Int, body: String): String {
        val detail = runCatching {
            Json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.get("message")
                ?.jsonPrimitiveOrNull?.contentOrNull
        }.getOrNull()
        val suffix = detail?.takeIf { it.isNotBlank() } ?: body.take(300)
        // 400 最容易误判：同一句话在「参数不对」与「协议不对」时都会出现。
        // 服务端说缺 input 而没提 messages，基本就是拿 chat 的 body 打了 responses 的地址。
        val hint = when {
            suffix.contains("chat_completions_disabled", ignoreCase = true) ->
                "（这个端点已停用 Chat Completions，只接受 Responses：设置 → 本机模型 → 提供商 → 接口协议）"

            code == 400 && suffix.contains("input", ignoreCase = true) &&
                !suffix.contains("messages", ignoreCase = true) ->
                "（看起来这个端点要 Responses 协议：设置 → 本机模型 → 提供商 → 接口协议）"

            // 404 基本只有一种成因：地址少了最后一段。Responses 的路径不是
            // /v1/chat/completions，用户按老习惯只填到 /v1 就改协议，会打到一个不存在的地址。
            code == 404 && !body.contains("/v1/responses") ->
                "（404：地址可能少了 /responses，或这个网关不提供该协议的端点）"

            else -> ""
        }
        return "HTTP $code: $suffix$hint"
    }

    /**
     * 边收边攒。两套协议各一个入口，其余（收尾、错误、兜底）共用。
     *
     * 单独一个类是为了让「解析」与「发请求」分开：解析逻辑能用手写的事件
     * 序列直接测，不用起服务器。
     */
    private inner class StreamAccumulator {
        private val content = StringBuilder()
        private val reasoning = StringBuilder()

        /**
         * 正文分段：key 是 item_id（缺 id 时退回 output_index），值是该段已收到的文本。
         *
         * 一次请求里可能有好几段正文（模型在两次工具调用之间各说一段），服务端给的
         * `output_text.done` / message item 只描述**其中一段**。早先按「段起点 + 截断」
         * 记录，只要漏掉一个 `output_item.added` 起点就停在上一段，done 一到就把
         * 前一整段吞掉；而且推给界面的是整轮累积文本，等于把上一段又贴了一遍——
         * 用户看到的就是「同一段正文说了两遍」。按 item 分开记，两个问题一起消失。
         *
         * 但「按 item 分开」只解决记账，不解决**段数本身是网关心情**这件事：
         * 同一家网关单轮问答时一个 item 说完，工具调用那轮拆成两个 item（先吐开头
         * 两个字符，再从第一个字重说），还有的实现根本不发 `output_item.added`。
         * 于是段与段之间是不是「同一段话」得靠**文本关系**判断（[OverlapText]），
         * 不能靠 id：见 [onTextChanged]。
         */
        private val segments = LinkedHashMap<String, StringBuilder>()

        /** 当前正在写的那段。delta 不带 item_id 时靠它归位。 */
        private var curSeg = ""

        /**
         * 界面上那一条气泡现在代表哪一段。
         *
         * 一次请求里可以有多个 item，但界面上的「一条气泡」只跟着一个 item 走：
         * 后一个 item 是前一个的开头重说时换掉这一条的内容，是另一段话时另起一条。
         * 分清这两种，才不会出现「两条消息、开头重复两个字」。
         */
        private var settledSeg = ""

        /** 已经被后来的段接管、不再代表界面气泡的段。它们的文本仍是全文的一部分。 */
        private val retired = HashSet<String>()

        /**
         * 已经拿到权威全文的段。
         *
         * `output_text.done` / message item 给的就是这一段完整内容；此后再来同段的
         * `output_text.delta` 只可能是重发（网关重试、或者 done 与 delta 交错），
         * 收下就会把整段又贴一遍。以完成事件为准，是这里唯一的判断依据。
         */
        private val finalized = HashSet<String>()

        /** key 用 item_id（responses）或 index（chat），value 是累积中的一条调用。 */
        private val calls = LinkedHashMap<String, CallAcc>()

        /** Responses 的 reasoning item，按 item id 去重后原样保留。 */
        private val rawItems = LinkedHashMap<String, String>()

        private var finish: String? = null
        private var failure: String? = null

        // ---- Chat Completions ----

        fun onChatEvent(
            obj: JsonObject,
            onReasoningDelta: (String) -> Unit,
            onContentDelta: (String) -> Unit,
        ) {
            // usage / system 之类的没有 choices 的帧直接跳过
            val choice = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return
            val delta = choice["delta"]?.jsonObject
            delta?.forEachReasoning { seg ->
                if (seg.isNotEmpty()) {
                    reasoning.append(seg)
                    runCatching { onReasoningDelta(seg) }
                }
            }
            delta?.get("content")?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { seg ->
                content.append(seg)
                runCatching { onContentDelta(seg) }
            }
            delta?.get("tool_calls")?.jsonArray?.forEach { raw ->
                val call = raw.jsonObject
                val index = call["index"]?.jsonPrimitiveOrNull?.intOrNull ?: calls.size
                val acc = calls.getOrPut("i$index") { CallAcc() }
                call["id"]?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotBlank() }?.let { acc.id = it }
                call["function"]?.jsonObject?.let { fn ->
                    fn["name"]?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotBlank() }?.let { acc.name = it }
                    fn["arguments"]?.jsonPrimitiveOrNull?.contentOrNull?.let { acc.arguments.append(it) }
                }
            }
            choice["finish_reason"]?.jsonPrimitiveOrNull?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                finish = it
            }
        }

        private fun JsonObject.forEachReasoning(block: (String) -> Unit) {
            // DeepSeek / 大多数中转站用 reasoning_content，OpenRouter 用 reasoning，都接住。
            val raw = get("reasoning_content") ?: get("reasoning") ?: return
            val text = raw.jsonPrimitiveOrNull?.contentOrNull ?: return
            if (text.isNotEmpty()) block(text)
        }

        // ---- Responses ----

        fun onResponsesEvent(
            obj: JsonObject,
            onReasoningDelta: (String) -> Unit,
            @Suppress("UNUSED_PARAMETER") onContentDelta: (String) -> Unit,
            onContentFinal: (String) -> Unit = {},
            onContentBreak: () -> Unit = {},
        ) {
            // 正文一律走 [onContentFinal]（整段替换），不走增量追加：
            // 增量是「服务端说的话」，[onContentFinal] 是「这一条气泡现在应该显示什么」。
            // 两条通道并存时，界面上的文本会一半来自追加、一半来自纠正，谁覆盖谁说不清——
            // 前面几版就是这个毛病（正文说两遍、说完又退回开头）。
            val push: (String) -> Unit = { full -> runCatching { onContentFinal(full) } }
            val breakHere: () -> Unit = { runCatching { onContentBreak() } }

            when (obj.str("type").orEmpty()) {
                "response.output_text.delta" -> {
                    val delta = obj.str("delta").orEmpty()
                    val key = segKey(obj)
                    curSeg = key
                    // 这一段已经有全文了：后面的增量是重发，丢掉。
                    if (key in finalized) return
                    if (delta.isEmpty()) return
                    val seg = segments.getOrPut(key) { StringBuilder() }
                    // 段首的纯空白丢掉（每个 item 各自算段首）。实测的网关
                    // （api.xingchiapi.com）在正文前先发一个只含空格的 message item，
                    // 照收的话每轮回答都以空格开头——按整条流判断是不够的：
                    // 答案说完之后再发一个占位 item，就会凭空多出一条只含空格的气泡。
                    // 正文中间的空行不受影响。
                    if (seg.isEmpty() && delta.isBlank()) return
                    val fresh = seg.isEmpty()
                    seg.append(delta)
                    syncContent()
                    onTextChanged(key, fresh, push, breakHere)
                }

                // 推理有两种下发方式：gpt-5 是 summary，o 系列是 reasoning_text。
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                    val seg = obj.str("delta").orEmpty()
                    if (seg.isNotEmpty()) {
                        reasoning.append(seg)
                        runCatching { onReasoningDelta(seg) }
                    }
                }

                "response.output_item.added" -> {
                    val item = obj.obj("item") ?: return
                    // 新的 message item 就是新的一段正文：把后续 delta / done 都归到它上面。
                    if (item.str("type") == "message") {
                        curSeg = item.str("id").orEmpty().ifBlank { segKey(obj, item) }
                        segments.getOrPut(curSeg) { StringBuilder() }
                    }
                    if (item.str("type") == "function_call") {
                        val acc = calls.getOrPut(keyOf(obj, item)) { CallAcc() }
                        acc.itemId = item.str("id").orEmpty()
                        // call_id 才是回传 function_call_output 时的配对键；
                        // 少数实现只给 id，那就退回 id。
                        val callId = item.str("call_id").orEmpty().ifBlank { acc.itemId }
                        if (callId.isNotBlank()) acc.id = callId
                        item.str("name").orEmpty().takeIf { it.isNotBlank() }?.let { acc.name = it }
                        item.str("arguments").orEmpty().takeIf { it.isNotBlank() }?.let { acc.arguments.append(it) }
                    }
                }

                "response.function_call_arguments.delta" -> {
                    val acc = calls.getOrPut(keyOf(obj, null)) { CallAcc() }
                    obj.str("delta").orEmpty().takeIf { it.isNotEmpty() }?.let { acc.arguments.append(it) }
                }

                "response.function_call_arguments.done" -> {
                    val acc = calls[keyOf(obj, null)] ?: return
                    obj.str("name").orEmpty().takeIf { it.isNotBlank() }?.let { acc.name = it }
                    // done 里是完整参数：以它为准，避免 delta 丢帧导致 JSON 缺一段。
                    obj.str("arguments").orEmpty().takeIf { it.isNotBlank() }?.let {
                        acc.arguments.setLength(0)
                        acc.arguments.append(it)
                    }
                }

                "response.output_item.done" -> {
                    val item = obj.obj("item") ?: return
                    when (item.str("type")) {
                        "function_call" -> {
                            val acc = calls.getOrPut(keyOf(obj, item)) { CallAcc() }
                            acc.itemId = item.str("id").orEmpty().ifBlank { acc.itemId }
                            item.str("call_id").orEmpty().takeIf { it.isNotBlank() }?.let { acc.id = it }
                            item.str("name").orEmpty().takeIf { it.isNotBlank() }?.let { acc.name = it }
                            item.str("arguments").orEmpty().takeIf { it.isNotBlank() }?.let {
                                acc.arguments.setLength(0)
                                acc.arguments.append(it)
                            }
                        }

                        "reasoning" -> remember(item)
                        // item 里的成品是这一段正文的权威全文：既兜底「完全不发 delta」
                        // 的实现，也修正「delta 只漏了几个字」的实现。
                        "message" -> reconcileMessage(item, push, breakHere)
                    }
                }

                "response.completed", "response.incomplete" -> {
                    if (obj.str("type") == "response.incomplete") finish = "length"
                    val resp = obj.obj("response") ?: return
                    if (obj.str("type") != "response.incomplete" && resp.str("status") == "incomplete") {
                        finish = "length"
                    }
                    readFinalResponse(resp, push, breakHere)
                }

                /*
                 * 这一段的完整正文。
                 *
                 * 真实网关（api.xingchiapi.com）会把加粗开头的 `**` 单独当一个 delta 发出来，
                 * 后面的正文只在 done 里给——我们以前没接这个事件，屏幕上就永远停在 `**`。
                 * 它不是「又一份正文」，而是**同一段的最终版本**：以它为准纠正，不追加。
                 */
                "response.output_text.done" -> {
                    val text = obj.str("text").orEmpty()
                    if (text.isNotEmpty()) reconcileSegment(segKey(obj), text, push, breakHere)
                }

                // 拒答也是正文：不接的话用户只看到前半段，后面该说的话凭空消失。
                "response.refusal.delta" -> {
                    val seg = obj.str("delta").orEmpty()
                    val key = segKey(obj)
                    if (seg.isNotEmpty()) {
                        if (key in finalized) return
                        val sb = segments.getOrPut(key) { StringBuilder() }
                        if (sb.isEmpty() && seg.isBlank()) return
                        val fresh = sb.isEmpty()
                        sb.append(seg)
                        syncContent()
                        onTextChanged(key, fresh, push, breakHere)
                    }
                }

                "response.failed" -> {
                    // 失败可能发生在已经流出一部分文本之后：不静默吞掉，
                    // 否则用户看到半截回答、以为模型就答了这么多。
                    val resp = obj.obj("response")
                    failure = resp?.obj("error")?.str("message")
                        ?: obj.obj("error")?.str("message")
                        ?: "服务端返回 response.failed"
                }

                "error" -> {
                    failure = obj.str("message")
                        ?: obj.obj("error")?.str("message")
                        ?: "流式响应返回 error 事件"
                }
            }
        }

        /** 收尾事件里的完整 output：既是兜底（没有 delta 的实现），也是 reasoning item 的来源。 */
        private fun readFinalResponse(
            resp: JsonObject,
            push: (String) -> Unit,
            breakHere: () -> Unit,
        ) {
            val output = resp["output"] as? JsonArray ?: return
            output.forEach { raw ->
                val item = raw as? JsonObject ?: return@forEach
                when (item.str("type")) {
                    "reasoning" -> remember(item)
                    "message" -> reconcileMessage(item, push, breakHere)
                    "function_call" -> {
                        val callId = item.str("call_id").orEmpty().ifBlank { item.str("id").orEmpty() }
                        if (callId.isBlank()) return@forEach
                        // 已经按事件流攒过就不覆盖：流式那份是同一份内容。
                        if (calls.values.any { it.id == callId }) return@forEach
                        calls[callId] = CallAcc().apply {
                            id = callId
                            itemId = item.str("id").orEmpty()
                            name = item.str("name").orEmpty()
                            arguments.append(item.str("arguments").orEmpty())
                        }
                    }
                }
            }
            resp.obj("error")?.str("message")?.takeIf { it.isNotBlank() }?.let { failure = it }
        }

        /** 把一条 message item 的 content 拼成整段文本，再按「同一段」的规则纠正。 */
        private fun reconcileMessage(item: JsonObject, push: (String) -> Unit, breakHere: () -> Unit) {
            val parts = item["content"] as? JsonArray ?: return
            val sb = StringBuilder()
            parts.forEach { raw ->
                val part = raw as? JsonObject ?: return@forEach
                val text = part.str("text").orEmpty()
                if (text.isNotEmpty()) sb.append(text)
            }
            if (sb.isEmpty()) return
            val key = item.str("id").orEmpty().ifBlank { curSeg.ifEmpty { "s0" } }
            reconcileSegment(key, sb.toString(), push, breakHere)
        }

        /**
         * 用服务端给的「这一段全文」纠正手里已经攒下的同一段。
         *
         * 三种情形分开处理，混在一起就会出现用户看到的那两种怪相：
         * - 手里是空的（服务端根本不发 delta）→ 直接补上，不重复；
         * - 手里的比它短（delta 丢了几个字，最常见的是一开头就断）→ 以它为准补全；
         * - 手里的比它长（done 是旧值）→ 不动，增量比它新。
         *
         * 段首的纯空白仍然丢掉：有的网关在正文前先发一个只有空格的 message item，
         * 照收的话每轮回答都以空格开头。
         */
        private fun reconcileSegment(key: String, full: String, push: (String) -> Unit, breakHere: () -> Unit) {
            if (full.isEmpty()) return
            // 这一段到此为止：之后再来的增量不再收（见 [finalized]）。
            finalized += key
            if (curSeg.isEmpty()) curSeg = key
            val seg = segments.getOrPut(key) { StringBuilder() }
            val cur = seg.toString()
            if (cur.isEmpty() && full.isBlank()) return
            if (cur == full) return
            if (cur.startsWith(full)) return
            val fresh = cur.isEmpty()
            seg.setLength(0)
            seg.append(full)
            syncContent()
            onTextChanged(key, fresh, push, breakHere)
        }

        /**
         * 某一段的文本变了：决定它还算不算「界面上这一条气泡」，然后把整条气泡应有的文本推上去。
         *
         * 这才是「正文说两遍」真正该在这里解决的地方。同一个请求里服务端可以给好几个
         * message item，它们的关系只有两种：
         * - **同一段话的另一份**（先吐`当前`，再从头来一遍 `当前沙箱概况：…`）：
         *   换掉界面上这一条的文本，绝不能另开一条——另开就是用户在截图里看到的
         *   「一条写着当前，下一条写着当前沙箱概况」。
         * - **另一段话**（工具调用前后各说一段）：把上一条定稿，另起一条，与时间轴一致。
         *
         * 判据只有文本关系（[OverlapText]），不看 item id：段数怎么拆是网关心情，
         * 按 id 归段的结果就是同一个 bug 换个网关变个样子。
         *
         * [fresh] 表示这是该段的第一段文本：只有这种事件才可能是「新的一段话」的开头，
         * 后续增量与收尾事件的纠正都只往已有判断上贴，不会另开气泡
         * （收尾事件会把历史 item 再走一遍，那时绝不能再开气泡）。
         */
        private fun onTextChanged(key: String, fresh: Boolean, push: (String) -> Unit, breakHere: () -> Unit) {
            val cur = segments[key]?.toString().orEmpty()
            if (key in retired) return
            if (key == settledSeg) {
                if (cur.isNotEmpty()) push(cur)
                return
            }
            if (settledSeg.isEmpty()) {
                if (cur.isNotEmpty()) {
                    settledSeg = key
                    push(cur)
                }
                return
            }
            val prev = segments[settledSeg]?.toString().orEmpty()
            // 这一段还是上一段的开头片段：往下长才知道是「重说」还是「新的一段」。
            // 先别动界面，几毫秒的事，比先贴一遍再删掉好。
            if (OverlapText.undecided(prev, cur)) return
            if (OverlapText.restates(prev, cur)) {
                // 同一段话从头重说（网关重试 / 拆成两个 item 重发）：接管这一条气泡。
                retired += settledSeg
                settledSeg = key
                push(cur)
                return
            }
            if (fresh || !cur.startsWith(prev)) {
                // 另一段话：上一条定稿，另起一条。
                breakHere()
            }
            retired += settledSeg
            settledSeg = key
            push(cur)
        }

        /** 整轮正文 = 各段按到达顺序拼接，但同一段话不写两遍（[OverlapText.fold]）。 */
        private fun syncContent() {
            content.setLength(0)
            content.append(OverlapText.fold(segments.values.map { it.toString() }))
        }

        /** 事件归属的段：item_id 优先，其次 output_index，最后落在当前段上。 */
        private fun segKey(obj: JsonObject, item: JsonObject? = null): String {
            val id = obj.str("item_id").orEmpty().ifBlank { item?.str("id").orEmpty() }
            if (id.isNotBlank()) return id
            val idx = (obj["output_index"] as? JsonPrimitive)?.intOrNull
            if (idx != null) return "s$idx"
            return curSeg.ifEmpty { "s0" }
        }

        private fun remember(item: JsonObject) {
            val id = item.str("id").orEmpty().ifBlank { "reasoning-" + rawItems.size }
            rawItems[id] = item.toString()
        }

        /** 事件里的 item_id / output_index：同一个调用的 added / delta / done 要落到同一条上。 */
        private fun keyOf(obj: JsonObject, item: JsonObject?): String {
            val id = obj.str("item_id").orEmpty().ifBlank { item?.str("id").orEmpty() }
            if (id.isNotBlank()) return id
            val idx = (obj["output_index"] as? JsonPrimitive)?.intOrNull
            return if (idx != null) "o$idx" else "o" + calls.size
        }

        fun toResult(protocol: ApiProtocol): ChatStreamResult {
            failure?.let { throw ChatStreamException(it) }
            val toolCalls = calls.values.mapIndexed { i, acc ->
                ChatToolCall(
                    id = acc.id.ifBlank { "call-$i" },
                    name = acc.name,
                    arguments = acc.arguments.toString().ifBlank { "{}" },
                    itemId = acc.itemId,
                )
            }
            // Responses 没有 finish_reason 字段，自己给一个：上层与界面都按这两个值判断。
            val reason = finish ?: if (toolCalls.isEmpty()) "stop" else "tool_calls"
            return ChatStreamResult(
                content = content.toString(),
                reasoning = reasoning.toString(),
                toolCalls = toolCalls,
                finishReason = reason,
                rawItems = if (protocol == ApiProtocol.RESPONSES) rawItems.values.toList() else emptyList(),
            )
        }
    }

    private class CallAcc {
        var id: String = ""
        var itemId: String = ""
        var name: String = ""
        val arguments = StringBuilder()
    }

    override fun close() {
        runCatching { http.close() }
    }
}

/** 流式请求失败。message 是给用户看的一句话。 */
/**
 * 一次流式调用失败。
 *
 * [code] / [body] 不是为了展示（文案在 message 里已经说人话了），而是为了让上层
 * 能**按服务端的说法纠正自己的请求**：有的网关直接停用了 chat/completions，
 * 有的不接受回传的 reasoning item，这两种都只能从 400 的 body 里看出来。
 * 只按状态码判断会把它们混成同一类「400」，然后一律报错给用户。
 */
class ChatStreamException(
    message: String,
    val code: Int = 0,
    val body: String = "",
) : Exception(message)

/**
 * 服务端明说了「这个端点只收 Responses」。
 *
 * 判据是 body 原话，不是状态码：同样 400，参数错、模型不存在、协议不对全都长一个样。
 * 只看 `responses` 会出现误判（错误文案里常带 `/v1/responses` 的链接），
 * 所以要求它同时提到被停用的那条路径。
 */
private fun ChatStreamException.expectsResponses(): Boolean {
    if (code !in 400..404) return false
    val text = body.lowercase()
    return text.contains("chat_completions_disabled") ||
        (text.contains("/responses") && text.contains("chat/completions"))
}

/**
 * 服务端不认我们回传的 reasoning / function_call item。
 *
 * `store=false` 时这些 item 必须原样带回，但有的中转自己没存过，收到就回
 * 「item not found」。去掉回传内容重试一次即可——丢的是上一轮的隐藏推理，
 * 不是对话本身。
 */
private fun ChatStreamException.rejectsEchoedItems(): Boolean {
    if (code !in 400..422) return false
    val text = body.lowercase()
    if (!text.contains("item")) return false
    return listOf("not found", "invalid", "unknown", "不支持", "找不到", "无效").any { text.contains(it) }
}

/** JSON 取值的小工具：两套协议的解析都要在 `JsonElement?` 上反复取字段。 */
private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * Chat Completions 请求体组装。独立成纯函数是为了单测不用起服务器：
 * 思考字段发错时服务端一声不响地忽略，表现只是「模型还是不想」，
 * 只能靠把真正要发出的 JSON 抓下来核对。
 */
internal object ChatRequest {

    fun build(
        config: CustomModelConfig,
        messages: List<ChatMsg>,
        toolSpecs: List<JsonObject>,
    ): String = buildJsonObject {
        put("model", config.modelId)
        put("stream", true)
        put("temperature", config.temperature.coerceIn(0.0, 2.0))
        put("messages", JsonArray(messages.map { it.toJson() }))
        if (toolSpecs.isNotEmpty()) {
            put("tools", JsonArray(toolSpecs))
            put("tool_choice", "auto")
        }
        // 思考参数（reasoning_effort / enable_thinking 这类）按端点风格平铺。
        ThinkingParams.fields(
            config.baseUrl, config.thinkingStyle, config.thinkingEffort, config.modelId
        ).forEach { (k, v) -> put(k, v) }
    }.toString()

    private fun ChatMsg.toJson(): JsonObject = when (this) {
        is ChatMsg.System -> buildJsonObject {
            put("role", "system"); put("content", content)
        }
        is ChatMsg.User -> buildJsonObject {
            put("role", "user")
            if (images.isEmpty()) {
                put("content", content)
            } else {
                // 多模态：文本 + 每张图一个 image_url part（OpenAI 兼容标准形状，
                // DeepSeek / 通义 / 中转站的读图模型都认）。data URL 或 http 直链都放 url。
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", content)
                    })
                    images.forEach { url ->
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", url) })
                        })
                    }
                })
            }
        }
        is ChatMsg.Assistant -> buildJsonObject {
            put("role", "assistant")
            put("content", content)
            if (toolCalls.isNotEmpty()) {
                put("tool_calls", JsonArray(toolCalls.map { c ->
                    buildJsonObject {
                        put("id", c.id)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", c.name)
                            put("arguments", c.arguments.ifBlank { "{}" })
                        })
                    }
                }))
            }
        }
        is ChatMsg.ToolResult -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", toolCallId)
            put("content", content)
        }
    }
}

/**
 * Responses 请求体组装（`POST /v1/responses`）。
 *
 * 与 Chat Completions 的差别不是命名风格，而是完全不同的三套东西：
 *
 * | | Chat Completions | Responses |
 * | --- | --- | --- |
 * | 系统提示 | `messages[0].role=system` | 顶层 `instructions` |
 * | 对话 | `messages[]` | `input[]`（消息与工具调用 item 混排） |
 * | 工具定义 | `{type:function, function:{...}}` | `{type:function, name, parameters}`（扁平） |
 * | 工具结果 | `{role:tool, tool_call_id}` | `{type:function_call_output, call_id}` |
 * | 流事件 | `choices[].delta` | `response.output_text.delta` 等具名事件 |
 *
 * 这里有两个刻意的取舍：
 * - **`store=false`**：不让服务端留存对话。代价是下一轮必须把完整历史
 *   （含 reasoning item）重新发一遍——我们本来就是全量发的，没有额外成本。
 * - **默认不发 `temperature`**：推理模型（o 系列 / gpt-5）收到它会直接 400，
 *   而「参数不支持」的报错完全看不出是哪个字段的问题。只对明确的老模型发。
 */
internal object ResponsesRequest {

    fun build(
        config: CustomModelConfig,
        messages: List<ChatMsg>,
        toolSpecs: List<JsonObject>,
        /**
         * 是否把上一轮的 reasoning / function_call item 原样回传。
         *
         * 正常必须回传：`store=false` 时服务端手里什么都没有，缺一个就报
         * item not found。个别中转自己没存过、也不接受回传，那种情况由上层
         * 关掉这个开关重试一次——丢掉的是隐藏推理，不是对话本身。
         */
        echoItems: Boolean = true,
    ): String = buildJsonObject {
        put("model", config.modelId)
        put("stream", true)
        // 不存档：这个客户端的会话记录在本机，没必要让第三方端点再存一份。
        put("store", false)

        val instructions = messages.filterIsInstance<ChatMsg.System>()
            .joinToString("\n\n") { it.content }
            .trim()
        if (instructions.isNotEmpty()) put("instructions", instructions)

        put("input", buildJsonArray {
            messages.forEach { m ->
                when (m) {
                    is ChatMsg.System -> Unit
                    is ChatMsg.User -> addAll(m.toItems())
                    is ChatMsg.Assistant -> addAll(m.toItems(echoItems))
                    is ChatMsg.ToolResult -> add(m.toItem())
                }
            }
        })

        if (toolSpecs.isNotEmpty()) {
            put("tools", buildJsonArray { toolSpecs.forEach { add(functionTool(it)) } })
            put("tool_choice", "auto")
        }

        if (ThinkingParams.looksClassic(config.modelId)) {
            put("temperature", config.temperature.coerceIn(0.0, 2.0))
        }
        reasoningEffort(config)?.let { effort ->
            putJsonObject("reasoning") { put("effort", effort) }
        }
    }.toString()

    /**
     * 要不要发思考强度、发哪一档。
     *
     * 默认的「中」不往普通模型上发：Responses 的 `reasoning.effort` 只对推理模型有意义，
     * 别的模型收到多半回一句 400。所以只看两种情况——模型名像推理模型，
     * 或者用户主动把档位调离了默认值（那说明他知道自己在干什么）。
     */
    private fun reasoningEffort(config: CustomModelConfig): String? {
        val effort = ThinkingEffort.of(config.thinkingEffort)
        if (!effort.enabled) return null
        if (ThinkingParams.looksClassic(config.modelId)) return null
        val explicit = config.thinkingEffort != ThinkingEffort.MEDIUM.key
        return if (explicit || looksReasoning(config.modelId)) effort.key else null
    }

    /** 模型名像推理模型。宁可漏判（不发 effort）也不要错判（普通模型收到就 400）。 */
    private fun looksReasoning(modelId: String): Boolean {
        val id = modelId.lowercase()
        return listOf("gpt-5", "o1", "o3", "o4", "codex", "reasoning").any { id.contains(it) }
    }

    /**
     * Chat 形状的 tool spec → Responses 形状。
     *
     * 只搬必须的四个字段，不搬 `strict`：部分兼容实现不认识它，而它一旦被当作
     * 「强制严格 schema」，参数里任何一点点不合规都会变成 400。
     */
    private fun functionTool(spec: JsonObject): JsonObject {
        val fn = spec.obj("function") ?: return spec
        return buildJsonObject {
            put("type", "function")
            fn.str("name")?.let { put("name", it) }
            fn.str("description")?.let { put("description", it) }
            put("parameters", fn["parameters"] ?: buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { })
            })
        }
    }

    private fun ChatMsg.User.toItems(): List<JsonObject> = listOf(buildJsonObject {
        put("role", "user")
        if (images.isEmpty()) {
            put("content", content)
        } else {
            // Responses 的 part 名字与 chat 不一样：input_text / input_image，
            // 且 image_url 是字符串而不是 {url: ...} 对象。
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", "input_text")
                    put("text", content)
                })
                images.forEach { url ->
                    add(buildJsonObject {
                        put("type", "input_image")
                        put("image_url", url)
                    })
                }
            })
        }
    })

    private fun ChatMsg.Assistant.toItems(echoItems: Boolean): List<JsonObject> = buildList {
        // reasoning item 必须原样带回：store=false 时服务端没有上一轮的上下文，
        // 加密推理内容只在客户端手里，少一个下一轮就报「item 找不到」。
        if (echoItems) {
            rawItems.forEach { raw ->
                val item = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
                if (item?.str("type") == "reasoning") add(item)
            }
        }
        if (content.isNotBlank()) {
            add(buildJsonObject {
                put("role", "assistant")
                put("content", content)
            })
        }
        toolCalls.forEach { c ->
            add(buildJsonObject {
                put("type", "function_call")
                if (c.itemId.isNotBlank()) put("id", c.itemId)
                put("call_id", c.id)
                put("name", c.name)
                put("arguments", c.arguments.ifBlank { "{}" })
            })
        }
    }

    private fun ChatMsg.ToolResult.toItem(): JsonObject = buildJsonObject {
        put("type", "function_call_output")
        put("call_id", toolCallId)
        put("output", content)
    }
}
