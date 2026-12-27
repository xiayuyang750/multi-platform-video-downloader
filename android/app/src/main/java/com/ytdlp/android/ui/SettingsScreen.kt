package com.ytdlp.android.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import com.ytdlp.android.LiveDiagActivity
import com.ytdlp.android.engine.CookieStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设置页：外观 / Cookie / 反馈 / 诊断 / 授权 / 更新 / 使用说明 / 关于。 */
@Composable
fun SettingsScreen(
    vm: AppViewModel,
    modifier: Modifier = Modifier,
    focusCookie: CookieStore.Platform? = null,
    onFocusHandled: () -> Unit = {},
) {
    val state by vm.settings.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    val themeMode by vm.themeMode.collectAsStateWithLifecycle()
    val license by vm.license.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val requestStorage = rememberStorageAccessRequest { vm.refreshStoragePermission() }

    // Cookie 用系统文件选择器挑，按平台分槽位存进应用私有目录（CookieStore）。
    // 选中后读取文本交给 vm.importCookies：格式校验 → 平台校验 → 智能合并 → 同步引擎。
    var cookieTarget by remember { mutableStateOf(CookieStore.Platform.TIKTOK) }
    val pickCookie = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        input.bufferedReader(Charsets.UTF_8).use { reader ->
                            // 最多读 5 MB（与 CookieStore 上限一致），防止误选大文件撑爆内存
                            val sb = StringBuilder()
                            val buf = CharArray(8192)
                            var total = 0
                            while (total < 5 * 1024 * 1024) {
                                val n = reader.read(buf)
                                if (n <= 0) break
                                sb.append(buf, 0, n)
                                total += n
                            }
                            sb.toString()
                        }
                    }.orEmpty()
                }.getOrDefault("")
            }
            vm.importCookies(cookieTarget, text)
        }
    }

    // 从解析失败卡片点「去更新 / 去导入 Cookie」进来：直接为对应平台拉起文件选择器
    LaunchedEffect(focusCookie) {
        val p = focusCookie ?: return@LaunchedEffect
        cookieTarget = p
        onFocusHandled()
        pickCookie.launch(arrayOf("text/plain", "*/*"))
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
        // 正常就是系统下载目录 / 相册，没必要占一张卡片反复解释；
        // 只有落到应用私有目录这种异常情况才提示原因，免得用户找不到文件。
        if (s.outputDirIsFallback) {
            Card {
                FieldLabel("保存位置")
                Spacer12()
                Hint(
                    "当前存到了应用私有目录，相册和文件管理器看不到" +
                        "（存到系统「下载」目录需要「所有文件访问权限」）。\n" +
                        "授予权限后，重新保存或下载才会落到系统「下载」目录。"
                )
                Spacer12()
                GhostButton(
                    text = "去授权",
                    onClick = requestStorage,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // 「图集按作者分文件夹」已移到解析页的下载区，下载前即可看到状态并切换。

        // ---- Cookie（分平台）----
        // 每个平台一个槽位：导入时校验格式与域名归属，再次导入按「域名+名称」智能
        // 合并替换（新过期时间覆盖旧值、其余保留），不会因为重导 TikTok 把 Instagram 盖掉。
        Card {
            FieldLabel("Cookie（分平台）")
            Spacer12()
            Hint(
                "用浏览器扩展导出 Netscape 格式的 cookies.txt（导出前确保已登录对应平台）。\n" +
                    "再次导入会智能合并：同名 Cookie 以过期时间更新的一份为准，其余保留；" +
                    "文件里不属于该平台的 Cookie 会被忽略。\n" +
                    "解析失败判定登录态失效后会标记「已失效」，重新导入对应平台即可清除。"
            )
            Spacer12()
            CookieStore.Platform.entries.forEach { p ->
                val st = state.cookies.firstOrNull { it.platform == p }
                val needReimport = st?.invalid == true ||
                    (st?.present != true && (st?.expired ?: 0) > 0)
                val statusText = if (st == null) {
                    "未导入"
                } else when {
                    !st.present && st.expired == 0 -> "未导入"
                    !st.present && st.expired > 0 ->
                        "已过期（${st.expired} 条全部过期），请重新导入"
                    st.invalid ->
                        "Cookie 已失效，请重新导入 · 已导入 ${st.count} 条" +
                            if (st.expired > 0) " · 已过期 ${st.expired} 条" else ""
                    st.sessionOnly ->
                        "已导入 ${st.count} 条 · 仅含会话 Cookie，可能已过期" +
                            if (st.expired > 0) " · 已过期 ${st.expired} 条" else ""
                    else ->
                        "已导入 ${st.count} 条" +
                            if (st.expired > 0) " · 已过期 ${st.expired} 条" else ""
                }
                val statusColor = when {
                    st == null || (!st.present && st.expired == 0) -> tone.textMuted
                    needReimport || (st != null && st.sessionOnly) -> tone.danger
                    else -> tone.accent
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dim.gapSm),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            p.label,
                            fontSize = Font.meta,
                            fontWeight = FontWeight.Medium,
                            color = tone.text,
                        )
                        Text(
                            statusText,
                            fontSize = Font.hint,
                            color = statusColor,
                        )
                    }
                    TonalButton(
                        text = when {
                            needReimport -> "重新导入"
                            st?.present == true -> "补充"
                            else -> "导入"
                        },
                        onClick = {
                            cookieTarget = p
                            pickCookie.launch(arrayOf("text/plain", "*/*"))
                        },
                    )
                    if (st?.hasFile == true) {
                        Text(
                            "清除",
                            fontSize = Font.hint,
                            color = tone.danger,
                            modifier = Modifier
                                .clickable { vm.clearCookies(p) }
                                .padding(horizontal = 4.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            Spacer12()
            Hint(
                "Instagram、TikTok 需要导入才能正常解析；\n" +
                    "YouTube 一般不用导入，遇到机器人验证时才会尝试使用（带 Cookie 可能降低画质）；\n" +
                    "X（推特）默认走备用链路，导入后优先走官方接口。"
            )
            if (state.cookies.any { it.hasFile }) {
                Spacer12()
                GhostButton(
                    text = "清除全部平台的 Cookie",
                    onClick = { vm.clearCookies(null) },
                    danger = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // ---- 反馈 ----
        // 引擎自检页的入口从这里删掉了：它是调试页，一进去会自动跑三条网络解析，
        // 用户看了只会以为应用卡死或偷跑流量。页面本身保留（调试版/adb 仍可打开），
        // 详见 AndroidManifest 里 ProbeActivity 的注释。
        Card {
            FieldLabel("遇到问题？")
            Spacer12()
            Hint("解析失败、下载报错、功能建议都可以反馈；写清平台和链接会更快定位。")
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

        // ---- 实况诊断（测试） ----
        Card {
            FieldLabel("实况诊断（测试）")
            Spacer12()
            Hint(
                "生成四种实况图测试样本，用来确认当前手机的系统相册支持哪种格式，" +
                    "并导出一份包含机型、系统版本与媒体库字段的诊断报告。"
            )
            Spacer12()
            GhostButton(
                text = "打开实况诊断",
                onClick = {
                    runCatching {
                        context.startActivity(Intent(context, LiveDiagActivity::class.java))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 授权 ----
        Card {
            FieldLabel("授权")
            Spacer12()
            Text(
                if (license.activated) "已激活 · 无次数限制"
                else "未激活 · 今日剩余免费解析 ${license.trialLeft} 次",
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
                    if (u.directApk) {
                        PrimaryButton(
                            text = "下载并安装",
                            onClick = vm::downloadUpdate,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        GhostButton(
                            text = "前往下载页",
                            onClick = { uriHandler.openUriSafe(u.url) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                is UpdateUi.Downloading -> {
                    Spacer12()
                    Text(
                        "正在下载 ${u.version}…",
                        fontSize = Font.body,
                        fontWeight = FontWeight.SemiBold,
                        color = tone.accent,
                    )
                    Spacer12()
                    if (u.percent >= 0) {
                        LinearProgressIndicator(
                            progress = { u.percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                            color = tone.accent,
                            trackColor = tone.border,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = tone.accent,
                            trackColor = tone.border,
                        )
                    }
                    Spacer12()
                    Hint(if (u.percent >= 0) "已下载 ${u.percent}%" else "正在下载，请稍候…")
                }

                is UpdateUi.Ready -> {
                    Spacer12()
                    Text(
                        "新版本 ${u.version} 已下载",
                        fontSize = Font.body,
                        fontWeight = FontWeight.SemiBold,
                        color = tone.accent,
                    )
                    Spacer12()
                    Hint(
                        if (u.needPermission) {
                            "请在系统设置中允许本应用「安装未知应用」，返回后再点下面的按钮。"
                        } else {
                            "点击安装，按系统提示确认即可，安装后原有数据会保留。"
                        }
                    )
                    Spacer12()
                    PrimaryButton(
                        text = "安装更新",
                        onClick = vm::installUpdate,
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
            // 下载完成待安装时也禁用「检查更新」：否则误触会重新检查并跳回「下载并安装」，
            // 让已经下好的安装包被绕过去、看起来白下了。
            val updateBusy = update is UpdateUi.Checking ||
                update is UpdateUi.Downloading ||
                update is UpdateUi.Ready
            GhostButton(
                text = when (update) {
                    is UpdateUi.Checking -> "检查中…"
                    is UpdateUi.Downloading -> "正在下载更新…"
                    is UpdateUi.Ready -> "新版本已下载，请先安装"
                    else -> "检查更新"
                },
                onClick = vm::checkUpdate,
                enabled = !updateBusy,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // ---- 使用说明 ----
        // 只保留各平台的解析方式和最必要的提示；保存路径、品牌细节、BGM 规则等
        // 长说明都已精简，避免设置页被大段小字淹没。
        Card {
            FieldLabel("使用说明")
            Spacer12()
            Hint(
                markedBold(
                    "**各平台怎么解析**\n" +
                        "抖音：公开接口直取视频 / 图集 / 实况图，失败时用内置浏览器兜底。\n" +
                        "小红书：内置浏览器读取，首次登录一次即可。\n" +
                        "微博：正文 / 头条用内置浏览器，视频页走 yt-dlp。\n" +
                        "快手：分享页直取视频 / 图集（实况仅保存静态图）；公众号：网页直读。\n" +
                        "X（推特）：备用链路，无需 Cookie。\n" +
                        "B站 / YouTube：yt-dlp 解析，分轨流下载后由 ffmpeg 合流。\n" +
                        "Instagram / TikTok：yt-dlp 解析，需要导入 Cookie。"
                )
            )
            Spacer12()
            Hint(
                markedBold(
                    "**其他**\n" +
                        "粘贴整段分享文案会自动提取链接；境外站点通常需要开启 VPN。\n" +
                        "文件保存到系统相册 / 下载目录；部分作品支持单独下载 BGM / 原声。\n" +
                        "实况页可合成实况图，按机型自动适配，底部「实况图合成方式（开发者）」可临时覆盖。"
                )
            )
        }

        // ---- 关于 ----
        Card {
            FieldLabel("关于")
            Spacer12()
            Hint(
                "解析与下载：抖音走公开接口，小红书用内置浏览器，快手直取分享页，" +
                    "微博正文用浏览器 / 视频页走 yt-dlp，X 走备用链路，其余平台由内置 yt-dlp 解析；" +
                    "合流使用内置 ffmpeg，YouTube 画质解锁使用内置 JS 运行时。\n" +
                    "实况图：vivo / iQOO、小米 / 红米 / POCO 已验证；OPPO / 一加 / realme 按 ColorOS 方案适配，" +
                    "其他品牌保守保存为同名图片 + 视频两个文件，不保证系统相册都识别为动态照片。\n" +
                    "相册写入权限只用于保存文件；应用只读取你主动选择的素材，不会遍历相册。\n" +
                    "反馈渠道打不开时可发邮件到 ${FEEDBACK_MAIL}。\n" +
                    "免责声明：本应用仅供学习与个人非商业使用，请勿用于大规模抓取、商业分发或侵权、违法用途；" +
                    "内容版权归原平台与原作者所有。"
            )
        }
    }
}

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
