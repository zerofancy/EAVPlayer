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
        val contentKey = if (path.endsWith(".mp4")) ByteArray(0) else {
            val keyFile = File("$path.key")
            if (!keyFile.exists()) {
                Toast.makeText(this, "缺少 key 文件: $path.key", Toast.LENGTH_LONG).show()
                finish()
                return
            }
            try {
                keyFile.readText().trim().hexToBytes()
            } catch (e: Exception) {
                Toast.makeText(this, "key 文件解析失败: ${e.message}", Toast.LENGTH_LONG).show()
                finish()
                return
            }.also {
                if (it.size != 32) {
                    Toast.makeText(this, "key 必须是 32 字节 hex", Toast.LENGTH_LONG).show()
                }
            }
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

        // 对照实验：.mp4 走标准 Extractor（隔离 EAV 链路 vs 环境问题）
        val mediaSource = if (path.endsWith(".mp4")) {
            ProgressiveMediaSource.Factory(
                androidx.media3.datasource.DefaultDataSource.Factory(this),
                androidx.media3.extractor.DefaultExtractorsFactory(),
            ).createMediaSource(MediaItem.fromUri(Uri.fromFile(eavFile).toString()))
        } else {
            ProgressiveMediaSource.Factory(
                DataSource.Factory { EavDataSource(eavFile, contentKey) },
                EavExtractor.FACTORY,
            ).createMediaSource(MediaItem.fromUri(Uri.fromFile(eavFile).toString()))
        }

        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        // M2 诊断：加载/选轨事件（验证后移除）
        exoPlayer.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onLoadStarted(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
            ) {
                android.util.Log.i("EavPlayer", "LOAD start dataType=${mediaLoadData.dataType} bytes=${loadEventInfo.bytesLoaded}")
            }

            override fun onLoadCompleted(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
            ) {
                android.util.Log.i("EavPlayer", "LOAD done bytes=${loadEventInfo.bytesLoaded}")
            }

            override fun onLoadError(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
                mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
                error: java.io.IOException,
                wasCanceled: Boolean,
            ) {
                android.util.Log.e("EavPlayer", "LOAD error canceled=$wasCanceled: $error")
            }

            override fun onPositionDiscontinuity(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                oldPosition: androidx.media3.common.Player.PositionInfo,
                newPosition: androidx.media3.common.Player.PositionInfo,
                reason: Int,
            ) {
                android.util.Log.i(
                    "EavPlayer",
                    "DISCONTINUITY reason=$reason old=${oldPosition.positionMs} new=${newPosition.positionMs} " +
                        "oldIdx=${oldPosition.periodIndex} newIdx=${newPosition.periodIndex}",
                )
            }

            override fun onPlaybackStateChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, state: Int) {
                android.util.Log.i("EavPlayer", "STATE -> $state")
            }

            override fun onIsLoadingChanged(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, isLoading: Boolean) {
                android.util.Log.i("EavPlayer", "isLoading -> $isLoading")
            }

            override fun onRenderedFirstFrame(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                output: Any,
                renderTimeMs: Long,
            ) {
                android.util.Log.i("EavPlayer", "FIRST FRAME rendered")
            }
        })

        // M2 诊断：每秒打印播放状态（验证后移除）
        val handler = android.os.Handler(mainLooper)
        val ticker = object : Runnable {
            override fun run() {
                val p = player ?: return
                android.util.Log.i(
                    "EavPlayer",
                    "state=${p.playbackState} playing=${p.isPlaying} pos=${p.currentPosition}/" +
                        "${p.duration} buf=${p.bufferedPosition} " +
                        "loading=${p.isLoading} err=${p.playerError} tracks=${p.currentTracks.groups.map { g -> g.mediaTrackGroup.getFormat(0).sampleMimeType + ":" + g.length + (if (g.isSelected) "*" else "") }}",
                )
                // M2 诊断：BUFFERING 卡死 >5s 时踢一次 seek（对照实验显示 seek 能推动加载）
                if (p.playbackState == androidx.media3.common.Player.STATE_BUFFERING &&
                    p.currentPosition == lastKickPos && p.currentPosition == 0L
                ) {
                    if (lastKickAt == 0L) lastKickAt = System.currentTimeMillis()
                    else if (System.currentTimeMillis() - lastKickAt > 5000) {
                        android.util.Log.w("EavPlayer", "KICK seekTo(0) after buffering stall")
                        p.seekTo(0)
                        lastKickAt = System.currentTimeMillis()
                    }
                } else {
                    lastKickAt = 0L
                }
                lastKickPos = p.currentPosition
                // 卡死取证：反射导出 MediaPeriodQueue 槽位状态
                if (p.playbackState == androidx.media3.common.Player.STATE_BUFFERING && tickCount in 8..40 && tickCount % 2 == 0) {
                    try {
                        val implField = Class.forName("androidx.media3.exoplayer.ExoPlayerImpl")
                            .getDeclaredField("internalPlayer").apply { isAccessible = true }
                        val internal = implField.get(p)
                        val queueField = internal.javaClass.getDeclaredField("queue").apply { isAccessible = true }
                        val queue = queueField.get(internal)
                        for (name in listOf("loading", "playing", "reading", "preloading")) {
                            val f = queue.javaClass.getDeclaredField(name).apply { isAccessible = true }
                            val holder = f.get(queue)
                            if (holder == null) { android.util.Log.e("EavPlayer", "QUEUE $name = null"); continue }
                            val mpField = holder.javaClass.getDeclaredField("mediaPeriod").apply { isAccessible = true }
                            val preparedF = holder.javaClass.getDeclaredField("prepared").apply { isAccessible = true }
                            android.util.Log.e(
                                "EavPlayer",
                                "QUEUE $name = ${holder.javaClass.simpleName} period=${mpField.get(holder)?.javaClass?.simpleName} " +
                                    "samePeriod=${mpField.get(holder) === p} prepared=${preparedF.get(holder)}",
                            )
                        }
                        // 深挖：导出 ProgressiveMediaPeriod 守卫字段 + 内部状态
                        val holderF = queue.javaClass.getDeclaredField("loading").apply { isAccessible = true }
                        val holder = holderF.get(queue)!!
                        val mpF = holder.javaClass.getDeclaredField("mediaPeriod").apply { isAccessible = true }
                        var inner = mpF.get(holder)!!
                        // MaskingMediaPeriod → 内部真实 period
                        if (inner.javaClass.simpleName.contains("Masking")) {
                            val innerF = inner.javaClass.getDeclaredField("mediaPeriod").apply { isAccessible = true }
                            inner = innerF.get(inner)!!
                        }
                        android.util.Log.e("EavPlayer", "INNER period = ${inner.javaClass.name}")
                        for (name in listOf(
                            "prepared", "enabledTrackCount", "loadingFinished", "pendingDeferredRetry",
                            "notifyDiscontinuity", "pendingResetPositionUs", "seenFirstTrackSelection",
                            "haveAudioVideoTracks", "isLengthKnown",
                        )) {
                            try {
                                val f = inner.javaClass.getDeclaredField(name).apply { isAccessible = true }
                                android.util.Log.e("EavPlayer", "  period.$name = ${f.get(inner)}")
                            } catch (e: Exception) { android.util.Log.e("EavPlayer", "  period.$name ? ${e.message}") }
                        }
                        // 样本队列真实水位 + lastSeekPositionUs
                        try {
                            val lsf = inner.javaClass.getDeclaredField("lastSeekPositionUs").apply { isAccessible = true }
                            android.util.Log.e("EavPlayer", "  period.lastSeekPositionUs = ${lsf.get(inner)}")
                            val sqF = inner.javaClass.getDeclaredField("sampleQueues").apply { isAccessible = true }
                            val sqs = sqF.get(inner) as Array<*>
                            for ((i, sq) in sqs.withIndex()) {
                                if (sq == null) { android.util.Log.e("EavPlayer", "  queue[$i] = null"); continue }
                                val lq = sq!!.javaClass.getDeclaredField("largestQueuedTimestampUs").apply { isAccessible = true }
                                val riM = sq.javaClass.getMethod("getReadIndex")
                                val lastM = runCatching { sq.javaClass.getMethod("getLastSampleEndTimeUs") }.getOrNull()
                                android.util.Log.e(
                                    "EavPlayer",
                                    "  queue[$i] largest=${lq.get(sq)} readIndex=${riM.invoke(sq)}",
                                )
                            }
                        } catch (e: Exception) { android.util.Log.e("EavPlayer", "  queues ? $e") }
                        // LoadControl 内部
                        try {
                            val lcF = internal.javaClass.getDeclaredField("loadControl").apply { isAccessible = true }
                            val lc = lcF.get(internal)
                            android.util.Log.e("EavPlayer", "  loadControl = ${lc.javaClass.name}")
                            val allocF = lc.javaClass.getDeclaredField("allocator").apply { isAccessible = true }
                            val alloc = allocF.get(lc)
                            val totM = alloc.javaClass.getMethod("getTotalBytesAllocated")
                            val capM = alloc.javaClass.getMethod("getTotalBytesAllocated").let {
                                runCatching { alloc.javaClass.getMethod("getAllocatorCapacity") }.getOrNull()
                            }
                            android.util.Log.e("EavPlayer", "  allocator.total=${totM.invoke(alloc)} cap=${capM?.invoke(alloc)}")
                            val calcM = lc.javaClass.getDeclaredMethod("calculateTotalTargetBufferBytes").apply { isAccessible = true }
                            android.util.Log.e("EavPlayer", "  targetBufferBytes=${calcM.invoke(lc)}")
                            val statesF = lc.javaClass.getDeclaredField("loadingStates").apply { isAccessible = true }
                            val states = statesF.get(lc)
                            android.util.Log.e("EavPlayer", "  loadingStates=$states")
                        } catch (e: Exception) { android.util.Log.e("EavPlayer", "  loadControl ? $e") }
                        // 逐 renderer 调 isReady() 抓不就绪者
                        try {
                            val rendF = internal.javaClass.getDeclaredField("renderers").apply { isAccessible = true }
                            val rends = rendF.get(internal) as Array<*>
                            for ((i, rh) in rends.withIndex()) {
                                if (rh == null) continue
                                val rF = rh.javaClass.getDeclaredField("primaryRenderer").apply { isAccessible = true }
                                val r = rF.get(rh)!!
                                val readyM = r.javaClass.getMethod("isReady")
                                val endedM = runCatching { r.javaClass.getMethod("isEnded") }.getOrNull()
                                val stateM = runCatching { r.javaClass.getMethod("getState") }.getOrNull()
                                val fmtF = runCatching {
                                    r.javaClass.getDeclaredField("inputFormat").apply { isAccessible = true }
                                }.getOrNull()
                                val cnt = runCatching { rh.javaClass.getMethod("getEnabledRendererCount").invoke(rh) }.getOrNull()
                                val st = generateSequence(r.javaClass) { it.superclass }
                                    .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField("state").apply { isAccessible = true } }.getOrNull() }
                                    ?.get(r)
                                val codec = generateSequence(r.javaClass) { it.superclass }
                                    .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField("codec").apply { isAccessible = true } }.getOrNull() }
                                    ?.get(r)
                                android.util.Log.e(
                                    "EavPlayer",
                                    "  renderer[$i] ${r.javaClass.simpleName} isReady=${readyM.invoke(r)} " +
                                        "ended=${endedM?.invoke(r)} state=${st} enabledCnt=$cnt codec=${if (codec == null) "null" else "OK"} " +
                                        "inputFmt=${(fmtF?.get(r) as? androidx.media3.common.Format)?.sampleMimeType}",
                                )
                                try {
                                    // isReady 链逐环节调用
                                    val srM = generateSequence(r.javaClass) { it.superclass }
                                        .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod("isSourceReady") }.getOrNull() }
                                    if (srM != null) { srM.isAccessible = true; android.util.Log.e("EavPlayer", "    isSourceReady=${srM.invoke(r)}") }
                                    val stFF = generateSequence(r.javaClass) { it.superclass }
                                        .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField("stream").apply { isAccessible = true } }.getOrNull() }
                                    val stV = stFF?.get(r)
                                    if (stV != null) {
                                        val isrm = generateSequence(stV.javaClass) { it.superclass }
                                            .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod("isReady") }.getOrNull() }
                                        if (isrm != null) { isrm.isAccessible = true; android.util.Log.e("EavPlayer", "    stream.isReady=${isrm.invoke(stV)}") }
                                    }
                                    val vfrcF = generateSequence(r.javaClass) { it.superclass }
                                        .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField("videoFrameReleaseControl").apply { isAccessible = true } }.getOrNull() }
                                    val vfrc = vfrcF?.get(r)
                                    if (vfrc != null) {
                                        val m3 = vfrc.javaClass.getMethod("isReady", Boolean::class.javaPrimitiveType)
                                        android.util.Log.e("EavPlayer", "    videoFrameReleaseControl(${vfrc.javaClass.simpleName}).isReady(true)=${m3.invoke(vfrc, true)} isReady(false)=${m3.invoke(vfrc, false)}")
                                    }
                                    val hasBufM = generateSequence(r.javaClass) { it.superclass }
                                        .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod("hasOutputBuffer") }.getOrNull() }
                                    if (hasBufM != null) { hasBufM.isAccessible = true; android.util.Log.e("EavPlayer", "    hasOutputBuffer=${hasBufM.invoke(r)}") }
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    chain ? ${e.message}") }
                                try {
                                    val feedM = generateSequence(r.javaClass) { it.superclass }
                                        .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod("feedInputBuffer") }.getOrNull() }
                                    if (feedM != null && i == 0) {
                                        feedM.isAccessible = true
                                        val ret = try { feedM.invoke(r) } catch (ie: java.lang.reflect.InvocationTargetException) { "THREW:${ie.targetException}" }
                                        android.util.Log.e("EavPlayer", "    feedInputBuffer=$ret")
                                        val codecF = generateSequence(r.javaClass) { it.superclass }
                                            .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField("codec").apply { isAccessible = true } }.getOrNull() }
                                        val codecObj = codecF?.get(r)
                                        if (codecObj != null) {
                                            val stM = runCatching { codecObj.javaClass.getMethod("getState") }.getOrNull()
                                            android.util.Log.e("EavPlayer", "      codec.class=${codecObj.javaClass.name} state=${stM?.invoke(codecObj)}")
                                            val infoM = runCatching { codecObj.javaClass.getMethod("getCodecInfo") }.getOrNull()
                                            android.util.Log.e("EavPlayer", "      codecInfo=${infoM?.invoke(codecObj)}")
                                        }
                                        for (fn in listOf("inputIndex", "codecDrainState", "inputStreamEnded", "waitingForFirstSampleInFormat", "codecDrainEndOfStream", "shouldSkipToBufferDuringInit")) {
                                            val f = generateSequence(r.javaClass) { it.superclass }
                                                .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField(fn).apply { isAccessible = true } }.getOrNull() }
                                            if (f != null) android.util.Log.e("EavPlayer", "      $fn=${f.get(r)}")
                                        }
                                    }
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    feed ? ${e.message}") }
                                try {
                                    val flag = 2
                                    val m2 = generateSequence(r.javaClass) { it.superclass }
                                        .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredMethod("readSourceOmittingSampleData", Int::class.javaPrimitiveType) }.getOrNull() }
                                    if (m2 != null) {
                                        m2.isAccessible = true
                                        val ret = try { m2.invoke(r, flag) } catch (ie: java.lang.reflect.InvocationTargetException) { "THREW:${ie.targetException}" }
                                        val fmtF2 = generateSequence(r.javaClass) { it.superclass }
                                            .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField("inputFormat").apply { isAccessible = true } }.getOrNull() }
                                        android.util.Log.e("EavPlayer", "    manual read=$ret inputFormatAfter=${fmtF2?.get(r)?.let { (it as androidx.media3.common.Format).sampleMimeType }}")
                                    }
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    manual ? ${e.message}") }
                                try {
                                    // renderer 内部关键状态（每轮被动观察）
                                    for (fn in listOf("outputStreamEnded", "inputStreamEnded", "waitingForFirstSampleInFormat", "bypassEnabled", "pendingOutputEndOfStream", "codec", "state")) {
                                        val f = generateSequence(r.javaClass) { it.superclass }
                                            .firstNotNullOfOrNull { c -> runCatching { c.getDeclaredField(fn) }.getOrNull() }
                                        if (f != null) { f.isAccessible = true; android.util.Log.e("EavPlayer", "    $fn=${f.get(r)}") }
                                    }
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    state ? ${e.message}") }
                                try {
                                    val dsF = r.javaClass.getDeclaredField("displaySurface").apply { isAccessible = true }
                                    android.util.Log.e("EavPlayer", "    displaySurface=${dsF.get(r)}")
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    displaySurface ? ${e.message}") }
                                try {
                                    val cntM = rh.javaClass.getMethod("getEnabledRendererCount")
                                    android.util.Log.e("EavPlayer", "    holder.enabledRendererCount=${cntM.invoke(rh)}")
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    cnt ? ${e.message}") }
                                try {
                                    var cls: Class<*>? = r.javaClass
                                    var stF: java.lang.reflect.Field? = null
                                    while (cls != null && stF == null) {
                                        stF = runCatching { cls.getDeclaredField("stream") }.getOrNull()
                                        cls = cls.superclass
                                    }
                                    stF?.isAccessible = true
                                    val st = stF?.get(r)
                                    if (st != null) {
                                        val tf = st.javaClass.getDeclaredField("track").apply { isAccessible = true }
                                        android.util.Log.e("EavPlayer", "    stream.track=${tf.get(st)} class=${st.javaClass.simpleName}")
                                    } else {
                                        android.util.Log.e("EavPlayer", "    stream = null")
                                    }
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    track ? ${e.message}") }
                                // BaseRenderer（父类）: stream / streamFormats / readingPositionUs
                                for (fn in listOf("stream", "streamFormats", "readingPositionUs")) {
                                    try {
                                        var cls: Class<*>? = r.javaClass
                                        var f: java.lang.reflect.Field? = null
                                        while (cls != null && f == null) {
                                            f = runCatching { cls.getDeclaredField(fn) }.getOrNull()
                                            cls = cls.superclass
                                        }
                                        if (f == null) { android.util.Log.e("EavPlayer", "    $fn ? not found"); continue }
                                        f.isAccessible = true
                                        val v = f.get(r)
                                        val desc = when (v) {
                                            null -> "null"
                                            is Array<*> -> "Array(${v.size})[${v.joinToString { it?.javaClass?.simpleName ?: "null" }}]"
                                            else -> v.javaClass.simpleName + "@" + Integer.toHexString(System.identityHashCode(v))
                                        }
                                        val shown = if (v is Long) "Long(${if (v == Long.MIN_VALUE + 1) "TIME_END_OF_SOURCE" else v})" else desc
                                        android.util.Log.e("EavPlayer", "    $fn = $shown")
                                    } catch (e: Exception) { android.util.Log.e("EavPlayer", "    $fn ? ${e.message}") }
                                }
                                // videoSink / surface 状态
                                try {
                                    val vsF = r.javaClass.getDeclaredField("videoSink").apply { isAccessible = true }
                                    val vs = vsF.get(r)
                                    android.util.Log.e("EavPlayer", "    videoSink = ${vs?.javaClass?.name}")
                                    if (vs != null) {
                                        val readyM = vs.javaClass.getMethod("isReady", Boolean::class.javaPrimitiveType)
                                        android.util.Log.e("EavPlayer", "    videoSink.isReady(false)=${readyM.invoke(vs, false)}")
                                        for (sf in vs.javaClass.declaredFields) {
                                            if (sf.name.contains("urface") || sf.name.contains("Surface")) {
                                                sf.isAccessible = true
                                                android.util.Log.e("EavPlayer", "    videoSink.${sf.name} = ${sf.get(vs)}")
                                            }
                                        }
                                    }
                                } catch (e: Exception) { android.util.Log.e("EavPlayer", "    videoSink ? ${e.message}") }
                                // 继续挖 sourceReady 链
                                val srM = runCatching { r.javaClass.getMethod("isSourceReady") }.getOrNull()
                                if (srM != null) android.util.Log.e("EavPlayer", "    isSourceReady=${srM.invoke(r)}")
                                val hsteM = runCatching { r.javaClass.getMethod("hasReadStreamToEnd") }.getOrNull()
                                if (hsteM != null) android.util.Log.e("EavPlayer", "    hasReadStreamToEnd=${hsteM.invoke(r)}")
                            }
                        } catch (e: Exception) { android.util.Log.e("EavPlayer", "  renderers ? $e") }
                        // 样本队列内部状态对比（audio vs video）
                        try {
                            val sqF2 = inner.javaClass.getDeclaredField("sampleQueues").apply { isAccessible = true }
                            val sqs2 = sqF2.get(inner) as Array<*>
                            for ((i, sq) in sqs2.withIndex()) {
                                if (sq == null) continue
                                val fields = sq!!.javaClass.declaredFields
                                    .filter { it.type == Boolean::class.javaPrimitiveType || it.type == Int::class.javaPrimitiveType || it.name.contains("ormat") }
                                    .joinToString(", ") {
                                        it.isAccessible = true
                                        val v = it.get(sq)
                                        val vv = if (v is ByteArray) "byte[${v.size}]" else v.toString()
                                        "${it.name}=$vv"
                                    }
                                android.util.Log.e("EavPlayer", "  SQ[$i] $fields")
                            }
                        } catch (e: Exception) { android.util.Log.e("EavPlayer", "  SQ ? $e") }
                        // doSomeWork 调度链检查
                        try {
                            val hF = internal.javaClass.getDeclaredField("handler").apply { isAccessible = true }
                            val h = hF.get(internal)
                            val msgF = Class.forName("androidx.media3.exoplayer.ExoPlayerImplInternal")
                                .getDeclaredField("MSG_DO_SOME_WORK").apply { isAccessible = true }
                            val what = msgF.getInt(null)
                            val hasM = h.javaClass.getMethod("hasMessages", Int::class.javaPrimitiveType)
                            android.util.Log.e("EavPlayer", "  doSomeWork scheduled=${hasM.invoke(h, what)} msgWhat=$what")
                            val rpF = internal.javaClass.getDeclaredField("rendererPositionUs").apply { isAccessible = true }
                            val reF = internal.javaClass.getDeclaredField("rendererPositionElapsedRealtimeUs").apply { isAccessible = true }
                            android.util.Log.e("EavPlayer", "  rendererPos=${rpF.get(internal)} elapsedSinceDoSomeWork=${java.lang.System.currentTimeMillis() * 1000 - (reF.get(internal) as Long)}us")
                        } catch (e: Exception) { android.util.Log.e("EavPlayer", "  schedule ? $e") }
                        // loadCondition 状态
                        try {
                            val lcF = inner.javaClass.getDeclaredField("loadCondition").apply { isAccessible = true }
                            val lc = lcF.get(inner)
                            val sigF = lc.javaClass.getDeclaredField("isSignalled").apply { isAccessible = true }
                            android.util.Log.e("EavPlayer", "  loadCondition.isSignalled = ${sigF.get(lc)}")
                        } catch (e: Exception) { android.util.Log.e("EavPlayer", "  loadCondition ? ${e.message}") }
                        // internal: shouldContinueLoading / state
                        for (name in listOf("shouldContinueLoading", "isRebuffering", "foregroundMode")) {
                            try {
                                val f = internal.javaClass.getDeclaredField(name).apply { isAccessible = true }
                                android.util.Log.e("EavPlayer", "  internal.$name = ${f.get(internal)}")
                            } catch (e: Exception) { android.util.Log.e("EavPlayer", "  internal.$name ? ${e.message}") }
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("EavPlayer", "reflect failed: $e")
                    }
                }
                // 卡死取证：10s 未播放 → dump ExoPlayer 相关线程堆栈
                tickCount++
                if (p.playbackState == androidx.media3.common.Player.STATE_BUFFERING && tickCount in 8..40 && tickCount % 2 == 0) {
                    for ((thread, stack) in Thread.getAllStackTraces()) {
                        if (thread.name.contains("ExoPlayer") || thread.name.contains("exo")) {
                            android.util.Log.e("EavPlayer", "STACK ${thread.name} state=${thread.state}")
                            for (el in stack.take(25)) {
                                android.util.Log.e("EavPlayer", "    at $el")
                            }
                        }
                    }
                }
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(ticker)
        diagHandler = handler
    }

    private var diagHandler: android.os.Handler? = null
    private var lastKickAt = 0L
    private var lastKickPos = 0L
    private var tickCount = 0

    override fun onDestroy() {
        diagHandler?.removeCallbacksAndMessages(null)
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PATH = "eav_path"
    }
}
