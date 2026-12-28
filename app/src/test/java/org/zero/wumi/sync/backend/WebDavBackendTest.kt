package org.zero.wumi.sync.backend

import android.app.Application
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WebDavBackend 的 MockWebServer 契约测试：请求形态（方法/头/体）与状态码映射逐项钉住。
 *
 * 用 Robolectric 跑：PROPFIND 的 XmlPullParserFactory 实现类（KXmlParser）只在 Robolectric
 * 沙箱内可用（mockable android.jar 无实现）；MockWebServer 走真实 localhost 套接字，两者兼容。
 * baseUrl 注入 `/dav` 路径前缀，同步钉住「拼接」与「list href 剥前缀」两侧行为。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebDavBackendTest {
    private lateinit var server: MockWebServer
    private lateinit var backend: WebDavBackend

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        backend = WebDavBackend(server.url("/dav").toString(), "user", "pass")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun get_200_returns_body_and_etag_with_basic_auth() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("cipher").setHeader("ETag", "\"abc\""),
        )

        val file = backend.get("/wumi/manifest.json.enc")
        assertNotNull(file)
        // ByteArray 等值须 assertArrayEquals（data class 对数组只比引用，同 InMemoryWebDavTest 踩坑）
        assertArrayEquals("cipher".toByteArray(), file!!.bytes)
        assertEquals("\"abc\"", file.etag)

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/dav/wumi/manifest.json.enc", request.path)
        assertEquals(BASIC_AUTH, request.getHeader("Authorization"))
    }

    @Test
    fun get_404_returns_null() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(backend.get("/wumi/absent.enc"))
    }

    /**
     * 用户手输的服务地址多打了斜杠（如 `https://dav.jianguoyun.com/dav//wumi/`）：OkHttp 原样保留
     * 路径里的空段，坚果云对含 `//` 的路径回 400 IllegalArgument「the nustore path is not valid」
     * （2026-12-29 真云实测——真云 harness 的一处路径拼接 bug 正是以此暴露的）。后端把请求路径里
     * 的连续斜杠折叠为单个，并顺手去掉手输地址首尾的空白。
     */
    @Test
    fun request_path_collapses_redundant_slashes_from_base_url() = runTest {
        val messy = WebDavBackend("  " + server.url("/dav//wumi/").toString() + "  ", "user", "pass")
        server.enqueue(MockResponse().setResponseCode(404))

        messy.get("/wumi/manifest.json.enc")

        assertEquals("/dav/wumi/wumi/manifest.json.enc", server.takeRequest().path)
    }

    @Test
    fun get_unexpected_status_throws_io_exception() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertThrows<IOException> { backend.get("/wumi/m.enc") }
    }

    @Test
    fun put_if_match_sends_header_and_ok_carries_new_etag() = runTest {
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"v2\""))

        val result = backend.put("/wumi/manifest.json.enc", byteArrayOf(1, 2, 3), "\"v1\"")
        assertEquals(PutResult.Ok("\"v2\""), result)

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("\"v1\"", request.getHeader("If-Match"))
        assertArrayEquals(byteArrayOf(1, 2, 3), request.body.readByteArray())

        // plain PUT（ifMatch=null）不得携带任何前置条件头
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"v3\""))
        backend.put("/wumi/manifest.json.enc", byteArrayOf(4), null)
        val plain = server.takeRequest()
        assertNull(plain.getHeader("If-Match"))
        assertNull(plain.getHeader("If-None-Match"))
    }

    @Test
    fun put_412_maps_to_conflict() = runTest {
        server.enqueue(MockResponse().setResponseCode(412))
        assertEquals(PutResult.Conflict, backend.put("/wumi/m.enc", byteArrayOf(1), "\"stale\""))
        assertEquals("\"stale\"", server.takeRequest().getHeader("If-Match"))
    }

    @Test
    fun put_create_only_sends_if_none_match_star_and_etag_falls_back() = runTest {
        // 201 且响应无 ETag 头 → Ok，etag 退化为非空本地值（服务端弱 ETag 支持的降级路径）
        server.enqueue(MockResponse().setResponseCode(201))

        val result = backend.put("/wumi/manifest.json.enc", byteArrayOf(1), SyncBackend.IF_NONE_MATCH_CREATE)
        assertTrue(result is PutResult.Ok)
        assertTrue((result as PutResult.Ok).etag.isNotEmpty())

        val request = server.takeRequest()
        assertEquals("*", request.getHeader("If-None-Match"))
        assertNull(request.getHeader("If-Match"))
    }

    @Test
    fun list_propfind_parses_mixed_prefix_xml_and_filters_self_and_dirs() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(MULTISTATUS).setHeader("Content-Type", "application/xml; charset=utf-8"),
        )

        val files = backend.list("/wumi/")
        // 自身（/dav/wumi/）与子目录占位（/dav/wumi/sub/）被过滤，path 已剥 baseUrl 路径前缀、可直接回传 get/put
        assertEquals(listOf("/wumi/manifest.json.enc", "/wumi/ops/0001.json"), files.map { it.path })
        assertEquals("\"aaa111\"", files[0].etag)
        assertEquals(128L, files[0].size)
        assertEquals("\"bbb222\"", files[1].etag)
        assertEquals(64L, files[1].size)

        val request = server.takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("/dav/wumi/", request.path)
        assertEquals("1", request.getHeader("Depth"))
        assertTrue(request.body.readUtf8().contains("getetag"))
    }

    @Test
    fun list_propfind_404_returns_empty_list() = runTest {
        // 全新账号首次配置：PROPFIND 目录不存在 → 404。契约「目录不存在 ≡ 无子项」：返回空而非抛
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(backend.list("/wumi/").isEmpty())
    }

    /**
     * 坚果云对嵌套集合的 PROPFIND 自身条目 href **不带尾斜杠**（`/dav/wumi/ops`；顶层目录则带，
     * `/dav/wumi/`——2026-12-29 真云实测）。自身过滤不能只靠「以 `/` 结尾」，须在去掉尾斜杠后
     * 与请求路径比较，否则目录自身会以伪文件混进结果，违反「仅返回直接子文件」的契约。
     */
    @Test
    fun list_filters_self_entry_whose_href_lacks_trailing_slash() = runTest {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/wumi/ops</D:href>
                <D:propstat><D:prop><D:getetag>"dir-etag"</D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
              <D:response>
                <D:href>/dav/wumi/ops/0001-abcd1234-0123456789abcdef.json.enc</D:href>
                <D:propstat><D:prop><D:getetag>"f1"</D:getetag><D:getcontentlength>64</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
            </D:multistatus>""".trimIndent()
        server.enqueue(MockResponse().setResponseCode(207).setBody(xml).setHeader("Content-Type", "application/xml; charset=utf-8"))

        val files = backend.list("/wumi/ops")

        assertEquals(listOf("/wumi/ops/0001-abcd1234-0123456789abcdef.json.enc"), files.map { it.path })
    }

    @Test
    fun list_non_207_throws_io_exception() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        assertThrows<IOException> { backend.list("/wumi/") }
    }

    // ---- Date 头对时采样（v0.4 Task 4）----

    @Test
    fun successful_response_records_date_header_as_last_server_time() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("cipher").setHeader("Date", "Wed, 01 Jan 2025 00:00:00 GMT"),
        )

        assertNull(backend.lastServerTimeMs) // 尚未收到任何响应
        backend.get("/wumi/manifest.json.enc")
        // RFC 1123（秒精度）解析为 epoch 毫秒：2025-01-01T00:00:00Z
        assertEquals(1_735_689_600_000L, backend.lastServerTimeMs)
    }

    @Test
    fun response_without_date_header_keeps_last_server_time_null() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("cipher"))
        backend.get("/wumi/manifest.json.enc")
        assertNull(backend.lastServerTimeMs)
    }

    @Test
    fun unparseable_date_header_keeps_previous_value() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("a").setHeader("Date", "Wed, 01 Jan 2025 00:00:00 GMT"))
        backend.get("/a.enc")
        server.enqueue(MockResponse().setResponseCode(200).setBody("b").setHeader("Date", "not-a-date"))
        backend.get("/b.enc")
        // 不可解析不覆盖已有样本，也不抛出（对时尽力而为）
        assertEquals(1_735_689_600_000L, backend.lastServerTimeMs)
    }

    @Test
    fun body_read_failure_keeps_last_server_time_unchanged() = runTest {
        // 采样配对第二条守卫（spec §3）：响应头已到（Date 已换新值）而读 body 抛异常时，
        // 不得留下已更新的服务器时间——否则该值会与下一个不刷新 Date 头的响应（如 404）
        // 错配新旧时刻，污染对时偏移
        server.enqueue(MockResponse().setResponseCode(200).setBody("a").setHeader("Date", "Wed, 01 Jan 2025 00:00:00 GMT"))
        backend.get("/a.enc")
        val before = backend.lastServerTimeMs
        assertEquals(1_735_689_600_000L, before)

        // 分块体中途断开：execute() 拿到响应头，bytes() 抛 IOException
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Date", "Wed, 01 Jan 2025 01:00:00 GMT")
                .setChunkedBody("cipher", 4)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        assertThrows<IOException> { backend.get("/b.enc") }
        assertEquals("响应体读取失败不更新服务器时间样本", before, backend.lastServerTimeMs)
    }

    @Test
    fun mkdir_is_idempotent_across_201_and_405() = runTest {
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(405)) // 已存在 → 正常返回不抛
        backend.mkdir("/wumi")
        backend.mkdir("/wumi")

        val first = server.takeRequest()
        assertEquals("MKCOL", first.method)
        assertEquals("/dav/wumi", first.path)
        assertEquals("MKCOL", server.takeRequest().method)
    }

    @Test
    fun default_base_client_timeouts_are_15s_connect_30s_read() {
        val client = WebDavBackend.defaultBaseClient()
        assertEquals(15_000, client.connectTimeoutMillis)
        assertEquals(30_000, client.readTimeoutMillis)
    }

    @Test
    fun backends_from_same_base_client_share_connection_pool() {
        val base = WebDavBackend.defaultBaseClient()
        val first = WebDavBackend(server.url("/dav").toString(), "user", "pass", base)
        val second = WebDavBackend(server.url("/dav").toString(), "user2", "pass2", base)
        // newBuilder 复用引用：池同一实例即全局共享，不再每实例各建连接池（M-A 配套）
        assertTrue(first.client.connectionPool === base.connectionPool)
        assertTrue(second.client.connectionPool === base.connectionPool)
    }

    @Test
    fun credentials_are_per_instance_over_shared_base_client() = runTest {
        val base = WebDavBackend.defaultBaseClient()
        server.enqueue(MockResponse().setResponseCode(200))
        server.enqueue(MockResponse().setResponseCode(200))
        WebDavBackend(server.url("/dav").toString(), "u1", "p1", base).get("/a.enc")
        WebDavBackend(server.url("/dav").toString(), "u2", "p2", base).get("/b.enc")
        // 共享 baseClient 不串凭据：各实例拦截器注入各自的 Authorization（preemptive）
        assertEquals(
            "Basic " + Base64.getEncoder().encodeToString("u1:p1".toByteArray()),
            server.takeRequest().getHeader("Authorization"),
        )
        assertEquals(
            "Basic " + Base64.getEncoder().encodeToString("u2:p2".toByteArray()),
            server.takeRequest().getHeader("Authorization"),
        )
    }

    private val BASIC_AUTH: String
        get() = "Basic " + Base64.getEncoder().encodeToString("user:pass".toByteArray())

    /** 207 假 multistatus：`D:` / `d:` / 无前缀三种命名空间写法混排 + 自身条目 + 子目录占位。 */
    private val MULTISTATUS: String
        get() = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/wumi/</D:href>
                <D:propstat>
                  <D:prop>
                    <D:resourcetype><D:collection/></D:resourcetype>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <D:response>
                <D:href>/dav/wumi/manifest.json.enc</D:href>
                <D:propstat>
                  <D:prop>
                    <D:getetag>&quot;aaa111&quot;</D:getetag>
                    <D:getcontentlength>128</D:getcontentlength>
                  </D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
              </D:response>
              <d:response xmlns:d="DAV:">
                <d:href>/dav/wumi/ops/0001.json</d:href>
                <d:propstat>
                  <d:prop>
                    <d:getetag>"bbb222"</d:getetag>
                    <d:getcontentlength>64</d:getcontentlength>
                  </d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <response xmlns="DAV:">
                <href>/dav/wumi/sub/</href>
                <propstat>
                  <prop>
                    <resourcetype><collection/></resourcetype>
                  </prop>
                  <status>HTTP/1.1 200 OK</status>
                </propstat>
              </response>
            </D:multistatus>
        """.trimIndent()

    /** JUnit4 无 assertThrows（kotlin.test 未引入），局部最小实现（同 InMemoryWebDavTest）。 */
    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return
            throw e
        }
        throw AssertionError("expected ${T::class.java.simpleName} but nothing was thrown")
    }
}
