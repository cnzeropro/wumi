package org.zero.wumi.sync.realcloud

import java.io.IOException
import java.io.StringReader
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/**
 * 真云验收后的隔离目录清理（Task 9 C）：独立 OkHttp 客户端 + Basic Auth，对 `<base>` 递归
 * PROPFIND + DELETE，结束后再 PROPFIND 确认 404。
 *
 * 为什么放隔离目录：坚果云不允许 DELETE `/dav/` 下的**顶层**目录（实测 403），所以隔离目录
 * 必须放在既有顶层目录（如 `/wumi`）之下、保证可被整体删除——[RealCloudScenariosTest] 的
 * 默认 `<base>` 即 `/wumi/realcheck-<随机>`。请求层面的异常一律带 HTTP 状态与路径（英文），
 * 便于真云排障。
 */
object RealDavCleanup {

    /** 清理报告：删除的文件数 / 目录数（含 base 自身）/ base 最终是否已不存在（PROPFIND 404）。 */
    data class Report(val deletedFiles: Int, val deletedDirs: Int, val baseGone: Boolean)

    /**
     * 递归删除 `<baseUrl><base>` 整棵目录树并验证 404。
     *
     * @param baseUrl 服务根（如 `https://dav.jianguoyun.com/dav`）
     * @param base 隔离目录的绝对路径（如 `/wumi/realcheck-ab12cd34`）
     */
    suspend fun wipe(baseUrl: String, user: String, pass: String, base: String): Report = withContext(Dispatchers.IO) {
        val auth = Credentials.basic(user, pass)
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().header("Authorization", auth).build())
            }
            .build()
        val root = (baseUrl.trimEnd('/') + base.trimEnd('/')).toHttpUrl()

        val children = propfind(client, root)
            ?: return@withContext Report(deletedFiles = 0, deletedDirs = 0, baseGone = true) // 本就不存在
        var files = 0
        var dirs = 0
        for (child in children) {
            if (child.isCollection) {
                val sub = wipeCollection(client, child.url)
                files += sub.first
                dirs += sub.second + 1
            } else {
                delete(client, child.url)
                files++
            }
        }
        delete(client, root)
        dirs++ // base 自身
        val gone = propfind(client, root) == null
        Report(deletedFiles = files, deletedDirs = dirs, baseGone = gone)
    }

    /** PROPFIND 的一个子项：解析出的绝对 URL 与是否集合（目录）。 */
    private data class Child(val url: HttpUrl, val isCollection: Boolean)

    /** 深度优先删除一个子集合（先清空内容再删自身），返回 (删除文件数, 删除子目录数)。 */
    private fun wipeCollection(client: OkHttpClient, dir: HttpUrl): Pair<Int, Int> {
        val children = propfind(client, dir) ?: return 0 to 0 // 已不存在（并发删除等），视为完成
        var files = 0
        var dirs = 0
        for (child in children) {
            if (child.isCollection) {
                val sub = wipeCollection(client, child.url)
                files += sub.first
                dirs += sub.second + 1
            } else {
                delete(client, child.url)
                files++
            }
        }
        delete(client, dir)
        return files to dirs
    }

    /** 目录不存在（404）返回 null；非 207 抛 IOException（带状态与 URL）。 */
    private fun propfind(client: OkHttpClient, url: HttpUrl): List<Child>? {
        val request = Request.Builder()
            .url(url)
            .header("Depth", "1")
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(null))
            .build()
        client.newCall(request).execute().use { response ->
            return when (response.code) {
                207 -> parseChildren(response.body?.string() ?: "", url)
                404 -> null
                else -> throw IOException("PROPFIND $url unexpected status ${response.code}")
            }
        }
    }

    private fun delete(client: OkHttpClient, url: HttpUrl) {
        client.newCall(Request.Builder().url(url).delete().build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("DELETE $url unexpected status ${response.code}")
        }
    }

    /**
     * 解析 207 multistatus 的直接子项（过滤自身条目）：命名空间感知按 localName 匹配（与
     * WebDavBackend 同法，兼容 `D:`/`d:`/无前缀）；集合判定 = resourcetype 含 collection 或
     * href 以 `/` 结尾（双口径，坚果云两类都有）。自身条目按「去尾 `/` 后字符串相等」过滤——
     * 服务器对集合自身的 href 恒带尾 `/`，与请求 URL 的书写形式未必一致。
     */
    private fun parseChildren(xml: String, self: HttpUrl): List<Child> {
        val parser = XmlPullParserFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newPullParser()
        parser.setInput(StringReader(xml))
        val children = mutableListOf<Child>()
        val selfKey = self.toString().removeSuffix("/")
        var href: String? = null
        var isCollection = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> { href = null; isCollection = false }
                    "href" -> href = readText(parser)
                    "collection" -> isCollection = true
                }
                XmlPullParser.END_TAG -> if (parser.name == "response") {
                    val resolved = href?.let {
                        self.resolve(it) ?: throw IOException("PROPFIND $self unresolvable href '$it'")
                    }
                    if (resolved != null && resolved.toString().removeSuffix("/") != selfKey) {
                        children += Child(resolved, isCollection || resolved.encodedPath.endsWith("/"))
                    }
                }
            }
            event = parser.next()
        }
        return children
    }

    /** 取当前 START_TAG 元素的文本并推进到 END_TAG；空元素返回空串。 */
    private fun readText(parser: XmlPullParser): String {
        var text = ""
        if (parser.next() == XmlPullParser.TEXT) {
            text = parser.text ?: ""
            parser.next()
        }
        return text
    }

    private val PROPFIND_BODY: String = """
        <?xml version="1.0" encoding="utf-8"?>
        <d:propfind xmlns:d="DAV:">
          <d:prop>
            <d:resourcetype/>
          </d:prop>
        </d:propfind>
    """.trimIndent()
}
