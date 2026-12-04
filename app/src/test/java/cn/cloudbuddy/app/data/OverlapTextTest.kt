package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.agent.OverlapText

/**
 * 「同一段话说了两遍」的判定。
 *
 * 这几条判据是所有防重复逻辑的地基：流式层用它决定哪一段是「这一段的重说」，
 * 消息层用它决定前一气泡要不要让位。判错的后果两个方向都很糟——
 * 多留一份是用户看到「正文重复」，少留一份是正文凭空少半段。
 */
class OverlapTextTest {

    @Test
    fun `两段不相干的正文原样拼接`() {
        assertEquals(
            "我会执行 `ls /tmp`，然后列出结果。`/tmp` 中有以下条目：",
            OverlapText.fold(listOf("我会执行 `ls /tmp`，然后列出结果。", "`/tmp` 中有以下条目：")),
        )
    }

    @Test
    fun `后一段是前一段的重说时只留后一段`() {
        // 用户实测的那一屏：先「当前」，再「当前沙箱概况：…」。
        assertEquals(
            "当前沙箱概况：\n\n- Linux",
            OverlapText.fold(listOf("当前", "当前沙箱概况：\n\n- Linux")),
        )
    }

    @Test
    fun `一字不差的重复只留一份`() {
        assertEquals("你好", OverlapText.fold(listOf("你好", "你好")))
    }

    @Test
    fun `前一段更长时不被后一段截断`() {
        // done 是旧值（网关先落盘再补发）时拿到的是开头那一小段。
        assertEquals("**完整回答**", OverlapText.fold(listOf("**完整回答**", "**")))
    }

    @Test
    fun `尾巴上的重复不算新内容`() {
        assertEquals("第一段第二段", OverlapText.fold(listOf("第一段第二段", "第二段")))
    }

    @Test
    fun `三段的折叠与逐次合并一致`() {
        val parts = listOf("当前", "当前沙箱概况", "当前沙箱概况：\n\n- Linux")
        assertEquals("当前沙箱概况：\n\n- Linux", OverlapText.fold(parts))
    }

    @Test
    fun `重说判定与未决判定互斥`() {
        val prev = "当前沙箱概况"
        // 只长出开头两个字：既可能是重说，也可能是新的一段话，先不判断。
        assertTrue(OverlapText.undecided(prev, "当前"))
        assertFalse(OverlapText.restates(prev, "当前"))
        // 长过前一段并且以前一段开头：确定是重说。
        assertTrue(OverlapText.restates(prev, "当前沙箱概况：\n\n- Linux"))
        assertFalse(OverlapText.undecided(prev, "当前沙箱概况：\n\n- Linux"))
        // 中途分道扬镳：是新的一段话。
        assertFalse(OverlapText.restates(prev, "当前目录如下"))
        assertFalse(OverlapText.undecided(prev, "当前目录如下"))
    }

    @Test
    fun `同一轮里重复的两条只删前面那条`() {
        // 用户那一屏落盘后的样子：一条「当前」，一条完整正文。
        assertEquals(
            setOf("a"),
            OverlapText.duplicateIds(listOf("a" to "当前", "b" to "当前沙箱概况：\n\n- Linux")),
        )
    }

    @Test
    fun `完整的两条正文都留着`() {
        assertEquals(
            emptySet<String>(),
            OverlapText.duplicateIds(
                listOf(
                    "a" to "我会执行 `ls /tmp`，然后列出结果。",
                    "b" to "`/tmp` 中有以下条目：\n\n- bin",
                )
            ),
        )
    }

    @Test
    fun `一字不差的两条只留后一条`() {
        assertEquals(setOf("a"), OverlapText.duplicateIds(listOf("a" to "你好", "b" to "你好")))
    }

    @Test
    fun `后一条是残片时删后一条`() {
        assertEquals(
            setOf("b"),
            OverlapText.duplicateIds(listOf("a" to "**完整回答**", "b" to "**")),
        )
    }
}
