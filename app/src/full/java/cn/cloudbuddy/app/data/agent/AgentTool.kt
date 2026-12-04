package cn.cloudbuddy.app.data.agent

import cn.cloudbuddy.app.data.sandbox.SandboxExec
import cn.cloudbuddy.app.data.settings.TodoBoard
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 工具的安全等级。
 *
 * 现在只用来在 description 末尾给模型标一句副作用（见 [ToolRegistry.specOf]），
 * 让它在「能一次做完」和「拆成几次」之间自己权衡。审批弹窗还没接，
 * 但字段先留着——将来加「只读自动 / 每步都问」的档位时，判定依据就是它，
 * 到时候不用再回来改一遍所有工具。
 */
enum class ToolSafety(val label: String) {
    /** 纯读取，无副作用 */
    READ_ONLY("只读"),

    /** 会改动沙箱里的文件 */
    WRITE("写操作"),

    /** 会发起网络请求 */
    NETWORK("联网"),
}

/**
 * 一次工具执行的结果。
 *
 * [artifact] 是这次调用产生的产物在沙箱里的路径，界面可以据此渲染产物卡片；
 * [images] 是取到的图片（沙箱内路径），交给引擎在下一轮补成一条用户消息——
 * OpenAI 协议的 `role=tool` 消息不能带图，只能这么绕。
 */
data class ToolResult(
    val ok: Boolean,
    val content: String,
    val artifact: String = "",
    val images: List<String> = emptyList(),
    /**
     * 命令的退出码，null 表示协议层没给。
     *
     * 工具需要它区分「没结果」和「出错」：`grep` 退出 1 是没匹配（正常），
     * 2 才是正则写错。只靠 [ok] 一位表达不了这个差别。
     */
    val exitCode: Int? = null,
) {
    companion object {
        fun ok(text: String, artifact: String = "") = ToolResult(true, text, artifact)
        fun fail(text: String) = ToolResult(false, text)
        fun withImages(text: String, images: List<String>) =
            ToolResult(true, text, "", images.filter { it.isNotBlank() })
    }
}

/**
 * 工具执行上下文：一次会话的沙箱接入点 + 回调。
 *
 * 会话隔离仍然靠「一个沙箱一套实例」：不同会话的 agent 各持一份 ToolContext，
 * 所以这里不需要再按 conversationId 换目录（设备端才需要，见 DSH 的 withSession）。
 *
 * token 会就地续期：agent 实例是长活的，而续期发生在工具调用内部，
 * 不更新的话下一次调用又拿旧 token 去撞 401。
 */
