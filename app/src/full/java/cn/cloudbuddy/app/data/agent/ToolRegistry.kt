package cn.cloudbuddy.app.data.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 工具注册表。
 *
 * 每次请求都会用 [specs] 生成一份 OpenAI function-calling 格式的 tools 数组。
 * spec 里带上 safety 说明（写进 description 末尾），让模型自己也知道哪些操作
 * 有副作用，这样它会倾向于把「读一堆文件」合并成一次调用，而不是一条条试。
 */
class ToolRegistry(
    private val allTools: List<AgentTool> = CloudTools.all(),
) {

    private val byName: Map<String, AgentTool> = allTools.associateBy { it.name }

    /**
     * 当前配置下真正可用的工具。
     *
     * 每次读都按 [AgentTool.enabled] 现算，而不是构造时筛一次—
     * 用户关掉某类能力之后，下一次请求就该少几条 schema。
     */
    val tools: List<AgentTool>
        get() = allTools.filter { it.enabled() }

    /** 只返回**当前可用**的工具：关掉的能力即使模型幻觉出工具名也执行不了 */
    fun get(name: String): AgentTool? = byName[name]?.takeIf { it.enabled() }

    fun isKnown(name: String): Boolean = byName.containsKey(name)

    /** OpenAI 兼容的 tools 数组 */
    fun specs(): List<JsonObject> = tools.map(::specOf)

    companion object {

        fun specOf(tool: AgentTool): JsonObject = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", tool.name)
                // 只给有副作用的工具标一句。只读工具占了一半，每轮都写
                // 「（副作用：只读）」是纯浪费——模型不需要被告知「读文件没有副作用」。
                val note = if (tool.safety == ToolSafety.READ_ONLY) {
                    tool.description
                } else {
                    "${tool.description}（副作用：${tool.safety.label}）"
                }
                put("description", note)
                put("parameters", tool.parameters)
            }
        }

        /**
         * 把模型返回的工具名归一化。
         *
         * 有些模型会带上命名空间（`functions.read_file`）或改大小写，
         * 直接匹配会全部失败，所以这里做一次宽容处理。
         */
        fun normalizeName(raw: String): String {
            val trimmed = raw.trim()
            val last = trimmed.substringAfterLast('.').substringAfterLast('/')
            return last.lowercase()
        }

        /** 供设置页展示的工具清单 */
        fun describe(tool: AgentTool): String = "${tool.name} · ${tool.safety.label} · ${tool.description}"
    }
}
