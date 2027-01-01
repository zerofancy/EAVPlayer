package dev.eav.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.eav.player.crypto.KeyStorageMode
import dev.eav.player.data.AppPreferences
import top.ntutn.updater.UpdateVersion
import top.ntutn.updater.compose.CheckTrigger
import top.ntutn.updater.compose.UpdateController
import top.ntutn.updater.compose.UpdateUiState

/**
 * 设置与连接页：
 * - 服务器地址与一键登录（自动注册/同步设备公钥并刷新媒体库）；
 * - 设备安全状态（展示 API 33+ AndroidKeyStore TEE X25519 或软件信封模式 + 公钥指纹）；
 * - 自动缓存（cacheDir）LRU 容量上限配置；
 * - 应用更新（zp.ntutn.top）：手动检查与启动静默检查开关，下载/校验/安装由 KMP Updater 宿主处理；
 * - 折叠式「开发者工具」：保留 M2 本地 `.eav` 文件播放入口与运行日志。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    serverUrl: String,
    onServerUrlChange: (String) -> Unit,
    token: String?,
    status: String,
    keyStorageMode: KeyStorageMode,
    publicKeyFingerprint: String,
    maxAutoCacheBytes: Long,
    onMaxAutoCacheBytesChange: (Long) -> Unit,
    logs: List<String>,
    updateController: UpdateController?,
    updateVersion: UpdateVersion,
    autoCheckUpdates: Boolean,
    onAutoCheckUpdatesChange: (Boolean) -> Unit,
    onLoginAndSync: (password: String) -> Unit,
    onLogout: () -> Unit,
    onSyncPublicKey: () -> Unit,
    onPlayLocal: (String) -> Unit,
) {
    val passwordState = rememberTextFieldState("changeme")
    var localPath by rememberSaveable { mutableStateOf("/data/data/dev.eav.player/files/eav-sample.eav") }
    var devExpanded by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("设置") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. 服务器连接
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("服务器连接", style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = onServerUrlChange,
                        label = { Text("服务器地址") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedSecureTextField(
                        state = passwordState,
                        label = { Text("登录口令") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Button(
                            onClick = { onLoginAndSync(passwordState.text.toString()) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (token == null) "登录并连接" else "重新登录")
                        }
                        if (token != null) {
                            OutlinedButton(onClick = onLogout) {
                                Text("退出登录")
                            }
                        }
                    }
                    Text(
                        text = "状态：$status",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 2. 设备密钥安全状态（TEE X25519）
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Security,
                            contentDescription = null,
                            tint = if (keyStorageMode == KeyStorageMode.HARDWARE_TEE_X25519) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.secondary
                            },
                        )
                        Text("设备密钥安全", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(
                        text = "保护模式：${keyStorageMode.displayName}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "公钥指纹：$publicKeyFingerprint",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (token != null) {
                        FilledTonalButton(onClick = onSyncPublicKey) {
                            Text("重新同步公钥到服务端")
                        }
                    }
                }
            }

            // 3. 自动缓存 LRU 上限
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("自动缓存容量上限（LRU · cacheDir）", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "仅限制播放时自动产生的缓存；手动保存的离线视频位于 filesDir，不受此上限影响。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppPreferences.CACHE_LIMIT_OPTIONS.forEach { (label, bytes) ->
                            FilterChip(
                                selected = maxAutoCacheBytes == bytes,
                                onClick = { onMaxAutoCacheBytesChange(bytes) },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }

            // 4. 应用更新（更新服务 https://zp.ntutn.top）
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("应用更新", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "当前版本 ${updateVersion.name}（versionCode ${updateVersion.code}）",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    val controller = updateController
                    if (controller == null) {
                        Text(
                            text = "当前设备架构不支持应用内更新（仅支持 64 位 ARM64 / X86_64）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val updateState by controller.state.collectAsState()
                        val checking = updateState is UpdateUiState.Checking
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Button(
                                onClick = { controller.check(CheckTrigger.Manual) },
                                enabled = !checking,
                            ) {
                                Text(if (checking) "正在检查更新…" else "检查更新")
                            }
                            Text(
                                text = "更新服务：zp.ntutn.top",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Switch(
                                checked = autoCheckUpdates,
                                onCheckedChange = onAutoCheckUpdatesChange,
                            )
                            Text(
                                text = "启动时自动检查更新（仅发现新版本才提示）",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            text = "发现新版本后可应用内下载（SHA-256 校验）并交给系统安装，也可用浏览器下载。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // 5. 折叠式开发者工具（保留 M2 本地播与运行日志）
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("开发者工具（本地 EAV 测试 / 日志）", style = MaterialTheme.typography.titleSmall)
                        TextButton(onClick = { devExpanded = !devExpanded }) {
                            Text(if (devExpanded) "收起" else "展开")
                            Icon(
                                imageVector = if (devExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null,
                            )
                        }
                    }
                    if (devExpanded) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = localPath,
                            onValueChange = { localPath = it },
                            label = { Text("本地 .eav 文件路径") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        FilledTonalButton(
                            onClick = { onPlayLocal(localPath.trim()) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("播放本地 EAV 文件（M2）")
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "运行日志",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = logs.takeLast(30).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
