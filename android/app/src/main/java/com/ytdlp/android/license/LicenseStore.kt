package com.ytdlp.android.license

import android.content.Context
import org.json.JSONObject
import java.time.LocalDate

/**
 * 授权状态与试用次数的本地存储。
 *
 * v2.2.2 防逆向加固：
 *  - 状态全部用 [SecureStore]（Android Keystore AES-GCM）加密保存，旧版明文键
 *    首次读取时自动迁移并删除；
 *  - 「是否已激活」不能只看 token 是否非空：必须通过 [LicenseToken] 校验服务端
 *    ECDSA 签名、密钥、设备码与过期时间（老版本 HMAC token 需联网换发 v2 凭证）；
 *  - 试用次数跨天规则保持不变（跨天清零、时间回拨不重置）。
 */
class LicenseStore(context: Context) {

    private val ctx = context.applicationContext
    private val secure = SecureStore(ctx)

    private data class LicenseState(val key: String, val token: String, val exp: Long)
    private data class TrialState(val used: Int, val day: String, val epoch: Long)

    @Volatile
    private var licCache: LicenseState? = null

    @Volatile
    private var trialCache: TrialState? = null

    @Volatile
    private var cachedToken: String = ""

    @Volatile
    private var cachedKey: String = ""

    @Volatile
    private var cachedClaims: LicenseToken.Claims? = null

    val key: String get() = licenseState().key
    val token: String get() = licenseState().token
    val exp: Long get() = licenseState().exp

    /** 是否存有密钥 + 凭证（不代表凭证有效，需看 [activated]）。 */
    val hasCredential: Boolean
        get() = licenseState().let { it.key.isNotBlank() && it.token.isNotBlank() }

    /** 当前凭证是否是 v2 非对称签名格式（旧版 HMAC token 为 false）。 */
    val tokenIsV2: Boolean get() = licenseState().token.startsWith("v2.")

    /**
     * 本地验签后的凭证声明；验签失败 / 已过期 / 密钥与设备码不匹配返回 null。
     * 结果按 token+key 缓存，避免每次读取都做一次 ECDSA 验签。
     */
    fun verifiedClaims(): LicenseToken.Claims? {
        val st = licenseState()
        if (st.key.isBlank() || st.token.isBlank()) return null
        if (st.token != cachedToken || st.key != cachedKey) {
            cachedClaims = LicenseToken.verify(st.token, st.key, DeviceId.get(ctx))
            cachedToken = st.token
            cachedKey = st.key
        }
        val claims = cachedClaims ?: return null
        // 缓存后时间继续走，过期了要立刻失效
        if (claims.exp + 300L <= System.currentTimeMillis() / 1000) {
            cachedClaims = null
            return null
        }
        return claims
    }

    val activated: Boolean get() = verifiedClaims() != null

    /** 今天已用掉的免费解析次数（会先做一次跨天校验）。 */
    val trialUsed: Int
        get() {
            syncTrialDay()
            return trialState().used
        }

    val trialLeft: Int get() = (TRIAL_TOTAL - trialUsed).coerceAtLeast(0)

    /** 当前计数所属的日期（yyyy-MM-dd），供界面/排查使用。 */
    val trialDay: String
        get() {
            syncTrialDay()
            return trialState().day
        }

    fun save(key: String, token: String, exp: Long) {
        val st = LicenseState(key.trim(), token.trim(), exp)
        synchronized(this) {
            licCache = st
            cachedToken = ""
            cachedKey = ""
            cachedClaims = null
        }
        val json = JSONObject()
            .put("key", st.key)
            .put("token", st.token)
            .put("exp", st.exp)
            .toString()
        secure.write(KEY_STATE, json)
        clearLegacyLicenseKeys()
    }

    /** 只清凭证、保留密钥：密钥被停用或换绑时，输入框里还留着原来那串，方便排查。 */
    fun clearToken() {
        save(key, "", 0L)
    }

    fun addTrial() {
        val st = syncTrialDay()
        val next = (st.used + 1).coerceAtMost(TRIAL_TOTAL)
        if (next != st.used) saveTrial(st.copy(used = next))
    }

    /** 最近一次设备信息上报成功的日期（yyyy-MM-dd），用于「每日首次联网上报」。 */
    fun lastDeviceReportDay(): String = secure.read(KEY_REPORT_DAY).orEmpty()

    fun markDeviceReported() {
        secure.write(KEY_REPORT_DAY, LocalDate.now().toString())
    }

    fun clearAll() {
        synchronized(this) {
            licCache = LicenseState("", "", 0L)
            trialCache = null
            cachedToken = ""
            cachedKey = ""
            cachedClaims = null
        }
        secure.clearAll()
    }

    // ---- 授权状态读写 ----

    private fun licenseState(): LicenseState {
        licCache?.let { return it }
        return synchronized(this) {
            licCache ?: loadLicense().also { licCache = it }
        }
    }

