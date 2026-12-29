package org.zero.wumi.sync.backend

import java.io.IOException
import java.io.StringReader
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/**
 * WebDAV 存储后端（OkHttp 同步调用）：[SyncBackend] 的生产实现，坚果云等标准 WebDAV 服务直接接入。
 *
 * 源码无 Android 依赖（JVM 可测）：PROPFIND 的 XML 用 org.xmlpull 拉式解析（Android 内置；
 * JVM 单测在 Robolectric 沙箱内取 KXmlParser 实现）；网络阻塞经 `Dispatchers.IO` 包裹。
 *
 * - 路径拼接：规范化后的 `baseUrl + path`（path 恒以 `/` 开头；密文文件名 ASCII 安全，不做 URL 编码）。
 *   baseUrl 是设置页的自由输入，构造时去首尾空白与尾斜杠、折叠路径里的连续斜杠（坚果云对含 `//`
 *   的路径回 400，真云实测）。
 * - [list] 返回的 [RemoteFile.path] 已剥去 baseUrl 的路径前缀（如 `/dav`），可直接回传 get/put；
 *   仅返回直接子文件——自身条目与以 `/` 结尾的子目录占位被过滤（同步模型是扁平文件集，无目录遍历需求）。
 * - ETag 前提（服务器兼容性，v0.4）：清单一律 `If-Match` CAS，**GET 不回 `ETag` 头的服务器
 *   无法与之配合**——本实现以本地时间戳占位保持 [PutResult.Ok.etag] 非空契约，占位值与真实
 *   etag 不符使下一次 If-Match 必 412、3 轮耗尽 → 同步整体 Failed（是硬失败而非「尽力而为」
 *   的降级路径）。坚果云实测 GET 回真实 ETag，不受影响。
 *
 * @param baseUrl 服务根地址（可含路径，如 `https://dav.jianguoyun.com/dav`）
 * @param user Basic Auth 用户名
 * @param pass Basic Auth 密码（应用密码）
 * @param baseClient 注入的无凭据基础客户端（连接池/线程池随其共享；测试可换 base url/超时）；
 *   实例内部经 `newBuilder` 附加本实例凭据的 Basic Auth 拦截器。默认 15s 连接、30s 读取超时
 */
