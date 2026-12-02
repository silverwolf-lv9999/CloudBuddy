package cn.cloudbuddy.app.data

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolParameterType
import cn.cloudbuddy.app.data.agent.AgentTool
import cn.cloudbuddy.app.data.agent.Schema
import cn.cloudbuddy.app.data.agent.ToolResult
import cn.cloudbuddy.app.data.agent.ToolSafety
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Koog 工具 → 自研 [AgentTool] 的适配器。
 *
 * 为什么还需要它：内置工具已经全部改成自研框架，但**技能**（`use_skill`）和
 * **MCP 远端工具**仍然由 Koog 的描述符体系产生（`McpToolRegistryProvider`
 * 直接给出 Koog 的 ToolRegistry）。与其为这两处各写一套工具循环，
 * 不如在边界上转一次，让引擎只认一种形状。
 *
 * 适配后统一按「只读」标：MCP 工具能干什么由远端服务决定，这里无从判断，
 * 不写副作用说明比写错一个更安全——模型看到「副作用：写操作」会变得保守，
 * 看到错误的「只读」才会闯祸。
 */
@Suppress("UNCHECKED_CAST")
fun Tool<*, *>.asAgentTool(): AgentTool = KoogToolAdapter(this)

private class KoogToolAdapter(private val tool: Tool<*, *>) : AgentTool {

    private val descriptor = tool.descriptor

    override val name: String = descriptor.name

    override val description: String = descriptor.description

    override val safety: ToolSafety = ToolSafety.READ_ONLY

    override val parameters: JsonObject = run {
        val params = descriptor.requiredParameters + descriptor.optionalParameters
        Schema.obj(
            properties = params.associate { p -> p.name to schemaOf(p.type) },
            required = descriptor.requiredParameters.map { it.name },
        )
    }

    override suspend fun execute(args: JsonObject, ctx: cn.cloudbuddy.app.data.agent.ToolContext): ToolResult =
        runCatching {
            val decoded = (tool as Tool<Any, Any>).decodeArgs(args)
            ToolResult.ok(tool.execute(decoded).toString())
        }.getOrElse { t ->
            // 参数解码失败是 MCP 工具最常见的失败形态（远端 schema 与本地描述符
            // 不完全一致），把原因如实回给模型，让它改参数重试。
            ToolResult.fail("参数不符合工具要求：${t.message ?: t::class.simpleName}")
        }

    override fun summarize(args: JsonObject): String =
        args.entries.take(2).joinToString(" · ") { (k, v) -> "$k=$v" }.take(70)
}

/** Koog 参数类型 → JSON Schema 片段。认不出的类型按 string 兜底。 */
private fun schemaOf(type: ToolParameterType): JsonObject = when (type) {
    is ToolParameterType.String -> Schema.str("")
    is ToolParameterType.Integer -> Schema.int("")
    is ToolParameterType.Boolean -> Schema.bool("")
    is ToolParameterType.Enum -> Schema.str("", type.entries.toList())
    is ToolParameterType.List -> Schema.arr("", itemTypeOf(type.itemsType))
    else -> Schema.str("")
}

/** 数组元素类型：Schema.arr 只认简单类型名，深层嵌套按 string 处理。 */
private fun itemTypeOf(type: ToolParameterType): String = when (type) {
    is ToolParameterType.Integer -> "integer"
    is ToolParameterType.Boolean -> "boolean"
    else -> "string"
}
