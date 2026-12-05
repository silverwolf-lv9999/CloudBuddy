package cn.cloudbuddy.app.data.agent

import cn.cloudbuddy.app.data.net.ApiProtocol
import cn.cloudbuddy.app.data.net.EndpointResolver
import cn.cloudbuddy.app.data.sandbox.SandboxExec
import cn.cloudbuddy.app.data.model.ChatRole
import cn.cloudbuddy.app.data.session.StoredMessage
import cn.cloudbuddy.app.data.settings.PromptPreset
import cn.cloudbuddy.app.data.settings.PromptComposer
import cn.cloudbuddy.app.data.settings.CustomModel

/**
 * 自定义模型（OpenAI 兼容端点）的接入配置。
 *
 * 覆盖 DeepSeek / 通义 / Moonshot / 本地 vLLM 等所有 OpenAI 兼容服务，
 * 只要填对地址与模型 ID。密钥只存在本机设置里，不入库、不进日志、不上传。
 */
data class CustomModelConfig(
    val baseUrl: String,
    val apiKey: String,
    val modelId: String,
    /** 采样温度。编码类任务偏低更稳，默认 0.3。 */
    val temperature: Double = 0.3,
    /**
     * 单轮的工具步数**硬上限**（推理 + 一次工具调用算一步）。
     *
     * 它只防病态情况，不是主要的停止条件：真正决定什么时候停的是「有没有新进展」
     * （见 agent 包的 ProgressTracker）。把这里调小会误杀正常的长任务，
     * 调大也只是让原地打转的模型多烧几轮 token。
     */
    val maxIterations: Int = 40,
    /**
     * 是否启用「停滞就停」。
     *
     * 开（默认）时，连续几步没有新结果、或连续几步的工具调用全部失败，agent 会自己
     * 收工并说明原因；关掉之后只剩 [maxIterations] 这个硬顶。
     * 探索期常见的「试一条命令、失败、换一条」在开着的状态下很容易被判成停滞——
     * 那不是卡住，是在找路。
     */
    val stallGuard: Boolean = true,
    /** 回放给模型的历史轮数上限（一往一返算一轮）。 */
    val contextTurns: Int = 10,
    /** 用户自定义的系统提示词；空表示用内置默认（见 [DEFAULT_SYSTEM_PROMPT]）。 */
    val systemPrompt: String = "",
    /** 思考参数写法，见 [ThinkingStyle]（`auto` 表示按接口地址猜）。 */
    val thinkingStyle: String = ThinkingStyle.AUTO.key,
    /** 思考强度，见 [ThinkingEffort]。 */
    val thinkingEffort: String = ThinkingEffort.MEDIUM.key,
    /**
     * 已启用的提示词片段（见 [PromptPreset]），按注入位置插进系统提示词两侧。
     *
     * 放在配置里而不是每次现读设置：一轮对话里系统提示词会被取用多次
     * （拼 prompt、重试），中途用户改了片段不该让同一轮前后两次请求的提示词不一样。
     */
    val presets: List<PromptPreset> = emptyList(),
    /**
     * 自定义请求路径。空 = 按 [EndpointResolver] 的统一规则拼；
     * 非空时：http(s) 开头当完整 URL，否则当相对 origin 的路径。
     */
    val chatPathOverride: String = "",
    /**
     * 接口协议。空串 = 自动（地址以 `/responses` 结尾就用 Responses）。
     *
     * 不是配置洁癖：两套协议的请求体与流事件没有一处相同，选错不是「效果差一点」，
     * 而是服务端直接 400 ——用户只会看到「Key 明明是对的却用不了」。
     */
    val protocol: String = "",
    /** 提供商的自定义请求头，逐条加在 Authorization 之外。 */
    val extraHeaders: Map<String, String> = emptyMap(),
    /**
     * 请求时带的 User-Agent；空 = 用引擎默认（OkHttp 自己那串）。
     *
     * 单独一档而不是混在 [extraHeaders] 里：中转站按 UA 认客户端时，用户只需要
     * 「选一个预设」或粘一串，不必知道请求头语法。
     */
    val userAgent: String = "",
    /** 该模型能否工具调用（见 [CustomModel.tools]）。false 时引擎不下发 tools。 */
    val enableTools: Boolean = true,
    /** 该模型能否读图（见 [CustomModel.vision]）。true 时图片以 image_url 直发。 */
    val enableVision: Boolean = false,
    /**
     * 自动压缩策略（见 [CompressPolicy]）。
     *
     * 放在这里而不是每次现读设置：一轮对话里上下文会被拼好几次（每步工具、每次重试），
     * 中途用户改了阈值不该让同一轮前后两次请求的上下文大小口径不一样。
     */
    val compress: CompressPolicy = CompressPolicy(),
) {
    val usable: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && modelId.isNotBlank()

    /**
     * 实际使用的协议：显式选择优先，否则看**最终请求地址**的结尾
     * （见 [EndpointResolver.detect]）。
     *
     * 用最终地址而不是 baseUrl 判断：用户完全可能只把 `v1/responses` 填进
     * 「请求路径」里，地址栏仍是裸域名——那种填法下只看 baseUrl 会一直判成
     * chat，然后拿 chat 的解析器去读 responses 的事件流，界面上就是「一句话都没有」。
     */
    val effectiveProtocol: ApiProtocol
        get() = EndpointResolver.protocolOf(streamUrl, ApiProtocol.of(protocol))

    /** 归一化后的端点，见 [EndpointResolver]。 */
    val endpoint: EndpointResolver.Resolved
        get() = EndpointResolver.resolve(baseUrl, ApiProtocol.of(protocol))

    /** 流式请求的最终 URL：chatPathOverride 优先，其余走统一拼接规则。 */
    val streamUrl: String
        get() {
            val override = chatPathOverride.trim()
            // 覆盖项是完整 URL 时原样使用：这是用户明确写死的地址，
            // 再去按协议「补最后一段」等于篡改他的输入。
            if (override.startsWith("http://") || override.startsWith("https://")) return override
            if (override.isNotEmpty()) {
                // 覆盖项本身也带着协议信息：地址栏留空、只在路径里填了
                // `v1/responses` 时，光看 baseUrl 是猜不出来的。
                val origin = EndpointResolver.resolve(baseUrl, ApiProtocol.of(protocol)).baseUrl
                val full = if (origin.isNotBlank()) {
                    origin.trimEnd('/') + "/" + override.trimStart('/')
                } else {
                    override
                }
                return full
            }
            val resolved = endpoint
            return resolved.baseUrl.trimEnd('/') + "/" + resolved.requestPath.trimStart('/')
        }

    /** 实际下发给模型的系统提示词：片段 → 全局提示词（含沙箱规则）→ 片段。 */
    val effectiveSystemPrompt: String get() = PromptComposer.system(systemPrompt, presets)

    /** 贴在每条用户消息前面的片段（`每条消息之前` 那一档），空表示没有。 */
    val userPrefix: String get() = PromptComposer.userPrefix(presets)

    companion object {
        /** DeepSeek 官方开放平台的默认值，作为表单预填。 */
        const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"
        const val DEEPSEEK_MODEL = "deepseek-chat"

        /**
         * 运行环境与工具规则。
         *
         * 这一段**永远**会出现在系统提示词里，用户自定义的内容只负责替换它前面的
         * 角色与风格部分：沙箱路径、工具名、edit_file 的匹配要求这些都是硬事实，
         * 让用户把整段提示词覆盖掉，模型就会开始瞎猜路径、用不存在的工具名，
         * 表现成「自定义提示词一填 agent 就废了」。
         */
        val SANDBOX_BRIEF = """
            你是一个运行在云端 Linux 沙箱中的编程助手。沙箱工作目录是 /workspace，拥有 root 权限，
            可以联网。用户看不到你的工具调用过程，只会看到最终回答。

            工具使用规则：
            1. 需要了解环境或文件时，先调用工具查看，不要凭空猜测。
            2. **先看清结构再动手**：刚接手一个目录时先用 tree 或 list_dir，别一上来就 grep 全仓。
            3. 找文件用 find，找内容用 grep（可以带 glob 只搜某类文件），
            不要用 run_shell 拼 ls / cat 满目录翻。
            4. 读文件用 read_file。长文件它会告诉你「还有多少行没读」，用 offset 接着读；
            要精确读某一段就带上 lines（「第 120-160 行」= offset=120, lines=41），
            不要靠猜 maxChars 去凑行数，也不要改用 sed/cat 把整篇打出来。
            5. 修改已有文件用 edit_file（精确替换）；只有新建文件或整篇重写才用 write_file。
            edit_file 的 oldText 必须与原文逐字符一致（含缩进），默认要求唯一匹配；
            一次要改好几处就用 multi_edit，不要连着调多次 edit_file。
            6. 写长内容要分段：单次 write_file 建议不超过 200 行。更长的文件先写骨架，
            再用 append_file 逐段追加——一次写太长会超出单次输出上限，参数被截断，整次调用白费。
            7. 执行命令后根据退出码与 stderr 判断成败，失败时先诊断再换方法，不要重复同样的失败命令。
            8. 长任务（编译、装依赖）给 run_shell 传更大的 timeoutSec（上限 900 秒）。
            9. 多步任务先列清单：任务超过三步时，先用 todo_write 把步骤写下来，
            每完成一步更新一次。清单会一直显示在你后面的上下文里，不要在回复里重复它。
            全部做完时要**再更新一次**把所有项标成已完成，再给结论——清单会带进下一轮，
            留一项没勾，下一轮的你会以为那一步还没做。
        """.trimIndent()

        /** 回答风格规则；用户自定义系统提示词时由用户接管，这一段不再追加。 */
        val DEFAULT_STYLE = """
            回答规则：
            1. 使用简体中文，简洁直接，不寒暄。
            2. 涉及代码改动时说明改了哪个文件、改了什么。
            3. 做完就给出结论，不要把中间过程复述一遍。
        """.trimIndent()

        val DEFAULT_SYSTEM_PROMPT: String = SANDBOX_BRIEF + "\n\n" + DEFAULT_STYLE

        /**
         * 拼出最终系统提示词：自定义在前、沙箱规则在后。
         *
         * 抽成纯函数是为了能单测——提示词错了只会表现为「模型变笨」，不会抛异常，
         * 光靠跑一次真模型很难定位。
         */
        fun composeSystemPrompt(custom: String): String {
            val trimmed = custom.trim()
            if (trimmed.isEmpty()) return DEFAULT_SYSTEM_PROMPT
            // 用户自己贴了沙箱规则就别追加两遍（重复会白烧 token，也让模型注意力分散）。
            if (trimmed.contains("沙箱工作目录是 /workspace")) return trimmed
            return trimmed + "\n\n" + SANDBOX_BRIEF
        }
    }
}

