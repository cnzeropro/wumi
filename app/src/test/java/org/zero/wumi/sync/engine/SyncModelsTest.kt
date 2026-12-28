package org.zero.wumi.sync.engine

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.AccountType
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CategoryType
import org.zero.wumi.data.local.entity.CurrencyEntity
import org.zero.wumi.data.local.entity.TransactionEntity
import org.zero.wumi.data.local.entity.TxSource
import org.zero.wumi.data.local.entity.TxType

/**
 * manifest/ops 序列化模型测试：manifest v2 往返与 v1 旧格式解码、中文不乱码、
 * 四实体 toJson→fromJson 逐字段相等。
 */
class SyncModelsTest {
    // 与 SyncJson 同源配置（encodeDefaults 保证 repoVersion 落盘）；旧格式解码用例直接用 SyncJson
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val deviceId = "device-A"
    private val uuid1 = "01900000-0000-7000-8000-000000000001"
    private val uuid2 = "01900000-0000-7000-8000-000000000002"
    private val uuid3 = "01900000-0000-7000-8000-000000000003"

    /** 全字段账户（含信用卡字段与墓碑，覆盖全部可空路径）。 */
    private fun account() = AccountEntity(
        id = uuid1,
        name = "招行储蓄卡",
        emoji = "💳",
        currency = "CNY",
        initialBalanceMinor = 123456L,
        type = AccountType.BANK,
        creditLimitMinor = 5000000L,
        billingDay = 10,
        includeInNet = false,
        sortOrder = 3,
        archivedAt = 1700000000000L,
        createdAt = 1690000000000L,
        updatedAt = 1710000000000L,
        deletedAt = 1720000000000L,
        deviceId = deviceId,
    )

    /** 外币转账交易（exchangeRate 快照 + 中文备注 + 双账户、无分类）。 */
    private fun transaction() = TransactionEntity(
        id = uuid2,
        type = TxType.TRANSFER,
        amountMinor = 10000L,
        currency = "USD",
        exchangeRate = "7.2413",
        baseAmountMinor = 72413L,
        accountId = uuid1,
        targetAccountId = uuid3,
        categoryId = null,
        date = 1728800000000L,
        note = "午餐拉面 🍜",
        source = TxSource.MANUAL,
        createdAt = 1728800000000L,
        updatedAt = 1728800000001L,
        deletedAt = null,
        deviceId = deviceId,
    )

    /** 二级分类（parentId 非空）。 */
    private fun category() = CategoryEntity(
        id = uuid3,
        parentId = uuid1,
        type = CategoryType.EXPENSE,
        name = "餐饮·面食",
        emoji = "🍜",
        sortOrder = 5,
        archivedAt = null,
        createdAt = 1690000000000L,
        updatedAt = 1700000000000L,
        deletedAt = null,
        deviceId = deviceId,
    )

    /** 零小数位币种（JPY，覆盖 decimals=0 与字符串汇率）。 */
    private fun currency() = CurrencyEntity(
        code = "JPY",
        name = "Japanese Yen",
        symbol = "¥",
        decimals = 0,
        rateToBase = "0.0501",
        rateUpdatedAt = 1728700000000L,
        id = uuid1,
        createdAt = 1690000000000L,
        updatedAt = 1728700000000L,
        deletedAt = null,
        deviceId = deviceId,
    )

    @Test
    fun manifest_v2_round_trip_keeps_fields() {
        val m = Manifest(
            shards = listOf("ops/0001-dev-a1b2-9f3c.json.enc", "ops/0002-dev-b3c4-01af.json.enc"),
            latestSnapshots = listOf("snapshots/snap-1710000000000-dev-a1b2-9f3c.json.enc"),
            devices = mapOf("device-A" to 1710000000000L, "device-B" to 1720000000000L),
            passCheck = "QUJDRA==",
        )
        val text = json.encodeToString(m)
        // repoVersion 是默认值字段，必须显式落盘防格式漂移
        assertTrue("repoVersion must be encoded: $text", text.contains("\"repoVersion\":2"))
        assertEquals(m, json.decodeFromString<Manifest>(text))
    }

    @Test
    fun manifest_v2_defaults_round_trip() {
        val m = Manifest(passCheck = "QQ==")
        assertEquals(m, json.decodeFromString<Manifest>(json.encodeToString(m)))
    }

