package org.zero.wumi.sync.realcloud

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.security.SecureRandom
import java.util.Locale
import org.zero.wumi.data.local.WumiDatabase
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.repo.AccountRepository
import org.zero.wumi.data.repo.TransactionRepository
import org.zero.wumi.sync.backend.FileWithEtag
import org.zero.wumi.sync.backend.PutResult
import org.zero.wumi.sync.backend.SyncBackend
import org.zero.wumi.sync.crypto.PassStore
import org.zero.wumi.sync.engine.FakePassStore
import org.zero.wumi.sync.engine.SyncEngine
import org.zero.wumi.sync.engine.SyncEngine.Companion.KEEP_SHARDS
import org.zero.wumi.sync.engine.SyncEngine.Companion.MANIFEST_PATH
import org.zero.wumi.sync.engine.decodeManifestOf

/**
 * 真云剧本本体（Task 9 C）：与后端实现完全无关——同一套剧本既能对 [org.zero.wumi.sync.backend.InMemoryWebDav]
 * 离线跑（[CloudScenariosHarnessTest]，常规全量保底），也能对真实 WebDAV 服务器跑
 * （[RealCloudScenariosTest]，凭据由环境变量注入、由控制者验收时执行）。
 *
 * 引擎、Room 库、Repository、口令存根全部用真实实现；交错与观测经可组合的后端包装注入
 * （首 GET 掩蔽 / CAS 冲突注入 / create-only 结果捕获）。每条剧本用 [println] 输出一行
 * 可读结论（剧本名 + 关键观测值），便于在测试报告的 system-out 里直接读。
 */

/**
 * 剧本运行环境：一个云端后端实例 = 一个同步仓库 + 共享口令。
 * 口令是测试常量（非任何真实秘密）——真云运行时它只加密隔离目录里的测试数据。
 */
class CloudEnv(
    val backend: SyncBackend,
    val pass: CharArray = "realcloud-harness-pass".toCharArray(),
) {
    val passStore: PassStore = FakePassStore(pass)
}

/** 逐级 MKCOL 建目录（含自身）：mkdir 契约幂等（已存在 201/405 均成功）；父目录缺失时 MKCOL 会 409，故逐级。 */
suspend fun ensureRemoteDirs(backend: SyncBackend, absolutePath: String) {
    var acc = ""
    for (segment in absolutePath.trim('/').split('/')) {
        if (segment.isEmpty()) continue
        acc = "$acc/$segment"
        backend.mkdir(acc)
    }
}

/** 剧本里的「一台设备」：独立 Room 库 + 生产形态引擎（settings 装配）+ 真实 Repository 路径。 */
private class CloudDevice(
    val db: WumiDatabase,
    val deviceId: String,
    env: CloudEnv,
    wrap: (SyncBackend) -> SyncBackend,
) {
    val engine = SyncEngine(db, { wrap(env.backend) }, env.passStore, deviceId, settings = db.settingDao())
    private val accounts = AccountRepository(db, deviceId)
    private val txs = TransactionRepository(db, db.transactionDao(), db.outboxDao(), deviceId)

    /** 懒建的本机账户（经真实仓库路径，造数与 outbox 入队同事务）。 */
    private var accountId: String? = null

    private suspend fun ensureAccount(): String =
        accountId ?: run {
            accounts.save(null, "现金-$deviceId", "💵", "CNY", 0, AccountType.CASH)
            db.accountDao().allForBackup().single { it.deviceId == deviceId }.id
        }.also { accountId = it }

    /** 经真实仓库记一笔支出，返回交易 id。 */
    suspend fun addExpense(amountMinor: Long, note: String): String =
        txs.addExpense(amountMinor, "CNY", ensureAccount(), null, System.currentTimeMillis(), note)

    /** 经真实仓库记一笔收入，返回交易 id。 */
    suspend fun addIncome(amountMinor: Long, note: String): String =
        txs.addIncome(amountMinor, "CNY", ensureAccount(), null, System.currentTimeMillis(), note)

    suspend fun txIds(): Set<String> = db.transactionDao().allForBackup().map { it.id }.toSet()

    suspend fun txCount(): Int = db.transactionDao().allForBackup().size

    suspend fun accountCount(): Int = db.accountDao().allForBackup().size

    suspend fun outboxEmpty(): Boolean = db.outboxDao().pending().isEmpty()

    fun close() = db.close()
}

/** 建一台剧本设备（独立 in-memory 库；[wrap] 供交错注入，包装后端委托真实后端）。 */
private fun device(deviceId: String, env: CloudEnv, wrap: (SyncBackend) -> SyncBackend = { it }): CloudDevice =
    CloudDevice(
        Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), WumiDatabase::class.java)
            .allowMainThreadQueries()
            .build(),
        deviceId,
        env,
        wrap,
    )

