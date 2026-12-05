package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.AgentTool
import cn.cloudbuddy.app.data.agent.CloudTools
import cn.cloudbuddy.app.data.agent.ProgressTracker
import cn.cloudbuddy.app.data.agent.ToolArgs
import cn.cloudbuddy.app.data.agent.ToolCallRecord
import cn.cloudbuddy.app.data.agent.ToolContext
import cn.cloudbuddy.app.data.agent.ToolRegistry
import cn.cloudbuddy.app.data.agent.ToolResult
import cn.cloudbuddy.app.data.agent.ToolSafety
import cn.cloudbuddy.app.data.agent.ToolStatus
import ai.koog.agents.core.tools.ToolRegistry as KoogRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import cn.cloudbuddy.app.data.skill.LocalSkillStore
import cn.cloudbuddy.app.data.skill.LocalSkill
import cn.cloudbuddy.app.data.skill.SkillPrompt
import cn.cloudbuddy.app.data.net.CloudException
import cn.cloudbuddy.app.data.net.ApiProtocol
import cn.cloudbuddy.app.data.agent.OutputMeter
import cn.cloudbuddy.app.data.agent.CustomModelConfig
import cn.cloudbuddy.app.data.agent.AgentTurn
import cn.cloudbuddy.app.data.agent.AgentMemory
import cn.cloudbuddy.app.data.agent.SummaryMemory
import cn.cloudbuddy.app.data.agent.AgentReply
import cn.cloudbuddy.app.data.agent.CompactResult
import cn.cloudbuddy.app.data.agent.SandboxToolEvent
import cn.cloudbuddy.app.data.agent.AgentSession
import cn.cloudbuddy.app.data.agent.AgentRuntime
import cn.cloudbuddy.app.data.agent.CompressPolicy
import cn.cloudbuddy.app.data.agent.ContextBudget
import cn.cloudbuddy.app.data.sandbox.SandboxExec
import cn.cloudbuddy.app.data.model.ChatRole
import cn.cloudbuddy.app.data.settings.McpServer
import cn.cloudbuddy.app.data.settings.AppSettings
import cn.cloudbuddy.app.data.settings.TodoBoard

/**
 * 一个会话的 agent 运行时。
 *
 * **会话隔离是这个类的核心职责**：沙箱是按会话分配的，所以 endpoint/token、
 * 工具集、对话历史都必须绑定 conversationId。切会话时拿到的必须是另一份实例，
 * 否则命令会跑到别的沙箱里去。
 *
 * 对话引擎是自研的 [OpenAiStreamClient]（不借道 Koog）：Koog 不解析
 * `reasoning_content`、思考参数塞不进请求体，还把最终文本之外的一切关在框架里。
 * 自研循环把思考、工具调用、最终回答全部拿到手，逐段回调给上层。
 *
 * 工具框架（[AgentTool] / [ToolRegistry] / [ProgressTracker] / [ToolArgs]）
 * 移植自 DSH-Watch（GPL-3.0，见 NOTICE）：工具自描述、参数宽容解析、
 * 无进展检测替代固定步数上限。
 */
