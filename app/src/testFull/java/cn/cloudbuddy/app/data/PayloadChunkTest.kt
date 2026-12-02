package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.FileTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * payload 分段的回归测试。
 *
 * 这个 bug 值得单独守着：早先的写法把内容 base64 后切成几段，**又拼回同一条命令**，
 * 而 `/bin/sh -c <命令>` 里的命令是单个 argv 字符串，Linux 对它有 128KB 硬上限。
 * 切了等于没切，内容超过约 90KB 就会 `Argument list too long`。
 * 这种错只在大文件上出现，平时点不出问题来。
 */
class PayloadChunkTest {

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

    @Test
    fun `小内容只有一段`() {
        val cmds = FileTools.payloadCommands(b64("hello"), "/tmp/x")
        assertEquals(1, cmds.size)
        assertTrue(cmds[0].startsWith("printf %s "))
        assertTrue(cmds[0].contains(" > "))          // 第一段用 > 覆盖
    }

    @Test
    fun `空内容也会建出文件`() {
        val cmds = FileTools.payloadCommands("", "/tmp/x")
        assertEquals(1, cmds.size)
        assertTrue(cmds[0].contains("printf %s ''"))
    }

    @Test
    fun `大内容分多段且每段都低于单参数上限`() {
        // 500KB 中文：base64 后约 2MB，必然要多段
        val content = "内容".repeat(160_000)
        val cmds = FileTools.payloadCommands(b64(content), "/tmp/.cb_payload_abc123")
        assertTrue("应分成多段，实际 ${cmds.size} 段", cmds.size > 1)
        cmds.forEachIndexed { i, cmd ->
            // 留出余量：argv 上限算的是字节数，命令里还有路径与引号
            assertTrue(
                "第 ${i + 1} 段长 ${cmd.toByteArray().size} 字节，超过上限",
                cmd.toByteArray().size < FileTools.MAX_ARG_STRLEN
            )
        }
        // 除第一段外都是追加，否则后段会覆盖前段
        cmds.drop(1).forEach { assertTrue(it.contains(" >> ")) }
    }

    @Test
    fun `分段拼回的内容与原内容逐字节一致`() {
        val content = "line\n带引号'与\"双引号\" ".repeat(9_000)
        val tmp = "/tmp/.cb_payload_t"
        val cmds = FileTools.payloadCommands(b64(content), tmp)
        val rebuilt = cmds.joinToString("") { cmd ->
            // 命令形状固定为：printf %s '<base64>' >|>> '<tmp>'
            // 取第一对引号里的内容即可（base64 本身不含空格与引号）
            val marker = if (cmd.contains(" >> ")) " >> " else " > "
            val head = cmd.removePrefix("printf %s ").substringBeforeLast(marker)
            head.trim().removeSurrounding("'")
        }
        val decoded = String(Base64.getDecoder().decode(rebuilt), Charsets.UTF_8)
        assertEquals(content, decoded)
    }

    @Test
    fun `临时文件名出现在每条命令里`() {
        val cmds = FileTools.payloadCommands(b64("x".repeat(100_000)), "/tmp/.cb_payload_deadbeef")
        assertTrue(cmds.size > 1)
        cmds.forEach { assertTrue(it.contains("/tmp/.cb_payload_deadbeef")) }
    }
}
