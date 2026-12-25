package com.ytdlp.android.engine

import android.content.Context
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * 实况图在目标机型上的保存方案。
 *
 * Android 没有统一的实况照片格式，这里区分四类：
 *  - VIVO_DUAL：vivo / iQOO，同名图片 + mp4，JPEG 尾段 + MediaStore live_photo 字段，
 *    已真机验证；
 *  - MOTION_PHOTO：Google Motion Photo 规范，单文件 JPEG（XMP 声明 + 末尾内嵌 MP4），
 *    用于小米 / 红米 / POCO（红米 HyperOS 4.0 实测单文件可识别）；
 *  - OPPO_MOTION：OPPO / 一加 / realme 的 O Live Photo（单文件 JPEG + OpCamera XMP +
 *    EXIF UserComment 标记 + MPF + 末尾内嵌 MP4）；
 *  - SAME_NAME_PAIR：同名图片 + mp4，不写厂商私有尾段；未验证品牌及未知品牌走这条保守策略
 *    （保留独立 mp4，避免单文件不被相册识别时吞掉视频）。
 */
enum class LivePhotoStrategy {
    VIVO_DUAL,
    MOTION_PHOTO,
    OPPO_MOTION,
    SAME_NAME_PAIR,
}

data class DeviceProfile(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val device: String,
    val sdkInt: Int,
    val strategy: LivePhotoStrategy,
) {
    /** 是否使用 vivo 私有尾段 + MediaStore 字段 */
    val usesVivoTail: Boolean get() = strategy == LivePhotoStrategy.VIVO_DUAL

    /** 实况产物是否为单文件（小米 / 红米 / POCO 的 Google Motion Photo、OPPO 系的 O Live Photo） */
    val prefersSingleFile: Boolean
        get() = strategy == LivePhotoStrategy.MOTION_PHOTO || strategy == LivePhotoStrategy.OPPO_MOTION

    /** 是否使用 OPPO / 一加 / realme 的单文件 O Live Photo 封装 */
    val usesOppoMotion: Boolean get() = strategy == LivePhotoStrategy.OPPO_MOTION

    val summary: String get() = "$manufacturer/$brand $model -> $strategy"
}

/**
 * 设备画像检测。只在首次安装 / 换机 / 检测规则升级时执行一次，结果由
 * [DeviceProfileStore] 持久化，保存作品时直接读缓存。
 */
object DeviceProfileDetector {

    /** 品牌策略表版本。新增或调整品牌映射时加一，已安装设备会重新检测一次 */
    const val VERSION = 5

    fun detect(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
        model: String = Build.MODEL.orEmpty(),
        device: String = Build.DEVICE.orEmpty(),
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): DeviceProfile = DeviceProfile(
        manufacturer = manufacturer.trim(),
        brand = brand.trim(),
        model = model.trim(),
        device = device.trim(),
        sdkInt = sdkInt,
        strategy = strategyFor(manufacturer, brand),
    )

    /**
     * 只按厂商 / 品牌判断，不看型号里的偶然字符串（比如型号名里带 "pixel" 的
     * 杂牌机不能被误判）。未知品牌一律走保守的同名配对。
     */
    fun strategyFor(manufacturer: String, brand: String): LivePhotoStrategy {
        val ids = listOf(manufacturer, brand)
            .map { it.trim().lowercase(Locale.ROOT).replace(" ", "") }
            .filter { it.isNotEmpty() }
            .toSet()

        fun has(vararg names: String) = names.any { it in ids }

        return when {
            has("vivo", "iqoo") -> LivePhotoStrategy.VIVO_DUAL
            // 红米 25053RT47C（HyperOS 4.0）实测：仅单文件 Motion Photo 在相册中显示实况标识，
            // 同名双文件不显示实况标识；MediaStore 无 live_photo 字段
            has("xiaomi", "redmi", "poco") -> LivePhotoStrategy.MOTION_PHOTO
            // OPPO / 一加 / realme：ColorOS 相册识别 O Live Photo（单文件 + OpCamera XMP +
            // EXIF UserComment 标记 + MPF）；荣耀 / 华为 / Google 等尚未适配，仍走保守双文件
            has("oppo", "oneplus", "realme", "oplus") -> LivePhotoStrategy.OPPO_MOTION
            else -> LivePhotoStrategy.SAME_NAME_PAIR
        }
    }
}

/**
 * 设备画像的本地持久化。
 *
 * 检测只做一次；后续启动只读 SharedPreferences，并做一个很轻的一致性校验：
 *  - 备份恢复到新手机时，Build 指纹会变，立即重新识别；
 *  - 应用升级且 [DeviceProfileDetector.VERSION] 增加时，重新识别一次。
 */
object DeviceProfileStore {

    private const val TAG = "DeviceProfile"
    private const val PREFS_NAME = "device_profile"
    private const val KEY_FINGERPRINT = "fingerprint"
    private const val KEY_MANUFACTURER = "manufacturer"
    private const val KEY_BRAND = "brand"
    private const val KEY_MODEL = "model"
    private const val KEY_DEVICE = "device"
    private const val KEY_SDK_INT = "sdk_int"
    private const val KEY_STRATEGY = "strategy"
    private const val KEY_DETECTOR_VERSION = "detector_version"

    @Volatile
    private var cached: DeviceProfile? = null

    fun get(ctx: Context): DeviceProfile {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val profile = loadOrDetect(ctx.applicationContext)
            cached = profile
            return profile
        }
    }

    private fun loadOrDetect(ctx: Context): DeviceProfile {
        val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentFp = currentFingerprint()
        val savedVersion = sp.getInt(KEY_DETECTOR_VERSION, 0)
        if (savedVersion == DeviceProfileDetector.VERSION &&
            sp.getString(KEY_FINGERPRINT, null) == currentFp
        ) {
            val strategy = runCatching {
                LivePhotoStrategy.valueOf(sp.getString(KEY_STRATEGY, "").orEmpty())
            }.getOrNull()
            if (strategy != null) {
                return DeviceProfile(
                    manufacturer = sp.getString(KEY_MANUFACTURER, "").orEmpty(),
                    brand = sp.getString(KEY_BRAND, "").orEmpty(),
                    model = sp.getString(KEY_MODEL, "").orEmpty(),
                    device = sp.getString(KEY_DEVICE, "").orEmpty(),
                    sdkInt = sp.getInt(KEY_SDK_INT, Build.VERSION.SDK_INT),
                    strategy = strategy,
                )
            }
        }

        val fresh = DeviceProfileDetector.detect()
        sp.edit()
            .putString(KEY_FINGERPRINT, currentFp)
            .putString(KEY_MANUFACTURER, fresh.manufacturer)
            .putString(KEY_BRAND, fresh.brand)
            .putString(KEY_MODEL, fresh.model)
            .putString(KEY_DEVICE, fresh.device)
            .putInt(KEY_SDK_INT, fresh.sdkInt)
            .putString(KEY_STRATEGY, fresh.strategy.name)
            .putInt(KEY_DETECTOR_VERSION, DeviceProfileDetector.VERSION)
            .apply()
        Log.i(TAG, "detected ${fresh.summary} (detector v${DeviceProfileDetector.VERSION})")
        return fresh
    }

    /** 只比较三个 Build 字段，不执行品牌映射，用来判断缓存是否还属于当前设备 */
    private fun currentFingerprint(): String = listOf(
        Build.MANUFACTURER.orEmpty(),
        Build.BRAND.orEmpty(),
        Build.MODEL.orEmpty(),
        Build.DEVICE.orEmpty(),
    ).joinToString("|")
}
