package com.ytdlp.android.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ytdlp.android.BuildConfig
import com.ytdlp.android.DownloadKeepAliveService
import com.ytdlp.android.SecurityGuard
import com.ytdlp.android.engine.CookieStore
import com.ytdlp.android.engine.DeviceProfile
import com.ytdlp.android.engine.DeviceProfileStore
import com.ytdlp.android.engine.Download
import com.ytdlp.android.engine.DownloadItem
import com.ytdlp.android.engine.Engine
import com.ytdlp.android.engine.LivePhotoStrategy
import com.ytdlp.android.engine.Settings
import com.ytdlp.android.engine.UpdateChecker
import com.ytdlp.android.engine.Video
import com.ytdlp.android.engine.WeiboParser
import com.ytdlp.android.firstUrl
import com.ytdlp.android.license.DeviceId
import com.ytdlp.android.license.LicenseApi
import com.ytdlp.android.license.LicenseStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** 转 JPEG 时要带过去的 EXIF 字段：拍摄参数、机型、方向，以及宽高。 */
private val EXIF_COPY_TAGS = listOf(
    ExifInterface.TAG_MAKE,
    ExifInterface.TAG_MODEL,
    ExifInterface.TAG_LENS_MAKE,
    ExifInterface.TAG_LENS_MODEL,
    ExifInterface.TAG_DATETIME,
    ExifInterface.TAG_DATETIME_ORIGINAL,
    ExifInterface.TAG_EXPOSURE_TIME,
    ExifInterface.TAG_F_NUMBER,
    ExifInterface.TAG_ISO_SPEED_RATINGS,
    ExifInterface.TAG_EXPOSURE_PROGRAM,
    ExifInterface.TAG_EXPOSURE_MODE,
    ExifInterface.TAG_FOCAL_LENGTH,
    ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
    ExifInterface.TAG_METERING_MODE,
    ExifInterface.TAG_FLASH,
    ExifInterface.TAG_WHITE_BALANCE,
    ExifInterface.TAG_SCENE_CAPTURE_TYPE,
    ExifInterface.TAG_COLOR_SPACE,
    ExifInterface.TAG_SENSING_METHOD,
    ExifInterface.TAG_SOFTWARE,
    ExifInterface.TAG_ORIENTATION,
    ExifInterface.TAG_IMAGE_WIDTH,
    ExifInterface.TAG_IMAGE_LENGTH,
    ExifInterface.TAG_PIXEL_X_DIMENSION,
    ExifInterface.TAG_PIXEL_Y_DIMENSION,
)

/** 解析页的状态。各态互斥，用 sealed 比「一个 result + 一堆 bool」更难写错。 */
sealed interface ParseUi {
    data object Idle : ParseUi
    /**
     * 正在解析。
     *
     * @param hint 这一轮走的是哪条链路。三条链路的耗时和失败原因完全不同，
     *   统一说「正在解析」会让人误以为卡住：X 走的是第三方服务（要出网），
     *   抖音/小红书/微博要拉内置浏览器，其余走内置引擎。
     */
    data class Loading(val hint: String = "") : ParseUi
    data class Done(val video: Video) : ParseUi
    /**
     * 解析失败。
     *
     * @param cookiePlatform 与 Cookie 有关的失败会带上平台，界面据此显示「去更新 / 去导入 Cookie」
     * @param cookieInvalid 已导入但登录态失效（cookie_invalid）
     * @param cookieMissing 还没导入 / 文件丢失（cookie_missing）
     */
    data class Failed(
        val message: String,
        val cookiePlatform: CookieStore.Platform? = null,
        val cookieInvalid: Boolean = false,
        val cookieMissing: Boolean = false,
    ) : ParseUi

    /**
     * 需要走浏览器模式（抖音、小红书）。
     * 界面收到它就去拉起对应的 WebView 解析页，解析完再回调
     * [onDouyinResult] 或 [onXhsResult]。
     *
     * @param kind 用哪个解析页：`douyin` / `xhs`，来自引擎的 `webview_kind`。
     */
    data class NeedBrowser(
        val url: String,
        val message: String,
        val kind: String = "douyin",
    ) : ParseUi
}

/** 历史页的状态。platform 为 null 表示「全部」标签。 */
data class HistoryUi(
    val loading: Boolean = true,
    val items: List<Video> = emptyList(),
    val platform: String? = null,
) {
    /** 按平台分组计数，用于页签上的徽章 */
    val counts: Map<String, Int> get() = items.groupingBy { it.platform }.eachCount()

    /** 当前标签下要显示的条目 */
    val visible: List<Video>
        get() = if (platform == null) items else items.filter { it.platform == platform }
}

data class SettingsUi(
    val loading: Boolean = true,
    val settings: Settings? = null,
    /** 各平台 Cookie 的导入状态（分平台存储，见 CookieStore） */
    val cookies: List<CookieStore.Status> = emptyList(),
    /** 一次性提示（如「目录已更新」），显示后由界面调 consumeNotice 清掉 */
    val notice: String? = null,
)

/**
 * 授权状态。
 *
 * 未激活时每天给 3 次免费解析（跨天按本地日期重置，见 LicenseStore）；
 * 当天用完后 [dialog] 变 true，界面弹输入密钥的框。
 * 已激活时 [trialLeft] 不再有意义，界面按 [activated] 显示。
 */
data class LicenseUi(
    val activated: Boolean = false,
    val trialLeft: Int = LicenseStore.TRIAL_TOTAL,
    val dialog: Boolean = false,
    val working: Boolean = false,
    val error: String = "",
    /** 上次成功用过的密钥。弹框时预填，省得用户重新翻聊天记录 */
    val savedKey: String = "",
    val notice: String? = null,
)

/** MD5 流程的三个阶段：选媒体 → 详情 → 结果。 */
enum class Md5Stage { Entry, Detail, Result }

/** 详情页 / 结果页要展示的那一份媒体。 */
data class Md5FileUi(
    /** 详情页里是缓存中的原件副本；结果页里是改后的成品 */
    val path: String,
    /** video / image */
    val kind: String,
    val name: String,
    val size: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    /** 详情页 = 原件的 MD5；结果页 = 改后的 MD5 */
    val md5: String,
    /** 改之前的 MD5。只有结果页非空 */
    val md5Before: String = "",
    /** 改之前的大小。结果页要把旧值划掉、新值跟在后面，所以得记住旧的那一份 */
    val sizeBefore: Long = 0,
)

/**
 * MD5 页的状态：一条「选媒体 → 详情 → 结果」的流程，外加一份「已下载视频」次要列表。
 *
 * 流程状态放 ViewModel 而不是界面里：一是改写要等几秒到十几秒，转屏或界面重建
 * 不该把它打断；二是「选中的是哪一份、改到哪一步了」本来就不属于某一屏的临时状态。
 */
data class Md5Ui(
    val loading: Boolean = true,
    /** 已下载、且文件还躺在原地的产物。点一条会进同一条流程 */
    val items: List<DownloadItem> = emptyList(),
    val stage: Md5Stage = Md5Stage.Entry,
    val picked: Md5FileUi? = null,
    val result: Md5FileUi? = null,
    /** 复制 / 探测 / 改写 / 保存进行中，界面据此禁用按钮 */
    val working: Boolean = false,
    /** 出错说明（读不到文件、改写失败…），界面直接显示原文 */
    val error: String = "",
    /** 一次性提示（如「已保存到 …」），显示后由界面调 consumeMd5Notice 清掉 */
    val notice: String? = null,
)

/**
 * 实况图合成方式。
 *
 * [AUTO] 跟随 [DeviceProfile] 的品牌自动策略（A / C / D / E 之一）；
 * A–E 与实况诊断页的五类候选样本一一对应（E 为 OPPO / 一加 / realme 的
 * O Live Photo 单文件方案）；这些只在合成页底部的开发者选项里临时覆盖测试，
 * 普通用户界面不暴露。
 */
enum class LiveSynthMode(val code: String, val desc: String) {
    AUTO("自动", "跟随品牌自动策略"),
    A("A", "同名双文件（不写厂商字段）"),
    B("B", "同名双文件 + live_photo 字段（无尾段）"),
    C("C", "同名双文件 + vivo 尾段 + live_photo 字段"),
    D("D", "单文件 Motion Photo（XMP + 内嵌 MP4）"),
    E("E", "单文件 O Live Photo（OpCamera XMP + EXIF 标记 + MPF + 内嵌 MP4）"),
}

/**
 * 「实况」页的状态：一张图 + 一段视频 + 封面选帧 + 合成方式覆盖。
 *
 * 页面只做三件事（选图 / 选视频 / 保存），所以状态很浅；真正的工作在
 * [LivePhotoSynth] 里，全部是纯文件操作，不依赖网络也不依赖引擎。
 */
data class LiveUi(
    val imagePath: String = "",
    val imageLabel: String = "",
    val videoPath: String = "",
    val videoLabel: String = "",
    /**
     * 每次重选自增。缩略图必须靠它判断「素材换过了」——
     * 缓存副本按槽位固定命名（永远是 `video.mp4`），路径不变时 Compose 会认
     * 两次参数完全相同而**跳过重组**，抽帧的 key 也就不会重新计算，旧缩略图会一直留着。
     */
    val imageRev: Int = 0,
    val videoRev: Int = 0,
    /**
     * 输出文件名前缀，用户可改。留空时用「原图名_实况」，素材名拿不到可读内容
     * （相册只给编号）时用「实况」—— 比一串数字可读，用户导出后一眼知道来历。
     */
    val namePrefix: String = "",
    /**
     * 手动覆盖的合成方式，默认 [LiveSynthMode.AUTO] 走品牌自动策略。
     * 只在合成页会话内有效，离开页面后重置为 AUTO。
     */
    val synthMode: LiveSynthMode = LiveSynthMode.AUTO,
    /** 已选视频时长（毫秒）；0 表示未知，此时不显示封面选帧条 */
    val videoDurationMs: Long = 0L,
    /**
     * 手动选择的封面时间点（毫秒）。选视频时默认落在时长中点（与旧版自动抽帧
     * 的位置一致），用户拖动滑杆可改；-1 表示未知/由保存逻辑自行取中点。
     */
    val coverPositionMs: Long = -1L,
    /**
     * 用户是否手动拖过封面滑杆。拖过之后保存时以滑杆位置抽帧为准，
     * 不再复用同目录的同名原图，避免「拖了但保存没生效」。
     */
    val coverManual: Boolean = false,
    /** 视频裁剪区间起点（毫秒）。v2.2.2 起支持裁剪，默认 0 = 不裁 */
    val trimStartMs: Long = 0L,
    /** 视频裁剪区间终点（毫秒）。0 表示未知 / 取全长 */
    val trimEndMs: Long = 0L,
    /**
     * 视频槽里的视频是不是从「用户上传的实况图」里自动提取的。
     * 为真时封面帧选择器也可用（默认用原图封面，拖过滑杆后改从视频抽帧）。
     */
    val videoFromLivePhoto: Boolean = false,
    val working: Boolean = false,
    val error: String = "",
    val notice: String? = null,
    /** 上一次成功的产物路径。非空时界面显示「查看」按钮。 */
    val savedPath: String = "",
)