    private fun loadLicense(): LicenseState {
        val raw = secure.read(KEY_STATE)
        if (!raw.isNullOrBlank()) {
            try {
                val j = JSONObject(raw)
                return LicenseState(
                    j.optString("key", ""),
                    j.optString("token", ""),
                    j.optLong("exp", 0L),
                )
            } catch (_: Exception) {
                return LicenseState("", "", 0L)
            }
        }
        // 迁移旧版明文三键
        val legacyKey = secure.read(LEGACY_KEY) ?: ""
        val legacyToken = secure.read(LEGACY_TOKEN) ?: ""
        val legacyExp = (secure.read(LEGACY_EXP) ?: "").toLongOrNull() ?: 0L
        if (legacyKey.isBlank() && legacyToken.isBlank()) return LicenseState("", "", 0L)
        val st = LicenseState(legacyKey, legacyToken, legacyExp)
        save(st.key, st.token, st.exp)
        return st
    }

    private fun clearLegacyLicenseKeys() {
        secure.remove(LEGACY_KEY)
        secure.remove(LEGACY_TOKEN)
        secure.remove(LEGACY_EXP)
    }

    // ---- 试用次数读写 ----

    private fun trialState(): TrialState {
        trialCache?.let { return it }
        return synchronized(this) {
            trialCache ?: loadTrial().also { trialCache = it }
        }
    }

    private fun loadTrial(): TrialState {
        val raw = secure.read(KEY_TRIAL_STATE)
        if (!raw.isNullOrBlank()) {
            try {
                val j = JSONObject(raw)
                return TrialState(
                    used = j.optInt("used", 0),
                    day = j.optString("day", ""),
                    epoch = j.optLong("epoch", Long.MIN_VALUE),
                )
            } catch (_: Exception) {
                return TrialState(0, "", Long.MIN_VALUE)
            }
        }
        // 迁移旧版明文三键（老版本存的是 trial_used / trial_day / trial_day_epoch）
        val oldUsed = (secure.read(LEGACY_TRIAL) ?: "").toIntOrNull() ?: 0
        val oldDay = secure.read(LEGACY_TRIAL_DAY) ?: ""
        val oldEpoch = (secure.read(LEGACY_TRIAL_EPOCH) ?: "").toLongOrNull() ?: Long.MIN_VALUE
        if (oldUsed == 0 && oldDay.isBlank() && oldEpoch == Long.MIN_VALUE) {
            return TrialState(0, "", Long.MIN_VALUE)
        }
        val st = TrialState(oldUsed, oldDay, oldEpoch)
        saveTrial(st)
        return st
    }

    private fun saveTrial(st: TrialState) {
        synchronized(this) { trialCache = st }
        val json = JSONObject()
            .put("used", st.used)
            .put("day", st.day)
            .put("epoch", st.epoch)
            .toString()
        secure.write(KEY_TRIAL_STATE, json)
        secure.remove(LEGACY_TRIAL)
        secure.remove(LEGACY_TRIAL_DAY)
        secure.remove(LEGACY_TRIAL_EPOCH)
    }

    /**
     * 日期校验：只在「今天晚于记录日期」时重置为 0；时间回拨时不重置。
     *
     * 老版本只存了一个累计的 trial_used、没有日期字段：这里把缺失日期视为
     * 「上次记录在更早的一天」，于是升级到 v2.2.2 的当天会得到全新的一天额度
     * （对已把 3 次用完的老用户是顺手的释放，而不是永久卡死）。
     */
    private fun syncTrialDay(): TrialState {
        val st = trialState()
        val today = LocalDate.now()
        val todayEpoch = today.toEpochDay()
        if (st.day == today.toString() && st.epoch == todayEpoch) return st
        if (st.day.isBlank() || st.epoch == Long.MIN_VALUE) {
            val fresh = TrialState(0, today.toString(), todayEpoch)
            saveTrial(fresh)
            return fresh
        }
        if (todayEpoch > st.epoch) {
            val fresh = TrialState(0, today.toString(), todayEpoch)
            saveTrial(fresh)
            return fresh
        }
        // todayEpoch < st.epoch：系统时间被回拨，保持原日期与原计数不动
        return st
    }

    companion object {
        /** 未激活时**每天**允许免费解析的次数。 */
        const val TRIAL_TOTAL = 3
        const val TRIAL_PER_DAY = TRIAL_TOTAL

        private const val KEY_STATE = "state"
        private const val KEY_TRIAL_STATE = "trial"
        private const val KEY_REPORT_DAY = "report_day"

        private const val LEGACY_KEY = "license_key"
        private const val LEGACY_TOKEN = "license_token"
        private const val LEGACY_EXP = "license_exp"
        private const val LEGACY_TRIAL = "trial_used"
        private const val LEGACY_TRIAL_DAY = "trial_day"
        private const val LEGACY_TRIAL_EPOCH = "trial_day_epoch"
    }
}
