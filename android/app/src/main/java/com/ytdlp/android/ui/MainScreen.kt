package com.ytdlp.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ytdlp.android.engine.CookieStore
import com.ytdlp.android.engine.Download
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** 五个页签。用 enum 而不是下标，免得以后插页面时对不上号。 */
private enum class Tab(val label: String, val icon: ImageVector) {
    Parse("解析", Icons.Default.Search),
    History("历史", Icons.Default.List),
    Live("实况", Icons.Default.PhotoLibrary),
    Md5("MD5", Icons.Default.Fingerprint),
    Settings("设置", Icons.Default.Settings),
}

/**
 * 应用主框架：底部导航 + 三个页面 + 常驻的下载进度条。
 *
 * 网页端是「左侧竖排导航 + 主区域 + 底部进度条」。安卓上左侧导航要横向滑动
 * 才能碰到，改成底部导航更符合单手操作习惯；配色和组件形态仍沿用网页端的
 * 设计令牌，所以两端看起来是一家。
 */
@Composable
fun MainScreen(vm: AppViewModel) {
    var tab by rememberSaveable { mutableStateOf(Tab.Parse) }
    val download by vm.download.collectAsStateWithLifecycle()
    val license by vm.license.collectAsStateWithLifecycle()
    val needStoragePerm by vm.needStoragePermission.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // 激活成功 / 清除授权这类一次性提示，用底部提示条显示，不打断当前操作
    LaunchedEffect(license.notice) {
        license.notice?.let {
            snackbarHostState.showSnackbar(it)
            vm.consumeLicenseNotice()
        }
    }

    // 历史页点「重新解析」时，需要把用户带到解析页看结果
    val openParse by vm.openParse.collectAsStateWithLifecycle()
    LaunchedEffect(openParse) {
        if (openParse) {
            tab = Tab.Parse
            vm.consumeOpenParse()
        }
    }

    // 解析失败卡片点「去更新 / 去导入 Cookie」：切到设置页并直接为对应平台拉起文件选择器
    var settingsFocusCookie by remember { mutableStateOf<CookieStore.Platform?>(null) }
    val openSettings by vm.openSettings.collectAsStateWithLifecycle()
    LaunchedEffect(openSettings) {
        openSettings?.let {
            settingsFocusCookie = it
            tab = Tab.Settings
            vm.consumeOpenSettings()
        }
    }

    // 存储权限是跳到系统设置页手动开的，用户回来后必须重新检查一次，
    // 否则引导条会一直挂在那里（哪怕已经授权了）。
    // 退出前台时统一停掉所有内容音频（BGM / 视频原声 / 实况图内置声音 / 本地预览），
    // 由 ContentPlaybackCoordinator 统一分发，避免漏掉其中任何一路。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    ContentPlaybackCoordinator.pauseAll()
                }
                Lifecycle.Event.ON_RESUME -> {
                    vm.refreshStoragePermission()
                    // 跨天后回到前台补一次设备信息上报（当天已报过会直接跳过）
                    vm.reportDeviceInfoIfDue()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = tone.bg,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            Column {
                // 下载条压在导航栏上方：它在网页端是固定的底部条，
                // 安卓上放这里既不挡内容也不会被系统手势条遮住
                DownloadBar(
                    download,
                    onDismiss = vm::dismissDownload,
                    fallback = needStoragePerm,
                )
                NavigationBar(containerColor = tone.surface) {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = {
                                // 选中指示器自己画：M3 的 indicatorColor 只吃纯色，
                                // 给不了渐变。所以把自带指示器设成透明，在图标槽里
                                // 铺一个品牌渐变胶囊。未选中时同一个盒子留着占位，
                                // 这样切换时图标不会左右跳动。
                                Box(
                                    Modifier
                                        .size(width = 46.dp, height = 28.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .then(
                                            if (tab == t) Modifier.background(brandBrush)
                                            else Modifier
                                        ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        t.icon,
                                        contentDescription = t.label,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            },
                            label = { Text(t.label, fontSize = Font.hint) },
                            colors = NavigationBarItemDefaults.colors(
                                // 渐变胶囊上必须用白色，蓝色图标压在绿色上是看不清的
                                selectedIconColor = Color.White,
                                selectedTextColor = tone.accent,
                                indicatorColor = Color.Transparent,
                                unselectedIconColor = tone.textMuted,
                                unselectedTextColor = tone.textMuted,
                            ),
                        )
                    }
                }
            }
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner)) {
            // 页面切换改成淡入 + 轻微上移：原来 `when` 是硬切，从解析页跳到历史页
            // 会「啪」地换一整屏，找不到方向感。位移只有屏高的 1/20，
            // 是个方向暗示，不是动画表演。
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    (fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 20 }) togetherWith
                        fadeOut(tween(120))
                },
                label = "tab",
            ) { current ->
                when (current) {
                    Tab.Parse -> ParseScreen(vm)
                    Tab.History -> HistoryScreen(vm)
                    Tab.Live -> LiveScreen(vm)
                    Tab.Md5 -> Md5Screen(vm)
                    Tab.Settings -> SettingsScreen(
                        vm = vm,
                        focusCookie = settingsFocusCookie,
                        onFocusHandled = { settingsFocusCookie = null },
                    )
                }
            }

            // 授权框放在最外层：解析页拦截、设置页主动打开，都复用同一个
            LicenseDialog(
                state = license,
                onActivate = vm::activateLicense,
                onDismiss = vm::dismissLicenseDialog,
            )
        }
    }
}

