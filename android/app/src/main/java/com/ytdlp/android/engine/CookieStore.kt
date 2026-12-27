package com.ytdlp.android.engine

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 按平台管理的 Netscape cookies.txt 存储。
 *
 * 为什么不再用一份大杂烩 cookies.txt：
 *  - 用户常常只是某个平台（如 TikTok）登录态失效，重新导出一份整站 Cookie
 *    会把其它平台的旧 Cookie 一起盖掉；
 *  - 不同平台要的 Cookie 不一样，YouTube 带 Cookie 还会掉画质，混在一起没法
 *    按平台决定「带不带」。
 *
 * 现在每个平台一个独立文件（`filesDir/cookies/<key>.txt`），导入时：
 *  1. **格式校验**：必须是 Netscape 7 列格式（兼容 `#HttpOnly_` 前缀），文件非空、
 *     ≤ 5 MB；解析不出的行跳过并计入提示；
 *  2. **平台校验**：文件里至少有 1 条属于该平台的未过期 Cookie，否则直接拒绝，
 *     避免把 Instagram 的 Cookie 存到 TikTok 槽位；
 *  3. **智能合并**：按 `域名 + 路径 + 名称` 去重 —— 新导入且过期时间不早于旧值
 *     就替换（同名 Cookie 以新值覆盖），旧值更新则保留旧值，其余 Cookie 原样保留；
 *  4. 过期条目丢弃（`expiry > 0` 且早于当前时间），会话 Cookie（expiry=0）保留。
 *
 * 旧版单文件 `filesDir/cookies.txt` 首次启动时自动按平台拆分迁移（完成后改名，
 * 避免清空平台 Cookie 后又被旧文件重新迁回来）。
 */
object CookieStore {

    enum class Platform(val key: String, val label: String, val domains: List<String>) {
        TIKTOK("tiktok", "TikTok", listOf("tiktok.com")),
        INSTAGRAM("instagram", "Instagram", listOf("instagram.com", "cdninstagram.com")),
        YOUTUBE("youtube", "YouTube", listOf("youtube.com", "youtu.be", "google.com")),
        X("x", "X（推特）", listOf("x.com", "twitter.com", "t.co"));

        companion object {
            /** 引擎返回的 cookie_platform key → 平台枚举 */
            fun fromKey(key: String): Platform? =
                key.trim().lowercase().takeIf { it.isNotBlank() }?.let { k ->
                    entries.firstOrNull { it.key == k }
                }

            /** 解析结果的 platform 中文名 → 平台枚举（解析成功时清掉失效标记用） */
            fun fromPlatformLabel(label: String): Platform? = when (label) {
                "TikTok" -> TIKTOK
                "Instagram" -> INSTAGRAM
                "YouTube" -> YOUTUBE
                "X" -> X
                else -> null
            }
        }
    }

    data class Entry(
        val httpOnly: Boolean,
        val domain: String,
        val includeSub: Boolean,
        val path: String,
        val secure: Boolean,
        val expiry: Long,
        val name: String,
        val value: String,
    ) {
        val key: String get() = "${domain.lowercase()}|$path|$name"
        val line: String
            get() = buildString {
                if (httpOnly) append("#HttpOnly_")
                append(domain).append('\t')
                append(if (includeSub) "TRUE" else "FALSE").append('\t')
                append(path).append('\t')
                append(if (secure) "TRUE" else "FALSE").append('\t')
                append(expiry).append('\t')
                append(name).append('\t')
                append(value)
            }
    }

    data class Status(
        val platform: Platform,
        val count: Int = 0,
        val expired: Int = 0,
        /** 有效条目全是会话 Cookie（expiry=0），本地无法判断是否已过期 */
        val sessionOnly: Boolean = false,
        /** 最近一次解析失败判定 Cookie 失效的时间（毫秒）；0 表示未标记 */
        val invalidAt: Long = 0L,
        val invalidReason: String = "",
    ) {
        val present: Boolean get() = count > 0
        val hasFile: Boolean get() = count > 0 || expired > 0
        val invalid: Boolean get() = invalidAt > 0
    }

    data class ImportResult(
        val ok: Boolean,
        val message: String,
    )

    private const val MAX_FILE_BYTES = 5 * 1024 * 1024
    private const val HEADER = "# Netscape HTTP Cookie File"
    private const val HEALTH_PREFS = "cookie_health"

    fun dir(ctx: Context): File = File(ctx.filesDir, "cookies").apply { mkdirs() }

