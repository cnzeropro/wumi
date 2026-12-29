package org.zero.wumi.di

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.dao.SettingDao
import org.zero.wumi.data.local.entity.SettingEntity

/**
 * deviceId 两阶段迁移的顺序钉住（终审 I-2 测试缺口）：变异实验证实「先删 Room 旧键、再
 * 异步 apply() 写 SP」后全量测试全绿——DeviceIdResolverTest 只测纯函数，顺序逻辑在
 * Android 依赖的 provider 里。此处直调 [DatabaseModule.deviceId] 提供者与
 * [DatabaseModule.migrateDeviceId] 测试缝：
 *  1. 端态：Room 预置旧键 + SP 空 → 调用后返回旧值、SP 已含该值、Room 旧键已删；
 *  2. SP 已有值时直接返回、不再走迁移路径；
 *  3. SP commit() 失败（假 SharedPreferences 返回 false）→ 抛既有 IllegalStateException
 *     且 **删键未被执行**（先删后写的颠倒变异在此变红；同步 commit 换异步 apply 的变异
 *     因不再抛异常同样变红）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeviceIdMigrationTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        // Robolectric 的文件系统跨用例共享：清掉上个用例留下的库文件与 SP，保证每用例独立
        ctx.getDatabasePath(DatabaseModule.DB_NAME).parentFile?.deleteRecursively()
        prefs().edit().clear().commit()
    }

    private fun prefs(): SharedPreferences = ctx.getSharedPreferences(DatabaseModule.PREFS_NAME, Context.MODE_PRIVATE)

    /** 不带 callback 的 Room 连接（与 provider 的 bootstrap 同形态），预置/核验 settings 表。 */
    private fun <T> withSettings(block: suspend (SettingDao) -> T): T {
        val db = Room.databaseBuilder(ctx, WumiDatabase::class.java, DatabaseModule.DB_NAME)
            .addMigrations(WumiDatabase.MIGRATION_1_2)
            .build()
        try {
            return runBlocking { block(db.settingDao()) }
        } finally {
            db.close()
        }
    }

    @Test
    fun provider_migrates_legacy_room_key_to_prefs_then_deletes_room_key() {
        withSettings { it.put(SettingEntity("deviceId", "legacy")) }

        assertEquals("legacy", DatabaseModule.deviceId(ctx))

        assertEquals("旧身份已同步落盘 SP", "legacy", prefs().getString("deviceId", null))
        assertNull("Room 旧键已删（身份此后只存 SP）", withSettings { it.get("deviceId") })
    }

    @Test
    fun provider_returns_prefs_value_directly_without_migration_when_already_present() {
        prefs().edit().putString("deviceId", "from-prefs").commit()
        // Room 里故意再留一个旧键：SP 命中时不得走迁移路径（若误走，返回值会被旧键顶替、
        // 且旧键被删——两个可观测信号都能抓住）
        withSettings { it.put(SettingEntity("deviceId", "legacy2")) }

        assertEquals("from-prefs", DatabaseModule.deviceId(ctx))
        assertEquals("SP 命中不走迁移：Room 旧键原样残留", "legacy2", withSettings { it.get("deviceId") })
    }

    @Test
    fun migrate_fails_fast_when_prefs_commit_fails_without_deleting_room_key() {
        val dao = CountingDeleteDao()
        dao.map["deviceId"] = "legacy"

        val error = runCatching { runBlocking { DatabaseModule.migrateDeviceId(FailingCommitPrefs(prefs()), dao) } }.exceptionOrNull()

        assertTrue("SP 落盘失败须抛既有 IllegalStateException，实际 $error", error is IllegalStateException)
        assertEquals("身份未确认落盘前不得删 Room 旧键（顺序颠倒变异在此变红）", 0, dao.deletes.size)
    }

    /** 记录 delete 调用的内存 DAO（其余语义同内存键值表）。 */
    private class CountingDeleteDao : SettingDao {
        val map = mutableMapOf<String, String>()
        val deletes = mutableListOf<String>()
        override suspend fun get(key: String): String? = map[key]
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun put(e: SettingEntity) { map[e.key] = e.value }
        override suspend fun allForBackup(): List<SettingEntity> = map.map { SettingEntity(it.key, it.value) }
        override suspend fun delete(key: String) { deletes += key }
    }

    /** commit() 恒返回 false 的假 SP（其余委托真实实现）：制造「同步落盘失败」窗口。 */
    private class FailingCommitPrefs(private val real: SharedPreferences) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
            // 链式调用 `edit().putString().commit()` 的每一步都必须留在本包装上——
            // 委托 putString 会把真实 editor 返回出去，commit 就绕过了覆写
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = this
            override fun commit(): Boolean = false
        }
    }
}
