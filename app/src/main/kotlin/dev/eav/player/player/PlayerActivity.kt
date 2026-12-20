package dev.eav.player.player

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import dev.eav.core.hexToBytes
import java.io.File

/**
 * 本地 .eav 文件播放页（M2 验收入口）：
 * 读取同名 .key sidecar（eav-cli 写出的 content key 十六进制），
 * 经 EavDataSource（解密）+ EavExtractor（解析）喂给 Media3。
 */
class PlayerActivity : Activity() {

    private var player: ExoPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path.isNullOrBlank()) {
            finish()
            return
        }
        val eavFile = File(path)
        if (!eavFile.exists()) {
            Toast.makeText(this, "缺少文件: $path", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val keyFile = File("$path.key")
        if (!keyFile.exists()) {
            Toast.makeText(this, "缺少 key 文件: $path.key", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val contentKey = try {
            keyFile.readText().trim().hexToBytes()
        } catch (e: Exception) {
            Toast.makeText(this, "key 文件解析失败: ${e.message}", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (contentKey.size != 32) {
            Toast.makeText(this, "key 必须是 32 字节 hex", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val playerView = PlayerView(this)
        playerView.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setContentView(playerView)

        val exoPlayer = ExoPlayer.Builder(this).build()
        player = exoPlayer
        playerView.player = exoPlayer

        val mediaSource = ProgressiveMediaSource.Factory(
            DataSource.Factory { EavDataSource(eavFile, contentKey) },
            EavExtractor.FACTORY,
        ).createMediaSource(MediaItem.fromUri(Uri.fromFile(eavFile).toString()))

        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PATH = "eav_path"
    }
}
