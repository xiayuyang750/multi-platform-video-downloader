package com.ytdlp.android.ui

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class DiagDeviceInfo(
    val romProps: Map<String, String>,
    val galleries: List<DiagGalleryInfo>,
)

data class DiagGalleryInfo(val pkg: String, val versionName: String, val versionCode: Long)

data class DiagContainerItem(
    val mime: String,
    val semantic: String,
    val length: Long?,
)

data class NativeAnalysis(
    val ok: Boolean,
    val error: String? = null,
    val displayName: String = "",
    val mime: String = "",
    val sizeBytes: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val isJpeg: Boolean = false,
    val eoiOffset: Long = -1,
    val trailingBytes: Long = 0,
    val hasXmp: Boolean = false,
    val xmpTags: List<String> = emptyList(),
    val containerItems: List<DiagContainerItem> = emptyList(),
    val markers: List<String> = emptyList(),
    val liveLengthFromTail: Long? = null,
    val embeddedMp4Offset: Long? = null,
    val embeddedMp4Size: Long? = null,
    val notes: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        if (!ok) put("error", error ?: "未知错误")
        put("displayName", displayName)
        put("mime", mime)
        put("sizeBytes", sizeBytes)
        put("width", width)
        put("height", height)
        put("isJpeg", isJpeg)
        put("eoiOffset", eoiOffset)
        put("trailingBytes", trailingBytes)
        put("hasXmp", hasXmp)
        put("xmpTags", JSONArray(xmpTags))
        put("containerItems", JSONArray().apply {
            containerItems.forEach { item ->
                put(JSONObject().apply {
                    put("mime", item.mime)
                    put("semantic", item.semantic)
                    put("length", item.length ?: JSONObject.NULL)
                })
            }
        })
        put("markers", JSONArray(markers))
        put("liveLengthFromTail", liveLengthFromTail ?: JSONObject.NULL)
        put("embeddedMp4Offset", embeddedMp4Offset ?: JSONObject.NULL)
        put("embeddedMp4Size", embeddedMp4Size ?: JSONObject.NULL)
        put("notes", JSONArray(notes))
    }

    fun toMarkdown(): String {
        if (!ok) return "原生样本分析失败：${error ?: "未知错误"}"
        val sb = StringBuilder()
        sb.appendLine("文件：$displayName（$sizeBytes 字节，$mime）")
        sb.appendLine("尺寸：${width}x$height；JPEG=$isJpeg；EOI 偏移=$eoiOffset；尾部额外字节=$trailingBytes")
        sb.appendLine("XMP：${if (hasXmp) "有" else "无"}")
        if (xmpTags.isNotEmpty()) sb.appendLine("  XMP 关键属性：" + xmpTags.joinToString("; "))
        containerItems.forEachIndexed { i, item ->
            sb.appendLine("  Container 项[$i]：Mime=${item.mime}, Semantic=${item.semantic}, Length=${item.length ?: "-"}")
        }
        sb.appendLine("尾部私有标记：" + markers.joinToString(", ").ifEmpty { "未发现" })
        liveLengthFromTail?.let { sb.appendLine("LIVE_ 尾标声明视频长度：$it 字节") }
        embeddedMp4Offset?.let { offset ->
            sb.appendLine("发现内嵌 MP4：起始偏移=$offset，从该处到文件末尾 $embeddedMp4Size 字节")
        } ?: sb.appendLine("未在 JPEG 尾部发现 ftyp（可能是双文件或视频已被拆分）")
        if (notes.isNotEmpty()) sb.appendLine("备注：" + notes.joinToString("；"))
        return sb.toString().trimEnd()
    }
}

object LiveDiagAnalyzer {

    private val ROM_KEYS = listOf(
        "ro.mi.os.version.name", "ro.mi.os.version.code",
        "ro.miui.ui.version.name", "ro.miui.ui.version.code",
        "ro.build.version.oplusrom", "ro.build.version.opporom",
        "ro.build.version.realmeui", "ro.build.version.emui",
        "ro.build.version.magic", "ro.build.version.magicui",
        "ro.vivo.os.version", "ro.vivo.os.name", "ro.vivo.os.version.code",
        "ro.build.display.id", "ro.build.version.incremental",
    )

    private val GALLERY_PACKAGES = listOf(
        "com.miui.gallery", "com.coloros.gallery3d", "com.oplus.gallery",
        "com.hihonor.photos", "com.huawei.photos", "com.huawei.gallery",
        "com.sec.android.gallery3d", "com.vivo.gallery", "com.android.gallery3d",
    )

    fun collectDeviceInfo(ctx: Context): DiagDeviceInfo {
        val props = linkedMapOf<String, String>()
        ROM_KEYS.forEach { key -> getProp(key)?.let { props[key] = it } }
        val pm = ctx.packageManager
        val galleries = GALLERY_PACKAGES.mapNotNull { pkg ->
            runCatching {
                val info = if (Build.VERSION.SDK_INT >= 33) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                val vc = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
                DiagGalleryInfo(pkg, info.versionName ?: "?", vc)
            }.getOrNull()
        }
        return DiagDeviceInfo(props, galleries)
    }

