package io.github.yilink.waygate

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.abs

data class HookCapabilities(
    val activeSinceBoot: Boolean,
    val resolveActivityHooked: Boolean,
    val executeRequestHooked: Boolean,
    val queryActivitiesHooked: Boolean
) {
    val isDegraded: Boolean
        get() = activeSinceBoot && executeRequestHooked && !resolveActivityHooked
}

object GuardStore {
    private const val PREF_NAME = "waygate_guard_config"
    private const val KEY_CONFIG = "guard_config_json"
    private const val KEY_CONFIG_PREV = "guard_config_json_prev"
    private const val KEY_CONFIG_CORRUPT_BACKUP = "guard_config_json_corrupt_backup"
    private const val KEY_LAST_SYSTEM_READ_BOOT = "last_system_read_boot"
    private const val KEY_LAST_SYSTEM_READ_BOOT_COUNT = "last_system_read_boot_count"
    private const val KEY_ASK_SECRET = "boot_ask_secret"
    private const val KEY_ASK_SECRET_BOOT = "boot_ask_secret_boot"
    private const val KEY_ASK_SECRET_BOOT_COUNT = "boot_ask_secret_boot_count"
    private const val KEY_HOOK_RESOLVE_OK = "hook_resolve_ok"
    private const val KEY_HOOK_EXECUTE_OK = "hook_execute_ok"
    private const val KEY_HOOK_QUERY_OK = "hook_query_ok"

    // 开机时间估算容忍误差（覆盖 NTP 校时漂移；跨重启必然超过该值）
    private const val BOOT_TIME_TOLERANCE_MS = 10_000L

