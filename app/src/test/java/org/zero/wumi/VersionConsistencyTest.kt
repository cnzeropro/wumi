package org.zero.wumi

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 版本一致性回归：开发期 versionName 必须带 `-dev` 后缀——与正式发布包可辨识，
 * 排障时一眼区分「开发自编译包」与「发布包」（v0.4 Task 5 防线；正式发布时此断言随
 * 发布流程调整）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VersionConsistencyTest {

    @Test
    fun version_name_is_nonblank_and_dev_suffixed() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        // versionName 声明为 String?（未设时为 null），归一成空串统一断言
        val versionName = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
        assertTrue("versionName must not be blank", versionName.isNotBlank())
        assertTrue("versionName 应含 -dev 后缀，实际：$versionName", versionName.contains("-dev"))
    }
}
