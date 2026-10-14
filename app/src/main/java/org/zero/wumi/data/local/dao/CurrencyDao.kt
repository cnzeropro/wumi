package org.zero.wumi.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import org.zero.wumi.data.local.entity.CurrencyEntity

@Dao
interface CurrencyDao {
    @Query("SELECT * FROM currencies WHERE deletedAt IS NULL ORDER BY code")
    fun observeAll(): Flow<List<CurrencyEntity>>

    @Query("SELECT * FROM currencies WHERE code = :code AND deletedAt IS NULL")
    suspend fun getByCode(code: String): CurrencyEntity?

    /** 全行读取（含软删墓碑）：同步合并与 outbox 消费都需要当前行全量，不能被 deletedAt 过滤。 */
    @Query("SELECT * FROM currencies WHERE code = :code")
    suspend fun getByCodeAny(code: String): CurrencyEntity?

    @Upsert
    suspend fun upsertAll(list: List<CurrencyEntity>)

    /** 备份/导出全量读取（含软删墓碑）。 */
    @Query("SELECT * FROM currencies")
    suspend fun allForBackup(): List<CurrencyEntity>

    /** 全表行数（含软删墓碑）：恢复兜底种子判断与 WumiDbCallback 的 COUNT 口径一致。 */
    @Query("SELECT COUNT(*) FROM currencies")
    suspend fun countAll(): Long

    /** 手改/拉取汇率；返回命中行数（0 = 币种不存在，调用方据此跳过 outbox 入队）。 */
    @Query("UPDATE currencies SET rateToBase = :rate, rateUpdatedAt = :at, updatedAt = :at WHERE code = :code")
    suspend fun updateRate(code: String, rate: String, at: Long): Int
}
