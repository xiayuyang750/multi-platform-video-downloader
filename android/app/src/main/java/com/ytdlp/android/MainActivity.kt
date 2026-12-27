package com.ytdlp.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ytdlp.android.ui.AppViewModel
import com.ytdlp.android.ui.MainScreen
import com.ytdlp.android.ui.YtdlpTheme

/**
 * 正式界面的入口。
 *
 * enableEdgeToEdge 让内容铺到状态栏/导航栏下方，配合 Scaffold 的
 * contentWindowInsets 自动留出安全边距 —— Android 15 起状态栏颜色 API
 * 已废弃，这是当前推荐做法。
 */
class MainActivity : ComponentActivity() {

    /** 待处理的分享链接。onNewIntent 和 onCreate 都可能写入，用 State 让界面感知。 */
    private var sharedUrl by mutableStateOf<String?>(null)

    /** 硬拦截原因（签名不符 / 注入框架 / 调试器）；非空时整个应用不可用。 */
    private var blockedReason by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        sharedUrl = extractUrl(intent)

        // v2.2.2 防逆向：签名不符、注入框架（Frida/Xposed 等）、调试器附加直接拦截，
        // 不进入任何业务界面；onResume 会再复查一次，运行中被附加也能拦住。
        blockedReason = SecurityGuard.hardBlockReason(applicationContext).ifBlank { null }

        setContent {
            val reason = blockedReason
            if (reason != null) {
                YtdlpTheme { SecurityBlockScreen(reason) }
                return@setContent
            }
            // ViewModel 必须比 YtdlpTheme 先取到：外观偏好在 VM 里，而主题是
            // 整个界面的最外层包装。顺序反了就拿不到状态，切换外观不会生效。
            val vm: AppViewModel = viewModel()
            val themeMode by vm.themeMode.collectAsStateWithLifecycle()

            YtdlpTheme(mode = themeMode) {
                // 别人分享链接过来时，直接填进输入框并自动解析 ——
                // 用户点「分享」的意图本来就是「我要处理这个链接」，
                // 再多点一次「解析」是多余的。
                LaunchedEffect(sharedUrl) {
                    sharedUrl?.let { url ->
                        vm.onUrlChange(url)
                        vm.parse()
                        sharedUrl = null
                    }
                }

                MainScreen(vm)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (blockedReason != null) return
        val reason = SecurityGuard.hardBlockReason(applicationContext, refresh = true)
        if (reason.isNotBlank()) blockedReason = reason
    }

    /** singleTop 模式下再次分享会走这里，而不是重建 Activity。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sharedUrl = extractUrl(intent)
    }

    private fun extractUrl(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
        return firstUrl(text)
    }
}

/** 硬拦截时的全屏提示界面。 */
@androidx.compose.runtime.Composable
private fun SecurityBlockScreen(reason: String) {
    androidx.compose.foundation.layout.Box(
        modifier = androidx.compose.ui.Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        androidx.compose.material3.Text(
            reason,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

/**
 * 从一段文本里挑出第一个链接。
 *
 * 为什么不能直接用整段文本：分享出来的内容常常是
 * 「【标题】 作者 https://...」这种带前后缀的形式，
 * 直接当 URL 解析必然失败。也不能简单按空格切 —— 分享文本常带换行。
 */
internal fun firstUrl(text: String): String? {
    val match = Regex("""https?://\S+""").find(text) ?: return null
    // 中文标点常被连着抓进来（例如「看这个 https://x.com/a/status/1，很有意思」），
    // 它们不是 URL 的一部分，要剪掉；英文句末的点同理，但域名里的点要留，
    // 所以只从末尾逐个剥掉标点，剥到非标点为止。
    return match.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '"', '\'',
        '。', '，', '、', '；', '：', '！', '？', '）', '】', '」', '』', '《', '》')
}