/** 检查更新的状态。失败原因由 UpdateChecker 侧翻译成中文，界面直接用。 */
sealed interface UpdateUi {
    data object Idle : UpdateUi
    data object Checking : UpdateUi
    data class Available(
        val version: String,
        val url: String,
        val notes: String,
        val directApk: Boolean,
    ) : UpdateUi

    /** 正在应用内下载 APK；percent 为 -1 表示总长未知，仅表示正在进行 */
    data class Downloading(val version: String, val percent: Int) : UpdateUi

    /** 安装包已下载到本地，等待调起系统安装器 */
    data class Ready(
        val version: String,
        val path: String,
        /** 已引导去系统设置授权「安装未知应用」，回来后再点一次安装 */
        val needPermission: Boolean = false,
    ) : UpdateUi

    data object UpToDate : UpdateUi
    data class Failed(val reason: String) : UpdateUi
}

class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val ctx: Application get() = getApplication()

    /** 首次启动时检测并落盘，后续每次保存只读缓存；具体策略见 DeviceProfile */
    private val deviceProfile: DeviceProfile by lazy { DeviceProfileStore.get(ctx) }

    private val _parse = MutableStateFlow<ParseUi>(ParseUi.Idle)
    val parse: StateFlow<ParseUi> = _parse.asStateFlow()

    private val _history = MutableStateFlow(HistoryUi())
    val history: StateFlow<HistoryUi> = _history.asStateFlow()

    private val _settings = MutableStateFlow(SettingsUi())
    val settings: StateFlow<SettingsUi> = _settings.asStateFlow()

    private val _md5 = MutableStateFlow(Md5Ui())
    val md5: StateFlow<Md5Ui> = _md5.asStateFlow()

    private val _live = MutableStateFlow(LiveUi())
    val live: StateFlow<LiveUi> = _live.asStateFlow()

    private val _download = MutableStateFlow(
        Download("idle", false, null, "", "", 0, 0, 0.0, null)
    )
    val download: StateFlow<Download> = _download.asStateFlow()

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _update = MutableStateFlow<UpdateUi>(UpdateUi.Idle)
    val update: StateFlow<UpdateUi> = _update.asStateFlow()

    private val _needStoragePermission = MutableStateFlow(false)

    /** 真表示还没拿到「所有文件访问权限」，界面据此显示引导条。 */
    val needStoragePermission: StateFlow<Boolean> = _needStoragePermission.asStateFlow()

    /** 外观模式。初值直接读持久化，所以重建界面时不会先闪一下默认色再跳成用户的偏好。 */
    private val _themeMode = MutableStateFlow(ThemePrefs.load(ctx))
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val licenseStore = LicenseStore(ctx)

    private val _license = MutableStateFlow(
        LicenseUi(
            activated = licenseStore.activated,
            trialLeft = licenseStore.trialLeft,
        )
    )
    val license: StateFlow<LicenseUi> = _license.asStateFlow()

    /**
     * 本次解析是否已经扣过试用次数。
     *
     * 一次解析可能分两段完成（先 NeedBrowser、再 WebView 回来入库），
     * 不能两段各扣一次，否则用户点一次就少两次。
     */
    private var trialCharged = false

    /** 设备环境是否异常（Root / 注入 / 调试器 / 模拟器）。异常时关闭可被绕过的免费试用。 */
    @Volatile
    private var compromised = false

    // 注意：上面这些 StateFlow 必须声明在 init 块**之前**。
    // Kotlin 按代码顺序初始化属性，而 init 里会调用 refreshStoragePermission()，
    // 若把 _needStoragePermission 写在文件末尾，init 执行时它还是 null，
    // 会抛 "Attempt to invoke ... setValue on a null object reference"。
    private var parseJob: Job? = null
    private var bgmJob: Job? = null

    /**
     * 已经通知过相册收录的那次「完成」（用 Download.seq 标识）。
     *
     * 不能靠「上一轮还 active、这一轮变 done」来判断完成 —— 短任务（如实况图只有
     * 一张图）在两次轮询之间就跑完了，界面从未见过 active=true，扫描就被整段跳过，
     * 结果就是文件明明下好了、相册里却没有（实测：图集能进相册，实况图不能）。
     * 改看 seq：只要是没见过的新 seq 且已完成，就收录一次。
     */
    private var scannedSeq: Long = -1L

    /**
     * 用户点掉过的下载条对应的 seq。
     *
     * 下载状态是常驻的，轮询会把同一条 done 反复读回来；不记这一笔，用户点掉
     * 提示条后过一两秒它又会冒出来（实测到的问题）。
     */
    private var dismissedSeq: Long = -1L

    init {
        // 先把 Python 起来，免得用户点「解析」时先白等 1 秒
        viewModelScope.launch(Dispatchers.IO) {
            compromised = runCatching { SecurityGuard.isCompromised(ctx) }.getOrDefault(false)
            // 旧版单文件 cookies.txt 先按平台拆分迁移，再把映射推给引擎
            runCatching { CookieStore.migrateLegacy(ctx) }
            runCatching { Engine.warmUp(ctx) }
            runCatching { Engine.setCookieFiles(ctx, CookieStore.engineMapJson(ctx)) }
        }
        refreshHistory()
        refreshSettings()
        refreshStoragePermission()
        startPollingDownload()
        verifyLicenseInBackground()
        startDeviceInfoReporting()
    }

    // ---- 输入 ----

    fun onUrlChange(value: String) {
        _url.value = value
    }

    /**
     * 一键粘贴：从剪贴板取文本并挑出其中的链接。
     *
     * 与 Windows 端行为一致。抖音/B站 的「复制链接」给的是整段分享文案
     * （「4.69 :7pm ... https://v.douyin.com/xxx/ 复制此链接...」），
     * 不提取的话直接去解析必然失败。
     */
    fun pasteFromClipboard() {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
        if (text.isBlank()) return
        _url.value = firstUrl(text) ?: text.trim()
    }

    // ---- 解析 ----

    fun parse() {
        val raw = _url.value.trim()
        if (raw.isEmpty()) {
            _parse.value = ParseUi.Failed("请先粘贴视频链接")
            return
        }
        // 支持粘贴整段分享文案：先从里面挑出链接。用户很可能直接复制抖音
        // 的分享文本，里面混着标题和引导语，不提取就会被当成非法 URL。
        val target = firstUrl(raw) ?: raw
        if (target != raw) _url.value = target
        if (parseJob?.isActive == true) return
        // 授权门禁：试用次数用完且未激活时，直接弹输入密钥的框，不发起解析
        if (!licenseGate()) return
        trialCharged = false
        launchParse(target)
    }

    /**
     * 这一轮解析大概会走哪条链路，用来决定转圈时显示哪句话。
     *
     * 判断只能在**发起前**按域名猜：真正的路由是引擎在 Python 里决定的，
     * 而那边是阻塞调用、中途不会回调。所以这里只做「最可能的那条」，
     * 猜错的代价也只是文案不精确，不影响结果。
     */
    private fun loadingHint(url: String): String {
        val u = url.lowercase()
        return when {
            // X 走的是 FxTwitter 这类第三方服务：要出网、和内置引擎无关，
            // 失败原因也不一样（服务限流 / 401），文案不能混在一起说
            u.contains("x.com/") || u.contains("twitter.com/") ->
                "正在通过第三方解析服务…"
            // 视频号只调一个公开接口读预览信息，没有视频流可下
            u.contains("weixin.qq.com/sph") ->
                "正在读取视频号公开信息…"
            // 抖音**不走 yt-dlp**：它调的是 aweme.snssdk.com 的公开作品接口，
            // 拿的是平台直链。这里要是也说「内置解析引擎」，用户会以为和
            // B站/YouTube 是同一条路，失败时的排查方向也就不一样了。
            u.contains("douyin.com") || u.contains("iesdouyin.com") ->
                "正在直接读取抖音作品数据…"
            // 快手同理：走的是移动版分享页的服务端数据，和 yt-dlp 无关。
            // 用「间接」而不是「直接」是有意的：抖音那条是一次接口调用直接拿到
            // mp4 地址，快手要先把整个网页抓下来、再从页面里挖数据 —— 两条路
            // 的脆弱程度和失败原因都不一样，文案不该混为一谈。
            u.contains("kuaishou.com") || u.contains("chenzhongtech.com") ->
                "正在间接读取快手作品数据…"
            // 小红书 / 微博：引擎会立刻回「要用浏览器」，真正干活的是 WebView
            u.contains("xhslink") || u.contains("xiaohongshu.com") ||
                u.contains("weibo.com") || u.contains("weibo.cn") ->
                "正在打开内置浏览器…"
            else -> "正在使用内置解析引擎…"
        }
    }

    /**
     * 真正发起解析。
     *
     * 拆出来是因为「正文里挂视频」那条路要**接着上一次解析**再跑一遍：那属于同一次
     * 用户操作，不能再过一次授权门禁、也不能把 `trialCharged` 重置后重复扣次数。
     */
    private fun launchParse(target: String) {
        bgmJob?.cancel()
        _parse.value = ParseUi.Loading(loadingHint(target))
        parseJob = viewModelScope.launch {
            // Python 调用是阻塞的，withTimeoutOrNull 拦不住它 —— 超时后界面
            // 会立刻收到「超时」并恢复可用，而 Python 那边仍会跑完再把结果丢掉。
            // 这是进程内调用无法避免的代价（没有子进程可 kill）。
            val result = withTimeoutOrNull(Engine.TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    runCatching { Engine.parseUrl(ctx, target) }
                }
            }
            val next = when {
                result == null -> ParseUi.Failed(
                    "解析超时（${Engine.TIMEOUT_MS / 1000} 秒）。" +
                        "境外站点（YouTube / Instagram / X）需要开着 VPN。"
                )
                result.isFailure -> ParseUi.Failed(
                    "引擎异常：${result.exceptionOrNull()?.message ?: "未知错误"}"
                )
                else -> when (val r = result.getOrThrow()) {
                    is Engine.ParseResult.Ok -> {
                        // 解析成功说明该平台登录态至少目前可用，清掉之前「已失效」标记
                        CookieStore.Platform.fromPlatformLabel(r.info.platform)?.let { p ->
                            withContext(Dispatchers.IO) { CookieStore.clearInvalid(ctx, p) }
                        }
                        // 解析成功才扣试用次数：失败不扣，避免用户白白损失一次
                        chargeTrialOnce()
                        // 解析成功会把记录写进历史库，这里顺手刷新，
                        // 用户切到历史页就能看到，不用手动下拉
                        refreshHistory()
                        ParseUi.Done(r.info)
                    }
                    is Engine.ParseResult.Err -> if (r.needWebview) {
                        // 抖音 / 小红书：交给界面的 WebView 解析页继续
                        chargeTrialOnce()
                        ParseUi.NeedBrowser(
                            target,
                            r.message,
                            r.webviewKind.ifBlank { "douyin" },
                        )
                    } else {
                        parseErrorUi(r)
                    }
                }
            }
            _parse.value = next
            if (next is ParseUi.Done) maybeEnrichDouyinBgm(next.video)
        }
    }

    /**
     * 解析失败时把引擎返回的结构化 Cookie 失效信息落盘并转成界面状态。
     *
     * - cookie_invalid：已导入但登录态失效 → 记失效时间/原因，设置页显示「已失效」，
     *   解析失败卡片出现「去更新 Cookie」；
     * - cookie_missing：还没导入 → 不记失效，只给「去导入 Cookie」入口。
     */
    private suspend fun parseErrorUi(r: Engine.ParseResult.Err): ParseUi.Failed {
        val platform = CookieStore.Platform.fromKey(r.cookiePlatform)
        if (platform != null && r.cookieInvalid) {
            withContext(Dispatchers.IO) {
                CookieStore.markInvalid(ctx, platform, "解析失败，Cookie 可能已过期")
            }
            refreshSettings()
        }
        return ParseUi.Failed(
            message = r.message,
            cookiePlatform = platform,
            cookieInvalid = r.cookieInvalid,
            cookieMissing = r.cookieMissing,
        )
    }

    /** 打开设置页并聚焦某个平台的 Cookie 导入（解析失败卡片的「去更新 / 去导入 Cookie」）。 */
    private val _openSettings = MutableStateFlow<CookieStore.Platform?>(null)
    val openSettings: StateFlow<CookieStore.Platform?> = _openSettings.asStateFlow()

    fun openCookieSettings(platform: CookieStore.Platform) {
        _openSettings.value = platform
        refreshSettings()
    }

    fun consumeOpenSettings() {
        _openSettings.value = null
    }

    /**
     * 抖音 BGM 真实歌曲名改为后台补查。
     *
     * 解析阶段先用 feed 里的原声信息立即出结果，补查完成再更新界面与历史库；
     * music/detail 慢或失败都不会让用户继续干等。
     */
    private fun maybeEnrichDouyinBgm(video: Video) {
        if (video.platform != "抖音" || video.bgmUrl.isBlank()) return
        if (video.bgmTitle.isNotBlank() && !video.bgmTitle.endsWith("原声")) return
        bgmJob?.cancel()
        bgmJob = viewModelScope.launch {
            val bgm = withContext(Dispatchers.IO) {
                runCatching { Engine.enrichDouyinBgm(ctx, video.id) }.getOrNull()
            } ?: return@launch
            val current = _parse.value
            if (current is ParseUi.Done && current.video.id == video.id) {
                _parse.value = ParseUi.Done(
                    current.video.copy(
                        bgmUrl = bgm.url.ifBlank { current.video.bgmUrl },
                        bgmTitle = bgm.title.ifBlank { current.video.bgmTitle },
                        bgmAuthor = bgm.author.ifBlank { current.video.bgmAuthor },
                        bgmExt = bgm.ext.ifBlank { current.video.bgmExt },
                    )
                )
            }
            refreshHistory()
        }
    }

    /**
     * 抖音 WebView 解析页返回后的回调。
     *
     * @param payloadJson 取到的数据（null 表示没取到）
     * @param reason 没取到时的原因，由解析页给出
     */
    fun onDouyinResult(payloadJson: String?, reason: String) = onWebviewResult(
        payloadJson, reason, "浏览器模式没能取到视频数据。",
    ) { Engine.saveDouyin(ctx, it) }

    /**
     * 小红书 WebView 解析页返回后的回调。
     *
     * 与抖音那条的区别只有「交给引擎哪个入库入口」（小红书那条多一种图集形态），
     * 后续处理完全一样，所以两边共用一个实现。
     */
    fun onXhsResult(payloadJson: String?, reason: String) = onWebviewResult(
        payloadJson, reason, "浏览器模式没能取到这条笔记的数据。",
    ) { Engine.saveXhs(ctx, it) }

    /**
     * 微博 WebView 解析页返回后的回调。
     *
     * 与上面两条的差别有两处：
     *   1. 交给引擎的入库入口是 `saveWeibo`；
     *   2. 多一种返回值 —— 正文里挂的是视频链接时，解析页会回传目标 URL，
     *      这里接着用这条 URL 再解析一次（视频页走 yt-dlp，已验证可用）。
     */
    fun onWeiboResult(payloadJson: String?, reason: String) {
        val redirect = payloadJson
            ?.let {
                runCatching {
                    org.json.JSONObject(it).optString(WeiboParser.PAYLOAD_REDIRECT)
                }.getOrNull()
            }
            .orEmpty()
        if (redirect.isNotBlank()) {
            _url.value = redirect
            launchParse(redirect)
            return
        }
        onWebviewResult(payloadJson, reason, "浏览器模式没能取到这条微博的数据。") {
            Engine.saveWeibo(ctx, it)
        }
    }

    private fun onWebviewResult(
        payloadJson: String?,
        reason: String,
        fallbackReason: String,
        save: (String) -> Engine.ParseResult,
    ) {
        if (payloadJson == null) {
            _parse.value = ParseUi.Failed(reason.ifBlank { fallbackReason })
            return
        }
        // 浏览器已经取到数据，这一步只是入库（图片/视频地址整理、写历史），
        // 不再走网络，所以文案直说「正在整理解析结果」而不是继续转圈。
        _parse.value = ParseUi.Loading("正在整理解析结果…")
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { save(payloadJson) }
            }
            _parse.value = when {
                result.isFailure -> ParseUi.Failed(
                    "入库失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
                )
                else -> when (val r = result.getOrThrow()) {
                    is Engine.ParseResult.Ok -> {
                        chargeTrialOnce()
                        refreshHistory()
                        ParseUi.Done(r.info)
                    }
                    is Engine.ParseResult.Err -> ParseUi.Failed(r.message)
                }
            }
        }
    }

    /** 清掉解析结果（回到初始态）。 */
    fun clearParse() {
        parseJob?.cancel()
        parseJob = null
        _parse.value = ParseUi.Idle
    }

    // ---- 下载 ----

    /**
     * 发起下载。
     *
     * @param index 只对图文/图集有意义：0 = 全部，N = 只下第 N 张。
     * @param spec  用户在结果区选中的下载档位（Tier.specJson）。
     *              空串表示用引擎默认档（档位表第一项）。历史记录里的条目没有档位
     *              （档位是解析期的信息、不落库），所以走历史页下载时它必然是空串。
     */
    fun startDownload(video: Video, index: Int = 0, spec: String = "") {
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { Engine.startDownload(ctx, video.sourceUrl, index, spec) }
                    .getOrElse { "引擎异常：${it.message}" }
            }
            if (error != null) {
                _download.value = _download.value.copy(
                    type = "error", active = false, message = error
                )
            } else {
                // 下载刚开始仍在应用前台，趁此时启动保活服务（Android 12+ 后台
                // 不允许再拉起前台服务）；完成后轮询或服务自身会把它停掉。
                syncDownloadService(true)
            }
        }
    }

    /** 是否已请求下载保活服务，避免轮询期间反复 start/stop。 */
    private var downloadServiceOn = false

    /**
     * 同步下载保活前台服务（v2.2.2）。
     *
     * 解决切页签 / 退到后台后大文件下载被系统冻结、中断的问题；服务内部
     * 自己轮询下载状态，完成/失败后会自动 stopSelf 并释放唤醒锁。
     */
    private fun syncDownloadService(active: Boolean) {
        if (downloadServiceOn == active) return
        val ok = runCatching {
            val intent = Intent(ctx, DownloadKeepAliveService::class.java)
            if (active) {
                ContextCompat.startForegroundService(ctx, intent)
            } else {
                ctx.stopService(intent)
            }
        }.isSuccess
        downloadServiceOn = if (ok) active else false
    }

    /**
     * 常驻轮询下载状态。
     *
     * 为什么不用回调：Python 侧是在子线程里跑下载的，Chaquopy 没有
     * 「从 Python 反调 Kotlin」的现成通道；而 get_download_state 只是读一个
     * 内存里的字典，跨语言调用开销极小，轮询是最省事且最好排查的做法
     * （Windows 端也是轮询，两端行为一致）。
     *
     * 空闲时把间隔拉长到 2 秒：绝大多数时间没有下载任务，没必要每秒都过界。
     */
    private fun startPollingDownload() {
        viewModelScope.launch {
            while (isActive) {
                val state = withContext(Dispatchers.IO) {
                    runCatching { Engine.downloadState(ctx) }.getOrNull()
                }
                if (state != null) {
                    // 跟随下载状态启停保活服务：有任务时前台保活，结束/失败即释放
                    syncDownloadService(state.active)
                    // 用户点掉过的那条状态（或更早的）不再显示；常驻的 done 被
                    // 反复读回来也不该让提示条复活。
                    if (state.seq > dismissedSeq) {
                        _download.value = state
                    }
                    // 新的「完成」→ 通知相册收录一次（详见 scannedSeq 的说明）
                    if (state.isDone && state.seq != scannedSeq) {
                        scannedSeq = state.seq
                        // B站 / YouTube 这类分轨流的解析结果本来没有可播源，只能靠产物文件预览。
                        // 不能只依赖下载条里的 done 状态：完成提示 2.5 秒后会自动淡出并 dismiss，
                        // 一旦 type 变回 idle，ParseScreen 的 justDownloaded 立刻为 null、播放源消失，
                        // 正在播的视频会被踢回「需下载后才能播放」。这里把产物路径写回当前解析结果，
                        // 后续播放只认 video.playSource（localPath 优先），不再受提示条生命周期影响。
                        val current = _parse.value
                        if (current is ParseUi.Done && current.video.sourceUrl == state.url &&
                            !current.video.isGallery && state.path.isNotBlank() &&
                            File(state.path).isFile
                        ) {
                            _parse.value = ParseUi.Done(
                                current.video.copy(localPath = state.path)
                            )
                        }
                        refreshHistory()
                        notifyMediaScanner(state.path, state.files)
                    }
                }
                delay(if (_download.value.active) 700 else 2000)
            }
        }
    }

    /** 用户点掉下载条。记下 seq：否则轮询会把常驻的同一条状态又显示回来。 */
    fun dismissDownload() {
        dismissedSeq = _download.value.seq
        _download.value = _download.value.copy(type = "idle", active = false)
    }

    /**
     * 下载完成后通知系统媒体扫描器收录这个文件。
     *
     * 为什么必须有这一步：yt-dlp 是拿普通文件 API 直接写盘的，系统并不知道
     * 多了一个媒体文件 —— MediaStore 不会自动收录。结果就是文件明明在
     * 「下载」目录里、应用内也能播，但相册/图库（以及依赖 MediaStore 的应用）
     * 看不到它。实测发现的症状是「有的能看见、有的看不见」：能不能被收录
     * 取决于是否有别的事件（重启、挂载、别的应用扫描）碰巧触发了扫描。
     *
     * scanFile 只是发起一次扫描请求，是异步的且不阻塞；失败（比如文件落在
     * 应用私有目录、系统没权限扫）也只是不收录，不影响下载本身。
     */
    private fun notifyMediaScanner(path: String, files: List<String>) {
        // 只处理本次下载真正写出的文件。以前只要 path 是目录就把整个目录扫一遍 ——
        // 图集直接存在 Download 根目录时，这会把用户以前保存的所有图片都重新处理：
        // 给旧实况图再次追加 vivo 尾段（改写内容与修改时间），相册就会把这些旧图
        // 当成刚保存的「最新图片」。files 为空且 path 是目录时宁可不扫。
        val candidates = files.map(::File).filter { it.isFile }
            .ifEmpty {
                val f = File(path)
                if (path.isNotBlank() && f.isFile) listOf(f) else emptyList()
            }
        if (candidates.isEmpty()) return
        // 目录里可能有几十张图要转码，不能在主线程做
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                // WebP 先转成真 JPEG 再交给相册，原因见 convertWebpToJpeg
                val targets = candidates.map { file ->
                    if (file.extension.equals("webp", true)) {
                        runCatching { convertWebpToJpeg(file) }.getOrDefault(file)
                    } else {
                        file
                    }
                }
                if (targets.isEmpty()) return@runCatching
                // 按机型策略落最终形态：Motion Photo 品牌把同名图片 + mp4 合成单文件；
                // vivo / iQOO 保留双文件并追加私有尾段；其他品牌保持原始文件不动。
                val finalTargets = if (deviceProfile.prefersSingleFile) {
                    mergeMotionPhotos(targets)
                } else {
                    targets
                }
                if (finalTargets.isEmpty()) return@runCatching
                // 顺序不能换：先给配对图片追加 vivo 私有段（id 在这里定下），
                // 再扫描入库（_size 才对得上），最后拿同一批 id 写媒体库字段。
                val pairs = prepareLivePhotos(finalTargets)
                // 扫完（每个文件回调一次）再登记实况图：登记要改 MediaStore 里的记录，
                // 而记录是扫描之后才存在的，所以必须等它扫完。
                val left = AtomicInteger(finalTargets.size)
                MediaScannerConnection.scanFile(
                    ctx, finalTargets.map { it.absolutePath }.toTypedArray(), null
                ) { _, _ ->
                    if (left.decrementAndGet() == 0) applyLivePhotos(pairs)
                }
            }
        }
    }

    /**
     * 把 WebP 图片转成真正的 JPEG，并把能读到的 EXIF 原样带过去。
     *
     * 为什么要多这一步：小红书下发的图是 WebP。存成 `.jpg` 时相册按扩展名当
     * JPEG 解析，分辨率显示 0×0；改存成 `.webp` 后分辨率正常了，但相册的参数
     * 面板不解析 WebP 里的 EXIF，机型、ISO 等信息变成空白。只有真正的 JPEG
     * 两头都对。
     *
     * 转换只发生在下载完成、通知相册收录之前：像素按 95 质量重新编码，宽高
     * 以解码结果为准写回 EXIF；方向字段原样保留，相册照旧会自动转正。
     * 转换失败就保留原 WebP，不影响下载结果。
     */
    private fun convertWebpToJpeg(src: File): File {
        val dst = File(src.parentFile, src.nameWithoutExtension + ".jpg")
        // 同名 JPEG 已存在说明这批名字被占用了，宁可不动，避免覆盖用户已有文件
        if (dst.exists()) return src
        val bmp = BitmapFactory.decodeFile(src.absolutePath) ?: return src
        try {
            FileOutputStream(dst).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            val srcExif = ExifInterface(src.absolutePath)
            val dstExif = ExifInterface(dst.absolutePath)
            EXIF_COPY_TAGS.forEach { tag ->
                srcExif.getAttribute(tag)?.let { dstExif.setAttribute(tag, it) }
            }
            // 宽高必须和实际像素一致 —— EXIF 里原来的值往往是平台压缩前的尺寸
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, bmp.width.toString())
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, bmp.height.toString())
            dstExif.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, bmp.width.toString())
            dstExif.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, bmp.height.toString())
            dstExif.saveAttributes()
        } catch (_: Exception) {
            dst.delete()
            return src
        } finally {
            bmp.recycle()
        }
        if (dst.length() <= 0) {
            dst.delete()
            return src
        }
        src.delete()
        return dst
    }


    /**
     * 扫描前把目录里「同名的图片 + 视频」准备好：每一对生成独立 id，并把 id 写进
     * 图片尾部的 vivo 私有段；返回配对表，等扫描入库后再拿同一批 id 写媒体库字段。
     *
     * 为什么光有同名文件还不够：实测（vivo）发现相册读的是 MediaStore 里一个厂商
     * 私有字段 `live_photo`，而且**图片记录和视频记录两边都要有值**才算数 ——
     * 只写一边，相册照样显示成普通图片。
     *
     * 2026-10-25 实测补充：vivo 的实况是**双写**的，除了媒体库字段，JPEG 尾部还有
     * 一段厂商私有数据（见 [LivePhotoSynth.appendVivoTail]）。只写字段时相册能播，
     * 但详情页没有「动态照片 / 关闭动态照片」菜单，微信/抖音/小红书也认不出来。
     * 所以这里先把文件尾写好，再去扫描。
     *
     * 图片扩展名**不能只认 `.jpg`**：实况图的图片扩展名是从抖音地址里推出来的，
     * 抖音给的是 `.jpg` 还是 `.jpeg` 并不固定（实测同一个账号下两种都有）。
     * 原先这里写死 `== "jpg"`，于是拿到 `.jpeg` 的实况图会被整条跳过 ——
     * 表现就是「相册里只剩一张静态图 + 一段视频」，而且**不报错**（静默失效）。
     * 所以这里放开成 JPEG 家族 + 抖音地址模板里出现过的 webp。
     *
     * 这个字段名是厂商私有的，换品牌未必叫这个，所以整段是「能写就写」：
     * 写不上就安静跳过 —— 文件本身该在还在，不影响任何别的功能。
     */
    /**
     * 把「同名图片 + mp4」合并成单文件动态照片（JPEG 插 XMP + 末尾追加 MP4）。
     *
     * 只在按机型策略选中 Motion Photo 的机器上执行。合并成功后用原图片文件名
     * 替换原文件、删除配对 mp4，只让相册看到一张会动的照片；任何一步失败都保留
     * 原来的两个文件，不影响用户拿到文件。
     */
    private fun mergeMotionPhotos(files: List<File>): List<File> {
        val result = files.filter { it.isFile }.toMutableList()
        val jpegExts = setOf("jpg", "jpeg")
        val images = result.filter { it.extension.lowercase(Locale.ROOT) in jpegExts }
        for (image in images) {
            val mp4 = result.firstOrNull {
                it.isFile &&
                    it.parentFile == image.parentFile &&
                    it.nameWithoutExtension == image.nameWithoutExtension &&
                    it.extension.equals("mp4", true)
            } ?: continue
            val tmp = File(image.parentFile, ".${image.name}.motion.tmp")
            val ok = runCatching {
                if (deviceProfile.usesOppoMotion) {
                    LivePhotoSynth.embedOppo(image, mp4, tmp)
                } else {
                    LivePhotoSynth.embed(image, mp4, tmp)
                }
                // 同目录原子替换，失败时原图仍在；临时文件无论成败都清掉
                Files.move(
                    tmp.toPath(), image.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                if (mp4.delete()) result.remove(mp4)
            }.also { if (it.isFailure) tmp.delete() }.isSuccess
            if (!ok) {
                // embed 失败时可能留下 tmp；原始图片与 mp4 均未改动，交给扫描器照常收录
                continue
            }
        }
        return result.filter { it.isFile }
    }

    private fun prepareLivePhotos(files: List<File>): List<Triple<File, File, String>> {
        val pairs = mutableListOf<Triple<File, File, String>>()
        // 只有 vivo / iQOO 使用厂商私有尾段 + MediaStore 字段；其他品牌不能写这套数据
        if (!deviceProfile.usesVivoTail) return pairs
        runCatching {
            val imageExts = setOf("jpg", "jpeg", "webp", "png")
            // 只配本次写出的文件：同目录里以前存在的同名 mp4 不能拿来配对，
            // 否则单独下一张静态图就可能把旧实况图重新改一遍。
            val present = files.filter { it.isFile }
            present
                .filter { it.extension.lowercase() in imageExts }
                .forEach { image ->
                    // 配对靠「同名」：图片与那段动效视频同名，只有扩展名不同
                    val mp4 = present.firstOrNull {
                        it.parentFile == image.parentFile &&
                            it.nameWithoutExtension == image.nameWithoutExtension &&
                            it.extension.equals("mp4", true)
                    } ?: return@forEach
                    val id = nextLivePhotoId()
                    // 先写文件尾的私有段，再交给扫描：媒体库的 _size 是扫描时读的
                    LivePhotoSynth.appendVivoTail(image, id)
                    pairs += Triple(image, mp4, id)
                }
        }
        return pairs
    }

    /** 扫描完成后再写媒体库字段：id 必须与图片尾部那段私有数据里的完全一致。 */
    private fun applyLivePhotos(pairs: List<Triple<File, File, String>>) {
        // 这里运行在 MediaScanner 的回调里，已经不在外层 runCatching 范围内；
        // 厂商字段在部分系统版本 / 机型上可能不可写，单对失败必须静默跳过，不能崩溃。
        pairs.forEach { (image, mp4, id) ->
            runCatching { stampLivePhotoPair(image, mp4, id) }
        }
    }

    /**
     * 每一对必须有**各不相同**的 id。
     *
     * vivo 相册是按「图片与视频同名」配对的，整个目录共用一个值它也能正常播；
     * 但微信等第三方是按这个字段去找配对视频的 —— 同目录十几张共用一个值，
     * 它们就全部指向第一条视频（真机现象：发出去的实况图都播第一张的动效）。
     */
    private var livePhotoSeed = System.currentTimeMillis()

    private fun nextLivePhotoId(): String = "${livePhotoSeed++}000000000000000"

    private fun stampLivePhotoPair(image: File, mp4: File, stamp: String) {
        val imageId = mediaId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, image)
            ?: return
        val mp4Id = mediaId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mp4)
            ?: return
        putLivePhoto(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageId, stamp)
        putLivePhoto(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mp4Id, stamp)
    }

    /** 按文件路径查出它在 MediaStore 里的 _id。查不到（还没扫进来）返回 null。 */
    private fun mediaId(collection: Uri, file: File): Long? {
        ctx.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DATA} = ?",
            arrayOf(file.absolutePath),
            null,
        )?.use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return null
    }

    private fun putLivePhoto(collection: Uri, id: Long, stamp: String) {
        val values = ContentValues().apply { put("live_photo", stamp) }
        runCatching {
            ctx.contentResolver.update(
                collection,
                values,
                "${MediaStore.MediaColumns._ID} = ?",
                arrayOf(id.toString()),
            )
        }
    }

    // ---- 历史 ----

    fun refreshHistory() {
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                runCatching { Engine.history(ctx) }.getOrElse { emptyList() }
            }
            _history.value = _history.value.copy(loading = false, items = items)
        }
    }

    fun selectPlatform(platform: String?) {
        _history.value = _history.value.copy(platform = platform)
    }

    fun deleteHistory(video: Video) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { Engine.deleteHistory(ctx, video.id) }
            }
            refreshHistory()
        }
    }

    /**
     * 复制到剪贴板。历史页和结果卡片都要用。
     *
     * 手机上「复制链接」是很常用的动作 —— 想把链接发给别人、或换台设备再解析。
     */
    fun copyText(text: String) {
        if (text.isBlank()) return
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("链接", text))
    }

    /**
     * 重新解析一条历史记录 —— 直链是带时效的，过一段时间就播不了/下不动，
     * 需要重新取一次地址。对应 Windows 端的 reanalyze。
     *
     * 之所以切到解析页而不是原地刷新：解析结果和失败原因都需要完整展示，
     * 历史页那一行放不下这些信息。
     */
    fun reanalyze(video: Video) {
        _url.value = video.sourceUrl
        _openParse.value = true
        parse()
    }

    // 界面消费完就清掉，避免转屏后又自动跳一次
    private val _openParse = MutableStateFlow(false)
    val openParse: StateFlow<Boolean> = _openParse.asStateFlow()

    fun consumeOpenParse() {
        _openParse.value = false
    }

    fun clearHistory(platform: String?) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    if (platform == null) Engine.clearAllHistory(ctx)
                    else Engine.clearHistory(ctx, platform)
                }
            }
            if (platform != null && _history.value.platform == platform) {
                _history.value = _history.value.copy(platform = null)
            }
            refreshHistory()
        }
    }

    // ---- 设置 ----

    fun refreshSettings() {
        viewModelScope.launch {
            val s = withContext(Dispatchers.IO) {
                runCatching { Engine.settings(ctx) }.getOrNull()
            }
            val cookies = withContext(Dispatchers.IO) {
                runCatching { CookieStore.statusAll(ctx) }.getOrDefault(emptyList())
            }
            _settings.value = _settings.value.copy(loading = false, settings = s, cookies = cookies)
        }
    }

    fun setOutputDir(path: String) {
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { Engine.setOutputDir(ctx, path) }
                    .getOrElse { "引擎异常：${it.message}" }
            }
            val fresh = withContext(Dispatchers.IO) {
                runCatching { Engine.settings(ctx) }.getOrNull()
            }
            _settings.value = SettingsUi(
                loading = false,
                settings = fresh,
                notice = error ?: "保存位置已更新",
            )
        }
    }

    /**
     * 导入 / 补充某个平台的 Cookie 文件（文本内容来自系统文件选择器）。
     *
     * 解析、平台校验、智能合并都在 CookieStore 里完成；成功后把最新的分平台
     * 映射同步给引擎，界面提示直接给出「新增 / 替换 / 忽略过期」的明细。
     */
    fun importCookies(platform: CookieStore.Platform, text: String) {
        viewModelScope.launch {
            val (result, statuses) = withContext(Dispatchers.IO) {
                val r = runCatching { CookieStore.importText(ctx, platform, text) }
                    .getOrElse { CookieStore.ImportResult(false, "导入失败：${it.message ?: "未知错误"}") }
                if (r.ok) {
                    runCatching { Engine.setCookieFiles(ctx, CookieStore.engineMapJson(ctx)) }
                }
                r to runCatching { CookieStore.statusAll(ctx) }.getOrDefault(emptyList())
            }
            _settings.value = _settings.value.copy(notice = result.message, cookies = statuses)
        }
    }

    /** 清除某个平台（platform=null 清除全部）的 Cookie，并同步引擎映射。 */
    fun clearCookies(platform: CookieStore.Platform?) {
        viewModelScope.launch {
            val (result, statuses) = withContext(Dispatchers.IO) {
                val r = CookieStore.clear(ctx, platform)
                runCatching { Engine.setCookieFiles(ctx, CookieStore.engineMapJson(ctx)) }
                r to runCatching { CookieStore.statusAll(ctx) }.getOrDefault(emptyList())
            }
            _settings.value = _settings.value.copy(notice = result.message, cookies = statuses)
        }
    }

    fun consumeNotice() {
        _settings.value = _settings.value.copy(notice = null)
    }

    // ---- MD5 ----

    /** 刷新已下载产物列表。切到 MD5 页时调一次即可（不必在启动时白做一遍）。 */
    fun refreshDownloads() {
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                runCatching { Engine.downloads(ctx) }.getOrDefault(emptyList())
            }
            _md5.value = _md5.value.copy(loading = false, items = items)
        }
    }

    /**
     * 从相册 / 文件选择器选中的一项开始处理。
     *
     * 三步都在 IO 线程上做：复制整份文件、读时长分辨率、算一次 MD5 —— 相册里一段
     * 几十秒的 4K 视频就够让主线程卡住。
     */
    fun pickMd5(uri: Uri) {
        loadIntoEditor { Md5Media.pickFromUri(ctx, uri) }
    }

    /** 从「已下载」列表里点的一条开始处理。同样先复制进缓存，原文件不动。 */
    fun pickMd5FromPath(path: String) {
        loadIntoEditor { Md5Media.pickFromFile(ctx, File(path)) }
    }

    /**
     * 复制 → 探测 → 算原 MD5，成功后进详情页。
     *
     * [pick] 是个「把选中项变成缓存副本」的动作，两条入口（相册选择器 / 已下载列表）
     * 只在这件事上不同，后面的处理完全一样，所以两条入口共用这一段。
     */
    private fun loadIntoEditor(pick: () -> Md5Media.Picked) {
        if (_md5.value.working) return
        viewModelScope.launch {
            _md5.value = _md5.value.copy(working = true, error = "", notice = null)
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val picked = pick()
                    val info = Md5Media.probe(picked.file, picked.kind)
                    val md5 = Engine.fileMd5(ctx, picked.file.absolutePath)
                    Md5FileUi(
                        path = picked.file.absolutePath,
                        kind = picked.kind,
                        name = picked.file.name,
                        size = info.size,
                        durationMs = info.durationMs,
                        width = info.width,
                        height = info.height,
                        md5 = if (md5.ok) md5.md5 else "",
                    )
                }
            }
            _md5.value = r.fold(
                onSuccess = {
                    _md5.value.copy(
                        working = false, error = "", stage = Md5Stage.Detail,
                        picked = it, result = null,
                    )
                },
                onFailure = {
                    _md5.value.copy(working = false, error = it.message ?: "读不到这个文件")
                },
            )
        }
    }

    /**
     * 改写 MD5：原件（picked.path，即缓存里那份副本）不动，成品写到工作目录的 out/ 下。
     *
     * 详情页的「原 MD5」与结果页的「改后 MD5」都来自引擎的返回值 —— 不自己再算一遍，
     * 免得界面显示的值和实际写进文件的值对不上。
     */
    fun runMd5Edit() {
        val picked = _md5.value.picked ?: return
        if (_md5.value.working) return
        viewModelScope.launch {
            _md5.value = _md5.value.copy(working = true, error = "", notice = null)
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val dst = Md5Media.outFile(ctx, picked.name)
                    val res = Engine.editMd5To(ctx, picked.path, dst.absolutePath)
                    if (!res.ok) throw IllegalStateException(res.error.ifBlank { "改写失败" })
                    if (!res.changed) throw IllegalStateException("没能改变这份文件的 MD5")
                    // 成品的大小 / 时长 / 分辨率要重新探一次：改写过一遍，这几个值
                    // 本来就可能和原件差一点点（重封装会让容器多出几个字节）
                    val info = Md5Media.probe(dst, picked.kind)
                    picked.copy(
                        path = dst.absolutePath,
                        size = info.size,
                        durationMs = info.durationMs,
                        width = info.width,
                        height = info.height,
                        md5 = res.after,
                        md5Before = res.before.ifBlank { picked.md5 },
                        sizeBefore = picked.size,
                    )
                }
            }
            _md5.value = r.fold(
                onSuccess = {
                    _md5.value.copy(
                        working = false, error = "", stage = Md5Stage.Result, result = it,
                    )
                },
                onFailure = { _md5.value.copy(working = false, error = it.message ?: "改写失败") },
            )
        }
    }

    /**
     * 保存成品：复制进输出目录，并让相册收录它。
     *
     * 输出目录问引擎要，不自己拼路径 —— 没拿到文件管理权限时引擎会把目录退到应用
     * 私有目录，界面照它说的显示并标明位置，用户才知道该去哪儿找。
     */
    fun saveMd5Result() {
        val result = _md5.value.result ?: return
        if (_md5.value.working) return
        viewModelScope.launch {
            _md5.value = _md5.value.copy(working = true, error = "", notice = null)
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val settings = Engine.settings(ctx)
                    Md5Media.save(ctx, File(result.path), settings.outputDir) to
                        settings.outputDirIsFallback
                }
            }
            _md5.value = r.fold(
                onSuccess = { (file, fallback) ->
                    val suffix = if (fallback) "（应用私有目录，相册和文件管理器看不到）" else ""
                    _md5.value.copy(working = false, notice = "已保存到 ${file.absolutePath}$suffix")
                },
                onFailure = { _md5.value.copy(working = false, error = it.message ?: "保存失败") },
            )
        }
    }

    /** 回到入口页（重选视频 / 从结果页退回）。缓存里的副本留着，下一轮开始时统一清。 */
    fun resetMd5Flow() {
        _md5.value = _md5.value.copy(
            stage = Md5Stage.Entry, picked = null, result = null,
            working = false, error = "",
        )
    }

    /** 一次性提示显示完就清掉，避免转屏后又弹一次。 */
    fun consumeMd5Notice() {
        _md5.value = _md5.value.copy(notice = null)
    }

    // ==================== 实况图合成 ====================
    // 与 MD5 流程完全独立：自己用 cacheDir/live 存副本，不调用 Md5Media 的那些
    // 「开始新任务就清空缓存」的入口（否则先选图再选视频会把图清掉）。

    fun pickLiveImage(uri: Uri) = pickLive(uri, video = false)

    fun pickLiveVideo(uri: Uri) = pickLive(uri, video = true)

    private fun pickLive(uri: Uri, video: Boolean) {
        if (_live.value.working) return
        viewModelScope.launch {
            _live.value = _live.value.copy(working = true, error = "", notice = null)
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val picked = LivePhotoSynth.pick(ctx, uri, if (video) "video" else "image")
                    // 图片槽选到单文件实况图时，内嵌视频已经被抽出来，时长按它算
                    val target = if (!video && picked.liveVideo != null) picked.liveVideo else picked.file
                    val duration = if (video || picked.liveVideo != null) {
                        LivePhotoSynth.videoDurationMs(target)
                    } else 0L
                    picked to duration
                }
            }
            _live.value = r.fold(
                onSuccess = { (p, duration) ->
                    val old = _live.value
                    if (video) {
                        old.copy(
                            working = false,
                            videoPath = p.file.absolutePath,
                            videoLabel = p.label,
                            videoRev = old.videoRev + 1,
                            videoDurationMs = duration,
                            trimStartMs = 0L,
                            trimEndMs = if (duration > 0) duration else 0L,
                            coverPositionMs = if (duration > 0) duration / 2 else -1L,
                            coverManual = false,
                            videoFromLivePhoto = false,
                        )
                    } else {
                        val live = p.liveVideo
                        // 上传的实况图带内嵌视频：视频槽为空、或之前那段也是从实况图提取的 → 替换
                        val replaceVideo = live != null && (old.videoPath.isBlank() || old.videoFromLivePhoto)
                        val clearLiveFlag = live == null && old.videoFromLivePhoto
                        old.copy(
                            working = false,
                            imagePath = p.file.absolutePath,
                            imageLabel = p.label,
                            imageRev = old.imageRev + 1,
                            videoPath = if (replaceVideo) live!!.absolutePath else old.videoPath,
                            videoLabel = if (replaceVideo) {
                                p.label.substringBeforeLast('.', p.label) + ".mp4"
                            } else old.videoLabel,
                            videoRev = if (replaceVideo) old.videoRev + 1 else old.videoRev,
                            videoDurationMs = if (replaceVideo) duration else old.videoDurationMs,
                            trimStartMs = if (replaceVideo) 0L else old.trimStartMs,
                            trimEndMs = if (replaceVideo && duration > 0) duration else old.trimEndMs,
                            coverPositionMs = if (replaceVideo) {
                                if (duration > 0) duration / 2 else -1L
                            } else old.coverPositionMs,
                            coverManual = if (replaceVideo) false else old.coverManual,
                            videoFromLivePhoto = when {
                                replaceVideo -> true
                                clearLiveFlag -> false
                                else -> old.videoFromLivePhoto
                            },
                            notice = if (replaceVideo) {
                                "已识别为实况图：已提取其中的视频，可裁剪并重新选择封面帧"
                            } else old.notice,
                        )
                    }
                },
                onFailure = {
                    _live.value.copy(working = false, error = it.message ?: "读不到这个文件")
                },
            )
        }
    }

    /** 手动选择封面帧的时间点（毫秒），需落在当前裁剪区间内。 */
    fun setLiveCoverPosition(ms: Long) {
        val s = _live.value
        val lo = s.trimStartMs.coerceAtLeast(0L)
        val hi = if (s.trimEndMs > lo + 100) s.trimEndMs else s.videoDurationMs
        val clamped = if (hi > 0) ms.coerceIn(lo, hi) else ms.coerceAtLeast(0L)
        _live.value = s.copy(coverPositionMs = clamped, coverManual = true)
    }

    /**
     * 设置视频裁剪区间（毫秒），v2.2.2 新增。
     *
     * 最短保留 200ms；封面位置若被裁出区间会自动夹回区间内。
     */
    fun setLiveTrim(startMs: Long, endMs: Long) {
        val s = _live.value
        val dur = s.videoDurationMs
        if (dur <= 0) return
        val minSpan = minOf(200L, dur)
        var a = startMs.coerceIn(0L, dur)
        var b = endMs.coerceIn(0L, dur)
        if (b - a < minSpan) b = (a + minSpan).coerceAtMost(dur)
        if (b - a < minSpan) a = (b - minSpan).coerceAtLeast(0L)
        val cover = if (s.coverPositionMs < 0) s.coverPositionMs else s.coverPositionMs.coerceIn(a, b)
        _live.value = s.copy(trimStartMs = a, trimEndMs = b, coverPositionMs = cover)
    }

    /** 当前机型按品牌自动采用的实况合成方式，供合成页「自动」项展示实际结果。 */
    val liveAutoMode: LiveSynthMode
        get() = when (deviceProfile.strategy) {
            LivePhotoStrategy.VIVO_DUAL -> LiveSynthMode.C
            LivePhotoStrategy.MOTION_PHOTO -> LiveSynthMode.D
            LivePhotoStrategy.OPPO_MOTION -> LiveSynthMode.E
            LivePhotoStrategy.SAME_NAME_PAIR -> LiveSynthMode.A
        }

    /** 开发者选项里手动覆盖合成方式；AUTO 恢复跟随品牌，离开合成页时自动复位。 */
    fun setLiveSynthMode(mode: LiveSynthMode) {
        _live.value = _live.value.copy(synthMode = mode, error = "")
    }

    /** 改输出文件名前缀。空串表示回到默认（素材名_实况 / 拿不到素材名时用「实况」）。 */
    fun setLiveNamePrefix(text: String) {
        // 文件名里不能出现路径分隔符，顺手挡掉；长度也要收一收，
        // 否则加上时间戳后会超过部分文件系统的单段上限
        val safe = text.replace('/', '_').replace('\\', '_').take(40)
        _live.value = _live.value.copy(namePrefix = safe)
    }

    /**
     * 清空已选的图片。
     *
     * 必须有这个入口：用户选错图后如果只能「重选」，就得再翻一遍相册；
     * 而「不选图片」本身是合法状态（会自动抽首帧），所以得能退回这个状态。
     */
    fun clearLiveImage() {
        _live.value = _live.value.copy(imagePath = "", imageLabel = "", error = "")
    }

    fun consumeLiveNotice() {
        _live.value = _live.value.copy(notice = null)
    }

    /**
     * 打开上一次的产物。
     *
     * 不自己做播放器：实况图的「预览」本来就是相册的交互（静图封面 + 长按播放），
     * 自己重写一套既费事又不一致。交给系统：先按路径查出媒体库的 content:// 地址
     * （扫描过就有了），再用 ACTION_VIEW 拉起，相册认得出这是动态照片。
     */
    fun openLiveResult() {
        val path = _live.value.savedPath
        if (path.isBlank()) return
        val f = File(path)
        if (!f.exists()) {
            _live.value = _live.value.copy(error = "产物不在了，可能已被移动或删除")
            return
        }
        val isImage = f.extension.lowercase() in setOf("jpg", "jpeg", "png", "webp")
        val collection = if (isImage) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        // 公共目录里的产物相册已收录，走相册最自然；未授权时产物落在应用私有目录，
        // 相册不会收录也查不到记录，这时改用 FileProvider 临时授权给系统查看器打开。
        val uri = mediaId(collection, f)?.let {
            android.content.ContentUris.withAppendedId(collection, it)
        } ?: runCatching {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        }.getOrNull()
        if (uri == null) {
            _live.value = _live.value.copy(error = "相册还没收录这个文件，稍等一下再点")
            return
        }
        runCatching {
            ctx.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, if (isImage) "image/*" else "video/*")
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            )
        }.onFailure {
            _live.value = _live.value.copy(error = "没有能打开这个文件的应用")
        }
    }

    /**
     * 图片与视频是不是同一画幅。
     *
     * 比的是**宽高比**，不是像素尺寸：手机拍的 2160×3840 与下载/导出的 720×1280
     * 都是 9:16，属于同一画幅，配一起完全正常，只是清晰度不同。
     *
     * 容差 1%：覆盖 1080×1920 与 1078×1918 这类编码取整产生的微小偏差。
     * 同时接受「互为倒数」：图片带 EXIF 旋转、视频带 rotation 标记时，宽高会被互换。
     * 拿不到宽高（0）时放行 —— 不能因为探测失败就挡住用户。
     */
    private fun sameAspect(w1: Int, h1: Int, w2: Int, h2: Int): Boolean {
        if (w1 <= 0 || h1 <= 0 || w2 <= 0 || h2 <= 0) return true
        val a = w1.toDouble() / h1
        val b = w2.toDouble() / h2
        return abs(a - b) / b <= 0.01 || abs(a * b - 1.0) <= 0.01
    }

    /**
     * 合成并保存。
     *
     * 产物落到与下载相同的目录（`settings.outputDir`），用户在一个地方就能找齐。
     * 原件（缓存副本）不动；目录里重名时自动换名字，绝不覆盖已有文件。
     */
    /**
     * 找与视频同目录、同文件名的图片（`01.mp4` → `01.jpg`）。
     *
     * 从本应用下载的实况图就是「同名的图片 + 视频」两个文件；重新合成时
     * 优先复用这张原图，避免从视频抽帧导致清晰度下降。
     * 单文件模式要求 JPEG（XMP 只能写进 JPEG），所以只找 jpg/jpeg。
     */
    private fun findSiblingImage(video: File, jpegOnly: Boolean): File? {
        val stem = video.nameWithoutExtension
        val parent = video.parentFile ?: return null
        val exts = if (jpegOnly) listOf("jpg", "jpeg")
        else listOf("jpg", "jpeg", "png", "webp")
        return exts.asSequence()
            .map { File(parent, "$stem.$it") }
            .firstOrNull { it.isFile && it.length() > 0 }
    }

    fun saveLive() {
        val s = _live.value
        val vid = File(s.videoPath)
        // 视频是**必需**的：实况图的动效就是这段视频，没有它就没有「动」。
        // 图片可选 —— 不选时从视频抽首帧当封面（尺寸天然一致）。
        if (!vid.exists()) {
            _live.value = s.copy(error = "先选择一段视频")
            return
        }
        if (s.working) return

        viewModelScope.launch {
            _live.value = s.copy(working = true, error = "", notice = null)
            val mode = if (s.synthMode == LiveSynthMode.AUTO) liveAutoMode else s.synthMode
            var fallback = false
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val settings = Engine.settings(ctx)
                    fallback = settings.outputDirIsFallback
                    val dir = File(settings.outputDir).apply { mkdirs() }

                    // 封面：用户选了图就用它，但**必须与视频同画幅**。
                    // 注意是画幅比例，不是像素尺寸：手机拍的 2160×3840 和导出/下载的
                    // 720×1280 都是 9:16，配在一起完全正常，只是清晰度不同。
                    // 比例不同才会出问题 —— 相册切到视频那一刻画面会跳变、变形。
                    //
                    // 没选图时先找「同目录、同文件名」的图片：从本应用下载的实况图
                    // 就是 01.jpg + 01.mp4 同名配对，重新合成时直接复用原图，
                    // 比从视频抽帧清晰得多（抽帧会再经历一次有损视频 + JPEG 编码）。
                    // 但用户手动拖过滑杆后，就按滑杆位置抽帧，否则会出现「拖了没生效」。
                    val singleFile = mode == LiveSynthMode.D || mode == LiveSynthMode.E
                    // ---- 裁剪（v2.2.2）：选了区间就重新编码成一段新视频；整段不裁则用原文件 ----
                    val fullDur = if (s.videoDurationMs > 0) s.videoDurationMs
                        else runCatching { Md5Media.probe(vid, Md5Media.VIDEO).durationMs }.getOrDefault(0L)
                    val trimStart = s.trimStartMs.coerceIn(0L, maxOf(0L, fullDur))
                    val trimEnd = (if (s.trimEndMs > 0) s.trimEndMs else fullDur)
                        .coerceIn(0L, maxOf(0L, fullDur))
                    val needsTrim = fullDur > 300 && (trimStart > 50 || trimEnd < fullDur - 50) &&
                        trimEnd > trimStart + 100
                    var trimmedFile: File? = null
                    try {
                        val effVid: File = if (needsTrim) {
                            val ff = File(ctx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
                                .absolutePath
                            val out = File(LivePhotoSynth.workDir(ctx), "trimmed.mp4")
                            if (out.exists()) out.delete()
                            VideoTrimmer.trim(vid, out, trimStart, trimEnd, ff)
                                .also { trimmedFile = it }
                        } else vid
                        // 裁剪后的实际时长可能比 trimEnd - trimStart 略短（关键帧/重编码边界），
                        // 用探测值兜底，避免封面定位落到最后一帧之后抽不到帧
                        val trimmedDur = if (needsTrim) {
                            (trimEnd - trimStart).let { planned ->
                                Md5Media.probe(effVid, Md5Media.VIDEO).durationMs
                                    .takeIf { it in 1..planned } ?: planned
                            }
                        } else fullDur

                        val sibling = if (s.imagePath.isBlank() && !s.coverManual) {
                            findSiblingImage(vid, jpegOnly = singleFile)
                        } else null
                        // 上传实况图又裁了视频时，原图那帧封面可能已被裁出区间 → 改从裁剪后的
                        // 视频抽帧，保证封面与可播放区间一致；不裁时仍优先用原图（更清晰）。
                        val useImage = s.imagePath.isNotBlank() && !s.coverManual &&
                            !(s.videoFromLivePhoto && needsTrim)
                        val cover: File = if (useImage) {
                            val img = File(s.imagePath)
                            if (!img.exists()) throw IllegalStateException("选中的图片不在了")
                            val imgInfo = Md5Media.probe(img, Md5Media.IMAGE)
                            val vidInfo = Md5Media.probe(effVid, Md5Media.VIDEO)
                            if (imgInfo.width > 0 && vidInfo.width > 0 &&
                                !sameAspect(imgInfo.width, imgInfo.height, vidInfo.width, vidInfo.height)
                            ) {
                                throw IllegalStateException(
                                    "图片是 ${imgInfo.width}×${imgInfo.height}（宽高比 " +
                                        "%.2f），视频是 ${vidInfo.width}×${vidInfo.height}（宽高比 %.2f），"
                                            .format(
                                                imgInfo.width.toDouble() / imgInfo.height,
                                                vidInfo.width.toDouble() / vidInfo.height,
                                            ) +
                                        "两者画幅比例不同。实况图的封面必须和视频同画幅，否则相册播放时画面会跳变 —— " +
                                        "分辨率不同没关系，比例一致就行。" +
                                        "请换一张同比例的图，或者清空图片让系统从视频抽帧（可拖动选择封面）。"
                                )
                            }
                            img
                        } else if (sibling != null) {
                            // 同目录同名的原图：直接复用，不再抽帧
                            sibling
                        } else {
                            // 自动抽帧：取**时长中点**，不是首帧。
                            // 首帧与视频第 0 帧像素级相同，相册播放时完全无缝衔接，
                            // 观感就是「播了一段视频」；手机拍的实况图封面本来就落在视频
                            // 中段，长按时会先看到静图、再跳回开头播放，才有「动起来」的过渡。
                            val coverPath = File(LivePhotoSynth.workDir(ctx), "cover.jpg")
                            val posMs = if (s.coverPositionMs >= 0 && fullDur > 0) {
                                // 封面选的是原视频时间轴上的点：换算到裁剪后的区间内，
                                // 到最末尾时留 50ms 余量，精确抽帧才一定抽得到画面
                                (s.coverPositionMs - trimStart)
                                    .coerceIn(0L, maxOf(0L, trimmedDur - 50L))
                            } else {
                                trimmedDur / 2
                            }
                            val res = Engine.extractCover(
                                ctx, effVid.absolutePath, coverPath.absolutePath, posMs / 1000.0,
                            )
                            if (!res.ok) throw IllegalStateException(
                                "从视频抽取封面失败：${res.error.ifBlank { "未知原因" }}"
                            )
                            coverPath
                        }

                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        // 默认名取自「用户实际选的那个素材」的**原始显示名**：
                        // 选了图就用图名，只选视频就用视频名。
                        // 不能用磁盘上的 name —— 缓存副本按槽位固定命名（video.mp4 / cover.jpg），
                        // 生成出来就全叫「video_实况_…」「cover_实况_…」，用户看不出是哪条素材。
                        val base = s.namePrefix.trim().ifBlank {
                            // 素材名拿不到可读内容（相册只给编号）时退回「实况」
                            val src = if (s.imagePath.isNotBlank()) s.imageLabel else s.videoLabel
                            LivePhotoSynth.defaultOutputBase(src)
                        }
                        val stem = "${base}_$stamp"
                        if (singleFile) {
                            val out = LivePhotoSynth.uniqueOut(dir, stem)
                            if (mode == LiveSynthMode.E) {
                                LivePhotoSynth.embedOppo(cover, effVid, out)
                            } else {
                                LivePhotoSynth.embed(cover, effVid, out)
                            }
                            MediaScannerConnection.scanFile(
                                ctx, arrayOf(out.absolutePath), null, null,
                            )
                            out
                        } else {
                            val files = LivePhotoSynth.pair(cover, effVid, dir, stem)
                            when (mode) {
                                // A：只留同名图片 + mp4，不写任何厂商私有数据
                                LiveSynthMode.A -> MediaScannerConnection.scanFile(
                                    ctx, files.map { it.absolutePath }.toTypedArray(), null, null,
                                )
                                // B / C：三步顺序不能换：写文件尾私有段（仅 C，id 在这里定）
                                // → 扫描入库 → 写媒体库字段。只登记本次这一对，不扫全目录。
                                LiveSynthMode.B, LiveSynthMode.C -> {
                                    val id = nextLivePhotoId()
                                    if (mode == LiveSynthMode.C) LivePhotoSynth.appendVivoTail(files[0], id)
                                    val left = AtomicInteger(files.size)
                                    MediaScannerConnection.scanFile(
                                        ctx, files.map { it.absolutePath }.toTypedArray(), null,
                                    ) { _, _ ->
                                        if (left.decrementAndGet() == 0) {
                                            stampLivePhotoPair(files[0], files[1], id)
                                        }
                                    }
                                }
                                LiveSynthMode.AUTO, LiveSynthMode.D, LiveSynthMode.E -> {}
                            }
                            files.first()
                        }
                    } finally {
                        trimmedFile?.let { runCatching { it.delete() } }
                    }
                }
            }
            _live.value = r.fold(
                onSuccess = {
                    val suffix = if (fallback) "（应用私有目录，相册和文件管理器看不到）" else ""
                    _live.value.copy(
                        working = false,
                        notice = "已保存到 ${it.absolutePath}$suffix",
                        savedPath = it.absolutePath,
                    )
                },
                onFailure = {
                    _live.value.copy(working = false, error = it.message ?: "合成失败")
                },
            )
        }
    }

    /**
     * 开关「下载完成时自动改写 MD5」。
     *
     * 不给一次性提示：这个开关本身就显示在解析页上，拨动后状态自己就说明了结果，
     * 再弹一句话属于多余。
     */
    fun setRewriteMd5(enabled: Boolean) {
        viewModelScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                runCatching { Engine.setRewriteMd5(ctx, enabled) }.getOrNull()
            }
            _settings.value = _settings.value.copy(loading = false, settings = fresh)
        }
    }

    /** 设置「图集按作者分文件夹」。失败时保留原设置，不弹提示。 */
    fun setGalleryAuthorFolder(enabled: Boolean) {
        viewModelScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                runCatching { Engine.setGalleryAuthorFolder(ctx, enabled) }.getOrNull()
            }
            if (fresh != null) {
                _settings.value = _settings.value.copy(loading = false, settings = fresh)
            }
        }
    }

    /** 下载当前作品的 BGM；与视频下载共用底部进度条。 */
    fun downloadBgm(video: Video) {
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching { Engine.startBgmDownload(ctx, video.sourceUrl) }
                    .getOrElse { "引擎异常：${it.message}" }
            }
            if (error != null) {
                _download.value = _download.value.copy(
                    type = "error", active = false, message = error
                )
            } else {
                syncDownloadService(true)
            }
        }
    }

    // ---- 授权 ----

    /**
     * 启动时做一次静默校验。
     *
     * 三种情况要分开处理：
     *   - 服务器说「授权仍然有效」→ 顺手更新 token（快到期时会换新的）；
     *   - 网络不通 → 什么都不做，本地凭证继续用（离线不能把人锁在门外）；
     *   - 服务器明确拒绝（停用 / 换绑 / token 过期）→ 先拿原密钥自动重激活一次
     *     （同一台设备重激活本来就合法，能救回「只是 token 过期」的人），
     *     重激活也失败才清掉凭证并弹框。
     */
    @Volatile
    private var licenseVerifying = false

    /** 设备信息联网上报的回调与节流时间（联网瞬间 onAvailable / onCapabilitiesChanged 会连着回调）。 */
    private var deviceReportCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastNetworkReportAt = 0L

    /**
     * 设备信息自动上报（v2.2.2 后台增强）：
     *  - 设备连上外网（首次联网、切换 Wi-Fi / 移动网络）时自动上报一次；
     *  - 每日首次连接外网（跨天后第一次联网 / 回到前台）再上报一次。
     *
     * 上报直接复用 /api/verify（已激活用户）或 /api/activate（校验失效时自动重激活），
     * 请求里带最新设备信息，服务端按内容比对写回，所以系统升级或 App 升级后的
     * Android / SDK / APP 版本号会在下一次联网时同步到管理后台。
     */
    private fun startDeviceInfoReporting() {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                reportDeviceInfoOnNetwork(network)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ) {
                    reportDeviceInfoOnNetwork(network)
                }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }.onSuccess { deviceReportCallback = cb }

        // 跨天时如果设备一直连着网、没有重新联网事件，也在零点后补一次当日首报
        viewModelScope.launch {
            while (isActive) {
                val now = Calendar.getInstance()
                val next = (now.clone() as Calendar).apply {
                    add(Calendar.DAY_OF_YEAR, 1)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 5)
                    set(Calendar.MILLISECOND, 0)
                }
                delay((next.timeInMillis - now.timeInMillis).coerceAtLeast(1000L))
                reportDeviceInfoIfDue()
            }
        }
    }

    private fun isNetworkValidated(): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun reportDeviceInfoOnNetwork(network: Network) {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val caps = cm.getNetworkCapabilities(network) ?: return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        ) return
        val now = System.currentTimeMillis()
        if (now - lastNetworkReportAt < 3_000L) return
        lastNetworkReportAt = now
        verifyLicenseInBackground()
    }

    /** 每日首次联网上报：当天还没成功上报过、且当前有可用外网时才发起。 */
    fun reportDeviceInfoIfDue() {
        if (!licenseStore.hasCredential) return
        if (licenseStore.lastDeviceReportDay() == LocalDate.now().toString()) return
        if (!isNetworkValidated()) return
        verifyLicenseInBackground()
    }

    override fun onCleared() {
        deviceReportCallback?.let { cb ->
            runCatching {
                (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        deviceReportCallback = null
        super.onCleared()
    }

    private fun verifyLicenseInBackground() {
        val key = licenseStore.key
        val token = licenseStore.token
        if (key.isBlank() || token.isBlank()) return
        if (licenseVerifying) return
        licenseVerifying = true

        viewModelScope.launch {
            try {
                val checked = withContext(Dispatchers.IO) {
                    runCatching { LicenseApi.verify(key, DeviceId.get(ctx), token) }
                }

                checked.onSuccess { res ->
                    applyActivated(res.key, res.token.ifBlank { token }, res.exp)
                    licenseStore.markDeviceReported()
                }

                val fatal = (checked.exceptionOrNull() as? LicenseApi.LicenseException)?.fatal == true
                if (!fatal) return@launch

                val retry = withContext(Dispatchers.IO) {
                    runCatching { LicenseApi.activate(key, DeviceId.get(ctx)) }
                }
                retry.fold(
                    onSuccess = { res ->
                        applyActivated(res.key, res.token, res.exp)
                        licenseStore.markDeviceReported()
                    },
                    onFailure = { e ->
                        licenseStore.clearToken()
                        _license.value = _license.value.copy(
                            activated = false,
                            trialLeft = licenseStore.trialLeft,
                            savedKey = licenseStore.key,
                            error = e.message ?: "授权已失效，请重新输入密钥",
                            dialog = true,
                        )
                    },
                )
            } finally {
                licenseVerifying = false
            }
        }
    }

    /** 服务端校验 / 激活成功后落盘并刷新界面状态（本地验签通过才关掉门禁弹窗）。 */
    private fun applyActivated(key: String, token: String, exp: Long) {
        licenseStore.save(key, token, exp)
        val ok = licenseStore.activated
        _license.value = _license.value.copy(
            activated = ok,
            trialLeft = licenseStore.trialLeft,
            savedKey = licenseStore.key,
            dialog = if (ok) false else _license.value.dialog,
            error = if (ok) "" else "授权凭证未能通过本地校验，请确认授权服务已更新后重试。",
        )
    }

    fun refreshLicense() {
        _license.value = _license.value.copy(
            activated = licenseStore.activated,
            trialLeft = licenseStore.trialLeft,
            savedKey = licenseStore.key,
        )
    }

    fun openLicenseDialog() {
        // 先刷新一次，保证 savedKey 跟上本地存储（预填上次用过的密钥）
        refreshLicense()
        _license.value = _license.value.copy(dialog = true, error = "")
    }

    fun dismissLicenseDialog() {
        if (_license.value.working) return
        _license.value = _license.value.copy(dialog = false, error = "")
    }

    fun consumeLicenseNotice() {
        _license.value = _license.value.copy(notice = null)
    }

    fun activateLicense(input: String) {
        if (_license.value.working) return
        val typed = input.trim()
        if (typed.isBlank()) {
            _license.value = _license.value.copy(error = "请先输入密钥")
            return
        }
        _license.value = _license.value.copy(working = true, error = "")
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LicenseApi.activate(typed, DeviceId.get(ctx)) }
            }
            _license.value = result.fold(
                onSuccess = { res ->
                    licenseStore.save(res.key, res.token, res.exp)
                    if (licenseStore.activated) {
                        licenseStore.markDeviceReported()
                        LicenseUi(
                            activated = true,
                            trialLeft = licenseStore.trialLeft,
                            savedKey = res.key,
                            notice = "激活成功，已解除次数限制",
                        )
                    } else {
                        _license.value.copy(
                            working = false,
                            activated = false,
                            savedKey = licenseStore.key,
                            error = "授权服务返回的凭证未能通过本地校验，请确认授权服务已更新后重试。",
                        )
                    }
                },
                onFailure = { e ->
                    _license.value.copy(working = false, error = e.message ?: "激活失败")
                },
            )
        }
    }

    /** 开发/测试用：清掉授权与试用计数，回到「刚装好」的状态。 */
    fun resetLicenseForTest() {
        // 异常环境里禁用这个测试入口，避免被用来反复重置额度
        if (compromised) return
        licenseStore.clearAll()
        trialCharged = false
        _license.value = LicenseUi(
            activated = false,
            trialLeft = LicenseStore.TRIAL_TOTAL,
            notice = "已清除授权与今日试用次数（测试）",
        )
    }

    /** 解析前的门禁。返回 false 时对话框已经弹好，调用方直接退出即可。 */
    private fun licenseGate(): Boolean {
        // 硬拦截（签名不符 / 注入框架 / 调试器）：每次解析前复查
        val hard = SecurityGuard.hardBlockReason(ctx, refresh = true)
        if (hard.isNotEmpty()) {
            _license.value = _license.value.copy(dialog = true, error = hard)
            return false
        }
        refreshLicense()
        if (licenseStore.activated) return true
        // 本地有凭证但没通过验签（旧版 HMAC / 已过期 / 被篡改）：自动联网换发 / 重新校验
        if (licenseStore.hasCredential) {
            verifyLicenseInBackground()
            val msg = if (!licenseStore.tokenIsV2) {
                "授权凭证需要联网升级校验，正在联网更新，请稍后重试；若仍失败请重新输入密钥。"
            } else {
                "授权凭证无效或已过期，正在联网校验，请稍后重试；若仍失败请重新输入密钥。"
            }
            _license.value = _license.value.copy(dialog = true, error = msg)
            return false
        }
        // 防渗透：Root / 模拟器环境不提供可绕过的免费试用，要求走服务端激活
        if (compromised) {
            _license.value = _license.value.copy(
                dialog = true,
                error = "检测到设备环境异常（Root / 模拟器 / 注入 / 调试器），" +
                    "未激活的免费试用在此环境不可用，请输入密钥激活。",
            )
            return false
        }
        if (licenseStore.trialLeft > 0) return true
        _license.value = _license.value.copy(dialog = true, error = "")
        return false
    }

    /** 一次成功的解析只扣一次，WebView 两段式流程也只扣一次。 */
    private fun chargeTrialOnce() {
        if (trialCharged) return
        trialCharged = true
        if (SecurityGuard.hardBlockReason(ctx, refresh = true).isNotEmpty()) return
        if (licenseStore.activated) return
        if (compromised) return
        licenseStore.addTrial()
        refreshLicense()
    }

    // ---- 外观 ----

    /**
     * 切换外观模式。改完立刻落盘 —— 这里没有「保存」按钮，点了就该生效并记住。
     * 不落盘的话，用户下次冷启动会被打回跟随系统，看起来就像设置没生效。
     */
    fun setThemeMode(mode: ThemeMode) {
        if (_themeMode.value == mode) return
        _themeMode.value = mode
        ThemePrefs.save(ctx, mode)
    }

    // ---- 检查更新 ----

    // ---- 存储权限 ----

    /**
     * 检查存储权限。
     *
     * 没有这个权限也能用（引擎会自动回退到应用私有目录），但下载的文件
     * 用文件管理器看不到，用户找不到。所以要主动引导一次。
     */
    fun refreshStoragePermission() {
        val missing = !hasAllFilesAccess()
        val changed = missing != _needStoragePermission.value
        _needStoragePermission.value = missing
        // 权限状态变了 = 输出目录很可能也跟着变了（刚授权就该从私有目录切回
        // 系统「下载」目录）。引擎那边每次读设置都会重新探测，所以这里只要重读一次。
        // 只在真的变了时才读，否则每次切回前台都要白跑一趟引擎。
        if (changed) refreshSettings()
    }

    private fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ 用「所有文件访问」这个特殊权限，不是普通的运行时权限，
            // 只能跳系统设置页让用户手动开，所以没法用 requestPermissions 申请
            Environment.isExternalStorageManager()
        } else {
            ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    /**
     * 检查 GitHub 上的最新版本。
     *
     * 网络失败不视为「异常」而是要如实告知的信息 —— 用户要求「因为网络原因
     * 无法检查同样也是提示告知」，所以每种失败都由 UpdateChecker 给出
     * 具体的中文原因，这里原样透传给界面。
     */
    fun checkUpdate() {
        if (_update.value is UpdateUi.Checking || _update.value is UpdateUi.Downloading) return
        _update.value = UpdateUi.Checking
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { UpdateChecker.check(BuildConfig.VERSION_NAME) }
                    .getOrElse {
                        UpdateChecker.Result.Failed(
                            "检查更新时出错：${it.message ?: it.javaClass.simpleName}"
                        )
                    }
            }
            _update.value = when (result) {
                is UpdateChecker.Result.Available -> {
                    // 已经下载过同一个版本，就别再让用户重下：直接回到可安装状态
                    val cached = downloadedApkPath(result.version)
                    if (cached != null) {
                        UpdateUi.Ready(result.version, cached)
                    } else {
                        UpdateUi.Available(
                            version = result.version,
                            url = result.downloadUrl,
                            notes = result.notes,
                            directApk = result.directApk,
                        )
                    }
                }
                is UpdateChecker.Result.UpToDate -> UpdateUi.UpToDate
                is UpdateChecker.Result.Failed -> UpdateUi.Failed(result.reason)
            }
        }
    }

    /** 已下载的更新包位置；同一版本只有一个文件。 */
    private fun updateApkFile(version: String): File =
        File(File(ctx.cacheDir, "updates"), "update-$version.apk")

    /** 本地已有下载完成的同版本安装包、且确认是本人应用时返回路径，否则 null。 */
    private fun downloadedApkPath(version: String): String? {
        val f = updateApkFile(version)
        if (!f.isFile) return null
        val info = ctx.packageManager.getPackageArchiveInfo(f.absolutePath, 0)
        return if (info != null && info.packageName == ctx.packageName) f.absolutePath else null
    }

    /** 应用内直接下载最新版本的 APK（不跳浏览器），完成后进入可安装状态。 */
    fun downloadUpdate() {
        val cur = _update.value as? UpdateUi.Available ?: return
        if (!cur.directApk) return
        _update.value = UpdateUi.Downloading(cur.version, 0)
        viewModelScope.launch {
            val dest = updateApkFile(cur.version)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    dest.parentFile?.mkdirs()
                    UpdateChecker.downloadApk(cur.url, dest) { pct ->
                        val s = _update.value
                        if (s is UpdateUi.Downloading) _update.value = s.copy(percent = pct)
                    }
                    // 只认本应用的包，避免把错误页面 / 其他文件当安装包
                    if (downloadedApkPath(cur.version) == null) {
                        dest.delete()
                        throw IllegalStateException("下载到的文件不是本应用的安装包，请稍后重试。")
                    }
                }
            }
            _update.value = result.fold(
                onSuccess = { UpdateUi.Ready(cur.version, dest.absolutePath) },
                onFailure = { UpdateUi.Failed(it.message ?: "下载更新失败，请稍后重试。") },
            )
        }
    }

    /** 调起系统安装器安装已下载的 APK；未授权「安装未知应用」时先去系统设置。 */
    fun installUpdate() {
        val cur = _update.value as? UpdateUi.Ready ?: return
        val file = File(cur.path)
        if (!file.isFile) {
            _update.value = UpdateUi.Failed("安装包已不存在，请重新检查更新并下载。")
            return
        }
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            _update.value = cur.copy(needPermission = true)
            runCatching {
                ctx.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${ctx.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        if (cur.needPermission) _update.value = cur.copy(needPermission = false)
        runCatching {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }.onFailure {
            _update.value = UpdateUi.Failed(
                "无法调起系统安装器：${it.message ?: it.javaClass.simpleName}"
            )
        }
    }

    fun dismissUpdate() {
        _update.value = UpdateUi.Idle
    }
}
