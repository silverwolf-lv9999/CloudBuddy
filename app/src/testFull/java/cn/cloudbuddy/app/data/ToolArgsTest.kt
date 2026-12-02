package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.ToolArgs
import cn.cloudbuddy.app.data.agent.intOf
import cn.cloudbuddy.app.data.agent.rawStrOf
import cn.cloudbuddy.app.data.agent.strOf
import cn.cloudbuddy.app.data.agent.stringListOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具参数解析。
 *
 * 三种结果对应三种真实的模型行为：正常、写了真换行、输出被截断。
 * 旧实现把它们全归成「空参数」，于是工具报「缺少 path」——真正的原因被盖住。
 */
class ToolArgsTest {

    @Test
    fun `普通 JSON 正常解析`() {
        val r = ToolArgs.parse("""{"path":"a.kt","n":3}""")
        assertTrue(r is ToolArgs.Result.Ok)
        val args = (r as ToolArgs.Result.Ok).args
        assertEquals("a.kt", args.strOf("path"))
        assertEquals(3, args.intOf("n"))
    }

    @Test
    fun `空串视为无参数`() {
        val r = ToolArgs.parse("")
        assertTrue(r is ToolArgs.Result.Ok)
        assertTrue((r as ToolArgs.Result.Ok).args.isEmpty())
    }

    @Test
    fun `字符串里的裸换行能救回来`() {
        // 模型写多行文件内容时经常直接塞真换行，这在 JSON 里非法但意图明确
        val raw = "{\"path\":\"a.txt\",\"content\":\"第一行\n第二行\n第三行\"}"
        val r = ToolArgs.parse(raw)
        assertTrue("裸换行应能解析，实际 $r", r is ToolArgs.Result.Ok)
        assertEquals("第一行\n第二行\n第三行", (r as ToolArgs.Result.Ok).args.rawStrOf("content"))
    }

    @Test
    fun `已被合法转义的换行不会被二次转义`() {
        val raw = """{"path":"a.txt","content":"第一行\n第二行"}"""
        val r = ToolArgs.parse(raw)
        assertTrue(r is ToolArgs.Result.Ok)
        // 必须还原成一个真换行，而不是字面量 "\n"
        assertEquals("第一行\n第二行", (r as ToolArgs.Result.Ok).args.rawStrOf("content"))
    }

    @Test
    fun `截断的参数识别为 Truncated 而不是 Broken`() {
        val raw = """{"path":"index.html","content":"<!DOCTYPE html><html><body>"""
        val r = ToolArgs.parse(raw)
        assertTrue("应判为截断，实际 $r", r is ToolArgs.Result.Truncated)
        val t = r as ToolArgs.Result.Truncated
        assertEquals("index.html", t.recovered.strOf("path"))
    }

    @Test
    fun `截断说明里给出可执行的替代做法`() {
        val r = ToolArgs.parse("""{"path":"a","content":"半截""")
        val text = ToolArgs.explain(r)
        assertTrue(text.contains("截断"))
        assertTrue("要告诉模型改用分段写", text.contains("append_file"))
    }

    @Test
    fun `彻底写错判为 Broken`() {
        val r = ToolArgs.parse("这不是 JSON")
        assertTrue(r is ToolArgs.Result.Broken)
        assertTrue(ToolArgs.explain(r).contains("不是合法的 JSON"))
    }

    @Test
    fun `括号已闭合但引号没闭合也不会被误判成正常`() {
        val r = ToolArgs.parse("""{"path":"a.txt"} trailing""")
        assertTrue("尾部有多余内容不该当成 Ok，实际 $r", r !is ToolArgs.Result.Ok)
    }

    @Test
    fun `参数缺失时不抛异常`() {
        val r = ToolArgs.parse("{}")
        assertTrue(r is ToolArgs.Result.Ok)
        assertEquals(null, (r as ToolArgs.Result.Ok).args.strOf("path"))
    }

    @Test
    fun `stringListOf 认得字符串里裹的数组`() {
        val r = ToolArgs.parse("""{"items":"[\"a\",\"b\"]"}""") as ToolArgs.Result.Ok
        assertEquals(listOf("a", "b"), r.args.stringListOf("items"))
    }

    @Test
    fun `stringListOf 退化成分行文本`() {
        val r = ToolArgs.parse("""{"items":"- 读代码\n- 改配置"}""") as ToolArgs.Result.Ok
        assertEquals(listOf("读代码", "改配置"), r.args.stringListOf("items"))
    }
}
