package org.zero.wumi.sync.backend

import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InMemoryWebDavTest {
    @Test
    fun put_then_get_round_trip_with_version_etag() = runTest {
        val dav = InMemoryWebDav()
        assertEquals(PutResult.Ok("v1"), dav.put("/wumi/manifest.json.enc", byteArrayOf(1, 2, 3), null))

        val fetched = dav.get("/wumi/manifest.json.enc")
        assertNotNull(fetched)
        // ByteArray 等值须 assertArrayEquals（data class 对数组只比引用，同 PassStoreTest 踩坑）
        assertArrayEquals(byteArrayOf(1, 2, 3), fetched!!.bytes)
        assertEquals("v1", fetched.etag)

        // 覆盖写（仍 ifMatch=null）→ 版本号自增，ETag 变化
        assertEquals(PutResult.Ok("v2"), dav.put("/wumi/manifest.json.enc", byteArrayOf(9), null))
        val refetched = dav.get("/wumi/manifest.json.enc")
        assertNotNull(refetched)
        assertEquals("v2", refetched!!.etag)
    }

    @Test
    fun put_with_current_if_match_returns_ok_with_new_etag() = runTest {
        val dav = InMemoryWebDav()
        val v1 = (dav.put("/wumi/m.enc", byteArrayOf(1), null) as PutResult.Ok).etag

        // ifMatch 与当前 ETag 一致 → 乐观锁通过，返回新 ETag
        assertEquals(PutResult.Ok("v2"), dav.put("/wumi/m.enc", byteArrayOf(2), v1))
        val fetched = dav.get("/wumi/m.enc")
        assertNotNull(fetched)
        assertArrayEquals(byteArrayOf(2), fetched!!.bytes)
    }

    @Test
    fun put_with_stale_or_nonexistent_if_match_conflicts() = runTest {
        val dav = InMemoryWebDav()
        val v1 = (dav.put("/wumi/m.enc", byteArrayOf(1), null) as PutResult.Ok).etag
        dav.put("/wumi/m.enc", byteArrayOf(2), null) // 已推进到 v2

        // 落后的 ifMatch → Conflict，且不得覆盖现有内容
        assertEquals(PutResult.Conflict, dav.put("/wumi/m.enc", byteArrayOf(3), v1))
        val fetched = dav.get("/wumi/m.enc")
        assertNotNull(fetched)
        assertArrayEquals(byteArrayOf(2), fetched!!.bytes)

        // 文件不存在而 ifMatch 非空 → Conflict（不得凭空创建）
        assertEquals(PutResult.Conflict, dav.put("/wumi/absent.enc", byteArrayOf(4), "v1"))
        assertNull(dav.get("/wumi/absent.enc"))
    }

    @Test
    fun put_create_only_writes_when_target_absent() = runTest {
        val dav = InMemoryWebDav()
        // create-only 对不存在目标 → Ok（双设备并发首初始化的安全路径）
        assertEquals(
            PutResult.Ok("v1"),
            dav.put("/wumi/manifest.json.enc", byteArrayOf(1, 2, 3), SyncBackend.IF_NONE_MATCH_CREATE),
        )
        val fetched = dav.get("/wumi/manifest.json.enc")
        assertNotNull(fetched)
        assertArrayEquals(byteArrayOf(1, 2, 3), fetched!!.bytes)
    }

    @Test
    fun put_create_only_conflicts_when_target_exists() = runTest {
        val dav = InMemoryWebDav()
        dav.put("/wumi/manifest.json.enc", byteArrayOf(1), null) // 设备 A 先落盘（v1）

        // 设备 B 的 create-only 对已存在目标 → Conflict：并发首初始化竞态下后到者不得清掉先到者（核心断言）
        assertEquals(
            PutResult.Conflict,
            dav.put("/wumi/manifest.json.enc", byteArrayOf(9), SyncBackend.IF_NONE_MATCH_CREATE),
        )
        val fetched = dav.get("/wumi/manifest.json.enc")
        assertNotNull(fetched)
        assertArrayEquals(byteArrayOf(1), fetched!!.bytes) // A 的内容与版本原封不动
        assertEquals("v1", fetched.etag)
    }

    @Test
    fun put_create_only_overwrites_when_simulating_non_compliant_server() = runTest {
        // 坚果云实测行为（v0.4 根因）：对已存在文件的 If-None-Match: * 返回 204 照常覆盖——
        // 「仅创建」语义不存在。开关开启须如实模拟：返回 Ok 且内容被覆盖
        val dav = InMemoryWebDav()
        dav.put("/wumi/manifest.json.enc", byteArrayOf(1), null) // 设备 A 先落盘（v1）
        dav.createOverwritesExisting = true

        assertEquals(
            PutResult.Ok("v2"),
            dav.put("/wumi/manifest.json.enc", byteArrayOf(9), SyncBackend.IF_NONE_MATCH_CREATE),
        )
        val fetched = dav.get("/wumi/manifest.json.enc")
        assertNotNull(fetched)
        assertArrayEquals(byteArrayOf(9), fetched!!.bytes) // A 的内容被 B 覆盖
    }

    @Test
    fun list_returns_direct_children_only() = runTest {
        val dav = InMemoryWebDav()
        dav.mkdir("/wumi")
        dav.mkdir("/wumi/ops")
        dav.put("/wumi/manifest.json.enc", byteArrayOf(1), null)
        dav.put("/wumi/ops/0001.json", byteArrayOf(2), null)
        dav.put("/other/x.enc", byteArrayOf(3), null)

        val children = dav.list("/wumi")
        // 直接子项 = 1 文件 + 1 子目录（非递归：ops 下的 0001.json 不出现；兄弟树 /other 不出现）
        assertEquals(setOf("/wumi/manifest.json.enc", "/wumi/ops/"), children.map { it.path }.toSet())

        val file = children.single { it.path == "/wumi/manifest.json.enc" }
        assertEquals("v1", file.etag)
        assertEquals(1L, file.size)

        val dir = children.single { it.path == "/wumi/ops/" }
        assertEquals("", dir.etag) // 目录条目无版本 ETag 语义
        assertEquals(0L, dir.size)
    }

    @Test
    fun list_on_absent_directory_returns_empty_list() = runTest {
        val dav = InMemoryWebDav()
        // 契约「目录不存在 ≡ 无子项」：与 WebDavBackend 的 PROPFIND 404 语义对齐（M-A）
        assertTrue(dav.list("/absent").isEmpty())
        assertTrue(dav.list("/").isEmpty()) // 全空服务器：根也无子项
    }

    @Test
    fun mkdir_is_idempotent_and_listed_once() = runTest {
        val dav = InMemoryWebDav()
        dav.mkdir("/wumi")
        dav.mkdir("/wumi") // 重复 mkdir 不抛、不产生重复条目
        assertEquals(listOf("/wumi/"), dav.list("/").map { it.path })
    }

    @Test
    fun offline_fault_throws_io_exception_on_all_methods() = runTest {
        val dav = InMemoryWebDav(fault = Fault.Offline)
        assertThrows<IOException> { dav.get("/wumi/m.enc") }
        assertThrows<IOException> { dav.put("/wumi/m.enc", byteArrayOf(1), null) }
        assertThrows<IOException> { dav.list("/wumi") }
        assertThrows<IOException> { dav.mkdir("/wumi") }
    }

    @Test
    fun server_error_503_fault_throws_server_busy_on_get_and_put() = runTest {
        val dav = InMemoryWebDav(fault = Fault.ServerError503)
        // 与生产 WebDavBackend 的 503 映射同型（终审 A Minor 8）：抛专用 ServerBusyException
        // 而非普通 IOException——引擎级 503 用例不再需要手写 busy 后端。Offline 分支独立，单独钉住
        assertThrows<ServerBusyException> { dav.get("/wumi/m.enc") }
        assertThrows<ServerBusyException> { dav.put("/wumi/m.enc", byteArrayOf(1), null) }
    }

    @Test
    fun corrupt_write_returns_ok_but_get_differs() = runTest {
        val dav = InMemoryWebDav(fault = Fault.CorruptWrite)
        val written = ByteArray(32) // 全 0：任意 1 bit 翻转必然可检出
        val result = dav.put("/wumi/m.enc", written, null)
        // 静默损坏：put 仍返回 Ok（模拟写入“成功”但内容坏，由上层校验和兜底）
        assertTrue(result is PutResult.Ok)

        // 不得就地篡改调用方传入的数组
        assertTrue(written.contentEquals(ByteArray(32)))
        val fetched = dav.get("/wumi/m.enc")
        assertNotNull(fetched)
        assertFalse("CorruptWrite 后 get 应回读坏数据", fetched!!.bytes.contentEquals(written))
    }

    /** JUnit4 无 assertThrows（kotlin.test 未引入），局部最小实现。 */
    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return
            throw e
        }
        throw AssertionError("expected ${T::class.java.simpleName} but nothing was thrown")
    }
}
