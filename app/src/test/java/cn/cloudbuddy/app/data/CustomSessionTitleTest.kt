package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.agent.CustomSessionTitle

class CustomSessionTitleTest {

    @Test
    fun `adds prefix once`() {
        assertEquals("(自定义) 改一下登录页", CustomSessionTitle.marked("改一下登录页"))
    }

    @Test
    fun `does not double prefix`() {
        val once = CustomSessionTitle.marked("改一下登录页")
        assertEquals(once, CustomSessionTitle.marked(once))
    }

    @Test
    fun `strip removes prefix for editing`() {
        assertEquals("改一下登录页", CustomSessionTitle.strip("(自定义) 改一下登录页"))
        assertEquals("改一下登录页", CustomSessionTitle.strip("改一下登录页"))
    }

    @Test
    fun `blank title falls back instead of bare prefix`() {
        assertEquals("(自定义) 自定义会话", CustomSessionTitle.markedWithin("   "))
    }

    @Test
    fun `prefix survives truncation`() {
        val long = "一".repeat(60)
        val out = CustomSessionTitle.markedWithin(long)
        assertTrue(out.startsWith(CustomSessionTitle.PREFIX))
        assertEquals(CustomSessionTitle.LIMIT, out.length)
    }

    @Test
    fun `isMarked only matches leading prefix`() {
        assertTrue(CustomSessionTitle.isMarked("(自定义) 会话"))
        assertTrue(CustomSessionTitle.isMarked("(自定义)会话"))
        assertFalse(CustomSessionTitle.isMarked("讨论 (自定义) 前缀"))
        assertFalse(CustomSessionTitle.isMarked("普通会话"))
    }

    @Test
    fun `custom title keeps user body intact when it fits`() {
        assertEquals("(自定义) 部署脚本", CustomSessionTitle.markedWithin("部署脚本"))
    }
}
