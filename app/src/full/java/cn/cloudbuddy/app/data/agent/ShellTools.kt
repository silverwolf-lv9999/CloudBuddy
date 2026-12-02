package cn.cloudbuddy.app.data.agent

import kotlinx.serialization.json.JsonObject
import java.util.Base64

/**
 * 走 shell 的工具：执行命令、搜内容、找文件、看目录。
 *
 * 实现选择：一律走 `sh -c`，而不是再调一套文件 RPC。文件网关的 write 用 multipart、
 * read 用 query 参数，而工具调用是高频路径；走 shell 只要保证路径转义正确，
 * 就只有一种失败模式（转义见 [ShellQuote]）。
 *
 * 复杂到 shell 拼不干净的操作（精确替换、按行读取、画目录树）交给沙箱里的
 * python3，脚本体用 base64 传进去——引号、换行、中文都不会被二次解释。
 */
internal object ShellTools {

    /** 目录里不看的名字：构建产物与依赖缓存，进去只会把结果淹掉。 */
    private val SKIP_DIRS = listOf(".git", "node_modules", "build", "dist", ".gradle", "__pycache__", ".venv", "target")

    /**
     * 沙箱里 python3 的可用性自检。
     *
     * 这套工具里的「读文件 / 改文件 / 目录树」都跑在 python 上（`sh` 拼不干净引号与换行）。
     * 云端镜像带 python3（1.3.x 实测过 `python3 -m http.server`），但镜像换成精简版就没了。
     * 没有这句的话，模型只会拿到 `sh: 1: python3: not found`，看不出该换个工具；
     * 有这句，它会被告知改用 run_shell——绕过 python 仍然能干活。
     */
    private const val PY_CHECK =
        """command -v python3 >/dev/null 2>&1 || { echo "[环境] 沙箱里没有 python3，" """ +
            """"这个工具依赖它，请改用 run_shell 完成同样的操作"; exit 127; }; """

    /**
     * 强制 python 的 stdin/stdout 走 UTF-8。
     *
     * 脚本本身按 UTF-8 传进去没问题（PEP 3120 默认就是），但**输出**的编码看 locale：
     * 云镜像若把 LANG 设成 C/POSIX，中文报错信息会撞 UnicodeEncodeError，
     * 模型看到的是编码异常，而不是「文件不存在」。
     */
    const val PY_ENV = "PYTHONIOENCODING=utf-8 PYTHONUTF8=1 "

    /**
     * 把 python 脚本 + 参数拼成一条命令（脚本走 base64，参数走单引号转义）。
     *
     * 用 `printf %s` 而不是 `echo`：dash 的 echo 会解释反斜杠（实测 `echo "a\tb"` 出真制表符），
     * base64 里虽然没有反斜杠，但没理由留一个「取决于内容」的隐患。
     */
    fun pyCommand(script: String, vararg args: String): String {
        val b64 = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        val quoted = args.joinToString(" ") { ShellQuote.quote(it) }
        return "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && $PY_CHECK" +
            "printf %s ${ShellQuote.quote(b64)} | base64 -d | $PY_ENV python3 - $quoted"
    }

    /** 同 [PY_CHECK]，供 FileTools 的 payload 路径复用（同一句自检文字） */
    fun pyCheck(): String = PY_CHECK

    fun all(): List<AgentTool> = listOf(RunShell, Grep, Find, ListDir, Tree)

    // ---------------- run_shell ----------------

