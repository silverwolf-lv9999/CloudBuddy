package cn.cloudbuddy.app.data.agent

/**
 * 自定义（本机模型）会话的标题标记。
 *
 * 为什么要有它：自定义会话在云端只是一条空壳记录——推理跑在手机上，消息一条都
 * 不在云端。同账号的另一台设备看到的是一条**没有任何内容、标题还是随机串**的会话，
 * 根本分不清它是「本机跑的」还是「云端跑到一半丢了」。
 *
 * 前缀写在**云端标题**里（不是只加在本机界面上）：换设备登录同一账号时，
 * 只有云端那个名字会被同步过去，任何本机标记都带不走。
 *
 * 长度：服务端重命名接口实测在 24 个字符左右，超了会被截断成半句话。所以
 * 前缀 + 正文一起做预算，宁可正文短一点，也不要前缀被截掉——前缀被截掉等于
 * 这个功能失效。
 */
object CustomSessionTitle {

    /** 显示与判定都用同一个串；改它会同时影响已写入的标题识别。 */
    const val PREFIX = "(自定义) "

    /** 服务端会话名的安全长度（字符数）。 */
    const val LIMIT = 24

    /** 原样返回带前缀的标题：已经有前缀就不重复加。 */
    fun marked(title: String): String {
        val body = strip(title)
        if (body.isEmpty()) return PREFIX.trimEnd()
        return PREFIX + body
    }

    /** 去掉前缀（可能在开头，也可能被用户手动加在中间以外的位置——只认开头）。 */
    fun strip(title: String): String {
        val trimmed = title.trim()
        return if (trimmed.startsWith(PREFIX)) trimmed.removePrefix(PREFIX).trim()
        else if (trimmed.startsWith(PREFIX.trim())) trimmed.removePrefix(PREFIX.trim()).trim()
        else trimmed
    }

    fun isMarked(title: String): Boolean {
        val trimmed = title.trim()
        return trimmed.startsWith(PREFIX) || trimmed.startsWith(PREFIX.trim())
    }

    /**
     * 带前缀并按 [LIMIT] 截断正文。
     *
     * 空标题（用户一句话都没说就建了会话）给个固定名，不留一条只有前缀的空壳。
     */
    fun markedWithin(title: String, limit: Int = LIMIT, fallback: String = "自定义会话"): String {
        val body = strip(title).ifBlank { fallback }
        val budget = (limit - PREFIX.length).coerceAtLeast(1)
        return PREFIX + body.take(budget)
    }
}
