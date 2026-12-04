package cn.cloudbuddy.app.data.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import cn.cloudbuddy.app.data.net.ApiProtocol
import cn.cloudbuddy.app.data.net.EndpointResolver

/**
 * 一个模型提供商（OpenAI 兼容端点）：名称、地址、Key、开关，以及它名下的模型清单。
 *
 * 之前只有一个全局端点（customBaseUrl + customApiKey），所有模型都挤在那一个
 * 地址底下——用户同时用 DeepSeek 官方和一个中转站就没法配。照 RikkaHub 的
 * ProviderSetting 结构拆开：提供商是独立实体，模型挂在提供商下面，
 * 会话选模型时按「提供商 + 模型」唯一定位。
 *
 * 协议支持 OpenAI 的两套：Chat Completions 与 Responses（见 [ApiProtocol]）；
 * Claude / Gemini 原生协议要接时再给这里加子类。
 */
data class LlmProvider(
    /** 稳定标识。模型与选型都引用它，改名字不影响已选的模型。 */
    val id: String,
    /** 界面显示名，如「DeepSeek 官方」「某某中转」。 */
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    /** 关掉的提供商不参与请求，模型清单保留（重新打开开关就回来）。 */
    val enabled: Boolean = true,
    /**
     * 自定义请求路径（相对地址的路径部分，如 `v1/chat/completions`，或完整 URL）。
     * 空 = 按 [EndpointResolver] 的统一规则拼；个别网关的路径不在 `/chat/completions`
     * 结尾时用它覆盖（照 RikkaHub 的 chatCompletionsPath 字段）。
     */
    val chatPath: String = "",
    /** 自定义请求头。中转站的鉴权头（如 `HTTP-Referer`、`X-Title`）从这里加。 */
    val headers: Map<String, String> = emptyMap(),
    /**
     * 这条提供商请求时带的 User-Agent；空 = 不覆盖，用引擎默认。
     *
     * 为什么要单独一个字段而不是塞进 [headers]：不是所有网关都按 UA 放行，但按 UA
     * 识别客户端的网关（agentrouter、claude-code-router 这类）会直接 401 —— 它要看到
     * 自己认识的那个客户端名字。放进 headers 也能工作，但用户得知道 `User-Agent`
     * 这个拼写、还得自己抄一长串；单独给个输入框加两个预设，是照
     * DSH 官方 dsh-user-agent 插件与 RikkaHub 的 provider 配置做的。
     */
    val userAgent: String = "",
    /**
     * 接口协议。空串 = 自动（地址以 `/responses` 结尾就用 Responses）。
     *
     * 单独一档而不是让用户去改「请求路径」：把路径改成 `/v1/responses` 只会改地址，
     * 请求体还是 `messages`，服务端照样 400 —— 用户完全看不出问题出在哪。
     */
    val protocol: String = "",
) {
    val usable: Boolean get() = baseUrl.isNotBlank() && apiKey.isNotBlank()

    /** 实际使用的协议，见 [ApiProtocol]（显式优先，否则按地址猜）。 */
    val apiProtocol: ApiProtocol
        get() = EndpointResolver.protocolOf(
            if (chatPath.isNotBlank()) chatPath else baseUrl,
            ApiProtocol.of(protocol),
        )

    /** 选择键里的紧凑形态，模型卡与聊天选择器显示用。 */
    val label: String get() = name.trim().ifBlank { baseUrl.take(24) }

    fun encode(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("baseUrl", baseUrl)
        .put("apiKey", apiKey)
        .put("enabled", enabled)
        .put("chatPath", chatPath)
        // 空 UA 不落盘：老数据的 decode 会自然得到 ""，写进去只是多一个空字段。
        .putOpt("userAgent", userAgent.takeIf { it.isNotBlank() })
        // 同上：auto（空串）不落盘，decode 自然得到 ""。
        .putOpt("protocol", protocol.takeIf { it.isNotBlank() })
        .put("headers", JSONObject(headers))

    companion object {
        fun decodeList(raw: String?): List<LlmProvider> {
            if (raw.isNullOrBlank()) return emptyList()
            val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = ArrayList<LlmProvider>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val id = o.optString("id").trim()
                if (id.isBlank()) continue
                val headers = LinkedHashMap<String, String>()
                o.optJSONObject("headers")?.let { h ->
                    val keys = h.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = h.optString(k)
                        if (k.isNotBlank() && v.isNotBlank()) headers[k] = v
                    }
                }
                out.add(
                    LlmProvider(
                        id = id,
                        name = o.optString("name").trim(),
                        baseUrl = o.optString("baseUrl").trim(),
                        apiKey = o.optString("apiKey").trim(),
                        enabled = o.optBoolean("enabled", true),
                        chatPath = o.optString("chatPath").trim(),
                        headers = headers,
                        userAgent = o.optString("userAgent").trim(),
                        protocol = o.optString("protocol").trim(),
                    )
                )
            }
            return out
        }

        fun encodeList(providers: List<LlmProvider>): String {
            val array = JSONArray()
            providers.forEach { array.put(it.encode()) }
            return array.toString()
        }

        fun newId(): String = "p-" + UUID.randomUUID().toString().take(8)

        /** 多行文本（`Key: Value` 每行一条）解析成请求头；空行与没有冒号的行忽略。 */
        fun parseHeaders(text: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            text.lines().forEach { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) return@forEach
                val k = line.take(idx).trim()
                val v = line.substring(idx + 1).trim()
                if (k.isNotBlank() && v.isNotBlank()) out[k] = v
            }
            return out
        }

        /** 请求头转回多行文本，编辑框显示用。 */
        fun headersToText(headers: Map<String, String>): String =
            headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
    }
}

/**
 * User-Agent 预设。
 *
 * 值不是编的，都来自这两个客户端的真实请求：
 * - DSH（DeepSeek Harness）：官方 `dsh-user-agent` 插件文档里写的默认值，
 *   DSH 自己给模型请求加的就是这一串。
 * - WorkBuddy：桌面端调 API 时请求头里的形态（`WorkBuddy/<版本>`）；
 *   页面请求才是那串带 Chrome/Electron 的完整 UA。中转站按 `contains("WorkBuddy")`
 *   判断，短形态更接近真实调用，也不会因为抄了旧版本号里的 Chromium 版本而显得可疑。
 *
 * 版本号会随客户端升级变化，这里只是「像某个客户端」的起点，用户可以随时改。
 */
object UserAgentPresets {

    const val DSH = "DeepSeek-Harness/0.1 (+https://github.com/deepseek-ai/dsh)"
    const val WORKBUDDY = "WorkBuddy/5.11.3"

    data class Preset(val label: String, val value: String)

    val all: List<Preset> = listOf(
        Preset("WorkBuddy", WORKBUDDY),
        Preset("DSH", DSH),
    )
}