/**
 * 一轮对话的持久化形态。
 *
 * 只存 user / assistant 文本。[note] 记录该轮调用过的工具（如 `run_shell: ls -la`），
 * 回放时附在回答前面——不然模型换了一轮就"忘记"自己刚才读过哪些文件，
 * 会反复读同一个文件、重复执行同样的命令。
 *
 * [error] 标的是「失败或中断留下的记录」：要显示给用户看（否则重进会话时
 * 这一轮凭空消失），但**不回放给模型**——模型不该把一句报错当成自己说过的话。
 */
data class AgentTurn(
    val fromUser: Boolean,
    val text: String,
    /** 界面显示用的文本（空 = 用 [text]）：text 可能带提示块，界面不展示。 */
    val display: String = "",
    val note: String? = null,
    val error: Boolean = false,
    /**
     * 这是一份压缩摘要，不是模型当时说过的话。
     *
     * 必须标出来：回放窗口会把开头那些不是提问的消息丢掉（免得模型看到一条
     * 孤零零的回答、以为自己刚说完话没人接），而摘要恰好既不是提问、又必须留下——
     * 它代表的是前面几十轮。不标这一位，压缩等于白压：摘要在回放时被裁掉，
     * 模型看到的还是那段被压之前的残史。
     */
    val summary: Boolean = false,
)

