package com.ytdlp.android

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.Debug
import java.io.File
import java.security.MessageDigest

/**
 * 防逆向 / 防渗透的运行时自检（v2.2.2 加固版）。
 *
 * 分三层：
 *  1. **签名校验**（硬拦截）：只接受正式发布证书这一个签名者，重签名 / 二次打包
 *     直接拦住；debug 构建跳过。
 *  2. **注入 / 调试检测**（硬拦截，用户确认策略）：Frida / Xposed / LSPosed /
 *     Zygisk / Substrate 等注入特征与调试器附加，检测到即停止使用。
 *  3. **Root / 模拟器检测**（软策略）：不直接封死（Root 用户也可能是付费用户），
 *     只是关闭「未激活免费试用」，付费激活后仍可正常使用。
 *
 * 所有检测结果只在本进程内存里缓存（[hardBlockReason] 支持刷新复查），不落盘、不上报。
 */
object SecurityGuard {

    /** 正式发布证书（android/release.keystore）的 SHA-256，去掉冒号、小写。 */
    private const val RELEASE_CERT_SHA256 =
        "ecd5f57e1d509f9a85fd9c22f29a90912073520aec7f85ac8df7047bb01b1b65"

    @Volatile
    private var signatureChecked = false
    @Volatile
    private var signatureOk = false

    @Volatile
    private var risksChecked = false
    @Volatile
    private var risksCache: List<String> = emptyList()

    /** 当前安装包的签名是否与正式证书完全一致（debug 构建恒为 true）。 */
    fun verifySignature(ctx: Context): Boolean {
        if (BuildConfig.DEBUG) return true
        if (signatureChecked) return signatureOk
        synchronized(this) {
            if (!signatureChecked) {
                signatureOk = runCatching { checkSignature(ctx) }.getOrDefault(false)
                signatureChecked = true
            }
        }
        return signatureOk
    }

    private fun checkSignature(ctx: Context): Boolean {
        val pm = ctx.packageManager
        val certs: List<Signature> = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo ?: return false
            // 多签名（联合签名）直接拒绝；apkContentsSigners 只含当前 APK 的实际签名者，
            // 不再拿 signingCertificateHistory 做 any 匹配（否则历史旧证书也会被放行）。
            if (signing.hasMultipleSigners()) return false
            signing.apkContentsSigners?.toList().orEmpty()
        } else {
            @Suppress("DEPRECATION")
            val arr = pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures
            arr?.toList().orEmpty()
        }
        if (certs.size != 1) return false
        return sha256Hex(certs[0].toByteArray()) == RELEASE_CERT_SHA256
    }

    /** 环境风险列表；为空表示未发现异常。耗时操作，必须在 IO 线程调或接受短暂阻塞。 */
    fun tamperRisks(ctx: Context, refresh: Boolean = false): List<String> {
        if (risksChecked && !refresh) return risksCache
        synchronized(this) {
            if (!risksChecked || refresh) {
                risksCache = collectRisks()
                risksChecked = true
            }
        }
        return risksCache
    }

    private fun collectRisks(): List<String> {
        val risks = ArrayList<String>()
        runCatching {
            // Root（软策略）：常见 su / Magisk 路径存在
            val rootPaths = listOf(
                "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                "/system/sd/xbin/su", "/data/local/bin/su", "/data/adb/magisk",
                "/data/adb/modules", "/system/app/Superuser.apk",
                "/system/bin/failsafe/su", "/debug_ramdisk/.magisk",
            )
            if (rootPaths.any { File(it).exists() }) risks += "root"
        }
        runCatching {
            // 注入框架 / 动态调试器（硬拦截）：扫描 /proc/self/maps 里的特征库名
            val maps = File("/proc/self/maps")
            if (maps.canRead()) {
                val text = maps.readText()
                val markers = listOf(
                    "frida", "gum-js-loop", "linjector", "xposed", "substrate",
                    "liblspd", "lsposed", "edxposed", "zygisk", "riru",
                    "libsandhook", "epic_inline", "libepic",
                )
                if (markers.any { text.contains(it, ignoreCase = true) }) risks += "hook"
            }
        }
        runCatching {
            // Xposed 类被加载进当前进程（反射探测，不初始化类）
            for (name in listOf(
                "de.robv.android.xposed.XposedBridge",
                "de.robv.android.xposed.XposedHelpers",
            )) {
                try {
                    Class.forName(name, false, SecurityGuard::class.java.classLoader)
                    risks += "hook"
                    break
                } catch (_: Throwable) {
                    // 不存在即正常
                }
            }
        }
        runCatching {
            // 调试器附加（硬拦截）：TracerPid 非 0 / 调试器已连接或正在等待
            val status = File("/proc/self/status")
            if (status.canRead()) {
                val line = status.readLines().firstOrNull { it.startsWith("TracerPid:") }
                val pid = line?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                if (pid > 0 || Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
                    risks += "debugger"
                }
            }
        }
        runCatching {
            // 模拟器（软策略）：构建属性 / 硬件特征
            val fp = (Build.FINGERPRINT ?: "").lowercase()
            val model = (Build.MODEL ?: "").lowercase()
            val hardware = (Build.HARDWARE ?: "").lowercase()
            val prop = runCatching {
                val cls = Class.forName("android.os.SystemProperties")
                val get = cls.getMethod("get", String::class.java, String::class.java)
                get.invoke(null, "ro.kernel.qemu", "0") as String
            }.getOrDefault("0")
            if (fp.startsWith("generic") || fp.contains("emulator") || model.contains("sdk_gphone") ||
                model.contains("emulator") || hardware.contains("goldfish") ||
                hardware.contains("ranchu") || prop == "1"
            ) risks += "emulator"
        }
        return risks
    }

    /**
     * 硬拦截原因：签名不符 / 检测到注入框架 / 调试器附加。
     * 返回空串表示通过；非空时应停止使用应用（启动页或解析入口都会调用）。
     */
    fun hardBlockReason(ctx: Context, refresh: Boolean = false): String {
        if (BuildConfig.DEBUG) return ""
        if (!verifySignature(ctx)) {
            return "应用签名校验失败：安装包可能已被修改或二次打包。\n请从官方渠道重新下载安装。"
        }
        val risks = tamperRisks(ctx, refresh)
        if ("hook" in risks) {
            return "检测到注入框架或 Hook 工具（Frida / Xposed 等），已停止运行。\n" +
                "请关闭相关工具后，从官方渠道重新安装应用。"
        }
        if ("debugger" in risks) {
            return "检测到调试器附加，已停止运行。\n请关闭调试工具后，从官方渠道重新安装应用。"
        }
        return ""
    }

    /** 是否处于「被篡改 / 被注入 / 调试中 / Root / 模拟器」的环境（用于限制可绕过的免费试用）。 */
    fun isCompromised(ctx: Context): Boolean {
        if (BuildConfig.DEBUG) return false
        return !verifySignature(ctx) || tamperRisks(ctx, refresh = true).isNotEmpty()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