    @Test
    fun manifest_decodes_v1_json_with_legacy_keys_for_version_gate() {
        // v1 旧清单（含已废弃的 opsCursor/latestSnapshot 与 devices 水位语义）：ignoreUnknownKeys
        // 使其可解码且 repoVersion == 1——证明版本门禁（SyncEngine 的 repoVersion < 2 拒绝）
        // 能拿到判定依据，而不是在反序列化就崩掉
        val legacy = """
            {
              "repoVersion": 1,
              "devices": {"device-A": 42},
              "opsCursor": 42,
              "latestSnapshot": "snapshots/snap-2026.json.enc",
              "passCheck": "QUJDRA=="
            }
        """.trimIndent()
        val decoded = SyncJson.decodeFromString<Manifest>(legacy)
        assertEquals(1, decoded.repoVersion)
        assertEquals(mapOf("device-A" to 42L), decoded.devices)
        assertEquals(emptyList<String>(), decoded.shards)
        assertEquals(emptyList<String>(), decoded.latestSnapshots)
    }

    @Test
    fun op_batch_round_trip_keeps_chinese_note() {
        val tx = transaction()
        val batch = OpBatch(
            seq = 7,
            deviceId = deviceId,
            entities = listOf(OpEntity("transaction", tx.id, transactionToJson(tx))),
        )
        val text = json.encodeToString(batch)
        // 中文备注直接以 UTF-8 字符落盘，不乱码不转义
        assertTrue("chinese note must survive encoding: $text", text.contains("午餐拉面"))
        val back = json.decodeFromString<OpBatch>(text)
        assertEquals(batch, back)
        assertEquals(tx, transactionFromJson(back.entities.single().payload))
    }

    @Test
    fun account_json_round_trip_all_fields() {
        val obj = accountToJson(account())
        // 键数钉死手写字段映射，防漏字段（AccountEntity 共 15 字段）
        assertEquals(15, obj.size)
        assertEquals(account(), accountFromJson(obj))
    }

    @Test
    fun transaction_json_round_trip_fx_transfer() {
        val tx = transaction()
        val obj = transactionToJson(tx)
        // 键数钉死手写字段映射（TransactionEntity 共 16 字段）
        assertEquals(16, obj.size)
        // 汇率快照必须是 JSON 字符串，禁浮点（金额 Long 全链铁律）
        assertTrue(
            "exchangeRate must stay a JSON string",
            obj["exchangeRate"]!!.jsonPrimitive.isString,
        )
        assertEquals("7.2413", obj["exchangeRate"]!!.jsonPrimitive.content)
        assertEquals(tx, transactionFromJson(obj))
    }

    @Test
    fun category_json_round_trip_all_fields() {
        val obj = categoryToJson(category())
        // 键数钉死手写字段映射（CategoryEntity 共 11 字段）
        assertEquals(11, obj.size)
        assertEquals(category(), categoryFromJson(obj))
    }

    @Test
    fun currency_json_round_trip_all_fields() {
        val obj = currencyToJson(currency())
        // 键数钉死手写字段映射（CurrencyEntity 共 11 字段）
        assertEquals(11, obj.size)
        assertEquals(currency(), currencyFromJson(obj))
    }

    @Test
    fun op_entity_identity_matches_payload() {
        // table 取值与 outbox.entityType 对齐；id 与 Room 主键对齐（三表 UUID、currency 用 code）
        val a = OpEntity("account", account().id, accountToJson(account()))
        assertEquals("account", a.table)
        assertEquals(a.id, a.payload["id"]!!.jsonPrimitive.content)

        val c = OpEntity("category", category().id, categoryToJson(category()))
        assertEquals("category", c.table)
        assertEquals(c.id, c.payload["id"]!!.jsonPrimitive.content)

        val t = OpEntity("transaction", transaction().id, transactionToJson(transaction()))
        assertEquals("transaction", t.table)
        assertEquals(t.id, t.payload["id"]!!.jsonPrimitive.content)

        val cur = OpEntity("currency", currency().code, currencyToJson(currency()))
        assertEquals("currency", cur.table)
        assertEquals(cur.id, cur.payload["code"]!!.jsonPrimitive.content)
    }
}
