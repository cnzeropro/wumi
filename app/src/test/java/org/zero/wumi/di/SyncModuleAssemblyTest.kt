package org.zero.wumi.di

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.util.Base64
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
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
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.SettingEntity

/**
 * SyncModule 装配不变式测试（终审 I-1 测试缺口）：现有池共享用例以显式 base 构造
 * WebDavBackend，不经过 SyncModule——变异实验证实「backendFactory 改为每个 backend 各自
 * defaultBaseClient()」后全量测试全绿。此处直调 DI 层的 [SyncModule.webDavBackendFactory]
 * 与 [SyncModule.baseClient]，钉住两条生产装配不变式：
 *  1. 连续 create() 得到的 backend 的连接池与基础客户端是**同一个实例**（进程级共享，
 *     每会话现场构造后端不得重建连接池/线程池）；
 *  2. 每次 create() 按当次 settings **现读**凭据（两次 create 之间改配置，各自请求携带
 *     各自的账号密码——保存即生效，不回退旧快照）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SyncModuleAssemblyTest {
    private lateinit var server: MockWebServer
    private lateinit var db: WumiDatabase
    private lateinit var base: OkHttpClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), WumiDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        base = SyncModule.baseClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    @Test
    fun factory_backends_share_base_client_pool_and_read_credentials_per_create() = runTest {
        db.settingDao().put(SettingEntity(KEY_SYNC_URL, server.url("/dav").toString()))
        db.settingDao().put(SettingEntity(KEY_SYNC_USER, "u1"))
        db.settingDao().put(SettingEntity(KEY_SYNC_DAV_PASS, "p1"))
        val factory = SyncModule.webDavBackendFactory(base, db.settingDao())
        val first = factory()

        // 两次 create 之间换账号密码：第二只 backend 必须拿到新凭据（现读不回退）
        db.settingDao().put(SettingEntity(KEY_SYNC_USER, "u2"))
        db.settingDao().put(SettingEntity(KEY_SYNC_DAV_PASS, "p2"))
        val second = factory()

        // 池共享：与基础客户端同一 connectionPool 实例（变异：不传 baseClient → 各建池 → 红）
        assertTrue("第一只 backend 复用基础客户端连接池", first.client.connectionPool === base.connectionPool)
        assertTrue("第二只 backend 复用基础客户端连接池", second.client.connectionPool === base.connectionPool)

        // 凭据按当次 settings 注入：各 backend 的请求携带各自的 Authorization
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(404))
        first.get("/wumi/manifest.json.enc")
        second.get("/wumi/manifest.json.enc")
        assertEquals(basicAuth("u1", "p1"), server.takeRequest().getHeader("Authorization"))
        assertEquals(basicAuth("u2", "p2"), server.takeRequest().getHeader("Authorization"))
    }

    private fun basicAuth(user: String, pass: String): String =
        "Basic " + Base64.getEncoder().encodeToString("$user:$pass".toByteArray())
}
