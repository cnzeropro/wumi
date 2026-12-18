package org.zero.wumi.ui.mine

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** 我的页：账户管理/分类管理/汇率管理/同步/数据导出入口 + 关于区（应用名、版本、slogan）。 */
@Composable
fun MineScreen(
    onOpenAccounts: () -> Unit = {},
    onOpenCategories: () -> Unit = {},
    onOpenFx: () -> Unit = {},
    onOpenSync: () -> Unit = {},
    onOpenExport: () -> Unit = {},
) {
    val context = LocalContext.current
    // 版本号读自包信息：与 defaultConfig.versionName 保持一致，避免硬编码随发版过期
    val versionName = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    Column(Modifier.fillMaxSize()) {
        ListItem(
            headlineContent = { Text("账户管理") },
            leadingContent = { Text("🏦", style = MaterialTheme.typography.headlineSmall) },
            modifier = Modifier.clickable { onOpenAccounts() },
        )
        HorizontalDivider()
        ListItem(
            headlineContent = { Text("分类管理") },
            leadingContent = { Text("🏷️", style = MaterialTheme.typography.headlineSmall) },
            modifier = Modifier.clickable { onOpenCategories() },
        )
        HorizontalDivider()
        ListItem(
            headlineContent = { Text("汇率管理") },
            leadingContent = { Text("💱", style = MaterialTheme.typography.headlineSmall) },
            modifier = Modifier.clickable { onOpenFx() },
        )
        HorizontalDivider()
        ListItem(
            headlineContent = { Text("同步") },
            supportingContent = { Text("多设备互记 · 端到端加密") },
            leadingContent = { Text("💫", style = MaterialTheme.typography.headlineSmall) },
            modifier = Modifier.clickable { onOpenSync() },
        )
        HorizontalDivider()
        ListItem(
            headlineContent = { Text("数据导出") },
            supportingContent = { Text("CSV 明细 / JSON 全量") },
            leadingContent = { Text("📤", style = MaterialTheme.typography.headlineSmall) },
            modifier = Modifier.clickable { onOpenExport() },
        )
        HorizontalDivider()
        // 关于区沉底：静态文本，版本号见上方包信息读取
        Spacer(Modifier.weight(1f))
        Column(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Wumi · 吾米记账", style = MaterialTheme.typography.titleMedium)
            Text(
                "版本 $versionName",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            Text("吾米蓄财，智理未来", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Wealth & Me, Hand in Hand",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
