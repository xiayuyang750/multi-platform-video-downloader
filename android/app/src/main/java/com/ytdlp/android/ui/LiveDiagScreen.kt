package com.ytdlp.android.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.exifinterface.media.ExifInterface
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ytdlp.android.BuildConfig
import com.ytdlp.android.engine.DeviceProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val ALBUM_REL = "Pictures/水印工坊诊断"
private const val DIAG_PREFIX = "sw_live_diag_"

data class SampleChecks(
    val badge: Boolean = false,
    val play: Boolean = false,
    val edit: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("liveBadge", badge)
        put("canPlay", play)
        put("canEdit", edit)
    }
}

data class MediaRowReport(
    val label: String,
    val uri: String,
    val allColumns: List<String>,
    val related: Map<String, String>,
)

/** 诊断生成的一组测试样本：文件已经写进相册，等待用户在系统相册里确认能否识别。 */
data class DiagSample(
    val key: String,
    val title: String,
    val desc: String,
    val files: List<String>,
    val uris: List<Uri>,
    val note: String,
    val rows: List<MediaRowReport> = emptyList(),
    /** 这组样本应写入的时间（毫秒）：A 最旧 → E 最新，同组 jpg / mp4 共用 */
    val timeMs: Long = 0L,
)

data class DiagGeneration(
    val samples: List<DiagSample>,
    val allColumns: List<String>,
    /** 时间写入方式与回读校验结果，用于页面提示和报告 */
    val timeNote: String = "",
)

/**
 * 实况策略诊断页（测试版本功能）。
 *
 * 除了生成五组候选样本（A–E）、让系统相册做黑盒判定之外，还支持：
 *  - 采集机型、ROM 属性、相册包名与版本、MediaStore 全部列；
 *  - 选择一张目标品牌相机拍的原生实况图，解析其 XMP / 尾部标记 / 内嵌 MP4；
 *  - 按「实况标识 / 可播放 / 可编辑」三维记录相册反馈；
 *  - 导出 Markdown + JSON 结构化报告。
 */
