package org.zero.wumi.ui.sync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.zero.wumi.util.relativeTimeCn

/**
 * 同步设置页（v0.3 Task 10）：状态卡（未配置/上次同步/失败原因）+ WebDAV 四字段表单
 * （应用密码与加密口令显隐切换）+「保存并测试连接」「立即同步」「断开并清除本机配置」
 * （红色文字，确认框说明云端数据不受影响）+ 坚果云引导文案。
 */
@Composable
fun SyncScreen(vm: SyncViewModel = hiltViewModel()) {
    val form by vm.syncConfig.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var confirmDisconnect by remember { mutableStateOf(false) }

    // 操作结果一次性事件 → Snackbar（Channel 缓存不丢，无需复腐组合重放）
    LaunchedEffect(Unit) {
        vm.message.collect { snackbar.showSnackbar(it) }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            StatusCard(status)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = form.url,
                onValueChange = { v -> vm.update { it.copy(url = v) } },
                label = { Text("服务器地址") },
                placeholder = { Text("https://dav.jianguoyun.com/dav/") },
                supportingText = { Text("WebDAV 根地址，坚果云见下方说明") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = form.user,
                onValueChange = { v -> vm.update { it.copy(user = v) } },
                label = { Text("账号") },
                placeholder = { Text("坚果云填注册邮箱") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            SecretField(
                label = "应用密码",
                value = form.appPass,
                onValueChange = { v -> vm.update { it.copy(appPass = v) } },
                placeholderText = "网盘生成的应用密码（非登录密码）",
            )
            Spacer(Modifier.height(8.dp))
            // 「已存储」写进 supportingText 而不是只靠占位：M3 的占位文字仅在聚焦且为空时显示，
            // 未聚焦时字段里显示的是标签——实测（v0.4 冒烟 · 升级路径）升级后冷启动看不出
            // 口令还在，容易误以为口令丢失而重输。supportingText 常驻，不受焦点影响（故不再设占位，免得重复）
            SecretField(
                label = "加密口令",
                value = form.pass,
                onValueChange = { v -> vm.update { it.copy(pass = v) } },
                placeholderText = null,
                supportingText = {
                    Text(
                        (if (form.passStored) "已存储（留空不变）\n" else "") +
                            "数据先在本机加密再上传，多台设备须填同一口令",
                    )
                },
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = { vm.saveAndTest() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text("保存并测试连接")
            }
            Spacer(Modifier.height(8.dp))
            FilledTonalButton(onClick = { vm.syncNow() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text("立即同步")
            }
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = { confirmDisconnect = true },
                enabled = !busy && status.configured,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("断开并清除本机配置", color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(8.dp))
            GuideSection()
            Spacer(Modifier.height(16.dp))
        }
    }
    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text("断开同步？") },
            text = {
                Text("将清除本机保存的服务器配置与加密口令；云端数据不受影响，重新配置后可再次同步。")
            },
            confirmButton = {
                TextButton(onClick = { confirmDisconnect = false; vm.disconnect() }) { Text("断开") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }) { Text("取消") }
            },
        )
    }
}

/** 状态卡：未配置 / 上次同步 · N 分钟前 / 失败原因（优先级依次让位给前者）；非失败态追加不可读警告行（v0.4 §4）。 */
@Composable
private fun StatusCard(status: SyncStatus) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            when {
                !status.configured -> {
                    Text("未配置同步", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "连接你的 WebDAV 网盘，在多台设备间同步记账",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                status.error != null -> {
                    Text(
                        "上次同步失败",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        status.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                else -> {
                    Text("同步已开启", style = MaterialTheme.typography.titleMedium)
                    Text(
                        status.lastSyncAt
                            // 相对时间固定中文（系统 DateUtils 会跟随系统语言输出英文）
                            ?.let { "上次同步 · ${relativeTimeCn(it)}" }
                            ?: "尚未同步，点击「立即同步」开始",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // 不可读警告（spec §4）：仅在非失败态追加（失败原因优先，避免双行争抢）
            if (status.error == null) {
                status.notice?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/** 密码类字段：圆点遮蔽 + 显隐切换；[placeholderText] 非空时作占位（如「已存储（留空不变）」）。 */
@Composable
private fun SecretField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholderText: String?,
    supportingText: (@Composable () -> Unit)? = null,
) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = placeholderText?.let { p -> { Text(p) } },
        supportingText = supportingText,
        singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { show = !show }) {
                Icon(
                    if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (show) "隐藏" else "显示",
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** 坚果云引导：应用密码获取步骤 + 端到端加密说明（通用 WebDAV 服务同理）。 */
@Composable
private fun GuideSection() {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("以坚果云为例", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text(
            "1. 登录网页版坚果云，进入「账户信息 → 安全选项」；\n" +
                "2. 在「第三方应用管理」添加应用，生成应用密码（非登录密码）；\n" +
                "3. 服务器地址填 https://dav.jianguoyun.com/dav/，账号填注册邮箱。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "所有数据先在本机加密后上传，云端仅存密文；换设备同步需填同一加密口令。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
