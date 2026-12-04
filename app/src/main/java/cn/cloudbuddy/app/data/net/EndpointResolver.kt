package cn.cloudbuddy.app.data.net

/**
 * 端点说的是哪套协议。
 *
 * 同样叫「OpenAI 兼容」，`/chat/completions` 与 `/responses` 的**请求体和流事件
 * 完全不同**：前者发 `messages`，后者发 `input`；前者回 `choices[].delta`，
 * 后者回 `response.output_text.delta`。所以只把地址改成 `/v1/responses`
 * 是不够的——服务端会因为你给的是 `messages` 直接回 400。
 *
 * [AUTO] 按地址猜（见 [EndpointResolver.detect]），猜的依据就是用户填的路径：
 * 填了 `/v1/responses` 就是要 Responses，这是不会再变的约定。
 */
enum class ApiProtocol(val key: String, val label: String, val short: String) {
    AUTO("", "自动", "自动"),
    CHAT("chat", "Chat Completions", "Chat"),
    RESPONSES("responses", "Responses", "Responses");

    companion object {
        fun of(raw: String?): ApiProtocol {
            val k = raw.orEmpty().trim().lowercase()
            return entries.firstOrNull { it.key == k && it != AUTO } ?: AUTO
        }
    }
}

/**
 * OpenAI 兼容端点的地址归一化。
 *
 * 这里处理的是一个**必然会被踩到**的问题：各家服务的"地址"填法并不统一。
 *
 * | 用户填写 | 期望请求 | 直接交给 Koog 的结果 |
 * | --- | --- | --- |
 * | `https://api.deepseek.com` | `/v1/chat/completions` | 对 |
 * | `https://api.deepseek.com/v1` | `/v1/chat/completions` | `/chat/completions` → **404** |
 * | `https://x.com/v1/chat/completions` | `/v1/chat/completions` | 路径重复 → **404** |
 *
 * 用户照 OpenAI 的习惯填 `/v1` 是最常见的做法（官方文档、各种教程都这么写），
 * 所以不能要求用户去理解路径拼接规则，必须自己吃掉这层差异。
 * 拼接的真实规则见 [resolve]：**base 只留 origin，路径全部放进 path**。
 *
 * 拆成纯函数是为了能单测：这条逻辑错了整个功能就用不了，而它完全不需要网络。
 */
object EndpointResolver {

    /** 归一化结果：给请求层用的 base 与相对路径。 */
    data class Resolved(
        /** 只含 `scheme://host:port`，不含任何路径段（见 [resolve] 里 ktor 的拼接规则）。 */
        val baseUrl: String,
        /** 相对 [baseUrl] 的路径，如 `v1/chat/completions` 或 `v1/responses`。 */
        val requestPath: String,
    )

    const val DEFAULT_PATH = "v1/chat/completions"
    const val DEFAULT_RESPONSES_PATH = "v1/responses"

    /** 两个协议各自的「最后一段」与缺省路径。 */
    private val CHAT_TAIL = "chat/completions"
    private val RESPONSES_TAIL = "responses"

    private fun tailOf(protocol: ApiProtocol): String =
        if (protocol == ApiProtocol.RESPONSES) RESPONSES_TAIL else CHAT_TAIL

    private fun defaultPathOf(protocol: ApiProtocol): String =
        if (protocol == ApiProtocol.RESPONSES) DEFAULT_RESPONSES_PATH else DEFAULT_PATH

    /**
     * 拆 `scheme://host[:port]` 与它后面的路径。
     *
     * 只认 http(s)：填成 `api.deepseek.com`（少 scheme）或本地 socket 路径时整体透传，
     * 让下游报「地址不对」，而不是在这里被改写成一个更难认的地址。
     */
    private val ORIGIN = Regex("^(https?://[^/]+)(/.*)?$", RegexOption.IGNORE_CASE)

    /**
     * 按用户填的地址猜协议。
     *
     * 只有「以 `/responses` 结尾」才判成 Responses。这不是偷懒：真实世界里
     * 没人会把 chat 端点挂在 `/responses` 路径下，而所有 Responses 兼容实现
     * （OpenAI 官方、xAI、各家网关）都以 `/v1/responses` 收尾。
     * 猜错的代价是用户在设置里显式选一次协议，而不是永远用不了。
     */
    fun detect(rawUrl: String): ApiProtocol {
        val t = rawUrl.trim().trimEnd('/').lowercase()
        return if (t.endsWith("/" + RESPONSES_TAIL)) ApiProtocol.RESPONSES else ApiProtocol.CHAT
    }