    fun fileFor(ctx: Context, platform: Platform): File = File(dir(ctx), "${platform.key}.txt")

    private fun nowSec(): Long = System.currentTimeMillis() / 1000

    private fun matches(domain: String, platform: Platform): Boolean {
        val d = domain.trim().lowercase().trimStart('.')
        if (d.isBlank()) return false
        return platform.domains.any { suffix -> d == suffix || d.endsWith(".$suffix") }
    }

    /** 解析 Netscape cookies.txt。返回（解析出的条目，被跳过的不合法行数）。 */
    fun parse(text: String): Pair<List<Entry>, Int> {
        val out = ArrayList<Entry>()
        var skipped = 0
        for (rawLine in text.removePrefix("\uFEFF").lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.isBlank()) continue
            // 普通 # 注释跳过；#HttpOnly_ 开头的是 Cookie 行，不能当注释
            if (line.startsWith("#") && !line.startsWith("#HttpOnly_")) continue
            val httpOnly = line.startsWith("#HttpOnly_")
            val body = if (httpOnly) line.removePrefix("#HttpOnly_") else line
            val cols = body.split('\t')
            if (cols.size < 7) {
                skipped++
                continue
            }
            val domain = cols[0].trim()
            val expiry = cols[4].trim().toLongOrNull()
            val name = cols[5].trim()
            if (domain.isBlank() || name.isBlank() || expiry == null) {
                skipped++
                continue
            }
            out += Entry(
                httpOnly = httpOnly,
                domain = domain,
                includeSub = cols[1].trim().equals("TRUE", ignoreCase = true),
                path = cols[2].trim().ifBlank { "/" },
                secure = cols[3].trim().equals("TRUE", ignoreCase = true),
                expiry = expiry,
                name = name,
                value = cols.subList(6, cols.size).joinToString("\t").trim(),
            )
        }
        return out to skipped
    }

    private fun readEntries(file: File): List<Entry> =
        if (!file.isFile) emptyList()
        else runCatching { parse(file.readText(Charsets.UTF_8)).first }.getOrDefault(emptyList())

    private fun isExpired(e: Entry, now: Long): Boolean = e.expiry > 0 && e.expiry < now

    private fun health(ctx: Context) =
        ctx.getSharedPreferences(HEALTH_PREFS, Context.MODE_PRIVATE)

    /** 解析失败返回登录态失效时记一笔，设置页据此显示「Cookie 已失效，请重新导入」。 */
    fun markInvalid(ctx: Context, platform: Platform, reason: String) {
        health(ctx).edit()
            .putLong("invalid_at_${platform.key}", System.currentTimeMillis())
            .putString("invalid_reason_${platform.key}", reason)
            .apply()
    }

    fun clearInvalid(ctx: Context, platform: Platform) {
        health(ctx).edit()
            .remove("invalid_at_${platform.key}")
            .remove("invalid_reason_${platform.key}")
            .apply()
    }

    fun status(ctx: Context, platform: Platform): Status {
        val entries = readEntries(fileFor(ctx, platform))
        val now = nowSec()
        val expired = entries.count { isExpired(it, now) }
        val valid = entries.filter { !isExpired(it, now) }
        val prefs = health(ctx)
        val invalidAt = if (entries.isNotEmpty()) {
            prefs.getLong("invalid_at_${platform.key}", 0L)
        } else 0L
        val invalidReason = if (invalidAt > 0) {
            prefs.getString("invalid_reason_${platform.key}", "").orEmpty()
        } else ""
        return Status(
            platform = platform,
            count = valid.size,
            expired = expired,
            sessionOnly = valid.isNotEmpty() && valid.all { it.expiry == 0L },
            invalidAt = invalidAt,
            invalidReason = invalidReason,
        )
    }

    fun statusAll(ctx: Context): List<Status> = Platform.entries.map { status(ctx, it) }

    /**
     * 当前各平台 Cookie 文件路径；交给 Python 引擎按域名挑选。
     *
     * 文件存在就交给引擎（哪怕条目已全部过期）：yt-dlp 会跳过过期条目，
     * 但引擎能据此判断「导入过但过期了」，给用户准确提示（而不是误报未导入）。
     */
    fun engineMap(ctx: Context): Map<String, String> {
        return Platform.entries.mapNotNull { p ->
            val f = fileFor(ctx, p)
            if (!f.isFile) return@mapNotNull null
            if (readEntries(f).isNotEmpty()) p.key to f.absolutePath else null
        }.toMap()
    }

    fun engineMapJson(ctx: Context): String {
        val obj = JSONObject()
        engineMap(ctx).forEach { (k, v) -> obj.put(k, v) }
        return obj.toString()
    }

    /**
     * 导入（或补充合并）某个平台的 Cookie。
     *
     * @param text 用户选中的 cookies.txt 全文
     * @param merge true 时与已有文件做智能合并替换；false 时全量覆盖该平台
     */
    fun importText(ctx: Context, platform: Platform, text: String, merge: Boolean = true): ImportResult {
        if (text.isBlank()) return ImportResult(false, "文件是空的，读不到任何 Cookie")
        if (text.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
            return ImportResult(false, "文件超过 5 MB，不像是浏览器导出的 cookies.txt")
        }
        val (all, skipped) = parse(text)
        val mine = all.filter { matches(it.domain, platform) }
        if (mine.isEmpty()) {
            return ImportResult(
                false,
                "文件里没有找到 ${platform.label} 的 Cookie。" +
                    "请确认导出时已登录 ${platform.label}，且导出的是 Netscape 格式 cookies.txt。",
            )
        }
        val now = nowSec()
        val valid = mine.filter { !isExpired(it, now) }
        val expiredIncoming = mine.size - valid.size
        if (valid.isEmpty()) {
            return ImportResult(
                false,
                "文件里 ${platform.label} 的 Cookie 全部已过期（${mine.size} 条），" +
                    "请在浏览器重新登录后导出新的 cookies.txt。",
            )
        }

        val file = fileFor(ctx, platform)
        val existing = if (merge) readEntries(file).filter { matches(it.domain, platform) } else emptyList()
        val map = LinkedHashMap<String, Entry>()
        for (e in existing) map[e.key] = e

        var added = 0
        var replaced = 0
        for (e in valid) {
            val old = map[e.key]
            if (old == null) {
                map[e.key] = e
                added++
            } else if (e.expiry == 0L || e.expiry >= old.expiry) {
                // 同 key：新导入的是会话 Cookie（expiry=0）或过期时间不早于旧值 → 视为更新，替换。
                // 覆盖「旧条目带过期时间、新导出是会话 Cookie」时旧值永远胜出的问题（v2.2.2）
                map[e.key] = e
                if (old.value != e.value || old.expiry != e.expiry) replaced++
            }
            // 旧值过期时间更晚：保留旧值，避免用旧导出盖掉更新的登录态
        }

        val content = buildString {
            appendLine(HEADER)
            appendLine("# 导出时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("# 平台：${platform.label}")
            map.values.forEach { appendLine(it.line) }
        }
        runCatching {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            return ImportResult(false, "写入 Cookie 文件失败：${it.message ?: "未知错误"}")
        }
        clearInvalid(ctx, platform)

        val parts = buildList {
            add("已保存 ${platform.label} Cookie ${map.size} 条")
            if (added > 0) add("新增 $added")
            if (replaced > 0) add("替换 $replaced")
            if (expiredIncoming > 0) add("忽略过期 $expiredIncoming")
            if (skipped > 0) add("跳过无效行 $skipped")
        }
        return ImportResult(true, parts.joinToString(" · "))
    }

    fun clear(ctx: Context, platform: Platform?): ImportResult {
        if (platform == null) {
            Platform.entries.forEach {
                runCatching { fileFor(ctx, it).delete() }
                clearInvalid(ctx, it)
            }
            return ImportResult(true, "已清除全部平台的 Cookie")
        }
        runCatching { fileFor(ctx, platform).delete() }
        clearInvalid(ctx, platform)
        return ImportResult(true, "已清除 ${platform.label} 的 Cookie")
    }

    /**
     * 旧版单文件 `filesDir/cookies.txt` → 按平台拆分迁移。
     *
     * 迁移后把旧文件改名为 `cookies.txt.legacy`：既保留数据可回退，又不会在
     * 用户清空某个平台后下次启动又被迁回来。
     */
    fun migrateLegacy(ctx: Context) {
        val legacy = File(ctx.filesDir, "cookies.txt")
        if (!legacy.isFile || legacy.length() <= 0) return
        val text = runCatching { legacy.readText(Charsets.UTF_8) }.getOrNull() ?: return
        for (p in Platform.entries) {
            if (fileFor(ctx, p).exists()) continue
            if (parse(text).first.any { matches(it.domain, p) }) {
                runCatching { importText(ctx, p, text, merge = false) }
            }
        }
        runCatching { legacy.renameTo(File(ctx.filesDir, "cookies.txt.legacy")) }
    }
}
