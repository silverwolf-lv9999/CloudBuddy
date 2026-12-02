package cn.cloudbuddy.app.data.agent

/**
 * 一次工具调用的完整记录。
 *
 * 存在的理由：循环里对同一个调用的状态会变好几次（解析失败 → 失败、
 * 等待 → 运行 → 成功），界面要按同一条记录原地更新，而不是每变一次
 * 就往消息流里追加一条新卡片。所以记录本身是可复制的，靠 [id] 定位。
 */
data class ToolCallRecord(
    /** 协议里的 tool_call id；模型没给时由引擎按序号补一个 */
    val id: String,
    val name: String,
    /** 模型给的原始参数文本（未解析）。排障时最有用的一栏 */
    val arguments: String,
    val status: ToolStatus = ToolStatus.PENDING,
    /** 一行参数摘要，界面显示用 */
    val summary: String = "",
    /** 回灌给模型的结果正文 */
    val result: String = "",
    /** 产物路径（沙箱内），非空时界面可渲染产物卡片 */
    val artifact: String = "",
    /** 耗时（毫秒）。0 表示还没跑完 */
    val elapsedMs: Long = 0L,
)

enum class ToolStatus {
    /** 已解析，等待执行 */
    PENDING,
    RUNNING,
    SUCCESS,
    FAILED,

    /** 被策略拒绝（工具未注册 / 已禁用 / 用户拒绝） */
    DENIED,

    /** 被用户取消，没跑 */
    SKIPPED,
}