/**
 * agent 历史对外的读写口。
 *
 * 抽成接口而不是直接读文件，一是让实现能在 JVM 单测里跑，
 * 二是不把 Android 依赖泄进数据层。
 *
 * 真正的实现在 [TranscriptMemory]：它从会话的完整消息流里派生「给模型看的那部分」。
 */
interface AgentMemory {
    fun load(conversationId: String): List<AgentTurn>

    /**
     * 整份替换。
     *
     * **只给一次性导入用**（从云端 ACP 历史搬过来、旧格式迁移）。
     * 别拿它做「裁剪历史」：那会把思考与工具过程一起抹掉，重进会话就只剩干巴巴的问答。
     * 上下文长度由 `SessionAgent` 在拼 prompt 时截取。
     */
    fun save(conversationId: String, turns: List<AgentTurn>)
    fun clear(conversationId: String)

    /**
     * 追加一条。
     *
     * 默认实现就是「读-判重-写」。判重放在这里而不是各个调用方：提问有两个入口
     * （发消息的仓储还没拿到沙箱就先记一笔、agent 真正发请求前再记一笔），
     * 两边都写再由实现去重，比规定"只能谁写"要稳——漏一个入口就是一轮消息凭空消失，
     * 而两条一样的提问会让模型以为用户催了一遍。
     */
    fun append(conversationId: String, turn: AgentTurn) {
        val current = load(conversationId)
        val last = current.lastOrNull()
        if (last != null && last.fromUser == turn.fromUser && last.text == turn.text) return
        save(conversationId, current + turn)
    }

