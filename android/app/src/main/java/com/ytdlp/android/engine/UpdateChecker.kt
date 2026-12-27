package com.ytdlp.android.engine

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 检查更新：读取 GitHub 仓库的最新 Release，与本机版本比较。
 *
 * 用 GitHub 的公开 API，不需要任何凭据（仓库是公开的）。
 * 所有失败路径都翻译成中文说明 —— 用户要求「网络原因也要明确告知」，
 * 所以这里不吞异常，每种情况都给一句能看懂的话。
 */
object UpdateChecker {

    /**
     * 仓库地址。**要改成你自己的仓库**（owner/repo）。
     * 检查更新功能就是读这里，改完立即生效，不需要动别的代码。
     */
    private const val OWNER = "xiayuyang750"
    private const val REPO = "multi-platform-video-downloader"

    private const val API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    /** 仓库主页，用于「查看所有版本」。 */
    val releasesPage: String get() = "https://github.com/$OWNER/$REPO/releases"

    sealed interface Result {
        /** 有新版本可用 */
        data class Available(
            val version: String,
            val downloadUrl: String,
            val notes: String,
            /** downloadUrl 是否 APK 直链；false 时只能打开发布页 */
            val directApk: Boolean,
        ) : Result

        /** 已是最新 */
        data object UpToDate : Result

        /** 检查失败，reason 已经是给用户看的中文 */
        data class Failed(val reason: String) : Result
    }

    /**
     * 发起检查。**阻塞调用**，必须在 IO 线程执行。
     *
     * @param currentVersion 本机版本号（BuildConfig.VERSION_NAME）
     */
    fun check(currentVersion: String): Result {
        val json = try {
            fetch()
        } catch (e: SocketTimeoutException) {
            return Result.Failed(
                "连接 GitHub 超时。国内直连通常不通，请开启代理后重试。"
            )
        } catch (e: Exception) {
            return Result.Failed(
                "连不上 GitHub（${e.javaClass.simpleName}）。请检查网络或代理设置。"
            )
        }

        return when (json) {
            is FetchResult.HttpError -> when (json.code) {
                404 -> Result.Failed("仓库还没有发布过任何版本，或仓库地址填错了。")
                403 -> Result.Failed("GitHub 接口访问过于频繁，请等几分钟再试。")
                else -> Result.Failed("GitHub 返回了异常状态码 ${json.code}，请稍后重试。")
            }

            is FetchResult.Ok -> compare(currentVersion, json.body)
        }
    }

    private sealed interface FetchResult {
        data class Ok(val body: JSONObject) : FetchResult
        data class HttpError(val code: Int) : FetchResult
    }

