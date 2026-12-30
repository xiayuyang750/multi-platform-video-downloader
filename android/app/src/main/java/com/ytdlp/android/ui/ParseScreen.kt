package com.ytdlp.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.border
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.ytdlp.android.DouyinActivity
import com.ytdlp.android.WeiboActivity
import com.ytdlp.android.XhsActivity

/** 解析页：贴链接 → 出结果 → 下载。对应网页端的第一个视图。 */
@Composable
fun ParseScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val url by vm.url.collectAsStateWithLifecycle()
    val parse by vm.parse.collectAsStateWithLifecycle()
    val download by vm.download.collectAsStateWithLifecycle()
    val needStoragePerm by vm.needStoragePermission.collectAsStateWithLifecycle()
    // 下载页那个「下载时自动改 MD5」开关读的就是这份设置（默认关）
    val settings by vm.settings.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val requestStorage = rememberStorageAccessRequest { vm.refreshStoragePermission() }
    // 未授权时点下载先弹一次说明（不拦截）：选「继续下载」照常执行，文件落到应用私有目录
    var pendingDownload by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun downloadAfterPrompt(action: () -> Unit) {
        if (needStoragePerm) pendingDownload = action else action()
    }

    // 输入框聚焦柔光、边框与原生编辑行为都收进 LinkInput 里（见文件末尾）。

    // 抖音的浏览器模式解析页。它是个独立 Activity（WebView 需要窗口），
    // 解析完通过 setResult 把数据交回来。
    val douyinLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        vm.onDouyinResult(
            result.data?.getStringExtra(DouyinActivity.EXTRA_PAYLOAD),
            result.data?.getStringExtra(DouyinActivity.EXTRA_REASON).orEmpty(),
        )
    }

    // 小红书的浏览器模式解析页。与抖音那条的区别：需要登录时这个窗口会**露出来**
    // 让用户就地登录一次（之后长期有效），所以它不只是个后台窗口。
    val xhsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        vm.onXhsResult(
            result.data?.getStringExtra(XhsActivity.EXTRA_PAYLOAD),
            result.data?.getStringExtra(XhsActivity.EXTRA_REASON).orEmpty(),
        )
    }

    // 微博的浏览器模式解析页：图文 / 图集 / 实况图 / 动图走这里。
    // 它和抖音一样是**完全隐形**的（alpha=0，不露给用户），因为微博不需要登录；
    // 真实浏览器会自动过掉微博的「访客系统」。
    val weiboLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        vm.onWeiboResult(
            result.data?.getStringExtra(WeiboActivity.EXTRA_PAYLOAD),
            result.data?.getStringExtra(WeiboActivity.EXTRA_REASON).orEmpty(),
        )
    }

    Column(
        modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Dim.screenPadding)
            .padding(top = Dim.gapLg, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(Dim.gapLg),
    ) {
        // ---- 存储权限引导（只在未授权时出现）----
        if (needStoragePerm) {
            Card {
                Text(
                    "建议授予文件管理权限",
                    fontSize = Font.cardTitle,
                    fontWeight = FontWeight.SemiBold,
                    color = tone.text,
                )
                Spacer12()
                Hint(
                    "授予后，下载的视频、图集、实况和 BGM 会保存到系统的「下载」目录，" +
                        "相册和文件管理器都能看到。\n" +
                        "不授予也能正常解析和下载 —— 但文件会存进应用私有目录，" +
                        "相册和文件管理器看不到（已下载的内容仍可在「历史」里播放）；" +
                        "授权后重新下载才会存到系统「下载」目录。"
                )
                Spacer12()
                GhostButton(
                    text = "去授权",
                    onClick = requestStorage,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // ---- 输入区：单行地址栏（输入框 + 粘贴 + 解析）----
        // 原先分两行（输入框+粘贴 / 解析+清空结果），在结果出来前就占掉约 106dp，
        // 把预览框压得很低。现在压成一行；「清空结果」移入结果卡片右上角。
        Row(
            horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LinkInput(
                url = url,
                onUrlChange = vm::onUrlChange,
                onGo = vm::parse,
                modifier = Modifier.weight(1f),
            )
            TonalButton(text = "粘贴", onClick = vm::pasteFromClipboard)
            PrimaryButton(
                text = if (parse is ParseUi.Loading) "解析中…" else "解析",
                onClick = vm::parse,
                enabled = parse !is ParseUi.Loading,
                modifier = Modifier.height(56.dp),
            )
        }

        // ---- 结果区 ----
        when (val state = parse) {
            is ParseUi.Idle -> Unit

            is ParseUi.Loading -> Card {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dim.gap),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = tone.accent,
                    )
                    Text(
                        state.hint.ifBlank { "正在使用内置解析引擎…" },
                        fontSize = Font.body,
                        color = tone.textMuted,
                    )
                }
                Spacer12()
                // 只有「可能要出网」的链路才提 VPN。抖音 / 视频号走的是境内接口，
                // 小红书 / 微博是本地 WebView，把它们套上这句话会让人白折腾一遍网络。
                if (state.hint.contains("引擎") || state.hint.contains("第三方")) {
                    Hint("境外站点通常需要 4–6 秒或更久。若一直卡住，多半是 VPN 没开。")
                }
            }

            is ParseUi.Failed -> Card {
                Text(
                    "解析失败",
                    fontSize = Font.cardTitle,
                    fontWeight = FontWeight.SemiBold,
                    color = tone.danger,
                )
                Spacer12()
                // 报错正文保留换行：引擎返回的是「说明 + 该怎么办 + 原始报错」三段，
                // 压成一行会看不清结构
                Text(
                    state.message,
                    fontSize = Font.meta,
                    lineHeight = 22.sp,
                    color = tone.danger,
                )
                Spacer12()
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Dim.gapSm, Alignment.End),
                ) {
                    state.cookiePlatform?.let { platform ->
                        TonalButton(
                            text = if (state.cookieInvalid) "去更新 Cookie" else "去导入 Cookie",
                            onClick = { vm.openCookieSettings(platform) },
                        )
                    }
                    TonalButton(text = "清空结果", onClick = vm::clearParse)
                }
            }

            is ParseUi.NeedBrowser -> {
                // 抖音 / 小红书这类需要走内置浏览器的内容：拉起对应的解析页去取数据，
                // 界面上就停在这里转圈，取到后直接换成结果卡片。
                // 用 url 做 key，避免重组时反复拉起。
                LaunchedEffect(state.url, state.kind) {
                    when (state.kind) {
                        "xhs" -> xhsLauncher.launch(XhsActivity.intent(context, state.url))
                        "weibo" -> weiboLauncher.launch(WeiboActivity.intent(context, state.url))
                        else -> douyinLauncher.launch(DouyinActivity.intent(context, state.url))
                    }
                }
                Card {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Dim.gap),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = tone.accent,
                        )
                        Text(
                            when (state.kind) {
                                "xhs" -> "正在用内置浏览器解析这条笔记…"
                                "weibo" -> "正在用内置浏览器读取这条微博…"
                                else -> "正在用内置浏览器读取这条作品…"
                            },
                            fontSize = Font.body,
                            color = tone.textMuted,
                        )
                    }
                    Spacer12()
                    Hint(
                        when (state.kind) {
                            "xhs" ->
                                "小红书需要登录态 —— 首次会弹出登录页，登录一次即可（之后不必再登录）。"
                            "weibo" ->
                                "微博的图文 / 图集 / 实况图需要多等几秒，请稍候。"
                            else -> "这条内容需要多等几秒，请稍候。"
                        }
                    )
                }
            }

            // 结果卡片淡入 + 轻微上移。key 用原始链接：换了个视频才重播，
            // 同一个结果因重组重新绘制时不闪。
            is ParseUi.Done -> key(state.video.sourceUrl) {
                val appear = remember {
                    MutableTransitionState(false).apply { targetState = true }
                }
                AnimatedVisibility(
                    visibleState = appear,
                    enter = fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 12 },
                ) {
                    ResultCard(
                        video = state.video,
                        download = download,
                        rewriteMd5 = settings.settings?.rewriteMd5OnDownload == true,
                        onToggleRewriteMd5 = { vm.setRewriteMd5(it) },
                        galleryAuthorFolder = settings.settings?.galleryAuthorFolder == true,
                        onToggleGalleryAuthorFolder = { vm.setGalleryAuthorFolder(it) },
                        onDownload = { spec ->
                            downloadAfterPrompt { vm.startDownload(state.video, spec = spec) }
                        },
                        onDownloadPage = { index, spec ->
                            downloadAfterPrompt { vm.startDownload(state.video, index, spec) }
                        },
                        onCopy = { vm.copyText(state.video.sourceUrl) },
                        onOpenSource = { uriHandler.openUriSafe(state.video.sourceUrl) },
                        onDownloadBgm = { downloadAfterPrompt { vm.downloadBgm(state.video) } },
                        onClear = vm::clearParse,
                    )
                }
            }
        }
    }

    pendingDownload?.let { action ->
        StoragePermDialog(
            message = "授予后，下载的文件会保存到系统「下载」目录，相册和文件管理器都能看到。\n\n" +
                "未授权时继续下载，文件会存到应用私有目录，相册和文件管理器里看不到；" +
                "之后授权并重新下载才会存到系统「下载」目录。",
            continueText = "继续下载",
            onGoAuthorize = {
                pendingDownload = null
                requestStorage()
            },
            onContinue = {
                pendingDownload = null
                action()
            },
            onDismiss = { pendingDownload = null },
        )
    }
}