    /** 不落盘的实现，供单测与"不记忆"场景使用。 */
    object None : AgentMemory {
        override fun load(conversationId: String): List<AgentTurn> = emptyList()
        override fun save(conversationId: String, turns: List<AgentTurn>) = Unit
        override fun clear(conversationId: String) = Unit
    }
}

/**
 * 能存「压缩摘要」的 history 实现（见 [StoredMessage.summary]）。
 *
 * 摘要必须落进消息流，不能只在内存里：这一轮压完、下一轮重进会话，摘要要是丢了，
 * 模型看到的就是被截断的历史加一堆它没读过的工具输出——比不压缩更糟。
 */
interface SummaryMemory : AgentMemory {
    /** 把 [text] 作为压缩摘要追加进历史；它代表之前所有内容，回放从它开始。 */
    fun appendSummary(conversationId: String, text: String)
}

/**
 * 一轮对话的结果。
 *
 * [answer] 是给用户看的回答；[toolNotes] 是本轮执行过的工具摘要，用于持久化，
 * 让下一轮的模型知道自己此前做过什么。
 */
data class AgentReply(
    val answer: String,
    val toolNotes: List<String> = emptyList(),
)

/**
 * 手动压缩（`/compact`）的结果。
 *
 * [summary] 只在成功时非空：它就是替换掉上面那段历史的那份摘要。
 * [reason] 是失败原因，直接给用户看——「为什么没压成」必须说清楚，
 * 否则用户点了半天以为压过了，下一条又撞上限。
 */
data class CompactResult(
    val ok: Boolean,
    val summary: String = "",
    val reason: String = "",
)

/**
 * 一次工具调用的进度事件。UI 靠它把「正在跑什么」显示出来，
 * 而不是只能读一句拼好的字符串。
 */
