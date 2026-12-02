package cn.cloudbuddy.app.data.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Base64

/**
 * 文件类工具：读、写、追加、精确替换、批量替换。
 *
 * 全部走沙箱里的 python3，而不是 `cat` / `sed`：
 *  - 读取要能按行分段（否则长文件只能整篇灌进上下文，白烧 token）；
 *  - 替换要能判断「匹配了几处」并在多处匹配时拒绝执行（sed 会默默全换）；
 *  - 内容里的引号、反斜杠、中文不能经过 shell 二次解释。
 *
 * 内容用 base64 分块写进临时文件再交给 python 解码：Linux 单个命令行参数
 * 上限是 128KB（MAX_ARG_STRLEN），一个大文件直接当参数传会报
 * `Argument list too long` —— 而那正是模型写长文件时最常撞的墙。
 */
internal object FileTools {

    fun all(): List<AgentTool> = listOf(ReadFile, WriteFile, AppendFile, EditFile, MultiEdit)

    /** 单段 payload 的 base64 字符数。一次 exec 的命令长度必须远低于 128KB。 */
    internal const val CHUNK = 60_000

    /** Linux 单个 argv 字符串的上限（MAX_ARG_STRLEN = 32 页）。超过就是 E2BIG。 */
    internal const val MAX_ARG_STRLEN = 128 * 1024

    /**
     * 把 base64 切成若干条「写临时文件」的命令，一条一个 exec。
     *
     * 抽成纯函数是为了能单测：这个 bug（把所有段拼回一条命令）不写测试就会再犯一次，
     * 而且只在模型写大文件时才暴露。
     */
    internal fun payloadCommands(b64: String, tmp: String): List<String> {
        val q = ShellQuote.quote(tmp)
        val chunks = if (b64.isEmpty()) listOf("") else b64.chunked(CHUNK)
        return chunks.mapIndexed { i, chunk ->
            "printf %s ${ShellQuote.quote(chunk)} ${if (i == 0) ">" else ">>"} $q"
        }
    }

