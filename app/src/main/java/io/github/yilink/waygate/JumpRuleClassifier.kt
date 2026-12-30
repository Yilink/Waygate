package io.github.yilink.waygate

import java.util.Locale

/**
 * 守门规则精准 5 分类（纯 UI 分组，不改动底层 Hook 匹配逻辑）。
 */
internal enum class JumpRuleCategory(val titleRes: Int, val chipRes: Int) {
    WEB(R.string.jump_rule_cat_web, R.string.jump_rule_cat_web_chip),
    PICKER_FILE(R.string.jump_rule_cat_picker_file, R.string.jump_rule_cat_picker_file_chip),
    APK(R.string.jump_rule_cat_apk, R.string.jump_rule_cat_apk_chip),
    SCHEME(R.string.jump_rule_cat_scheme, R.string.jump_rule_cat_scheme_chip),
    APP_JUMP(R.string.jump_rule_cat_app_jump, R.string.jump_rule_cat_app_jump_chip)
}

internal object JumpRuleClassifier {
    const val APK_MIME = "application/vnd.android.package-archive"

    private val PICKER_ACTIONS = setOf(
        JumpRule.ACTION_PICK_IMAGES.lowercase(Locale.ROOT),
        JumpRule.ACTION_OPEN_DOCUMENT.lowercase(Locale.ROOT),
        JumpRule.ACTION_GET_CONTENT.lowercase(Locale.ROOT),
        "android.intent.action.open_document_tree",
        "android.intent.action.create_document",
        "android.intent.action.pick"
    )

    private val PICKER_OR_FILE_PACKAGES = setOf(
        "com.google.android.providers.media.module",
        "com.android.providers.media.module",
        "com.android.providers.media",
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.android.fileexplorer",
        "com.miui.gallery",
        "com.coloros.gallery3d",
        "com.oneplus.gallery",
        "com.sec.android.gallery3d",
        "com.vivo.gallery",
        "com.coloros.filemanager",
        "com.oneplus.filemanager",
        "com.sec.android.app.myfiles"
    )

    fun classify(rule: JumpRule): JumpRuleCategory {
        val pattern = JumpRule.normalizeHostPattern(rule.hostPattern)
        val mime = JumpRule.normalizeMime(rule.mimeMatch)
        val scheme = rule.scheme.lowercase(Locale.ROOT)
        val act = rule.actionMatch.lowercase(Locale.ROOT)

        // 1. 安装包（APK MIME / .apk 后缀 / 指向系统安装器）
        if (mime == APK_MIME ||
            pattern == ".apk" ||
            (rule.targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
                (scheme.isEmpty() || scheme == "content" || scheme == "file"))
        ) {
            return JumpRuleCategory.APK
        }

        // 2. 选图与文件
        if (act in PICKER_ACTIONS ||
            mime.isNotEmpty() ||
            JumpRule.isFileExtensionPattern(pattern) ||
            (scheme.isEmpty() && pattern.isEmpty() && rule.targetPkg in PICKER_OR_FILE_PACKAGES)
        ) {
            return JumpRuleCategory.PICKER_FILE
        }

        // 3. 网站与域名
        if (scheme == JumpRule.SCHEME_WEB ||
            scheme == "http" ||
            scheme == "https" ||
            (scheme.isEmpty() && pattern.isNotEmpty() && !pattern.endsWith("://"))
        ) {
            return JumpRuleCategory.WEB
        }

        // 4. 深链协议
        if (scheme.isNotEmpty() || pattern.endsWith("://")) {
            return JumpRuleCategory.SCHEME
        }

        // 5. 应用间跳转（A -> B）
        return JumpRuleCategory.APP_JUMP
    }
}
