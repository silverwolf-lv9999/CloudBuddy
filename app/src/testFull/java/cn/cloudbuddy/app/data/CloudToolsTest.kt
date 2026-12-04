package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.CloudTools
import cn.cloudbuddy.app.data.agent.ShellQuote
import cn.cloudbuddy.app.data.agent.ToolContext
import cn.cloudbuddy.app.data.agent.ToolRegistry
import cn.cloudbuddy.app.data.agent.ToolSafety
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.settings.TodoItem
import cn.cloudbuddy.app.data.settings.TodoBoard

/**
 * 工具表本身的一致性。
 *
 * 这些断言看着琐碎，但每一条对应一种「上线后才发现」的故障：
 * 工具名重复 → 后注册的静默覆盖前一个；schema 顶层不是 object → 端点直接 400；
 * 必填参数没出现在 properties 里 → 模型永远填不对。
 */
class CloudToolsTest {

    @Test
    fun `工具名唯一且非空`() {
        val names = CloudTools.all().map { it.name }
        assertEquals("有重复的工具名：$names", names.distinct().size, names.size)
        names.forEach { assertTrue("工具名不应为空", it.isNotBlank()) }
    }

    @Test
    fun `每个工具的参数 schema 都是 object 且有 properties`() {
        CloudTools.all().forEach { tool ->
            val schema = tool.parameters
            assertEquals("${tool.name} 的 schema 顶层必须是 object", "object", schema["type"]?.jsonPrimitive?.content)
            assertNotNull("${tool.name} 缺少 properties", schema["properties"]?.jsonObject)
        }
    }

    @Test
    fun `必填项都出现在 properties 里`() {
        CloudTools.all().forEach { tool ->
            val props = tool.parameters["properties"]?.jsonObject?.keys.orEmpty()
            val required = tool.parameters["required"]?.let { raw ->
                runCatching { raw.toString().removeSurrounding("[", "]").split(",") }.getOrDefault(emptyList())
                    .map { it.trim().trim('"') }.filter { it.isNotEmpty() }
            }.orEmpty()
            required.forEach { key ->
                assertTrue("${tool.name} 的必填项 $key 不在 properties 里", key in props)
            }
        }
    }

    @Test
    fun `工具描述都不为空且说明了用途`() {
        CloudTools.all().forEach { tool ->
            assertTrue("${tool.name} 的 description 太短", tool.description.length >= 20)
        }
    }

    @Test
    fun `写类工具被标成写操作 读类工具被标成只读`() {
        val byName = CloudTools.all().associateBy { it.name }
        assertEquals(ToolSafety.READ_ONLY, byName.getValue("read_file").safety)
        assertEquals(ToolSafety.READ_ONLY, byName.getValue("grep").safety)
        assertEquals(ToolSafety.WRITE, byName.getValue("write_file").safety)
        assertEquals(ToolSafety.WRITE, byName.getValue("edit_file").safety)
    }

    @Test
    fun `specOf 给有副作用的工具追加提示 只读工具不追加`() {
        val byName = CloudTools.all().associateBy { it.name }
        val write = ToolRegistry.specOf(byName.getValue("write_file")).toString()
        val read = ToolRegistry.specOf(byName.getValue("read_file")).toString()
        assertTrue(write.contains("副作用"))
        assertFalse(read.contains("副作用"))
    }

    @Test
    fun `enabled 为 false 的工具不进注册表`() {
        val all = CloudTools.all()
        val disabled = all.first().name
        val filtered = all.filterNot { it.name == disabled }
        val registry = ToolRegistry(filtered)
        assertFalse(registry.tools.any { it.name == disabled })
        assertEquals(null, registry.get(disabled))
        assertTrue(registry.specs().isNotEmpty())
    }

    @Test
    fun `工具名归一化认得命名空间与大小写`() {
        assertEquals("read_file", ToolRegistry.normalizeName("Read_File"))
        assertEquals("read_file", ToolRegistry.normalizeName("functions.read_file"))
        assertEquals("grep", ToolRegistry.normalizeName(" mcp/grep "))
    }

    @Test
    fun `shell 转义挡住引号注入`() {
        assertEquals("'a.txt'", ShellQuote.quote("a.txt"))
        assertEquals("'it'\\''s'", ShellQuote.quote("it's"))
        // 分号与命令替换必须整体留在引号里
        val quoted = ShellQuote.quote("a; rm -rf / #")
        assertTrue(quoted.startsWith("'") && quoted.endsWith("'"))
        assertFalse(quoted.contains("'; rm"))
    }

    @Test
    fun `任务清单按会话隔离并能渲染出进度`() {
        val board = TodoBoard(FakePrefs())
        board.set("c1", listOf(TodoItem("读代码", done = true), TodoItem("改配置")))
        board.set("c2", listOf(TodoItem("另一件事")))

        assertEquals(2, board.peek("c1").size)
        assertEquals(1, board.peek("c2").size)

        val text = board.render("c1")
        assertTrue(text.contains("[x] 1. 读代码"))
        assertTrue(text.contains("[ ] 2. 改配置"))
        assertTrue(text.contains("未完成 1 项"))

        board.clear("c1")
        assertTrue(board.peek("c1").isEmpty())
        assertEquals("", board.render("c1"))
    }

    @Test
    fun `任务清单全部完成时提示不必再更新`() {
        val board = TodoBoard(FakePrefs())
        board.set("c", listOf(TodoItem("唯一一步", done = true)))
        assertTrue(board.render("c").contains("全部完成"))
    }

    @Test
    fun `read_file 提供 lines 用于精确按行读取`() {
        val tool = CloudTools.all().first { it.name == "read_file" }
        val props = tool.parameters["properties"]?.jsonObject.orEmpty()
        // 只有 maxChars 时，模型要「只读第 120-160 行」就只能猜字符预算；
        // 实测它连试三次（读到 163/159/161 行）后放弃工具、改用 sed。
        assertTrue("read_file 缺少 lines 参数", "lines" in props)
        assertTrue("offset 与 lines 应能配合精确读取", "offset" in props)
        // 描述里必须点名 lines，否则模型不会用
        assertTrue("描述里没提 lines", "lines" in tool.description)
    }

    @Test
    fun `清单工具提醒模型收尾时把清单勾满`() {
        val tool = CloudTools.all().first { it.name == "todo_write" }
        // 早先的返回语写的是「全部完成时不用再调这个工具，直接给结论」，
        // 模型照做后清单永远停在倒数第二步，而这份清单会带进下一轮系统提示。
        assertTrue("todo_write 应要求收尾时更新清单", "标成已完成" in tool.description)
    }

    @Test
    fun `工具上下文默认按策略限制超时上限`() {
        // 常量本身是契约：run_shell 的 schema 上限与执行时的 coerce 必须一致
        assertTrue(ToolContext.MAX_TIMEOUT >= ToolContext.DEFAULT_TIMEOUT)
        assertEquals(900, ToolContext.MAX_TIMEOUT)
    }
}
