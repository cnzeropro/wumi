package org.zero.wumi.sync.realcloud

import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.zero.wumi.sync.backend.WebDavBackend

/**
 * 真云剧本测试（Task 9 C，可选启用）：对真实 WebDAV 服务器（坚果云）运行
 * [CloudScenarios] 的六条剧本。凭据只从环境变量读取，缺失时整类 Assume 跳过——常规全量
 * 不受影响；由控制者验收时带凭据执行（运行方式见 `.superpowers/sdd/task-9-report.md`）。
 *
 * 环境变量：
 * - `WUMI_REAL_DAV_URL`：服务根（如 `https://dav.jianguoyun.com/dav`）
 * - `WUMI_REAL_DAV_USER` / `WUMI_REAL_DAV_PASS`：Basic Auth 账号与应用密码
 * - `WUMI_REAL_DAV_BASE`（可选）：隔离目录，默认 `/wumi/realcheck-<随机>`——坚果云不允许
 *   删除 `/dav/` 下的顶层目录（403），故隔离目录放在既有顶层目录 `/wumi` 之下、可整体删除；
 *   每条剧本再往下各占一个子目录（仓库 = `<base>/<子目录>/wumi/`），互不污染。
 *
 * 每条剧本在 system-out 里输出一行可读结论；`@After` 用 [RealDavCleanup] 递归清空 `<base>`
 * 并断言其已 404。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RealCloudScenariosTest {

    private var url = ""
    private var user = ""
    private var pass = ""
    private var base = ""

    @Before
    fun setup() {
        url = System.getenv("WUMI_REAL_DAV_URL") ?: ""
        user = System.getenv("WUMI_REAL_DAV_USER") ?: ""
        pass = System.getenv("WUMI_REAL_DAV_PASS") ?: ""
        base = System.getenv("WUMI_REAL_DAV_BASE") ?: "/wumi/realcheck-" + randomHex8()
        Assume.assumeTrue(
            "real cloud credentials not provided: set WUMI_REAL_DAV_URL / WUMI_REAL_DAV_USER / WUMI_REAL_DAV_PASS",
            url.isNotBlank() && user.isNotBlank() && pass.isNotBlank(),
        )
    }

    @After
    fun cleanup() {
        if (url.isBlank() || user.isBlank() || pass.isBlank()) return // Assume 跳过的运行无清理义务
        val report = runBlocking { RealDavCleanup.wipe(url, user, pass, base) }
        check(report.baseGone) {
            "real cloud cleanup failed: PROPFIND $base still returns content after wipe " +
                "(deleted ${report.deletedFiles} files, ${report.deletedDirs} dirs)"
        }
    }

    /**
     * 每条剧本独立子目录 + 逐级 MKCOL 父目录（已存在视为成功）；仓库即 `<base>/<sub>/wumi/`。
     * [sub] 的首尾斜杠一律剥掉再拼接：OkHttp 原样保留路径里的空段，坚果云对含 `//` 的路径
     * 回 400 IllegalArgument「the nustore path is not valid」（真云实测）。
     */
    private suspend fun newEnv(sub: String): CloudEnv {
        val dir = "$base/${sub.trim('/')}"
        ensureRemoteDirs(backend(url), dir)
        return CloudEnv(backend("$url$dir"))
    }

    /**
     * 剧本用后端：生产 [WebDavBackend] + 与生产等价超时的独立客户端。环境变量
     * `WUMI_REAL_DAV_DEBUG=1` 时追加请求级日志（每个响应一行，≥400 附响应体与请求条件头）——
     * 真云排障用：只打印路径与状态，不打印任何凭据。
     */
    private fun backend(baseUrl: String): WebDavBackend {
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
        if (System.getenv("WUMI_REAL_DAV_DEBUG") == "1") {
            builder.addInterceptor { chain ->
                val req = chain.request()
                val resp = chain.proceed(req)
                val cond = req.header("If-Match") ?: req.header("If-None-Match")?.let { "If-None-Match=$it" } ?: ""
                val line = "DAV ${resp.code} ${req.method} ${req.url.encodedPath} $cond len=${req.body?.contentLength() ?: -1}"
                println(
                    if (resp.code >= 400) {
                        "$line BODY=${runCatching { resp.peekBody(500).string() }.getOrDefault("?")}"
                    } else {
                        line
                    },
                )
                resp
            }
        }
        return WebDavBackend(baseUrl, user, pass, builder.build())
    }

    @Test
    fun r1_first_init_and_second_device_join() = runTest(timeout = 300.seconds) {
        val out = scenarioR1(newEnv("/r1"))
        assertEquals("A 应见全部 4 笔", 4, out.aTxCount)
        assertEquals("B 应见全部 4 笔", 4, out.bTxCount)
        assertEquals("两台均已注册", 2, out.devicesRegistered)
        assertTrue("outboxes 清空", out.outboxesEmpty)
        assertTrue("行集一致", out.rowIdsEqual)
    }

    @Test
    fun r2_concurrent_first_init_blind_write() = runTest(timeout = 300.seconds) {
        val out = scenarioR2(newEnv("/r2"))
        // createOnlyPut 只记录实际结果（Ok=覆盖型 / Conflict=规范），不断言——这正是本剧本要回答的问题
        assertEquals("全新设备看到 A 与 B 的全部记录", out.expectedTxCount, out.cTxCount)
        assertEquals("全新设备看到双方账户", 2, out.cAccountCount)
        assertTrue("C 见 A 的数据", out.cSeesA)
        assertTrue("C 见 B 的数据", out.cSeesB)
    }

    @Test
    fun r3_compaction_via_12_sessions() = runTest(timeout = 600.seconds) {
        val out = scenarioR3(newEnv("/r3"))
        assertEquals("全部会话成功", 12, out.sessionsOk)
        // 压实条件是分片数超过 KEEP_SHARDS：第 11 片登记后立即压实（PUT 不回 ETag 的服务器上
        // 压实自带 GET 取 etag——v0.3 沿用写回 etag 的做法在坚果云上从未成功），第 12 个会话再登记 1 片
        assertEquals("跨过阈值的那次会话即压实：清单分片清零", 0, out.shardsAtThresholdCrossing)
        assertEquals("其后一次登记留下 1 片", 1, out.shardsAfter)
        assertEquals("清单只剩一个快照", 1, out.snapshotsAfter)
        assertEquals("全新设备经快照与余片看到全部 12 笔", 12, out.freshDeviceTxCount)
    }

    @Test
    fun r4_stale_etag_cas_conflict_retry() = runTest(timeout = 300.seconds) {
        val out = scenarioR4(newEnv("/r4"))
        assertTrue("冲突确实被注入", out.conflictInjected)
        assertTrue("A 见 B 的记录", out.aHasB)
        assertTrue("B 见 A 的记录", out.bHasA)
        assertTrue("outboxes 清空", out.outboxesEmpty)
    }

    @Test
    fun r5_per_method_date_sampling() = runTest(timeout = 120.seconds) {
        // 只采样观测（结论行进 system-out）；断言仅守底：四种方法都被采样
        val out = scenarioR5(newEnv("/r5"))
        assertEquals(listOf("mkdir", "put", "get", "list"), out.samples.map { it.method })
    }

    @Test
    fun r6_protocol_probes() = runTest(timeout = 120.seconds) {
        val out = scenarioR6(newEnv("/r6"))
        assertEquals("过期 ETag 写须得 Conflict（If-Match 比对交换语义）", "Conflict", out.staleEtagPut)
        assertEquals("当前 ETag 写须得 Ok", "Ok", out.currentEtagPut)
        // createOnlyOnExisting 只记录实际结果（引擎不依赖 create-only 语义，见 v0.4 设计 §1.1）
    }

    private fun randomHex8(): String =
        String.format(Locale.ROOT, "%08x", SecureRandom().nextLong() and 0xFFFFFFFFL)
}
