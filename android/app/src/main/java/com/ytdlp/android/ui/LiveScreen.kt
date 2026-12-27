package com.ytdlp.android.ui

import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import coil.compose.AsyncImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * 「实况」页：手动把一张图片 + 一段视频合成实况图。
 *
 * 为什么单独开一页而不是塞进设置：这是一件「拿着两个文件动手做点什么」的事，
 * 和开关类设置不是一个性质；而且它要占底部导航里的固定位置，用户才找得到。
 *
 * 合成方式默认由品牌自动决定（详见 [DeviceProfile]）：
 *  - vivo / iQOO：同名配对 + 私有尾段 + `live_photo` 字段（C）
 *  - 小米 / 红米 / POCO：单文件（JPEG 内嵌 MP4 + XMP，D）
 *  - OPPO / 一加 / realme：单文件 O Live Photo（OpCamera XMP + EXIF 标记 + MPF + 内嵌 MP4，E）
 *  - 未验证品牌：同名配对保守兜底（A）
 * 页面底部保留折叠的开发者选项，可临时覆盖成 A/B/C/D/E，离开页面自动恢复自动。
 */
@Composable
fun LiveScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val state by vm.live.collectAsStateWithLifecycle()

    // 合成方式的手动覆盖只在本页面会话内有效，离开页面恢复跟随品牌
    DisposableEffect(Unit) {
        onDispose { vm.setLiveSynthMode(LiveSynthMode.AUTO) }
    }

    // 一次性提示显示完自己消失（与 MD5 页同一套做法）
    LaunchedEffect(state.notice) {
        if (state.notice != null) {
            delay(4000)
            vm.consumeLiveNotice()
        }
    }

    val pickImage = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> uri?.let(vm::pickLiveImage) }
    val pickVideo = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> uri?.let(vm::pickLiveVideo) }

    // 选素材走系统选择器不需要存储权限；受「文件管理权限」影响的只有保存那一步
    // （未授权时引擎会把产物退到应用私有目录）。和下载一样不拦截，只在合成保存前
    // 弹一次说明，用户选「继续合成」就照常执行。授权后产物才落系统「下载」目录。
    val needPerm by vm.needStoragePermission.collectAsStateWithLifecycle()
    val requestStorage = rememberStorageAccessRequest { vm.refreshStoragePermission() }
    var showSavePrompt by rememberSaveable { mutableStateOf(false) }
    var devOpen by rememberSaveable { mutableStateOf(false) }
    // 封面帧默认折叠成一行摘要，避免把「合成并保存 / 查看合成结果」挤出第一屏
    var coverOpen by rememberSaveable { mutableStateOf(false) }
    // 裁剪同样折叠成摘要行（v2.2.2）：不裁剪的用户完全不占首屏高度
    var trimOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.videoRev) {
        coverOpen = false
        trimOpen = false
    }

    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Dim.screenPadding)
            .padding(top = Dim.gapLg, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(Dim.gapLg),
    ) {
        Text(
            "实况图合成",
            fontSize = Font.viewTitle,
            fontWeight = FontWeight.SemiBold,
            color = tone.text,
        )

        Card {
            FieldLabel("图片（可选）")
            PickRow(
                path = state.imagePath,
                picked = state.imageLabel,
                rev = state.imageRev,
                enabled = !state.working,
                isImage = true,
                buttonText = if (state.imageLabel.isBlank()) "选择图片" else "重选图片",
                onClear = if (state.imagePath.isBlank()) null else ({ vm.clearLiveImage() }),
            ) {
                pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }

        Card {
            FieldLabel("视频（必选）")
            PickRow(
                path = state.videoPath,
                picked = state.videoLabel,
                rev = state.videoRev,
                enabled = !state.working,
                isImage = false,
                buttonText = if (state.videoLabel.isBlank()) "选择视频" else "重选视频",
                onClear = null,
            ) {
                pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            }
            if (state.videoFromLivePhoto) {
                Text(
                    "已从所选实况图中提取内嵌视频，可直接裁剪并重新选择封面帧",
                    fontSize = Font.hint,
                    color = tone.accent,
                    modifier = Modifier.padding(top = Dim.gapSm),
                )
            }
        }

        // ---- 裁剪视频（v2.2.2）----
        // 折叠成一行摘要：不裁剪就不占首屏；展开后是双端滑杆，保存时按区间重新编码。
        if (state.videoPath.isNotBlank() && state.videoDurationMs > 0) {
            Card {
                val dur = state.videoDurationMs
                val lo = state.trimStartMs.coerceIn(0L, dur)
                val hi = (if (state.trimEndMs > 0) state.trimEndMs else dur).coerceIn(lo, dur)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !state.working) {
                            trimOpen = !trimOpen
                            // 与封面帧共用同一块预览区域：同时只展开一个，避免两个播放器
                            // 同时解码同一段视频占用内存
                            if (trimOpen) coverOpen = false
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "裁剪视频",
                        fontSize = Font.meta,
                        fontWeight = FontWeight.Medium,
                        color = tone.text,
                    )
                    Text(
                        "${fmtMs(lo)} – ${fmtMs(hi)}（共 ${fmtMs(dur)}）",
                        fontSize = Font.hint,
                        color = tone.textMuted,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = Dim.gapSm),
                    )
                    Text(
                        if (trimOpen) "收起" else "展开",
                        fontSize = Font.hint,
                        color = tone.accent,
                    )
                }
                if (trimOpen) {
                    Text(
                        "拖动两端选择要保留的区间，预览框会实时显示当前拖动端的画面；保存时按区间重新编码裁剪，不拖动则保持整段原样。",
                        fontSize = Font.meta,
                        color = tone.textMuted,
                        modifier = Modifier.padding(top = Dim.gapSm),
                    )
                    TrimFramePicker(
                        videoPath = state.videoPath,
                        rev = state.videoRev,
                        durationMs = dur,
                        trimStartMs = lo,
                        trimEndMs = hi,
                        enabled = !state.working,
                        onTrimChange = vm::setLiveTrim,
                    )
                }
            }
        }

        // 封面从视频抽帧：没另选图片，或上传的实况图（视频是抽出来的）时可用。
        // 默认折叠成一行「当前时间 + 展开」，点开才显示预览与滑杆，保证主按钮和查看按钮留在第一屏。
        if (state.videoPath.isNotBlank() && state.videoDurationMs > 0 &&
            (state.imagePath.isBlank() || state.videoFromLivePhoto)
        ) {
            Card {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !state.working) {
                            coverOpen = !coverOpen
                            if (coverOpen) trimOpen = false
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "封面帧",
                        fontSize = Font.meta,
                        fontWeight = FontWeight.Medium,
                        color = tone.text,
                    )
                    Text(
                        "${fmtMs(state.coverPositionMs.coerceAtLeast(0L))} / ${fmtMs(state.videoDurationMs)}",
                        fontSize = Font.hint,
                        color = tone.textMuted,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = Dim.gapSm),
                    )
                    Text(
                        if (coverOpen) "收起" else "展开",
                        fontSize = Font.hint,
                        color = tone.accent,
                    )
                }
                if (coverOpen) {
                    Text(
                        if (state.videoFromLivePhoto && !state.coverManual) {
                            "当前沿用原图作为封面；拖动下方滑杆可从视频重新选取封面帧"
                        } else {
                            "拖动下方滑杆，选择作为封面的那一帧"
                        },
                        fontSize = Font.meta,
                        color = tone.textMuted,
                        modifier = Modifier.padding(top = Dim.gapSm),
                    )
                    CoverFramePicker(
                        videoPath = state.videoPath,
                        rev = state.videoRev,
                        durationMs = state.videoDurationMs,
                        positionMs = state.coverPositionMs.coerceAtLeast(0L),
                        rangeStartMs = state.trimStartMs,
                        rangeEndMs = state.trimEndMs,
                        enabled = !state.working,
                        onPositionChange = vm::setLiveCoverPosition,
                    )
                }
            }
        }

        Card {
            FieldLabel("文件名")
            OutlinedTextField(
                value = state.namePrefix,
                onValueChange = vm::setLiveNamePrefix,
                modifier = Modifier.fillMaxWidth(),
                enabled = !state.working,
                singleLine = true,
                placeholder = {
                    val src = if (state.imageLabel.isBlank()) state.videoLabel else state.imageLabel
                    Text(LivePhotoSynth.defaultOutputBase(src), fontSize = Font.body)
                },
                shape = RoundedCornerShape(Dim.radiusSm),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = tone.accent,
                    unfocusedBorderColor = tone.border,
                    focusedContainerColor = tone.surface,
                    unfocusedContainerColor = tone.surface,
                    focusedTextColor = tone.text,
                    unfocusedTextColor = tone.text,
                    cursorColor = tone.accent,
                ),
            )
        }

        // 保存成功后「合成并保存」与「查看合成结果」并排一行，减少一行高度；
        // 未保存时只有保存按钮，仍占满整行。
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Dim.gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PrimaryButton(
                text = if (state.working) "处理中…" else "合成并保存",
                onClick = { if (needPerm) showSavePrompt = true else vm.saveLive() },
                modifier = Modifier.weight(1f),
                // 只要求视频：图片是可选的，不选就用上方滑杆选中的封面帧（默认中点）
                enabled = !state.working && state.videoPath.isNotBlank(),
            )

            // 成功之后给一个「查看」入口：交给系统相册/播放器，
            // 自己内嵌播放器等于重写相册的「静图封面 + 长按播放」交互，不划算。
            if (state.savedPath.isNotBlank()) {
                GhostButton(
                    text = "查看合成结果",
                    onClick = { vm.openLiveResult() },
                    modifier = Modifier.weight(1f),
                    enabled = !state.working,
                )
            }
        }

        if (state.error.isNotBlank()) {
            Text(state.error, fontSize = Font.meta, color = tone.danger)
        }
        state.notice?.let {
            Text(it, fontSize = Font.meta, color = tone.textMuted)
        }

        // 开发者选项：普通界面按品牌自动合成，这里仅用于临时覆盖测试 A/B/C/D/E（与诊断样本一一对应）。
        Card {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { devOpen = !devOpen },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "实况图合成方式（开发者）",
                    fontSize = Font.meta,
                    color = tone.textMuted,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (devOpen) "收起" else "展开",
                    fontSize = Font.hint,
                    color = tone.accent,
                )
            }
            if (devOpen) {
                val autoMode = vm.liveAutoMode
                Text(
                    "供开发者测试使用，普通用户请保持「自动」。手动选择仅本次进入本页有效，离开页面自动恢复。",
                    fontSize = Font.hint,
                    color = tone.textMuted,
                    modifier = Modifier.padding(top = Dim.gapSm),
                )
                if (state.synthMode != LiveSynthMode.AUTO) {
                    Text(
                        "已覆盖品牌自动策略：${state.synthMode.code}（自动为 ${autoMode.code}）",
                        fontSize = Font.hint,
                        color = tone.danger,
                        modifier = Modifier.padding(top = Dim.gapSm),
                    )
                }
                LiveSynthMode.entries.forEach { mode ->
                    val label = if (mode == LiveSynthMode.AUTO) {
                        "自动（当前品牌 → ${autoMode.code}：${autoMode.desc}）"
                    } else {
                        "${mode.code}：${mode.desc}"
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !state.working) { vm.setLiveSynthMode(mode) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.synthMode == mode,
                            onClick = { vm.setLiveSynthMode(mode) },
                            enabled = !state.working,
                        )
                        Text(
                            label,
                            fontSize = Font.hint,
                            color = if (state.synthMode == mode) tone.text else tone.textMuted,
                        )
                    }
                }
            }
        }
    }

    if (showSavePrompt) {
        StoragePermDialog(
            message = "授予后，合成好的实况图会保存到系统「下载」目录，相册能直接看到。\n\n" +
                "未授权时继续合成，文件会存到应用私有目录，相册和文件管理器里看不到；" +
                "之后授权并重新合成才会存到系统「下载」目录。",
            continueText = "继续合成",
            onGoAuthorize = {
                showSavePrompt = false
                requestStorage()
            },
            onContinue = {
                showSavePrompt = false
                vm.saveLive()
            },
            onDismiss = { showSavePrompt = false },
        )
    }
}