    /**
     * 把 payload 交给沙箱里的 python 脚本处理。
     *
     * 为什么是**多次** exec：`/bin/sh -c <整条命令>` 里，整条命令是**一个** argv 字符串，
     * Linux 对单参数上限是 128KB（MAX_ARG_STRLEN）。把内容 base64 塞进命令行，
     * 原文超过约 90KB 就会 `Argument list too long`——而那正是模型写大文件的时候。
     * 早先按 60KB 切块但仍拼在同一条命令里，总长没变，等于没切。
     * 现在每段独占一次请求，单条命令始终只有 60KB 出头。
     *
     * 临时文件名带随机后缀：每次 exec 都是新进程，`$$` 各不相同，不能拿它当文件名。
     */
    suspend fun runWithPayload(
        ctx: ToolContext,
        script: String,
        payload: String,
        vararg args: String,
        tool: String,
        detail: String,
    ): ToolResult {
        val tmp = "/tmp/.cb_payload_" +
            java.util.UUID.randomUUID().toString().replace("-", "").take(10)
        val q = ShellQuote.quote(tmp)
        val b64 = Base64.getEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))
        val cmds = payloadCommands(b64, tmp)
        cmds.forEachIndexed { i, cmd ->
            val r = ctx.execute(cmd, log = false)
            if (r.error != null || (r.exitCode != null && r.exitCode != 0)) {
                ctx.execute("rm -f $q", log = false)
                return ToolResult.fail(
                    "写入沙箱临时文件失败（第 ${i + 1}/${cmds.size} 段，" +
                        "共 ${payload.length} 字）：${r.error ?: "exit ${r.exitCode}"}"
                )
            }
        }
        val scriptB64 = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_8))
        val quotedArgs = args.joinToString(" ") { ShellQuote.quote(it) }
        val cmd = "cd ${ShellQuote.quote(ToolContext.WORKDIR)} && ${ShellTools.pyCheck()}" +
            "printf %s ${ShellQuote.quote(scriptB64)} | base64 -d | ${ShellTools.PY_ENV}python3 - $q $quotedArgs; " +
            "rc=\$?; rm -f $q; exit \$rc"
        return ctx.runToolResult(tool, detail, cmd)
    }

    // ---------------- read_file ----------------

    object ReadFile : AgentTool {
        override val name = "read_file"
        override val description = """
            读取沙箱内某个文件的文本内容，返回「从第几行到第几行」，并提示还有多少行没读。
            默认从头读、最多 20000 字；文件长时用 offset 往下翻，**不要**用 run_shell cat 整篇打出来。
            **要精确读某一段就用 lines**：「读第 120 到 160 行」= offset=120, lines=41。
            不传 lines 时按 maxChars 截断，行数就不确定了——不要靠猜 maxChars 去凑行数。
            想知道文件有多少行，可以传 offset=1、maxChars=1 先看头部信息。
        """.trimIndent()
        override val safety = ToolSafety.READ_ONLY
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "path" to Schema.str("文件路径，相对 ${ToolContext.WORKDIR} 或绝对路径"),
                "offset" to Schema.int("从第几行开始读（1 起），默认 1", min = 1),
                "lines" to Schema.int(
                    "最多返回多少行；与 maxChars 谁先到就停。精确读某一段时用它与 offset 配合",
                    min = 1,
                    max = 20_000,
                ),
                "maxChars" to Schema.int("最多返回多少字符，默认 20000", min = 1, max = 200_000),
            ),
            required = listOf("path"),
        )

        private val SCRIPT = """
            import sys, io, os
            path = sys.argv[1]
            start = int(sys.argv[2]) if len(sys.argv) > 2 else 1
            maxchars = int(sys.argv[3]) if len(sys.argv) > 3 else 20000
            # 0 = 不限行数（只按字符预算停）。模型要「只读第 120-160 行」时，
            # 光有字符预算就只能猜 maxChars，猜三次才凑准——它最后干脆绕开工具用 sed。
            maxlines = int(sys.argv[4]) if len(sys.argv) > 4 else 0
            try:
                size = os.path.getsize(path)
            except FileNotFoundError:
                print("ERROR: 文件不存在: " + path); sys.exit(1)
            except Exception as e:
                print("ERROR: 读取失败: " + str(e)); sys.exit(1)
            # 整篇扫描超过这个尺寸就拒绝：沙箱内存有限，硬读会把 python 打成 MemoryError，
            # 而模型拿到的是「读取失败」四个字，完全不知道是文件太大。
            if size > 200 * 1024 * 1024:
                print("ERROR: 文件 %.0f MB，太大不适合整篇读。先用 grep 定位行号，再用 offset 读那一段" % (size / 1048576.0))
                sys.exit(3)
            try:
                f = io.open(path, 'r', encoding='utf-8', errors='replace')
            except IsADirectoryError:
                print("ERROR: 这是目录，用 list_dir 或 tree 查看: " + path); sys.exit(1)
            except Exception as e:
                print("ERROR: 读取失败: " + str(e)); sys.exit(1)
            # 逐行迭代而不是 readlines()：后者会把整个文件读进内存。
            # 这里只留需要的那一段，其余行只计数，内存占用与文件大小无关。
            total = 0
            used = 0
            out = []
            try:
                with f:
                    for line in f:
                        total += 1
                        if total < start:
                            continue
                        if used < maxchars and (maxlines <= 0 or len(out) < maxlines):
                            out.append(line)
                            used += len(line)
            except Exception as e:
                print("ERROR: 读取失败: " + str(e)); sys.exit(1)
            body = ''.join(out)
            first = max(1, start)
            last = min(total, start - 1 + len(out))
            # 起始行越界时别说「返回第 500-100 行」（起始大于结束），那读起来像 bug
            if total == 0:
                print("[%s] 文件是空的（0 字节内容）" % path); sys.exit(0)
            if start > total:
                print("[%s] 共 %d 行，offset=%d 已超出文件末尾，没有内容可读" % (path, total, start))
                sys.exit(0)
            print("[%s] 返回第 %d-%d 行（共 %d 行，%d 字）" % (path, first, last, total, used))
            if not body:
                print("（已到文件末尾，没有更多内容）")
            else:
                sys.stdout.write(body)
                if not body.endswith("\n"):
                    sys.stdout.write("\n")
            if last < total:
                print("…（后面还有 %d 行，用 offset=%d 继续读）" % (total - last, last + 1))
        """.trimIndent()

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val path = args.strOf("path")
                ?: return ToolResult.fail("缺少 path 参数：要读哪个文件")
            val offset = (args.intOf("offset") ?: 1).coerceAtLeast(1)
            val maxChars = (args.intOf("maxChars") ?: 20_000).coerceIn(1, 200_000)
            val lines = (args.intOf("lines") ?: 0).coerceIn(0, 20_000)
            val cmd = ShellTools.pyCommand(
                SCRIPT, path, offset.toString(), maxChars.toString(), lines.toString()
            )
            return ctx.runToolResult(name, path, cmd)
        }

        override fun summarize(args: JsonObject) = args.strOf("path").orEmpty()
    }

    // ---------------- write_file ----------------

    object WriteFile : AgentTool {
        override val name = "write_file"
        override val description = """
            把文本内容写入沙箱内的文件（**覆盖**整个文件，自动创建父目录）。只返回写了多少字节。
            只改文件里的一小段时不要用这个，用 edit_file。
            新写一个长文件（超过 200 行）时先写骨架，再用 append_file 分段追加——
            一次性写太长容易超出单次输出上限，导致参数被截断而整次调用失败。
        """.trimIndent()
        override val safety = ToolSafety.WRITE
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "path" to Schema.str("目标文件路径"),
                "content" to Schema.str("完整的文件内容"),
            ),
            required = listOf("path", "content"),
        )

        private val SCRIPT = """
            import sys, io, os, base64
            path = sys.argv[2]
            data = base64.b64decode(open(sys.argv[1], 'rb').read()).decode('utf-8')
            d = os.path.dirname(path)
            if d and not os.path.isdir(d):
                os.makedirs(d, exist_ok=True)
            with io.open(path, 'w', encoding='utf-8', newline='') as f:
                f.write(data)
            print("已写入 %s（%d 字节，%d 行）" % (path, len(data.encode('utf-8')), data.count("\n") + 1))
        """.trimIndent()

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val path = args.strOf("path") ?: return ToolResult.fail("缺少 path 参数")
            val content = args.rawStrOf("content") ?: return ToolResult.fail("缺少 content 参数")
            val r = runWithPayload(ctx, SCRIPT, content, path, tool = name, detail = path)
            return r.copy(artifact = if (r.ok) path else "")
        }

        override fun summarize(args: JsonObject) = args.strOf("path").orEmpty()
    }

    // ---------------- append_file ----------------

    object AppendFile : AgentTool {
        override val name = "append_file"
        override val description = """
            在文件末尾追加内容（文件不存在就创建）。用于分段写长文件：
            先 write_file 写骨架，再多次 append_file 补后面的段落。
            追加不会插入换行——需要空行就在 content 里自己带上。
        """.trimIndent()
        override val safety = ToolSafety.WRITE
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "path" to Schema.str("目标文件路径"),
                "content" to Schema.str("要追加的内容"),
            ),
            required = listOf("path", "content"),
        )

        private val SCRIPT = """
            import sys, io, os, base64
            path = sys.argv[2]
            data = base64.b64decode(open(sys.argv[1], 'rb').read()).decode('utf-8')
            d = os.path.dirname(path)
            if d and not os.path.isdir(d):
                os.makedirs(d, exist_ok=True)
            with io.open(path, 'a', encoding='utf-8', newline='') as f:
                f.write(data)
            size = os.path.getsize(path)
            print("已追加到 %s（本次 %d 字节，现在共 %d 字节）" % (path, len(data.encode('utf-8')), size))
        """.trimIndent()

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val path = args.strOf("path") ?: return ToolResult.fail("缺少 path 参数")
            val content = args.rawStrOf("content") ?: return ToolResult.fail("缺少 content 参数")
            val r = runWithPayload(ctx, SCRIPT, content, path, tool = name, detail = path)
            return r.copy(artifact = if (r.ok) path else "")
        }

        override fun summarize(args: JsonObject) = args.strOf("path").orEmpty()
    }

    // ---------------- edit_file ----------------

    object EditFile : AgentTool {
        override val name = "edit_file"
        override val description = """
            对文件做一次精确字符串替换——修改已有代码的标准做法，比 write_file 安全得多。
            oldText 必须与文件里的原文**逐字符一致**（含缩进、空行、注释）。
            默认要求 oldText 只出现一次；出现多次会报错并告诉你有几处，
            此时补更多上下文让它唯一，或传 replaceAll=true。
            要一次改好几处，用 multi_edit，别连着调多次这个。
        """.trimIndent()
        override val safety = ToolSafety.WRITE
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "path" to Schema.str("要改的文件路径"),
                "oldText" to Schema.str("要被替换的原文，必须与文件内容逐字符一致"),
                "newText" to Schema.str("替换成什么。传空串表示删掉这段"),
                "replaceAll" to Schema.bool("是否替换所有匹配处，默认 false（要求唯一）"),
            ),
            required = listOf("path", "oldText", "newText"),
        )

        private val SCRIPT = """
            import sys, io, json, base64
            req = json.loads(base64.b64decode(open(sys.argv[1], 'rb').read()).decode('utf-8'))
            path, old, new, allflag = req['path'], req['old'], req['new'], req['all']
            try:
                with io.open(path, 'r', encoding='utf-8') as f:
                    src = f.read()
            except FileNotFoundError:
                print("ERROR: 文件不存在: " + path); sys.exit(1)
            except Exception as e:
                print("ERROR: 读取失败: " + str(e)); sys.exit(1)
            if old == "":
                print("ERROR: oldText 不能为空"); sys.exit(1)
            if old == new:
                print("ERROR: oldText 与 newText 相同，这次调用什么也不会改。请检查参数"); sys.exit(1)
            n = src.count(old)
            if n == 0:
                print("ERROR: 在 " + path + " 中找不到 oldText。"
                      "常见原因：缩进不一致、空行没对上、文件已被前面的调用改过。"
                      "先 read_file 确认原文再重试"); sys.exit(2)
            if n > 1 and not allflag:
                print("ERROR: oldText 在文件中出现 %d 次，不唯一。"
                      "请多带几行上下文让它唯一，或设 replaceAll=true" % n); sys.exit(3)
            out = src.replace(old, new) if allflag else src.replace(old, new, 1)
            with io.open(path, 'w', encoding='utf-8', newline='') as f:
                f.write(out)
            print("已更新 %s（%d 处替换，%d 字节）" % (path, n if allflag else 1, len(out.encode('utf-8'))))
        """.trimIndent()

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val path = args.strOf("path") ?: return ToolResult.fail("缺少 path 参数")
            // 新旧两种参数名都认：提示词与老会话里写的是 oldText，外部工具的惯例是 old_string
            val old = args.rawStrOf("oldText") ?: args.rawStrOf("old_string")
                ?: return ToolResult.fail("缺少 oldText 参数：要在文件里定位的原文")
            val new = args.rawStrOf("newText") ?: args.rawStrOf("new_string")
                ?: return ToolResult.fail("缺少 newText 参数：替换成什么（删除就传空串）")
            val replaceAll = args.boolOf("replaceAll") || args.boolOf("replace_all")
            val payload = buildString {
                append("{")
                append("\"path\":").append(kotlinx.serialization.json.JsonPrimitive(path).toString()).append(',')
                append("\"old\":").append(kotlinx.serialization.json.JsonPrimitive(old).toString()).append(',')
                append("\"new\":").append(kotlinx.serialization.json.JsonPrimitive(new).toString()).append(',')
                append("\"all\":").append(if (replaceAll) "true" else "false")
                append("}")
            }
            val r = runWithPayload(ctx, SCRIPT, payload, tool = name, detail = path)
            return r.copy(artifact = if (r.ok) path else "")
        }

        override fun summarize(args: JsonObject) = args.strOf("path").orEmpty()
    }

    // ---------------- multi_edit ----------------

    object MultiEdit : AgentTool {
        override val name = "multi_edit"
        override val description = """
            对同一个文件做多处精确替换，**按顺序**逐条应用（后面的替换能看到前面的改动）。
            比连着调多次 edit_file 省事也安全：任何一条失败都会明确告诉你是第几条、为什么。
            edits 是数组，每项含 oldText / newText（可选 replaceAll）。
        """.trimIndent()
        override val safety = ToolSafety.WRITE
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "path" to Schema.str("要改的文件路径"),
                "edits" to Schema.objArr(
                    "替换列表，按顺序应用",
                    mapOf(
                        "oldText" to Schema.str("要被替换的原文，逐字符一致"),
                        "newText" to Schema.str("替换成什么"),
                        "replaceAll" to Schema.bool("是否替换所有匹配处，默认 false"),
                    ),
                    required = listOf("oldText", "newText"),
                ),
            ),
            required = listOf("path", "edits"),
        )

        private val SCRIPT = """
            import sys, io, json, base64
            req = json.loads(base64.b64decode(open(sys.argv[1], 'rb').read()).decode('utf-8'))
            path, edits = req['path'], req['edits']
            try:
                with io.open(path, 'r', encoding='utf-8') as f:
                    src = f.read()
            except FileNotFoundError:
                print("ERROR: 文件不存在: " + path); sys.exit(1)
            if not edits:
                print("ERROR: edits 为空，没有要改的内容"); sys.exit(1)
            done = 0
            for idx, e in enumerate(edits, start=1):
                old, new = e.get('oldText', ''), e.get('newText', '')
                allflag = bool(e.get('replaceAll', False))
                if old == "":
                    print("ERROR: 第 %d 条 oldText 为空（整批未生效，文件一个字都没改）" % idx); sys.exit(1)
                n = src.count(old)
                if n == 0:
                    # 整批要么全成功、要么全不写回，所以这里必须说「文件没改」。
                    # 写成「前几条已生效」会让模型去对照一个根本没变的文件。
                    print("ERROR: 第 %d 条在文件中找不到 oldText（整批未生效，文件一个字都没改）。"
                          "先 read_file 确认原文" % idx); sys.exit(2)
                if n > 1 and not allflag:
                    print("ERROR: 第 %d 条 oldText 出现 %d 次，不唯一（整批未生效，文件一个字都没改）" % (idx, n)); sys.exit(3)
                src = src.replace(old, new) if allflag else src.replace(old, new, 1)
                done += 1
            with io.open(path, 'w', encoding='utf-8', newline='') as f:
                f.write(src)
            print("已更新 %s（%d 处替换，%d 字节）" % (path, done, len(src.encode('utf-8'))))
        """.trimIndent()

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val path = args.strOf("path") ?: return ToolResult.fail("缺少 path 参数")
            val edits = args.objectListOf("edits")
            if (edits.isEmpty()) return ToolResult.fail("edits 为空：需要传入要做的替换列表")
            val payload = buildString {
                append("{\"path\":").append(kotlinx.serialization.json.JsonPrimitive(path).toString())
                append(",\"edits\":[")
                edits.forEachIndexed { i, e ->
                    if (i > 0) append(',')
                    val old = e.rawStrOf("oldText") ?: e.rawStrOf("old_string").orEmpty()
                    val new = e.rawStrOf("newText") ?: e.rawStrOf("new_string").orEmpty()
                    val all = e.boolOf("replaceAll") || e.boolOf("replace_all")
                    append("{\"oldText\":").append(kotlinx.serialization.json.JsonPrimitive(old).toString())
                    append(",\"newText\":").append(kotlinx.serialization.json.JsonPrimitive(new).toString())
                    append(",\"replaceAll\":").append(if (all) "true" else "false").append('}')
                }
                append("]}")
            }
            val r = runWithPayload(ctx, SCRIPT, payload, tool = name, detail = path)
            return r.copy(artifact = if (r.ok) path else "")
        }

        override fun summarize(args: JsonObject) =
            args.strOf("path").orEmpty() + " · " + args.objectListOf("edits").size + " 处"
    }

    /** 未使用，但保留给将来读二进制 / 图片的工具有一个统一入口 */
    internal fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    @Suppress("unused")
    private fun JsonPrimitive.text(): String = contentOrNull.orEmpty()
}