class ToolContext(
    /** 这条 agent 服务的会话。任务清单按它分键 */
    val conversationId: String,
    val exec: SandboxExec,
    /** 该会话沙箱的 envd 网关地址 */
    val endpoint: String,
    initialToken: String,
    /** token 过期时向云端换新（实测 72 小时有效期），失败返回 null */
    val tokenRefresher: suspend () -> String? = { null },
    /** 一条命令跑完的完整回执，交给上层写命令日志（终端窗口） */
    val onExecuted: (String, Long, SandboxExec.Result) -> Unit = { _, _, _ -> },
    /** 多步任务清单；为空表示这条 agent 不带清单能力 */
    val todos: TodoBoard? = null,
) {

    @Volatile
    private var token: String = initialToken

    /** 供工具内部拼命令用（[runTool] 已处理续期，直接执行请走它） */
    fun currentToken(): String = token

    private suspend fun refreshToken(): String? {
        val fresh = runCatching { tokenRefresher() }.getOrNull()
        if (!fresh.isNullOrBlank()) token = fresh
        return fresh
    }

    /**
     * 原始执行：拿到 [SandboxExec.Result]，不做成败判断、不拼文本。
     *
     * 失败不抛异常：工具调用的失败要以「文本」的形式回给模型，让它自己调整，
     * 而不是把整轮对话炸掉。取消例外——那是用户点了停止，必须原样往上抛。
     *
     * [log] 为 false 时不写终端日志：大文件分块传输会连发好几次，每次都记的话
     * 终端里只剩下一串 `printf %s '…'`，用户真正想看的命令被淹掉。
     */
    suspend fun execute(
        command: String,
        timeoutSec: Int = DEFAULT_TIMEOUT,
        log: Boolean = true,
    ): SandboxExec.Result {
        val startedAt = System.currentTimeMillis()
        val r = exec.run(
            endpoint = endpoint,
            token = token,
            command = command,
            timeoutSec = timeoutSec.coerceIn(1, MAX_TIMEOUT),
            onUnauthorized = { refreshToken() },
        )
        // 命令一跑完就把回执交给终端：那一刻用户正盯着输出看。
        // 「开始 / 结束」的界面事件不在这里发 —— 成败要等 [ToolResult] 才知道，
        // 由调用方（SessionAgent 的 executeTools）统一发，避免出现两张卡。
        if (log) runCatching { onExecuted(command, startedAt, r) }
        return r
    }

    /**
     * 跑一条命令，返回可直接回给模型的 [ToolResult]。
     *
     * [okCodes] 是「算成功」的退出码集合，默认只有 0。`grep` 要把 1 也算进去：
     * 无匹配是正常结果，标成失败会让模型以为命令坏了，回头重跑一次同样的搜索。
     */
    suspend fun runToolResult(
        tool: String,
        detail: String,
        command: String,
        timeoutSec: Int = DEFAULT_TIMEOUT,
        okCodes: Set<Int> = setOf(0),
    ): ToolResult {
        val r = execute(command, timeoutSec)
        val code = r.exitCode
        // code 为 null 表示协议层没给退出码（老版本 envd / 帧缺失），
        // 这种情况不能判失败：命令很可能已经跑完了，只是回执不全。
        val ok = r.error == null && (code == null || code in okCodes)
        return ToolResult(ok, format(r), exitCode = code)
    }

    /** 只要文本、不关心成败的旧调用点。 */
    suspend fun runTool(
        tool: String,
        detail: String,
        command: String,
        timeoutSec: Int = DEFAULT_TIMEOUT,
        okCodes: Set<Int> = setOf(0),
    ): String = runToolResult(tool, detail, command, timeoutSec, okCodes).content

    private fun format(r: SandboxExec.Result): String {
        val sb = StringBuilder()
        if (r.stdout.isNotBlank()) sb.append(r.stdout)
        if (r.stderr.isNotBlank()) {
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append("[stderr]\n").append(r.stderr)
        }
        if (r.error != null) {
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append("[error] ").append(r.error)
        }
        r.exitCode?.let { if (it != 0) sb.append("\n[exit ").append(it).append("]") }
        val text = sb.toString().trim()
        return clampOutput(text.ifEmpty { "（无输出，退出码 ${r.exitCode}）" })
    }

    companion object {
        /** 沙箱里的默认工作目录 */
        const val WORKDIR = "/workspace"

        /** 单次命令的默认超时（秒） */
        const val DEFAULT_TIMEOUT = 120

        /** 超时上限：再长就该拆成后台任务了 */
        const val MAX_TIMEOUT = 900

        /**
         * 单次工具结果回灌给模型的上限。
         *
         * 之前是 60_000 并且**只留头部**，于是 `grep` 命中几百行的结果里，
         * 真正要看的那一段常常正好被砍掉，模型只能重跑一次同样的命令。
         * 现在留头也留尾（报错与结论都在末尾），超限时明确告诉它怎么精确取。
         */
        const val MAX_OUTPUT = 100_000
        private const val HEAD_KEEP = 60_000
        private const val TAIL_KEEP = 20_000

        /**
         * 截断长输出：保留头尾、砍掉中间。
         *
         * 只砍中间是有讲究的——文件头告诉你「这是什么」，命令输出末尾告诉你
         * 「成没成」，中间那段通常是重复的日志行。
         */
        fun clampOutput(s: String): String {
            if (s.length <= MAX_OUTPUT) return s
            val head = s.take(HEAD_KEEP)
            val tail = s.takeLast(TAIL_KEEP)
            val omitted = s.length - head.length - tail.length
            return buildString {
                append(head)
                append("\n\n…〔中间 ").append(omitted).append(" 字已省略〕…\n")
                append("要看被省略的部分，别重复执行原操作：\n")
                append("- 缩小范围：给 grep 加 path / glob，或给 run_shell 加 head / sed -n '起,止p'\n")
                append("- 按位置读：read_file 传 offset 与 maxChars\n\n")
                append(tail)
            }
        }
    }
}

/**
 * 一个可被模型调用的工具。
 *
 * `parameters` 定成 JsonObject 而不是让每个工具手写字符串：手写 JSON 极易漏引号/逗号，
 * 编译期查不出来，走 [Schema] 构造器能保证结构合法，schema 本身也可以被单测覆盖。
 */
interface AgentTool {
    val name: String
    val description: String
    val safety: ToolSafety

    /** JSON Schema（type: object） */
    val parameters: JsonObject

    /**
     * 当前配置下这个工具**是否存在**。
     *
     * 关掉的能力不该继续把 schema 挂在每次请求里——那是实打实的 token。
     * 默认恒真；写在接口里而不是给注册表加白名单，因为「要不要出现」本来就是工具自己的属性。
     */
    val enabled: () -> Boolean get() = { true }

    suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult

    /**
     * 界面上一行参数摘要。
     *
     * 刻意不用 `args.toString()`：那会把 `{"path":"index.html"}` 连同括号引号
     * 糊到窄屏上，用户看到的是一堆符号。这里只留「键=值」，无参工具返回空串。
     */
    fun summarize(args: JsonObject): String = args.entries
        .joinToString(" · ") { (key, value) ->
            val raw = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
            "$key=${raw.take(24)}"
        }
        .take(90)
}

/** JSON Schema 构造器。参数写错在编译期就发现，不用等模型 400。 */
object Schema {

