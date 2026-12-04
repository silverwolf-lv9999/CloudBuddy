package cn.cloudbuddy.app.data.session

import org.json.JSONArray
import org.json.JSONObject

/**
 * 自定义（本机模型）会话记录的备份格式。
 *
 * 为什么单独一份格式、不直接拷 `SessionStore` 的文件：那些文件是**实现细节**
 * ——文件名带哈希、版本号会变、字段随时可能加减。备份是给用户拿在手里、
 * 换设备、上传网盘的东西，格式必须自己说了算，且要能被未来的版本读回来。
 *
 * 格式取向与 RikkaHub / Legado 的备份一致：一个自描述的 JSON（`format` 是身份证，
 * `version` 决定怎么解），会话列表 + 每条会话的完整消息流。区别只在于它们打 ZIP
 * （里面还要装附件），我们全是文本，一份 JSON 就够，用户还能直接打开看。
 *
 * 兼容策略：解码**尽量宽容**——认不出的字段忽略、单条消息坏掉就跳过那一条，
 * 不要因为一条脏数据把整份备份判死（用户只有这一份）。
 */
object SessionBackup {

    /** 文件里的身份证。导入时不认这个串就不是我们的备份。 */
    const val FORMAT = "cloudbuddy-custom-sessions"

    /** 格式版本。新增字段不涨版本（解码端宽容）；改语义才涨。 */
    const val VERSION = 1

    /** 建议的导出文件名前缀（WebDAV 上也是它，方便按名字认出是哪台设备）。 */
    const val FILE_PREFIX = "cloudbuddy-sessions"

    data class Entry(
        val id: String,
        val title: String,
        val model: String = "",
        val updatedAt: Long = 0L,
        val messages: List<StoredMessage> = emptyList(),
    )

    data class Backup(
        val exportedAt: Long = 0L,
        val appVersion: String = "",
        val entries: List<Entry> = emptyList(),
    ) {
        val messageCount: Int get() = entries.sumOf { it.messages.size }
    }

    fun encode(backup: Backup): String {
        val sessions = JSONArray()
        backup.entries.forEach { e ->
            val messages = JSONArray()
            e.messages.forEach { messages.put(it.encode()) }
            sessions.put(
                JSONObject()
                    .put("id", e.id)
                    .put("title", e.title)
                    .putOpt("model", e.model.takeIf { it.isNotBlank() })
                    .put("updatedAt", e.updatedAt)
                    .put("messages", messages)
            )
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("app", backup.appVersion)
            .put("exportedAt", backup.exportedAt)
            .put("sessions", sessions)
            .toString(2)
    }

    /**
     * 解码。失败返回 null（调用方给一句「这不像是本应用的备份」比抛异常好）。
     *
     * `format` 对不上仍然尝试按结构读：用户可能手改过、或用别的工具重新序列化过，
     * 只要 `sessions` 在就还能救一部分回来——但要在调用处提示「格式不完全匹配」。
     */
    fun decode(raw: String): Backup? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val array = root.optJSONArray("sessions") ?: return null
        val entries = ArrayList<Entry>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            if (id.isBlank()) continue
            val messages = ArrayList<StoredMessage>()
            val arr = o.optJSONArray("messages")
            if (arr != null) {
                for (j in 0 until arr.length()) {
                    val item = arr.optJSONObject(j) ?: continue
                    StoredMessage.decode(item)?.let(messages::add)
                }
            }
            // 没有消息的会话不导入：列表里多一条空壳没有意义，反而让人以为丢数据了。
            if (messages.isEmpty()) continue
            entries.add(
                Entry(
                    id = id,
                    title = o.optString("title"),
                    model = o.optString("model"),
                    updatedAt = o.optLong("updatedAt", 0L),
                    messages = messages,
                )
            )
        }
        return Backup(
            exportedAt = root.optLong("exportedAt", 0L),
            appVersion = root.optString("app"),
            entries = entries,
        )
    }

    /** 文件看起来是不是我们的备份（不解全量，只认身份证）。 */
    fun looksLikeBackup(raw: String): Boolean =
        runCatching { JSONObject(raw).optString("format") == FORMAT }.getOrDefault(false)

    /**
     * 把一份导入的记录合并进本机已有的消息流。
     *
     * 用**合并**而不是整份替换：用户很可能是「这台设备也在用，想把另一台的记录并过来」，
     * 直接替换会把这台设备上更新的对话抹掉。同一 id 的消息只留一份（本地优先），
     * 剩下的按写入时间排序——两边的时间戳都来自各自的设备，顺序可能略有先后，
     * 但同一段对话内部的相对顺序是对的。
     */
    fun merge(local: List<StoredMessage>, incoming: List<StoredMessage>): List<StoredMessage> {
        if (incoming.isEmpty()) return local
        if (local.isEmpty()) return incoming.sortedBy { it.at }
        val seen = local.mapTo(HashSet()) { it.id }
        val extra = incoming.filter { seen.add(it.id) }
        if (extra.isEmpty()) return local
        val merged = local + extra
        // 有时间戳才按时间排：全是 0（老数据 / 手改过的备份）时排序等于随机打乱，
        // 而消息顺序就是对话本身，乱序比「新记录排在最后」糟糕得多。
        return if (merged.all { it.at > 0 }) {
            merged.sortedWith(compareBy({ it.at }, { it.turn }))
        } else {
            merged
        }
    }
}