class WebDavBackend(
    baseUrl: String,
    user: String,
    pass: String,
    baseClient: OkHttpClient = defaultBaseClient(),
) : SyncBackend {

    /**
     * 服务根地址（已按 [normalizeBaseUrl] 规范化）：去掉首尾空白与尾斜杠、折叠路径里的连续斜杠。
     * 这个值来自设置页的自由输入，必须在这里兜住——带空白的地址会让下面的 [URI] 解析直接抛异常
     * （后端构造不出来，同步每次都失败），含 `//` 的路径则被坚果云以 400 拒绝。
     */
    private val baseUrl: String = normalizeBaseUrl(baseUrl)

    /** baseUrl 的路径前缀（如 `/dav`，裸域名则为空串）：list 的 href 剥去它得到接口约定的绝对路径。 */
    private val basePath: String = URI(this.baseUrl).path.trimEnd('/')

    /**
     * 实例客户端：`newBuilder` 复用 [baseClient] 的连接池与线程池（多账号实例不再各建池），
     * 仅追加本实例凭据的拦截器（internal 供测试断言池共享与按实例凭据）。
     */
    internal val client: OkHttpClient = baseClient.newBuilder()
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("Authorization", Credentials.basic(user, pass))
                    .build(),
            )
        }
        .build()

    /**
     * 最近一次**完整读取**的成功响应（2xx，含 207）的 `Date` 头（epoch 毫秒）：SyncEngine
     * 逐响应对时采样用（调用返回后读取、值变化时与当前时刻配对）。响应体读取抛异常时不算
     * 完整响应、不更新本值（spec §3 采样守卫）。IO 线程写、采样方读，@Volatile 保可见性。
     */
    @Volatile
    override var lastServerTimeMs: Long? = null
        private set

    override suspend fun get(path: String): FileWithEtag? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url(path)).get().build()
        exec(request) { response ->
            when (response.code) {
                200 -> FileWithEtag(response.body?.bytes() ?: ByteArray(0), response.header("ETag") ?: localEtag())
                404 -> null
                503 -> throw ServerBusyException()
                else -> throw IOException("GET $path unexpected status ${response.code}")
            }
        }
    }

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder()
                .url(url(path))
                .put(bytes.toRequestBody(OCTET_STREAM))
            when (ifMatch) {
                SyncBackend.IF_NONE_MATCH_CREATE -> builder.header("If-None-Match", "*")
                null -> Unit // plain PUT：不带任何前置条件头
                else -> builder.header("If-Match", ifMatch)
            }
            exec(builder.build()) { response ->
                when (response.code) {
                    // 200：RFC 4918 允许的带回显成功响应（T5 审查 Minor 2）
                    200, 201, 204 -> PutResult.Ok(response.header("ETag") ?: localEtag())
                    412 -> PutResult.Conflict
                    503 -> throw ServerBusyException()
                    else -> throw IOException("PUT $path unexpected status ${response.code}")
                }
            }
        }

    override suspend fun list(path: String): List<RemoteFile> = withContext(Dispatchers.IO) {
        // PROPFIND 目标是集合本身：目录语义按尾 `/` 规范化
        val dirPath = if (path.endsWith("/")) path else "$path/"
        val request = Request.Builder()
            .url(url(dirPath))
            .header("Depth", "1")
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
            .build()
        exec(request) { response ->
            when (response.code) {
                207 -> Unit
                // 目录不存在 ≡ 无子项（M-A）：全新账号首次配置探测不再假失败
                404 -> return@exec emptyList()
                503 -> throw ServerBusyException()
                else -> throw IOException("PROPFIND $dirPath unexpected status ${response.code}")
            }
            // 自身条目过滤：selfPath 与 parseMultistatus 输出同坐标系（都经 remotePath 剥 basePath），
            // 否则 basePath 非空时等值分支永不触发（T5 审查 Minor 1）
            val selfPath = remotePath(request.url.encodedPath)
            parseMultistatus(response.body?.string() ?: "", selfPath)
        }
    }

    override suspend fun mkdir(path: String) {
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url(path))
                .method("MKCOL", ByteArray(0).toRequestBody(OCTET_STREAM))
                .build()
            exec(request) { response ->
                when (response.code) {
                    201, 405 -> Unit // 405：已存在，幂等语义
                    else -> throw IOException("MKCOL $path unexpected status ${response.code}")
                }
            }
        }
    }

    /**
     * 解析 207 multistatus：命名空间感知下按 localName 匹配，天然兼容 `D:`/`d:`/无前缀写法；
     * 过滤自身条目与以 `/` 结尾的子目录占位，仅保留直接子文件。
     *
     * 自身条目的 href 带不带尾斜杠因服务器与目录层级而异——坚果云对顶层目录带（`/dav/wumi/`）、
     * 对嵌套集合不带（`/dav/wumi/ops`，2026-12-29 真云实测）——所以比较时两边都去掉尾斜杠，
     * 不能只靠「以 `/` 结尾」识别自身。
     */
    private fun parseMultistatus(xml: String, selfPath: String): List<RemoteFile> {
        val self = selfPath.trimEnd('/')
        val parser = XmlPullParserFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newPullParser()
        parser.setInput(StringReader(xml))
        val files = mutableListOf<RemoteFile>()
        var href: String? = null
        var etag = ""
        var size = 0L
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> { href = null; etag = ""; size = 0L }
                    "href" -> href = parser.readText()
                    "getetag" -> etag = parser.readText().trim()
                    "getcontentlength" -> size = parser.readText().trim().toLongOrNull() ?: 0L
                }
                XmlPullParser.END_TAG ->
                    if (parser.name == "response") {
                        val path = href?.let { remotePath(it) }
                        if (path != null && path.trimEnd('/') != self && !path.endsWith("/")) {
                            files += RemoteFile(path, etag, size)
                        }
                    }
            }
            event = parser.next()
        }
        return files
    }

    /** href → 接口约定的绝对路径：百分号解码（绝对 URL 也取其 path）+ 剥 baseUrl 路径前缀；畸形 href 按原文处理。 */
    private fun remotePath(href: String): String {
        val decoded = try {
            URI(href).path ?: href
        } catch (_: Exception) {
            href
        }
        return when {
            basePath.isEmpty() -> decoded
            decoded.startsWith("$basePath/") -> decoded.substring(basePath.length)
            else -> decoded
        }
    }

    /** 取当前 START_TAG 元素的文本并推进到 END_TAG；空元素（如 `<D:getetag/>`）返回空串。 */
    private fun XmlPullParser.readText(): String {
        var text = ""
        if (next() == XmlPullParser.TEXT) {
            text = this.text ?: ""
            next()
        }
        return text
    }

    /** 拼接完整 URL：规范化后的 baseUrl + path（path 恒以 `/` 开头）。 */
    private fun url(path: String): String = baseUrl + path

    /** 同步执行请求并按 [transform] 映射响应；网络层失败（连接/超时/DNS 等）统一包成 [IOException]。 */
    private fun <T> exec(request: Request, transform: (Response) -> T): T {
        val response = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            throw IOException("WebDAV ${request.method} ${request.url} failed", e)
        }
        return response.use {
            // 采样守卫第二条（spec §3）：必须在响应体读取成功**之后**才记录服务器时间——
            // 响应头已到而读 body 抛异常时不得留下已更新的时间样本，否则它会与下一个不
            // 刷新 Date 头的响应（如 404）错配新旧时刻，污染对时偏移
            val result = transform(it)
            recordServerTime(it)
            result
        }
    }

    /**
     * 采样成功响应（2xx，含 207）的 `Date` 头为服务器时间样本；头缺失或不可解析保持
     * 原值不变、不抛（对时尽力而为，绝不影响同步）。秒精度损失（≤1s）远小于设备间
     * 时钟漂移，可忽略。
     */
    private fun recordServerTime(response: Response) {
        if (!response.isSuccessful) return
        val date = response.header("Date") ?: return
        val serverMs = try {
            ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: Exception) {
            return
        }
        lastServerTimeMs = serverMs
    }

    companion object {
        /** PROPFIND 请求体：仅请求 getetag 与 getcontentlength（最小化流量）。 */
        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:getetag/>
                <d:getcontentlength/>
              </d:prop>
            </d:propfind>
        """.trimIndent()

        private val XML_MEDIA_TYPE = "application/xml".toMediaType()

        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        /** 服务端不回 ETag 头时的退化 ETag（本地时间戳）。 */
        private fun localEtag(): String = "local-${System.currentTimeMillis()}"

        /**
         * 规范化用户输入的服务根地址：去首尾空白与尾斜杠，并把路径里的连续斜杠折叠为单个
         * （方案与主机部分不动）。OkHttp 会原样保留路径里的空段，而坚果云对含 `//` 的路径回
         * 400 IllegalArgument「the nustore path is not valid」（2026-12-29 真云实测）。
         * internal：设置页「换仓库判定」也按规范化后的地址比较（终审 A Minor 5——仅尾斜杠
         * 或 `//` 写法不同是同一仓库，按原文串比较会误清进度并全量重拉）。
         */
        internal fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            val schemeEnd = trimmed.indexOf("://") + 3
            if (schemeEnd < 3) return trimmed // 无方案头：畸形地址交给上层按既有方式报错，不在此猜
            return trimmed.substring(0, schemeEnd) + trimmed.substring(schemeEnd).replace("/{2,}".toRegex(), "/")
        }

        /**
         * 无凭据基础客户端：15s 连接 / 30s 读取超时。DI 单例提供（SyncModule），多账号
         * backend 实例经 `newBuilder` 派生——连接池全局共享，凭据按实例追加。
         */
        internal fun defaultBaseClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
    }
}