/**
 * 视频封面选帧器：上面是暂停的视频预览，下面是时间滑杆。
 *
 * 用 ExoPlayer 只做「定位 + 暂停渲染」：拖动滑杆时 seek 到对应位置，暂停态下
 * TextureView 会直接渲染该帧；最终保存时再按毫秒位置由 Engine.extractCover
 * 精确抽一帧作为封面，和预览看到的一致。播放器只 remember(videoPath, rev)，
 * 拖动引起的重组不会重建它。
 *
 * 为什么用 TextureView 而不是 PlayerView（默认 SurfaceView）：SurfaceView 是独立
 * 于应用窗口的 Surface 图层，不参与 Compose 的淡出动画；底部导航用 AnimatedContent
 * 切页时，实况页淡出的 120ms 内这块 Surface 会留在新页面上方，表现为一个短暂的
 * 方框黑屏。TextureView 在主窗口内绘制，随页面一起淡出、销毁，不会残留。
 *
 * seek 采用「等一帧渲染完再取下一个最新值」而不是「防抖 / 定时连发」：
 *  - 旧实现用 key=seekMs 的 LaunchedEffect + delay(35)，拖动中每次位置变化都会
 *    取消上一个协程，手指没停就一次都不 seek —— 观感是「停手才变帧」；
 *  - 定时或按位置跳变回调连发 seek 也不行：精确 seek 还没把画面渲染出来就发下一个，
 *    前一个被打断，实测拖动期间预览仍停在旧帧，只有松手后才更新；
 *  - 现在用 VideoFrameMetadataListener 等上一帧真正送到显示层，再用 conflate
 *    取下一个最新位置：拖动期间按设备解码能力持续刷新预览，互不打断；松手后的
 *    最终位置一定会被处理。
 */
