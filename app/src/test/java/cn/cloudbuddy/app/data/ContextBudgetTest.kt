package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.agent.AgentTurn
import cn.cloudbuddy.app.data.agent.CompressPolicy
import cn.cloudbuddy.app.data.agent.ContextBudget

/**
 * 压缩阈值的判断与切点。
 *
 * 这些算错不会抛异常：表现是「模型忽然失忆」或者「每轮都在压、每轮都白花一次请求」，
 * 靠真机试很难试出来，所以逐条钉住。
 */
class ContextBudgetTest {

    private fun turns(vararg pairs: Pair<Boolean, String>): List<AgentTurn> =
        pairs.map { (user, text) -> AgentTurn(fromUser = user, text = text) }

    @Test
    fun `关闭时任何阈值都不触发`() {
        val policy = CompressPolicy(enabled = false, turns = 1, chars = 1, outputs = 1)
        val long = turns(true to "问", false to "x".repeat(10_000))
        assertFalse(ContextBudget.overHistory(policy, long))
        assertFalse(ContextBudget.overOutputs(policy, 99))
    }

    @Test
    fun `三个维度全填 0 等于不压缩`() {
        val policy = CompressPolicy(turns = 0, chars = 0, outputs = 0)
        assertTrue(policy.inert)
        assertFalse(ContextBudget.overHistory(policy, turns(false to "x".repeat(99_999))))
        assertFalse(ContextBudget.overOutputs(policy, 999))
    }

    @Test
    fun `按轮数触发`() {
        val policy = CompressPolicy(turns = 3, chars = 0, outputs = 0)
        val three = turns(
            true to "a", false to "A",
            true to "b", false to "B",
            true to "c", false to "C",
        )
        assertFalse(ContextBudget.overHistory(policy, three))
        assertTrue(ContextBudget.overHistory(policy, three + turns(true to "d", false to "D")))
    }

    @Test
    fun `按字符数触发`() {
        val policy = CompressPolicy(turns = 0, chars = 1_000, outputs = 0)
        assertFalse(ContextBudget.overHistory(policy, turns(true to "短", false to "也短")))
        assertTrue(
            ContextBudget.overHistory(
                policy,
                turns(true to "问", false to "长".repeat(1_200)),
            )
        )
    }

    @Test
    fun `按模型输出次数触发`() {
        // 数的是「调了几次模型」，不是「执行了几个步骤」：中转站按前者限流。
        val policy = CompressPolicy(turns = 0, chars = 0, outputs = 100)
        assertFalse(ContextBudget.overOutputs(policy, 99))
        assertTrue(ContextBudget.overOutputs(policy, 100))
        assertTrue(ContextBudget.overOutputs(policy, 101))
    }

    @Test
    fun `输出次数到点后整体压缩，一段原文都不留`() {
        val history = turns(
            true to "问题一", false to "答一",
            true to "问题二", false to "答二",
        )
        val whole = ContextBudget.slice(history, keepTurns = 0)!!
        assertEquals(history, whole.first)
        assertTrue(whole.second.isEmpty())
    }

    @Test
    fun `切点落在提问上，保留区从用户说话开始`() {
        val history = turns(
            true to "第一问", false to "第一答",
            true to "第二问", false to "第二答",
            true to "第三问", false to "第三答",
        )
        val slice = ContextBudget.slice(history, keepTurns = 1)!!
        // 保留最近 1 轮 = 最后两条（提问 + 回答）
        assertEquals(listOf("第三问", "第三答"), slice.second.map { it.text })
        assertEquals(listOf("第一问", "第一答", "第二问", "第二答"), slice.first.map { it.text })
        // 留下的第一条必须是提问：从一条孤零零的回答开始，模型会以为自己刚说完话没人接
        assertTrue(slice.second.first().fromUser)
    }

    @Test
    fun `保留区会向前对齐到提问，不把回答单独留下`() {
        // 最后一条是工具执行后的进度记录（不是提问），切点必须往前挪
        val history = turns(
            true to "问题一", false to "答一",
            true to "问题二", false to "答二",
            false to "（中断进度）",
        )
        val slice = ContextBudget.slice(history, keepTurns = 1)!!
        assertTrue(slice.second.first().fromUser)
        assertEquals("问题二", slice.second.first().text)
    }

    @Test
    fun `历史太短没有可压的部分`() {
        assertNull(ContextBudget.slice(turns(true to "只有一问"), keepTurns = 2))
        assertNull(ContextBudget.slice(emptyList(), keepTurns = 1))
    }
}
