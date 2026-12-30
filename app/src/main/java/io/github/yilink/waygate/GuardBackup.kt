package io.github.yilink.waygate

import org.json.JSONObject
import java.util.UUID

data class GuardBackupParseResult(
    val config: GuardConfig,
    val skippedRuleCount: Int = 0
)

data class GuardBackupImportPreview(
    val config: GuardConfig,
    val totalImportedRules: Int,
    val newRulesCount: Int,
    val duplicateRulesCount: Int,
    val skippedInvalidCount: Int = 0
)

/**
 * 守门员配置与规则的 JSON 导出/导入工具。
 * 隐私边界：仅导出规则与功能偏好，绝不包含跳转历史记录、本机调试日志开关或临时状态。
 */
object GuardBackup {
    const val BACKUP_TYPE = "waygate_config"
    const val CURRENT_VERSION = 1

    fun exportToJson(config: GuardConfig): String {
        val root = JSONObject()
        root.put("type", BACKUP_TYPE)
        root.put("version", CURRENT_VERSION)
        root.put("timestamp", System.currentTimeMillis())

        val configObj = JSONObject(config.toJson()).apply {
            remove("debugLogging")
        }
        root.put("config", configObj)
        return root.toString(2)
    }

    /** 解析备份文件并统计因未知动作或字段缺失而跳过的规则数；拒绝不兼容的高版本备份。 */
    fun parseBackupJson(jsonStr: String): GuardBackupParseResult? {
        return runCatching {
            val trimmed = jsonStr.trim()
            if (!trimmed.startsWith("{")) return@runCatching null
            val root = JSONObject(trimmed)
            val type = root.optString("type")
            val version = root.optInt("version", CURRENT_VERSION)
            if (type.isNotEmpty() && version !in 1..CURRENT_VERSION) return@runCatching null

            // 支持标准 waygate_config 包装格式及裸 jumpRules JSON
            val configObj = when (type) {
                BACKUP_TYPE -> root.optJSONObject("config")
                "" -> if (root.has("jumpRules")) root else null
                else -> null
            } ?: return@runCatching null

            val rawArr = configObj.optJSONArray("jumpRules") ?: return@runCatching null
            val parsed = GuardConfig.parseResponse(configObj.toString()) ?: return@runCatching null
            val skipped = (rawArr.length() - parsed.jumpRules.size).coerceAtLeast(0)
            val dedupedRules = ensureUniqueIds(parsed.jumpRules)
            GuardBackupParseResult(
                config = parsed.copy(debugLogging = false, jumpRules = dedupedRules),
                skippedRuleCount = skipped
            )
        }.getOrNull()
    }

    fun importFromJson(jsonStr: String): GuardConfig? = parseBackupJson(jsonStr)?.config

    fun ruleMatchKey(rule: JumpRule): String = buildString {
        append(rule.callerPkg).append('|')
        append(rule.targetPkg).append('|')
        append(rule.scheme.lowercase()).append('|')
        append(JumpRule.normalizeHostPattern(rule.hostPattern)).append('|')
        append(rule.actionMatch.lowercase()).append('|')
        append(JumpRule.normalizeMime(rule.mimeMatch))
    }

    private fun ensureUniqueIds(rules: List<JumpRule>, reservedIds: MutableSet<String> = HashSet()): List<JumpRule> {
        val out = ArrayList<JumpRule>(rules.size)
        for (rule in rules) {
            val safeId = if (rule.id.isNotBlank() && reservedIds.add(rule.id)) {
                rule.id
            } else {
                var fresh: String
                do {
                    fresh = UUID.randomUUID().toString()
                } while (!reservedIds.add(fresh))
                fresh
            }
            out.add(if (safeId == rule.id) rule else rule.copy(id = safeId))
        }
        return out
    }

    fun previewImport(
        current: GuardConfig,
        imported: GuardConfig,
        skippedInvalidCount: Int = 0
    ): GuardBackupImportPreview {
        val existingKeys = current.jumpRules.map { ruleMatchKey(it) }.toHashSet()
        var duplicates = 0
        var added = 0
        val seenImport = HashSet<String>()
        for (rule in imported.jumpRules) {
            val k = ruleMatchKey(rule)
            if (!seenImport.add(k) || k in existingKeys) {
                duplicates++
            } else {
                added++
            }
        }
        return GuardBackupImportPreview(
            config = imported,
            totalImportedRules = imported.jumpRules.size,
            newRulesCount = added,
            duplicateRulesCount = duplicates,
            skippedInvalidCount = skippedInvalidCount
        )
    }

    /** 合并导入：保留现有同条件规则，仅追加不重复的新规则；若不同条件规则与现有规则 ID 冲突则自动重分配唯一 ID。 */
    fun merge(current: GuardConfig, imported: GuardConfig): GuardConfig {
        val existingKeys = current.jumpRules.map { ruleMatchKey(it) }.toHashSet()
        val usedIds = current.jumpRules.map { it.id }.toHashSet()
        val toAdd = ArrayList<JumpRule>()
        for (rule in imported.jumpRules) {
            val k = ruleMatchKey(rule)
            if (existingKeys.add(k)) {
                val safeId = if (rule.id.isNotBlank() && usedIds.add(rule.id)) {
                    rule.id
                } else {
                    var fresh: String
                    do {
                        fresh = UUID.randomUUID().toString()
                    } while (!usedIds.add(fresh))
                    fresh
                }
                toAdd.add(if (safeId == rule.id) rule else rule.copy(id = safeId))
            }
        }
        return current.copy(jumpRules = toAdd + current.jumpRules)
    }

    /** 覆盖导入：替换为备份文件中的规则与功能开关（确保所有规则 ID 唯一，保留当前本机 debugLogging 状态）。 */
    fun replace(current: GuardConfig, imported: GuardConfig): GuardConfig =
        imported.copy(
            debugLogging = current.debugLogging,
            jumpRules = ensureUniqueIds(imported.jumpRules)
        )
}