private fun randomHex8(): String =
    String.format(Locale.ROOT, "%08x", SecureRandom().nextLong() and 0xFFFFFFFFL)

private fun resultLabel(r: SyncEngine.SyncResult?): String = r?.let { it::class.simpleName } ?: "n/a"

// ---- R1：首台初始化 + 第二台带数据接入（广播）→ 双向互见 ----

/** R1 观测结果。 */
data class R1Outcome(
    val sessions: String,
    val aTxCount: Int,
    val bTxCount: Int,
    val devicesRegistered: Int,
    val outboxesEmpty: Boolean,
    val rowIdsEqual: Boolean,
    val summary: String,
)

/** R1：A 首初始化 → B 带自有数据接入（应用 A 快照 + 未注册即广播 + 推自己）→ A 拉齐 B。 */
suspend fun scenarioR1(env: CloudEnv): R1Outcome {
    val a = device("r1-dev-a", env)
    val b = device("r1-dev-b", env)
    try {
        a.addExpense(1_200, "r1-a-1")
        a.addExpense(3_400, "r1-a-2")
        b.addExpense(5_600, "r1-b-1")
        b.addIncome(7_800, "r1-b-2")

        val s1 = a.engine.sync()
        val s2 = b.engine.sync()
        val s3 = a.engine.sync()

        val aIds = a.txIds()
        val bIds = b.txIds()
        val manifest = decodeManifestOf(env.backend, env.pass)
        val sessions = "A=${resultLabel(s1)}/B=${resultLabel(s2)}/A=${resultLabel(s3)}"
        val out = R1Outcome(
            sessions = sessions,
            aTxCount = a.txCount(),
            bTxCount = b.txCount(),
            devicesRegistered = manifest.devices.size,
            outboxesEmpty = a.outboxEmpty() && b.outboxEmpty(),
            rowIdsEqual = aIds == bIds,
            summary = "R1 first-init+join+broadcast: sessions=$sessions, aTx=${a.txCount()}, bTx=${b.txCount()}, " +
                "devices=${manifest.devices.size}, outboxesEmpty=${a.outboxEmpty() && b.outboxEmpty()}, rowIdsEqual=${aIds == bIds}",
        )
        println(out.summary)
        return out
    } finally {
        a.close()
        b.close()
    }
}

// ---- R2：覆盖型并发首初始化（A 完整收工后 B 在「清单不存在」观察下盲写）→ 对账 ----

/** B 视角制造并发首初始化窗口：掩蔽首次 manifest GET（看到空仓库），并捕获 create-only 写的真实结果。 */
private class BlindWriteProbe(private val inner: SyncBackend) : SyncBackend by inner {
    private var masked = true

    /** 首次 create-only 清单写入在真实服务器上的结果（"Ok" = 照常覆盖 / "Conflict" = 规范语义）。 */
    var createOnlyResult: String? = null
        private set

    override suspend fun get(path: String): FileWithEtag? {
        if (masked && path == MANIFEST_PATH) {
            masked = false
            return null
        }
        return inner.get(path)
    }

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
        if (path == MANIFEST_PATH && ifMatch == SyncBackend.IF_NONE_MATCH_CREATE && createOnlyResult == null) {
            val result = inner.put(path, bytes, ifMatch)
            createOnlyResult = result::class.simpleName
            return result
        }
        return inner.put(path, bytes, ifMatch)
    }
}

/** R2 观测结果。 */
data class R2Outcome(
    val createOnlyPut: String,
    val bSession: String,
    val cSession: String,
    /** 应被全新设备看到的记录数 = A、B 两台记录 id 的并集大小（双方合并后各自行数互相包含，不能相加）。 */
    val expectedTxCount: Int,
    val cTxCount: Int,
    val cAccountCount: Int,
    val cSeesA: Boolean,
    val cSeesB: Boolean,
    val summary: String,
)