@Composable
private fun VideoFramePreview(
    videoPath: String,
    rev: Int,
    seekTargetMs: Long,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(videoPath, rev) {
        ExoPlayer.Builder(context)
            // 精确 seek：预览停在用户选中的时间点，而不是最近关键帧，
            // 避免和保存时按毫秒抽出的帧差几帧
            .setSeekParameters(SeekParameters.EXACT)
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(File(videoPath))))
                playWhenReady = false
                repeatMode = Player.REPEAT_MODE_OFF
                prepare()
            }
    }
    // 视频宽高比，用于 TextureView 按 FIT 居中（左右/上下留黑由外层 Box 负责）
    val videoAspect = remember(videoPath, rev) { mutableFloatStateOf(0f) }
    val sizeListener = remember(player) {
        object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                val w = videoSize.width * videoSize.pixelWidthHeightRatio
                val h = videoSize.height
                if (w > 0f && h > 0) videoAspect.floatValue = w / h
            }
        }
    }
    // 记录当前这次 seek 等待的「一帧即将渲染」信号；回调在播放线程触发
    val pendingFrame = remember(player) { AtomicReference<CompletableDeferred<Unit>?>(null) }
    val frameListener = remember(player) {
        object : VideoFrameMetadataListener {
            override fun onVideoFrameAboutToBeRendered(
                presentationTimeUs: Long,
                releaseTimeNs: Long,
                format: Format,
                mediaFormat: android.media.MediaFormat?,
            ) {
                pendingFrame.getAndSet(null)?.complete(Unit)
            }
        }
    }
    DisposableEffect(player) {
        player.addListener(sizeListener)
        player.setVideoFrameMetadataListener(frameListener)
        player.videoSize.let { vs ->
            val w = vs.width * vs.pixelWidthHeightRatio
            if (w > 0f && vs.height > 0) videoAspect.floatValue = w / vs.height
        }
        onDispose {
            player.removeListener(sizeListener)
            player.clearVideoFrameMetadataListener(frameListener)
            player.release()
        }
    }

    val latestTarget by rememberUpdatedState(seekTargetMs)
    LaunchedEffect(player, videoPath, rev) {
        snapshotFlow { latestTarget }
            .conflate()
            .collect { target ->
                val frame = CompletableDeferred<Unit>()
                pendingFrame.set(frame)
                runCatching { player.seekTo(target) }
                // 等这一帧真正送到显示层再接受下一次 seek；直接连发会让 seek 互相打断，
                // 拖动期间预览停在旧帧，只剩松手后的最后一帧（真机实测）
                val rendered = withTimeoutOrNull(300) { frame.await() }
                if (rendered == null) pendingFrame.compareAndSet(frame, null)
            }
    }

    Box(
        modifier
            .fillMaxWidth()
            .height(190.dp)
            .clip(RoundedCornerShape(Dim.radiusSm))
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).also { tv -> player.setVideoTextureView(tv) }
            },
            update = { },
            modifier = if (videoAspect.floatValue > 0f) {
                Modifier
                    .fillMaxHeight()
                    .aspectRatio(videoAspect.floatValue)
            } else {
                Modifier.fillMaxSize()
            },
            onRelease = { tv -> player.clearVideoTextureView(tv) },
        )
    }
}

