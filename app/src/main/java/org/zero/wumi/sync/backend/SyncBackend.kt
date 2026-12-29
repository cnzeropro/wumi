package org.zero.wumi.sync.backend

/**
 * 读取结果：内容字节与其当前 ETag（并发版本标识，乐观锁用）。
 *
 * Kotlin 数据类对 [ByteArray] 仅比较引用——等值断言须用 `assertArrayEquals` 或 `contentEquals`。
 */
data class FileWithEtag(val bytes: ByteArray, val etag: String)

/** 远端条目（[SyncBackend.list] 返回）：文件带 ETag 与大小；目录条目 etag 为空串、size 为 0。 */
data class RemoteFile(val path: String, val etag: String, val size: Long)

/** [SyncBackend.put] 结果：Ok 携带写入后的新 ETag；Conflict 表示前置条件未过、内容未被改动。 */
sealed class PutResult {
    /** 写入成功，携带服务端分配的新 ETag。 */
    data class Ok(val etag: String) : PutResult()

    /**
     * 前置条件未过，写入被拒且内容未变：
     * ifMatch 为具体 ETag 时与当前不符（含目标不存在）；或 create-only（[SyncBackend.IF_NONE_MATCH_CREATE]）时目标已存在。
     */
    data object Conflict : PutResult()
}

/**
 * 同步存储后端四原语：以极小接口面隔离具体存储（真实 WebDAV / 内存模拟），供 SyncEngine 驱动。
 *
 * 路径约定：以 `/` 开头的绝对路径（如 `/wumi/manifest.json.enc`）；目录即以 `/` 结尾的路径前缀。
 *
 * 并发控制：put 的 [PutResult.Ok]/[PutResult.Conflict] 即 HTTP If-Match 乐观锁语义——
 * 调用方携读时拿到的 ETag 回写，不符则重读-合并-重写（上限轮数由上层把握）。
 */
interface SyncBackend {
    companion object {
        /**
         * create-only 信号：传给 [put] 的 ifMatch 表示 `If-None-Match: *`——
         * 仅当目标不存在时写入，已存在则 [PutResult.Conflict]。
         */
        const val IF_NONE_MATCH_CREATE = "*"
    }

    /**
     * 读取文件内容。
     *
     * @return 内容与当前 ETag；null 表示远端不存在（404），不抛异常
     */
    suspend fun get(path: String): FileWithEtag?

    /**
     * 前置条件写：
     * ifMatch=null → 无条件覆盖（plain PUT，仅用于已确认所有权的内容更新）；
     * ifMatch=[IF_NONE_MATCH_CREATE] → 仅创建（双设备并发首初始化的安全路径）；
     * ifMatch=具体 ETag → compare-and-swap。
     *
     * 实现必须保证 ifMatch 比对与写入原子（CAS），Conflict 时不得有任何部分写入。
     *
     * @return [PutResult.Ok]（携带新 ETag）或 [PutResult.Conflict]（前置条件未过）
     */
    suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult

    /**
     * 列出 [path] 的直接子项（非递归）：**仅返回直接子文件**——目录条目（含集合自身占位）
     * 被过滤（同步模型是扁平文件集，无目录遍历需求）。
     *
     * 契约：目录不存在（如 PROPFIND 404）≡ 无子项——返回空列表而非抛异常
     * （全新账号首次配置探测可达，M-A 修复）。
     */
    suspend fun list(path: String): List<RemoteFile>

    /**
     * 创建目录；幂等——已存在（或因子文件隐式存在）时不报错、不改变任何 ETag。
     */
    suspend fun mkdir(path: String)

    /**
     * 最近一次成功响应的 `Date` 头换算的 epoch 毫秒（RFC 1123，秒精度）；
     * 后端不支持或尚未取到响应时为 null。供 SyncEngine 逐响应时钟对时采样（NowProvider）：
     * 调用正常返回后读取，值与上次采到不同时与当前时刻配对记录。
     */
    val lastServerTimeMs: Long? get() = null
}
