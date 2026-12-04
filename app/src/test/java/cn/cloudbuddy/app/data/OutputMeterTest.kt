package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.agent.OutputMeter
import cn.cloudbuddy.app.data.agent.CompressPolicy
import cn.cloudbuddy.app.data.agent.ContextBudget
import cn.cloudbuddy.app.data.agent.SlashCommand

/**
 * 「模型输出次数」计数与 `/compact` 命令的识别。
 *
 * 计数错了不会报错，只会表现为「永远数不到阈值、压缩从不触发」——
 * 上限撞上来时用户才发现，所以这里把语义钉住：**按会话隔离、跨轮累加、压缩后归零**。
 */
class OutputMeterTest {

    @Test
    fun `按会话累加，互不影响`() {
        val meter = OutputMeter.Memory()
        assertEquals(0, meter.count("a"))
        assertEquals(1, meter.bump("a"))
        assertEquals(2, meter.bump("a"))
        assertEquals(1, meter.bump("b"))
        assertEquals(2, meter.count("a"))
        assertEquals(1, meter.count("b"))
    }

    @Test
    fun `归零后从零重新数`() {
        val meter = OutputMeter.Memory()
        repeat(3) { meter.bump("a") }
        meter.reset("a")
        assertEquals(0, meter.count("a"))
        assertEquals(1, meter.bump("a"))
    }

    @Test
    fun `不记录的实现永远数不到阈值`() {
        // 单测与「不记忆」场景用它：阈值判断必须因此永远为假，不能意外触发压缩。
        val meter = OutputMeter.None
        assertEquals(0, meter.bump("a"))
        assertEquals(0, meter.count("a"))
        assertFalse(ContextBudget.overOutputs(CompressPolicy(outputs = 1), meter.count("a")))
    }

    @Test
    fun `斜杠命令只认完整的 compact`() {
        assertTrue(SlashCommand.isCompact("/compact"))
        assertTrue(SlashCommand.isCompact("  /COMPACT  "))
        // 带别的内容就不是命令，是正常提问——不能被当成命令吞掉。
        assertFalse(SlashCommand.isCompact("/compact 顺便看下日志"))
        assertFalse(SlashCommand.isCompact("请执行 /compact"))
        assertFalse(SlashCommand.isCompact(""))
        // 带附件的明显是想发东西，只是正文打成了斜杠。
        assertFalse(SlashCommand.isCompact("/compact", hasAttachments = true))
    }
}
