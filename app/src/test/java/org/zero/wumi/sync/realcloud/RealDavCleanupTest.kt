package org.zero.wumi.sync.realcloud

import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [RealDavCleanup] 的离线验证（Task 9 C）：MockWebServer 配 canned 响应，钉住
 * 「递归 PROPFIND + 深度优先 DELETE + 最终 404 确认」的请求形态与 multistatus 解析
 * （XML 样式参照 WebDavBackendTest：小写 `d:` 前缀、href 路径形式——坚果云实测形态；
 * KXmlParser 由 Robolectric 沙箱提供，同 WebDavBackendTest）。真实删除行为只有对
 * 真实服务器才能验证（由控制者执行）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RealDavCleanupTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun wipe_deletes_tree_depth_first_and_verifies_404() = runTest {
        // 布置 /dav/wumi/realcheck-x：自身 + file1.enc + sub/（sub 内含 file2.enc）
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus(listOf(SELF, FILE1, SUBDIR))).setHeader("Content-Type", "application/xml; charset=utf-8"))
        server.enqueue(MockResponse().setResponseCode(204)) // DELETE file1
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus(listOf(SUBDIR, FILE2)))) // PROPFIND sub
        server.enqueue(MockResponse().setResponseCode(204)) // DELETE file2
        server.enqueue(MockResponse().setResponseCode(204)) // DELETE sub
        server.enqueue(MockResponse().setResponseCode(204)) // DELETE base
        server.enqueue(MockResponse().setResponseCode(404)) // 最终 PROPFIND 确认

        val report = RealDavCleanup.wipe(server.url("/dav").toString(), "user", "pass", "/wumi/realcheck-x")

        assertEquals(2, report.deletedFiles)
        assertEquals("sub + base 自身", 2, report.deletedDirs)
        assertTrue(report.baseGone)

        // 请求形态：PROPFIND(Depth:1) → DELETE 文件 → PROPFIND 子目录 → DELETE 文件 → DELETE 目录 → DELETE base → PROPFIND 确认
        val reqs = List(7) { server.takeRequest() }
        assertEquals(listOf("PROPFIND", "DELETE", "PROPFIND", "DELETE", "DELETE", "DELETE", "PROPFIND"), reqs.map { it.method })
        assertEquals("/dav/wumi/realcheck-x", reqs[0].path)
        assertEquals("/dav/wumi/realcheck-x/file1.enc", reqs[1].path)
        assertEquals("集合子项的 href 带尾 /，解析后的 URL 保持该形式", "/dav/wumi/realcheck-x/sub/", reqs[2].path)
        assertEquals("/dav/wumi/realcheck-x/sub/file2.enc", reqs[3].path)
        assertEquals("/dav/wumi/realcheck-x/sub/", reqs[4].path)
        assertEquals("/dav/wumi/realcheck-x", reqs[5].path)
        assertEquals("/dav/wumi/realcheck-x", reqs[6].path)
        assertEquals("1", reqs[0].getHeader("Depth"))
        assertEquals("1", reqs[2].getHeader("Depth"))
        assertEquals("1", reqs[6].getHeader("Depth"))
        assertEquals(
            "Basic " + Base64.getEncoder().encodeToString("user:pass".toByteArray()),
            reqs[0].getHeader("Authorization"),
        )
        assertTrue("PROPFIND 请求体请求 resourcetype", reqs[0].body.readUtf8().contains("resourcetype"))
    }

    @Test
    fun wipe_on_absent_base_reports_already_gone() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        val report = RealDavCleanup.wipe(server.url("/dav").toString(), "user", "pass", "/wumi/realcheck-x")
        assertEquals(0, report.deletedFiles)
        assertEquals(0, report.deletedDirs)
        assertTrue(report.baseGone)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun unexpected_delete_status_throws_with_status_and_path() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(multistatus(listOf(SELF, FILE1)))
                .setHeader("Content-Type", "application/xml; charset=utf-8"),
        )
        server.enqueue(MockResponse().setResponseCode(403)) // DELETE 被拒（如顶层目录限制）

        val error = runCatching {
            RealDavCleanup.wipe(server.url("/dav").toString(), "user", "pass", "/wumi/realcheck-x")
        }.exceptionOrNull()
        assertTrue("expect IOException but was $error", error is IOException)
        val message = error!!.message ?: ""
        assertTrue("message should carry status: $message", message.contains("403"))
        assertTrue("message should carry path: $message", message.contains("file1.enc"))
    }

    private companion object {
        const val SELF = "/dav/wumi/realcheck-x/"
        const val FILE1 = "/dav/wumi/realcheck-x/file1.enc"
        const val SUBDIR = "/dav/wumi/realcheck-x/sub/"
        const val FILE2 = "/dav/wumi/realcheck-x/sub/file2.enc"

        /** 207 multistatus：小写 `d:` 前缀 + 路径形式 href（坚果云实测形态）；集合条目带 resourcetype/collection。 */
        fun multistatus(entries: List<String>): String = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<d:multistatus xmlns:d="DAV:">""")
            for (href in entries) {
                append("""<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>""")
                if (href.endsWith("/")) append("""<d:collection/>""")
                append("""</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>""")
            }
            append("""</d:multistatus>""")
        }
    }
}