data class SandboxToolEvent(
    /** 工具名，如 run_shell / edit_file。 */
    val tool: String,
    /** 人类可读的详情，如命令前 60 字、被编辑的文件路径。 */
    val detail: String,
    /** true 表示开始执行，false 表示已结束。 */
    val running: Boolean,
    /**
     * 这次调用是否失败（只在 [running] 为 false 时有意义）。
     *
     * 界面靠它把工具卡标成失败而不是「已完成」：一个跑挂了的命令显示成绿色对勾，
     * 用户会以为事情做成了，然后对着「为什么没生效」发呆。
     */
    val failed: Boolean = false,
    /**
     * 这一次工具调用的配对号：开始与结束必须带同一个值。
     *
     * 早先界面只按会话记「当前那条占位」，一次只有一条工具在跑时看不出问题；
     * 一旦有并发、或同一轮里连着调两个，结束事件就会把**另一条**标成已完成，
     * 真正跑完的那条永远停在转圈上。空串表示老路径（按会话兜底配对）。
     */
    val callId: String = "",
    /**
     * 这次调用的输出正文，只在结束时带。界面点开工具行时看它。
     *
     * 云端会话从 ACP 的 `tool_call_update.content` 拿这份东西，本机这边必须自己带出来——
     * 不带的结果就是工具行能点开、点开是空的，用户永远不知道命令跑出了什么。
     */
    val output: String = "",
)

/**
 * 一个会话的 agent 运行时。
 *
 * 上层（仓储）只需要 [send]：切会话意味着换沙箱，实例由装配层按会话缓存，
 * 拿到的必须已经是另一份——这里不再暴露 endpoint/token，避免上层拿错沙箱。
 */
interface AgentSession {
    /**
     * 跑一轮对话。
     *
     * [imageUrls] 是随这轮问题直发给模型的图片（data URL 或 http 直链），
     * 只有「读图」开着（[CustomModel.vision]）才非空；历史轮不回放图片，
     * 图片证据需要长期保留时走沙箱文件路径。
     */
    suspend fun send(
        userText: String,
        imageUrls: List<String> = emptyList(),
        /** 界面显示用的提问文本（不带提示块）；空缺省 = 用 [userText]。 */
        displayText: String = userText,
    ): AgentReply
}

/**
 * 本机 agent 的装配口。
 *
 * 为什么是接口：发行版分两种，`core` 不含 Koog、不含 OpenAI 兼容端点，
 * 依赖图里根本没有这些库。两种包共用同一份仓储代码，靠 `AgentSupport`
 * （由各自源集提供实现）在编译期换掉，而不是在运行时 `if (版本)` 判来判去——
 * 那样 core 包里仍然会链接到不存在的类。
 *
 * 做法参考开源阅读 MD3 版：`core` 用 `UnavailableMangaLocalEngine` 装配，
 * 增强版才把 ONNX / ML Kit 放进依赖图。
 */