    fun getPrefs(context: Context): SharedPreferences {
        val deContext = runCatching {
            context.createDeviceProtectedStorageContext()
        }.getOrDefault(context)
        return deContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    /**
     * 安全加载本地配置：
     * - 首次安装无记录 -> 返回初始 GuardConfig()；
     * - 主记录损坏 -> 自动尝试从上次有效副本 KEY_CONFIG_PREV 恢复；
     * - 两者皆损坏 -> 返回 null（供 ConfigProvider 拒发伪默认配置，保留 system_server 内存中的上次有效配置）。
     */
    fun loadOrNull(context: Context): GuardConfig? {
        val prefs = getPrefs(context)
        val raw = prefs.getString(KEY_CONFIG, null)
        if (raw.isNullOrBlank()) return GuardConfig()
        GuardConfig.parseResponse(raw)?.let { return it }

        val prevRaw = prefs.getString(KEY_CONFIG_PREV, null)
        val recovered = GuardConfig.parseResponse(prevRaw)
        if (recovered != null && !prevRaw.isNullOrBlank()) {
            prefs.edit().putString(KEY_CONFIG, prevRaw).apply()
            return recovered
        }
        return null
    }

    fun load(context: Context): GuardConfig =
        loadOrNull(context) ?: GuardConfig.safeFallbackDisabled()

    fun save(context: Context, config: GuardConfig) {
        val prefs = getPrefs(context)
        val newJson = config.toJson()
        val oldJson = prefs.getString(KEY_CONFIG, null)
        prefs.edit().apply {
            if (!oldJson.isNullOrBlank() && oldJson != newJson) {
                if (GuardConfig.parseResponse(oldJson) != null) {
                    putString(KEY_CONFIG_PREV, oldJson)
                } else {
                    // 旧记录无法被当前版本解析（如降级或损坏）时先转存原始副本，避免被静默永久覆盖
                    putString(KEY_CONFIG_CORRUPT_BACKUP, oldJson)
                }
            }
            putString(KEY_CONFIG, newJson)
        }.apply()
    }

    /**
     * 由 ConfigProvider 仅在 SYSTEM_UID 调用时写入：
     * 1. 本次开机模块生效签收凭证；
     * 2. 分阶段 Hook 能力状态（用于识别降级模式）；
     * 3. 仅本次开机有效的询问弹窗验证密钥（防止第三方应用伪造 JumpAskActivity 篡改规则）。
     */
    fun saveSystemReceipt(
        context: Context,
        askSecret: String?,
        resolveOk: Boolean,
        executeOk: Boolean,
        queryOk: Boolean
    ) {
        val bootTime = currentBootTime()
        val bootCount = currentBootCount(context)
        getPrefs(context).edit().apply {
            putLong(KEY_LAST_SYSTEM_READ_BOOT, bootTime)
            if (bootCount >= 0) putInt(KEY_LAST_SYSTEM_READ_BOOT_COUNT, bootCount)
            putBoolean(KEY_HOOK_RESOLVE_OK, resolveOk)
            putBoolean(KEY_HOOK_EXECUTE_OK, executeOk)
            putBoolean(KEY_HOOK_QUERY_OK, queryOk)
            if (!askSecret.isNullOrBlank()) {
                putString(KEY_ASK_SECRET, askSecret)
                putLong(KEY_ASK_SECRET_BOOT, bootTime)
                if (bootCount >= 0) putInt(KEY_ASK_SECRET_BOOT_COUNT, bootCount)
            }
        }.apply()
    }

    private fun currentBootCount(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }.getOrDefault(-1)

    private fun currentBootTime(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    internal fun isCurrentBootSession(
        currentBootCount: Int,
        storedBootCount: Int,
        currentBootTimeMs: Long,
        storedBootTimeMs: Long
    ): Boolean {
        if (currentBootCount >= 0 && storedBootCount >= 0) {
            return currentBootCount == storedBootCount
        }
        if (storedBootTimeMs < 0L) return false
        return abs(currentBootTimeMs - storedBootTimeMs) <= BOOT_TIME_TOLERANCE_MS
    }

    private fun isCurrentBoot(context: Context, storedBootCount: Int, storedBootTime: Long): Boolean =
        isCurrentBootSession(
            currentBootCount = currentBootCount(context),
            storedBootCount = storedBootCount,
            currentBootTimeMs = currentBootTime(),
            storedBootTimeMs = storedBootTime
        )

    fun isModuleActiveSinceBoot(context: Context): Boolean {
        val prefs = getPrefs(context)
        return isCurrentBoot(
            context = context,
            storedBootCount = prefs.getInt(KEY_LAST_SYSTEM_READ_BOOT_COUNT, -1),
            storedBootTime = prefs.getLong(KEY_LAST_SYSTEM_READ_BOOT, -1L)
        )
    }

    fun getHookCapabilities(context: Context): HookCapabilities {
        val prefs = getPrefs(context)
        val active = isCurrentBoot(
            context = context,
            storedBootCount = prefs.getInt(KEY_LAST_SYSTEM_READ_BOOT_COUNT, -1),
            storedBootTime = prefs.getLong(KEY_LAST_SYSTEM_READ_BOOT, -1L)
        )
        return HookCapabilities(
            activeSinceBoot = active,
            resolveActivityHooked = active && prefs.getBoolean(KEY_HOOK_RESOLVE_OK, false),
            executeRequestHooked = active && prefs.getBoolean(KEY_HOOK_EXECUTE_OK, false),
            queryActivitiesHooked = active && prefs.getBoolean(KEY_HOOK_QUERY_OK, false)
        )
    }

    /** 校验传入的 ASK 密钥是否与 system_server 本次开机签发的密钥一致。 */
    fun verifyAskSecret(context: Context, candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val prefs = getPrefs(context)
        if (!isCurrentBoot(
                context = context,
                storedBootCount = prefs.getInt(KEY_ASK_SECRET_BOOT_COUNT, -1),
                storedBootTime = prefs.getLong(KEY_ASK_SECRET_BOOT, -1L)
            )
        ) {
            return false
        }
        val expected = prefs.getString(KEY_ASK_SECRET, null)
        if (expected.isNullOrBlank() || expected.length != candidate.length) return false
        var diff = 0
        for (i in expected.indices) {
            diff = diff or (expected[i].code xor candidate[i].code)
        }
        return diff == 0
    }
}