/** R2：A 完整收工后，B 在「清单不存在」观察下盲写（create-only）→ 引擎对账收敛，第三台双向互见。 */
suspend fun scenarioR2(env: CloudEnv): R2Outcome {
    val a = device("r2-dev-a", env)
    val probe = BlindWriteProbe(env.backend)
    val b = device("r2-dev-b", env, wrap = { probe })
    val c = device("r2-dev-c", env)
    try {
        val aTx = a.addExpense(1_100, "r2-a-1")
        a.addExpense(2_200, "r2-a-2")
        a.engine.sync() // A 完整收工（建仓、登记、义务解除）

        b.addExpense(3_300, "r2-b-1")
        val bTx = b.addIncome(4_400, "r2-b-2")
        val bSession = b.engine.sync() // 盲写 → 对账（Ok 覆盖型）或常规追加（Conflict 规范型）
        val cSession = c.engine.sync() // 全新设备验收：双方数据都要可见
        val cIds = c.txIds()
        val createOnly = probe.createOnlyResult ?: "n/a"

        val distinctTx = (a.txIds() + b.txIds()).size
        val out = R2Outcome(
            createOnlyPut = createOnly,
            bSession = resultLabel(bSession),
            cSession = resultLabel(cSession),
            expectedTxCount = distinctTx,
            cTxCount = c.txCount(),
            cAccountCount = c.accountCount(),
            cSeesA = aTx in cIds,
            cSeesB = bTx in cIds,
            summary = "R2 concurrent first-init (blind write after A finished): createOnlyPut=$createOnly " +
                "(Ok=server overwrites existing, Conflict=spec create-only), bSession=${resultLabel(bSession)}, " +
                "cSession=${resultLabel(cSession)}, cTx=${c.txCount()} (expected $distinctTx), " +
                "cAccounts=${c.accountCount()}, cSeesA=${aTx in cIds}, cSeesB=${bTx in cIds}",
        )
        println(out.summary)
        return out
    } finally {
        a.close()
        b.close()
        c.close()
    }
}

// ---- R3：12 个「改动 + 同步」会话触发压实 → 全新设备接入看到全部记录 ----

/** R3 观测结果。 */
data class R3Outcome(
    val sessionsOk: Int,
    /** 跨过阈值那一次会话（第 11 片登记后）结束时的清单分片数——压实成立即为 0。 */
    val shardsAtThresholdCrossing: Int,
    val shardsAfter: Int,
    val snapshotsAfter: Int,
    val freshDeviceTxCount: Int,
    val freshDeviceSession: String,
    val summary: String,
)

/**
 * R3：12 个「改动 + 同步」会话。压实条件是清单分片数**超过** KEEP_SHARDS=10——第 11 个会话
 * 登记第 11 片后立即压实（分片清零、只剩新快照），第 12 个会话再登记 1 片。所以终态是
 * 「阈值处清零 → 其后 1 片 + 1 个快照」，全新设备经快照与余片看到全部 12 笔。
 */
suspend fun scenarioR3(env: CloudEnv): R3Outcome {
    val a = device("r3-dev-a", env)
    val c = device("r3-dev-c", env)
    try {
        var ok = 0
        var shardsAtThreshold = -1
        val threshold = KEEP_SHARDS + 1
        repeat(threshold + 1) { i ->
            a.addExpense(100L + i, "r3-$i")
            if (a.engine.sync() is SyncEngine.SyncResult.Success) ok++
            if (i == threshold - 1) shardsAtThreshold = decodeManifestOf(env.backend, env.pass).shards.size
        }
        val manifest = decodeManifestOf(env.backend, env.pass)
        val cSession = c.engine.sync()

        val out = R3Outcome(
            sessionsOk = ok,
            shardsAtThresholdCrossing = shardsAtThreshold,
            shardsAfter = manifest.shards.size,
            snapshotsAfter = manifest.latestSnapshots.size,
            freshDeviceTxCount = c.txCount(),
            freshDeviceSession = resultLabel(cSession),
            summary = "R3 compaction via ${threshold + 1} sessions: sessionsOk=$ok/${threshold + 1}, " +
                "shardsAtThresholdCrossing=$shardsAtThreshold (0 = compacted right after shard #$threshold), " +
                "manifestShards=${manifest.shards.size}, manifestSnapshots=${manifest.latestSnapshots.size}, " +
                "freshDeviceTx=${c.txCount()} (freshDeviceSession=${resultLabel(cSession)})",
        )
        println(out.summary)
        return out
    } finally {
        a.close()
        c.close()
    }
}

// ---- R4：注入一次过期 ETag 的 CAS 冲突 → 引擎重试收敛 ----

/** 把首次清单 CAS 写的 If-Match 换成过期值：真实服务器必然 412 → Conflict，考验证重试收敛。 */
private class StaleEtagOnce(private val inner: SyncBackend) : SyncBackend by inner {
    private var injected = false

    val conflictInjected: Boolean get() = injected

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
        if (!injected && path == MANIFEST_PATH && ifMatch != null && ifMatch != SyncBackend.IF_NONE_MATCH_CREATE) {
            injected = true
            return inner.put(path, bytes, "\"wumi-stale-injected-etag\"")
        }
        return inner.put(path, bytes, ifMatch)
    }
}

/** R4 观测结果。 */
data class R4Outcome(
    val conflictInjected: Boolean,
    val bSession: String,
    val aHasB: Boolean,
    val bHasA: Boolean,
    val outboxesEmpty: Boolean,
    val summary: String,
)

