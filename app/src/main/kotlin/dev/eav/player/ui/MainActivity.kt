package dev.eav.player.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.eav.core.EavConstants
import dev.eav.core.toHex
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.net.ApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 开发控制台式主界面（M4 再做正式 UI）：
 * 登录 → 生成/加载设备密钥 → 注册公钥 → 浏览媒体库 → 拉取并解密一条媒体验证全链路。
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var keyManager: DeviceKeyManager

    private lateinit var serverInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var pathInput: EditText
    private lateinit var statusView: TextView
    private lateinit var logView: TextView

    private var token: String? = null
    private var api: ApiClient? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keyManager = DeviceKeyManager(this)
        buildUi()
        log("就绪。默认走公网映射 https://eavplayer.ntutn.top/，局域网可用 http://192.168.5.42:39571")
        // 支持 adb 直启播放：am start -n dev.eav.player/.ui.MainActivity --es eav_path <path>
        intent.getStringExtra("eav_path")?.let {
            startActivity(
                Intent(this, dev.eav.player.player.PlayerActivity::class.java)
                    .putExtra(dev.eav.player.player.PlayerActivity.EXTRA_PATH, it),
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private fun buildUi() {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        serverInput = EditText(this).apply {
            hint = "服务器地址"
            setText("https://eavplayer.ntutn.top/")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        passwordInput = EditText(this).apply {
            hint = "口令"
            setText("changeme")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(serverInput)
        root.addView(passwordInput)

        root.addView(button("1. 登录") { doLogin() })
        root.addView(button("2. 生成/加载设备密钥并注册公钥") { doRegisterKey() })
        root.addView(button("3. 刷新媒体库") { doRefreshLibrary() })
        root.addView(button("4. 拉取第一条并解密验证") { doVerifyFirstItem() })

        pathInput = EditText(this).apply {
            hint = "本地 .eav 文件路径"
            setText("/data/data/dev.eav.player/files/eav-sample.eav")
            inputType = InputType.TYPE_CLASS_TEXT
        }
        root.addView(pathInput)
        root.addView(button("5. 播放本地 EAV 文件（M2）") { doPlayLocal() })

        statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(statusView)

        logView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        root.addView(
            logView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )

        // 整页可滚动（按钮多时底部控件不至于够不着）
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(msg + "\n")
        }
    }

    private fun setStatus(msg: String) {
        runOnUiThread { statusView.text = msg }
    }

    // ------------------------------------------------------------------
    // 动作
    // ------------------------------------------------------------------

    private fun ensureApi(): ApiClient {
        val url = serverInput.text.toString().trim()
        api?.let { return it }
        return ApiClient(url).also { api = it }
    }

    private fun doLogin() {
        api = null // 地址可能变了
        val pw = passwordInput.text.toString()
        scope.launch {
            try {
                setStatus("登录中…")
                token = ensureApi().login(pw)
                log("登录成功，token = ${token!!.take(16)}…")
                setStatus("已登录")
            } catch (e: Exception) {
                log("登录失败: $e")
                setStatus("登录失败")
            }
        }
    }

    private fun doRegisterKey() {
        val t = token ?: return log("请先登录")
        scope.launch {
            try {
                val pk = keyManager.ensurePublicKey()
                log("设备公钥: ${pk.toHex()}")
                ensureApi().putPublicKey(t, pk)
                log("公钥已注册到服务端")
                setStatus("公钥已注册")
            } catch (e: Exception) {
                log("注册失败: $e")
            }
        }
    }

    private fun doRefreshLibrary() {
        val t = token ?: return log("请先登录")
        scope.launch {
            try {
                val items = ensureApi().library(t)
                log("媒体库 ${items.size} 项:")
                items.forEach {
                    log("  [${it.kind}] ${it.title} id=${it.id.take(8)}… size=${it.size}")
                }
                setStatus("媒体库: ${items.size} 项")
            } catch (e: Exception) {
                log("获取媒体库失败: $e")
            }
        }
    }

    private fun doPlayLocal() {
        val path = pathInput.text.toString().trim()
        startActivity(
            Intent(this, dev.eav.player.player.PlayerActivity::class.java)
                .putExtra(dev.eav.player.player.PlayerActivity.EXTRA_PATH, path),
        )
    }

    private fun doVerifyFirstItem() {
        val t = token ?: return log("请先登录")
        scope.launch {
            try {
                val items = ensureApi().library(t)
                val item = items.firstOrNull()
                if (item == null) {
                    log("媒体库为空")
                    return@launch
                }
                log("拉取 ${item.title} …")

                val apiClient = ensureApi()
                val headerBytes = apiClient.readHeader(t, item.id)
                val envelope = apiClient.readKeyEnvelope(t, item.id)
                val ciphertext = apiClient.readData(t, item.id)

                // 1) 用设备私钥 HPKE 解封 content key
                val uuid = headerBytes.copyOfRange(8, 24)
                val info = EavConstants.hpkeInfo(uuid)
                val contentKey = keyManager.openKeyEnvelope(envelope, info)
                log("content key 解封成功: ${contentKey.toHex().take(16)}…")

                // 2) 校验明文头 MAC 并解析
                val header = dev.eav.core.format.EavReader.parseAndVerify(headerBytes, contentKey)
                log("头 MAC 校验通过: ${header.chunks.size} chunk, flags=0x${header.flags.toString(16)}")

                // 3) 解密 chunk 与负载比对
                val plaintexts = dev.eav.core.format.EavReader.decryptAll(header, contentKey, ciphertext)
                val payloadSize = plaintexts.sumOf { it.size.toLong() }
                log("解密完成: $payloadSize 字节 (服务端记录 ${item.payloadSize})")
                setStatus(if (payloadSize == item.payloadSize) "✓ 全链路验证通过" else "✗ 大小不匹配")
            } catch (e: Exception) {
                log("验证失败: $e")
                setStatus("验证失败")
            }
        }
    }
}
