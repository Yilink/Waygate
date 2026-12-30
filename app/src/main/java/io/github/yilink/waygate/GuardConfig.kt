package io.github.yilink.waygate

import org.json.JSONArray
import org.json.JSONObject

/**
 * 独立守门员配置模型（单一解析与序列化路径，避免多套 JSON 逻辑漂移）。
 */
data class GuardConfig(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val jumpGuardEnabled: Boolean = true,
    val jumpMonitorEnabled: Boolean = true,
    val jumpBlockToast: Boolean = true,
    val jumpUnwrapLinks: Boolean = true,
    val debugLogging: Boolean = false,
    val jumpRules: List<JumpRule> = emptyList()
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("schemaVersion", schemaVersion)
        root.put("jumpGuardEnabled", jumpGuardEnabled)
        root.put("jumpMonitorEnabled", jumpMonitorEnabled)
        root.put("jumpBlockToast", jumpBlockToast)
        root.put("jumpUnwrapLinks", jumpUnwrapLinks)
        root.put("debugLogging", debugLogging)
        val jumpRulesArray = JSONArray()
        jumpRules.forEach { jumpRulesArray.put(it.toJsonObject()) }
        root.put("jumpRules", jumpRulesArray)
        return root.toString()
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        /**
         * 严格解析 Provider 响应或备份体：区分“有效空配置”与“缺失/损坏数据”，
         * 解析失败返回 null，防止 Hook 误用默认值覆盖上一次有效配置。
         */
        fun parseResponse(json: String?): GuardConfig? = runCatching {
            require(!json.isNullOrBlank())
            val root = JSONObject(json)
            val schemaVersion = root.optInt("schemaVersion", CURRENT_SCHEMA_VERSION)
            require(schemaVersion in 1..CURRENT_SCHEMA_VERSION) { "Unsupported schemaVersion: $schemaVersion" }
            val rulesRaw = root.opt("jumpRules")
            require(rulesRaw is JSONArray) { "Missing jumpRules array" }

            val jumpGuardEnabled = root.optBoolean("jumpGuardEnabled", true)
            val jumpMonitorEnabled = root.optBoolean("jumpMonitorEnabled", true)
            val jumpBlockToast = root.optBoolean("jumpBlockToast", true)
            val jumpUnwrapLinks = root.optBoolean("jumpUnwrapLinks", true)
            val debugLogging = root.optBoolean("debugLogging", false)

            val rules = ArrayList<JumpRule>(rulesRaw.length())
            for (i in 0 until rulesRaw.length()) {
                val obj = rulesRaw.optJSONObject(i) ?: continue
                JumpRule.fromJsonObject(obj)?.let { rules.add(it) }
            }

            GuardConfig(
                schemaVersion = schemaVersion,
                jumpGuardEnabled = jumpGuardEnabled,
                jumpMonitorEnabled = jumpMonitorEnabled,
                jumpBlockToast = jumpBlockToast,
                jumpUnwrapLinks = jumpUnwrapLinks,
                debugLogging = debugLogging,
                jumpRules = rules
            )
        }.getOrNull()

        /**
         * 配置损坏且无历史副本可恢复时的安全降级状态：
         * 关闭守门、关闭监控、关闭外链改写，避免损坏后意外开启所有系统干预。
         */
        fun safeFallbackDisabled(): GuardConfig = GuardConfig(
            jumpGuardEnabled = false,
            jumpMonitorEnabled = false,
            jumpBlockToast = true,
            jumpUnwrapLinks = false,
            debugLogging = false,
            jumpRules = emptyList()
        )

        /** 区分“首次启动无配置（返回默认）”与“已有配置但损坏（返回安全直通态）”。 */
        fun fromJson(jsonStr: String?): GuardConfig {
            if (jsonStr.isNullOrBlank()) return GuardConfig()
            return parseResponse(jsonStr) ?: safeFallbackDisabled()
        }
    }
}