    private fun fetch(): FetchResult {
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            // GitHub 的 API 强制要求带 User-Agent，不带会直接被拒
            setRequestProperty("User-Agent", "ytdlp-android-update-check")
            setRequestProperty("Accept", "application/vnd.github+json")
            connectTimeout = 15_000
            readTimeout = 15_000
        }
        try {
            val code = conn.responseCode
            if (code != 200) return FetchResult.HttpError(code)
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return FetchResult.Ok(JSONObject(text))
        } finally {
            conn.disconnect()
        }
    }

    private fun compare(current: String, body: JSONObject): Result {
        val tag = body.optString("tag_name").trim()
        if (tag.isBlank()) {
            return Result.Failed("最新版本没有版本号信息，无法比较。")
        }
        val latest = tag.removePrefix("v").removePrefix("V")
        val mine = current.removePrefix("v").removePrefix("V")

        if (compareVersions(latest, mine) <= 0) return Result.UpToDate

        // 优先给 apk 直链；没有附件的 release 就退回 release 页面。
        // v2.2.2：release 同时挂 arm64 主包与 armv7 32 位兼容包，按设备首选 ABI 挑：
        // 64 位设备拿不带 32 位标记的包，纯 32 位设备拿名字里带 armv7/armeabi/32 的包。
        var downloadUrl = body.optString("html_url")
        var apkUrl = ""
        val assets = body.optJSONArray("assets")
        if (assets != null) {
            val prefer32 = android.os.Build.SUPPORTED_ABIS
                .none { it.equals("arm64-v8a", ignoreCase = true) }
            var fallback = ""
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val url = a.optString("browser_download_url")
                if (fallback.isBlank()) fallback = url
                val is32 = name.contains("armv7", ignoreCase = true) ||
                    name.contains("armeabi", ignoreCase = true) ||
                    name.contains("32位") || name.contains("-32")
                if (is32 == prefer32) {
                    apkUrl = url
                    break
                }
            }
            if (apkUrl.isBlank()) apkUrl = fallback
        }
        if (apkUrl.isNotBlank()) downloadUrl = apkUrl

        return Result.Available(
            version = latest,
            downloadUrl = downloadUrl,
            notes = body.optString("body").trim(),
            directApk = apkUrl.isNotBlank(),
        )
    }

    /**
     * 分段并行下载：6 条连接 + 1MB 动态分片。
     *
     * 每次请求只拉 1MB，做完再领下一片，避免「均分 6 段时某个慢连接拖住收尾」；
     * 文件小于 4MB 时单连接更省事。
     */
    private const val PARALLEL_THREADS = 6
    private const val CHUNK_BYTES = 1024L * 1024
    private const val MIN_PARALLEL_BYTES = 4L * 1024 * 1024

    private fun openConn(url: String, range: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ytdlp-android-update-check")
            setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
            if (range != null) setRequestProperty("Range", range)
            connectTimeout = 15_000
            readTimeout = 30_000
        }

    /**
     * 把 APK 下载到 dest。**阻塞调用**，必须在 IO 线程执行。
     *
     * 单连接在跨境线路上常被压到一两百 KB/s，所以先探测服务器是否支持 Range，
     * 支持就用 6 条连接按 1MB 动态分片并发拉取（GitHub Release 的 CDN 支持 206），
     * 最后按顺序合并；不支持或文件较小时退回单连接。
     *
     * @param onProgress 已下载百分比 0..100；服务器没给总长时传 -1（只表示“在动”）。
     */
    fun downloadApk(url: String, dest: File, onProgress: (Int) -> Unit) {
        if (dest.exists()) dest.delete()

        // 探测：请求第 0 个字节，看是否返回 206 + Content-Range: bytes 0-0/总长
        var total = -1L
        var rangeOk = false
        val probe = openConn(url, "bytes=0-0")
        try {
            val code = probe.responseCode
            if (code !in 200..299) throw IllegalStateException("下载链接返回 HTTP $code，请稍后重试。")
            val contentRange = probe.getHeaderField("Content-Range").orEmpty()
            val parsed = Regex("/(\\d+)\\s*$").find(contentRange)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
            if (code == 206 && parsed > 0) {
                total = parsed
                rangeOk = true
            }
        } finally {
            probe.disconnect()
        }

        if (rangeOk && total >= MIN_PARALLEL_BYTES) {
            downloadParallel(url, dest, total, onProgress)
        } else {
            downloadSingle(url, dest, onProgress)
        }

        if (dest.length() < 1024L * 1024) {
            dest.delete()
            throw IllegalStateException("下载到的文件不完整，请稍后重试。")
        }
    }

    private fun downloadSingle(url: String, dest: File, onProgress: (Int) -> Unit) {
        val conn = openConn(url)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("下载链接返回 HTTP $code，请稍后重试。")
            val total = conn.contentLengthLong
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            if (tmp.exists()) tmp.delete()
            var lastPct = -2
            var lastEmit = 0L
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        } else if (done - lastEmit >= 256 * 1024) {
                            lastEmit = done
                            onProgress(-1)
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            if (total > 0) onProgress(100)
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadParallel(url: String, dest: File, total: Long, onProgress: (Int) -> Unit) {
        val chunkCount = ((total + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
        fun partFile(i: Int) = File(dest.parentFile, "${dest.name}.part$i")
        fun rangeOf(i: Int): LongRange {
            val start = i * CHUNK_BYTES
            return start..minOf(total - 1, start + CHUNK_BYTES - 1)
        }

        val next = AtomicInteger(0)
        val failed = AtomicBoolean(false)
        val done = AtomicLong(0)
        var lastPct = -2
        val lock = Any()
        val pool = Executors.newFixedThreadPool(PARALLEL_THREADS)
        try {
            val futures = (0 until PARALLEL_THREADS).map {
                pool.submit {
                    try {
                        while (!failed.get()) {
                            val idx = next.getAndIncrement()
                            if (idx >= chunkCount) break
                            val range = rangeOf(idx)
                            val file = partFile(idx)
                            if (file.exists()) file.delete()
                            val conn = openConn(url, "bytes=${range.first}-${range.last}")
                            try {
                                val code = conn.responseCode
                                if (code != 206) throw IllegalStateException("下载链接返回 HTTP $code，请稍后重试。")
                                conn.inputStream.use { input ->
                                    file.outputStream().use { out ->
                                        val buf = ByteArray(64 * 1024)
                                        while (true) {
                                            val n = input.read(buf)
                                            if (n < 0) break
                                            out.write(buf, 0, n)
                                            val cur = done.addAndGet(n.toLong())
                                            val pct = ((cur * 100) / total).toInt().coerceIn(0, 100)
                                            synchronized(lock) {
                                                if (pct != lastPct) {
                                                    lastPct = pct
                                                    onProgress(pct)
                                                }
                                            }
                                        }
                                    }
                                }
                                if (file.length() != range.last - range.first + 1) {
                                    throw IllegalStateException("下载分片不完整，请稍后重试。")
                                }
                            } finally {
                                conn.disconnect()
                            }
                        }
                    } catch (e: Exception) {
                        failed.set(true)
                        throw e
                    }
                }
            }
            futures.forEach { it.get() }
        } catch (e: Exception) {
            failed.set(true)
            pool.shutdownNow()
            for (i in 0 until chunkCount) partFile(i).delete()
            val cause = e.cause ?: e
            throw IllegalStateException("下载中断：${cause.message ?: cause.javaClass.simpleName}")
        } finally {
            pool.shutdownNow()
        }

        val merged = File(dest.parentFile, "${dest.name}.tmp")
        if (merged.exists()) merged.delete()
        try {
            merged.outputStream().use { out ->
                for (i in 0 until chunkCount) {
                    partFile(i).inputStream().use { it.copyTo(out, 64 * 1024) }
                }
            }
            if (!merged.renameTo(dest)) {
                merged.copyTo(dest, overwrite = true)
                merged.delete()
            }
        } finally {
            for (i in 0 until chunkCount) partFile(i).delete()
            if (merged.exists()) merged.delete()
        }
        onProgress(100)
    }

    /**
     * 按点分段的数字比较版本号。
     *
     * 不用字符串比较：那样 "1.10" 会小于 "1.9"。
     * 段数不同时短的补 0（"1.0" 与 "1.0.1" 中前者视为 1.0.0）。
     */
    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x - y
        }
        return 0
    }
}
