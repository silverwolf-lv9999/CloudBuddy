package cn.cloudbuddy.app.data.agent

import android.content.SharedPreferences
import org.json.JSONObject

/**
 * 会话里「模型被调用了几次」的计数。
 *
 * ## 为什么单独记这个数
 *
 * 不少中转站按**会话**限制模型输出次数（常见口径是「一个会话最多输出 100 次」），
 * 数的是请求次数，不是执行了几个步骤。到了这个数，后面的请求会被直接拒掉——
 * 那时候再想办法已经晚了，所以要在**还没到之前**把上下文收成一份摘要。
 *
 * 这个数没法从消息流里反推：一次提问里模型可能被调用十几次（每次工具调用一轮），
 * 而落盘的只有最终回答；重试与压缩请求也不体现在消息里。所以单独记。
 *
 * ## 为什么要落盘
 *
 * 计数是跨轮的：退出软件、重启进程之后必须接着数。只放内存等于每次启动从 0 开始，
 * 永远数不到 100。
 */
interface OutputMeter {
    /** 这个会话已经调用过多少次模型。 */
    fun count(conversationId: String): Int

    /** 记一次调用，返回累加后的数。 */
    fun bump(conversationId: String): Int

    /** 归零（压缩完成、会话删除）。 */
    fun reset(conversationId: String)

    /** 不落盘的实现：单测与「不记忆」场景。 */
    class Memory : OutputMeter {
        private val counts = HashMap<String, Int>()

        override fun count(conversationId: String): Int = counts[conversationId] ?: 0

        override fun bump(conversationId: String): Int {
            val next = count(conversationId) + 1
            counts[conversationId] = next
            return next
        }

        override fun reset(conversationId: String) {
            counts.remove(conversationId)
        }
    }

    object None : OutputMeter {
        override fun count(conversationId: String): Int = 0
        override fun bump(conversationId: String): Int = 0
        override fun reset(conversationId: String) = Unit
    }
}

/**
 * 落在 SharedPreferences 里的实现。
 *
 * 一条 key 存一张 `会话 id → 次数` 的表，不按会话开一堆 key：会话删了要能一起清掉，
 * 而 key 数量本身也该有个上限（见 [MAX_ENTRIES]）。
 */
class PrefsOutputMeter(private val prefs: SharedPreferences) : OutputMeter {

    override fun count(conversationId: String): Int = read().optInt(conversationId, 0)

    override fun bump(conversationId: String): Int {
        val table = read()
        val next = table.optInt(conversationId, 0) + 1
        table.put(conversationId, next)
        write(table)
        return next
    }

    override fun reset(conversationId: String) {
        val table = read()
        if (table.has(conversationId)) {
            table.remove(conversationId)
            write(table)
        }
    }

    private fun read(): JSONObject = runCatching {
        JSONObject(prefs.getString(KEY, "{}").orEmpty())
    }.getOrElse { JSONObject() }

    private fun write(table: JSONObject) {
        // 表无限长大没有意义：会话删了才清，用户删得少就一直在。
        // 超上限时丢最早进来的那几条——计数丢了最多让下一次压缩晚一点触发，
        // 不会让压缩算错（它是阈值，不是账本）。
        if (table.length() > MAX_ENTRIES) {
            val keys = table.keys().asSequence().toList()
            keys.take(table.length() - MAX_ENTRIES).forEach { table.remove(it) }
        }
        prefs.edit().putString(KEY, table.toString()).apply()
    }

    private companion object {
        const val KEY = "compress_output_counts"
        const val MAX_ENTRIES = 400
    }
}