@Composable
private fun ResultCard(
    video: com.ytdlp.android.engine.Video,
    download: com.ytdlp.android.engine.Download,
    rewriteMd5: Boolean,
    onToggleRewriteMd5: (Boolean) -> Unit,
    galleryAuthorFolder: Boolean,
    onToggleGalleryAuthorFolder: (Boolean) -> Unit,
    onDownload: (String) -> Unit,
    onDownloadPage: (Int, String) -> Unit,
    onCopy: () -> Unit,
    onOpenSource: () -> Unit,
    onDownloadBgm: () -> Unit,
    onClear: () -> Unit,
) {
    val context = LocalContext.current
    // 图集当前看到第几张（0 起）。「下载这张」要下的是它。
    var page by remember(video.id) { mutableStateOf(0) }
    // 选中的下载档位（0 起）。引擎已把档位按「好 → 差」排好，所以第一项就是默认
    // 的最高档 —— 界面不必再算一遍「哪个最高」。
    // key 用 video.id：换一条作品要回到默认档，不能把上一条的选择带过来。
    var tierIndex by remember(video.id) { mutableStateOf(0) }
    // 交给引擎的下载规格。没有档位（图文 / 图集 / 实况图）时是空串，
    // 由引擎自己决定下什么；有档位时就是用户选的那一条。
    // 名字不能叫 spec：下面 Card 块里已有一个同名局部变量（画质/体积那行），
    // 会把它遮蔽成 List<String>，编译器只报「类型不匹配」而不告诉你原因。
    val tierSpec = video.tierList.getOrNull(tierIndex)?.specJson.orEmpty()
    // 视频号只有预览卡片、纯文字文章没有媒体：这两种都不给下载按钮
    val canDownload = video.contentType != "preview" && video.contentType != "text"
    // 音频页解析出来的结果：没有视频画面，主操作直接是下载 BGM
    val isAudio = video.contentType == "audio"

    // 图集 / 实况图的 BGM 预览：默认静音，点作者行最右侧的小喇叭才循环播放；
    // 实况片段自身的声音保持原样（与 BGM 共存，抖音作品本身也是共存的）。
    val hasBgm = video.isGallery && video.bgmUrl.isNotBlank()
    val bgmOnState = remember(video.id) { mutableStateOf(false) }
    var bgmOn by bgmOnState
    val bgmPlayer = remember(video.id) { mutableStateOf<ExoPlayer?>(null) }

    // 退到后台（onPause / onStop）时由 MainScreen 的生命周期观察器统一触发停止：
    // 立刻释放 BGM 播放器，图标同步回到静音态；回到前台不自动续播，用户想听再点喇叭。
    // 释放后重新播放会从开头开始，避免试听 BGM 在后台持续出声、占用音频解码器。
    fun releaseBgm() {
        bgmOnState.value = false
        val p = bgmPlayer.value ?: return
        p.playWhenReady = false
        p.release()
        bgmPlayer.value = null
    }

    DisposableEffect(video.id) {
        val unregister = ContentPlaybackCoordinator.register { releaseBgm() }
        onDispose {
            unregister()
            releaseBgm()
        }
    }
    fun toggleBgm() {
        if (!hasBgm) return
        val next = !bgmOn
        if (next) {
            val p = bgmPlayer.value ?: ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(video.bgmUrl))
                repeatMode = Player.REPEAT_MODE_ONE
                volume = 1f
                prepare()
            }.also { bgmPlayer.value = it }
            p.playWhenReady = true
        } else {
            bgmPlayer.value?.playWhenReady = false
        }
        bgmOn = next
    }

    Card {
        // 平台 + 来源 + 清空结果一行
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
        ) {
            PlatformBadge(video.platform)
            Text(video.platform, fontSize = Font.meta, color = tone.textMuted)
            if (video.via.isNotBlank()) {
                // 走备用链路时说明一句，否则用户不理解为什么慢/偶尔失败
                Text(
                    "· " + if (video.via == "browser") "浏览器模式" else "第三方服务",
                    fontSize = Font.hint,
                    color = tone.accent,
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onClear) {
                Text("清空结果", fontSize = Font.meta, color = tone.textMuted)
            }
        }

        Spacer(Modifier.height(Dim.gap))

        Text(
            video.title,
            fontSize = Font.cardTitle,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 23.sp,
            color = tone.text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )

        val meta = buildList {
            if (video.uploader.isNotBlank()) add(video.uploader)
            if (video.uploaderId.isNotBlank()) add(video.uploaderId)
            formatDuration(video.duration).takeIf { it.isNotBlank() }?.let { add(it) }
        }
        if (meta.isNotEmpty() || hasBgm) {
            Spacer(Modifier.height(Dim.gapSm))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
            ) {
                if (meta.isNotEmpty()) {
                    Text(
                        meta.joinToString(" · "),
                        fontSize = Font.meta,
                        color = tone.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                // 喇叭放在作者名称这一行的最右侧；只在有 BGM 的图集 / 实况图上出现
                if (hasBgm) {
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(if (bgmOn) tone.accentSoft else tone.surfaceHover)
                            .clickable(onClick = { toggleBgm() }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (bgmOn) Icons.Default.VolumeUp else Icons.Default.VolumeOff,
                            contentDescription = if (bgmOn) "关闭背景音乐" else "播放背景音乐",
                            tint = if (bgmOn) tone.accent else tone.textMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        // 预览优先：标题 / 作者之后直接放预览框，正文与画质说明挪到预览下面，
        // 让视频画面 / 图集框整体更靠上、更显眼。
        Spacer(Modifier.height(Dim.gapLg))

        if (video.isGallery) {
            // 图文 / 图集 / 实况图：逐张浏览，播放器在这里没有意义
            GalleryBox(video, onPageChange = { page = it })
        } else if (isAudio) {
            // 音频页：只展示歌曲封面与信息，不交给视频播放器（否则是一块黑屏）
            AudioBox(video)
        } else {
            // 封面 + 播放器。刚下载完这一条时直接播产物文件 —— 对 B站/YouTube
            // 这类纯 DASH 站点，在线直链根本不存在，本地文件是唯一能看的方式。
            //
            // 必须比对 download.url：download 是全局状态（同一时刻只有一个任务，
            // 完成后的状态会一直留着）。不比对就会出现这个实测到的 bug ——
            // 下完 A 再去解析 B，B 的播放区会拿 A 的产物文件来播。
            val justDownloaded = download.path.takeIf {
                download.isDone && it.isNotBlank() && download.url == video.sourceUrl
            }
            PlayerBox(video, source = justDownloaded ?: video.playSource)
        }

        val spec = buildList {
            video.quality.takeIf { it.isNotBlank() }?.let { add(it) }
            video.filesize.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        if (spec.isNotEmpty()) {
            Spacer(Modifier.height(Dim.gapSm))
            Text(spec.joinToString(" · "), fontSize = Font.meta, color = tone.textMuted)
        }

        // 正文。默认折 1 行；展开后可看全文。
        if (video.description.isNotBlank()) {
            Spacer(Modifier.height(Dim.gap))
            BodyBlock(video.description)
        }

        // 「下载时自动改 MD5」开关放在下载按钮**上方** —— 它描述的是
        // 「这次下载会怎么处理文件」，属于下载前的设定。
        // 视频与图集 / 实况图都显示：图集会对落盘的每一张图（以及配对的
        // 实况视频）逐张改写。MD5 那一行只对视频有意义（单个文件的指纹），
        // 图集产物是目录，不显示。音频页不显示：主操作是下载 BGM。
        if (canDownload && !isAudio) {
            Spacer(Modifier.height(Dim.gapLg))
            if (!video.isGallery) {
                Text(
                    md5Line(video, tierIndex),
                    fontSize = Font.meta,
                    color = tone.textMuted,
                )
                Spacer(Modifier.height(Dim.gapSm))
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("下载时自动改 MD5", fontSize = Font.meta, color = tone.text)
                    Text(
                        if (rewriteMd5) {
                            if (video.isGallery) {
                                "下载完逐张改写：图片写元数据，视频无损重封装"
                            } else {
                                "下载完用 ffmpeg 无损重封装，换一个 MD5"
                            }
                        } else {
                            "关闭：文件按原样保存"
                        },
                        fontSize = Font.hint,
                        color = tone.textMuted,
                    )
                }
                Switch(
                    checked = rewriteMd5,
                    onCheckedChange = onToggleRewriteMd5,
                    enabled = !download.active,
                )
            }
            // 图集按作者分文件夹：放在下载区，下载前就能看到当前状态和实际落盘路径；
            // 设置页不再保留入口，避免两处状态看起来不同步。
            if (video.isGallery) {
                Spacer(Modifier.height(Dim.gap))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("图集按作者分文件夹", fontSize = Font.meta, color = tone.text)
                        Text(
                            if (galleryAuthorFolder) {
                                "保存到：下载 / 作者名 / 标题_01.jpg"
                            } else {
                                "保存到：下载 / 标题_01_作者.jpg（平铺，不建作者目录）"
                            },
                            fontSize = Font.hint,
                            color = tone.textMuted,
                        )
                    }
                    Switch(
                        checked = galleryAuthorFolder,
                        onCheckedChange = onToggleGalleryAuthorFolder,
                        enabled = !download.active,
                    )
                }
            }
        }

        Spacer(Modifier.height(Dim.gapLg))

        if (!canDownload) {
            Text(
                if (video.contentType == "preview") {
                    // 视频号：说清楚为什么没有下载按钮。微信内通常也不提供「保存视频」，
                    // 所以不给用户一个做不到的指引。
                    "视频号内容由微信客户端加密分发，本应用无法直接下载" +
                        "（微信内一般也没有「保存视频」入口）。"
                } else {
                    "这篇公众号是纯文字，没有可下载的图片或视频；正文可以直接复制。"
                },
                fontSize = Font.meta,
                lineHeight = 20.sp,
                color = tone.textMuted,
            )
        } else if (isAudio) {
            // 音频页只有一首 BGM 可下，不给档位、也不给「下载全部」
            PrimaryButton(
                text = if (download.active) "下载中…" else "下载 BGM",
                onClick = onDownloadBgm,
                enabled = !download.active,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
            ) {
                PrimaryButton(
                    text = if (download.active) "下载中…" else if (video.isGallery) "下载全部" else "下载",
                    onClick = { onDownload(tierSpec) },
                    enabled = !download.active,
                    modifier = Modifier.weight(1f),
                )
                // 图集才给「下载这张」：视频没有"第几张"的概念
                if (video.isGallery) {
                    TonalButton(
                        text = "下载第 ${page + 1} 张",
                        onClick = { onDownloadPage(page + 1, tierSpec) },
                        enabled = !download.active,
                    )
                }
                // 档位选择器放最右：它是次要操作，靠边不抢下载按钮的位置。
                // 只有一个档位等于没得选，不显示；图文 / 图集 / 实况图本身没有档位。
                if (video.tierList.size > 1) {
                    TierSelector(
                        tiers = video.tierList,
                        index = tierIndex,
                        enabled = !download.active,
                        onSelect = { tierIndex = it },
                    )
                }
            }
        }

        Spacer(Modifier.height(Dim.gap))

        // BGM：只有平台确实给了原声直链才显示。压缩成一行：歌名在左、下载小胶囊在右。
        if (video.bgmUrl.isNotBlank() && !isAudio) {
            val bgm = buildList {
                video.bgmTitle.takeIf { it.isNotBlank() }?.let { add(it) }
                video.bgmAuthor.takeIf { it.isNotBlank() }?.let { add(it) }
            }.joinToString(" · ")
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
            ) {
                Text(
                    "BGM：" + bgm.ifBlank { "原声" },
                    fontSize = Font.meta,
                    color = tone.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TonalButton(
                    text = "下载 BGM",
                    onClick = onDownloadBgm,
                    enabled = !download.active,
                )
            }
            Spacer(Modifier.height(Dim.gap))
        }

        // 次操作统一成浅蓝胶囊，并排一行，不再各自占满整行
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
        ) {
            TonalButton(
                text = "复制链接",
                onClick = onCopy,
                modifier = Modifier.weight(1f),
            )
            TonalButton(
                text = if (isAudio) "打开原音频" else "打开原视频",
                onClick = onOpenSource,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * 档位选择器：紧挨下载按钮的一个紧凑触发器，点开才是下拉列表。
 *
 * 为什么不做成一排常驻胶囊：档位文案是「720p · H.265 · 11.3 MB」这么长，
 * 两三枚就把一行占满，下载按钮会被挤得没地方。触发器上只放短的那一段
 * （如「720p ▾」），完整文案留在菜单项里 —— 细节只在真要选的时候才需要看。
 *
 * 半透明 + 主色文字：它是一个**次要**操作，视觉上要比下载主按钮安静，
 * 不该跟主按钮争注意力。
 */
@Composable
private fun TierSelector(
    tiers: List<com.ytdlp.android.engine.Tier>,
    index: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val fg = if (enabled) tone.accent else tone.textMuted
    Box {
        Row(
            Modifier
                // 宽度必须封顶：档位文案（如「1080p · H.265 · 88.0 MB」）偶尔会很长，
                // 不封顶它会把同一行的「复制链接」挤到换行、变成两行显示。
                // 这里只给触发器一个上限，完整文案照旧留给下拉菜单。
                .widthIn(max = 110.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(tone.accentSoft.copy(alpha = 0.5f))
                .clickable(enabled = enabled) { open = true }
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                shortTierLabel(tiers.getOrNull(index)?.label),
                fontSize = Font.meta,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("▾", fontSize = Font.meta, color = fg)
        }
        // 列表用半透明表面色 + 描边：所有平台的档位选择器都走这个组件，改这里即全局生效；
        // tonalElevation 归零，避免 Material3 再叠一层不透明底色把透明度吃掉。
        // 透明度比原先略高（0.88 → 0.80），但保留边框与阴影，让用户仍能看清菜单边界。
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            shape = RoundedCornerShape(Dim.radius),
            containerColor = tone.surface.copy(alpha = 0.80f),
            tonalElevation = 0.dp,
            shadowElevation = 6.dp,
            border = BorderStroke(1.dp, tone.border),
        ) {
            tiers.forEachIndexed { i, tier ->
                DropdownMenuItem(
                    text = {
                        Text(
                            tier.label,
                            fontSize = Font.meta,
                            color = if (i == index) tone.accent else tone.text,
                        )
                    },
                    onClick = {
                        onSelect(i)
                        open = false
                    },
                )
            }
        }
    }
}

/**
 * 「MD5」那一行显示什么。
 *
 * 抖音的解析结果里带平台自报的 file_hash，所以**下载前**就能显示；其他平台
 * （YouTube / B站 这类走 yt-dlp 的）不提供文件级摘要，只能等下载时算。
 * 优先显示**当前选中档位**那条 hash —— 用户选了哪一档，就该看哪一档的摘要。
 */
private fun md5Line(video: com.ytdlp.android.engine.Video, tierIndex: Int): String {
    val hash = video.tierList.getOrNull(tierIndex)?.hash.orEmpty().ifBlank { video.sourceMd5 }
    return if (hash.isNotBlank()) "MD5（平台自报）：$hash" else "MD5：下载完成后计算"
}

/**
 * 触发器上只放档位的短标签：完整文案「720p · H.265 · 11.3 MB」在按钮旁放不下。
 * 文案由引擎侧按「 · 」分段拼好，这里取第一段（也就是分辨率）。
 */
private fun shortTierLabel(label: String?): String =
    (label ?: "").substringBefore(" · ").ifBlank { "规格" }

/**
 * 正文块：折叠时只占 1 行，长文可展开/收起，并支持长按选择与一键复制。
 *
 * 微信文章的正文动辄上千字，全量铺开会把预览播放区顶下去，所以默认只显示一行；
 * 展开后可看全文。SelectionContainer 让用户能长按并拖动选择任意一段文字。
 * 复制按钮只复制正文本身（不含标题），和用户对「复制正文」的直觉一致。
 */
@Composable
private fun BodyBlock(text: String) {
    var expanded by remember(text) { mutableStateOf(false) }
    val context = LocalContext.current
    Column {
        SelectionContainer {
            Text(
                text,
                fontSize = Font.meta,
                lineHeight = 20.sp,
                color = tone.textMuted,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Dim.gap)) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "收起" else "展开", fontSize = Font.meta, color = tone.accent)
            }
            TextButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("正文", text))
            }) {
                Text("复制正文", fontSize = Font.meta, color = tone.accent)
            }
        }
    }
}