@Composable
fun LiveDiagScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var busy by remember { mutableStateOf(false) }
    var samples by remember { mutableStateOf<List<DiagSample>>(emptyList()) }
    var mediaColumns by remember { mutableStateOf<List<String>>(emptyList()) }
    var checks by remember { mutableStateOf<Map<String, SampleChecks>>(emptyMap()) }
    var nativeAnalysis by remember { mutableStateOf<NativeAnalysis?>(null) }
    var status by remember { mutableStateOf("") }
    var timeNote by remember { mutableStateOf("") }
    val deviceInfo = remember { runCatching { LiveDiagAnalyzer.collectDeviceInfo(context) }.getOrElse { DiagDeviceInfo(emptyMap(), emptyList()) } }
    val profile = remember { runCatching { DeviceProfileStore.get(context) }.getOrNull() }

    val reportMd = remember(samples, checks, nativeAnalysis, timeNote) {
        if (samples.isEmpty() && nativeAnalysis == null) "" else buildReportMd(context, deviceInfo, samples, checks, nativeAnalysis, mediaColumns, timeNote)
    }
    val reportJson = remember(samples, checks, nativeAnalysis, timeNote) {
        if (samples.isEmpty() && nativeAnalysis == null) "" else buildReportJson(context, deviceInfo, samples, checks, nativeAnalysis, mediaColumns, timeNote)
    }

    // 完整报告要读回这些样本在系统媒体库里的收录情况和字段，所以必须先拿到读取权限。
    // Android 13+ 图片和视频是两个独立权限（样本里既有 jpg 也有 mp4，缺一个字段就缺一半），
    // Android 12 及以下统一是 READ_EXTERNAL_STORAGE。
    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    fun hasReadPermission(): Boolean = requiredPermissions.all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }
    var permDialog by remember { mutableStateOf(false) }
    var permDenied by remember { mutableStateOf(false) }

    val startGeneration = {
        busy = true
        status = "正在生成测试样本并读取媒体库字段…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { generateSamples(context) }
            }
            result.onSuccess { gen ->
                samples = gen.samples
                mediaColumns = gen.allColumns
                checks = emptyMap()
                timeNote = gen.timeNote
                status = "已生成 ${gen.samples.count { it.uris.isNotEmpty() }} 组测试样本，请打开系统相册逐个查看。"
            }.onFailure {
                status = "生成失败：${it.message ?: it.javaClass.simpleName}"
            }
            busy = false
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // 重新查一遍系统状态再判断：Android 14+ 用户可能只选了「部分照片」，
        // 此时 READ_MEDIA_IMAGES 仍算拒绝，读不到自己生成的样本。
        if (hasReadPermission()) {
            permDenied = false
            startGeneration()
        } else {
            permDenied = true
            status = ""
        }
    }

    val nativePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        status = "正在分析原生实况样本…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                LiveDiagAnalyzer.analyzeNative(context, uri)
            }
            nativeAnalysis = result
            status = if (result.ok) "原生样本分析完成。" else "原生样本分析失败：${result.error}"
            busy = false
        }
    }

    val saveMarkdownLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        saveTextToUri(context, uri, reportMd, "诊断报告已保存为 Markdown 文档。") { status = it }
    }

    val saveJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        saveTextToUri(context, uri, reportJson, "诊断报告已保存为 JSON 文档。") { status = it }
    }

    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Dim.screenPadding)
            .padding(top = Dim.gapSm, bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(Dim.gapLg),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack, enabled = !busy) {
                Text("返回", fontSize = Font.body, color = tone.accent)
            }
            Text(
                "实况诊断",
                style = MaterialTheme.typography.titleLarge,
                color = tone.text,
            )
        }

        Card {
            FieldLabel("当前设备")
            Spacer12()
            Text(
                "${Build.MANUFACTURER} / ${Build.BRAND} ${Build.MODEL}（${Build.DEVICE}）",
                fontSize = Font.body,
                fontWeight = FontWeight.Medium,
                color = tone.text,
            )
            Spacer12()
            Hint("Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
            if (deviceInfo.romProps.isNotEmpty()) {
                Spacer12()
                Hint("ROM 属性：" + deviceInfo.romProps.entries.joinToString("；") { "${it.key}=${it.value}" })
            }
            if (deviceInfo.galleries.isNotEmpty()) {
                Spacer12()
                Hint("相册版本：" + deviceInfo.galleries.joinToString("；") {
                    "${it.pkg} ${it.versionName} (${it.versionCode})"
                })
            }
            Spacer12()
            Hint("当前自动判断的保存方案：${profile?.summary ?: "未知"}")
        }

        Card {
            FieldLabel("这个页面做什么")
            Spacer12()
            Hint(
                "会在相册的「$ALBUM_REL」目录生成五组候选样本，用来判断这台手机的系统相册认哪种实况格式：\n" +
                    "A：纯同名双文件（jpg + mp4）\n" +
                    "B：同名双文件 + 尝试写 MediaStore 的 live_photo 字段\n" +
                    "C：同名双文件 + vivo 尾段 + live_photo 字段（vivo / iQOO 方案）\n" +
                    "D：单文件 Motion Photo（XMP + 末尾内嵌 MP4）\n" +
                    "E：单文件 O Live Photo（OpCamera XMP + EXIF 标记 + MPF + 末尾内嵌 MP4；OPPO / 一加 / realme 方案）\n\n" +
                    "生成后请打开系统相册，逐个点开 A/B/C/D/E，分别确认：是否显示「动态照片 / 实况」标识、能否长按或点击播放动效、能否编辑/更换封面。回到这里按实际表现勾选，再导出报告。\n\n" +
                    "样本图片和 A/B/C 的独立视频都会标注 A–E 字母，时间按 A 最旧 → E 最新写入（同组 jpg / mp4 同时间）；D/E 为单文件实况不产生独立视频。部分机型相册不接受自定义时间、也不会把同名图片和视频合并在一起，届时直接按各自画面上的字母辨认样本。\n\n" +
                    "另外可以选择一张该品牌相机拍的原生实况照片，用来解析它的 XMP、EXIF 标记、尾部标记和内嵌 MP4。"
            )
        }

        Card {
            FieldLabel("原生实况样本分析（可选）")
            Spacer12()
            Hint("选择一张该手机自带相机拍的实况照片（如红米/OPPO/荣耀/华为/三星等），用来查看它真正的文件结构。")
            Spacer12()
            GhostButton(
                text = if (nativeAnalysis == null) "选择原生实况照片" else "重新选择原生实况照片",
                enabled = !busy,
                onClick = {
                    nativePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                modifier = Modifier.fillMaxWidth(),
            )
            nativeAnalysis?.let { analysis ->
                Spacer12()
                SelectionContainer {
                    Text(
                        analysis.toMarkdown(),
                        fontSize = Font.hint,
                        lineHeight = 18.sp,
                        color = if (analysis.ok) tone.textMuted else tone.danger,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        Card {
            FieldLabel("测试样本")
            Spacer12()
            if (timeNote.isNotBlank()) {
                Hint(timeNote)
                Spacer12()
            }
            if (samples.isEmpty()) {
                Hint("还没有生成测试样本。点下方按钮生成后再去系统相册查看。")
            } else {
                samples.forEach { s ->
                    val c = checks[s.key] ?: SampleChecks()
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text(
                            s.title,
                            fontSize = Font.body,
                            fontWeight = FontWeight.Medium,
                            color = tone.text,
                        )
                        Text(s.desc, fontSize = Font.hint, color = tone.textMuted)
                        Text(
                            "写入：${s.note}",
                            fontSize = Font.hint,
                            color = if (s.note.startsWith("失败")) tone.danger else tone.textMuted,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CheckRow("实况标识", c.badge) {
                                checks = checks + (s.key to c.copy(badge = it))
                            }
                            CheckRow("可播放", c.play) {
                                checks = checks + (s.key to c.copy(play = it))
                            }
                            CheckRow("可编辑", c.edit) {
                                checks = checks + (s.key to c.copy(edit = it))
                            }
                        }
                    }
                }
                Spacer12()
                Hint("按系统相册里的实际表现勾选：有「动态照片 / 实况」标识、长按或点击能播放、能编辑封面，分别对应三项。")
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(Dim.gapSm)) {
            PrimaryButton(
                text = if (busy) "处理中…" else "生成测试样本并读取媒体库字段",
                enabled = !busy,
                onClick = {
                    if (hasReadPermission()) {
                        permDenied = false
                        startGeneration()
                    } else {
                        permDialog = true
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (permDenied) {
                Hint("未授予照片和视频访问权限，读不到媒体库字段，生成不了完整报告。点上方按钮可重新授权。")
            }
            GhostButton(
                text = "复制诊断报告",
                enabled = reportMd.isNotBlank() && !busy,
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("实况诊断报告", reportMd))
                    status = "诊断报告已复制到剪贴板。"
                },
                modifier = Modifier.fillMaxWidth(),
            )
            GhostButton(
                text = "分享诊断报告",
                enabled = reportMd.isNotBlank() && !busy,
                onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "水印工坊实况诊断报告")
                        putExtra(Intent.EXTRA_TEXT, reportMd)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "分享诊断报告"))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            GhostButton(
                text = "保存为 MD 文档",
                enabled = reportMd.isNotBlank() && !busy,
                onClick = { saveMarkdownLauncher.launch(baseReportFileName("md")) },
                modifier = Modifier.fillMaxWidth(),
            )
            GhostButton(
                text = "保存为 JSON 文档",
                enabled = reportJson.isNotBlank() && !busy,
                onClick = { saveJsonLauncher.launch(baseReportFileName("json")) },
                modifier = Modifier.fillMaxWidth(),
            )
            GhostButton(
                text = "清理测试文件",
                enabled = !busy,
                danger = true,
                onClick = {
                    busy = true
                    status = "正在清理…"
                    scope.launch {
                        val removed = withContext(Dispatchers.IO) {
                            runCatching { cleanupDiagnosticFiles(context) }.getOrDefault(-1)
                        }
                        samples = emptyList()
                        checks = emptyMap()
                        mediaColumns = emptyList()
                        timeNote = ""
                        status = if (removed >= 0) {
                            "已清理诊断测试文件（$removed 项）。"
                        } else {
                            "清理失败，请到系统相册手动删除「水印工坊诊断」目录。"
                        }
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (status.isNotBlank()) {
            Text(status, fontSize = Font.hint, color = tone.accent)
        }

        if (permDialog) {
            AlertDialog(
                onDismissRequest = { permDialog = false },
                title = {
                    Text("需要授予照片和视频访问权限", fontWeight = FontWeight.SemiBold)
                },
                text = {
                    Text(
                        "完整报告需要读取系统媒体库中这几组样本的收录情况和字段，" +
                            "用来判断相册有没有把它们识别为实况。\n\n" +
                            "没有这个权限只能写入样本、读不到判定依据，报告会不完整，" +
                            "所以生成前需要先授权。\n\n" +
                            "如果系统弹出选择窗口，请选「允许访问全部照片和视频」——" +
                            "只选部分照片读不到本页生成的样本。",
                        fontSize = Font.body,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        permDialog = false
                        permissionLauncher.launch(requiredPermissions)
                    }) { Text("去授权", color = tone.accent) }
                },
                dismissButton = {
                    TextButton(onClick = { permDialog = false }) {
                        Text("取消", color = tone.textMuted)
                    }
                },
            )
        }

        if (reportMd.isNotBlank()) {
            Card {
                FieldLabel("诊断报告预览")
                Spacer12()
                SelectionContainer {
                    Text(
                        reportMd,
                        fontSize = Font.hint,
                        lineHeight = 18.sp,
                        color = tone.textMuted,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 8.dp)) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, fontSize = Font.hint, color = tone.textMuted)
    }
}

private fun saveTextToUri(ctx: Context, uri: Uri, text: String, okMsg: String, onStatus: (String) -> Unit) {
    val ok = runCatching {
        ctx.contentResolver.openOutputStream(uri)?.use { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
            ?: error("无法打开输出文件")
    }.isSuccess
    onStatus(if (ok) okMsg else "保存失败，请重试。")
}

private fun baseReportFileName(ext: String): String {
    val brand = Build.BRAND.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val model = Build.MODEL.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    return "水印工坊实况诊断报告_${brand}_${model}_$ts.$ext"
}

// ==================== 样本生成与媒体库探测 ====================

private fun generateSamples(ctx: Context): DiagGeneration {
    check(Build.VERSION.SDK_INT >= 29) { "诊断样本写入需要 Android 10 及以上" }
    val runId = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    val work = File(ctx.cacheDir, "live_diag_work").apply {
        deleteRecursively()
        mkdirs()
    }
    try {
        val baseJpg = File(work, "sample.jpg")
        val baseMp4 = File(work, "sample.mp4")
        copyAsset(ctx, "live_diag/sample.jpg", baseJpg)
        copyAsset(ctx, "live_diag/sample.mp4", baseMp4)
        // A/B/C 是“同名双文件”候选，在部分机型上会单独显示为视频条目，
        // 所以视频画面里也烧上对应字母；D/E 单文件实况仍内嵌原始 sample.mp4。
        val labeledMp4 = mapOf(
            "A" to File(work, "sample_A.mp4").also { copyAsset(ctx, "live_diag/sample_A.mp4", it) },
            "B" to File(work, "sample_B.mp4").also { copyAsset(ctx, "live_diag/sample_B.mp4", it) },
            "C" to File(work, "sample_C.mp4").also { copyAsset(ctx, "live_diag/sample_C.mp4", it) },
        )

        runCatching { cleanupDiagnosticFiles(ctx) }

        val prefix = "$DIAG_PREFIX${runId}_"
        val out = mutableListOf<DiagSample>()
        val mode = diagTimeMode()

        // 时间顺序：A 最旧 → E 最新，同组 jpg / mp4 共用同一时间。
        // 取过去 10 分钟到 6 分钟、每组间隔 1 分钟，落在过去且间隔明显，方便相册排序。
        val baseTakenMs = System.currentTimeMillis() - 10 * 60_000L
        val groupStepMs = 60_000L
        fun takenFor(letter: String): Long = baseTakenMs + (letter[0] - 'A') * groupStepMs
        fun labeled(letter: String): File =
            labeledJpeg(baseJpg, File(work, "${letter}_labeled.jpg"), letter, takenFor(letter))

        // A. 纯同名双文件，不写任何厂商字段
        out += runCatching {
            val taken = takenFor("A")
            val img = insertMedia(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${prefix}A_pair.jpg", "image/jpeg", labeled("A"), taken, mode)
            val vid = insertMedia(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "${prefix}A_pair.mp4", "video/mp4", labeledMp4.getValue("A"), taken, mode)
            DiagSample(
                "A", "A · 纯同名双文件", "图片 + 同名 mp4，不写任何厂商字段",
                listOf("${prefix}A_pair.jpg", "${prefix}A_pair.mp4"), listOf(img, vid), "已写入相册",
                timeMs = taken,
            )
        }.getOrElse { e -> DiagSample("A", "A · 纯同名双文件", "图片 + 同名 mp4，不写任何厂商字段", emptyList(), emptyList(), failNote(e), timeMs = takenFor("A")) }

        // B. 同名双文件 + 尝试写 live_photo 字段
        out += runCatching {
            val taken = takenFor("B")
            val stamp = liveStamp(1)
            val img = insertMedia(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${prefix}B_field.jpg", "image/jpeg", labeled("B"), taken, mode)
            val vid = insertMedia(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "${prefix}B_field.mp4", "video/mp4", labeledMp4.getValue("B"), taken, mode)
            val r1 = trySetLivePhoto(ctx, img, stamp)
            val r2 = trySetLivePhoto(ctx, vid, stamp)
            DiagSample(
                "B", "B · 同名双文件 + live_photo 字段", "尝试写系统媒体库的 live_photo 字段；无此列会标注不可用",
                listOf("${prefix}B_field.jpg", "${prefix}B_field.mp4"), listOf(img, vid),
                "live_photo 图片=$r1；视频=$r2",
                timeMs = taken,
            )
        }.getOrElse { e -> DiagSample("B", "B · 同名双文件 + live_photo 字段", "尝试写系统媒体库的 live_photo 字段；无此列会标注不可用", emptyList(), emptyList(), failNote(e), timeMs = takenFor("B")) }

        // C. 同名双文件 + vivo 尾段 + live_photo 字段
        out += runCatching {
            val taken = takenFor("C")
            val stamp = liveStamp(2)
            val cJpg = labeled("C")
            LivePhotoSynth.appendVivoTail(cJpg, stamp)
            val img = insertMedia(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${prefix}C_vivo.jpg", "image/jpeg", cJpg, taken, mode)
            val vid = insertMedia(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "${prefix}C_vivo.mp4", "video/mp4", labeledMp4.getValue("C"), taken, mode)
            val r1 = trySetLivePhoto(ctx, img, stamp)
            val r2 = trySetLivePhoto(ctx, vid, stamp)
            DiagSample(
                "C", "C · 同名双文件 + vivo 尾段 + live_photo", "vivo / iQOO 当前方案",
                listOf("${prefix}C_vivo.jpg", "${prefix}C_vivo.mp4"), listOf(img, vid),
                "已追加 vivo 尾段；live_photo 图片=$r1；视频=$r2",
                timeMs = taken,
            )
        }.getOrElse { e -> DiagSample("C", "C · 同名双文件 + vivo 尾段 + live_photo", "vivo / iQOO 当前方案", emptyList(), emptyList(), failNote(e), timeMs = takenFor("C")) }

        // D. 单文件 Motion Photo（XMP + 末尾内嵌 MP4）
        out += runCatching {
            val taken = takenFor("D")
            val dFile = File(work, "D_motion.jpg")
            LivePhotoSynth.embed(labeled("D"), baseMp4, dFile)
            val uri = insertMedia(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${prefix}D_motion.jpg", "image/jpeg", dFile, taken, mode)
            DiagSample(
                "D", "D · 单文件 Motion Photo", "JPEG 内嵌 MP4 + XMP 声明（Google 规范）",
                listOf("${prefix}D_motion.jpg"), listOf(uri), "已写入相册（单文件）",
                timeMs = taken,
            )
        }.getOrElse { e -> DiagSample("D", "D · 单文件 Motion Photo", "JPEG 内嵌 MP4 + XMP 声明（Google 规范）", emptyList(), emptyList(), failNote(e), timeMs = takenFor("D")) }

        // E. 单文件 O Live Photo（OPPO / 一加 / realme 方案）
        out += runCatching {
            val taken = takenFor("E")
            val eFile = File(work, "E_oppo.jpg")
            LivePhotoSynth.embedOppo(labeled("E"), baseMp4, eFile)
            val uri = insertMedia(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${prefix}E_oppo.jpg", "image/jpeg", eFile, taken, mode)
            DiagSample(
                "E", "E · 单文件 O Live Photo", "OpCamera XMP + EXIF 标记 + MPF + 末尾内嵌 MP4（OPPO / 一加 / realme 方案）",
                listOf("${prefix}E_oppo.jpg"), listOf(uri), "已写入相册（单文件）",
                timeMs = taken,
            )
        }.getOrElse { e -> DiagSample("E", "E · 单文件 O Live Photo", "OpCamera XMP + EXIF 标记 + MPF + 末尾内嵌 MP4（OPPO / 一加 / realme 方案）", emptyList(), emptyList(), failNote(e), timeMs = takenFor("E")) }

        var allColumns: List<String> = emptyList()
        fun refreshRows(src: List<DiagSample>): List<DiagSample> = src.map { s ->
            val rows = s.uris.mapIndexed { index, uri ->
                val label = if (s.uris.size > 1) (if (index == 0) "图片" else "视频") else "媒体项"
                val row = queryMediaRow(ctx, label, uri)
                if (allColumns.isEmpty() && row.allColumns.isNotEmpty()) allColumns = row.allColumns
                row
            }
            s.copy(rows = rows)
        }

        var withRows = refreshRows(out)
        var (timeOk, timeDetail) = checkTimeOrder(withRows)
        var retried = false
        if (!timeOk && withRows.any { it.timeMs > 0L }) {
            // 品牌预判没覆盖到的新 ROM / 未知品牌：统一按“提交后再写一次”兜底重试
            withRows.forEach { s ->
                if (s.timeMs > 0L) {
                    s.uris.forEach { uri -> runCatching { applyTimestampsAfterCommit(ctx, uri, s.timeMs) } }
                }
            }
            withRows = refreshRows(withRows)
            val second = checkTimeOrder(withRows)
            timeOk = second.first
            timeDetail = second.second
            retried = true
        }
        val note = "时间写入方式：${mode.label}${if (retried) "（已兜底二次写回）" else ""}；" +
            "A→E 从旧到新回读${if (timeOk) "生效" else "未生效"}（$timeDetail）"
        return DiagGeneration(withRows, allColumns, note)
    } finally {
        runCatching { work.deleteRecursively() }
    }
}

private fun copyAsset(ctx: Context, path: String, dst: File) {
    ctx.assets.open(path).use { input ->
        dst.outputStream().use { output -> input.copyTo(output) }
    }
}

private enum class DiagTimeMode(val label: String, val postUpdate: Boolean) {
    INSERT_ONLY("插入时写入（datetaken + date_modified）", false),
    POST_UPDATE("插入后二次写回（datetaken + date_modified + date_added）", true),
}

/**
 * 按品牌 / 系统版本自适应选择时间写入方式：
 * - OPPO 系（OPPO / 一加 / realme）Android 15 及以下（如 ColorOS 15 的 Reno11 5G）插入时写入即可；
 * - OPPO 系 Android 16 及以上（如 realme UI 7.0 的真我 GT Neo 5 SE）实测插入时 datetaken 被清空、
 *   date_added / date_modified 被改成同一入库秒，需要在清 IS_PENDING 后再写回一次；
 * - 其他品牌先按插入时写入，若回读顺序不生效会自动兜底二次写回。
 */
private fun diagTimeMode(): DiagTimeMode {
    val ids = listOf(Build.MANUFACTURER, Build.BRAND).map { it.trim().lowercase(Locale.ROOT) }
    val oplus = ids.any { it in setOf("oppo", "oneplus", "realme", "oplus") }
    return if (oplus && Build.VERSION.SDK_INT >= 36) DiagTimeMode.POST_UPDATE else DiagTimeMode.INSERT_ONLY
}

/** 复制底图并叠上 A–E 字母标识，同时写入 EXIF 拍摄时间（部分机型媒体库按 EXIF 抽取 datetaken） */
private fun labeledJpeg(src: File, dst: File, letter: String, takenMs: Long): File {
    val bmp = BitmapFactory.decodeFile(src.absolutePath) ?: throw IOException("读取诊断底图失败")
    val canvasBmp = bmp.copy(Bitmap.Config.ARGB_8888, true) ?: bmp
    if (canvasBmp !== bmp) bmp.recycle()
    val canvas = Canvas(canvasBmp)
    val w = canvasBmp.width.toFloat()
    val h = canvasBmp.height.toFloat()
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textSize = w * 0.34f
        textAlign = Paint.Align.CENTER
        color = Color.WHITE
    }
    val band = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    canvas.drawRect(0f, h * 0.5f - text.textSize * 0.72f, w, h * 0.5f + text.textSize * 0.72f, band)
    val baseline = h * 0.5f - (text.descent() + text.ascent()) / 2f
    canvas.drawText(letter, w * 0.5f, baseline, text)
    dst.outputStream().use { os -> canvasBmp.compress(Bitmap.CompressFormat.JPEG, 92, os) }
    canvasBmp.recycle()
    runCatching {
        val exif = ExifInterface(dst.absolutePath)
        val formatted = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(takenMs))
        exif.setAttribute(ExifInterface.TAG_DATETIME, formatted)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, formatted)
        exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, formatted)
        exif.saveAttributes()
    }
    return dst
}

/** 清 IS_PENDING 后再次写回时间；date_added 可能不可写，失败时退回只写前两项 */
private fun applyTimestampsAfterCommit(ctx: Context, uri: Uri, takenAtMs: Long) {
    val base = ContentValues().apply {
        put("datetaken", takenAtMs)
        put(MediaStore.MediaColumns.DATE_MODIFIED, takenAtMs / 1000L)
    }
    val withAdded = ContentValues(base).apply {
        put(MediaStore.MediaColumns.DATE_ADDED, takenAtMs / 1000L)
    }
    runCatching { ctx.contentResolver.update(uri, withAdded, null, null) }
        .onFailure { runCatching { ctx.contentResolver.update(uri, base, null, null) } }
}

private fun effectiveTakenMs(row: MediaRowReport): Long? {
    fun longOf(key: String): Long? = row.related[key]?.trim()?.toLongOrNull()
    longOf("datetaken")?.takeIf { it > 0L }?.let { return it }
    longOf("date_modified")?.takeIf { it > 0L }?.let { return it * 1000L }
    longOf("date_added")?.takeIf { it > 0L }?.let { return it * 1000L }
    return null
}

/** 回读 A–E 五组样本的拍摄时间，要求严格递增（A 最旧 → E 最新） */
private fun checkTimeOrder(samples: List<DiagSample>): Pair<Boolean, String> {
    val ordered = samples.sortedBy { it.key }
    val vals = ordered.map { s -> s.key to s.rows.firstOrNull()?.let(::effectiveTakenMs) }
    val keysOk = ordered.map { it.key } == listOf("A", "B", "C", "D", "E")
    val ok = keysOk && vals.all { it.second != null } &&
        vals.zipWithNext().all { (a, b) -> (b.second ?: 0L) > (a.second ?: 0L) }
    return ok to vals.joinToString(" ") { (k, v) -> "$k=${v ?: "?"}" }
}

private fun insertMedia(
    ctx: Context, collection: Uri, displayName: String, mime: String, src: File,
    takenAtMs: Long, mode: DiagTimeMode,
): Uri {
    val resolver = ctx.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, ALBUM_REL)
        // 写入拍摄时间（毫秒）与修改时间（秒）；部分 ROM 会忽略，由模式与回读兜底
        put("datetaken", takenAtMs)
        put(MediaStore.MediaColumns.DATE_MODIFIED, takenAtMs / 1000L)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(collection, values) ?: throw IOException("媒体库插入失败：$displayName")
    try {
        resolver.openOutputStream(uri)?.use { out ->
            src.inputStream().use { input -> input.copyTo(out) }
        } ?: throw IOException("打不开输出流：$displayName")
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        if (mode.postUpdate) applyTimestampsAfterCommit(ctx, uri, takenAtMs)
    } catch (e: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw e
    }
    return uri
}

private fun liveStamp(offset: Long): String =
    "${System.currentTimeMillis() + offset}000000000000000"

private fun failNote(e: Throwable): String =
    "失败(${e.javaClass.simpleName}: ${e.message ?: "无详细信息"})"

private fun trySetLivePhoto(ctx: Context, uri: Uri, stamp: String): String {
    return try {
        val exists = ctx.contentResolver.query(uri, arrayOf("live_photo"), null, null, null)?.use { true } ?: false
        if (!exists) return "列不可用"
        val n = ctx.contentResolver.update(uri, ContentValues().apply { put("live_photo", stamp) }, null, null)
        "写入 $n 行"
    } catch (e: Exception) {
        "失败(${e.javaClass.simpleName}: ${e.message ?: "无详细信息"})"
    }
}

private fun cleanupDiagnosticFiles(ctx: Context): Int {
    var removed = 0
    val resolver = ctx.contentResolver
    val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
    for (col in collections) {
        val n = resolver.delete(col, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("$DIAG_PREFIX%"))
        removed += n.coerceAtLeast(0)
    }
    return removed
}

private fun queryMediaRow(ctx: Context, label: String, uri: Uri): MediaRowReport {
    return runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val all = c.columnNames.toList()
            val relatedRegex = Regex(
                "live|motion|micro|xmp|oem|dynamic|paired|relative_path|display_name|_size|width|height|mime|date|owner",
                RegexOption.IGNORE_CASE,
            )
            val related = linkedMapOf<String, String>()
            if (c.moveToFirst()) {
                all.filter { relatedRegex.containsMatchIn(it) }.forEach { name ->
                    val idx = c.getColumnIndex(name)
                    if (idx >= 0) {
                        related[name] = when (c.getType(idx)) {
                            Cursor.FIELD_TYPE_NULL -> "null"
                            Cursor.FIELD_TYPE_BLOB -> "<blob:${c.getBlob(idx)?.size ?: 0}B>"
                            else -> runCatching { c.getString(idx) }.getOrNull() ?: "?"
                        }
                    }
                }
            }
            MediaRowReport(label, uri.toString(), all, related)
        } ?: MediaRowReport(label, uri.toString(), emptyList(), mapOf("error" to "查询返回空"))
    }.getOrElse { e ->
        MediaRowReport(label, uri.toString(), emptyList(), mapOf("error" to "${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}"))
    }
}

// ==================== 报告 ====================

private fun suggestionFor(checks: Map<String, SampleChecks>): String {
    val badges = checks.filterValues { it.badge }.keys
    return when {
        "C" in badges -> "VIVO_DUAL（vivo 尾段 + live_photo 字段）"
        // 小米 / Redmi 实测同一台机可同时识别 D 与 E（两者都是单文件规范），
        // 不能再按 E 优先误判成 OPPO 方案；提示按品牌自动策略即可
        "D" in badges && "E" in badges ->
            "单文件方案均可识别（D Motion Photo / E O Live Photo），按品牌自动策略写入即可"
        "E" in badges -> "OPPO_MOTION（单文件 O Live Photo：OpCamera XMP + EXIF 标记 + MPF）"
        "D" in badges && "A" !in badges -> "MOTION_PHOTO（单文件 Motion Photo）"
        "A" in badges -> "SAME_NAME_PAIR（同名双文件）"
        else -> "未确认（没有任何候选被勾选实况标识）"
    }
}

private fun buildReportMd(
    ctx: Context,
    device: DiagDeviceInfo,
    samples: List<DiagSample>,
    checks: Map<String, SampleChecks>,
    native: NativeAnalysis?,
    mediaColumns: List<String>,
    timeNote: String = "",
): String {
    val sb = StringBuilder()
    sb.appendLine("水印工坊 实况策略诊断报告")
    sb.appendLine("报告版本: 3")
    sb.appendLine("时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
    sb.appendLine("应用: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
    sb.appendLine("厂商/品牌/型号/设备: ${Build.MANUFACTURER} / ${Build.BRAND} / ${Build.MODEL} / ${Build.DEVICE}")
    sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    sb.appendLine("Build.DISPLAY: ${Build.DISPLAY}")
    sb.appendLine("Build.VERSION.INCREMENTAL: ${Build.VERSION.INCREMENTAL}")
    sb.appendLine("ROM 属性:")
    device.romProps.forEach { (k, v) -> sb.appendLine("  $k = $v") }
    sb.appendLine("已安装相册:")
    if (device.galleries.isEmpty()) sb.appendLine("  （未匹配到常见相册包）")
    device.galleries.forEach { sb.appendLine("  ${it.pkg}: versionName=${it.versionName}, versionCode=${it.versionCode}") }
    sb.appendLine("当前自动策略: ${runCatching { DeviceProfileStore.get(ctx).summary }.getOrDefault("未知")}")
    if (timeNote.isNotBlank()) sb.appendLine("时间顺序校验: $timeNote")
    sb.appendLine("MediaStore 全部列(${mediaColumns.size}): ${mediaColumns.joinToString(",")}")
    sb.appendLine("测试样本目录: $ALBUM_REL")
    if (native != null) {
        sb.appendLine()
        sb.appendLine("[原生样本分析]")
        native.toMarkdown().lines().forEach { sb.appendLine("  $it") }
    }
    sb.appendLine()
    sb.appendLine("测试样本:")
    samples.forEach { s ->
        val c = checks[s.key] ?: SampleChecks()
        sb.appendLine("  ${s.key}: ${s.title}")
        sb.appendLine("     说明: ${s.desc}")
        sb.appendLine("     写入: ${s.note}")
        sb.appendLine("     文件: ${s.files.joinToString(", ").ifEmpty { "-" }}")
        sb.appendLine("     相册反馈: 实况标识=${yn(c.badge)}, 可播放=${yn(c.play)}, 可编辑=${yn(c.edit)}")
        s.rows.forEach { row ->
            sb.appendLine("     ${row.label} 媒体库(${row.uri.substringAfterLast("/")}): ${row.related.entries.joinToString("; ") { "${it.key}=${it.value}" }}")
        }
    }
    sb.appendLine()
    sb.appendLine("推断结论: ${suggestionFor(checks)}")
    return sb.toString().trimEnd()
}

private fun yn(v: Boolean) = if (v) "是" else "否"

private fun buildReportJson(
    ctx: Context,
    device: DiagDeviceInfo,
    samples: List<DiagSample>,
    checks: Map<String, SampleChecks>,
    native: NativeAnalysis?,
    mediaColumns: List<String>,
    timeNote: String = "",
): String {
    val root = JSONObject()
    root.put("schemaVersion", 3)
    root.put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()))
    root.put("appVersionName", BuildConfig.VERSION_NAME)
    root.put("appVersionCode", BuildConfig.VERSION_CODE)
    root.put("device", JSONObject().apply {
        put("manufacturer", Build.MANUFACTURER)
        put("brand", Build.BRAND)
        put("model", Build.MODEL)
        put("device", Build.DEVICE)
        put("androidRelease", Build.VERSION.RELEASE)
        put("sdkInt", Build.VERSION.SDK_INT)
        put("display", Build.DISPLAY)
        put("incremental", Build.VERSION.INCREMENTAL)
    })
    root.put("romProps", JSONObject().apply { device.romProps.forEach { (k, v) -> put(k, v) } })
    root.put("galleries", JSONArray().apply {
        device.galleries.forEach { g ->
            put(JSONObject().apply {
                put("package", g.pkg)
                put("versionName", g.versionName)
                put("versionCode", g.versionCode)
            })
        }
    })
    root.put("autoStrategy", profileSummary(ctx))
    root.put("timeOrderCheck", timeNote)
    root.put("mediaStoreColumns", JSONArray(mediaColumns))
    root.put("nativeSample", native?.toJson() ?: JSONObject.NULL)
    root.put("samples", JSONArray().apply {
        samples.forEach { s ->
            val c = checks[s.key] ?: SampleChecks()
            put(JSONObject().apply {
                put("key", s.key)
                put("title", s.title)
                put("desc", s.desc)
                put("writeNote", s.note)
                put("files", JSONArray(s.files))
                put("checks", c.toJson())
                put("mediaRows", JSONArray().apply {
                    s.rows.forEach { row ->
                        put(JSONObject().apply {
                            put("label", row.label)
                            put("uri", row.uri)
                            put("related", JSONObject().apply { row.related.forEach { (k, v) -> put(k, v) } })
                        })
                    }
                })
            })
        }
    })
    root.put("suggestion", suggestionFor(checks))
    return root.toString(2)
}

private fun profileSummary(ctx: Context): String =
    runCatching { DeviceProfileStore.get(ctx).summary }.getOrDefault("未知")