/**
 * 视频裁剪选区间 + 实时预览。
 *
 * 与封面选帧共用 [VideoFramePreview]：拖动左端预览起点帧、拖动右端预览终点帧，
 * 松手后区间通过 onTrimChange 写回状态；与品牌实况方案无关，全品牌通用。
 */
@Composable
private fun TrimFramePicker(
    videoPath: String,
    rev: Int,
    durationMs: Long,
    trimStartMs: Long,
    trimEndMs: Long,
    enabled: Boolean,
    onTrimChange: (Long, Long) -> Unit,
) {
    val dur = durationMs
    val lo = trimStartMs.coerceIn(0L, dur)
    val hi = (if (trimEndMs > 0L) trimEndMs else dur).coerceIn(lo, dur)
        .let { if (it > lo) it else dur }
    var seekTarget by remember(videoPath, rev) { mutableLongStateOf(lo) }
    var previewLabel by remember(videoPath, rev) { mutableStateOf("起点") }

    Column(Modifier.fillMaxWidth().padding(top = Dim.gapSm)) {
        VideoFramePreview(
            videoPath = videoPath,
            rev = rev,
            seekTargetMs = seekTarget,
        )
        Text(
            "实时预览：$previewLabel ${fmtMs(seekTarget)} / ${fmtMs(dur)}",
            fontSize = Font.hint,
            color = tone.textMuted,
            modifier = Modifier.padding(top = Dim.gapSm),
        )
        RangeSlider(
            value = lo.toFloat()..hi.toFloat(),
            onValueChange = { r ->
                val ns = r.start.toLong().coerceIn(0L, dur)
                val ne = r.endInclusive.toLong().coerceIn(0L, dur)
                val startMoved = ns != lo
                val endMoved = ne != hi
                // 与 AppViewModel.setLiveTrim 的最短区间约束保持一致，预览对齐实际区间
                val minSpan = minOf(200L, dur)
                var a = ns
                var b = ne
                if (b - a < minSpan) b = (a + minSpan).coerceAtMost(dur)
                if (b - a < minSpan) a = (b - minSpan).coerceAtLeast(0L)
                when {
                    startMoved && !endMoved -> {
                        previewLabel = "起点"
                        seekTarget = a
                    }
                    endMoved && !startMoved -> {
                        previewLabel = "终点"
                        seekTarget = b
                    }
                    else -> {
                        // 两端同时变化（最短区间约束等）优先预览起点
                        previewLabel = "起点"
                        seekTarget = a
                    }
                }
                onTrimChange(a, b)
            },
            valueRange = 0f..dur.toFloat(),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().padding(top = Dim.gapSm),
            colors = SliderDefaults.colors(
                thumbColor = tone.accent,
                activeTrackColor = tone.accent,
                inactiveTrackColor = tone.border,
                activeTickColor = Color.Transparent,
                inactiveTickColor = Color.Transparent,
            ),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("起点 ${fmtMs(lo)}", fontSize = Font.hint, color = tone.textMuted)
            Text(
                "区间时长 ${fmtMs((hi - lo).coerceAtLeast(0L))}",
                fontSize = Font.hint,
                color = tone.accent,
            )
            Text("终点 ${fmtMs(hi)}", fontSize = Font.hint, color = tone.textMuted)
        }
    }
}

