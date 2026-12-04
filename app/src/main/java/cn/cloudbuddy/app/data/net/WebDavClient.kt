package cn.cloudbuddy.app.data.net

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import cn.cloudbuddy.app.data.session.SessionBackup

/**
 * 极简 WebDAV 客户端（够备份用：建目录 / 传 / 列 / 取 / 删）。
 *
 * 为什么手写而不是引 sardine-android：只需要五个方法，引一个基于旧版 OkHttp 的库
 * 进来，除了多一份依赖和一堆用不到的 API，还要处理它和我们 OkHttp 4.12 的冲突。
 * 做法照 Legado 的 `lib/webdav/WebDav.kt`（同样是 OkHttp 直接发 PROPFIND/MKCOL/PUT），
 * 协议细节按 RFC 4918：目录用 MKCOL，列目录用 PROPFIND + Depth:1 + 207 多状态 XML。
 *
 * 服务端兼容性上做了三处妥协（都是踩过的现实）：
 * 1. MKCOL 返回 405 视为「目录已存在」——不是所有服务端都回 409；
 * 2. PROPFIND 的 href 可能是绝对 URL、绝对路径，或 URL 编码过的，三种都认；
 * 3. 认证先 Basic（坚果云应用密码、Nextcloud 都是这套）。Digest 不在这里实现：
 *    真遇到只收 Digest 的服务，Basic 会明确回 401，错误信息里会写清楚。
 */
