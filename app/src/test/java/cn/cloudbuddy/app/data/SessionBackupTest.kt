package cn.cloudbuddy.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.model.ChatRole
import cn.cloudbuddy.app.data.session.StoredMessage
import cn.cloudbuddy.app.data.session.SessionBackup

class SessionBackupTest {

    private fun msg(id: String, role: ChatRole, text: String, at: Long) =
        StoredMessage(id = id, role = role, text = text, at = at)

    private fun sample() = SessionBackup.Backup(
        exportedAt = 1_700_000_000_000L,
        appVersion = "CloudBuddy 1.7.5",
        entries = listOf(
            SessionBackup.Entry(
                id = "conv-1",
                title = "(自定义) 改登录页",
                model = "p-abc/deepseek-chat",
                updatedAt = 1_700_000_001_000L,
                messages = listOf(
                    msg("m1", ChatRole.USER, "帮我看看登录页", 100),
                    msg("m2", ChatRole.ASSISTANT, "好", 200),
                ),
            )
        ),
    )

    @Test
    fun `encode then decode keeps messages and meta`() {
        val raw = SessionBackup.encode(sample())
        val back = SessionBackup.decode(raw)
        assertNotNull(back)
        assertEquals(1, back!!.entries.size)
        val e = back.entries.first()
        assertEquals("conv-1", e.id)
        assertEquals("(自定义) 改登录页", e.title)
        assertEquals("p-abc/deepseek-chat", e.model)
        assertEquals(2, back.messageCount)
        assertEquals(ChatRole.USER, e.messages[0].role)
        assertEquals("帮我看看登录页", e.messages[0].text)
    }

    @Test
    fun `format id is recognised`() {
        val raw = SessionBackup.encode(sample())
        assertTrue(SessionBackup.looksLikeBackup(raw))
        assertFalse(SessionBackup.looksLikeBackup("""{"sessions":[]}"""))
    }

    @Test
    fun `decode rejects garbage instead of throwing`() {
        assertNull(SessionBackup.decode("not json"))
        assertNull(SessionBackup.decode("""{"a":1}"""))
    }

    @Test
    fun `decode skips empty sessions and broken messages`() {
        val raw = """
            {"format":"cloudbuddy-custom-sessions","version":1,"sessions":[
              {"id":"empty","title":"x","messages":[]},
              {"id":"ok","title":"y","messages":[
                 {"i":"m1","r":"USER","t":"hi","s":"NONE","turn":0,"at":1},
                 {"i":"m2","r":"NOT_A_ROLE","t":"bad","turn":0,"at":2}
              ]}
            ]}
        """.trimIndent()
        val back = SessionBackup.decode(raw)
        assertNotNull(back)
        assertEquals(1, back!!.entries.size)
        assertEquals("ok", back.entries.first().id)
        assertEquals(1, back.entries.first().messages.size)
    }

    @Test
    fun `merge keeps local and appends unseen by time`() {
        val local = listOf(
            msg("a", ChatRole.USER, "本地提问", 200),
            msg("b", ChatRole.ASSISTANT, "本地回答", 300),
        )
        val incoming = listOf(
            msg("a", ChatRole.USER, "重复的那条", 200),
            msg("c", ChatRole.USER, "另一台设备的提问", 100),
        )
        val merged = SessionBackup.merge(local, incoming)
        assertEquals(3, merged.size)
        // 同一个 id 只留一份，且保留本地那份。
        assertEquals("本地提问", merged.first { it.id == "a" }.text)
        // 按时间排：c(100) 在 a(200) 前。
        assertEquals(listOf("c", "a", "b"), merged.map { it.id })
    }

    @Test
    fun `merge does not reorder when timestamps are missing`() {
        val local = listOf(
            msg("a", ChatRole.USER, "问", 0),
            msg("b", ChatRole.ASSISTANT, "答", 0),
        )
        val incoming = listOf(msg("c", ChatRole.USER, "旧记录", 0))
        val merged = SessionBackup.merge(local, incoming)
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
    }

    @Test
    fun `merge with empty sides is identity`() {
        val local = listOf(msg("a", ChatRole.USER, "问", 1))
        assertEquals(local, SessionBackup.merge(local, emptyList()))
        assertEquals(1, SessionBackup.merge(emptyList(), local).size)
    }
}
