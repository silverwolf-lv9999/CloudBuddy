package cn.cloudbuddy.app.data.settings

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

@Serializable
data class TodoItem(val text: String, val done: Boolean = false)

/**
 * 多步任务清单。
 *
 * ## 为什么值得单独做一个工具
 *
 * 本地 agent 的任务往往要跑好几步（看仓库 → 改代码 → 跑构建 → 看报错 → 再改），
 * 而**多步任务最容易出的问题不是某一步做错，是做着做着忘了原本要干什么**——
 * 上下文被工具输出不断挤占，模型会开始在一个局部问题上打转，
 * 或者把已经做完的事又做一遍。
 *
 * 让模型自己把计划写下来、每完成一步就更新，是最便宜也最有效的约束手段：
 * 这份清单会一直躺在系统提示里（和最近几轮的工具输出不同，它不会被回放窗口裁掉）。
 *
 * ## 存储
 *
 * 按会话分键存在 SharedPreferences。清单很短（十几行），不值得为它开文件；
 * 而它跨轮次必须活着，所以不能只放内存。
 */
class TodoBoard(private val prefs: SharedPreferences) {

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(TodoItem.serializer())

    private val _state = MutableStateFlow<Map<String, List<TodoItem>>>(emptyMap())

    /** 界面直接订阅，不需要额外回调链路 */
    val state: StateFlow<Map<String, List<TodoItem>>> = _state.asStateFlow()

    /** 拿某个会话当前的清单（同步，读缓存） */
    fun peek(conversationId: String): List<TodoItem> =
        _state.value[conversationId] ?: load(conversationId)

    fun set(conversationId: String, items: List<TodoItem>) {
        val next = _state.value.toMutableMap()
        if (items.isEmpty()) next.remove(conversationId) else next[conversationId] = items
        _state.value = next
        val clean = items.filter { it.text.isNotBlank() }
        if (clean.isEmpty()) {
            prefs.edit().remove(keyOf(conversationId)).apply()
        } else {
            prefs.edit().putString(keyOf(conversationId), json.encodeToString(serializer, clean)).apply()
        }
    }

    fun clear(conversationId: String) = set(conversationId, emptyList())

    /**
     * 给系统提示用的渲染。
     *
     * 未完成的排在前面并标 `[ ]`，已完成的标 `[x]`——模型看到自己打了几个勾，
     * 更不容易在收尾前又去重做第一步。
     */
    fun render(conversationId: String): String {
        val items = peek(conversationId)
        if (items.isEmpty()) return ""
        val open = items.count { !it.done }
        return buildString {
            append("【任务清单】共 ").append(items.size).append(" 项，未完成 ").append(open).append(" 项\n")
            items.forEachIndexed { i, item ->
                append(if (item.done) "- [x] " else "- [ ] ").append(i + 1).append(". ").append(item.text).append('\n')
            }
            if (open == 0) append("全部完成。做完的清单不必再更新，直接给出结论。\n")
        }.trimEnd()
    }

    private fun load(conversationId: String): List<TodoItem> {
        val raw = prefs.getString(keyOf(conversationId), null) ?: return emptyList()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyList())
    }

    private fun keyOf(conversationId: String) = "agent_todos_" + conversationId
}
