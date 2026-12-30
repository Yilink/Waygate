package io.github.yilink.waygate

import android.content.Intent
import android.net.Uri
import java.util.Locale
import java.util.UUID

/** 跳转守门员「默认应用」三大高频固定场景，底层自动映射到精准无冲突的规则组。 */
internal enum class DefaultKind(val titleRes: Int, val iconRes: Int) {
    IMAGE(R.string.jump_default_kind_image, R.drawable.ic_opt_image),
    FILE(R.string.jump_default_kind_file, R.drawable.ic_opt_file),
    APK(R.string.jump_default_kind_apk, R.drawable.ic_opt_apk)
}

internal object GuardDefaults {
    const val NON_IMAGE_MIME = "!image/*"

    /** 主流 ROM 系统自带的图片/文件选择器包名，兼容从抓包创建的带 targetPkg 规则。 */
    private val SYSTEM_IMAGE_PICKER_PACKAGES = setOf(
        "com.google.android.providers.media.module",
        "com.android.providers.media.module",
        "com.android.providers.media",
        "com.miui.gallery",
        "com.coloros.gallery3d",
        "com.oneplus.gallery",
        "com.sec.android.gallery3d",
        "com.vivo.gallery",
        "com.android.gallery3d"
    )
    private val SYSTEM_FILE_PICKER_PACKAGES = setOf(
        "com.android.documentsui",
        "com.google.android.documentsui",
        "com.android.fileexplorer",
        "com.coloros.filemanager",
        "com.oneplus.filemanager",
        "com.sec.android.app.myfiles",
        "com.android.filemanager"
    )

    fun kindOf(rule: JumpRule, includeDisabled: Boolean = false): DefaultKind? {
        if (!includeDisabled && !rule.enabled) return null
        val pattern = JumpRule.normalizeHostPattern(rule.hostPattern)
        val mime = JumpRule.normalizeMime(rule.mimeMatch)
        val scheme = rule.scheme.lowercase(Locale.ROOT)
        val action = rule.actionMatch

        val isNeutralTarget = rule.targetPkg == JumpRule.ANY_PKG ||
            rule.targetPkg in JumpRule.RESOLVER_TARGET_PACKAGES

        // 1. 安装应用包
        val isInstallerTarget = rule.targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES
        val isApkScheme = scheme.isEmpty() || scheme == "content" || scheme == "file"
        val isApkAction = action.isEmpty() || JumpRule.isApkAction(action)
        if (isApkScheme && isApkAction) {
            if (isInstallerTarget &&
                (pattern.isEmpty() || pattern == ".apk") &&
                (mime.isEmpty() || mime == JumpRule.APK_MIME || mime == "application/octet-stream")
            ) {
                return DefaultKind.APK
            }
            if (isNeutralTarget) {
                val matchedApkMime = mime == JumpRule.APK_MIME && (pattern.isEmpty() || pattern == ".apk")
                val matchedApkExt = pattern == ".apk" && (mime.isEmpty() || mime == "application/octet-stream")
                if (matchedApkMime || matchedApkExt) return DefaultKind.APK
            }
        }

        // 2. 选择图片 / 选择文件（不允许携带域名或自定义协议）
        if (pattern.isNotEmpty() || scheme.isNotEmpty()) return null
        val isImagePickerTarget = isNeutralTarget || rule.targetPkg in SYSTEM_IMAGE_PICKER_PACKAGES
        val isFilePickerTarget = isNeutralTarget || rule.targetPkg in SYSTEM_FILE_PICKER_PACKAGES

        return when {
            action.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) && isImagePickerTarget ->
                DefaultKind.IMAGE
            action.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true) && isFilePickerTarget ->
                DefaultKind.FILE
            action.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) -> when {
                mime.startsWith("image/") && isImagePickerTarget -> DefaultKind.IMAGE
                (mime.isEmpty() || mime == "*/*" || mime == NON_IMAGE_MIME) && isFilePickerTarget -> DefaultKind.FILE
                else -> null
            }
            else -> null
        }
    }

    fun kindOf(event: JumpEvent): DefaultKind? {
        val mime = JumpRule.normalizeMime(event.mimeType)
        return when {
            event.isPickImages -> DefaultKind.IMAGE
            event.action.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) && mime.startsWith("image/") ->
                DefaultKind.IMAGE
            event.action.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) || event.isOpenDocument ->
                DefaultKind.FILE
            JumpRule.isApkRequest(event.action, event.mimeType, event.dataUri) ||
                (event.targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
                    !JumpRule.isSelfPackageManagementAction(event.targetPkg, event.action, event.dataUri)) ->
                DefaultKind.APK
            else -> null
        }
    }

    fun ruleFor(config: GuardConfig, kind: DefaultKind, caller: String): JumpRule? =
        config.jumpRules.firstOrNull { it.callerPkg == caller && kindOf(it) == kind }

    fun exceptionCallers(config: GuardConfig, kind: DefaultKind): List<String> =
        config.jumpRules
            .filter { it.callerPkg != JumpRule.ANY_PKG && kindOf(it) == kind }
            .map { it.callerPkg }
            .distinct()

    fun probeIntent(kind: DefaultKind): Intent = when (kind) {
        DefaultKind.IMAGE -> Intent(Intent.ACTION_GET_CONTENT).apply { type = "image/*" }
        DefaultKind.FILE -> Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
        DefaultKind.APK -> Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(ModuleConstants.DUMMY_APK_URI), JumpRule.APK_MIME)
        }
    }.putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)

    /**
     * 更新某一类「默认应用」规则；action == null 表示移除（恢复系统默认 / 跟随全局）。
     * 会同步清理该 (caller, kind) 下所有旧格式与已停用规则，防止残留冲突。
     */
    fun apply(
        config: GuardConfig,
        kind: DefaultKind,
        caller: String,
        action: JumpRuleAction?,
        reroutePkg: String = "",
        rerouteClass: String = ""
    ): GuardConfig {
        val rest = config.jumpRules.filterNot {
            it.callerPkg == caller && kindOf(it, includeDisabled = true) == kind
        }
        if (action == null) return config.copy(jumpRules = rest)
        if (action == JumpRuleAction.REROUTE && reroutePkg.isBlank()) return config.copy(jumpRules = rest)
        val base = JumpRule(
            callerPkg = caller,
            action = action,
            reroutePkg = reroutePkg,
            rerouteComponent = rerouteClass,
            enabled = true
        )
        fun buildRule(actionMatch: String, mime: String = "", downgrade: Boolean = false) = base.copy(
            id = UUID.randomUUID().toString(),
            actionMatch = actionMatch,
            mimeMatch = mime,
            targetAction = if (downgrade && action == JumpRuleAction.REROUTE) JumpRule.ACTION_GET_CONTENT else ""
        )
        val added = when (kind) {
            DefaultKind.IMAGE -> listOf(
                buildRule(JumpRule.ACTION_PICK_IMAGES, downgrade = true),
                buildRule(JumpRule.ACTION_GET_CONTENT, mime = "image/*")
            )
            DefaultKind.FILE -> listOf(
                buildRule(JumpRule.ACTION_OPEN_DOCUMENT, downgrade = true),
                buildRule(JumpRule.ACTION_GET_CONTENT, mime = NON_IMAGE_MIME)
            )
            DefaultKind.APK -> listOf(
                buildRule(Intent.ACTION_VIEW, mime = JumpRule.APK_MIME)
            )
        }
        return config.copy(jumpRules = added + rest)
    }
}
