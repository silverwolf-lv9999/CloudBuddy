package cn.cloudbuddy.app.data.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import cn.cloudbuddy.app.data.net.CloudException
import cn.cloudbuddy.app.data.net.CloudHttp
import cn.cloudbuddy.app.data.model.AskAnswer
import cn.cloudbuddy.app.data.model.AskQuestion
import cn.cloudbuddy.app.data.model.CloudSession
import cn.cloudbuddy.app.data.model.ModelChoice
import cn.cloudbuddy.app.data.model.AcpModels
import cn.cloudbuddy.app.data.settings.AppSettings
import cn.cloudbuddy.app.data.util.parseAskRequest
import cn.cloudbuddy.app.data.util.buildAnswers

/**
 * 云端任务还在跑、只是本地等待窗口到了。
 *
 * 与 [SocketTimeoutException] 区分开：后者对 initialize/set_model 这类「必须立刻有响应」
 * 的调用成立，但 `session/prompt` 的响应要等整轮跑完才回，长任务天然会超过本地窗口。
 * 上层收到这个异常不能把轮次标成失败，否则就会出现「任务还在转、界面却报超时」。
 */
class PromptWaitTimeout : IOException("云端任务仍在运行")

/**
 * 用户点了停止，本地主动断开了这一轮的 SSE。
 *
 * 它不是错误：`session/cancel` 已经发出，云端会自己收尾。上层收到后应当安静地结束
 * 这一轮，既不标失败也不重试，更不能把它当成「云端还在跑」。
 */
class TurnCancelled : IOException("本轮已由用户停止")

/** 快照推送的最小间隔：把 SSE 的高密度分片合并成约 10 次/秒的界面刷新。
 * 60ms（16fps）时低端机上每次全链路重组叠加渲染会掉帧，100ms 观感无差但省 40% 开销。 */
private const val PUSH_INTERVAL_MS = 100L

/** 回放进度上报间隔：只更新一行「已收到 N 条」，不触发消息列表重建。 */
private const val REPLAY_PROGRESS_INTERVAL_MS = 300L

/**
 * 回放静默窗口：只用于提示「载入较慢」，不再据此结束回放。
 *
 * 1.3.3：此前用它提前 endReplay，历史长、工具调用慢时事件间隔会超过 1.5s，
 * 放行后剩余历史就逐条上屏（回放观感）。现在回放结束只认 loadDone。
 */
private const val REPLAY_IDLE_MS = 1_500L

/** 一条历史事件都没收到时，多久提示一次「仍在载入」。 */
private const val REPLAY_HARD_LIMIT_MS = 8_000L

/** prompt SSE 流的兜底上限：长任务可能跑几十分钟，远大于普通 RPC 的窗口。 */
private const val PROMPT_CALL_TIMEOUT_MS = 2 * 60 * 60_000L

/** 等 load 收尾时，用户抢先发消息最多让 prompt 等这么久。 */
private const val LOAD_GATE_MS = 10_000L

/** `initialize` 的正常耗时；真正慢的是后面的历史回放。 */
private const val INIT_TIMEOUT_MS = 30_000L

/**
 * 一条已 load 的 ACP 连接。
 *
 * 传输方式与官方 web 端一致：先 `GET link`（`Accept: text/event-stream`）拿
 * `Acp-Connection-Id`，再 `POST` JSON-RPC 帧。历史回放与实时事件共用这一条流，
 * 因此不能用「每次刷新历史都新开一条连接」的做法，否则实时进度会和界面脱钩。
 */
