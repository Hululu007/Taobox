package com.github.avbox.osc.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.github.avbox.osc.util.KV
import com.github.avbox.osc.util.KVKeys
import kotlinx.coroutines.delay

/**
 * 自定义启动画面：支持图片与视频。
 * 视频：Media3 PlayerView + AspectRatioFrameLayout.RESIZE_MODE_ZOOM，等比放大裁剪铺满全屏（自动处理旋转/居中）。
 * 图片：ContentScale.FillBounds 拉伸铺满，不裁切、不丢失画面。
 * 期间任意点击可跳过；视频播完自动结束；图片按配置时长展示。
 */
@Composable
fun SplashOverlay(onFinished: () -> Unit) {
    val context = LocalContext.current
    val enabled = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_ENABLED, false)) }
    // 配置变更（如设置里改了启动图）要能重新读取
    LaunchedEffect(Unit) {
        enabled.value = KV.get(KVKeys.SPLASH_CUSTOM_ENABLED, false)
    }
    if (!enabled.value) {
        LaunchedEffect(Unit) { onFinished() }
        return
    }

    val uriStr = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_URI, "")) }
    val isVideo = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_IS_VIDEO, false)) }
    val durationMs = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_DURATION_MS, 2500)) }
    LaunchedEffect(Unit) {
        uriStr.value = KV.get(KVKeys.SPLASH_CUSTOM_URI, "")
        isVideo.value = KV.get(KVKeys.SPLASH_CUSTOM_IS_VIDEO, false)
        durationMs.value = KV.get(KVKeys.SPLASH_CUSTOM_DURATION_MS, 2500)
    }
    if (uriStr.value.isBlank()) {
        LaunchedEffect(Unit) { onFinished() }
        return
    }

    val uri = remember { Uri.parse(uriStr.value) }
    val videoMuted = remember { mutableStateOf(KV.get(KVKeys.SPLASH_CUSTOM_VIDEO_MUTED, true)) }
    LaunchedEffect(Unit) {
        videoMuted.value = KV.get(KVKeys.SPLASH_CUSTOM_VIDEO_MUTED, true)
    }
    val visible = remember { mutableStateOf(true) }
    val finish = { if (visible.value) { visible.value = false; onFinished() } }

    if (!visible.value) return

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickableNoRipple { finish() },
        contentAlignment = Alignment.Center,
    ) {
        if (isVideo.value) {
            // Media3 PlayerView：自动处理等比放大裁剪铺满、视频旋转、居中
            val exoPlayer = remember(uri) {
                ExoPlayer.Builder(context).build().also { p ->
                    p.setMediaItem(MediaItem.fromUri(uri))
                    p.prepare()
                    p.playWhenReady = true
                    p.volume = if (videoMuted.value) 0f else 1f // 按设置决定静音
                    p.addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_ENDED) finish()
                        }

                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            // 解码失败/Uri 失效/格式不支持：立即结束，不卡启动页
                            com.github.avbox.osc.util.AppLog.d("Splash", "video error: ${error.errorCodeName}")
                            finish()
                        }
                    })
                }
            }
            DisposableEffect(exoPlayer) { onDispose { exoPlayer.release() } }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM)
                        useController = false
                        setOnClickListener { finish() }
                    }
                },
            )
        } else {
            // 图片：FillBounds 拉伸铺满，不裁切；解码失败直接跳过，不崩在启动页
            val painter = remember(uri) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        android.graphics.BitmapFactory.decodeStream(input)
                    }?.asImageBitmap()
                }.getOrNull()
            }
            if (painter == null) {
                LaunchedEffect(uri) { finish() }
            } else {
                Image(
                    painter = androidx.compose.ui.graphics.painter.BitmapPainter(painter),
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        var remain by remember { mutableStateOf(if (isVideo.value) -1 else durationMs.value / 1000) }
        if (isVideo.value) {
            // 视频硬超时兜底：卡住/无 ENDING 事件也不会永久停在启动页
            LaunchedEffect(uri) {
                delay(20_000)
                finish()
            }
        }
        if (!isVideo.value) {
            LaunchedEffect(Unit) {
                while (remain > 0) {
                    delay(1000)
                    remain--
                }
                finish()
            }
        }
        Text(
            text = if (remain > 0) "${remain}s · 点击跳过" else "点击跳过",
            color = Color.White.copy(alpha = 0.75f),
            style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 28.dp),
        )
    }
}

private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    this.then(
        pointerInput(Unit) {
            detectTapGestures { onClick() }
        },
    )
