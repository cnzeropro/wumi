package org.zero.wumi.data.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CurrencyEntity
import org.zero.wumi.data.local.entity.SettingEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.di.KEY_LAST_SYNC_AT
import org.zero.wumi.di.KEY_SYNC_DAV_PASS
import org.zero.wumi.sync.crypto.AndroidPassStore
import org.zero.wumi.sync.engine.KEY_ABANDONED_FILES
import org.zero.wumi.sync.engine.KEY_CONSUMED_SHARDS
import org.zero.wumi.sync.engine.KEY_PUSH_SEQ
import org.zero.wumi.sync.engine.KEY_RECONCILE_PENDING
import org.zero.wumi.sync.engine.KEY_SEEN_SNAPSHOTS
import org.zero.wumi.sync.engine.KEY_UNREADABLE_FAILURES
import org.zero.wumi.time.KEY_CLOCK_OFFSET_MS
import org.zero.wumi.time.KEY_NOW_FLOOR_MS
import org.zero.wumi.time.NowProvider
import org.zero.wumi.util.uuid7
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupManagerTest {
    private lateinit var db: WumiDatabase
    private lateinit var dir: File
    private lateinit var mgr: BackupManager
    private val dev = "dev-test"

    @Before
    fun setup() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, WumiDatabase::class.java).allowMainThreadQueries().build()
        dir = File(ctx.filesDir, "backups").apply { mkdirs() }
        mgr = BackupManager(db, dir, dev)
    }

    @After
    fun teardown() {
        db.close()
        dir.deleteRecursively()
    }

    @Test
    fun backup_creates_valid_json_no_tmp_left() = runTest {
        db.accountDao().upsert(
            AccountEntity(
                id = uuid7(), name = "现金", emoji = "💵", currency = "CNY",
                initialBalanceMinor = 500, type = AccountType.CASH,
                createdAt = 1L, updatedAt = 1L, deviceId = dev,
            ),
        )
        val f = mgr.backupNow()
        assertTrue(f.exists())
        assertTrue(f.name.startsWith("wumi-backup-"))
        assertTrue(f.name.endsWith(".json"))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })   // 原子 rename 完成
        val text = f.readText()
        assertTrue(text.contains("accounts"))
        assertTrue(text.contains("现金"))
    }

    @Test
    fun rotate_keeps_seven() = runTest {
        repeat(10) { i -> File(dir, "wumi-backup-2026010${i}-000000.json").writeText("{}") }
        mgr.rotate()
        assertEquals(7, dir.listFiles()!!.size)
        assertFalse(File(dir, "wumi-backup-20260100-000000.json").exists())  // 最旧的被删
    }

    @Test
    fun restore_recovers_full_state() = runTest {
        db.accountDao().upsert(
            AccountEntity(
                id = uuid7(), name = "恢复我", emoji = "💵", currency = "CNY",
                initialBalanceMinor = 0, type = AccountType.CASH,
                createdAt = 1L, updatedAt = 1L, deviceId = dev,
            ),
        )
        val f = mgr.backupNow()
        db.clearAllTables()
        assertEquals(0, db.accountDao().observeAll().first().size)
        mgr.restoreFrom(f)
        assertEquals(1, db.accountDao().observeAll().first().size)
        assertEquals("恢复我", db.accountDao().observeAll().first()[0].name)
    }

    @Test
    fun backup_v2_contains_currencies_and_restore_seeds_back() = runTest {
        // 造 1 币种 + 1 账户 → backupNow → clearAllTables → restoreFrom
        db.currencyDao().upsertAll(
            listOf(
                CurrencyEntity(
                    code = "USD", name = "美元", symbol = "$", decimals = 2, rateToBase = "7.12",
                    rateUpdatedAt = 1L, id = uuid7(), createdAt = 1L, updatedAt = 1L, deviceId = dev,
                ),
            ),
        )
        db.accountDao().upsert(
            AccountEntity(
                id = uuid7(), name = "现金", emoji = "💵", currency = "USD",
                initialBalanceMinor = 0, type = AccountType.CASH,
                createdAt = 1L, updatedAt = 1L, deviceId = dev,
            ),
        )
        val f = mgr.backupNow()
        assertTrue(f.readText().contains("currencies"))   // v2 文件含币种表
        db.clearAllTables()
        assertEquals(0, db.currencyDao().observeAll().first().size)
        mgr.restoreFrom(f)
        // 恢复后 currencies 表由 restore 从文件写回（非空）
        val restored = db.currencyDao().observeAll().first()
        assertEquals(1, restored.size)
        assertEquals("USD", restored[0].code)
        assertEquals("7.12", restored[0].rateToBase)
    }

    @Test
    fun restore_all_tombstone_currencies_not_reseeded() = runTest {
        // 唯一币种已软删（墓碑）的库 → 备份 v2 → restore：活行 0 但全表 COUNT > 0，
        // 兜底种子不触发（与 WumiDbCallback 的含墓碑 COUNT 口径一致，T1 审查遗留 2b——
        // 旧实现按 observeAll()（滤墓碑）判空，会把用户删光的币种种回 21 条）
        val now = 1L
        db.currencyDao().upsertAll(
            listOf(
                CurrencyEntity("USD", "美元", "$", 2, "7.12", now, uuid7(now), now, now, deletedAt = now, deviceId = dev),
            ),
        )
        val f = mgr.backupNow()
        db.clearAllTables()
        assertTrue(db.currencyDao().allForBackup().isEmpty())
        mgr.restoreFrom(f)
        // 墓碑随备份恢复（全表 1 行），且不再种回默认币种：活行仍为 0
        assertEquals(1, db.currencyDao().allForBackup().size)
        assertTrue(db.currencyDao().observeAll().first().isEmpty())
    }

    @Test
    fun restore_v1_legacy_file_still_works() = runTest {
        // 手工构造无 currencies 字段的 JSON（formatVersion=1 形态）→ restoreFrom 不抛，
        // 且清库后汇率表由 DefaultFx 缺省种子兜底为非空（v1 文件无币种数据）
        val legacy = """
            {
              "formatVersion": 1,
              "exportedAt": "2026-01-01T00:00:00",
              "accounts": [],
              "categories": [],
              "transactions": [],
              "settings": []
            }
        """.trimIndent()
        val f = File(dir, "wumi-backup-legacy-v1.json").apply { writeText(legacy) }
        mgr.restoreFrom(f)
        assertEquals(21, db.currencyDao().observeAll().first().size)   // DefaultFx 全量种子
    }

    @Test
    fun restore_seeds_fallback_currencies_with_now_provider_clock() = runTest {
        // Task 9 B5：兜底种子的时间戳改走 NowProvider（与 DefaultFx.defs 其它调用点一致）——
        // 注入 +1h 偏移后，种子 rateUpdatedAt 必须落在拨后的钟上；旧实现取系统钟会早 1h
        val clock = NowProvider()
        clock.setOffset(3_600_000, 0)
        val clockMgr = BackupManager(db, dir, dev, nowProvider = clock)
        val legacy = """
            {
              "formatVersion": 1,
              "exportedAt": "2026-01-01T00:00:00",
              "accounts": [],
              "categories": [],
              "transactions": [],
              "settings": []
            }
        """.trimIndent()
        val f = File(dir, "wumi-backup-legacy-v1-clock.json").apply { writeText(legacy) }
        val wallBefore = System.currentTimeMillis()

        clockMgr.restoreFrom(f)

        val rows = db.currencyDao().allForBackup()
        assertEquals(21, rows.size)
        val seededAt = rows.map { it.rateUpdatedAt }.toSet().single()
        assertTrue("种子时间戳应走 NowProvider（≈系统钟+1h），实际 $seededAt", seededAt >= wallBefore + 3_500_000)
    }

    @Test
    fun backup_excludes_device_local_settings() = runTest {
        // F-1：本机态键（设备身份 + 同步凭据/口令校验材料）不入备份/导出，业务键不受过滤影响
        db.settingDao().put(SettingEntity("deviceId", "dev-local-id"))
        db.settingDao().put(SettingEntity(KEY_SYNC_DAV_PASS, "dav-app-pass"))
        db.settingDao().put(SettingEntity(AndroidPassStore.KEY_SYNC_PASS_ENC, "enc-blob"))
        db.settingDao().put(SettingEntity(AndroidPassStore.KEY_PASS_SALT, "salt-b64"))
        db.settingDao().put(SettingEntity(AndroidPassStore.KEY_PASS_CHECK, "check-b64"))
        db.settingDao().put(SettingEntity("clockOffsetMs", "987654321"))   // 本机钟差（v0.4 对时），同属本机态
        db.settingDao().put(SettingEntity(KEY_NOW_FLOOR_MS, "123456789"))   // 时间源单调下限（终审 I-1），同口径
        db.settingDao().put(SettingEntity(KEY_CONSUMED_SHARDS, """["ops/0001-a-1234.json.enc"]"""))   // v0.4 进度态
        db.settingDao().put(SettingEntity(KEY_SEEN_SNAPSHOTS, """["snapshots/snap-1-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_PUSH_SEQ, "7"))
        db.settingDao().put(SettingEntity(KEY_RECONCILE_PENDING, "true"))
        db.settingDao().put(SettingEntity(KEY_UNREADABLE_FAILURES, """{"ops/0002-b-bad.json.enc":2}"""))   // v0.4 不可读文件（§4）
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["ops/0002-b-bad.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_LAST_SYNC_AT, "1700000000000"))   // 业务键（对照组）

        val text = mgr.backupNow().readText()
        // 库中无业务行，这些键名/值不应出现在备份 JSON 任何角落
        assertFalse(text.contains("\"deviceId\""))
        assertFalse(text.contains("\"syncDavPass\""))
        assertFalse(text.contains("\"syncPassEnc\""))
        assertFalse(text.contains("\"passStoreSalt\""))
        assertFalse(text.contains("\"passCheck\""))
        assertFalse(text.contains("\"clockOffsetMs\""))
        assertFalse(text.contains("\"nowFloorMs\""))
        assertFalse(text.contains("\"consumedShards\""))
        assertFalse(text.contains("\"seenSnapshots\""))
        assertFalse(text.contains("\"pushSeq\""))
        assertFalse(text.contains("\"reconcilePending\""))
        assertFalse(text.contains("\"unreadableFailures\""))
        assertFalse(text.contains("\"abandonedFiles\""))
        assertFalse(text.contains("dev-local-id"))
        assertFalse(text.contains("dav-app-pass"))
        assertFalse(text.contains("enc-blob"))
        assertFalse(text.contains("salt-b64"))
        assertFalse(text.contains("check-b64"))
        assertFalse(text.contains("987654321"))
        assertTrue(text.contains("\"$KEY_LAST_SYNC_AT\""))   // 对照组：非本机态键照常导出
    }

    @Test
    fun restore_resets_sync_consumption_progress_but_keeps_other_local_keys() = runTest {
        // v0.4：consumedShards/seenSnapshots 是「本机数据相对同步线的进度」，恢复 = 数据回滚 →
        // 进度必须归零（假进度会让他人变更永不再拉、还会带病通过压实前置）；其余本机态键保留
        db.settingDao().put(SettingEntity("deviceId", "dev-local-id"))
        db.settingDao().put(SettingEntity(KEY_CONSUMED_SHARDS, """["ops/0001-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_SEEN_SNAPSHOTS, """["snapshots/snap-1-a-1234.json.enc"]"""))
        db.settingDao().put(SettingEntity(KEY_PUSH_SEQ, "7"))
        db.settingDao().put(SettingEntity(KEY_RECONCILE_PENDING, "true"))
        db.settingDao().put(SettingEntity(KEY_CLOCK_OFFSET_MS, "987654321"))
        db.settingDao().put(SettingEntity(KEY_NOW_FLOOR_MS, "123456789"))
        db.settingDao().put(SettingEntity(KEY_UNREADABLE_FAILURES, """{"ops/0002-b-bad.json.enc":2}"""))
        db.settingDao().put(SettingEntity(KEY_ABANDONED_FILES, """["ops/0002-b-bad.json.enc"]"""))

        val f = mgr.backupNow()
        mgr.restoreFrom(f)

        assertNull(db.settingDao().get(KEY_CONSUMED_SHARDS))   // 进度归零（缺失即空集）
        assertNull(db.settingDao().get(KEY_SEEN_SNAPSHOTS))
        assertEquals("dev-local-id", db.settingDao().get("deviceId"))   // 身份/计数/义务/钟差保留
        assertEquals("7", db.settingDao().get(KEY_PUSH_SEQ))
        assertEquals("true", db.settingDao().get(KEY_RECONCILE_PENDING))
        assertEquals("987654321", db.settingDao().get(KEY_CLOCK_OFFSET_MS))
        assertEquals("单调下限保留（本机的钟，与 clockOffsetMs 同口径）", "123456789", db.settingDao().get(KEY_NOW_FLOOR_MS))
        // 不可读文件两键保留（§4：描述云端文件的可读性，与本地数据无关）
        assertEquals("""{"ops/0002-b-bad.json.enc":2}""", db.settingDao().get(KEY_UNREADABLE_FAILURES))
        assertEquals("""["ops/0002-b-bad.json.enc"]""", db.settingDao().get(KEY_ABANDONED_FILES))
    }

    @Test
    fun restore_keeps_local_identity_and_sync_settings() = runTest {
        // F-1：备份（模拟旧版本 App 全表入文件）里的他机身份/凭据不得覆盖本机现值；
        // 业务数据与业务 settings 照常恢复。设备身份自 v0.4 起只存于 SharedPreferences，
        // Room 不该出现 deviceId 键（终审 B Minor 5：恢复不再往 Room 回写兜底身份）
        db.settingDao().put(SettingEntity(KEY_SYNC_DAV_PASS, "local-dav-pass"))
        db.settingDao().put(SettingEntity(AndroidPassStore.KEY_SYNC_PASS_ENC, "local-enc"))

        val foreign = """
            {
              "formatVersion": 2,
              "exportedAt": "2026-01-01T00:00:00",
              "accounts": [
                {
                  "id": "acc-1", "name": "现金", "emoji": "💵", "currency": "CNY",
                  "initialBalanceMinor": 100, "type": 0,
                  "includeInNet": true, "sortOrder": 0,
                  "createdAt": 1, "updatedAt": 1, "deviceId": "dev-foreign"
                }
              ],
              "categories": [],
              "transactions": [],
              "settings": [
                { "key": "deviceId", "value": "dev-foreign" },
                { "key": "syncDavPass", "value": "foreign-dav-pass" },
                { "key": "syncPassEnc", "value": "foreign-enc" },
                { "key": "passStoreSalt", "value": "foreign-salt" },
                { "key": "passCheck", "value": "foreign-check" },
                { "key": "lastSyncAt", "value": "1700000000000" }
              ],
              "currencies": []
            }
        """.trimIndent()
        val f = File(dir, "wumi-backup-foreign.json").apply { writeText(foreign) }
        mgr.restoreFrom(f)

        // 本机同步配置原样保留（他机值没有进来）
        assertEquals("local-dav-pass", db.settingDao().get(KEY_SYNC_DAV_PASS))
        assertEquals("local-enc", db.settingDao().get(AndroidPassStore.KEY_SYNC_PASS_ENC))
        // 身份在 SP、Room 不该出现该键：他机的 deviceId 被滤除，本机也无残留（不再有兜底回写）
        assertNull(db.settingDao().get("deviceId"))
        // 本机原先为 null 的键保持缺失（他机的校验盐/校验值不进来）
        assertEquals(null, db.settingDao().get(AndroidPassStore.KEY_PASS_SALT))
        assertEquals(null, db.settingDao().get(AndroidPassStore.KEY_PASS_CHECK))
        // 备份里的业务数据正常恢复（账户 + 业务键）
        assertEquals(1, db.accountDao().observeAll().first().size)
        assertEquals("现金", db.accountDao().observeAll().first()[0].name)
        assertEquals("1700000000000", db.settingDao().get(KEY_LAST_SYNC_AT))
    }

    @Test
    fun restore_does_not_write_device_id_back_into_room() = runTest {
        // v0.4 语义（终审 B Minor 5）：身份已迁 SharedPreferences、Room 键已由 DatabaseModule
        // 迁移删除——恢复（即使本机 Room 原无该键、备份里带他机值）不得在 Room 复活该键
        val foreign = """
            {
              "formatVersion": 2,
              "exportedAt": "2026-01-01T00:00:00",
              "accounts": [],
              "categories": [],
              "transactions": [],
              "settings": [
                { "key": "deviceId", "value": "dev-foreign" }
              ],
              "currencies": []
            }
        """.trimIndent()
        val f = File(dir, "wumi-backup-foreign-no-local-id.json").apply { writeText(foreign) }
        mgr.restoreFrom(f)
        assertNull("Room 不出现 deviceId（他机的没进来，兜底也不写）", db.settingDao().get("deviceId"))
    }

    @Test
    fun restore_reenqueues_all_backup_rows_into_outbox() = runTest {
        // spec §1.7「恢复备份的完整语义」：outbox 随清库被清空，而已注册设备不触发
        // 「未注册即广播」——备份的全部行（四类）必须重新入队，从未上云的行才能传播
        db.accountDao().upsert(
            AccountEntity(
                id = uuid7(), name = "现金", emoji = "💵", currency = "CNY",
                initialBalanceMinor = 0, type = AccountType.CASH,
                createdAt = 1L, updatedAt = 1L, deviceId = dev,
            ),
        )
        db.categoryDao().upsert(
            CategoryEntity(
                id = "cat-1", parentId = null, type = 0, name = "餐饮", emoji = "🍜",
                sortOrder = 0, archivedAt = null, createdAt = 1, updatedAt = 1, deletedAt = null, deviceId = dev,
            ),
        )
        db.currencyDao().upsertAll(
            listOf(
                CurrencyEntity(
                    code = "USD", name = "美元", symbol = "$", decimals = 2, rateToBase = "7.12",
                    rateUpdatedAt = 1L, id = uuid7(), createdAt = 1L, updatedAt = 1L, deviceId = dev,
                ),
            ),
        )
        db.transactionDao().insert(
            TransactionEntity(
                "tx-1", TxType.EXPENSE, 100, "CNY", null, 100, "acc-seed", null, "cat-1",
                1, "午饭", createdAt = 1, updatedAt = 1, deletedAt = null, deviceId = dev,
            ),
        )
        val f = mgr.backupNow()
        db.clearAllTables()
        assertEquals(0, db.outboxDao().pending().size)

        mgr.restoreFrom(f)

        val outbox = db.outboxDao().pending()
        assertEquals("备份四类行全部入队", 4, outbox.size)
        assertEquals(
            mapOf("account" to 1, "category" to 1, "transaction" to 1, "currency" to 1),
            outbox.groupingBy { it.entityType }.eachCount(),
        )
        assertTrue("币种的 recordId 是 code", outbox.any { it.entityType == "currency" && it.recordId == "USD" })
    }
}