@Composable
private fun CoverFramePicker(
    videoPath: String,
    rev: Int,
    durationMs: Long,
    positionMs: Long,
    enabled: Boolean,
    onPositionChange: (Long) -> Unit,
    rangeStartMs: Long = 0L,
    rangeEndMs: Long = 0L,
) {
    // 滑杆范围跟随裁剪区间（没裁剪时就是 0..全长）
    val rStart = rangeStartMs.coerceIn(0L, durationMs)
    val rEnd = (if (rangeEndMs > 0) rangeEndMs else durationMs).coerceIn(rStart, durationMs)
        .let { if (it > rStart) it else durationMs }
    val startMs = positionMs.coerceIn(rStart, rEnd)
    var dragMs by remember(videoPath, rev) { mutableFloatStateOf(startMs.toFloat()) }
    var seekTarget by remember(videoPath, rev) { mutableLongStateOf(startMs) }

    Column(Modifier.fillMaxWidth().padding(top = Dim.gapSm)) {
        VideoFramePreview(
            videoPath = videoPath,
            rev = rev,
            seekTargetMs = seekTarget,
        )
        Row(
            Modifier.fillMaxWidth().padding(top = Dim.gapSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Slider(
                value = dragMs,
                onValueChange = {
                    dragMs = it
                    seekTarget = it.toLong()
                },
                onValueChangeFinished = {
                    val finalMs = dragMs.toLong()
                    // 立即补一次最终位置，拖动过程中的节流不会漏掉松手时的帧
                    seekTarget = finalMs
                    onPositionChange(finalMs)
                },
                valueRange = rStart.toFloat()..rEnd.toFloat(),
                enabled = enabled,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = tone.accent,
                    activeTrackColor = tone.accent,
                    inactiveTrackColor = tone.border,
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent,
                ),
            )
            Text(
                "${fmtMs(dragMs.toLong())} / ${fmtMs(durationMs)}",
                fontSize = Font.hint,
                color = tone.textMuted,
                modifier = Modifier.padding(start = Dim.gapSm),
            )
        }
    }
}

