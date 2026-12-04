package cn.cloudbuddy.app.data

import cn.cloudbuddy.app.data.agent.FileTools
import cn.cloudbuddy.app.data.agent.ShellTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import cn.cloudbuddy.app.data.sandbox.SandboxExec

/**
 * 工具命令的形态测试。
 *
 * 这些命令是拼出来的字符串，拼错一个引号、把退出码丢掉，都不会编译报错，
 * 而是在云端沙箱里表现成「成功但没输出」——最难查的一类问题。
 * 所以这里两条路都验：
 *  1. `sh -n` 做语法检查（引号、括号、转义）；
 *  2. 把 `cd /workspace` 换成本机临时目录**真的执行一次**，断言退出码原样传出来。
 */
class AgentCommandTest {

    /** Linux 单个 argv 参数上限，SandboxExec 把它当作一个参数交给 /bin/sh -c */
    private val argLimit = 128 * 1024

    private fun sh(cmd: String): Pair<Int, String> {
        val p = ProcessBuilder("/bin/sh", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    /** 语法检查：只解析不执行 */
    private fun assertSyntax(cmd: String) {
        assertTrue(
            "命令 ${cmd.toByteArray().size} 字节，超过单参数上限 $argLimit",
            cmd.toByteArray().size < argLimit
        )
        val (rc, out) = sh("sh -n -c " + quoteForSh(cmd))
        assertEquals("命令语法不合法：$out\n---\n$cmd", 0, rc)
    }

    /** 把命令包进单引号，供 sh -n 检查 */
    private fun quoteForSh(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** 本机没有 /workspace，把它整体换成临时目录后真跑 */
    private fun runHere(cmd: String): Pair<Int, String> {
        val sandbox = File(System.getProperty("java.io.tmpdir"), "cb_cmd_test").apply { mkdirs() }
        // 前缀替换：`'/workspace'` 与 `'/workspace/子目录'` 都要落到临时目录下，
        // 否则 grep 会去搜本机真正的 /workspace，测出来的退出码不是我们想验的那条路径。
        val local = cmd.replace("'/workspace", "'" + sandbox.absolutePath)
        assertTrue("命令里没有预期的 /workspace，测试会失真：$cmd", local != cmd)
        return sh(local)
    }

    // ---------------- 语法 ----------------

    @Test
    fun `grep 命令语法合法`() {
        assertSyntax(ShellTools.grepCommand("foo|bar", "/workspace", "*.kt", 2, false))
        assertSyntax(ShellTools.grepCommand("a(b)+", "/workspace", null, 0, true))
        // 路径与正则里带单引号、空格、中文：转义必须撑得住
        assertSyntax(ShellTools.grepCommand("it's", "/workspace/我的 目录", null, 0, false))
    }

    @Test
    fun `find 命令语法合法`() {
        assertSyntax(ShellTools.findCommand("*.kt", "/workspace"))
        assertSyntax(ShellTools.findCommand("*'x", "/workspace/a b"))
    }

    @Test
    fun `list 命令语法合法`() {
        assertSyntax(ShellTools.listCommand("/workspace"))
        assertSyntax(ShellTools.listCommand("/workspace/带 空格/和'引号"))
    }

    @Test
    fun `python 命令语法合法且远低于参数上限`() {
        val script = "import sys\nprint(\"中文\")\nprint(sys.argv[1:])\n"
        val cmd = ShellTools.pyCommand(script, "/workspace/a b", "2")
        assertSyntax(cmd)
        // 脚本走 base64 后约 100 字节，离 128KB 很远；这里守住「不会因为脚本变长而撞墙」
        assertTrue("命令 ${cmd.toByteArray().size} 字节，离上限太近", cmd.toByteArray().size < 8 * 1024)
    }

    // ---------------- 退出码真的传出来了 ----------------

    @Test
    fun `grep 正则写错时退出码是 2 而不是 0`() {
        val (rc, _) = runHere(ShellTools.grepCommand("[", "/workspace", null, 0, false))
        // 修复前这里会拿到 0（被 `| head` 换成了 head 的退出码）
        assertEquals("语法错必须报 2，否则模型会以为「只是没匹配」", 2, rc)
    }

    @Test
    fun `grep 没有匹配时退出码是 1`() {
        val (rc, _) = runHere(
            ShellTools.grepCommand("zzz_绝不会出现的串_zzz", "/workspace", null, 0, false)
        )
        assertEquals("无匹配必须是 1，工具据此区分「没结果」与「出错」", 1, rc)
    }

    @Test
    fun `list_dir 目录不存在时退出码不是 0`() {
        val (rc, out) = runHere(ShellTools.listCommand("/workspace/不存在的目录_xyz"))
        assertEquals("目录不存在必须报错，不能被 head 吞成 0\n$out", 2, rc)
        assertTrue("错误信息要能回给模型：$out", out.contains("No such file") || out.contains("不能访问"))
    }

    @Test
    fun `find 语法错误时退出码不是 0`() {
        // find 对不存在的起点目录返回 1
        val (rc, _) = runHere(ShellTools.findCommand("*.kt", "/workspace/不存在的目录_xyz"))
        assertTrue("起点不存在时不该报成功，实际 $rc", rc != 0)
    }

    // ---------------- payload 分块 ----------------

    @Test
    fun `小文件只走一次请求`() {
        val cmds = FileTools.payloadCommands("aGVsbG8=", "/tmp/p")
        assertEquals(1, cmds.size)
    }

    @Test
    fun `大文件每段都低于参数上限`() {
        // 1MB 内容的 base64
        val b64 = java.util.Base64.getEncoder()
            .encodeToString("内容".repeat(360_000).toByteArray(Charsets.UTF_8))
        val cmds = FileTools.payloadCommands(b64, "/tmp/.cb_payload_0123456789")
        assertTrue("应分成多段，实际 ${cmds.size}", cmds.size > 1)
        cmds.forEachIndexed { i, c ->
            assertTrue("第 ${i + 1} 段 ${c.toByteArray().size} 字节", c.toByteArray().size < argLimit)
        }
    }
}