interface AgentRuntime {
    /**
     * [onThought] 是模型的思考文本（OpenAI 兼容端点的 `reasoning_content`），
     * 一段思考想完时回调一次（一次流式请求一段）。
     *
     * [onDelta] 是逐字流式增量（THOUGHT / ASSISTANT），上层实时显示用。
     * 单独回调而不是塞进 [AgentReply]：一轮里模型可能想好几次（每次工具调用前
     * 各想一段），只有回调才能按真实时间顺序和工具调用交错显示。不思考的模型
     * （或思考强度为「关闭」）永远不触发，上层不必判断。
     */
    fun get(
        conversationId: String,
        endpoint: String,
        token: String,
        config: CustomModelConfig,
        tokenRefresher: suspend () -> String? = { null },
        onThought: (String) -> Unit = {},
        onToolEvent: (SandboxToolEvent) -> Unit = {},
        onExecuted: (String, Long, SandboxExec.Result) -> Unit = { _, _, _ -> },
        onDelta: (ChatRole, String) -> Unit = { _, _ -> },
        /**
         * 一段新的正文要开始了。
         *
         * 一轮对话里模型可能分好几次说话（每次工具调用前后各一段），换个请求重试时
         * 还会把同一段话从头再说一遍。上层只靠 [onDelta] 分不清「接着写」与「重新写」，
         * 只能一路追加，屏幕上就会看到半截正文后面又跟一遍全文。
         *
         * [discardPrevious] 为 true 表示上一段作废（整轮重来了），界面上应当覆盖而不是另起一条。
         */
        onStreamRestart: (ChatRole, Boolean) -> Unit = { _, _ -> },
        /**
         * 服务端纠正了某一段的全文：**整段替换**，不是追加。
         *
         * 有的网关把正文拆开下发——开头几个字符走 `output_text.delta`，其余只在
         * `output_text.done` 里给。只按增量拼，屏幕上会停在开头那几个字符
         * （实际见到的表现：正文前面永远剩两个星号）。
         *
         * [text] 是**当前这一段**的完整正文，不是整轮累积：一次提问里模型可能说
         * 好几段（两次工具调用之间各一段），上层把它覆盖到正在显示的那条消息上。
         */
        onLive: (ChatRole, String) -> Unit = { _, _ -> },
        /**
         * 这一段正文说完了：它不会再增长，界面上该把打字光标收掉。
         *
         * 与 [onStreamRestart] 的区别是这里**没有**「接下来要说新的一段」。
         * 模型说完一句过渡话往往就转去调工具，而工具可能跑几十秒——光标不收，
         * 用户看到的是「下一个步骤已经在跑了，上一段却还在写」，
         * 会以为这段话没说完、还在等它继续。
         *
         * 只在**这一轮还要继续**（有工具调用）时回调：整轮结束时由收尾逻辑统一定稿，
         * 那条路径上还要用气泡里的正文做对账，提前收掉会把最后一段弄丢。
         */
        onContentEnd: () -> Unit = {},
        /**
         * 正在压缩上下文：非空就是「压缩中」，内容是给用户看的那一行说明；空串表示压完了。
         *
         * 压缩是一次同步等模型的请求（几秒到几十秒），期间这一个回合什么都还没产出。
         * 没有这个回调，界面上只有「输入栏被禁用、光标不动」——用户会以为软件卡住了，
         * 而实际上它正在花钱、花时间把历史换成摘要。
         */
        onCompacting: (String) -> Unit = {},
        /**
         * 上下文压成摘要了：这段摘要已经写进消息流，但界面不知道。
         *
         * 没有这个回调，摘要卡要等这一轮结束（或退出会话再进来）才出现——
         * 用户明明看见「正在压缩」的提示消失了，列表里却什么都没多出来。
         */
        onSummary: (String) -> Unit = {},
    ): AgentSession

    fun drop(conversationId: String)

    fun clear()

    /**
     * 手动把这条会话的历史整体压成一份摘要（用户输入 `/compact` 时调用）。
     *
     * 与自动压缩的区别只有触发方式：**不压早期、留尾巴，而是整段压掉**，
     * 压完把模型调用计数归零。用户主动敲这个命令，通常是已经撞到中转站的
     * 「输出次数」上限、想把上下文清成最短再继续。
     *
     * 不需要沙箱：压缩只是「拿历史问一次模型」，和会话里有没有可用沙箱无关——
     * 沙箱恰好挂掉的时候，用户仍然应该能压一次再换个会话继续。
     *
     * 默认实现给基础版：那里没有本机引擎，回一句能看懂的话，不抛异常。
     */
    suspend fun compact(conversationId: String, config: CustomModelConfig): CompactResult =
        CompactResult(false, reason = "当前版本不支持本机模型的上下文压缩")

    /**
     * 用最小请求验证自定义模型配置是否可用。
     *
     * 单独做这个入口的理由：用户填完 key 只能靠"发一条消息试试"，失败了你也不知道
     * 是 key 错、地址错还是模型名错。这里直接要一句最短回复，把具体错误原样带回来。
     */
    suspend fun testConnection(cfg: CustomModelConfig): Result<String>
}
