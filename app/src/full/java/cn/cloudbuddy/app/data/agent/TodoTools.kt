package cn.cloudbuddy.app.data.agent

import cn.cloudbuddy.app.data.settings.TodoBoard
import cn.cloudbuddy.app.data.settings.TodoItem
import kotlinx.serialization.json.JsonObject

/**
 * 多步任务清单工具。
 *
 * 单独给一个工具而不是靠提示词嘱咐「要记得计划」：清单写下来之后会进系统提示
 * （见 [TodoBoard.render]），而提示词里的一句嘱咐会随着上下文增长被冲淡。
 * 模型每完成一步就更新一次，下一步该干什么一目了然，也更容易发现自己绕回原地。
 */
internal object TodoTools {

    fun all(): List<AgentTool> = listOf(Write)

    object Write : AgentTool {
        override val name = "todo_write"
        override val description = """
            维护这次任务的清单。任务超过三步（要看几个文件、改几处、跑构建、再看报错）时
            先把它写下来，之后每完成一步就更新一次状态。
            清单会一直显示在你后面的上下文里，所以**不要**在回复正文里重复它。
            全部做完后再更新一次，把每一项标成已完成（也可以传空数组直接清空）。
        """.trimIndent()
        override val safety = ToolSafety.WRITE
        override val parameters: JsonObject = Schema.obj(
            mapOf(
                "items" to Schema.objArr(
                    "完整清单（每次传全量，不是在原清单上追加）",
                    mapOf(
                        "text" to Schema.str("这一步要做什么，一句话"),
                        "done" to Schema.bool("是否已完成"),
                    ),
                    required = listOf("text"),
                ),
            ),
            required = listOf("items"),
        )

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val board = ctx.todos
                ?: return ToolResult.fail("当前没有任务清单能力（todos 未装配）")
            val raw = args.objectListOf("items")
            // 也认纯字符串数组：模型经常把清单写成 ["读代码", "改配置"]
            val texts = if (raw.isNotEmpty()) {
                raw.map { TodoItem(it.strOf("text").orEmpty(), it.boolOf("done")) }
            } else {
                args.stringListOf("items").map { TodoItem(it, false) }
            }
            val items = texts.filter { it.text.isNotBlank() }
            board.set(ctx.conversationId, items)
            if (items.isEmpty()) return ToolResult.ok("清单已清空。")

            val open = items.count { !it.done }
            return ToolResult.ok(
                buildString {
                    append("清单已更新：共 ").append(items.size).append(" 项，未完成 ").append(open).append(" 项\n")
                    items.forEachIndexed { i, it ->
                        append(if (it.done) "- [x] " else "- [ ] ").append(i + 1).append(". ").append(it.text).append('\n')
                    }
                    // 早先这里写的是「全部完成时不用再调这个工具，直接给结论」，
                    // 模型照着做了：清单永远停在倒数第二步，而这份清单会带进下一轮
                    // 系统提示，下一轮看到「未完成 1 项」又去把已经做完的事重做一遍。
                    append("\n继续做下一项。全部做完时再调一次这个工具、把每一项都标成已完成，然后给结论。")
                }
            )
        }

        override fun summarize(args: JsonObject): String {
            val n = args.objectListOf("items").size.takeIf { it > 0 } ?: args.stringListOf("items").size
            return if (n == 0) "清空清单" else "$n 项"
        }
    }
}

/** 全部内置工具的装配点。 */
object CloudTools {
    fun all(): List<AgentTool> = ShellTools.all() + FileTools.all() + TodoTools.all()

    /** 供设置页展示 */
    fun names(): List<String> = all().map { it.name }
}
