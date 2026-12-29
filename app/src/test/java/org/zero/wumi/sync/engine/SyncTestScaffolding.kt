package org.zero.wumi.sync.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.encodeToString
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.OutboxEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxType
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.InMemoryWebDav
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.CryptoEngine
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.SyncEngine.Companion.ROOT
import org.zero.wumi.util.uuid7
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 引擎测试的 `runTest` 超时。
 *
 * 这些用例不做虚拟时间调度，而是真跑会话——每个会话若干次 210k 迭代 PBKDF2 的加解密，
 * 单条用例的正常耗时就有十几到几十秒真实时间。`runTest` 的默认上限是 60s，机器有负载时
 * 会被成片撞线（2026-12-29 最终回归在内存紧张时跑出 2 条超时、十余条落在 43–56s），而
 * 「超时」的表现与真实挂起无法区分，只能靠单独重跑才能分辨。显式放宽到 180s：真实挂起
 * 仍会在上限处失败，慢机器不再误报。同包的引擎测试类统一使用它。
 */
val SYNC_TEST_TIMEOUT: Duration = 180.seconds

/**
 * 引擎测试共享脚手架（Task 7）：新测试文件（UnreadableFilesTest /
 * SyncConcurrencyScenariosTest）共用的口令假存、实体工厂、业务写等价物、清单解码、
 * 本机进度态读取与可组合后端包装。task-6 复审 Minor 3 只约束「不再复制第五份」——
 * 既有四个测试文件的私有副本不回头重构，新文件一律从这里取。
 */

/** 口令假存储：绕开 Keystore 设备 API，口令直接驻内存。 */
class FakePassStore(var pass: CharArray?) : PassStore {
    override suspend fun save(password: CharArray) {
        pass = password
    }

    override suspend fun load(): CharArray? = pass

    override suspend fun clear() {
        pass = null
    }
}

/** 独立 in-memory 库（每台「设备」一个）。 */
fun newSyncTestDb(): WumiDatabase =
    Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WumiDatabase::class.java)
        .allowMainThreadQueries()
        .build()

/** 测试账户工厂（每设备一枚）。 */
fun syncTestAccount(dev: String = "dev-a", now: Long = 1L) = AccountEntity(
    uuid7(now), "现金", "💵", "CNY", 0, AccountType.CASH,
    createdAt = now, updatedAt = now, deviceId = dev,
)

/** 测试交易工厂。 */
fun syncTestTx(id: String, amountMinor: Long, accountId: String, dev: String = "dev-a", now: Long = 1L) =
    TransactionEntity(
        id, TxType.EXPENSE, amountMinor, "CNY", null, amountMinor, accountId, null, null,
        now, "午饭", createdAt = now, updatedAt = now, deletedAt = null, deviceId = dev,
    )

/**
 * 业务写等价物：实体落表 + outbox 入队（与 repo 同事务语义，测试直接串行写）；
 * 账户每设备只种一次。
 */
suspend fun seedTx(
    amountMinor: Long,
    dev: String = "dev-a",
    now: Long = 1L,
    database: WumiDatabase,
): TransactionEntity {
    val a = database.accountDao().allForBackup().firstOrNull { it.deviceId == dev }
        ?: syncTestAccount(dev, now).also {
            database.accountDao().upsert(it)
            database.outboxDao().enqueue(OutboxEntity(entityType = "account", recordId = it.id, queuedAt = now))
        }
    val t = syncTestTx(uuid7(now), amountMinor, a.id, dev, now)
    database.transactionDao().insert(t)
    database.outboxDao().enqueue(OutboxEntity(entityType = "transaction", recordId = t.id, queuedAt = now))
    return t
}

// ---- 云端读取与布置 ----

/** 指定后端上的清单解码。 */
suspend fun decodeManifestOf(dav: SyncBackend, pass: CharArray): Manifest =
    SyncJson.decodeFromString<Manifest>(String(CryptoEngine.decrypt(dav.get(MANIFEST_PATH)!!.bytes, pass), Charsets.UTF_8))

/** 指定后端上的分片解码。 */
suspend fun decodeOpsOf(dav: SyncBackend, pass: CharArray, relative: String): OpBatch =
    SyncJson.decodeFromString<OpBatch>(String(CryptoEngine.decrypt(dav.get("$ROOT/$relative")!!.bytes, pass), Charsets.UTF_8))

/** 明文 JSON → 云端密文（布置用）。 */
fun encryptForCloud(json: String, pass: CharArray): ByteArray = CryptoEngine.encrypt(json.toByteArray(Charsets.UTF_8), pass)

/**
 * 压实前置布置：直接上传 [extra] 个可解密的空批次分片并改写清单列为现存——仓库达到
 * 「现有真实片数 + extra」片，与多会话累积在引擎视角（清单计数、拉取、消费）完全等价，
 * 省去多次真实「写 + 同步」的 PBKDF2 开销。
 */