class AcpConnection(
    private val http: CloudHttp,
    private val settings: AppSettings,
    val session: CloudSession
) : AutoCloseable {

    private val reducer = AcpReducer(session.acpSessionId, session.conversationId)
    private val pending = ConcurrentHashMap<Int, PendingRpc>()
    private val seq = AtomicInteger(0)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 服务端**反向请求**（JSON-RPC request，带 id）里待回答的提问。
     *
     * 提问的正式通道是服务端调用客户端方法 `_codebuddy.ai/question`：拿到请求后必须
     * 用同一个 id 回一个 result，否则服务端会一直挂着（官方客户端等 5 分钟）。
     * 权限确认走 `session/request_permission`，回包格式不同，所以要记类型。
     */
    private val pendingAsks = ConcurrentHashMap<String, PendingAsk>()

    /** 回包不能用 SSE 那条读线程发（会自己等自己），单独一个池。 */
    private val replyExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "acp-reply").apply { isDaemon = true }
    }

    private class PendingAsk(val rpcId: Any, val permission: Boolean)

    @Volatile private var transport: okhttp3.Call? = null

    /**
     * 正在跑的这一轮 `session/prompt` 的 Call。
     *
     * 停止时必须能**从本地打断**它：这条流的响应要等整轮跑完才回，只发 `session/cancel`
     * 的话读线程仍然阻塞在 `execute()` 上，最长挂到 2 小时兜底。期间 `inFlightTurns`
     * 一直有记录，对账被「本地在途优先」挡住，界面就永远停在运行中——用户看到的现象是
     * 「任务早结束了，客户端还转圈，点停止后一发送就说云端仍在运行」。
     */
    @Volatile private var promptCall: okhttp3.Call? = null

    /** 本轮正在被用户停止：传输层要静默收敛，不关连接、不报错。 */
    @Volatile private var cancelRequested = false

    /** 本轮是不是本客户端自己发起的（由 Repository 在发送/结束时同步）。 */
    @Volatile private var localTurnActive = false

    /**
     * 决定 SSE 上报的「运行中」能不能改界面状态。
     *
     * 只有本客户端在推这一轮时才采信；别的设备发起的任务由 console 对账告知，
     * 旧连接滞留的 `working` 事件一概不认——它是「重装后仍转圈」的直接来源。
     */
    fun setLocalTurnActive(active: Boolean) {
        localTurnActive = active
        // 本轮开始时确保闸门是开的（可能抢在 load 收尾之前）。结束时**不再关**：
        // 大退重进后跑着的那一轮不是本客户端发起的，但状态照样要跟着实时事件走。
        // 关闸只发生在回放期/连接关闭时，历史 working 由 reducer 的 !history 过滤。
        if (active) reducer.allowRemoteRunning = true
    }

    @Volatile private var connectionId: String = ""
    @Volatile private var acpToken: String = ""
    @Volatile private var closed = false

    @Volatile var replaying: Boolean = true
        private set

    /** `session/load` 是否已收尾（正常返回或超时）。 */
    @Volatile var loadDone: Boolean = false
        private set

    /** `session/load` 等到超时：历史可能没放完，但不代表连接不可用。 */
    @Volatile var loadTimedOut: Boolean = false
        private set

    /** 最后一个业务事件的到达时间，供回放静默判定使用。 */
    @Volatile private var lastEventAt: Long = 0L

    @Volatile var lastUsedAt: Long = System.currentTimeMillis()
        private set

    /** 快照回调：回放结束后才推全量，避免界面看到历史一条条冒出来。 */
    @Volatile var onUpdate: ((AcpSnapshot) -> Unit)? = null

    /** 回放进度回调：只报「已收到多少条」，不推消息内容。 */
    @Volatile var onReplayProgress: ((Int) -> Unit)? = null

    /** session/load 响应里下发的可用模型（官方客户端同款来源）。 */
    @Volatile var onModels: ((List<ModelChoice>, String?) -> Unit)? = null

    val alive: Boolean get() = !closed

    /**
     * 这条连接最近 [windowMs] 内还有没有收到过业务事件。
     *
     * 对账用它区分两种「本地在途」：SSE 正在推进（真在跑，别拿服务端滞后的状态去盖），
     * 与协程僵在那儿、流早就不动了（残留记录，必须让服务端状态接管）。
     * 两个 `@Volatile` 字段的读，开销可以忽略。
     */
    fun isStreamActive(windowMs: Long): Boolean =
        !closed && lastEventAt > 0 && System.currentTimeMillis() - lastEventAt < windowMs

    /** 回放期间不推快照：历史逐条出现会像在重放当时的步骤，加载完一次性给终态。 */
    fun snapshot(): AcpSnapshot = reducer.snapshot()

    /**
     * 回放结束时这一轮是否还挂着没收尾的工具调用。
     *
     * 对账层据此拒绝采纳服务端的终态：重进会话赶上工具调用时，服务端并没有 prompt
     * 在途，`completed` 只是默认上报，不是真的跑完。
     */
    fun hasOpenTurn(): Boolean = reducer.hasOpenTurn()

    fun open() {
        val url = session.link.replace(Regex("^http://"), "https://")
        val request = http.headers(Request.Builder().url(url).get())
            .header("Authorization", "Bearer ${session.token}")
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .header("Origin", settings.baseUrl.trimEnd('/'))
            .build()
        val call = http.stream.newCall(request)
        transport = call
        val response: Response = try {
            call.execute()
        } catch (e: Exception) {
            throw CloudException("ACP 连接失败：" + (e.message ?: e.javaClass.simpleName))
        }
        if (!response.isSuccessful) {
            response.close()
            throw CloudException("ACP 接入点返回 HTTP ${response.code}", response.code)
        }
        val contentType = response.header("Content-Type").orEmpty()
        if (!contentType.contains("text/event-stream", true)) {
            response.close()
            throw CloudException("ACP 接入点没有返回事件流")
        }
        connectionId = response.header("Acp-Connection-Id")?.trim().orEmpty()
        if (connectionId.isEmpty()) {
            response.close()
            throw CloudException("ACP 服务未返回连接标识")
        }
        acpToken = response.header("acp-session-token")?.trim().orEmpty()

        scope.launch {
            try {
                val source = response.body?.source()
                if (source != null) readSse(source) { data -> receive(data) }
            } catch (_: Throwable) {
                // 流断开由 close() 收尾，重连逻辑在 Repository。
            } finally {
                runCatching { response.close() }
                close()
            }
        }
        scope.launch { watchReplay() }
    }

    /**
     * 回放看门狗：事件流一旦静默超过 [REPLAY_IDLE_MS]，就先把界面放出来。
     *
     * `session/load` 的响应要等整段历史放完才回，长会话下这一步最容易被当成「卡住」。
     * 这里不改变语义——[loadDone] 仍然等真正的响应——只是提前让已收到的消息可见。
     */
    private suspend fun watchReplay() {
        val startedAt = System.currentTimeMillis()
        var slowNoted = false
        // 1.3.3：不再因为「事件静默 1.5s」就 endReplay。回放是否结束只由 loadDone
        // 决定（load 响应到达或等待超时）。历史长、工具调用慢时事件间隔超过 1.5s 很常见，
        // 提前放行会让后续历史事件在 replaying=false 下逐条上屏，正是用户说的「回放」。
        while (!closed && !loadDone) {
            delay(300)
            val now = System.currentTimeMillis()
            val at = lastEventAt
            val idle = if (at > 0) now - at else now - startedAt
            val limit = if (at > 0) REPLAY_IDLE_MS else REPLAY_HARD_LIMIT_MS
            if (idle >= limit && !slowNoted) {
                slowNoted = true
                // 只把进度数字刷新一次，让界面知道「还在载入」；不推消息、不结束回放。
                onReplayProgress?.invoke(reducer.messageCount())
            }
        }
    }

    /**
     * 回放收尾：把历史收敛成「终态」后一次性推给界面。
     *
     * 用户要的是「加载完就是最新消息」，所以这里不做增量呈现——历史里的流式中、
     * 运行中标记都是回放痕迹，必须先擦掉，否则打开旧会话会看到一串假的进度动画。
     */
    private fun endReplay() {
        if (!replaying) return
        reducer.finishReplay()
        replaying = false
        // 回放阶段的历史状态已经擦干净；此后收到的都是实时事件，一律采信。
        // 以前写 `localTurnActive`：大退重进后任务在云端继续跑，本地这一轮标记是 false，
        // 于是实时 working 全被挡，消息在流、状态却显示空闲（用户实测）。
        reducer.allowRemoteRunning = true
        publishCoalesced(force = true)
    }

    /**
     * initialize + session/load。[timeoutMs] 是等 load 响应的上限。
     *
     * 关键取舍：**超时不等于失败**。历史事件是边放边到的，超时只说明「可能还有没放完的
     * 历史」，连接本身仍然可用；把这种情形判成失败，长会话就永远打不开。
     *
     * @return true 表示 load 正常返回；false 表示等到超时（历史可能不完整）。
     */
    fun initializeAndLoad(timeoutMs: Long = 90_000L): Boolean {
        val complete = try {
            rpc(
                "initialize",
                JSONObject().put("protocolVersion", 1)
                    .put("clientCapabilities", JSONObject().put("fs", JSONObject()
                        .put("readTextFile", false)
                        .put("writeTextFile", false))),
                INIT_TIMEOUT_MS
            )
            try {
                rpc(
                    "session/load",
                    JSONObject()
                        .put("sessionId", session.acpSessionId)
                        .put("cwd", session.cwd ?: "/workspace")
                        .put("mcpServers", settings.mcp.payload()),
                    timeoutMs
                )
                true
            } catch (_: SocketTimeoutException) {
                loadTimedOut = true
                false
            }
        } finally {
            // 收尾必须在 finally 里：initialize/load 抛了非超时异常时，loadDone 一直为
            // false、replaying 一直为 true，回放闸门就永远关不上（界面永久「运行中」）。
            // 这里只负责「回放这一段结束」，连接是否可用仍由调用方判断。
            loadDone = true
            endReplay()
        }
        publishCoalesced(force = true)
        return complete
    }

    /** 等 load 收尾，最多 [LOAD_GATE_MS]：让抢先发出的 prompt 不插到回放中间。 */
    private fun awaitLoad() {
        val deadline = System.currentTimeMillis() + LOAD_GATE_MS
        while (!loadDone && !closed && System.currentTimeMillis() < deadline) {
            runCatching { Thread.sleep(80) }
        }
    }

    /**
     * 下发一轮对话；返回时本轮已结束，或本地等待窗口到了（抛 [PromptWaitTimeout]）。
     *
     * 长任务下 prompt 的响应要等云端整轮跑完才回，本地窗口到了不代表失败：
     * SSE 仍在持续推工具调用/正文，reducer 会自己收敛到终态。
     */
    fun prompt(text: String, model: String, blocks: JSONArray, sourceBlocks: JSONArray, timeoutMs: Long) {
        cancelRequested = false
        awaitLoad()
        val params = JSONObject()
            .put("sessionId", session.acpSessionId)
            .put("cwd", session.cwd.orEmpty())
            .put("mcpServers", settings.mcp.payload())
            .put("prompt", blocks)
            .put(
                "_meta",
                JSONObject().put(
                    "codebuddy.ai",
                    JSONObject()
                        .put("conversationId", session.conversationId)
                        .put("model", model)
                        .put("extra", JSONObject().put("sourceContentBlocks", sourceBlocks))
                )
            )
        reducer.beginTurn(text)
        publishCoalesced(force = true)
        try {
            rpc("session/prompt", params, timeoutMs, waitKind = WaitKind.PROMPT)
        } catch (_: TurnCancelled) {
            // 用户点了停止，本地已经把这轮的流断开。安静收尾：不标失败、不重试。
        } catch (_: SocketTimeoutException) {
            // 只表示本地等够了；任务可能仍在云端跑，界面状态交给 SSE 事件收敛。
            throw PromptWaitTimeout()
        } finally {
            cancelRequested = false
            promptCall = null
        }
    }

    fun setModel(modelId: String) {
        rpc("session/set_model", JSONObject().put("sessionId", session.acpSessionId).put("modelId", modelId), 20_000)
    }

    fun cancelTurn() {
        cancelPendingAsk()
        // 先标记「这是用户停止」，再打断本地读，最后异步通知云端。
        // 顺序反了的话，读线程可能先抛错、把连接按故障关掉，cancel 通知反而发不出去。
        cancelRequested = true
        promptCall?.cancel()
        reducer.markStopped()
        publishCoalesced(force = true)
        scope.launch {
            runCatching {
                rpc("session/cancel", JSONObject().put("sessionId", session.acpSessionId), 8_000, notification = true)
            }
        }
    }

    /**
     * 强制收敛服务端这一轮（自愈 / 解除卡住用）。
     *
     * 和 [cancelTurn] 的区别：这里走**请求**形式并等响应。适用场景是本地根本没有这一轮、
     * 服务端却一直挂着 `working`——通知形式服务端可以不回、也可以不处理，只有带 id 的
     * 请求才能确认它到底有没有被受理。
     *
     * @return 服务端返回成功（或至少没有报错）时为 true
     */
    fun resetRemoteTurn(timeoutMs: Long = 8_000L): Boolean = runCatching {
        rpc("session/cancel", JSONObject().put("sessionId", session.acpSessionId), timeoutMs)
    }.isSuccess

    /** 用户回答提问后，把这句话记进本轮，避免选择在界面上凭空消失。 */
    fun recordAnswer(text: String) {
        reducer.recordAnswer(text)
        publishCoalesced(force = true)
    }

    /**
     * 回传提问的回答。两条通道，按提问是怎么来的选：
     *
     * 1. 服务端以请求下发（`_codebuddy.ai/question` / `request_permission`）→ 用原请求 id
     *    回 result：普通提问 `{outcome:{outcome:"submitted",data:{answers:{...}}}}`，
     *    权限确认 `{outcome:{outcome:"selected",optionId}}`。
     * 2. 以 `tool_call` 形态下发（AskUserQuestion 工具）→ 走 `_codebuddy.ai/resolveInterruption`，
     *    带 `decision:"allow"` 与 `answers`。
     *
     * `answers` 是 `{问题id: 单选给字符串 / 多选给数组}`，官方界面就是这么构造的；
     * 早期版本塞的是一个自定义数组，云端认不出选择。
     */
    fun resolve(question: AskQuestion, answer: AskAnswer) {
        val toolCallId = question.requestId
            ?: throw CloudException("这个问题没有可回传的 toolCallId")
        val answers = buildAnswers(question.allItems, answer)
        val text = question.answerText(answer)

        val pendingAsk = pendingAsks.remove(toolCallId)
        if (pendingAsk != null) {
            if (pendingAsk.permission) {
                val optionId = answer.picks.firstOrNull()?.values?.firstOrNull()
                    ?: text.ifBlank { "allow" }
                reply(
                    pendingAsk.rpcId,
                    JSONObject().put("outcome", JSONObject().put("outcome", "selected").put("optionId", optionId))
                )
            } else {
                reply(
                    pendingAsk.rpcId,
                    JSONObject().put(
                        "outcome",
                        JSONObject().put("outcome", "submitted")
                            .put("data", JSONObject().put("answers", answers))
                    )
                )
            }
            return
        }

        val params = JSONObject()
            .put("sessionId", session.acpSessionId)
            .put("toolCallId", toolCallId)
            .put("decision", "allow")
            .put("answers", answers)
        rpc("_codebuddy.ai/resolveInterruption", params, 30_000)
    }

    /** 用户中途取消（点停止）：把还挂着的提问回成 cancelled，别让服务端等满超时。 */
    fun cancelPendingAsk() {
        val requestId = reducer.snapshot().ask?.requestId ?: return
        val pendingAsk = pendingAsks.remove(requestId) ?: return
        reply(pendingAsk.rpcId, cancelledOutcome("cancelled"))
    }

    override fun close() {
        if (closed) return
        closed = true
        // 关闭会打断正在读的 prompt 流。按「主动停止」收尾，别让上层把它标成红色失败：
        // 切会话、重建连接、对账接管都会走到这里，都不该显示成「执行失败」。
        cancelRequested = true
        localTurnActive = false
        reducer.allowRemoteRunning = false
        pending.values.forEach { it.latch.countDown() }
        runCatching { transport?.cancel() }
        runCatching { pushExecutor.shutdownNow() }
        runCatching { replyExecutor.shutdownNow() }
        scope.cancel()
    }

    // ---------- 内部 ----------

    private class PendingRpc(val method: String) {
        val latch = CountDownLatch(1)
        @Volatile var response: JSONObject? = null
    }

    private val pushLock = Any()
    private val pushExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "acp-push").apply { isDaemon = true }
    }
    @Volatile private var lastPushAt = 0L
    private var trailingPush: ScheduledFuture<*>? = null

    /**
     * 合并推送：SSE 的分片密度可达每秒上百条，逐条推等于「每片一次全量重组」。
     * 这里按时间窗合并，并保留一次 trailing 补发，保证末片不丢。
     * [force] 用于状态终态与本地乐观更新，必须立刻可见。
     *
     * 回放期**不推消息**：历史一条条冒出来会像在重放当时的步骤，
     * 只上报一个「已收到 N 条」的进度，回放收尾时一次性给终态。
     */
    private fun publishCoalesced(force: Boolean = false) {
        if (closed) return
        // 用 !loadDone 而不是 replaying 作为闸门：replaying 可能被看门狗提前清掉，
        // 而 session/load 还没真正收尾。只看 replaying 会让剩余历史逐条上屏。
        if (!loadDone) {
            publishReplayProgress()
            return
        }
        synchronized(pushLock) {
            val now = System.currentTimeMillis()
            val gap = now - lastPushAt
            if (!force && gap < PUSH_INTERVAL_MS) {
                if (trailingPush?.isDone != false) {
                    trailingPush = pushExecutor.schedule(
                        { flushPush() },
                        PUSH_INTERVAL_MS - gap,
                        TimeUnit.MILLISECONDS
                    )
                }
                return
            }
            emitSnapshotLocked()
        }
    }

    private fun publishReplayProgress() {
        val now = System.currentTimeMillis()
        if (now - lastPushAt < REPLAY_PROGRESS_INTERVAL_MS) return
        lastPushAt = now
        onReplayProgress?.invoke(reducer.messageCount())
    }

    private fun flushPush() {
        synchronized(pushLock) {
            if (closed) return
            emitSnapshotLocked()
        }
    }

    private fun emitSnapshotLocked() {
        lastPushAt = System.currentTimeMillis()
        onUpdate?.invoke(snapshot())
    }

    private fun receive(data: String) {
        val root = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (root.has("method") && root.has("id")) {
            // 服务端发来的请求（提问、权限确认）。必须回包，否则对面会一直等。
            onServerRequest(root)
            return
        }
        val id = root.optInt("id", -1)
        if (!root.has("method")) {
            val request = pending[id] ?: return
            request.response = root
            if (request.method == "session/prompt") {
                reducer.finishTurn(root.optJSONObject("result"), root.optJSONObject("error"))
            }
            if (request.method == "session/load") {
                if (!root.has("error")) {
                    endReplay()
                    val (models, current) = AcpModels.parse(root.optJSONObject("result"))
                    if (models.isNotEmpty() || current != null) onModels?.invoke(models, current)
                }
            }
            publishCoalesced(force = true)
            request.latch.countDown()
            return
        }
        // 任何一条方法级事件都算「回放还在走」，供静默判定使用。
        lastEventAt = System.currentTimeMillis()
        if (reducer.accept(root, replaying)) publishCoalesced()
        lastUsedAt = lastEventAt
    }

    /**
     * 处理服务端反向请求。
     *
     * 提问（`_codebuddy.ai/question`）与权限确认（`session/request_permission`）都是
     * 「服务端问、客户端答」：不回包服务端就一直挂着。未知方法也要回一个空 result——
     * 宁可让对面早点报错，也不要静默等满 5 分钟。
     */
    private fun onServerRequest(root: JSONObject) {
        val rpcId = root.opt("id") ?: return
        val method = root.optString("method")
        val params = root.optJSONObject("params") ?: JSONObject()
        lastEventAt = System.currentTimeMillis()
        when (method) {
            "_codebuddy.ai/question", "session/request_permission", "session/requestPermission" -> {
                val request = parseAskRequest(params)
                if (request == null) {
                    reply(rpcId, cancelledOutcome("unsupported"))
                    return
                }
                val toolCallId = request.toolCallId
                if (toolCallId != null) {
                    pendingAsks[toolCallId] = PendingAsk(rpcId, method != "_codebuddy.ai/question")
                }
                if (reducer.showAsk(request.question)) publishCoalesced(force = true)
            }

            else -> reply(rpcId, JSONObject())
        }
    }

    private fun cancelledOutcome(reason: String): JSONObject = JSONObject()
        .put("outcome", JSONObject().put("outcome", "cancelled").put("reason", reason))

    /** 回一个 JSON-RPC result。必须在别的线程发，否则 SSE 读线程会等自己的回包。 */
    private fun reply(rpcId: Any, result: JSONObject) {
        if (closed) return
        val payload = JSONObject().put("jsonrpc", "2.0").put("id", rpcId).put("result", result)
        replyExecutor.execute { runCatching { postRpc(payload, 20_000, fatal = false) } }
    }

    private enum class WaitKind { NORMAL, PROMPT }

    private fun rpc(
        method: String,
        params: JSONObject,
        timeoutMs: Long = 30_000,
        notification: Boolean = false,
        waitKind: WaitKind = WaitKind.NORMAL
    ) {
        if (closed) throw IOException("ACP 连接已关闭")
        val payload = JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params)
        val id = if (notification) null else seq.incrementAndGet()
        val request = if (id != null) PendingRpc(method).also { pending[id] = it } else null
        id?.let { payload.put("id", it) }
        try {
            postRpc(payload, timeoutMs, waitKind = waitKind)
            if (request != null) {
                // 用户在等响应期间点了停止：本轮的流已经被本地打断，响应不会再来，
                // 再等下去就是最长 2 小时的假「运行中」。
                if (waitKind == WaitKind.PROMPT && cancelRequested) throw TurnCancelled()
                if (!request.latch.await(timeoutMs, TimeUnit.MILLISECONDS) && request.response == null) {
                    throw SocketTimeoutException("ACP $method 等待响应超时")
                }
                request.response?.optJSONObject("error")?.let {
                    throw CloudException(it.optString("message").ifBlank { "ACP $method 失败" })
                }
            }
            lastUsedAt = System.currentTimeMillis()
        } finally {
            if (id != null) pending.remove(id)
        }
    }

    /**
     * [fatal] 为 false 时不因传输错误关闭整条连接：回包失败只会让这一问超时，
     * 不该顺带把正在跑的实时流一起掐掉。
     */
    private fun postRpc(
        payload: JSONObject,
        timeoutMs: Long,
        fatal: Boolean = true,
        waitKind: WaitKind = WaitKind.NORMAL
    ) {
        val request = http.headers(
            Request.Builder().url(session.link.replace(Regex("^http://"), "https://"))
                .post(payload.toString().toRequestBody(CloudHttp.JSON))
        )
            .header("Authorization", "Bearer ${session.token}")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Accept", "application/json, text/event-stream")
            .header("Acp-Connection-Id", connectionId)
            .apply { if (acpToken.isNotBlank()) header("acp-session-token", acpToken) }
            .build()
        val call = http.stream.newCall(request)
        // prompt 的 SSE 流会一直读到任务跑完才结束，等待时间实际由这里的 call timeout
        // 决定（不是 rpc 里的 latch.await——流一关响应早处理完了）。普通 RPC 用窗口+30s；
        // prompt 给一个很长的兜底，避免「任务还在转、10 分钟就被客户端掐断报超时」。
        // 真到兜底时抛出的超时会在 prompt() 里转成 PromptWaitTimeout，不标失败。
        if (waitKind == WaitKind.PROMPT) promptCall = call
        val callTimeout = if (waitKind == WaitKind.PROMPT) {
            maxOf(timeoutMs + 30_000, PROMPT_CALL_TIMEOUT_MS)
        } else {
            timeoutMs + 30_000
        }
        call.timeout().timeout(callTimeout, TimeUnit.MILLISECONDS)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw CloudException("ACP 请求失败：HTTP ${response.code}", response.code)
                val source = response.body?.source() ?: return
                val type = response.header("Content-Type").orEmpty()
                if (type.contains("text/event-stream", true)) {
                    readSse(source) { receive(it) }
                } else {
                    val text = source.readUtf8()
                    if (text.isNotBlank()) receive(text)
                }
            }
        } catch (e: InterruptedIOException) {
            // 用户停止引发的打断不是超时，更不是故障：安静返回，连接照旧可用。
            if (waitKind == WaitKind.PROMPT && cancelRequested) return
            throw SocketTimeoutException("ACP 请求超时")
        } catch (e: IOException) {
            if (waitKind == WaitKind.PROMPT && cancelRequested) return
            // 服务端可能已经接收了 prompt，只丢弃这条传输，交给上层重连。
            if (fatal) close()
            throw e
        } finally {
            if (waitKind == WaitKind.PROMPT && promptCall === call) promptCall = null
        }
    }

    private fun readSse(source: BufferedSource, receive: (String) -> Unit) {
        val data = StringBuilder()
        fun flush() {
            if (data.isNotEmpty()) {
                receive(data.toString())
                data.setLength(0)
            }
        }
        while (true) {
            val line = source.readUtf8Line() ?: break
            when {
                line.isEmpty() -> flush()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).removePrefix(" "))
                }
                line.startsWith(":") || line.startsWith("event:") || line.startsWith("id:") -> Unit
            }
        }
        flush()
    }
}
