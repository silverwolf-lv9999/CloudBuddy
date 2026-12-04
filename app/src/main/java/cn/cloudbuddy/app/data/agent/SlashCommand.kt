package cn.cloudbuddy.app.data.agent

/**
 * 输入框里的斜杠命令。
 *
 * 目前只有一个：`/compact`——把这条会话的历史整体压成一份摘要。
 * 放在仓储之前单独判一次，而不是让 agent 去认：命令**不该发给模型**，
 * 也不该在会话历史里留一条「用户说 /compact」的提问（模型会把那当成一句人话）。
 */
object SlashCommand {

    const val COMPACT = "/compact"

    /**
     * 这段话是不是 `/compact`。
     *
     * 容忍首尾空白与大小写；带附件的不算——那明显是想发东西，只是正文打成了斜杠。
     */
    fun isCompact(text: String, hasAttachments: Boolean = false): Boolean =
        !hasAttachments && text.trim().equals(COMPACT, ignoreCase = true)

    /** 输入框上方的一行提示：不给提示，用户不会知道有这条命令。 */
    const val HINT = "输入 /compact 可把上面的历史压成摘要（省上下文、避开输出次数上限）"
}
