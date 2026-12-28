package org.zero.wumi

import android.content.Context
import android.content.pm.PackageManager
import android.Manifest
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Manifest 声明的架构级回归测试。
 *
 * 联网能力（汇率拉取、WebDAV 同步）依赖 INTERNET 权限声明，而单元测试不经过真实的权限检查——
 * 2026-12-18 模拟器实测时发现 v0.2 起的全部联网功能在真机上因缺少该声明从未工作过。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ManifestDeclarationTest {

    @Test
    fun declares_internet_permission() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        val requested = info.requestedPermissions.orEmpty().toList()

        assertTrue(
            "联网功能需要 android.permission.INTERNET，Manifest 当前声明：$requested",
            Manifest.permission.INTERNET in requested,
        )
    }

    /**
     * 权限白名单恰等：合并 Manifest 的权限集合必须与预期完全一致——
     * 缺声明则对应功能在真机上静默失效（见上例教训），多声明则无声扩大攻击面
     * （新依赖带入的权限不会有任何编译期提醒），所以双向都报。
     *
     * 预期集合来源：app 自身声明的 [Manifest.permission.INTERNET]；其余为依赖经
     * manifest 合并带入——WorkManager（work-runtime）：WAKE_LOCK / ACCESS_NETWORK_STATE /
     * RECEIVE_BOOT_COMPLETED / FOREGROUND_SERVICE；androidx 核心：
     * `${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`。
     */
    @Test
    fun permissions_exactly_match_whitelist() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val expected = setOf(
            Manifest.permission.INTERNET,
            "android.permission.WAKE_LOCK",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.FOREGROUND_SERVICE",
            "org.zero.wumi.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )
        val actual = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        assertEquals(
            "合并 Manifest 权限应恰等于白名单，实际：$actual",
            expected,
            actual,
        )
    }
}