/**
 * 链接输入框。
 *
 * 为什么不用 Compose 的 OutlinedTextField：单行 TextField 里长链接超出输入框宽度后，
 * 拖动光标手柄到输入框外时文字不会继续跟着横向滚动，光标停在可见文字边缘（用户反馈）。
 * 这里改用系统原生 EditText：它自带的单行编辑行为就是「光标拖到哪、文字滚到哪」，
 * 与其它安卓应用一致；外观仍由外层 Compose 盒子画（圆角、边框、聚焦柔光）。
 */
@Composable
private fun LinkInput(
    url: String,
    onUrlChange: (String) -> Unit,
    onGo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val glow by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = tween(150),
        label = "input-glow",
    )
    val glowColor = tone.accent.copy(alpha = 0.15f)
    val shape = RoundedCornerShape(Dim.radiusSm)
    // AndroidView 的 update lambda 不是 @Composable，颜色要先在这里取成 Int
    val textColor = tone.text.toArgb()
    val hintColor = tone.textMuted.toArgb()
    val accentColor = tone.accent.toArgb()

    // AndroidView 的 factory / TextWatcher 只创建一次，用 rememberUpdatedState 防止
    // 闭包拿到旧的 url / 回调（否则输入删回原值时会被误判成「没变化」）。
    val currentUrl by rememberUpdatedState(url)
    val currentOnUrlChange by rememberUpdatedState(onUrlChange)
    val currentOnGo by rememberUpdatedState(onGo)

    Row(
        modifier
            .height(56.dp)
            .drawBehind {
                if (glow > 0f) {
                    val r = 3.dp.toPx()
                    drawRoundRect(
                        color = glowColor.copy(alpha = glowColor.alpha * glow),
                        topLeft = Offset(-r, -r),
                        size = Size(size.width + r * 2, size.height + r * 2),
                        cornerRadius = CornerRadius(Dim.radiusSm.toPx() + r),
                    )
                }
            }
            .clip(shape)
            .background(tone.surface)
            .border(1.dp, if (focused) tone.accent else tone.border, shape)
            .padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AndroidView(
            modifier = Modifier.weight(1f),
            factory = { ctx ->
                EditText(ctx).apply {
                    background = null
                    setPadding(0, 0, 0, 0)
                    isSingleLine = true
                    setHorizontallyScrolling(true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    imeOptions = EditorInfo.IME_ACTION_GO
                    includeFontPadding = false
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    setOnEditorActionListener { _, actionId, _ ->
                        if (actionId == EditorInfo.IME_ACTION_GO) {
                            currentOnGo()
                            true
                        } else {
                            false
                        }
                    }
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            val text = s?.toString().orEmpty()
                            if (text != currentUrl) currentOnUrlChange(text)
                        }
                    })
                    setOnFocusChangeListener { _, hasFocus -> focused = hasFocus }
                }
            },
            update = { edit ->
                edit.hint = "粘贴视频链接…"
                edit.setTextColor(textColor)
                edit.setHintTextColor(hintColor)
                edit.highlightColor = (accentColor and 0x00FFFFFF) or 0x47000000
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    edit.textCursorDrawable?.setTint(accentColor)
                }
                if (edit.text.toString() != url) {
                    edit.setText(url)
                    edit.setSelection(url.length)
                }
            },
        )
        if (url.isNotEmpty()) {
            IconButton(
                onClick = { onUrlChange("") },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "清空链接",
                    tint = tone.textMuted,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
