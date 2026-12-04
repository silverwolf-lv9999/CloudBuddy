package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.ProgressTracker
import cn.cloudbuddy.app.data.agent.ToolCallRecord
import cn.cloudbuddy.app.data.agent.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 无进展检测。
 *
 * 这段逻辑错了不会抛异常，只会表现为「长任务被莫名掐断」或「模型原地打转烧光额度」，
 * 两种都要靠单测钉住。
 */
class ProgressTrackerTest {

    private fun ok(name: String, args: String, artifact: String = "") =
        ToolCallRecord(
            id = "c", name = name, arguments = args,
            status = ToolStatus.SUCCESS, artifact = artifact,
        )

    private fun fail(name: String) =
        ToolCallRecord(id = "c", name = name, arguments = "{}", status = ToolStatus.FAILED)

    @Test
    fun `每步都改不同文件不会被判停滞`() {
        val tracker = ProgressTracker()
        repeat(10) { i ->
            val v = tracker.record(listOf(ok("edit_file", "{\"path\":\"f$i.kt\"}")))
            assertTrue("第 $i 步应算有进展，实际 $v", v is ProgressTracker.Verdict.Progress)
        }
        assertEquals(10, tracker.steps)
    }

    @Test
    fun `同样的调用连续三次判定停滞`() {
        val tracker = ProgressTracker()
        assertTrue(tracker.record(listOf(ok("grep", "{\"pattern\":\"x\"}"))) is ProgressTracker.Verdict.Progress)
        assertTrue(tracker.record(listOf(ok("grep", "{\"pattern\":\"x\"}"))) is ProgressTracker.Verdict.NoProgress)
        assertTrue(tracker.record(listOf(ok("grep", "{\"pattern\":\"x\"}"))) is ProgressTracker.Verdict.NoProgress)
        val v = tracker.record(listOf(ok("grep", "{\"pattern\":\"x\"}")))
        assertTrue("连续四次无新指纹应停下，实际 $v", v is ProgressTracker.Verdict.Stalled)
    }

    @Test
    fun `参数空白差异视为同一个调用`() {
        val tracker = ProgressTracker()
        tracker.record(listOf(ok("read_file", "{\"path\":\"a.txt\"}")))
        val v = tracker.record(listOf(ok("read_file", "{ \"path\" : \"a.txt\" }")))
        assertTrue(v is ProgressTracker.Verdict.NoProgress)
    }

    @Test
    fun `产物路径也算进展`() {
        val tracker = ProgressTracker()
        tracker.record(listOf(ok("write_file", "{\"path\":\"a\"}", artifact = "a")))
        val v = tracker.record(listOf(ok("write_file", "{\"path\":\"a\"}", artifact = "a")))
        assertTrue(v is ProgressTracker.Verdict.NoProgress)
        val v2 = tracker.record(listOf(ok("write_file", "{\"path\":\"a\"}", artifact = "b")))
        assertTrue("换了产物路径应算新进展，实际 $v2", v2 is ProgressTracker.Verdict.Progress)
    }

    /**
     * 误杀现场：`ls` 一个还没建的目录失败，换条命令再失败——这是找路，不是卡住。
     * 早先阈值是 2，探索期两步就被掐断。
     */
    @Test
    fun `连续三步全失败才停下`() {
        val tracker = ProgressTracker()
        tracker.record(listOf(fail("run_command")))
        val second = tracker.record(listOf(fail("run_command")))
        assertTrue("第二步还不该停，实际 $second", second !is ProgressTracker.Verdict.Stalled)
        val v = tracker.record(listOf(fail("run_command")))
        assertTrue("连续三步失败应停下，实际 $v", v is ProgressTracker.Verdict.Stalled)
        assertTrue((v as ProgressTracker.Verdict.Stalled).reason.contains("失败"))
    }

    @Test
    fun `关掉停滞检测时连续失败也不停`() {
        val tracker = ProgressTracker()
        repeat(6) {
            val v = tracker.record(listOf(fail("run_command")), stallDetection = false)
            assertTrue("第 $it 步不该停，实际 $v", v !is ProgressTracker.Verdict.Stalled)
        }
        assertEquals(6, tracker.steps)
    }

    @Test
    fun `关掉停滞检测时只累计步数`() {
        val tracker = ProgressTracker()
        repeat(5) {
            val v = tracker.record(listOf(ok("grep", "{}")), stallDetection = false)
            assertTrue(v !is ProgressTracker.Verdict.Stalled)
        }
        assertEquals(5, tracker.steps)
    }

    @Test
    fun `空批次不算一步`() {
        val tracker = ProgressTracker()
        tracker.record(emptyList())
        assertEquals(0, tracker.steps)
    }
}