private fun fmtMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val m = totalSec / 60
    val s = totalSec % 60
    return "$m:${s.toString().padStart(2, '0')}"
}

/**
 * 一行「缩略图 + 文件名 + 选择按钮」。
 *
 * 缩略图是必需的：两个选择槽的显示名常常是同一批文件（比如 1000669319.jpg 和
 * 1000669318.mp4），光看名字分不清哪张图配哪段视频。缩略图固定 56dp，不随
 * 文件名换行而变高，所以整体高度可控、不会把页面撑长。
 */
@Composable
private fun PickRow(
    path: String,
    picked: String,
    rev: Int,
    enabled: Boolean,
    isImage: Boolean,
    buttonText: String,
    onClear: (() -> Unit)?,
    onPick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = Dim.gapSm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dim.gap),
    ) {
        Thumb(path = path, isImage = isImage, rev = rev)
        Column(Modifier.weight(1f)) {
            Text(
                picked.ifBlank { "未选择" },
                fontSize = Font.meta,
                color = if (picked.isBlank()) tone.textMuted else tone.text,
                maxLines = 2,
            )
            // 清空入口只在该槽确实有内容时出现
            onClear?.let {
                Text(
                    "清除",
                    fontSize = Font.hint,
                    color = tone.accent,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .clickable(enabled = enabled, onClick = it),
                )
            }
        }
        GhostButton(text = buttonText, onClick = onPick, enabled = enabled)
    }
}

/**
 * 56dp 缩略图。图片交给 Coil；视频用 MediaMetadataRetriever 取首帧。
 *
 * 为什么视频不能直接用 Coil：Coil2 默认的 ImageDecoder 不认视频文件，要额外引
 * `coil-video` 解码器才行。为一个缩略图加一个依赖不划算，而系统自带的
 * MediaMetadataRetriever 本来就能取帧 —— 抽一次缓存在 remember 里，不会反复解。
 */
@Composable
private fun Thumb(
    path: String,
    isImage: Boolean,
    rev: Int,
) {
    val boxMod = Modifier
        .size(56.dp)
        .clip(RoundedCornerShape(Dim.radiusSm))
        .background(tone.border.copy(alpha = 0.4f))

    if (path.isBlank()) {
        Box(boxMod, contentAlignment = Alignment.Center) {
            Text(
                if (isImage) "图" else "视",
                fontSize = Font.hint,
                color = tone.textMuted,
            )
        }
        return
    }

    if (isImage) {
        AsyncImage(
            model = File(path),
            contentDescription = "已选图片",
            modifier = boxMod,
            contentScale = ContentScale.Crop,
        )
        return
    }

    // 视频：在 IO 线程抽首帧，抽到之前显示占位。
    // key 不能只看 path：缓存副本固定叫 video.mp4，重选后路径不变；而 Compose 在
    // 参数完全相同时会直接跳过重组，连这里的 key 都不会重算。所以由外部传入
    // 每次重选自增的 rev，参数一变必然重组、必然重抽。
    val frame by produceState<android.graphics.Bitmap?>(initialValue = null, path, rev) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                android.media.MediaMetadataRetriever().use { mmr ->
                    mmr.setDataSource(path)
                    // 取 0.1s 而不是 0：部分视频第一帧是全黑的（封面帧还没出来）
                    mmr.getFrameAtTime(100_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            }.getOrNull()
        }
    }
    Box(boxMod, contentAlignment = Alignment.Center) {
        if (frame != null) {
            Image(
                bitmap = frame!!.asImageBitmap(),
                contentDescription = "已选视频",
                modifier = Modifier.size(56.dp),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text("视", fontSize = Font.hint, color = tone.textMuted)
        }
    }
}