class WebDavClient(
    baseUrl: String,
    private val user: String,
    private val pass: String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // 坚果云这类服务在 301 之后会丢 PUT 的 body，跟着重定向反而更稳。
        .followRedirects(true)
        .build(),
) {

    data class RemoteFile(
        val name: String,
        val path: String,
        val size: Long,
        val modifiedAt: Long,
        val isDir: Boolean,
    )

    /** 连不上 / 认证失败 / 目录建不出来时，把机器语言翻成人话。 */
    class WebDavException(message: String) : Exception(message)

    private val root: HttpUrl = normalize(baseUrl)
        ?: throw WebDavException("地址填得不对：需要 http(s):// 或 dav(s):// 开头的完整地址")

    /**
     * 目录与文件都拼在 base 之后。
     *
     * 用 HttpUrl 的 addPathSegment 而不是字符串拼接：文件名里的空格、中文、
     * `#`、`?` 都会被正确编码，否则列出来的文件点下载就是 404。
     */
    private fun urlOf(segments: List<String>): HttpUrl {
        val builder = root.newBuilder()
        segments.filter { it.isNotBlank() }.forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    private fun request(url: HttpUrl, method: String, body: okhttp3.RequestBody? = null): Request =
        Request.Builder()
            .url(url)
            .header("Authorization", Credentials.basic(user, pass))
            .header("User-Agent", "CloudBuddy-WebDAV/1.0")
            .method(method, body)
            .build()

    /**
     * 建目录（已存在不算错）。
     *
     * 逐级建：用户把远端目录填成 `备份/CloudBuddy` 时，直接 MKCOL 最后一级会 409
     * （父目录不存在），而报「上级目录不存在」等于让用户自己先建一遍——
     * 那还要这个按钮干什么。
     */
    fun ensureDir(path: String) {
        val segments = splitPath(path)
        for (i in segments.indices) {
            val url = urlOf(segments.subList(0, i + 1))
            http.newCall(request(url, "MKCOL")).execute().use { r ->
                when (r.code) {
                    // 201 建好了；405 已经存在（部分服务端用它表示）。
                    201, 200, 405 -> Unit
                    401, 403 -> throw WebDavException(
                        "认证失败（HTTP ${r.code}）：检查账号密码，坚果云要用「应用密码」"
                    )
                    409 -> throw WebDavException("目录建不出来：${segments[i]} 的上级不允许创建，检查远端目录")
                    else -> throw WebDavException("建目录失败（HTTP ${r.code}）")
                }
            }
        }
    }

    /**
     * 上传（覆盖同名文件）。
     *
     * 返回 false 表示服务端接受了请求但没给 2xx —— 调用方据此报错，别假装成功。
     */
    fun upload(path: String, fileName: String, bytes: ByteArray, mime: String = "application/json"): Boolean {
        ensureDir(path)
        val url = urlOf(splitPath(path) + fileName)
        val body = bytes.toRequestBody(mime.toMediaType())
        http.newCall(request(url, "PUT", body)).execute().use { r ->
            if (r.isSuccessful) return true
            throw when (r.code) {
                401 -> WebDavException("认证失败（HTTP 401）：检查账号密码，坚果云要用「应用密码」")
                403 -> WebDavException("没有写入权限（HTTP 403）：这个账号不能写这个目录")
                507 -> WebDavException("网盘空间不足（HTTP 507）")
                else -> WebDavException("上传失败（HTTP ${r.code}）：${r.body?.string().orEmpty().take(200)}")
            }
        }
    }

    /** 列目录；目录不存在返回空表而不是异常（第一次备份时它就是不存在）。 */
    fun list(path: String): List<RemoteFile> {
        val url = urlOf(splitPath(path))
        val body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
        http.newCall(request(url, "PROPFIND", body).newBuilder().header("Depth", "1").build())
            .execute().use { r ->
                if (r.code == 404) return emptyList()
                if (!r.isSuccessful) throw WebDavException("列目录失败（HTTP ${r.code}）")
                val xml = r.body?.byteStream()?.readBytes() ?: return emptyList()
                return parsePropfind(xml, basePath = url.encodedPathSegments.dropLast(1).joinToString("/"))
            }
    }

    fun download(path: String, fileName: String): ByteArray {
        val url = urlOf(splitPath(path) + fileName)
        http.newCall(request(url, "GET")).execute().use { r ->
            if (!r.isSuccessful) throw WebDavException("下载失败（HTTP ${r.code}）：$fileName")
            return r.body?.bytes() ?: throw WebDavException("服务器返回了空文件")
        }
    }

    fun delete(path: String, fileName: String) {
        val url = urlOf(splitPath(path) + fileName)
        http.newCall(request(url, "DELETE")).execute().use { r ->
            // 404 当删过了，不算错。
            if (!r.isSuccessful && r.code != 404) throw WebDavException("删除失败（HTTP ${r.code}）")
        }
    }

    /** 测试连接：能列目录就算通（不写任何东西，免得在用户网盘里留测试文件）。 */
    fun test(): String {
        val files = list("")
        return "连接正常，目录里有 ${files.size} 个条目"
    }

    companion object {

        private const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop>
    <d:displayname/>
    <d:getcontentlength/>
    <d:getlastmodified/>
    <d:resourcetype/>
  </d:prop>
</d:propfind>"""

        /**
         * 把用户填的地址规整成 HttpUrl。
         *
         * `dav://` / `davs://` 是一些客户端里的写法（Legado 也认），用户从别处抄过来
         * 很常见，直接映射成 http/https 比报「协议不支持」友好。
         */
        fun normalize(raw: String): HttpUrl? {
            var s = raw.trim()
            if (s.isEmpty()) return null
            s = when {
                s.startsWith("davs://", true) -> "https://" + s.substring(7)
                s.startsWith("dav://", true) -> "http://" + s.substring(6)
                !s.contains("://") -> "https://$s"
                else -> s
            }
            return s.toHttpUrlOrNull()
        }

        /** 把 `a/b/c` 拆成路径段，顺带过滤空段与 `.`/`..`（避免写到上级目录）。 */
        fun splitPath(path: String): List<String> =
            path.split('/', '\\')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != "." && it != ".." }

        /**
         * 解析 207 Multi-Status。
         *
         * 用 DOM 而不是正则：命名空间前缀各家不一样（`D:`、`d:`、`lp1:`、无前缀都有），
         * 按 localName 找元素才稳。响应通常只有几十个条目，一次性读进内存没有压力。
         */
        fun parsePropfind(xml: ByteArray, basePath: String = ""): List<RemoteFile> {
            val doc = runCatching {
                val factory = DocumentBuilderFactory.newInstance()
                factory.isNamespaceAware = true
                // 关掉外部实体：备份文件来自用户自己的网盘，但不该为此打开 XXE 的口子。
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                factory.newDocumentBuilder().parse(ByteArrayInputStream(xml))
            }.getOrNull() ?: return emptyList()

            val responses = doc.getElementsByTagNameNS("DAV:", "response")
            val out = ArrayList<RemoteFile>()
            for (i in 0 until responses.length) {
                val resp = responses.item(i) as? Element ?: continue
                val href = childText(resp, "href") ?: continue
                val isDir = hasCollection(resp)
                val name = decodeHrefName(href)
                // 目录自身的 href 常常以 / 结尾，解出来就是它自己的名字；跳过空名。
                if (name.isBlank()) continue
                out.add(
                    RemoteFile(
                        name = name,
                        path = basePath,
                        size = childText(resp, "getcontentlength")?.toLongOrNull() ?: 0L,
                        modifiedAt = parseHttpDate(childText(resp, "getlastmodified")),
                        isDir = isDir,
                    )
                )
            }
            return out
        }

        private fun childText(parent: Element, localName: String): String? {
            val nodes = parent.getElementsByTagNameNS("DAV:", localName)
            if (nodes.length == 0) return null
            return nodes.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
        }

        private fun hasCollection(parent: Element): Boolean {
            val nodes = parent.getElementsByTagNameNS("DAV:", "collection")
            return nodes.length > 0
        }

        /** href → 最后一段文件名；解码 %20 之类，去掉结尾斜杠。 */
        fun decodeHrefName(href: String): String {
            val cleaned = href.trim().trimEnd('/')
            val last = cleaned.substringAfterLast('/')
            return runCatching { java.net.URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
        }

        private val HTTP_DATE = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)

        fun parseHttpDate(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            return runCatching { HTTP_DATE.parse(raw)?.time ?: 0L }.getOrDefault(0L)
        }

        /** 备份文件名：`cloudbuddy-sessions-20261202-2145.json`，按名字就能排序。 */
        fun backupFileName(now: Long = System.currentTimeMillis()): String {
            val fmt = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
            return SessionBackup.FILE_PREFIX + "-" + fmt.format(java.util.Date(now)) + ".json"
        }
    }
}