    object RunShell : AgentTool {
        override val name = "run_shell"
        override val description = """
            在沙箱里执行 shell 命令。工作目录是 ${ToolContext.WORKDIR}，拥有 root 权限、可以联网。
            适合运行构建、装依赖、跑测试、执行脚本、看进程、请求网络。
            返回 stdout、stderr 与退出码。默认超时 ${ToolContext.DEFAULT_TIMEOUT} 秒，
            编译 / 装依赖这类长任务请显式传 timeoutSec（最大 ${ToolContext.MAX_TIMEOUT}）。
            查看文件内容优先用 read_file，改文件优先用 edit_file——它们比 cat / sed 更省 token。
        """.trimIndent()
        override val safety = ToolSafety.WRITE
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "command" to Schema.str("要执行的命令，按 /bin/sh -c 的方式解释"),
                "timeoutSec" to Schema.int(
                    "超时秒数，默认 ${ToolContext.DEFAULT_TIMEOUT}，上限 ${ToolContext.MAX_TIMEOUT}",
                    min = 1, max = ToolContext.MAX_TIMEOUT,
                ),
            ),
            required = listOf("command"),
        )

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val command = strOf(args, "command")
                ?: return ToolResult.fail("缺少 command 参数：需要一条要执行的命令")
            val timeout = args.intOf("timeoutSec") ?: ToolContext.DEFAULT_TIMEOUT
            return ctx.runToolResult(
                tool = name,
                detail = command.take(60),
                command = "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && $command",
                timeoutSec = timeout,
            )
        }

        override fun summarize(args: JsonObject) = strOf(args, "command")?.take(70).orEmpty()
    }

    // ---------------- grep ----------------

    object Grep : AgentTool {
        override val name = "grep"
        override val description = """
            在沙箱里按正则搜索文件内容，返回「文件:行号: 匹配行」。
            定位符号、函数、字符串在项目里的位置时用它，比逐个 read_file 快得多也省得多。
            结果按文件分组，命中过多时会截断——用 path 缩小目录、用 glob 只搜某类文件。
        """.trimIndent()
        override val safety = ToolSafety.READ_ONLY
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "pattern" to Schema.str("正则表达式（POSIX 扩展语法）"),
                "path" to Schema.str("搜索目录，默认 ${ToolContext.WORKDIR}"),
                "glob" to Schema.str("只搜匹配的文件名，如 *.kt、*.html"),
                "context" to Schema.int("每个命中前后各显示几行，默认 0", min = 0, max = 10),
                "filesOnly" to Schema.bool("只列文件名，不打印匹配行。只想知道「哪个文件里有」时用它"),
            ),
            required = listOf("pattern"),
        )

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val pattern = strOf(args, "pattern")
                ?: return ToolResult.fail("缺少 pattern 参数")
            val dir = strOf(args, "path") ?: ToolContext.WORKDIR
            val cmd = grepCommand(
                pattern = pattern,
                dir = dir,
                glob = strOf(args, "glob"),
                context = (args.intOf("context") ?: 0).coerceIn(0, 10),
                filesOnly = args.boolOf("filesOnly"),
            )
            // 退出码 1 = 没有匹配，那是正常结果；2 才是正则写错或路径不存在。
            val r = ctx.runToolResult(name, pattern.take(40), cmd, okCodes = setOf(0, 1))
            return if (r.exitCode == 1) {
                r.copy(content = "（没有匹配「$pattern」的内容：换个 pattern，或确认 path / glob 对不对）")
            } else {
                r
            }
        }

        override fun summarize(args: JsonObject) =
            listOfNotNull(strOf(args, "pattern"), strOf(args, "glob")).joinToString(" · ").take(70)
    }

    // ---------------- find ----------------

    object Find : AgentTool {
        override val name = "find"
        override val description = """
            按文件名通配查找文件，如 *.kt、build.gradle.kts。路径默认 ${ToolContext.WORKDIR}，
            自动跳过 .git、build、node_modules 这些目录。
            想了解目录结构用 tree，想按内容找用 grep。
        """.trimIndent()
        override val safety = ToolSafety.READ_ONLY
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "glob" to Schema.str("文件名通配，如 *.kt"),
                "path" to Schema.str("查找起点目录，默认 ${ToolContext.WORKDIR}"),
            ),
            required = listOf("glob"),
        )

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val glob = strOf(args, "glob") ?: return ToolResult.fail("缺少 glob 参数，例如 *.kt")
            val dir = strOf(args, "path") ?: ToolContext.WORKDIR
            return ctx.runToolResult(name, glob, findCommand(glob, dir))
        }

        override fun summarize(args: JsonObject) = strOf(args, "glob").orEmpty()
    }

    // ---------------- list_dir ----------------

    object ListDir : AgentTool {
        override val name = "list_dir"
        override val description = """
            列出一个目录下的文件与子目录（含大小与修改时间，不递归）。
            看整体结构用 tree，看某个目录里有什么用这个。
        """.trimIndent()
        override val safety = ToolSafety.READ_ONLY
        override val parameters: JsonObject = Schema.obj(
            mapOf("path" to Schema.str("目录路径，默认 ${ToolContext.WORKDIR}")),
        )

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val dir = strOf(args, "path") ?: ToolContext.WORKDIR
            return ctx.runToolResult(name, dir, listCommand(dir))
        }

        override fun summarize(args: JsonObject) = strOf(args, "path").orEmpty()
    }

    // ---------------- tree ----------------

    object Tree : AgentTool {
        override val name = "tree"
        override val description = """
            打印目录树（默认 2 层），一眼看清项目结构。
            刚接手一个仓库时先看这个，比连开几个 list_dir 省事。
            自动跳过 .git、node_modules、build 等目录。
        """.trimIndent()
        override val safety = ToolSafety.READ_ONLY
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "path" to Schema.str("根目录，默认 ${ToolContext.WORKDIR}"),
                "depth" to Schema.int("展开层数，默认 2，最大 5", min = 1, max = 5),
            ),
        )

        private val SCRIPT = """
            import os, sys
            root = sys.argv[1] if len(sys.argv) > 1 else "."
            depth = int(sys.argv[2]) if len(sys.argv) > 2 else 2
            # set([...]) 而不是 set(a, b, ...)：后者只接受一个可迭代参数，
            # 展开成 set(".git", "node_modules", …) 会直接 TypeError，整个工具报错。
            skip = set([${SKIP_DIRS.joinToString(", ") { "\"$it\"" }}])
            budget = 400
            printed = 0
            def walk(d, prefix, level):
                global printed
                if level > depth or printed >= budget:
                    return
                try:
                    entries = sorted(os.listdir(d), key=lambda x: (not os.path.isdir(os.path.join(d, x)), x.lower()))
                except Exception:
                    return
                entries = [e for e in entries if e not in skip and not e.startswith(".DS_Store")]
                for i, e in enumerate(entries):
                    if printed >= budget:
                        print(prefix + "…（还有更多，已省略）")
                        return
                    p = os.path.join(d, e)
                    isdir = os.path.isdir(p)
                    last = i == len(entries) - 1
                    print(prefix + ("└── " if last else "├── ") + e + ("/" if isdir else ""))
                    printed += 1
                    if isdir and not os.path.islink(p):
                        walk(p, prefix + ("    " if last else "│   "), level + 1)
            print(root)
            walk(root, "", 1)
        """.trimIndent()

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val dir = strOf(args, "path") ?: ToolContext.WORKDIR
            val depth = (args.intOf("depth") ?: 2).coerceIn(1, 5)
            val cmd = pyCommand(SCRIPT, dir, depth.toString())
            return ctx.runToolResult(name, dir, cmd)
        }

        override fun summarize(args: JsonObject) = strOf(args, "path").orEmpty()
    }

    /**
     * 把「输出可能很多、且退出码有意义」的命令包一层。
     *
     * 为什么不能直接 `cmd | head`：管道的退出码取最后一个命令的，而 `head` 恒为 0。
     * 实测 `grep -E "[" /dev/null | head -5` 的退出码是 0，不加管道才是 2。
     * 于是 grep / find / ls 的失败被整个吞掉，工具永远显示成功，
     * 模型也就永远不知道自己的正则写错了。
     *
     * 所以改成：先落临时文件 → 记下 rc → head 出前几行 → 删文件 → `exit rc`。
     */
    private fun withTemp(tag: String, lines: Int, redirect: String, build: () -> String): String {
        val o = "/tmp/.cb_${tag}_\$\$"
        return "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && o=$o; " +
            "${build()} > \"\$o\" $redirect; rc=\$?; " +
            "head -$lines \"\$o\"; rm -f \"\$o\"; exit \$rc"
    }

    /**
     * 拼 grep 命令。
     *
     * 抽成纯函数是为了能单测：这条命令里同时有转义、跳过目录、退出码传递，
     * 任何一处拼错，在沙箱里都表现为「静默的空结果」，本地看不出来。
     *
     * `-E` 是必须的：模型给正则时几乎总按 ERE 写（`a|b`、`(x)+`）。grep 默认 BRE，
     * 那样写不报错、只是搜不到——最坏的一种失败，模型会据此断定「这个符号不存在」。
     */
    internal fun grepCommand(
        pattern: String,
        dir: String,
        glob: String?,
        context: Int,
        filesOnly: Boolean,
    ): String {
        val exclude = SKIP_DIRS.joinToString(" ") { "--exclude-dir=" + ShellQuote.quote(it) }
        val include = glob?.let { "--include=" + ShellQuote.quote(it) } ?: ""
        val mode = when {
            filesOnly -> "-rlE"
            context > 0 -> "-rnIE -C $context"
            else -> "-rnIE"
        }
        // stderr 并进结果：正则写错时 grep 的报错必须让模型看到，否则它只会看到空结果
        return withTemp("grep", 300, "2>&1") {
            "grep $mode $exclude $include -- ${ShellQuote.quote(pattern)} ${ShellQuote.quote(dir)}"
        }
    }

    /**
     * 拼 find 命令。
     *
     * stderr 丢弃是有意的：越权读目录在沙箱里很常见，一堆 `Permission denied`
     * 会把真正的结果埋掉。但退出码照旧带出来（路径不存在时是 1）。
     */
    internal fun findCommand(glob: String, dir: String): String {
        val prune = SKIP_DIRS.joinToString(" ") { "-name " + ShellQuote.quote(it) + " -o" }
        return withTemp("find", 200, "2>/dev/null") {
            "find ${ShellQuote.quote(dir)} \\( $prune -name .DS_Store \\) -prune -o " +
                "-type f -name ${ShellQuote.quote(glob)} -print"
        }
    }

    /** 拼 list_dir 命令。目录不存在时 ls 退出 2，注释见 [withTemp]。 */
    internal fun listCommand(dir: String): String =
        withTemp("ls", 200, "2>&1") { "ls -la -- ${ShellQuote.quote(dir)}" }

    /** 参数取字符串：`strOf` 是 JsonObject 扩展，这里包一层让工具内部写法短一点。 */
    private fun strOf(args: JsonObject, key: String): String? = args.strOf(key)
}