/**
 * 下载完成提示条里显示什么文件名。
 *
 * 图集 / 实况图的产物是一个目录，state.path 是目录路径（可能是 /sdcard/Download），
 * 直接取最后一段只会显示「Download」。所以优先用本次实际写出的文件：
 * 同名配对的实况图片 + mp4 视作一项，多张图集则显示「第一张 等 N 个文件」。
 */
private fun savedFileName(state: Download): String {
    val names = state.files.map { it.substringAfterLast('/') }.filter { it.isNotBlank() }
    if (names.isEmpty()) return state.path.substringAfterLast('/')
    val stems = names.map { it.substringBeforeLast('.', it) }.distinct()
    return if (stems.size > 1) "${names.first()} 等 ${stems.size} 个文件" else names.first()
}

/**
 * 底部下载进度条，对应网页端的 .dl-bar。
 *
 * 三种形态：
 *   - 进行中：标签 + 百分比/速度/剩余
 *   - 还没拿到百分比（解析、建连阶段）：不确定态，条闪动 ——
 *     否则空条看起来像卡死
 *   - 完成 / 出错：显示结果，右侧给个关闭按钮让它消失
 *
 * 完成态改为轻量提示：下载完成后先完整停留 500ms 让用户看清完成状态与文件名，
 * 再从 1.0 到 0.0 匀速淡出整整 2000ms 并同步收起高度，平滑消失；这两段只从
 * 「下载完成」状态开始计时，不包含下载过程。出错仍保持常驻，由用户手动关闭。
 * 动画只围绕完成态，新任务到来时（isDone 变回 false）旧动画自动取消、恢复常态显示。
 */
@Composable
private fun DownloadBar(state: Download, onDismiss: () -> Unit, fallback: Boolean) {
    val visible = state.active || state.isDone || state.isError
    val alpha = remember { Animatable(1f) }

    LaunchedEffect(state.isDone) {
        if (state.isDone) {
            // 先保证完成态完整绘制出一帧，再停留 500ms，之后才开始 2000ms 的淡出；
            // 避免完成与消失挤在同一帧里，也留出缓冲让用户明确感知下载完成
            alpha.snapTo(1f)
            withFrameNanos { }
            delay(500)
            alpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 2000, easing = LinearEasing),
            )
            onDismiss()
        } else {
            alpha.snapTo(1f)
        }
    }

    if (!visible) return

    Box(
        Modifier
            .fillMaxWidth()
            // 外层负责淡出与裁剪，内层按当前透明度同步收高度，避免淡出结束后内容区突然跳一下
            .graphicsLayer {
                this.alpha = alpha.value
                clip = true
            }
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                // 前 80% 的时间里保持完整高度，只让整条均匀变淡；最后 20%（已经快看不见了）
                // 再收起高度，避免文件名和进度条提前被裁掉
                val collapse = (alpha.value / 0.2f).coerceIn(0f, 1f)
                val height = (placeable.height * collapse).roundToInt()
                layout(placeable.width, height) {
                    placeable.place(0, 0)
                }
            }
    ) {
        DownloadBarContent(state, onDismiss, fallback)
    }
}

@Composable
private fun DownloadBarContent(state: Download, onDismiss: () -> Unit, fallback: Boolean) {
    // 进行中铺品牌渐变（这是全应用最显眼的「标识位」），出错换 danger 纯色 ——
    // 失败不该长成品牌的样子，红得干脆才对
    val fill = if (state.isError) Modifier.background(tone.danger) else Modifier.background(brandBrush)
    val label = when (state.type) {
        "starting" -> "正在准备下载…"
        "progress" -> "正在下载"
        "processing" -> "正在合并音视频…"
        "done" -> "下载完成"
        "error" -> "下载失败"
        else -> ""
    }

    Column(
        Modifier
            .fillMaxWidth()
            .background(tone.surface)
            .padding(horizontal = Dim.screenPadding, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    fontSize = Font.meta,
                    fontWeight = if (state.isDone) FontWeight.SemiBold else FontWeight.Normal,
                    color = when {
                        state.isError -> tone.danger
                        else -> tone.text
                    },
                )
                // 第二行给出「还差什么信息」：出错给原因、完成给文件名、
                // 进行中给速度与剩余时间
                val detail = when {
                    state.isError -> state.message.lineSequence().firstOrNull().orEmpty()
                    // 未授权时产物落在应用私有目录，括号里说明一句，免得用户去相册/文件管理器找不到
                    state.isDone -> if (fallback) {
                        "${savedFileName(state)}（应用私有目录，相册和文件管理器看不到）"
                    } else {
                        savedFileName(state)
                    }
                    state.active -> listOfNotNull(
                        percentLabel(state.percent).takeIf { it.isNotBlank() },
                        formatSpeed(state.speed).takeIf { it.isNotBlank() },
                        formatEta(state.eta).takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    else -> ""
                }
                if (detail.isNotBlank()) {
                    Text(
                        detail,
                        fontSize = Font.hint,
                        color = if (state.isError) tone.danger else tone.textMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!state.active) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "关闭",
                        tint = tone.textMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // 进度条本体
        Box(
            Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(tone.surfaceHover)
        ) {
            if (state.active && state.percent == null) {
                // 不确定态：整条左右脉冲，表示「在干活但还不知进度」
                val transition = rememberInfiniteTransition(label = "dl")
                val alpha by transition.animateFloat(
                    initialValue = 0.3f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(1100),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "dl-alpha",
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .alpha(alpha)
                        .then(fill)
                )
            } else {
                val fraction = ((state.percent ?: if (state.isDone) 100.0 else 0.0) / 100.0)
                    .coerceIn(0.0, 1.0).toFloat()
                Box(
                    Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .then(fill)
                )
            }
        }
    }
}