    fun obj(
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            properties.forEach { (key, schema) -> put(key, schema) }
        }
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach { add(it) } }
        }
        // 刻意不写 additionalProperties=false：那是本地推理工具的写法，
        // 我们走各家的 OpenAI 兼容端点，其中一部分会把严格校验一路透传，
        // 模型多带一个字段就整轮 400。工具自己只读需要的键，多余参数无害。
    }

    fun str(desc: String, enum: List<String>? = null): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", desc)
        if (enum != null) putJsonArray("enum") { enum.forEach { add(it) } }
    }

    fun num(desc: String): JsonObject = buildJsonObject {
        put("type", "number")
        put("description", desc)
    }

    fun int(desc: String, min: Int? = null, max: Int? = null): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", desc)
        if (min != null) put("minimum", min)
        if (max != null) put("maximum", max)
    }

    fun bool(desc: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", desc)
    }

    /**
     * 任意键值对（值都是字符串）。
     *
     * [obj] 会把外层对象的 additionalProperties 置为 false，所以这里必须单独
     * 声明 `additionalProperties: {"type":"string"}`，否则模型传什么键都会被判非法。
     */
    fun strMap(desc: String): JsonObject = buildJsonObject {
        put("type", "object")
        put("description", desc)
        putJsonObject("additionalProperties") { put("type", "string") }
    }

    /** 字符串数组 */
    fun arr(desc: String, itemType: String = "string"): JsonObject = buildJsonObject {
        put("type", "array")
        put("description", desc)
        putJsonObject("items") { put("type", itemType) }
    }

    /** 对象数组（每项结构由 [itemProps] 给出） */
    fun objArr(desc: String, itemProps: Map<String, JsonObject>, required: List<String> = emptyList()): JsonObject =
        buildJsonObject {
            put("type", "array")
            put("description", desc)
            put("items", obj(itemProps, required))
        }
}

/** 从参数里安全取字符串。空串与字面 "null" 都当「没给」 */
fun JsonObject.strOf(key: String): String? =
    this[key]?.let { if (it is JsonPrimitive) it.contentOrNull else null }
        ?.takeIf { it.isNotBlank() && it != "null" }

/**
 * 取原始字符串，**不过滤空串**。
 *
 * [strOf] 把空串当成「没给」，这对大多数参数是对的，但对
 * 「把这段替换成空（也就是删掉）」这种语义就是错的，所以单独开一个。
 */
fun JsonObject.rawStrOf(key: String): String? {
    val element = this[key] as? JsonPrimitive ?: return null
    return element.contentOrNull
}

fun JsonObject.intOf(key: String): Int? = strOf(key)?.trim()?.toDoubleOrNull()?.toInt()

fun JsonObject.doubleOf(key: String): Double? = strOf(key)?.trim()?.toDoubleOrNull()

fun JsonObject.boolOf(key: String, default: Boolean = false): Boolean =
    strOf(key)?.trim()?.lowercase()?.let { it == "true" || it == "1" || it == "yes" } ?: default

fun jsonArrayOfStrings(values: List<String>): JsonArray = buildJsonArray { values.forEach { add(it) } }

/**
 * 读一个字符串数组参数。
 * 模型经常把数组写成 `"["a","b"]"`（字符串里裹着 JSON）而不是真数组，两种都要认。
 */
fun JsonObject.stringListOf(key: String): List<String> {
    val element = this[key] ?: return emptyList()
    if (element is JsonArray) {
        return element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
    }
    val raw = strOf(key) ?: return emptyList()
    val trimmed = raw.trim()
    if (trimmed.startsWith("[")) {
        runCatching {
            val arr = kotlinx.serialization.json.Json.parseToJsonElement(trimmed)
            if (arr is JsonArray) {
                return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
            }
        }
    }
    // 退化成用换行 / 分号分隔的纯文本，也比直接丢掉强
    return trimmed.split('\n', ';', '|').map { it.trim().trimStart('-', '*', ' ') }.filter { it.isNotBlank() }
}

/** 读一个对象数组参数（如 multi_edit 的 edits）。字符串里裹 JSON 的形态也认。 */
fun JsonObject.objectListOf(key: String): List<JsonObject> {
    val element = this[key] ?: return emptyList()
    val arr: JsonArray = when (element) {
        is JsonArray -> element
        is JsonPrimitive -> {
            val raw = element.contentOrNull?.trim().orEmpty()
            if (!raw.startsWith("[")) return emptyList()
            runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) as? JsonArray }
                .getOrNull() ?: return emptyList()
        }
        else -> return emptyList()
    }
    return arr.mapNotNull { it as? JsonObject }
}

/**
 * 读一个「键值对」参数。
 *
 * 和 [stringListOf] 一样，模型有时把对象写成字符串里裹着的 JSON，两种形态都认。
 */
fun JsonObject.stringMapOf(key: String): Map<String, String> {
    val element = this[key] ?: return emptyMap()
    val obj = when (element) {
        is JsonObject -> element
        is JsonPrimitive -> {
            val raw = element.contentOrNull?.trim().orEmpty()
            if (!raw.startsWith("{")) return emptyMap()
            runCatching { kotlinx.serialization.json.Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }
        else -> null
    } ?: return emptyMap()

    val out = LinkedHashMap<String, String>()
    obj.forEach { (k, v) ->
        val value = (v as? JsonPrimitive)?.contentOrNull
        if (k.isNotBlank() && value != null) out[k] = value
    }
    return out
}
