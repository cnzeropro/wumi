package org.zero.wumi.sync.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.zero.wumi.data.local.entity.AccountEntity
import org.zero.wumi.data.local.entity.CategoryEntity
import org.zero.wumi.data.local.entity.CurrencyEntity
import org.zero.wumi.data.local.entity.TransactionEntity

/**
 * 同步线序列化模型（spec §6）：manifest 乐观锁 + ops 分片。云端只见其密文（CryptoEngine 之后的明文载体）。
 *
 * payload 与 Room 实体解耦：经 [accountToJson] 等四组互转函数显式映射全字段（含同步基因），
 * 不用反射序列化（kotlinx 反射依赖额外 artifact，且映射显式可钉死字段集）。
 */

/** 同步线共享 JSON 配置；encodeDefaults 保证 repoVersion 等默认值显式落盘（对齐 JsonExporter 先例）。 */
val SyncJson: Json = Json { encodeDefaults = true }

/** 云端仓库清单。If-Match 乐观锁载体，`repoVersion` 冲突时重读重试（SyncEngine 负责轮次）。 */
@Serializable
data class Manifest(
    val repoVersion: Int = 1,
    /** deviceId → 该设备已完整消费的最大 ops 片号（消费水位：增量拉取自此之后起步，未注册设备从 0 消费）。 */
    val devices: Map<String, Long>,
    /** 已存在的最大 ops 片号（seq 与之对齐，1 起递增）。 */
    val opsCursor: Int,
    /** 最新快照文件名；尚无快照为 null。 */
    val latestSnapshot: String?,
    /** 口令校验值（CryptoEngine.passCheckValue 的 Base64，换口令即换库）。 */
    val passCheck: String,
)

/** 同步线操作条目：一条待合并的实体全量快照。 */
@Serializable
data class OpEntity(
    /** 目标表名，与 outbox.entityType 同域：account|category|transaction|currency。 */
    val table: String,
    /** Room 主键，与 outbox.recordId 同语义：三表为 UUID，currency 为币种 code。 */
    val id: String,
    /** 实体全字段（含同步基因）；可空字段显式 null。 */
    val payload: JsonObject,
)

/** 一次推送的 ops 分片。[seq] 只存数字，文件名格式化（`ops/%04d.json.enc`）由 SyncEngine 负责。 */
@Serializable
data class OpBatch(val seq: Int, val deviceId: String, val entities: List<OpEntity>)

// ---- payload 取值辅助：必填缺失即抛（及早暴露格式漂移）；可空字段键缺失与显式 null 同等对待 ----

private fun JsonObject.reqLong(key: String): Long = getValue(key).jsonPrimitive.long

private fun JsonObject.reqInt(key: String): Int = getValue(key).jsonPrimitive.int

private fun JsonObject.reqStr(key: String): String = getValue(key).jsonPrimitive.content

private fun JsonObject.reqBool(key: String): Boolean = getValue(key).jsonPrimitive.boolean

/** JsonNull 亦为 JsonPrimitive，须先排除再取值。 */
private fun JsonObject.optPrimitive(key: String): JsonPrimitive? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }

private fun JsonObject.optLong(key: String): Long? = optPrimitive(key)?.long

private fun JsonObject.optInt(key: String): Int? = optPrimitive(key)?.int

private fun JsonObject.optStr(key: String): String? = optPrimitive(key)?.content

// ---- 实体 → payload（全字段，可空字段显式 null；put 的可空重载自动落 JsonNull） ----

/** [AccountEntity] 全字段转同步线 payload。 */
fun accountToJson(e: AccountEntity): JsonObject = buildJsonObject {
    put("id", e.id)
    put("name", e.name)
    put("emoji", e.emoji)
    put("currency", e.currency)
    put("initialBalanceMinor", e.initialBalanceMinor)
    put("type", e.type)
    put("creditLimitMinor", e.creditLimitMinor)
    put("billingDay", e.billingDay)
    put("includeInNet", e.includeInNet)
    put("sortOrder", e.sortOrder)
    put("archivedAt", e.archivedAt)
    put("createdAt", e.createdAt)
    put("updatedAt", e.updatedAt)
    put("deletedAt", e.deletedAt)
    put("deviceId", e.deviceId)
}

/** [CategoryEntity] 全字段转同步线 payload。 */
fun categoryToJson(e: CategoryEntity): JsonObject = buildJsonObject {
    put("id", e.id)
    put("parentId", e.parentId)
    put("type", e.type)
    put("name", e.name)
    put("emoji", e.emoji)
    put("sortOrder", e.sortOrder)
    put("archivedAt", e.archivedAt)
    put("createdAt", e.createdAt)
    put("updatedAt", e.updatedAt)
    put("deletedAt", e.deletedAt)
    put("deviceId", e.deviceId)
}