suspend fun growShardCount(backend: InMemoryWebDav, pass: CharArray, extra: Int) {
    val current = decodeManifestOf(backend, pass)
    val fillers = (1..extra).map { "ops/9${it.toString().padStart(3, '0')}-fillr0-${"a".repeat(16)}.json.enc" }
    fillers.forEach { name ->
        backend.put("$ROOT/$name", encryptForCloud(SyncJson.encodeToString(OpBatch(0, "filler", emptyList())), pass), null)
    }
    backend.put(MANIFEST_PATH, encryptForCloud(SyncJson.encodeToString(current.copy(shards = current.shards + fillers)), pass), null)
}

/** 密文尾字节翻转（GCM tag 必检出）——制造「解密失败」的坏文件。 */
suspend fun corruptCloudFile(backend: InMemoryWebDav, pass: CharArray, relative: String) {
    val broken = backend.get("$ROOT/$relative")!!.bytes.copyOf()
    broken[broken.size - 1] = (broken[broken.size - 1].toInt() xor 0x01).toByte()
    backend.put("$ROOT/$relative", broken, null)
}

// ---- 本机进度态读取（settings 直读） ----

private fun decodePaths(raw: String?): Set<String> =
    raw?.let { runCatching { SyncJson.decodeFromString<List<String>>(it) }.getOrNull()?.toSet() } ?: emptySet()

/** 已消费分片集合（settings 直读）。 */
suspend fun readConsumedOf(database: WumiDatabase): Set<String> = decodePaths(database.settingDao().get(KEY_CONSUMED_SHARDS))

/** 已应用快照集合（settings 直读）。 */
suspend fun readSeenOf(database: WumiDatabase): Set<String> = decodePaths(database.settingDao().get(KEY_SEEN_SNAPSHOTS))

/** 不可读失败计数表（settings 直读；键缺失即空表）。 */
suspend fun readUnreadableFailuresOf(database: WumiDatabase): Map<String, Int> =
    database.settingDao().get(KEY_UNREADABLE_FAILURES)
        ?.let { runCatching { SyncJson.decodeFromString<Map<String, Int>>(it) }.getOrNull() }
        ?: emptyMap()

/** 已放弃文件集合（settings 直读；键缺失即空集）。 */
suspend fun readAbandonedOf(database: WumiDatabase): Set<String> = decodePaths(database.settingDao().get(KEY_ABANDONED_FILES))

// ---- 可组合的后端包装 ----

/** manifest 的 If-Match CAS 写回前 [conflicts] 次直接返回 Conflict（不落盘）；create-only 与裸 PUT 透传。 */
class ManifestCasFlaker(private val inner: SyncBackend, private val conflicts: Int) : SyncBackend by inner {
    private var left = conflicts

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
        if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && left > 0) {
            left--
            return PutResult.Conflict
        }
        return inner.put(path, bytes, ifMatch)
    }
}

/** 模拟坚果云：PUT 成功不回 ETag（占位符 local-<时间戳>），GET 正常回真实 ETag。 */
class LocalEtagBackend(private val inner: SyncBackend) : SyncBackend by inner {
    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult =
        when (val r = inner.put(path, bytes, ifMatch)) {
            is PutResult.Ok -> PutResult.Ok("local-${System.currentTimeMillis()}")
            is PutResult.Conflict -> r
        }
}

/** 屏蔽首次 manifest GET（制造并发首初始化窗口）。 */
fun maskedFirstGet(inner: SyncBackend): SyncBackend = object : SyncBackend by inner {
    private var masked = true

    override suspend fun get(path: String): FileWithEtag? {
        if (masked && path == MANIFEST_PATH) {
            masked = false
            return null
        }
        return inner.get(path)
    }
}

/**
 * 并发首初始化插入手法：B 屏蔽首次 manifest GET（看到空仓库），首次写操作（mkdir/put）钩子里
 * 同步跑完先到者的整个会话（[inject]）；可选叠加 manifest CAS 前 [casConflicts] 次强制 Conflict。
 */
class InterleavedBackend(
    private val inner: SyncBackend,
    private val inject: (suspend () -> Unit)?,
    private val casConflicts: Int = 0,
) : SyncBackend by inner {
    private var masked = true
    private var injected = inject == null
    private var conflictsLeft = casConflicts

    override suspend fun get(path: String): FileWithEtag? {
        if (masked && path == MANIFEST_PATH) {
            masked = false
            return null
        }
        return inner.get(path)
    }

    override suspend fun mkdir(path: String) {
        injectOnce()
        inner.mkdir(path)
    }

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
        if (path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE && conflictsLeft > 0) {
            conflictsLeft--
            return PutResult.Conflict
        }
        injectOnce()
        return inner.put(path, bytes, ifMatch)
    }

    private suspend fun injectOnce() {
        if (!injected) {
            injected = true
            inject?.invoke()
        }
    }
}
