package com.ytdlp.android.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ytdlp.android.BuildConfig
import com.ytdlp.android.FeedbackActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 设置页：保存位置 + Cookie + 诊断入口。对应网页端的第三个视图。 */
@Composable
fun SettingsScreen(vm: AppViewModel, modifier: Modifier = Modifier) {
    val state by vm.settings.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    val themeMode by vm.themeMode.collectAsStateWithLifecycle()
    val license by vm.license.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()

    // Cookie 用系统文件选择器挑，但**不**把 SAF 的 URI 交给引擎 ——
    // yt-dlp 走的是普通文件 API，读不了 content:// 这种 URI。
    // 所以选完立刻把内容拷进应用私有目录，再把这个真实路径交给引擎。
    val pickCookie = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val copied = withContext(Dispatchers.IO) {
                runCatching {
                    val dest = File(context.filesDir, "cookies.txt")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        dest.outputStream().use { output -> input.copyTo(output) }
                    }
                    dest.absolutePath
                }.getOrNull()
            }
            if (copied == null) {
                vm.setCookiesFile("") // 读失败就保持原样，提示会由空路径触发
            } else {
                vm.setCookiesFile(copied)
            }
        }
    }

    // 一次性提示显示完就清掉，避免转屏后又弹一次
    LaunchedEffect(state.notice) {
        if (state.notice != null) {
            kotlinx.coroutines.delay(2500)
            vm.consumeNotice()
        }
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
            "设置",
            style = MaterialTheme.typography.titleLarge,
            color = tone.text,
        )

        if (state.notice != null) {
            Card {
                Text(state.notice!!, fontSize = Font.body, color = tone.accent)
            }
        }

        // ---- 外观 ----
        // 放在「正在读取设置」那个提前 return 之前：外观是纯 UI 偏好，
        // 不依赖引擎，没道理等 Python 那趟往返回来才让用户看到。
        Card {
            FieldLabel("外观")
            Spacer12()
            Row(horizontalArrangement = Arrangement.spacedBy(Dim.gapSm)) {
                ThemeMode.entries.forEach { m ->
                    SelectChip(
                        label = m.label,
                        selected = themeMode == m,
                        onClick = { vm.setThemeMode(m) },
                    )
                }
            }
        }

        val s = state.settings
        if (s == null) {
            Text("正在读取设置…", fontSize = Font.meta, color = tone.textMuted)
            return@Column
        }

        // ---- 保存位置 ----
        Card {
            FieldLabel("保存位置")
            Spacer12()
            Text(
                s.outputDir,
                fontSize = Font.meta,
                color = tone.text,
            )
            // 正常情况只给路径，不再解释一遍：解析页的授权引导已经把「存哪、
            // 为什么」说完了，这里再说就是重复。
            // 只有真落到私有目录时才说明原因 —— 那正是用户会疑惑「文件去哪了」的时候。
            if (s.outputDirIsFallback) {
                Spacer12()
                Hint(
                    "现在用的是应用私有目录：系统「下载」目录（${s.preferredDir}）" +
                        "要存储权限才写得进去。\n" +
                        "私有目录里的文件用文件管理器看不到，只能通过应用内分享导出。"
                )
            }
        }

        // ---- 图集保存位置 ----
        // 和实况页的「生成单文件动态照片」一样是二选一开关：开着时按作者名
        // 建子目录（历史行为），关掉后所有图片平铺在下载根目录。
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "图集按作者分文件夹",
                        fontSize = Font.body,
                        fontWeight = FontWeight.Medium,
                        color = tone.text,
                    )
                    Text(
                        if (s.galleryAuthorFolder) {
                            "下载 / 作者名 / 标题_01.jpg"
                        } else {
                            "下载 / 标题_01_作者.jpg（不建作者子目录）"
                        },
                        fontSize = Font.hint,
                        color = tone.textMuted,
                    )
                }
                Switch(
                    checked = s.galleryAuthorFolder,
                    onCheckedChange = { vm.setGalleryAuthorFolder(it) },
                )
            }
        }

        // ---- Cookie ----
        Card {
            FieldLabel("Cookie 文件")
            Spacer12()
            Text(
                if (s.cookiesPresent) "已导入：${s.cookiesFile}" else "未导入",
                fontSize = Font.meta,
                color = if (s.cookiesPresent) tone.text else tone.textMuted,
            )
            Spacer12()
            Hint(
                "Instagram、TikTok 需要它 —— 这两个不登录就解析不了。\n" +
                    "小红书不需要它：它走应用内置浏览器，首次解析时会弹登录页，" +
                    "在应用里登录一次即可（代价是电脑端网页版会被挤下线）。\n" +
                    "X（推特）不必导入 —— 官方接口走不通时会自动走备用链路，不登录也能解析；" +
                    "导入则优先走官方接口。\n" +
                    "YouTube 反而不能用（会把画质从 1080p 降到 360p）。\n" +
                    "导出方法：用浏览器扩展导出 Netscape 格式的 cookies.txt，" +
                    "导出前确保处于登录状态。"
            )
            Spacer12()
            Row(horizontalArrangement = Arrangement.spacedBy(Dim.gap)) {
                GhostButton(
                    text = if (s.cookiesPresent) "重新导入" else "导入 Cookie",
                    onClick = { pickCookie.launch(arrayOf("text/plain", "*/*")) },
                    modifier = Modifier.weight(1f),
                )
                if (s.cookiesPresent) {
                    GhostButton(
                        text = "清除",
                        onClick = { vm.setCookiesFile("") },
                        danger = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // ---- 反馈 ----
        // 引擎自检页的入口从这里删掉了：它是调试页，一进去会自动跑三条网络解析，
        // 用户看了只会以为应用卡死或偷跑流量。页面本身保留（调试版/adb 仍可打开），
        // 详见 AndroidManifest 里 ProbeActivity 的注释。
        Card {
            FieldLabel("遇到问题？")
            Spacer12()
            Hint(
                "解析不了、下载报错、界面不对劲，这些当然可以反馈；" +
                    "但不只是报错 —— 觉得哪里不好用、想加什么功能、有更好的做法，也都可以说。\n" +
                    "平台和链接写清楚的话，我复现会快很多。"
            )
            Spacer12()
            PrimaryButton(
                text = "意见反馈",
                onClick = {
                    runCatching {
                        context.startActivity(Intent(context, FeedbackActivity::class.java))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 抖音解析不了？ ----
        // 给抖音兜底链路失败留一个出口。风控挡的是这个应用、不是那条作品，所以除了
        // 「过一会儿再试」，还能给用户一个只做抖音的专用工具 —— 它走的是另一条链路。
        Card {
            FieldLabel("抖音解析不了？")
            Spacer12()
            Hint(
                "正常链接一般在 10 秒内就有结果。同一条作品反复失败，多半是抖音的风控在挡，" +
                    "过一段时间再解析通常就好。\n" +
                    "一直不行的话，可以试试另一个只做抖音的下载工具（作者的另一个项目），" +
                    "它走的链路和这里不一样："
            )
            Spacer12()
            GhostButton(
                text = "下载备用 app（抖音下载器）",
                onClick = { uriHandler.openUriSafe(DOUYIN_TOOL_URL) },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 授权 ----
        Card {
            FieldLabel("授权")
            Spacer12()
            Text(
                if (license.activated) "已激活 · 无次数限制"
                else "未激活 · 剩余免费解析 ${license.trialLeft} 次",
                fontSize = Font.body,
                fontWeight = FontWeight.SemiBold,
                color = if (license.activated) tone.accent else tone.text,
            )
            Spacer12()
            GhostButton(
                text = if (license.activated) "更换密钥" else "输入密钥",
                onClick = vm::openLicenseDialog,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer12()
            Hint(
                "一个密钥绑定一台手机。换手机时可在开发者处解绑，不必重新购买。\n" +
                    "已激活的设备离线也能用；只有被停用或换绑时才会重新要求激活。"
            )
            Spacer12()
            Hint(
                "授权验证由 Cloudflare Workers 提供。国内网络无法直接访问，\n" +
                    "首次输入密钥激活时需要开启 VPN；激活成功后日常使用不再需要。"
            )
            Spacer12()
            GhostButton(
                text = "激活需要 VPN？下载加速器",
                onClick = { uriHandler.openUriSafe(VPN_TOOL_URL) },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer12()
            Hint("网盘分享页，提取码 ${VPN_TOOL_CODE}。")
        }

        // ---- 版本更新 ----
        Card {
            FieldLabel("版本更新")
            Spacer12()
            Text(
                "当前版本 ${BuildConfig.VERSION_NAME}",
                fontSize = Font.meta,
                color = tone.textMuted,
                // 测试入口：长按版本号清掉授权与试用计数，回到「刚装好」的状态。
                // 正式对外发布前可以删掉这一段。
                modifier = Modifier.pointerInput(Unit) {
                    detectTapGestures(onLongPress = { vm.resetLicenseForTest() })
                },
            )

            when (val u = update) {
                is UpdateUi.Checking -> {
                    Spacer12()
                    Text("正在检查…", fontSize = Font.meta, color = tone.textMuted)
                }

                is UpdateUi.Available -> {
                    Spacer12()
                    Text(
                        "发现新版本 ${u.version}",
                        fontSize = Font.body,
                        fontWeight = FontWeight.SemiBold,
                        color = tone.accent,
                    )
                    if (u.notes.isNotBlank()) {
                        Spacer12()
                        // 版本说明可能很长，截断到 300 字，避免把设置页撑爆
                        Hint(u.notes.take(300))
                    }
                    Spacer12()
                    GhostButton(
                        text = "前往下载",
                        onClick = { uriHandler.openUriSafe(u.url) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                is UpdateUi.UpToDate -> {
                    Spacer12()
                    Text(
                        "已是最新版本",
                        fontSize = Font.meta,
                        color = tone.accent,
                    )
                }

                is UpdateUi.Failed -> {
                    Spacer12()
                    // 网络失败也如实说明原因（用户明确要求），不要吞掉
                    Text(
                        u.reason,
                        fontSize = Font.meta,
                        lineHeight = 20.sp,
                        color = tone.danger,
                    )
                }

                is UpdateUi.Idle -> Unit
            }

            Spacer12()
            GhostButton(
                text = if (update is UpdateUi.Checking) "检查中…" else "检查更新",
                onClick = vm::checkUpdate,
                enabled = update !is UpdateUi.Checking,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 使用说明 ----
        // 原先散落在解析页 / 实况页的那些小字说明统一收在这里：
        // 解析页因此能把预览区整体上移，实况页也能在不滚动的情况下点到
        // 「合成并保存」。这里保留完整含义，并补充了自动配对、单文件模式等细节。
        Card {
            FieldLabel("使用说明")
            Spacer12()
            Hint(
                markedBold(
                    "**解析与下载**\n" +
                        "直接在输入框粘贴整段分享文案即可，应用会自动提取其中的链接。" +
                        "支持 YouTube / B站 / 抖音 / 快手 / TikTok / X / Instagram / " +
                        "小红书 / 微博 / 公众号 等平台（实际能识别多少由内置解析引擎决定）。\n" +
                        "境外站点（YouTube、X、Instagram、TikTok）通常需要开启 VPN；" +
                        "抖音、快手、小红书、微博、公众号走境内链路，不需要 VPN。" +
                        "抖音 / 小红书的部分内容会用内置浏览器读取，等待几秒属于正常。"
                )
            )
            Spacer12()
            Hint(
                markedBold(
                    "**图集保存位置**\n" +
                        "开启「图集按作者分文件夹」时，图片保存到「下载 / 作者名 / 标题_01.jpg」；" +
                        "关闭后直接保存到「下载 / 标题_01_作者.jpg」，不再创建作者子目录，" +
                        "作者昵称会追加在「标题_序号」之后，不同作者的同名作品也不会互相覆盖。\n" +
                        "实况图始终是「图片 + 同名视频」两个文件，请不要手动改名 —— " +
                        "相册靠同名配对识别动效。"
                )
            )
            Spacer12()
            Hint(
                markedBold(
                    "**BGM（背景音乐）**\n" +
                        "解析结果里出现「下载 BGM」时，表示平台提供了原声直链。" +
                        "BGM 单独下载，不影响视频 / 图集。\n" +
                        "如果平台给出了实际歌曲信息，界面与文件名会显示「歌曲名 · 演唱者」；" +
                        "只有原声时显示「@某某创作的原声」或「作品标题 - 作者 - 原声」。\n" +
                        "不是每条作品都有 BGM：平台未下发音频地址、或作者关闭下载时不会显示该按钮。"
                )
            )
            Spacer12()
            Hint(
                markedBold(
                    "**实况图合成**\n" +
                        "视频必选，图片可选。不选图片时会自动从视频的时长中点抽一帧当封面；" +
                        "如果视频同目录已有同名图片（本应用下载的实况图就是 01.jpg + 01.mp4），" +
                        "会优先复用这张原图，比从视频抽帧清晰得多。\n" +
                        "选了图片时只校验画幅比例（宽高比），分辨率不同没关系；比例不同会导致" +
                        "相册播放时画面跳变。文件名留空时自动用「素材名_实况」，保存时再拼时间，" +
                        "例如 xxx_实况_20261024_101530.jpg。原件全程不动，成品另存到下载目录。\n" +
                        "「生成单文件动态照片」关闭（默认）：生成同名的一图一视频，vivo / 红米" +
                        "实测可用；打开：生成一个 .jpg，视频嵌在文件末尾并用 XMP 声明，小米 HyperOS " +
                        "官方支持，OPPO（含一加 / realme）、华为 / 荣耀、原生 Android 按规范实现但" +
                        "尚未真机实测；vivo 相册不读 XMP，建议保持关闭。"
                )
            )
        }

        // ---- 关于 ----
        Card {
            FieldLabel("关于")
            Spacer12()
            // 这里刻意写全：解析下载只是 yt-dlp，但整个链路远不止它 ——
            // 合流、画质解锁、抖音、X 备用链路各有各的实现，只说「由 yt-dlp 完成」
            // 既不准确，也让用户遇到问题时不知道该往哪个方向想。
            Hint(
                // 支持范围放最前面：这是用户最需要先知道的一条，比技术栈重要得多。
                "抖音、小红书的图文、图集、实况图都已支持（实况图会存成「图片 + 同名视频」两个文件）。\n" +
                    "关于实况图在相册里的显示：目前只在一台 vivo 手机上实测通过 —— " +
                    "相册能不能把它认成会动的实况图，取决于各品牌系统里那个「动态照片」字段叫什么，" +
                    "各家并不统一，所以其他品牌不保证相册能识别。" +
                    "但图片和视频两个文件一定会完整保存，任何手机都能正常查看和播放。\n" +
                    "另外：实况图要在相册里生效，需要把文件存进系统公共目录（也就是要授予存储权限）；" +
                    "没有权限时会存进应用私有目录，那里相册看不到。\n" +
                    // 「由 yt-dlp 完成」不能一棒子打死：抖音、小红书、X 各有自己的链路
                    "其他平台的解析与下载由内置的 yt-dlp 完成；音视频合流用随包分发的自编译 ffmpeg；" +
                    "YouTube 的画质解锁靠自编译的 JS 运行时。\n" +
                    "抖音走公开接口直取 —— 无需签名与登录，浏览器模式仅在接口失效时兜底；" +
                    "小红书走应用内置浏览器 —— 首次登录一次即可，不必导出 Cookie（代价是电脑端网页版会被挤下线）；" +
                    "X 在官方接口失效时走备用链路。\n" +
                    "反馈渠道打不开时可以发邮件到 ${FEEDBACK_MAIL}，记得备注主题或来意。"
            )
            Spacer12()
            Hint(
                markedBold(
                    "**相册权限提示**\n" +
                        "把文件存进相册，只需要「写入」；读取整个相册是另一回事。" +
                        "如果有 App 以保存视频为名，要求「读取全部照片」，先想想它是不是真的需要。" +
                        "本应用只在你要选择素材（改 MD5 / 合成实况）时，通过系统选择器读取你" +
                        "选中的那一个文件，不会遍历你的相册。"
                )
            )
            Spacer12()
            // 下面两段是「科普」：用户最容易在这两处犯迷糊 —— 为什么同样 1080p 体积
            // 差一倍、为什么改完 MD5 画质没变。第一行加粗当小标题用。
            Hint(
                markedBold(
                    "**清晰度、编码与体积**\n" +
                        "同样标着 1080p，体积可能差出一倍 —— 差的是**编码与码率**，不是分辨率。" +
                        "H.264 兼容性最好、体积偏大；H.265 同样画质下体积小得多，但部分老机型" +
                        "硬解不了（下到这类文件，换个播放器可能黑屏或只有声音）；AV1 体积更小，" +
                        "能放的设备更少。\n" +
                        "档位标签已经把分辨率和编码写明（形如 720p · H.265 · 37.4 MB），按你要" +
                        "用的设备挑；拿不准就选 H.264 那一档。抖音用的是平台下发的档位，" +
                        "B站 / YouTube 这类音视频分开给的站点，由内置的 yt-dlp 选流、再用 " +
                        "ffmpeg 合成一个文件。"
                )
            )
            Spacer12()
            Hint(
                markedBold(
                    "**MD5**\n" +
                        "MD5 是整份文件的指纹（一串 32 位十六进制）。平台常用它判断「这份文件" +
                        "是不是已经有人传过」，所以换掉指纹，同一份内容就会被当成一份新文件。\n" +
                        "改写用的是 ffmpeg 无损重封装（不重编码，画质不变），只会在元数据里" +
                        "写一个随机串。代价是文件要被完整重写一遍，大文件会等几秒到十几秒。\n" +
                        "改的是**容器里的元数据，不动画面**：视频往 mp4 的 comment 里写一个随机" +
                        "串，图片写进 PNG 的 tEXt 块或 JPEG 的 COM 段 —— **音视频一个字节都没有" +
                        "重编码**，画质零损失，产物也仍然是完全规范的文件，播放器和相册照常识别。\n" +
                        "所以改完前后体积只差几十字节，大小看着几乎没变是对的。操作在底部" +
                        "「MD5」页签，全程另存副本，原文件不会被改动。"
                )
            )
        }
    }
}

/** 抖音下载器的发布页。它是作者的另一个项目，只处理抖音 —— 遇到风控时的备用出口。 */
private const val DOUYIN_TOOL_URL =
    "https://github.com/xiayuyang750/watermark-tool/releases/tag/v0.4.0"

/**
 * VPN 加速器的分享链接与提取码。
 *
 * 为什么需要它：授权验证跑在 Cloudflare Workers 上，国内网络直连不了。
 * 用户第一次激活必须先开 VPN，而「没有 VPN 就下载不了 VPN」是个死循环，
 * 所以这个入口必须放在国内打得开的地址上 —— GitHub 在国内打不开，故用网盘分享。
 */
private const val VPN_TOOL_URL = "https://wwbuo.lanzouq.com/iTELV4claq7g"
private const val VPN_TOOL_CODE = "8888"

/** 与 Windows 端保持一致（main.py 的 FEEDBACK_MAIL）。 */
private const val FEEDBACK_MAIL = "xiayuyang750@gmail.com"