/** [TransactionEntity] 全字段转同步线 payload；exchangeRate 保持字符串禁浮点。 */
fun transactionToJson(e: TransactionEntity): JsonObject = buildJsonObject {
    put("id", e.id)
    put("type", e.type)
    put("amountMinor", e.amountMinor)
    put("currency", e.currency)
    put("exchangeRate", e.exchangeRate)
    put("baseAmountMinor", e.baseAmountMinor)
    put("accountId", e.accountId)
    put("targetAccountId", e.targetAccountId)
    put("categoryId", e.categoryId)
    put("date", e.date)
    put("note", e.note)
    put("source", e.source)
    put("createdAt", e.createdAt)
    put("updatedAt", e.updatedAt)
    put("deletedAt", e.deletedAt)
    put("deviceId", e.deviceId)
}

/** [CurrencyEntity] 全字段转同步线 payload；code（Room 主键）与 id（同步基因）双双落盘。 */
fun currencyToJson(e: CurrencyEntity): JsonObject = buildJsonObject {
    put("code", e.code)
    put("name", e.name)
    put("symbol", e.symbol)
    put("decimals", e.decimals)
    put("rateToBase", e.rateToBase)
    put("rateUpdatedAt", e.rateUpdatedAt)
    put("id", e.id)
    put("createdAt", e.createdAt)
    put("updatedAt", e.updatedAt)
    put("deletedAt", e.deletedAt)
    put("deviceId", e.deviceId)
}

// ---- payload → 实体（同步引擎合并侧 upsert 前的还原） ----

/** [accountToJson] 的逆变换。 */
fun accountFromJson(p: JsonObject): AccountEntity = AccountEntity(
    id = p.reqStr("id"),
    name = p.reqStr("name"),
    emoji = p.reqStr("emoji"),
    currency = p.reqStr("currency"),
    initialBalanceMinor = p.reqLong("initialBalanceMinor"),
    type = p.reqInt("type"),
    creditLimitMinor = p.optLong("creditLimitMinor"),
    billingDay = p.optInt("billingDay"),
    includeInNet = p.reqBool("includeInNet"),
    sortOrder = p.reqInt("sortOrder"),
    archivedAt = p.optLong("archivedAt"),
    createdAt = p.reqLong("createdAt"),
    updatedAt = p.reqLong("updatedAt"),
    deletedAt = p.optLong("deletedAt"),
    deviceId = p.reqStr("deviceId"),
)

/** [categoryToJson] 的逆变换。 */
fun categoryFromJson(p: JsonObject): CategoryEntity = CategoryEntity(
    id = p.reqStr("id"),
    parentId = p.optStr("parentId"),
    type = p.reqInt("type"),
    name = p.reqStr("name"),
    emoji = p.reqStr("emoji"),
    sortOrder = p.reqInt("sortOrder"),
    archivedAt = p.optLong("archivedAt"),
    createdAt = p.reqLong("createdAt"),
    updatedAt = p.reqLong("updatedAt"),
    deletedAt = p.optLong("deletedAt"),
    deviceId = p.reqStr("deviceId"),
)

/** [transactionToJson] 的逆变换。 */
fun transactionFromJson(p: JsonObject): TransactionEntity = TransactionEntity(
    id = p.reqStr("id"),
    type = p.reqInt("type"),
    amountMinor = p.reqLong("amountMinor"),
    currency = p.reqStr("currency"),
    exchangeRate = p.optStr("exchangeRate"),
    baseAmountMinor = p.reqLong("baseAmountMinor"),
    accountId = p.reqStr("accountId"),
    targetAccountId = p.optStr("targetAccountId"),
    categoryId = p.optStr("categoryId"),
    date = p.reqLong("date"),
    note = p.reqStr("note"),
    source = p.reqInt("source"),
    createdAt = p.reqLong("createdAt"),
    updatedAt = p.reqLong("updatedAt"),
    deletedAt = p.optLong("deletedAt"),
    deviceId = p.reqStr("deviceId"),
)

/** [currencyToJson] 的逆变换。 */
fun currencyFromJson(p: JsonObject): CurrencyEntity = CurrencyEntity(
    code = p.reqStr("code"),
    name = p.reqStr("name"),
    symbol = p.reqStr("symbol"),
    decimals = p.reqInt("decimals"),
    rateToBase = p.reqStr("rateToBase"),
    rateUpdatedAt = p.reqLong("rateUpdatedAt"),
    id = p.reqStr("id"),
    createdAt = p.reqLong("createdAt"),
    updatedAt = p.reqLong("updatedAt"),
    deletedAt = p.optLong("deletedAt"),
    deviceId = p.reqStr("deviceId"),
)