class SessionAgent(
    val conversationId: String,
    private val exec: SandboxExec,
    /** 该会话沙箱的 envd 网关地址。换了会话就等于换了沙箱，不能复用实例。 */
    val endpoint: String,
    private val token: String,
    val config: CustomModelConfig,
    /** token 过期时向云端换新（72 小时有效期），由上层注入以免这里认识 Repository。 */
    private val tokenRefresher: suspend () -> String? = { null },
    private val memory: AgentMemory = AgentMemory.None,
    /**
     * 会话里模型被调用了几次的计数（见 [OutputMeter]）。
     *
     * 存的是「调了几次模型」，不是「执行了几个步骤」：中转站限制的口径是前者，
     * 到点之后要把整段历史压成一份摘要（见 [CompressPolicy.outputs]）。
     */
    private val outputs: OutputMeter = OutputMeter.None,
    /**
     * 一段思考想完时的回调（一次流式请求一段；工具循环里可能有多段）。
     * 上层用它把思考消息定稿。不思考的模型不会触发。
     */
    private val onThought: (String) -> Unit = {},
    private val onToolEvent: (SandboxToolEvent) -> Unit = {},
    /** 每条命令执行完的完整回执，交给上层写命令日志（终端窗口）。 */
    private val onExecuted: (String, Long, SandboxExec.Result) -> Unit = { _, _, _ -> },
    /** 流式增量：THOUGHT / ASSISTANT 逐字回调，上层做实时显示。 */
    private val onDelta: (ChatRole, String) -> Unit = { _, _ -> },
    /**
     * 一段新正文开始（第二参数为真表示上一段作废：整轮重来）。
     * 上层靠它把「接着写」与「从头重说」分开，否则重试会在屏幕上留下两遍正文。
     */
    private val onStreamRestart: (ChatRole, Boolean) -> Unit = { _, _ -> },
    /**
     * 服务端纠正了某一段的全文（`output_text.done` / message item）：**整段替换**，
     * 不是追加。有的网关把正文拆成「开头几个字符走 delta、其余走 done」，
     * 只按增量拼的话屏幕上会停在开头那几个字符（用户看到的是正文前面的两个星号）。
     */
    private val onLive: (ChatRole, String) -> Unit = { _, _ -> },
    /**
     * 这一段正文说完了（不会再增长）：上层把打字光标收掉。
     *
     * 模型说完一句过渡话往往就转去调工具，工具可能跑几十秒。不收光标，用户看到的
     * 是「下一个步骤已经在跑了，上一段却还在写」。只在还要继续这一轮时回调。
     */
    private val onContentEnd: () -> Unit = {},
    /** 本机技能库；为空表示这条 agent 不带技能（旧构造点、单测）。 */
    private val skills: LocalSkillStore? = null,
    /** 本机直连的 MCP 服务器；连接在第一次发消息时建立。 */
    private val mcpServers: () -> List<McpServer> = { emptyList() },
    /** 多步任务清单；为空时 todo_write 不可用。 */
    private val todos: TodoBoard? = null,
    /**
     * 服务端纠正了协议（比如端点停用了 Chat Completions）时回调。
     * 上层用它把结论写回配置，下一条消息就不用再撞一次 400。
     */
    private val onProtocolLearned: (ApiProtocol) -> Unit = {},
    /**
     * 压缩上下文的进行状态：压之前给一句说明，压完（无论成败）给空串。
     *
     * 自动压缩发生在「这一轮的第一个请求之前」，那时界面上还没有任何产出，
     * 不告诉用户就只能看着一个不动的光标等几十秒。
     */
    private val onCompacting: (String) -> Unit = {},
    /** 摘要写进消息流之后回调：界面靠它把摘要卡立刻摆出来。 */
    private val onSummary: (String) -> Unit = {},
) : AgentSession {

    /** 本轮执行过的工具摘要，供 [onToolEvent] 之外的持久化使用。 */
    private val toolNotes = ArrayList<String>()

    /** 工具调用的配对号自增源：界面靠它把「结束」对到正确的那个「开始」上。 */
    private var toolCallSeq = 0

    /** 懒建的流式客户端（ktor HttpClient 连接池跨轮复用）。 */
    private val llm = LazyClient()

    /** 本轮是否已经动过沙箱。动过就不能自动重试，否则副作用会执行两次。 */
    @Volatile
    private var sandboxTouched = false

    /** MCP 连接在首次使用时建立；失败不阻塞对话，只记一条问题。 */
    private val mcp = LocalMcp()
    private var mcpSession: LocalMcp.Session? = null
    private var mcpSignature: String = ""

    /** 本轮启用的技能；每次 send 时重算，用户刚导入的技能下一轮就能用。 */
    private var activeSkills: List<LocalSkill> = emptyList()

    /**
     * 工具执行上下文。一条会话一个沙箱，所以这里只有一份，不需要按会话切目录。
     *
     * 工具开始 / 结束时把「动过沙箱」记下来：这一位决定失败能否自动重试。
     */
    private val ctx = ToolContext(
        conversationId = conversationId,
        exec = exec,
        endpoint = endpoint,
        initialToken = token,
        tokenRefresher = tokenRefresher,
        onExecuted = onExecuted,
        todos = todos,
    )

    /** 内置工具表（云端沙箱版：shell / 文件 / 任务清单）。 */
    private val builtin = ToolRegistry()

    /**
     * 跑一轮对话：流式请求 → 有工具调用就执行 → 带着结果再问 → 直到出最终回答。
     *
     * 停止条件由 [ProgressTracker] 判「还在不在往前走」，不再只看步数：
     * 步数和任务复杂度无关，而原地打转的模型用多少步都是在烧 token。
     */
    override suspend fun send(userText: String, imageUrls: List<String>, displayText: String): AgentReply {
        if (!config.usable) {
            return AgentReply("自定义模型未配置完整：需要接口地址、API Key 与模型 ID。请到「设置 → 自定义模型」补齐。")
        }

        toolNotes.clear()
        sandboxTouched = false
        // 每轮重算启用的技能：用户刚在设置里加/停的技能，这一轮就该生效。
        // 读目录是阻塞 IO，放到 IO 线程，别让首字延迟里混进文件操作。
        activeSkills = if (skills == null) emptyList() else withContext(Dispatchers.IO) { skills.enabled() }
        // **先把这一问落盘**，再开始跑。
        //
        // 以前是整轮成功结束时才把「提问 + 回答」一起写进历史，后果是：跑长任务
        // （看仓库、装依赖动辄几十秒）时用户退出去再进来，任务还没跑完，
        // 磁盘上什么都没有 —— 会话看起来是空的，用户会以为消息被吞了。
        remember(AgentTurn(fromUser = true, text = userText, display = displayText))

        var attempt = 0
        var lastError: Exception? = null
        while (attempt <= MAX_RETRIES) {
            try {
                // attempt > 0 说明上一次流到一半失败了：让上层把那段半截作废，别叠成两份。
                return runOnce(userText, imageUrls, retryOfFailedAttempt = attempt > 0)
            } catch (e: CancellationException) {
                // 用户点停止：不是错误，原样往上抛让上层安静收尾。
                // 但要留一条痕迹：重进这个会话时得能看出这轮是被中断的，而不是凭空少一段。
                remember(AgentTurn(fromUser = false, text = INTERRUPTED, error = true))
                throw e
            } catch (e: Exception) {
                lastError = e
                // 只有「还没碰过沙箱」时才敢重试：一旦执行过工具，重跑会把
                // 写文件、删文件这类操作做第二次，比直接失败危险得多。
                if (sandboxTouched || !isRetryable(e)) break
                attempt++
                if (attempt > MAX_RETRIES) break
                delay(RETRY_BASE_MS * attempt)
            }
        }
        val msg = lastError?.message ?: lastError?.let { it::class.simpleName } ?: "未知错误"
        val text = "调用自定义模型失败：$msg"
        // 失败同样要落盘：用户重进时至少能看到「这条发过、当时失败了」。
        // 标成 error 之后，下一轮回放会跳过它（模型不该把报错当成自己说过的话）。
        remember(AgentTurn(fromUser = false, text = text, error = true))
        return AgentReply(text)
    }

    /** 真正跑一轮；异常交由 [send] 决定是否重试。 */
    private suspend fun runOnce(
        userText: String,
        imageUrls: List<String> = emptyList(),
        /** 这是上一次失败后的重跑：上次流到一半的正文作废，屏幕上不该留两份。 */
        retryOfFailedAttempt: Boolean = false,
    ): AgentReply {
        val client = llm.getOrCreate { OpenAiStreamClient() }

        // 工具表 = 内置沙箱工具 + 技能读取 + MCP 远端工具。
        // MCP 是外部依赖，连不上只是少一批工具，不能让整轮对话失败（见 [ensureMcpTools]）。
        // 模型设置了「不能工具调用」时整表不下发：不支持 function calling 的
        // 端点收到 tools 会直接 400，纯聊天模型也不该被引诱去编工具名。
        val tools = buildTools()
        val toolSpecs = if (config.enableTools) tools.map { ToolRegistry.specOf(it) } else emptyList()
        // 同时按原名与归一化名注册：模型可能把 MCP 工具写成 `server.tool`，
        // 而执行时要能按原样找到它。
        val toolMap = buildMap {
            tools.forEach { t ->
                put(t.name, t)
                put(ToolRegistry.normalizeName(t.name), t)
            }
        }

        // 消息表：系统提示 + 历史（回放窗口）+ 本轮输入。
        val messages = ArrayList<ChatMsg>()
        messages.add(ChatMsg.System(systemPrompt()))
        // 开轮前先看预算：历史太长就先压成摘要，再按窗口取（见 compressHistory）。
        var history = memory.load(conversationId).filterNot { it.error }
        history = compressHistory(history)
        val replay = if (history.lastOrNull()?.let { it.fromUser && it.text == userText } == true) {
            history.dropLast(1)
        } else {
            history
        }
        for (t in replayWindow(replay)) {
            if (t.fromUser) {
                messages.add(ChatMsg.User(t.text))
            } else {
                // 工具摘要附在回答前，让模型接着上一轮的进度做事。
                val text = if (t.note.isNullOrBlank()) t.text else "（上轮调用：${t.note}）\n${t.text}"
                messages.add(ChatMsg.Assistant(text))
            }
        }
        // 「每条消息之前」的片段贴在这里：它本来就该紧挨着用户这句话。
        // 塞进系统提示词的话，隔着整段历史，模型很容易当耳旁风。
        val input = config.userPrefix.takeIf { it.isNotBlank() }
            ?.let { "$it\n\n$userText" }
            ?: userText
        // 图片只在当前轮直发（读图模型的多模态消息）；历史轮不回放图片，
        // 需要长期引用的图片证据走沙箱文件，模型可以按路径再读。
        messages.add(ChatMsg.User(input, imageUrls))

        // 硬顶只防病态情况（模型无休止地要工具），真正的停止判据是「没有新进展」。
        // 上限跟设置页共用同一个常量：设置里能填到 1000，这里却裁到 200，
        // 用户调大之后照样在第 200 步被硬停，还会看到「已连续执行 200 步」。
        val hardCeiling = config.maxIterations.coerceIn(1, AppSettings.MAX_ITERATIONS_CAP)
        val tracker = ProgressTracker()
        var step = 0
        var answer = ""
        var stalled: String? = null
        var hitCeiling = false

        while (true) {
            // 数一次「模型输出」：中转站按这个数限流，到点了 compressHistory 会整体压一次。
            outputs.bump(conversationId)
            // 告诉上层「接下来这段正文是新的一段」。
            // 重试时是「从头重说」，让上层覆盖上一段；工具循环推进时是「另说一段」，
            // 让上层把上一段定稿、新的一段另起一条——两种都不能靠增量自己判断。
            runCatching { onStreamRestart(ChatRole.ASSISTANT, retryOfFailedAttempt && step == 0) }
            val result = client.stream(
                config, messages, toolSpecs,
                onReasoningDelta = { seg -> runCatching { onDelta(ChatRole.THOUGHT, seg) } },
                onContentDelta = { seg -> runCatching { onDelta(ChatRole.ASSISTANT, seg) } },
                onProtocolLearned = onProtocolLearned,
                onContentFinal = { full -> runCatching { onLive(ChatRole.ASSISTANT, full) } },
                // 同一个请求里模型又开了另一段正文（工具调用前后各说一段）：
                // 让上层把上一条定稿、新的一条另起，而不是接在上一段后面。
                onContentBreak = { runCatching { onStreamRestart(ChatRole.ASSISTANT, false) } },
            )
            // 这段思考想完了：定稿上层正在流式显示的思考消息。
            if (result.reasoning.isNotBlank()) runCatching { onThought(result.reasoning) }

            if (result.toolCalls.isEmpty()) {
                answer = result.content
                break
            }
            // 这一段正文到此为止：后面是工具执行，可能几十秒。不收光标，界面上就是
            // 「工具已经在跑、上一段却还在写」。下一次请求开头的 onStreamRestart
            // 修不了这个——它要到工具跑完之后才发生。
            runCatching { onContentEnd() }
            step++

            // 协议要求：带工具调用的 assistant 消息要和工具结果一起回传。
            // rawItems 是 Responses 的推理 item（store=false 时必须原样带回）。
            messages.add(ChatMsg.Assistant(result.content, result.toolCalls, result.rawItems))
            val records = executeTools(result.toolCalls, toolMap)
            for ((i, call) in result.toolCalls.withIndex()) {
                messages.add(ChatMsg.ToolResult(call.id, records[i].result))
            }

            // 停滞判定可以关（设置里的「停滞自动停止」）：探索期的连续失败
            // 是正常步态，把它判成卡住等于提前收工。关掉后仍受 hardCeiling 约束。
            val verdict = tracker.record(records, stallDetection = config.stallGuard)
            // 单轮跑久了也要收一收：这一步的工具输出动辄几万字符，而下次请求要把
            // 本轮全部工具结果重发一遍。只折**较早**的那几次，最近几步原样留着——
            // 模型正在用的那几条线索不能被抽走。
            //
            // 触发点固定，不跟设置里的三个压缩阈值走：那三个数管的是**上下文总量**，
            // 用户把它调大是为了少压几次历史，不该顺带让单轮里的工具输出无限膨胀。
            if (step >= FOLD_FROM_STEP) foldEarlyToolOutputs(messages)
            if (verdict is ProgressTracker.Verdict.Stalled) {
                stalled = verdict.reason
                answer = result.content.ifBlank { answer }
                break
            }
            if (step >= hardCeiling) {
                hitCeiling = true
                answer = result.content
                break
            }
        }

        if (stalled != null) {
            answer = buildString {
                if (answer.isNotBlank()) append(answer).append("\n\n")
                append("（已停下：").append(stalled)
                append("可以补充信息、换个说法，或直接告诉我下一步做什么。）")
            }
        } else if (hitCeiling) {
            answer = buildString {
                if (answer.isNotBlank()) append(answer).append("\n\n")
                append("（已连续执行 ").append(hardCeiling)
                append(" 步仍未结束，已停下。任务可能过于复杂，建议拆成几步来做。）")
            }
        }

        // 只写回答：提问已经在 [send] 开头写过了。这一轮真正跑完，才算有了「回复」。
        remember(
            AgentTurn(
                fromUser = false,
                text = answer,
                note = toolNotes.distinct().takeIf { it.isNotEmpty() }?.joinToString("；"),
            )
        )

        return AgentReply(answer, toolNotes.distinct())
    }

    /**
     * 执行一批工具调用。
     *
     * 逐个串行执行，理由和协议无关：同一轮里的调用几乎总是有前后依赖
     * （先 grep 再 read 命中的文件），并行反而让结果更难解释；
     * 而沙箱命令本身已经是并行度很低的重活，并行调用省不下多少时间。
     *
     * 任何失败都变成一段**可操作**的文本回给模型，不往上抛异常：
     * 工具调用出错是 agent 的常态，抛出去会让整轮对话白跑。
     */
    private suspend fun executeTools(
        calls: List<ChatToolCall>,
        toolMap: Map<String, AgentTool>,
    ): List<ToolCallRecord> {
        val out = ArrayList<ToolCallRecord>(calls.size)
        for (call in calls) {
            val displayName = ToolRegistry.normalizeName(call.name)
            val tool = toolMap[displayName] ?: toolMap[call.name]
            if (tool == null) {
                reportToolCall(displayName, "没有这个工具", failed = true)
                out.add(
                    ToolCallRecord(
                        id = call.id,
                        name = displayName,
                        arguments = call.arguments,
                        status = ToolStatus.FAILED,
                        summary = call.name,
                        result = "没有名为「${call.name}」的工具。可用工具：" +
                            toolMap.keys.distinct().joinToString("、") { it },
                    )
                )
                continue
            }

            // 参数解析：模型给的 JSON 可能带裸换行、也可能被输出上限截断。
            // 这两种必须给出**可操作**的说明，而不是回退成空对象后报「缺少 path 参数」——
            // 那会把真正的原因彻底盖住。
            val parsed = ToolArgs.parse(call.arguments)
            if (parsed !is ToolArgs.Result.Ok) {
                reportToolCall(tool.name, "参数无法解析", failed = true)
                out.add(
                    ToolCallRecord(
                        id = call.id,
                        name = tool.name,
                        arguments = call.arguments,
                        status = ToolStatus.FAILED,
                        summary = call.arguments.replace('\n', ' ').take(80),
                        result = ToolArgs.explain(parsed),
                    )
                )
                continue
            }

            val args: JsonObject = parsed.args
            val summary = runCatching { tool.summarize(args) }.getOrDefault("")
            // 走到这里就要真的碰沙箱了：这一位置 true 之后，本轮失败不再自动重试
            // （重跑会把写文件、删文件这类副作用做第二次）。
            sandboxTouched = true
            val callId = "t" + (++toolCallSeq)
            onToolEvent(
                SandboxToolEvent(tool.name, summary.ifBlank { tool.name }, true, callId = callId)
            )
            val startedAt = System.currentTimeMillis()
            val result = runCatching { tool.execute(args, ctx) }
                .getOrElse { t ->
                    if (t is CancellationException) throw t
                    ToolResult.fail("执行异常：${t.javaClass.simpleName}: ${t.message}")
                }
            // 结束事件要带上输出正文：界面点开工具行时显示的就是它。
            // 云端会话从 ACP 的 content 里拿，本机这边只能由这里带出去。
            onToolEvent(
                SandboxToolEvent(
                    tool.name,
                    summary.ifBlank { tool.name },
                    false,
                    failed = !result.ok,
                    callId = callId,
                    output = result.content,
                )
            )
            val record = ToolCallRecord(
                id = call.id,
                name = tool.name,
                arguments = call.arguments,
                status = if (result.ok) ToolStatus.SUCCESS else ToolStatus.FAILED,
                summary = summary,
                result = result.content,
                artifact = if (result.ok) result.artifact else "",
                elapsedMs = System.currentTimeMillis() - startedAt,
            )
            out.add(record)
            // 工具输出进「上轮调用」摘要：下一轮的模型能看出自己上次读到了什么，
            // 不必为了同一个信息重跑一遍命令。
            if (result.ok) {
                toolNotes.add(tool.name + ": " + summary.take(60) + " → " + oneLine(result.content).take(120))
            }
        }
        return out
    }

    /**
     * 补一对「开始 / 结束」事件。
     *
     * 用于**根本没跑起来**的调用（工具名不存在、参数解析不出来）。
     * 不发的话界面上什么也不会出现，用户只看到模型在自言自语；
     * 而这些恰恰是最需要被看见的失败——模型正在编一个不存在的工具名。
     */
    private fun reportToolCall(name: String, detail: String, failed: Boolean) {
        val callId = "t" + (++toolCallSeq)
        runCatching { onToolEvent(SandboxToolEvent(name, detail, true, callId = callId)) }
        runCatching {
            onToolEvent(
                SandboxToolEvent(name, detail, false, failed = failed, callId = callId, output = detail)
            )
        }
    }

    /** 把多行输出压成一行，用在摘要里 */
    private fun oneLine(s: String): String = s.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()

    /**
     * 组装本轮的工具表。
     *
     * 技能与 MCP 的工具来源各不相同（Koog 描述符 / 远端 schema），
     * 统一包成 [AgentTool] 之后引擎侧只剩一种处理路径。
     */
    private suspend fun buildTools(): List<AgentTool> {
        val out = ArrayList<AgentTool>(16)
        out += builtin.tools
        if (activeSkills.isNotEmpty() && skills != null) {
            out += LocalSkillTools(skills).registry().tools.map { it.asAgentTool() }
        }
        out += ensureMcpTools().tools.map { it.asAgentTool() }
        return out
    }

    /**
     * 建立（或复用）MCP 连接并返回它的工具表。
     *
     * 三条原则：
     * 1. **失败不抛出**——MCP 服务器是别人的服务，挂了不该让整轮对话发不出去；
     * 2. **按配置签名缓存**——每次发消息都重连会把 SSE 长连接反复建断，既慢又费电；
     * 3. **配置变了就重连**——用户改了 url 或勾掉一条，下一轮必须按新的来。
     */
    private suspend fun ensureMcpTools(): KoogRegistry {
        val wanted = mcpServers().filter { it.enabled && it.local }
        val signature = wanted.joinToString("|") { it.id + it.raw }
        if (signature.isEmpty()) {
            if (mcpSession != null) {
                mcp.close()
                mcpSession = null
                mcpSignature = ""
            }
            return KoogRegistry.EMPTY
        }
        if (mcpSession != null && signature == mcpSignature) return mcpSession!!.registry

        mcp.close()
        val session = try {
            withContext(Dispatchers.IO) { mcp.connect(wanted) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 连都连不上（例如 DNS 挂了）：当作一条问题记下来，工具表为空。
            LocalMcp.Session(KoogRegistry.EMPTY, emptyList(), listOf("MCP 连接失败：" + (e.message ?: "未知错误")))
        }
        mcpSession = session
        mcpSignature = signature
        // 问题写进本轮的工具摘要：用户能在折叠条里看到「为什么这个工具没出现」，
        // 而不用去翻 logcat。
        session.problems.forEach { toolNotes.add("mcp: " + it) }
        return session.registry
    }

    /**
     * 系统提示 = 角色与沙箱规则 + 提示词片段 + 可用技能清单 + 任务清单。
     *
     * 技能只放「名字 + 一句话」，正文等模型调 `use_skill` 再读（渐进披露）：
     * 一条技能动辄上万字，十来条全塞进来，每轮都白付这份 token。
     * 任务清单相反，很短且必须每轮都看见，所以整份放进来。
     */
    private fun systemPrompt(): String {
        val base = config.effectiveSystemPrompt
        val skillBrief = SkillPrompt.brief(activeSkills)
        val todo = todos?.render(conversationId).orEmpty()
        return buildString {
            append(base)
            if (skillBrief.isNotBlank()) append("\n\n").append(skillBrief)
            if (todo.isNotBlank()) append("\n\n").append(todo)
        }
    }

    /**
     * 判断异常值不值得重试。
     *
     * 鉴权失败、模型不存在、参数非法这类重试多少次都一样，只会浪费用户的钱和时间；
     * 网络抖动、超时、5xx 才是重试能救的。
     */
    private fun isRetryable(e: Exception): Boolean {
        val msg = (e.message ?: "").lowercase()
        if (msg.contains("401") || msg.contains("403") || msg.contains("unauthorized") ||
            msg.contains("invalid api key") || msg.contains("invalid_api_key") ||
            msg.contains("404") || msg.contains("model not found") ||
            msg.contains("400") || msg.contains("invalid_request")
        ) {
            return false
        }
        return msg.contains("timeout") || msg.contains("timed out") ||
            msg.contains("connection") || msg.contains("socket") ||
            msg.contains("unreachable") || msg.contains("502") ||
            msg.contains("503") || msg.contains("504") || msg.contains("429") ||
            e is java.io.IOException
    }

    /**
     * 往消息流里追加一条。
     *
     * 只追加、不重写整段：落盘的是完整消息流（思考与工具过程都在里面），
     * 整体覆盖会让那些过程消息在每次写历史时被抹掉——重进会话就只剩问答两行，
     * 正是「会话像是被人删过一半」的来源。上下文长度由回放窗口截取。
     */
    private fun remember(turn: AgentTurn) {
        memory.append(conversationId, turn)
    }

    /**
     * 开轮前按预算压缩历史。
     *
     * 两个触发来源，压法不同：
     * - **模型调用次数到点**（[CompressPolicy.outputs]）：整段历史都压成摘要，一段原文都不留。
     *   中转站限制的是「这个会话还能输出几次」，这时候要的是最短的上下文——
     *   留几轮原文等于把刚数满的那一段又带上路。
     * - **轮数 / 长度超了**：只压早期，留最近 [CompressPolicy.keepTurns] 轮原文，
     *   让模型知道「刚才说到哪」。
     */
    private suspend fun compressHistory(history: List<AgentTurn>): List<AgentTurn> {
        val policy = config.compress
        val whole = ContextBudget.overOutputs(policy, outputs.count(conversationId))
        if (!whole && !ContextBudget.overHistory(policy, history)) return history
        val slice = ContextBudget.slice(history, if (whole) 0 else policy.keepTurns) ?: return history
        // 没有能存摘要的实现就放弃：压了但不落盘，下一轮重进会话又要重压一遍，
        // 等于每次开轮白花一次请求。
        val mem = memory as? SummaryMemory ?: return history
        val client = llm.getOrCreate { OpenAiStreamClient() }
        // 从这一刻到摘要落盘，界面上不会有任何产出：先把「正在压缩」摆出来。
        // 放在 try 外面前一句、finally 里清，是因为压缩失败时这一行也得收回去——
        // 留着它，用户会以为还在压，实际上已经跳过去接着请求了。
        runCatching { onCompacting(compactNotice(slice.first, whole)) }
        val summary = try {
            ContextCompressor { client }
                .summarize(config, slice.first, midTurn = false)
        } finally {
            runCatching { onCompacting("") }
        }
        // 压缩失败（限流、网络、模型不听话）就照常继续：这是优化，不是必经步骤。
        if (summary.isNullOrBlank()) return history
        mem.appendSummary(conversationId, summary)
        // 摘要进历史了，也告诉界面一声：这一条只有回放时才读得到的话，
        // 用户当场看到的就是「压缩中」消失、列表里什么也没多。
        runCatching { onSummary(summary) }
        // 压完才清零：上面那一整段已经被这份摘要替代，从现在起算的是新的一段上下文。
        // 失败时**不**清零——下一轮还会再试，总比一直挂着超高计数继续请求要好。
        if (whole) outputs.reset(conversationId)
        // 摘要落盘后重新派生一次：回放从最后一条摘要开始，等于那段历史已经被它替换掉了。
        return mem.load(conversationId).filterNot { it.error }
    }

    /**
     * 「正在压缩」那一行的文案。
     *
     * 带上轮数与体积，而不是干巴巴一句「压缩中」：用户得能判断这一下要等多久、
     * 值不值得等（一万字符和二十万字符差着数量级）。整段压缩时说明口径不同——
     * 那是「连最近几轮也不留」，需要让用户知道压完模型会忘掉刚才的原文。
     */
    private fun compactNotice(compressed: List<AgentTurn>, whole: Boolean): String {
        val rounds = (compressed.size + 1) / 2
        val wan = (ContextBudget.estimateChars(compressed) / 1000).coerceAtLeast(1)
        return if (whole) {
            "正在压缩上下文…（把前面 $rounds 轮整体换成一份摘要，压完重新计次）"
        } else {
            "正在压缩上下文…（$rounds 轮 · 约 $wan 千字符 → 一份摘要，最近几轮保留原文）"
        }
    }

    /**
     * 折叠本轮较早的工具输出。
     *
     * 不是摘要：工具输出是「模型需要时能重看」的东西，压成一段概括反而会骗它。
     * 这里只把正文截短并标明「原有多少字符、怎么再看」——省下的是 token，
     * 保留的是「这一步跑过什么、成没成」这个事实。
     */
    private fun foldEarlyToolOutputs(
        messages: MutableList<ChatMsg>,
        keepRecent: Int = FOLD_KEEP_RESULTS,
    ) {
        val toolIndexes = messages.indices.filter { messages[it] is ChatMsg.ToolResult }
        if (toolIndexes.size <= keepRecent) return
        for (i in toolIndexes.dropLast(keepRecent)) {
            val result = messages[i] as? ChatMsg.ToolResult ?: continue
            if (result.content.length <= FOLD_KEEP_CHARS) continue
            messages[i] = result.copy(
                content = result.content.take(FOLD_KEEP_CHARS) +
                    "\n…（本条输出已折叠：原 ${result.content.length} 字符，需要时重新读文件或再执行一次命令）"
            )
        }
    }

    /**
     * 只回放最近若干轮，避免上下文无限膨胀把模型打爆。
     *
     * 截断必须对齐到用户提问开头：留下一条孤零零的 assistant，模型会以为自己
     * 刚说完话没人接，回放出来就是「自问自答」。
     *
     * **摘要例外**：它也是一条 assistant 记录，但它代表的是前面几十轮——
     * 把它当「孤零零的回答」裁掉，等于压缩白做（模型看到的还是压之前那段残史，
     * 而且这一次连被压掉的部分都没有了）。所以带 [AgentTurn.summary] 的必须留着。
     */
    private fun replayWindow(turns: List<AgentTurn>): List<AgentTurn> {
        // 摘要永远带上：它代表摘要之前的一切，本身只有几百字，被窗口裁掉最亏。
        val head = if (turns.firstOrNull()?.summary == true) listOf(turns.first()) else emptyList()
        val rest = if (head.isEmpty()) turns else turns.drop(1)
        val keep = config.contextTurns.coerceIn(1, 50) * 2
        var window = if (rest.size <= keep) rest else rest.takeLast(keep)
        while (window.size > 1 && !window.first().fromUser) window = window.drop(1)
        return if (head.isEmpty()) window else head + window
    }

    /**
     * 换会话或退出时释放。
     *
     * **不能在这里清历史**：消息流是用户唯一的会话记录（云端那条是空的），
     * 清掉就再也找不回来。这里只放内存里的 HTTP 连接。
     */
    fun close() {
        llm.close()
        mcp.close()
        mcpSession = null
    }

    private companion object {
        const val MAX_RETRIES = 2
        const val RETRY_BASE_MS = 800L

        /** 折叠时保留最近几条工具输出不动的条数。 */
        const val FOLD_KEEP_RESULTS = 4

        /** 第几步之后开始折叠较早的工具输出（与设置里的压缩阈值无关，见调用处说明）。 */
        const val FOLD_FROM_STEP = 8

        /** 折叠后每条输出保留多少字符（够看清「是什么、结论是什么」）。 */
        const val FOLD_KEEP_CHARS = 2_000

        /** 被用户停止时留在历史里的那句话；重进会话能看出这轮没跑完。 */
        const val INTERRUPTED = "（本轮已中断，可重新发送）"
    }
}

/**
 * 懒建的流式客户端。
 *
 * 不用 `by lazy` 是为了能在 [SessionAgent.close] 里主动关掉：`by lazy` 分不清
 * 「还没建」和「已经关了」，强行取值反而会白建一个连接池出来。
 */
private class LazyClient {
    @Volatile
    private var client: OpenAiStreamClient? = null

    fun getOrCreate(factory: () -> OpenAiStreamClient): OpenAiStreamClient =
        client ?: synchronized(this) { client ?: factory().also { client = it } }

    fun close() {
        val c = synchronized(this) { client.also { client = null } } ?: return
        runCatching { c.close() }
    }
}

class SessionAgentHub(
    private val exec: SandboxExec,
    private val settings: AppSettings,
) : AgentRuntime {

    private val agents = ConcurrentHashMap<String, SessionAgent>()

    override fun get(
        conversationId: String,
        endpoint: String,
        token: String,
        config: CustomModelConfig,
        tokenRefresher: suspend () -> String?,
        onThought: (String) -> Unit,
        onToolEvent: (SandboxToolEvent) -> Unit,
        onExecuted: (String, Long, SandboxExec.Result) -> Unit,
        onDelta: (ChatRole, String) -> Unit,
        onStreamRestart: (ChatRole, Boolean) -> Unit,
        onLive: (ChatRole, String) -> Unit,
        onContentEnd: () -> Unit,
        onCompacting: (String) -> Unit,
        onSummary: (String) -> Unit,
    ): SessionAgent {
        val existing = agents[conversationId]
        // 换会话（endpoint 变了）或改了模型配置，都必须重建：
        // 复用旧实例会让用户改了 key/模型却仍走老配置，且旧 endpoint 指向另一个沙箱。
        // token 刷新不触发重建：工具上下文内部会就地换新 token。
        if (existing != null) {
            if (existing.endpoint == endpoint && existing.config == config) return existing
            agents.remove(conversationId)
        }
        val created = SessionAgent(
            conversationId, exec, endpoint, token, config,
            tokenRefresher, settings.agentMemory,
            // 模型调用次数要跨轮、跨进程累积，只能落盘（见 OutputMeter）。
            outputs = settings.outputMeter,
            onThought, onToolEvent, onExecuted, onDelta,
            onStreamRestart, onLive, onContentEnd,
            // 技能与 MCP 都在「本机模型」那一栏配置，只喂本机会话。
            // 传 getter 而不是当时的快照：用户在设置里改了配置，下一条消息就该按新的来。
            skills = settings.localSkills,
            mcpServers = { settings.mcp.localServers() },
            todos = settings.todos,
            // 端点自己说「只收 Responses」时，把这个结论写进提供商配置：
            // 本进程内第一次会多一次 400，之后（含重启）都不会再试错。
            onProtocolLearned = { learned -> settings.rememberProtocol(config.baseUrl, learned.key) },
            onCompacting = onCompacting,
            onSummary = onSummary,
        )
        agents[conversationId] = created
        return created
    }

    override fun drop(conversationId: String) {
        agents.remove(conversationId)
        // 计数跟着会话走：会话没了，这个数再留着只会占表位。
        runCatching { settings.outputMeter.reset(conversationId) }
    }

    override fun clear() = agents.clear()

    /**
     * 手动压缩（`/compact`）：把这条会话的历史**整体**换成一份摘要。
     *
     * 不复用 [SessionAgent] 实例：它绑着会话的沙箱，而压缩不需要沙箱。
     * 用户敲这个命令，往往正是因为上游限流、沙箱也可能已经睡过去了——
     * 这时候还要先等沙箱醒过来才能压，等于把这个命令的用处削掉一半。
     */
    override suspend fun compact(conversationId: String, config: CustomModelConfig): CompactResult =
        withContext(Dispatchers.IO) {
            if (!config.usable) {
                return@withContext CompactResult(false, reason = "自定义模型未配置完整：需要接口地址、API Key 与模型 ID")
            }
            val memory = settings.agentMemory
            val history = memory.load(conversationId).filterNot { it.error }
            if (history.isEmpty()) {
                return@withContext CompactResult(false, reason = "这个会话还没有内容可以压缩")
            }
            val mem = memory as? SummaryMemory
                ?: return@withContext CompactResult(false, reason = "当前存储不支持写入摘要")
            val client = OpenAiStreamClient()
            val summary = try {
                ContextCompressor { client }.summarize(config, history, midTurn = false)
            } finally {
                runCatching { client.close() }
            }
            if (summary.isNullOrBlank()) {
                return@withContext CompactResult(
                    false,
                    reason = "压缩请求没有拿到摘要：可能是上游限流、网络中断，或模型没有按格式回答",
                )
            }
            mem.appendSummary(conversationId, summary)
            // 手动压过就等于重新开始数：不然下一条消息立刻又触发一次自动压缩，白花两次请求。
            settings.outputMeter.reset(conversationId)
            CompactResult(true, summary)
        }

    /**
     * 用最小请求验证自定义模型配置是否可用。
     *
     * 放在实现侧而不是仓储里：core 版没有本机引擎，这段代码连编译都不该发生。
     */
    override suspend fun testConnection(cfg: CustomModelConfig): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!cfg.usable) throw CloudException("地址、API Key、模型 ID 需要全部填写")
                val client = OpenAiStreamClient()
                try {
                    val started = System.currentTimeMillis()
                    // 诊断同样能纠正协议：这个端点只认 Responses 时，点一次「测试连接」
                    // 就把提供商配置改对，用户不必自己去猜哪一项选错了。
                    val result = client.stream(
                        cfg, listOf(ChatMsg.User("只回复两个字：可用")),
                        onProtocolLearned = { learned -> settings.rememberProtocol(cfg.baseUrl, learned.key) },
                    )
                    val cost = System.currentTimeMillis() - started
                    val reply = result.content.trim().ifEmpty { "（模型未返回文本，但请求成功）" }
                    "连接成功（${cost}ms）· 回复：${reply.take(60)}"
                } finally {
                    client.close()
                }
            }
        }
}