/** R4：B 的首次清单登记被注入过期 ETag → 真实服务器 If-Match 拒绝 → 引擎重读重放收敛。 */
suspend fun scenarioR4(env: CloudEnv): R4Outcome {
    val a = device("r4-dev-a", env)
    val stale = StaleEtagOnce(env.backend)
    val b = device("r4-dev-b", env, wrap = { stale })
    try {
        val aTx = a.addExpense(1_500, "r4-a-1")
        a.engine.sync()
        val bTx = b.addIncome(2_600, "r4-b-1")
        val bSession = b.engine.sync()
        a.engine.sync()
        val aHasB = bTx in a.txIds()
        val bHasA = aTx in b.txIds()

        val out = R4Outcome(
            conflictInjected = stale.conflictInjected,
            bSession = resultLabel(bSession),
            aHasB = aHasB,
            bHasA = bHasA,
            outboxesEmpty = a.outboxEmpty() && b.outboxEmpty(),
            summary = "R4 stale-etag CAS conflict retry: injected=${stale.conflictInjected}, " +
                "bSession=${resultLabel(bSession)}, aHasB=$aHasB, bHasA=$bHasA, " +
                "outboxesEmpty=${a.outboxEmpty() && b.outboxEmpty()}",
        )
        println(out.summary)
        return out
    } finally {
        a.close()
        b.close()
    }
}

// ---- R5：逐方法采样（get / put / list / mkdir 各一次，观测 Date 头对时样本） ----

/** 单个方法的采样观测：[deltaMs] = 服务器时间 − 采样时本地钟（serverTime 缺失时为 null）。 */
data class MethodSample(val method: String, val serverTimePresent: Boolean, val deltaMs: Long?)

/** R5 观测结果。 */
data class R5Outcome(
    val samples: List<MethodSample>,
    val summary: String,
)

/** R5：探针目录上逐方法各调一次，记录 lastServerTimeMs 是否有值及其相对本地钟的差。 */
suspend fun scenarioR5(env: CloudEnv): R5Outcome {
    val probeDir = "/probe-r5-${randomHex8()}"
    val samples = mutableListOf<MethodSample>()

    fun sample(method: String) {
        val serverMs = env.backend.lastServerTimeMs
        samples += MethodSample(method, serverMs != null, serverMs?.let { it - System.currentTimeMillis() })
    }

    env.backend.mkdir(probeDir)
    sample("mkdir")
    env.backend.put("$probeDir/sample.enc", byteArrayOf(1, 2, 3), null)
    sample("put")
    env.backend.get("$probeDir/sample.enc")
    sample("get")
    env.backend.list(probeDir)
    sample("list")

    val out = R5Outcome(
        samples = samples.toList(),
        summary = "R5 per-method Date sampling: " + samples.joinToString(", ") {
            "${it.method}=(serverTime=${if (it.serverTimePresent) "yes" else "no"}" +
                (it.deltaMs?.let { d -> ", deltaMs=$d" } ?: "") + ")"
        },
    )
    println(out.summary)
    return out
}

// ---- R6：协议直测（过期 ETag / 当前 ETag / create-only 对已存在文件） ----

/** R6 观测结果。 */
data class R6Outcome(
    val staleEtagPut: String,
    val currentEtagPut: String,
    val createOnlyOnExisting: String,
    val summary: String,
)

/** R6：对探针文件直测三种前置条件写，复核服务器 If-Match / If-None-Match 的真实语义。 */
suspend fun scenarioR6(env: CloudEnv): R6Outcome {
    val path = "/probe-r6-${randomHex8()}.enc"
    env.backend.put(path, byteArrayOf(1), null) // 建文件（plain PUT）
    val currentEtag = env.backend.get(path)!!.etag

    val stale = env.backend.put(path, byteArrayOf(2), "\"wumi-probe-stale-etag\"") // 过期 ETag → 期望 Conflict
    val fresh = env.backend.put(path, byteArrayOf(3), currentEtag) // 当前 ETag → 期望 Ok
    val createOnly = env.backend.put(path, byteArrayOf(4), SyncBackend.IF_NONE_MATCH_CREATE) // 已存在 → 记录实际结果

    val out = R6Outcome(
        staleEtagPut = stale::class.simpleName ?: "?",
        currentEtagPut = fresh::class.simpleName ?: "?",
        createOnlyOnExisting = createOnly::class.simpleName ?: "?",
        summary = "R6 protocol probes: staleEtagPut=${stale::class.simpleName} (expect Conflict), " +
            "currentEtagPut=${fresh::class.simpleName} (expect Ok), createOnlyOnExisting=${createOnly::class.simpleName} " +
            "(Ok=server overwrites existing like jianguoyun, Conflict=spec create-only semantics)",
    )
    println(out.summary)
    return out
}
