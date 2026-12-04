package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Test
import cn.cloudbuddy.app.data.net.ApiProtocol
import cn.cloudbuddy.app.data.net.EndpointResolver

/**
 * 端点地址的拆分。
 *
 * 这条逻辑看着只是字符串处理，实际上决定「填了地址以后能不能连上」：
 * 之前把 `/v1` 留在 baseUrl 里，ktor 解析相对路径时会把 base 的最后一段替换掉，
 * 于是请求打到 `/chat/completions`（`/v1` 没了），端点回 404。
 * 所以这里断言的是**base 只留 origin**，路径前缀必须整段进 requestPath。
 *
 * 后半段是两套协议的路径规则：`/v1/responses` 与 `/v1/chat/completions`
 * 是两条不同的地址，任何一种「叠起来」的写法（`/v1/responses/chat/completions`）
 * 都必然 404，而用户看到的只是「地址不对」。
 */
class EndpointResolveTest {

    @Test
    fun `裸域名补 v1 路径`() {
        val r = EndpointResolver.resolve("https://api.deepseek.com")
        assertEquals("https://api.deepseek.com", r.baseUrl)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `填 v1 时 v1 进路径而不是留在 base`() {
        val r = EndpointResolver.resolve("https://ai-api.minekuai.cn/v1")
        assertEquals("https://ai-api.minekuai.cn", r.baseUrl)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `深层前缀原样保留`() {
        // 智谱 / 火山这类端点的版本号前面还有一层固定路径。
        val r = EndpointResolver.resolve("https://open.bigmodel.cn/api/paas/v4")
        assertEquals("https://open.bigmodel.cn", r.baseUrl)
        assertEquals("api/paas/v4/chat/completions", r.requestPath)
    }

    @Test
    fun `贴完整端点时只剥掉 chat completions`() {
        val r = EndpointResolver.resolve("https://api.deepseek.com/v1/chat/completions")
        assertEquals("https://api.deepseek.com", r.baseUrl)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `带端口与大小写 scheme 都能拆`() {
        val r = EndpointResolver.resolve("HTTP://127.0.0.1:8000/v1")
        assertEquals("HTTP://127.0.0.1:8000", r.baseUrl)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `不填协议时整体透传`() {
        // 不在这里猜 scheme：改成 https 只会让用户以为自己填错了域名。
        val r = EndpointResolver.resolve("api.deepseek.com/v1")
        assertEquals("api.deepseek.com/v1", r.baseUrl)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `空地址不炸`() {
        val r = EndpointResolver.resolve("  ")
        assertEquals("", r.baseUrl)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `预览地址与实际请求一致`() {
        assertEquals(
            "https://ai-api.minekuai.cn/v1/chat/completions",
            EndpointResolver.previewPath("https://ai-api.minekuai.cn/v1/")
        )
    }

    // ---- Responses ----

    @Test
    fun `地址以 responses 结尾时自动识别为 Responses`() {
        val r = EndpointResolver.resolve("https://api.openai.com/v1/responses")
        assertEquals("https://api.openai.com", r.baseUrl)
        assertEquals("v1/responses", r.requestPath)
        assertEquals(ApiProtocol.RESPONSES, EndpointResolver.detect("https://api.openai.com/v1/responses"))
    }

    @Test
    fun `自动识别忽略尾部斜杠与大小写`() {
        assertEquals(
            ApiProtocol.RESPONSES,
            EndpointResolver.detect("https://x.com/V1/Responses/")
        )
        assertEquals(ApiProtocol.CHAT, EndpointResolver.detect("https://x.com/v1/chat/completions"))
        // 只是名字里带 responses 的普通路径，不能误判成 Responses
        assertEquals(ApiProtocol.CHAT, EndpointResolver.detect("https://x.com/v1/responses-proxy/chat"))
    }

    @Test
    fun `显式选了 Responses 时裸域名补 v1 responses`() {
        val r = EndpointResolver.resolve("https://api.openai.com", ApiProtocol.RESPONSES)
        assertEquals("v1/responses", r.requestPath)
        val v1 = EndpointResolver.resolve("https://api.openai.com/v1", ApiProtocol.RESPONSES)
        assertEquals("v1/responses", v1.requestPath)
    }

    @Test
    fun `显式选了 Chat 时把 responses 结尾换成 chat completions`() {
        // 最容易写出来的 bug：只剥 chat/completions，于是拼成
        // /v1/responses/chat/completions，用户怎么改都连不上。
        val r = EndpointResolver.resolve("https://api.openai.com/v1/responses", ApiProtocol.CHAT)
        assertEquals("v1/chat/completions", r.requestPath)
    }

    @Test
    fun `深层前缀在 Responses 下也保留`() {
        val r = EndpointResolver.resolve("https://gateway.example.com/openai/v1", ApiProtocol.RESPONSES)
        assertEquals("https://gateway.example.com", r.baseUrl)
        assertEquals("openai/v1/responses", r.requestPath)
    }

    @Test
    fun `Responses 的模型列表仍在 v1 models`() {
        assertEquals(
            "https://api.openai.com/v1/models",
            EndpointResolver.modelsUrl("https://api.openai.com/v1/responses")
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            EndpointResolver.modelsUrl("https://api.openai.com", ApiProtocol.RESPONSES)
        )
        // 深层前缀下同样只剥掉协议那一段
        assertEquals(
            "https://gateway.example.com/openai/v1/models",
            EndpointResolver.modelsUrl("https://gateway.example.com/openai/v1", ApiProtocol.RESPONSES)
        )
    }

    @Test
    fun `Responses 的预览地址就是 responses 本身`() {
        assertEquals(
            "https://api.openai.com/v1/responses",
            EndpointResolver.previewPath("https://api.openai.com/v1/responses")
        )
    }
}
