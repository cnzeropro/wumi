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

/**
 * 同步线共享 JSON 配置。
 *
 * - encodeDefaults：repoVersion 等默认值字段必须显式落盘（对齐 JsonExporter 先例）；
 * - ignoreUnknownKeys：v1 旧清单（含 `opsCursor`/`latestSnapshot` 等已废弃键）能被解码出
 *   `repoVersion = 1`，交由 SyncEngine 的版本门禁显式拒绝——静默丢字段错乱不如明确报错。
 */
val SyncJson: Json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

/**
 * 当前引擎读写的仓库清单格式版本（spec §1.3）：[Manifest.repoVersion] 的默认值与
 * [SyncEngine] 的版本门禁共用同一常量，避免两处魔数漂移。门禁是**双向**的——
 * `repoVersion != REPO_VERSION` 一律拒绝读写：更高版本放行会让旧版本 App 把它不认识的
 * 表 / 字段以降级形态（丢弃）固化进快照与清单（§4 开发纪律：repoVersion 是唯一的兼容性开关）。
 */
const val REPO_VERSION = 2

/**
 * 云端仓库清单 v2。If-Match 乐观锁载体，云端仓库的唯一事实源：现存哪些分片与快照、有哪些设备。
 *
 * v2 起以「路径清单登记」替代 v1 的整数水位：坚果云不支持 `If-None-Match: *` 的仅创建语义
 * （实测对已存在文件返回 204 照常覆盖），同号分片会互相覆盖；新模型下分片/快照文件名全局唯一、
 * 物理不可覆盖，清单只登记路径，消费方按「清单 − 本机已见集合」拉取，一致性只依赖清单的
 * If-Match 比对交换（坚果云实测支持）。
 */
@Serializable
data class Manifest(
    /** 仓库格式版本：唯一合法值为 [REPO_VERSION]，门禁双向拒绝其余一切值（spec §1.3）。 */
    val repoVersion: Int = REPO_VERSION,
    /** 仓库现存分片的仓内相对路径清单（追加式；压实后清空）。 */
    val shards: List<String> = emptyList(),
    /** 有效快照的仓内相对路径清单（首初始化/压实时写入；并发首初始化可暂存多个，压实收敛为单个）。 */
    val latestSnapshots: List<String> = emptyList(),
    /** 设备注册表：deviceId → 加入时刻（epochMillis）。仅作成员登记，不承载消费进度语义。 */
    val devices: Map<String, Long> = emptyMap(),
    /** 口令校验值（CryptoEngine.passCheckValue 的 Base64，换口令即换库）。 */
    val passCheck: String = "",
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

/**
 * 一次推送的 ops 分片。全局唯一性由文件名承载（`ops/%04d-<dev8>-<rand16>.json.enc`，
 * 见 [SyncEngine]）；[seq] 仅作批内可读排序，不参与唯一性与消费进度（v2 起进度按路径集合记账）。
 */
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

