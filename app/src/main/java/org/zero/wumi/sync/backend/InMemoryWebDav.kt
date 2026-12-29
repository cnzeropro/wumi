package org.zero.wumi.sync.backend

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.yield

/**
 * 可注入故障的内存 WebDAV 模拟：[SyncBackend] 的参考实现与单测/P5 实测对照用假服务。
 *
 * 目录模型：无真正的层级结构，存储为「完整路径 → 字节」的扁平表；目录仅是
 * `mkdir` 写入的空字节标记（key 以 `/` 结尾）。[list] 按前缀推导直接子项，
 * 因深层文件存在但未显式 mkdir 的「隐式目录」也会作为 `…/` 条目返回——与真实
 * WebDAV 集合语义自洽，且 put 不要求父目录已存在。
 *
 * 线程安全：内容表与版本表均为并发容器；「查 ETag → 写入」在内存模拟中按顺序
 * 语义执行（单测串行驱动），不追求跨协程的线性一致——真实并发由真 WebDAV 兜底。
 *
 * @param fault 注入故障：Offline 使所有方法抛 [IOException]；ServerError503 使所有方法抛
 *   [ServerBusyException]（与生产 503 映射同型）；CorruptWrite 使 put 静默写入被翻转 1 bit
 *   的内容（仍返回 Ok），供上层校验和兜底路径演练
 */
class InMemoryWebDav(var fault: Fault = Fault.None) : SyncBackend {
    /** 完整路径（文件不含尾 `/`，目录标记含尾 `/`）→ 内容。 */
    private val files = ConcurrentHashMap<String, ByteArray>()

    /** 文件路径 → 自增版本号（ETag = "v{version}"）；目录标记无版本，list 时 etag 记空串。 */
    private val versions = ConcurrentHashMap<String, AtomicInteger>()

    private val random = SecureRandom()

    /** 测试注入的服务器时间（epoch 毫秒）：非 null 即作为 [lastServerTimeMs] 暴露，模拟响应 `Date` 头供对时演练。 */
    var serverTimeMs: Long? = null

    /**
     * 模拟不实现 If-None-Match 语义的服务器（如坚果云，实测对已存在文件返回 204 照常覆盖）：
     * true 时 create-only 写入已存在的目标照常覆盖并返回 Ok；false（默认）维持规范语义
     * （已存在 → Conflict）。供并发首初始化剧本区分两类服务器行为。
     */
    var createOverwritesExisting: Boolean = false

    /** 内存后端无 HTTP 语义：直接透出注入的服务器时间（null = 未提供）。 */
    override val lastServerTimeMs: Long? get() = serverTimeMs

    override suspend fun get(path: String): FileWithEtag? {
        requireAvailable()
        yield()
        val bytes = files[path] ?: return null
        // 返回副本：调用方改动不得穿透到内部存储（模拟远端读取语义）
        return FileWithEtag(bytes.copyOf(), "v${versions[path]?.get() ?: 0}")
    }

    override suspend fun put(path: String, bytes: ByteArray, ifMatch: String?): PutResult {
        requireAvailable()
        yield()
        val current = versions[path]?.get()
        when {
            // create-only（If-None-Match: *）：规范语义下目标已存在 → Conflict，防并发首初始化互清；
            // createOverwritesExisting 开启时模拟坚果云：跳过存在性检查照常覆盖（返回 Ok）
            ifMatch == SyncBackend.IF_NONE_MATCH_CREATE ->
                if (current != null && !createOverwritesExisting) return PutResult.Conflict
            // 无条件写（ifMatch=null）或版本吻合才放行；文件不存在而 ifMatch 非空同样视为 Conflict
            ifMatch != null && (current == null || "v$current" != ifMatch) -> return PutResult.Conflict
        }

        val next = (current ?: 0) + 1
        val stored = bytes.copyOf()
        if (fault == Fault.CorruptWrite && stored.isNotEmpty()) flipOneBitInTail(stored)
        files[path] = stored
        versions[path] = AtomicInteger(next)
        return PutResult.Ok("v$next")
    }

    override suspend fun list(path: String): List<RemoteFile> {
        requireAvailable()
        yield()
        val prefix = dirPrefix(path)
        // LinkedHashMap 兼做去重：显式目录标记覆盖同名的隐式推导目录
        val children = LinkedHashMap<String, RemoteFile>()
        for ((key, bytes) in files) {
            if (!key.startsWith(prefix) || key == prefix) continue
            val rest = key.substring(prefix.length)
            when {
                // 显式目录标记（mkdir 写入的 `…/` 空条目）
                rest.endsWith("/") -> children[key] = RemoteFile(key, "", 0)
                // 深层文件未被目录标记覆盖 → 隐式目录
                '/' in rest -> {
                    val dirKey = prefix + rest.substringBefore('/') + "/"
                    children.putIfAbsent(dirKey, RemoteFile(dirKey, "", 0))
                }
                // 直接子文件
                else -> children[key] =
                    RemoteFile(key, "v${versions[key]?.get() ?: 0}", bytes.size.toLong())
            }
        }
        return children.values.toList()
    }

    override suspend fun mkdir(path: String) {
        requireAvailable()
        yield()
        // putIfAbsent：已存在时无操作（不覆盖、不 bump 版本），幂等即由此保证
        files.putIfAbsent(dirPrefix(path), ByteArray(0))
    }

    /** 统一路径为「以 / 结尾的目录前缀」：list 与 mkdir 共用。 */
    private fun dirPrefix(path: String): String = if (path.endsWith("/")) path else "$path/"

    /** 对尾部 16 字节窗口内随机 1 字节翻转随机 1 bit——最小可检出的静默写坏。 */
    private fun flipOneBitInTail(bytes: ByteArray) {
        val window = minOf(TAIL_WINDOW_BYTES, bytes.size)
        val index = bytes.size - 1 - random.nextInt(window)
        bytes[index] = (bytes[index].toInt() xor (1 shl random.nextInt(BITS_PER_BYTE))).toByte()
    }

    /** 故障注入：不可用类故障对所有方法生效——Offline 抛 IOException（网络层失败形态），ServerError503 抛 [ServerBusyException]（与生产 WebDavBackend 的 503 映射同型，终审 A Minor 8）。 */
    private fun requireAvailable() {
        when (fault) {
            Fault.Offline -> throw IOException("offline")
            Fault.ServerError503 -> throw ServerBusyException()
            Fault.None, Fault.CorruptWrite -> Unit
        }
    }

    companion object {
        /** 损坏注入的尾部窗口：16 字节（与任务裁决一致）。 */
        private const val TAIL_WINDOW_BYTES = 16

        private const val BITS_PER_BYTE = 8
    }
}

/** 注入故障类型：None 正常；Offline/ServerError503 拒绝服务；CorruptWrite 静默写坏。 */
enum class Fault { None, Offline, ServerError503, CorruptWrite }