    fun analyzeNative(ctx: Context, uri: Uri): NativeAnalysis {
        return runCatching {
            val resolver = ctx.contentResolver
            var name = "native_sample"
            var declaredSize = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) declaredSize = c.getLong(si)
                }
            }
            val cache = File(ctx.cacheDir, "live_diag_native.bin")
            resolver.openInputStream(uri)?.use { input ->
                cache.outputStream().use { out -> input.copyTo(out) }
            } ?: error("无法读取所选文件")
            val size = cache.length()
            val mime = resolver.getType(uri).orEmpty()
            if (declaredSize >= 0 && declaredSize != size) {
                // 仅作为提示，不视为错误
            }
            if (size > 64L * 1024 * 1024) {
                return@runCatching NativeAnalysis(
                    ok = false, error = "文件超过 64MB，暂不解析（大小=$size）",
                    displayName = name, mime = mime, sizeBytes = size,
                )
            }
            val bytes = cache.readBytes()
            val isJpeg = bytes.size >= 3 && bytes[0] == 0xFF.toByte() &&
                bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
            val width = opts.outWidth.coerceAtLeast(0)
            val height = opts.outHeight.coerceAtLeast(0)

            val eoi = if (isJpeg) findJpegEnd(bytes) else -1
            val trailingStart = if (eoi >= 0) eoi + 1 else bytes.size
            val trailingBytes = if (eoi >= 0) (bytes.size - trailingStart).toLong() else 0L

            val xmp = extractXmp(bytes)
            val hasXmp = xmp != null
            val xmpTags = if (xmp != null) extractXmpTags(xmp) else emptyList()
            val items = if (xmp != null) extractContainerItems(xmp) else emptyList()

            val tailSearchStart = maxOf(0, bytes.size - 4096)
            val tailAscii = String(bytes, tailSearchStart, bytes.size - tailSearchStart, Charsets.ISO_8859_1)
            val tailUtf16 = String(bytes, tailSearchStart, bytes.size - tailSearchStart, Charsets.UTF_16BE)
            // EXIF（含 OPPO 的 UserComment 标记）在文件头部，必须扫头部才看得到
            val headLen = minOf(bytes.size, 256 * 1024)
            val headAscii = String(bytes, 0, headLen, Charsets.ISO_8859_1)
            val markerDefs = listOf(
                "com.android.camera.livephoto", "cameralbum!", "LIVE_", "v6_f",
                "SEFH", "SEFT", "MotionPhoto_Data", "nubiaVpfile", "oplus_",
                "Oplus_8388608", "oplus_8388608", "oplus_10485792",
                "com.openharmony.covertime", "OpCamera", "MotionPhotoOwner",
                "OLivePhotoVersion",
            )
            val markers = markerDefs.filter { m ->
                tailAscii.contains(m) || tailUtf16.contains(m) ||
                    headAscii.contains(m, ignoreCase = true) ||
                    (xmp?.contains(m, ignoreCase = true) == true)
            }
            val liveLen = Regex("LIVE_(\\d{3,})").find(tailAscii)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: Regex("LIVE_(\\d{3,})").find(tailUtf16)?.groupValues?.getOrNull(1)?.toLongOrNull()

            var mp4Offset: Long? = null
            var mp4Size: Long? = null
            if (eoi >= 0) {
                val ftypPos = indexOfAscii(bytes, "ftyp", trailingStart)
                if (ftypPos >= 4) {
                    val start = (ftypPos - 4).toLong()
                    mp4Offset = start
                    mp4Size = bytes.size - start
                }
            }
            val notes = mutableListOf<String>()
            Regex("oplus_\\d+", RegexOption.IGNORE_CASE)
                .find(headAscii + tailAscii + (xmp ?: ""))
                ?.let { notes += "OPPO EXIF 标记：${it.value}" }
            if (mime.isNotEmpty() && isJpeg && !mime.contains("jpeg", true) && !mime.contains("jpg", true)) {
                notes += "MediaStore MIME=$mime，但文件头是 JPEG"
            }
            if (mp4Offset == null && markers.contains("LIVE_")) {
                notes += "发现 LIVE_ 尾标但未在尾部找到 ftyp，可能是被拆分后的样本"
            }
            val declaredMotionLen = items.firstOrNull { it.semantic.equals("MotionPhoto", true) }?.length
            if (declaredMotionLen != null && mp4Size != null && declaredMotionLen != mp4Size) {
                notes += "XMP 声明 MotionPhoto 长度=$declaredMotionLen，实际尾部 $mp4Size，不一致"
            }
            if (declaredMotionLen != null && mp4Size == null) {
                notes += "XMP 声明 MotionPhoto 长度=$declaredMotionLen，但文件内未找到内嵌 MP4（可能为双文件/被拆分）"
            }
            runCatching { cache.delete() }
            NativeAnalysis(
                ok = true,
                displayName = name, mime = mime, sizeBytes = size,
                width = width, height = height, isJpeg = isJpeg,
                eoiOffset = eoi.toLong(), trailingBytes = trailingBytes,
                hasXmp = hasXmp, xmpTags = xmpTags, containerItems = items,
                markers = markers, liveLengthFromTail = liveLen,
                embeddedMp4Offset = mp4Offset, embeddedMp4Size = mp4Size,
                notes = notes,
            )
        }.getOrElse { e ->
            NativeAnalysis(ok = false, error = "${e.javaClass.simpleName}: ${e.message ?: "无详细信息"}")
        }
    }

    private fun extractXmp(bytes: ByteArray): String? {
        val limit = minOf(bytes.size, 4 * 1024 * 1024)
        val startMarker = "<x:xmpmeta".toByteArray(Charsets.UTF_8)
        val start = indexOfBytes(bytes, startMarker, 0, limit)
        if (start < 0) return null
        val endMarker = "</x:xmpmeta>".toByteArray(Charsets.UTF_8)
        val endPos = indexOfBytes(bytes, endMarker, start, limit)
        val end = if (endPos >= 0) endPos + endMarker.size else minOf(bytes.size, start + 256 * 1024)
        return String(bytes, start, end - start, Charsets.UTF_8)
    }

    private fun extractXmpTags(xmp: String): List<String> {
        val out = LinkedHashSet<String>()
        val regex = Regex("""(?:GCamera|OpCamera|Container|Item):[A-Za-z0-9_]+\s*=\s*"[^"]*"""")
        regex.findAll(xmp).take(40).forEach { out.add(it.value.replace(Regex("\\s+"), " ")) }
        return out.toList()
    }

    private fun extractContainerItems(xmp: String): List<DiagContainerItem> {
        val out = mutableListOf<DiagContainerItem>()
        val itemRegex = Regex("""<Container:Item\b([\s\S]*?)/?>""")
        itemRegex.findAll(xmp).forEach { m ->
            val attrs = m.groupValues[1]
            fun attr(name: String): String? = Regex("""Item:$name\s*=\s*"([^"]*)"""")
                .find(attrs)?.groupValues?.getOrNull(1)
            val mime = attr("Mime") ?: ""
            val semantic = attr("Semantic") ?: ""
            val length = attr("Length")?.toLongOrNull()
            if (mime.isNotEmpty() || semantic.isNotEmpty() || length != null) {
                out.add(DiagContainerItem(mime, semantic, length))
            }
        }
        if (out.isEmpty()) {
            // 兼容元素写法：<Item:Mime>...</Item:Mime> 等
            fun list(name: String) = Regex("""<Item:$name>([^<]*)</Item:$name>""")
                .findAll(xmp).map { it.groupValues[1] }.toList()
            val mimes = list("Mime")
            val sems = list("Semantic")
            val lens = list("Length")
            val n = maxOf(mimes.size, sems.size, lens.size)
            for (i in 0 until n) {
                val mime = mimes.getOrNull(i) ?: ""
                val sem = sems.getOrNull(i) ?: ""
                val len = lens.getOrNull(i)?.toLongOrNull()
                if (mime.isNotEmpty() || sem.isNotEmpty() || len != null) {
                    out.add(DiagContainerItem(mime, sem, len))
                }
            }
        }
        return out
    }

    private fun findJpegEnd(bytes: ByteArray): Int {
        if (bytes.size < 4) return -1
        var p = 2
        // 跳过 JPEG 头部段，直到 SOS
        while (p + 4 <= bytes.size) {
            if (bytes[p] != 0xFF.toByte()) break
            val marker = bytes[p + 1].toInt() and 0xFF
            if (marker == 0xFF) { p++; continue }
            if (marker == 0xDA) { p += 2; break }
            if (marker == 0xD9) return p + 1
            val segLen = ((bytes[p + 2].toInt() and 0xFF) shl 8) or (bytes[p + 3].toInt() and 0xFF)
            if (segLen < 2) break
            p += 2 + segLen
        }
        var i = p
        while (i + 1 < bytes.size) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD9.toByte()) return i + 1
            i++
        }
        return -1
    }

    private fun indexOfAscii(bytes: ByteArray, needle: String, from: Int): Int =
        indexOfBytes(bytes, needle.toByteArray(Charsets.US_ASCII), from, bytes.size)

    private fun indexOfBytes(bytes: ByteArray, needle: ByteArray, from: Int, to: Int): Int {
        if (needle.isEmpty()) return from
        val end = minOf(to, bytes.size) - needle.size
        var i = maxOf(0, from)
        while (i <= end) {
            var ok = true
            for (j in needle.indices) {
                if (bytes[i + j] != needle[j]) { ok = false; break }
            }
            if (ok) return i
            i++
        }
        return -1
    }

    private fun getProp(key: String): String? = runCatching {
        val p = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
        val line = p.inputStream.bufferedReader().use { it.readLine() }?.trim()
        p.waitFor()
        line?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}
