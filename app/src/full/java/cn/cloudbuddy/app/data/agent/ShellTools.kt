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

    /** 把 python 脚本 + 参数拼成一条命令（脚本走 base64，参数走单引号转义）。 */
    fun pyCommand(script: String, vararg args: String): String {
        val b64 = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        val quoted = args.joinToString(" ") { ShellQuote.quote(it) }
        return "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && $PY_CHECK" +
            "echo ${ShellQuote.quote(b64)} | base64 -d | python3 - $quoted"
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
            val glob = strOf(args, "glob")
            val context = (args.intOf("context") ?: 0).coerceIn(0, 10)
            val filesOnly = args.boolOf("filesOnly")
            val exclude = SKIP_DIRS.joinToString(" ") { "--exclude-dir=" + ShellQuote.quote(it) }
            val include = glob?.let { "--include=" + ShellQuote.quote(it) } ?: ""
            // -E 是必须的：模型给正则时几乎总是按 ERE 写（`a|b`、`(x)+`）。
            // grep 默认是 BRE，那样写不报错、只是静默搜不到——最坏的一种失败，
            // 模型会得出「这个符号在项目里不存在」的错误结论。
            val mode = when {
                filesOnly -> "-rlE"
                context > 0 -> "-rnIE -C $context"
                else -> "-rnIE"
            }
            val cmd = "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && " +
                "grep $mode $exclude $include -- ${ShellQuote.quote(pattern)} ${ShellQuote.quote(dir)} 2>&1 | head -300"
            // 退出码 1 = 没有匹配，这是正常结果不是失败；2 才是正则或路径出错。
            val r = ctx.runToolResult(name, pattern.take(40), cmd, okCodes = setOf(0, 1))
            val text = if (r.ok && r.content.none { it.isLetterOrDigit() }) {
                "（没有匹配「$pattern」的内容）"
            } else {
                r.content
            }
            return r.copy(content = text)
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
            val prune = SKIP_DIRS.joinToString(" ") { "-name " + ShellQuote.quote(it) + " -o" }
            val cmd = "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && " +
                "find ${ShellQuote.quote(dir)} \\( $prune -name .DS_Store \\) -prune -o " +
                "-type f -name ${ShellQuote.quote(glob)} -print 2>/dev/null | head -200"
            return ctx.runToolResult(name, glob, cmd)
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
            val cmd = "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && ls -la -- ${ShellQuote.quote(dir)} 2>&1 | head -200"
            return ctx.runToolResult(name, dir, cmd)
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
            skip = set(${SKIP_DIRS.joinToString(", ") { "\"$it\"" }})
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

    /** 参数取字符串：`strOf` 是 JsonObject 扩展，这里包一层让工具内部写法短一点。 */
    private fun strOf(args: JsonObject, key: String): String? = args.strOf(key)
}
