package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.agent.ToolLabels
import cn.cloudbuddy.app.data.agent.ToolCallTracker

/**
 * 工具调用的显示层：标题文案与「开始 ↔ 结束」配对。
 *
 * 这两块都只影响界面，出了错不会崩、只会显示错（标题显示成 `run_shell`）；
 * 配对错更隐蔽：一条跑完的工具永远在转圈，用户以为 agent 卡住了。
 */
class ToolLabelsTest {

    @Test
    fun `工具名换成与云端一致的中文动词`() {
        assertEquals("运行命令 · npm test", ToolLabels.label("run_shell", "npm test"))
        assertEquals("读取文件 · src/Main.kt", ToolLabels.label("read_file", "src/Main.kt"))
        assertEquals("批量修改 · a.txt", ToolLabels.label("multi_edit", "a.txt"))
    }

    @Test
    fun `摘要为空时只给动词`() {
        assertEquals("目录树", ToolLabels.label("tree", ""))
        assertEquals("更新清单", ToolLabels.label("todo_write", "   "))
    }

    @Test
    fun `外部来源的工具保留原名`() {
        // MCP / 技能的工具名是别人的，硬翻反而会让用户对不上界面与配置
        assertEquals("mcp__fs__read · a.txt", ToolLabels.label("mcp__fs__read", "a.txt"))
        assertEquals("search_web", ToolLabels.label("search_web", ""))
    }

    @Test
    fun `摘要只取第一行`() {
        assertEquals("运行命令 · ls -la", ToolLabels.label("run_shell", "ls -la\n第二行不该出现"))
    }

    @Test
    fun `摘要与工具名相同时不重复`() {
        assertEquals("运行命令", ToolLabels.label("run_shell", "run_shell"))
    }

    // ---------- 配对 ----------

    @Test
    fun `同会话来两个工具不会互相顶掉`() {
        val tracker = ToolCallTracker()
        tracker.begin("c1", "t1", "m1")
        tracker.begin("c1", "t2", "m2")

        // 后一个先回来也要收对：早先按会话只记一条时，这里会把 m2 标成已完成
        assertEquals("m2", tracker.end("c1", "t2"))
        assertEquals("m1", tracker.end("c1", "t1"))
        assertNull(tracker.end("c1", "t1"))
    }

    @Test
    fun `不同会话的同名配对号互不干扰`() {
        val tracker = ToolCallTracker()
        tracker.begin("c1", "t1", "a")
        tracker.begin("c2", "t1", "b")

        assertEquals("a", tracker.end("c1", "t1"))
        assertEquals("b", tracker.end("c2", "t1"))
    }

    @Test
    fun `没有配对号时退回按会话配对`() {
        val tracker = ToolCallTracker()
        tracker.begin("c1", "", "m1")

        assertEquals("m1", tracker.end("c1", ""))
    }

    @Test
    fun `收尾一个会话时把未结束的调用全取出来`() {
        val tracker = ToolCallTracker()
        tracker.begin("c1", "t1", "m1")
        tracker.begin("c1", "t2", "m2")
        tracker.begin("c2", "t3", "m3")

        val ended = tracker.endAll("c1").toSet()

        assertEquals(setOf("m1", "m2"), ended)
        // 另一个会话的不能被顺手收掉
        assertEquals("m3", tracker.end("c2", "t3"))
        assertTrue(tracker.endAll("c1").isEmpty())
    }
}
