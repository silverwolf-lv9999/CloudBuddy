package cn.cloudbuddy.app.data

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import cn.cloudbuddy.app.data.net.WebDavClient
import cn.cloudbuddy.app.data.session.SessionBackup

class WebDavClientTest {

    private val server = MockWebServer()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    @Test
    fun `normalize maps dav schemes and bare hosts`() {
        assertEquals("https://dav.jianguoyun.com/dav/", WebDavClient.normalize("davs://dav.jianguoyun.com/dav/")?.toString())
        assertEquals("http://192.168.1.2:5005/", WebDavClient.normalize("dav://192.168.1.2:5005/")?.toString())
        assertEquals("https://example.com/dav/", WebDavClient.normalize("example.com/dav/")?.toString())
        assertTrue(WebDavClient.normalize("https://example.com/dav/")!!.isHttps)
        // 空串与乱码不抛异常，返回 null 由调用方给一句人话。
        assertEquals(null, WebDavClient.normalize("   "))
        assertEquals(null, WebDavClient.normalize("ht!tp://%%%"))
    }

    @Test
    fun `splitPath drops dots and empty segments`() {
        assertEquals(listOf("CloudBuddy"), WebDavClient.splitPath("/CloudBuddy/"))
        assertEquals(listOf("a", "b"), WebDavClient.splitPath("a//b"))
        // 不许写到上级目录：用户把远端目录填成 ../ 也不会越界。
        assertEquals(listOf("safe"), WebDavClient.splitPath("../safe/./"))
    }

    @Test
    fun `decodeHrefName handles encoding and trailing slash`() {
        assertEquals("备份.json", WebDavClient.decodeHrefName("/dav/CloudBuddy/%E5%A4%87%E4%BB%BD.json"))
        assertEquals("CloudBuddy", WebDavClient.decodeHrefName("/dav/CloudBuddy/"))
    }

    @Test
    fun `parsePropfind reads names sizes and dirs`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/CloudBuddy/</D:href>
                <D:propstat><D:prop>
                  <D:displayname>CloudBuddy</D:displayname>
                  <D:resourcetype><D:collection/></D:resourcetype>
                </D:prop></D:propstat>
              </D:response>
              <D:response>
                <D:href>/dav/CloudBuddy/cloudbuddy-sessions-20261202-2145.json</D:href>
                <D:propstat><D:prop>
                  <D:getcontentlength>20480</D:getcontentlength>
                  <D:getlastmodified>Wed, 02 Dec 2026 13:45:00 GMT</D:getlastmodified>
                  <D:resourcetype/>
                </D:prop></D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val files = WebDavClient.parsePropfind(xml.toByteArray())
        assertEquals(2, files.size)
        assertTrue(files[0].isDir)
        assertEquals("CloudBuddy", files[0].name)
        assertFalse(files[1].isDir)
        assertEquals("cloudbuddy-sessions-20261202-2145.json", files[1].name)
        assertEquals(20480L, files[1].size)
        assertTrue(files[1].modifiedAt > 0)
    }

    @Test
    fun `parsePropfind tolerates other namespace prefixes`() {
        val xml = """
            <?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/CloudBuddy/a.json</d:href>
                <d:propstat><d:prop><d:getcontentlength>7</d:getcontentlength></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val files = WebDavClient.parsePropfind(xml.toByteArray())
        assertEquals(1, files.size)
        assertEquals("a.json", files[0].name)
        assertEquals(7L, files[0].size)
    }

    @Test
    fun `parsePropfind returns empty on broken xml`() {
        assertTrue(WebDavClient.parsePropfind("<not-closed".toByteArray()).isEmpty())
    }

    @Test
    fun `backup file name is sortable and json`() {
        val name = WebDavClient.backupFileName(1_700_000_000_000L)
        assertTrue(name.startsWith(SessionBackup.FILE_PREFIX))
        assertTrue(name.endsWith(".json"))
        // 两个不同时刻的文件名可以按字符串排序 = 按时间排序。
        val later = WebDavClient.backupFileName(1_800_000_000_000L)
        assertTrue(later > name)
    }

    @Test
    fun `upload creates missing dir then puts file with basic auth`() {
        server.enqueue(MockResponse().setResponseCode(201))         // MKCOL
        server.enqueue(MockResponse().setResponseCode(201))         // PUT
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        val ok = client.upload("CloudBuddy", "a.json", "{}".toByteArray())
        assertTrue(ok)

        val mkcol = server.takeRequest()
        assertEquals("MKCOL", mkcol.method)
        assertEquals("/dav/CloudBuddy", mkcol.path)

        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/dav/CloudBuddy/a.json", put.path)
        assertEquals("{}", put.body.readUtf8())
        // Basic Auth：服务端按这个头放行，少了就是 401。
        assertNotNull(put.getHeader("Authorization"))
        assertTrue(put.getHeader("Authorization")!!.startsWith("Basic "))
    }

    @Test
    fun `existing dir 405 is not an error`() {
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(204))
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        assertTrue(client.upload("CloudBuddy", "a.json", "{}".toByteArray()))
    }

    @Test
    fun `upload surfaces auth failure`() {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(401))
        val client = WebDavClient(server.url("/dav/").toString(), "u", "wrong")
        val err = runCatching { client.upload("CloudBuddy", "a.json", "{}".toByteArray()) }.exceptionOrNull()
        assertTrue(err is WebDavClient.WebDavException)
        assertTrue(err!!.message!!.contains("认证失败"))
    }

    @Test
    fun `list returns empty when dir missing`() {
        server.enqueue(MockResponse().setResponseCode(404))
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        assertTrue(client.list("CloudBuddy").isEmpty())
    }

    @Test
    fun `list parses a real multistatus reply`() {
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """
                <?xml version="1.0"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/dav/CloudBuddy/x.json</D:href>
                    <D:propstat><D:prop><D:getcontentlength>3</D:getcontentlength></D:prop></D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent()
            )
        )
        val client = WebDavClient(server.url("/dav/").toString(), "u", "p")
        val files = client.list("CloudBuddy")
        assertEquals(1, files.size)
        assertEquals("x.json", files[0].name)
        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("1", req.getHeader("Depth"))
    }
}
