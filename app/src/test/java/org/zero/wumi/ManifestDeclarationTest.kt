package org.zero.wumi

import android.content.Context
import android.content.pm.PackageManager
import android.Manifest
import androidx.test.core.app.ApplicationProvider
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
}
