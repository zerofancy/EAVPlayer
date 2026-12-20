package dev.eav.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.eav.core.EavConstants
import dev.eav.core.format.EavReader
import dev.eav.core.toHex
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.net.ApiClient
import kotlinx.coroutines.launch

/**
 * 开发控制台界面（纯 Jetpack Compose，M4 再演进为正式媒体库 UI）：
 * 登录 → 生成/加载设备密钥 → 注册公钥 → 浏览媒体库 → 拉取并解密验证 → 播放本地 EAV。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsoleScreen(
    onPlayLocal: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyManager = remember(context) { DeviceKeyManager(context.applicationContext) }

    var serverUrl by rememberSaveable { mutableStateOf("https://eavplayer.ntutn.top/") }
    var password by rememberSaveable { mutableStateOf("changeme") }
    var localPath by rememberSaveable { mutableStateOf("/data/data/dev.eav.player/files/eav-sample.eav") }
    var status by rememberSaveable { mutableStateOf("就绪") }
    var token by remember { mutableStateOf<String?>(null) }
    var apiClient by remember { mutableStateOf<ApiClient?>(null) }
    val logs = remember {
        mutableStateListOf(
            "就绪。默认走公网映射 https://eavplayer.ntutn.top/，局域网可用 http://192.168.5.42:39571",
        )
    }

    fun appendLog(msg: String) {
        logs += msg
    }

    fun ensureApi(): ApiClient {
        apiClient?.let { return it }
        return ApiClient(serverUrl.trim()).also { apiClient = it }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("EAV Player") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = serverUrl,
                onValueChange = {
                    serverUrl = it
                    apiClient = null
                },
                label = { Text("服务器地址") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("口令") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )

            FilledTonalButton(
                onClick = {
                    apiClient = null
                    scope.launch {
                        try {
                            status = "登录中…"
                            val t = ensureApi().login(password)
                            token = t
                            appendLog("登录成功，token = ${t.take(16)}…")
                            status = "已登录"
                        } catch (e: Exception) {
                            appendLog("登录失败: $e")
                            status = "登录失败"
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("1. 登录")
            }

            FilledTonalButton(
                onClick = {
                    val t = token
                    if (t == null) {
                        appendLog("请先登录")
                        return@FilledTonalButton
                    }
                    scope.launch {
                        try {
                            val pk = keyManager.ensurePublicKey()
                            appendLog("设备公钥: ${pk.toHex()}")
                            ensureApi().putPublicKey(t, pk)
                            appendLog("公钥已注册到服务端")
                            status = "公钥已注册"
                        } catch (e: Exception) {
                            appendLog("注册失败: $e")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("2. 生成/加载设备密钥并注册公钥")
            }

            FilledTonalButton(
                onClick = {
                    val t = token
                    if (t == null) {
                        appendLog("请先登录")
                        return@FilledTonalButton
                    }
                    scope.launch {
                        try {
                            val items = ensureApi().library(t)
                            appendLog("媒体库 ${items.size} 项:")
                            items.forEach {
                                appendLog("  [${it.kind}] ${it.title} id=${it.id.take(8)}… size=${it.size}")
                            }
                            status = "媒体库: ${items.size} 项"
                        } catch (e: Exception) {
                            appendLog("获取媒体库失败: $e")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("3. 刷新媒体库")
            }

            FilledTonalButton(
                onClick = {
                    val t = token
                    if (t == null) {
                        appendLog("请先登录")
                        return@FilledTonalButton
                    }
                    scope.launch {
                        try {
                            val items = ensureApi().library(t)
                            val item = items.firstOrNull()
                            if (item == null) {
                                appendLog("媒体库为空")
                                return@launch
                            }
                            appendLog("拉取 ${item.title} …")
                            val client = ensureApi()
                            val headerBytes = client.readHeader(t, item.id)
                            val envelope = client.readKeyEnvelope(t, item.id)
                            val ciphertext = client.readData(t, item.id)

                            val uuid = headerBytes.copyOfRange(8, 24)
                            val info = EavConstants.hpkeInfo(uuid)
                            val contentKey = keyManager.openKeyEnvelope(envelope, info)
                            appendLog("content key 解封成功: ${contentKey.toHex().take(16)}…")

                            val header = EavReader.parseAndVerify(headerBytes, contentKey)
                            appendLog("头 MAC 校验通过: ${header.chunks.size} chunk, flags=0x${header.flags.toString(16)}")

                            val plaintexts = EavReader.decryptAll(header, contentKey, ciphertext)
                            val payloadSize = plaintexts.sumOf { it.size.toLong() }
                            appendLog("解密完成: $payloadSize 字节 (服务端记录 ${item.payloadSize})")
                            status = if (payloadSize == item.payloadSize) "✓ 全链路验证通过" else "✗ 大小不匹配"
                        } catch (e: Exception) {
                            appendLog("验证失败: $e")
                            status = "验证失败"
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("4. 拉取第一条并解密验证")
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            OutlinedTextField(
                value = localPath,
                onValueChange = { localPath = it },
                label = { Text("本地 .eav 文件路径") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = { onPlayLocal(localPath.trim()) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("5. 播放本地 EAV 文件（M2）")
            }

            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "状态：$status",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "运行日志",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = logs.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