    /** 显式选择优先，[ApiProtocol.AUTO] 时按地址猜。 */
    fun protocolOf(rawUrl: String, chosen: ApiProtocol): ApiProtocol =
        if (chosen == ApiProtocol.AUTO) detect(rawUrl) else chosen

    /**
     * 把用户填的地址拆成「根地址 + 路径」。
     *
     * **根地址只保留 scheme://host:port，路径前缀全部挪进 [Resolved.requestPath]。**
     * 这不是审美选择，是 Koog 0.6.0 + ktor 的真实行为：请求 path 是**相对路径**，
     * ktor 解析时会替换掉 base 的最后一段。所以 `baseUrl=.../v1` 配
     * `path=chat/completions` 打出去的是 `/chat/completions`（`/v1` 被吃掉），
     * 端点回一句 404 "Not found"。也就是说「按 OpenAI 习惯填 /v1」这个最常见的
     * 填法，以前是**连不上**的——模型列表能拉（那条请求是我们自己拼的完整 URL），
     * 一发消息就 404，用户只会以为自己 key 填错了。
     *
     * 规则按优先级：
     * 1. 去掉首尾空白与尾部斜杠；
     * 2. 已经以 `/chat/completions` 或 `/responses` 结尾（用户直接贴了完整端点）→ 剥掉；
     * 3. 拆 origin 与剩下的路径前缀；
     * 4. 前缀为空 → 按协议的缺省路径；否则前缀 + 协议的最后一段。
     *
     * 第 2 步两个后缀都剥：用户已经贴了 `/v1/responses`、协议又显式选了
     * Chat Completions 时，结果应该是 `/v1/chat/completions`，而不是
     * `/v1/responses/chat/completions`（这是最容易写出来的一行 bug）。
     */
    fun resolve(rawUrl: String, protocol: ApiProtocol = ApiProtocol.AUTO): Resolved {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return Resolved("", defaultPathOf(protocolOf("", protocol)))

        val proto = protocolOf(trimmed, protocol)
        val tail = tailOf(proto)

        // 用户贴了完整端点：把最后一段剥掉，剩下的都算前缀。
        var rest = trimmed
        for (marker in listOf("/" + CHAT_TAIL, "/" + RESPONSES_TAIL)) {
            if (rest.lowercase().endsWith(marker)) {
                rest = rest.dropLast(marker.length).trimEnd('/')
                break
            }
        }

        val match = ORIGIN.find(rest)
            // 不像 http(s) 地址（只填了主机名之类）：整体当 base，让下游去报错，
            // 硬拆只会把用户填错的地址改成一个更难认的地址。
            ?: return Resolved(rest, defaultPathOf(proto))
        val origin = match.groupValues[1]
        val prefix = match.groupValues[2].trim('/')
        val path = if (prefix.isEmpty()) defaultPathOf(proto) else "$prefix/$tail"
        return Resolved(origin, path)
    }

    /**
     * 模型列表（`GET /models`）的完整地址。
     *
     * 必须跟对话端点走同一套前缀规则：裸域名按缺省补 `v1` 的端点
     * （OpenAI、Moonshot 都是这样）在根上并没有 `/models`，直接拼
     * `https://api.openai.com/models` 会拿到 404，而用户看到的提示却是
     * 「地址不对」——他会去反复改那个明明是对的地址。
     */
    fun modelsUrl(rawUrl: String, protocol: ApiProtocol = ApiProtocol.AUTO): String {
        val r = resolve(rawUrl, protocol)
        if (r.baseUrl.isBlank()) return ""
        // requestPath 是 "v1/chat/completions" 或 "v1/responses"：
        // 剥掉协议那一段，剩下的前缀（含 v1）原样保留。
        // 注意不能用 substringBeforeLast('/')——那只会去掉 "completions"，
        // 拼出来是 /v1/chat/models。
        val path = r.requestPath
        val prefix = when {
            path.endsWith("/" + CHAT_TAIL) -> path.dropLast(CHAT_TAIL.length + 1)
            path.endsWith("/" + RESPONSES_TAIL) -> path.dropLast(RESPONSES_TAIL.length + 1)
            else -> path
        }.trimEnd('/')
        val tail = if (prefix.isEmpty()) "models" else "$prefix/models"
        return r.baseUrl.trimEnd('/') + "/" + tail
    }

    /**
     * 给用户看的「请求会打到哪」提示。
     *
     * 设置页把它显示出来，用户能立刻发现自己填错了，不用等发消息才看到 404。
     */
    fun previewPath(rawUrl: String, protocol: ApiProtocol = ApiProtocol.AUTO): String {
        val r = resolve(rawUrl, protocol)
        if (r.baseUrl.isBlank()) return "（未填写地址）"
        return r.baseUrl + "/" + r.requestPath
    }
}
