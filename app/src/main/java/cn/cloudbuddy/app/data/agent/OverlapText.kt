package cn.cloudbuddy.app.data.agent

/**
 * 「同一段话说了两遍」的文本判据。
 *
 * 真实遇到的三类复读，来源各不相同，但形状只有一个：后一段文本是前一段的**另一份**。
 *
 * | 现象 | 来源 |
 * | --- | --- |
 * | 先吐两个字符（`当前`），再从头把整段说完 | 网关把正文拆成两个 item / 流到一半断了重连 |
 * | 正文整段出现两遍，中间隔着光标 | 重试后服务端从头重说，界面上还留着上一遍 |
 * | 前一段是后一段的开头（`**` 与 `**完整回答**`） | done 事件与 delta 更新的是同一段 |
 *
 * 判据只有三条，都只做「文本之间的关系」判断，不看 item id、不看事件顺序：
 * - 后一段以**前一段开头** → 前一段只是它的截断，留长的；
 * - 前一段以**后一段结尾** → 后一段是尾巴的重复，丢掉；
 * - 前一段是后一段的开头 → 后一段只是片段，丢掉。
 *
 * 为什么不靠 item_id 归段：这是**网关行为**，不是协议语义。同一家的网关在
 * 单轮问答里把答案放在一个 item，在工具调用那轮拆成两个；有的实现干脆不发
 * `output_item.added`，只靠 item_id 区分。按 id 归段，段数就会随网关心情变，
 * 界面上于是时而两条气泡、时而开头重复。
 */
internal object OverlapText {

    /**
     * 把若干段正文按到达顺序拼成一段，但不把同一段话写两遍。
     *
     * 只处理「相邻两段」的关系：更早的段已经在 [fold] 里被消化掉了。
     */
    fun fold(parts: List<String>): String {
        val sb = StringBuilder()
        parts.forEach { merge(sb, it) }
        return sb.toString()
    }

    /** 把一段追加进缓冲，能合并的合并（规则见 KDoc）。 */
    fun merge(sb: StringBuilder, next: String) {
        if (next.isEmpty()) return
        val cur = sb.toString()
        when {
            cur.isEmpty() -> sb.append(next)
            // 一字不差：同一段话说了两遍。
            next == cur -> Unit
            // 后一段把前一段整个包住了：前面那份是它的开头截断。
            next.startsWith(cur) -> {
                sb.setLength(0)
                sb.append(next)
            }
            // 来的只是尾巴 / 开头的片段：以已有的为准。
            cur.endsWith(next) -> Unit
            cur.startsWith(next) -> Unit
            else -> sb.append(next)
        }
    }

    /**
     * 后一段是不是前一段的「从头重说」（同一段话的另一份），而不是新的一段话。
     *
     * 只用于界面决定「另开一条气泡」还是「换掉这一条的内容」：
     * 判反了就是把新的一段话贴到上一段后面，或者把上一段吞掉。
     */
    fun restates(prev: String, next: String): Boolean =
        prev.isNotEmpty() && next.startsWith(prev)

    /**
     * 还没法判断：后一段目前是前一段的开头片段，接下来既可能长成「重说」，
     * 也可能在某个字符上分道扬镳变成新的一段。这时先不要动界面。
     */
    fun undecided(prev: String, next: String): Boolean =
        prev.isNotEmpty() && next.isNotEmpty() && prev.startsWith(next) && next.length < prev.length

    /**
     * 同一轮里的若干条正文，哪几条是「同一段话的另一份」，该整条删掉。
     *
     * [items] 必须是**时间顺序**（id 与正文配对）。返回要删的 id：
     * 前一条只是后一条的开头截断时删前一条，后一条反而更短时删后一条——
     * 留下的永远是内容更全的那一份。判据与 [fold] 一致，只是这里要连带删消息。
     */
    fun duplicateIds(items: List<Pair<String, String>>): Set<String> {
        val stale = LinkedHashSet<String>()
        var kept: Pair<String, String>? = null
        for (item in items) {
            val prev = kept
            if (prev == null) {
                kept = item
                continue
            }
            val a = prev.second.trim()
            val b = item.second.trim()
            when {
                a.isEmpty() -> kept = item
                // 后一条把前一条整个包住了：前一条是它的截断。
                b.length > a.length && b.startsWith(a) -> {
                    stale += prev.first
                    kept = item
                }
                // 反过来：这一条只是前一条的开头，是残片。
                a.length > b.length && a.startsWith(b) -> stale += item.first
                b == a -> {
                    stale += prev.first
                    kept = item
                }
                else -> kept = item
            }
        }
        return stale
    }
}
