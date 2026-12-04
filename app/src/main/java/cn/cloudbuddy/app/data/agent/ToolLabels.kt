package cn.cloudbuddy.app.data.agent

/**
 * 工具调用的界面标题。
 *
 * 云端会话的工具行标题来自 ACP 的 `tool_call.title`，是服务端给的人类可读文案
 * （「运行 npm install」）。本机会话没有这层，只有工具名——直接铺 `run_shell`
 * 会让同一块界面在两种会话里长得完全不一样，用户还得自己翻译。
 *
 * 所以这里把工具名映射成同一套中文动词，再把摘要接在后面。`ToolKind` 是靠关键词
 * 认图标的（"运行" / "读取" / "写入" …），用中文动词正好也让它认得出，
 * 折叠组摘要里的「2 次工具调用（读 1 · 运行 1）」才是对的。
 */
internal object ToolLabels {

    /** 工具名 → 中文动词；外部来源（MCP / 技能）的工具没有映射，保留原名。 */
    private val VERBS = mapOf(
        "run_shell" to "运行命令",
        "read_file" to "读取文件",
        "write_file" to "写入文件",
        "append_file" to "追加写入",
        "edit_file" to "修改文件",
        "multi_edit" to "批量修改",
        "list_dir" to "列出目录",
        "tree" to "目录树",
        "grep" to "搜索内容",
        "find" to "查找文件",
        "todo_write" to "更新清单",
    )

    fun label(tool: String, detail: String): String {
        val verb = VERBS[tool] ?: tool
        val brief = detail.lineSequence().firstOrNull().orEmpty().trim()
        return if (brief.isBlank() || brief == tool) verb else "$verb · $brief"
    }
}

/**
 * 工具输出正文在界面上最多留多少字。
 *
 * 与云端会话一个口径（见 `AcpReducer` 里的同名上限）：目的是「看一眼刚才跑了什么」，
 * 不是当日志文件用。整份输出仍然完整交给模型。
 */
internal const val TOOL_DETAIL_LIMIT = 2000

/**
 * 工具调用「开始 ↔ 结束」的配对表。
 *
 * 抽出来是为了能单测：它原来只是仓储里的一个 `Map<会话, 消息id>`，
 * 等于假设「一个会话同时只有一条工具在跑」。并发工具、或同一轮连着调两个时，
 * 后一条的结束事件会把前一条标成已完成，真正跑完的那条永远停在转圈上。
 * 这种错误在真机上只表现为「状态不对」，说清原因要翻几十层。
 */
internal class ToolCallTracker {

    /** 键是「会话｜配对号」→ 这条工具消息的 id。 */
    private val ids = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 开始：记下这条工具消息，等着配对的结束事件来收尾。 */
    fun begin(convId: String, callId: String, msgId: String) {
        ids[key(convId, callId)] = msgId
    }

    /** 结束：取出配对的消息 id，取不到说明没有对应的开始（比如已经收尾过）。 */
    fun end(convId: String, callId: String): String? = ids.remove(key(convId, callId))

    /**
     * 把这个会话**所有**还没收尾的调用都取出来。
     *
     * 用户点停止、或整轮抛异常时，剩下的工具不会再有结束事件；
     * 不收掉就会在界面上留一条永远转圈的卡片。
     */
    fun endAll(convId: String): List<String> {
        val prefix = "$convId|"
        val keys = ids.keys.filter { it.startsWith(prefix) }
        return keys.mapNotNull { ids.remove(it) }
    }

    /** 没有配对号时退回按会话配对：老路径与兜底，一个会话只记一条。 */
    private fun key(convId: String, callId: String): String =
        if (callId.isBlank()) "$convId|" else "$convId|$callId"
}
