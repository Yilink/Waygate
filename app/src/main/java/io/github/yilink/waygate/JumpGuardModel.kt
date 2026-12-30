package io.github.yilink.waygate

import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

enum class JumpRuleAction {
    BLOCK,
    REROUTE,
    ASK,
    /** 按原样放行，用于单应用豁免高优先级全局规则 */
    ALLOW;

    companion object {
        fun fromStringOrNull(value: String?): JumpRuleAction? = when (value?.trim()?.uppercase(Locale.ROOT)) {
            "BLOCK" -> BLOCK
            "REROUTE" -> REROUTE
            "ASK" -> ASK
            "ALLOW" -> ALLOW
            else -> null
        }

        fun fromString(value: String?): JumpRuleAction = fromStringOrNull(value) ?: BLOCK
    }
}

data class JumpRule(
    val id: String = UUID.randomUUID().toString(),
    val callerPkg: String,
    val targetPkg: String = ANY_PKG,
    val scheme: String = "",
    val hostPattern: String = "",
    val actionMatch: String = "",
    val mimeMatch: String = "",
    val targetAction: String = "",
    val action: JumpRuleAction = JumpRuleAction.BLOCK,
    val reroutePkg: String = "",
    val rerouteComponent: String = "",
    val enabled: Boolean = true
) {
    fun matches(
        caller: String,
        target: String,
        eventScheme: String,
        dataUri: String = "",
        eventAction: String = "",
        eventMimeType: String = ""
    ): Boolean {
        if (!enabled) return false
        if (callerPkg != ANY_PKG && callerPkg != caller) return false
        if (targetPkg != ANY_PKG && targetPkg != target) return false
        // 安装应用包规则兼容 ACTION_INSTALL_PACKAGE 及无 MIME / octet-stream 的 .apk 路径
        val installingApk = normalizeMime(mimeMatch) == APK_MIME &&
            (actionMatch.isEmpty() || isApkAction(actionMatch)) &&
            isApkRequest(eventAction, eventMimeType, dataUri)
        if (!installingApk) {
            if (actionMatch.isNotEmpty() && !actionMatch.equals(eventAction, ignoreCase = true)) return false
            if (mimeMatch.isNotEmpty() && !matchesMime(mimeMatch, eventMimeType)) return false
        }
        if (scheme.isNotEmpty()) {
            if (scheme == SCHEME_WEB) {
                if (!eventScheme.equals("http", ignoreCase = true) &&
                    !eventScheme.equals("https", ignoreCase = true)
                ) return false
            } else if (!scheme.equals(eventScheme, ignoreCase = true)) {
                return false
            }
        }
        if (hostPattern.isNotEmpty()) {
            if (dataUri.isEmpty()) return false
            val pattern = normalizeHostPattern(hostPattern)
            if (pattern.isEmpty()) return false
            if (isPureHostPattern(pattern)) {
                val host = extractHostFromUri(dataUri)
                if (host.isEmpty() ||
                    (!host.equals(pattern, ignoreCase = true) &&
                        !host.endsWith(".$pattern", ignoreCase = true))
                ) return false
            } else if (isFileExtensionPattern(pattern)) {
                val ext = extractFileExtensionKeyword(dataUri)
                if (ext.isEmpty() || !ext.equals(pattern, ignoreCase = true)) return false
            } else {
                if (!dataUri.contains(pattern, ignoreCase = true)) return false
            }
        }
        return true
    }

    /**
     * 规则越具体优先级越高：
     * 域名/关键词（子域名优先） > 精确 Action > MIME > 精确来源 > 精确协议 > 精确目标
     * 同条件动作决胜：显式放行豁免 (ALLOW) > 拦截 (BLOCK) > 询问 (ASK) > 改道 (REROUTE)。
     */
    fun specificityScore(): Int {
        var score = 0
        if (hostPattern.isNotEmpty()) {
            val len = normalizeHostPattern(hostPattern).length.coerceAtMost(63)
            score += (1 + len) * 4096
        }
        if (actionMatch.isNotEmpty()) score += 2048
        if (mimeMatch.isNotEmpty()) {
            val normMime = normalizeMime(mimeMatch)
            score += when {
                normMime.startsWith("!") -> 256
                normMime == "*/*" || normMime.endsWith("/*") -> 1024
                else -> 1536
            }
        }
        if (callerPkg != ANY_PKG) score += 1024
        if (scheme.isNotEmpty()) score += if (scheme == SCHEME_WEB) 256 else 512
        if (targetPkg != ANY_PKG) score += 128
        when (action) {
            JumpRuleAction.ALLOW -> score += 3
            JumpRuleAction.BLOCK -> score += 2
            JumpRuleAction.ASK -> score += 1
            JumpRuleAction.REROUTE -> Unit
        }
        return score
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("callerPkg", callerPkg)
        put("targetPkg", targetPkg)
        put("scheme", scheme)
        if (hostPattern.isNotEmpty()) put("hostPattern", hostPattern)
        if (actionMatch.isNotEmpty()) put("actionMatch", actionMatch)
        if (mimeMatch.isNotEmpty()) put("mimeMatch", mimeMatch)
        if (targetAction.isNotEmpty()) put("targetAction", targetAction)
        put("action", action.name)
        put("reroutePkg", reroutePkg)
        if (rerouteComponent.isNotEmpty()) put("rerouteComponent", rerouteComponent)
        put("enabled", enabled)
    }

    companion object {
        const val ANY_PKG = "*"
        const val SCHEME_WEB = "http*"
        const val REROUTE_CHOOSER = "__chooser__"
        const val APK_MIME = "application/vnd.android.package-archive"
        const val ACTION_INSTALL_PACKAGE = "android.intent.action.INSTALL_PACKAGE"
        const val ACTION_PICK_IMAGES = "android.provider.action.PICK_IMAGES"
        const val ACTION_OPEN_DOCUMENT = "android.intent.action.OPEN_DOCUMENT"
        const val ACTION_GET_CONTENT = "android.intent.action.GET_CONTENT"

        fun isApkAction(action: String): Boolean =
            action.equals(Intent.ACTION_VIEW, ignoreCase = true) ||
                action.equals(ACTION_INSTALL_PACKAGE, ignoreCase = true)

        /** 判断是否为安装 APK 请求（支持 VIEW / INSTALL_PACKAGE 及 octet-stream/空 MIME 下的 .apk 后缀）。 */
        fun isApkRequest(action: String, mime: String, dataUri: String): Boolean {
            if (!isApkAction(action)) return false
            val type = normalizeMime(mime)
            if (type == APK_MIME) return true
            if (type.isNotEmpty() && type != "application/octet-stream") return false
            return extractFileExtensionKeyword(dataUri) == ".apk"
        }

        // 绝不允许拦截/改道的核心系统目标（Hook 与 UI 共用，避免锁死系统、权限弹窗或本模块）
        val HARD_PROTECTED_TARGET_PACKAGES = setOf(
            ModuleConstants.MODULE_PACKAGE,
            "com.miui.home",
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.sec.android.app.launcher",
            "com.bbk.launcher2",
            "com.oppo.launcher",
            "com.oneplus.launcher",
            "com.meizu.flyme.launcher",
            "com.nothing.launcher",
            "com.huawei.android.launcher",
            "com.hihonor.android.launcher",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller",
            "com.lbe.security.miui",
            "com.oplus.securitypermission",
            "com.coloros.securitypermission",
            "com.vivo.permissionmanager"
        )

        // 主流 ROM 系统应用包安装器：允许改道/询问及单应用规则，仅禁止全局无条件拦死安装器与干预本模块自身卸载
        val PACKAGE_INSTALLER_PACKAGES = setOf(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.oplus.appdetail",
            "com.samsung.android.packageinstaller",
            "com.vivo.appstore",
            "com.bbk.appstore",
            "com.huawei.appmarket",
            "com.hihonor.appmarket"
        )

        // 系统选择器/框架解析器：禁止泛化规则拦截/询问/改道及劫持跨资料转发器
        val RESOLVER_TARGET_PACKAGES = setOf(
            "android",
            "com.android.intentresolver"
        )

        fun isHardProtectedEvent(callerPkg: String, targetPkg: String): Boolean =
            targetPkg in HARD_PROTECTED_TARGET_PACKAGES || callerPkg == "android"

        /**
         * 过滤掉 AOSP/OEM 的直接启动兜底组件（如 com.android.settings/.FallbackHome，priority=-1000），
         * 仅保留真正的桌面应用，避免把系统设置等包误判成桌面导致所有跳转被静默忽略。
         */
        fun isRealHomeLauncherCandidate(pkg: String, activityName: String, priority: Int): Boolean {
            val p = pkg.trim()
            if (p.isEmpty() || p == "android" || p == "com.android.settings") return false
            if (priority < 0) return false
            val cls = activityName.trim()
            if (cls.endsWith(".FallbackHome", ignoreCase = true) ||
                cls.equals("FallbackHome", ignoreCase = true) ||
                cls.endsWith(".CryptKeeper", ignoreCase = true) ||
                cls.equals("CryptKeeper", ignoreCase = true)
            ) {
                return false
            }
            return true
        }

        fun isPackageInstallerTarget(targetPkg: String): Boolean =
            targetPkg in PACKAGE_INSTALLER_PACKAGES

        fun isSelfPackageManagementAction(targetPkg: String, action: String, dataUri: String): Boolean {
            if (action.equals(Intent.ACTION_DELETE, ignoreCase = true) ||
                action.equals("android.intent.action.UNINSTALL_PACKAGE", ignoreCase = true)
            ) {
                return true
            }
            val trimmedUri = dataUri.trim()
            if (trimmedUri.equals("package:${ModuleConstants.MODULE_PACKAGE}", ignoreCase = true)) {
                return true
            }
            return targetPkg in PACKAGE_INSTALLER_PACKAGES &&
                trimmedUri.contains("package:${ModuleConstants.MODULE_PACKAGE}", ignoreCase = true)
        }

        fun isFileExtensionPattern(pattern: String): Boolean {
            val p = normalizeHostPattern(pattern)
            if (!p.startsWith('.') || p.length !in 3..7) return false
            return p.substring(1).all { it in 'a'..'z' || it in '0'..'9' }
        }

        fun normalizeHostPattern(raw: String): String {
            var s = raw.trim().lowercase(Locale.ROOT)
            if (s.startsWith("https://")) s = s.removePrefix("https://")
            else if (s.startsWith("http://")) s = s.removePrefix("http://")
            if (s.endsWith("://")) return s
            return s.trimEnd('/')
        }

        fun normalizeMime(raw: String): String =
            raw.substringBefore(';').trim().lowercase(Locale.ROOT)

        fun matchesMime(pattern: String, actualMime: String): Boolean {
            val p = normalizeMime(pattern)
            if (p.isEmpty()) return true
            if (p.startsWith("!")) {
                val excluded = p.removePrefix("!").trim()
                if (excluded.isEmpty()) return true
                val a = normalizeMime(actualMime)
                if (a.isEmpty()) return true
                return !matchesPositiveMime(excluded, a)
            }
            val a = normalizeMime(actualMime)
            if (a.isEmpty()) return false
            return matchesPositiveMime(p, a)
        }

        private fun matchesPositiveMime(p: String, a: String): Boolean {
            if (p == "*/*") return true
            if (p.endsWith("/*")) {
                return a.startsWith(p.removeSuffix("*"))
            }
            return a == p
        }

        /**
         * 从 content:// 或 file:// 路径末尾提取常见文件后缀关键词（如 .apk / .zip）。
         * 严格剥离 scheme://authority，避免将无路径纯域名（如 https://example.com）的顶级域误判为 .com 文件后缀。
         */
        fun extractFileExtensionKeyword(dataUri: String): String {
            if (dataUri.isBlank()) return ""
            val androidPath = runCatching { Uri.parse(dataUri)?.path }.getOrNull()
            val path = if (!androidPath.isNullOrBlank()) {
                androidPath
            } else {
                val noQuery = dataUri.substringBefore('?').substringBefore('#')
                val sep = noQuery.indexOf("://")
                if (sep >= 0) {
                    val slash = noQuery.indexOf('/', sep + 3)
                    if (slash >= 0) noQuery.substring(slash) else ""
                } else {
                    noQuery
                }
            }
            if (path.isBlank()) return ""
            val lastSeg = path.substringAfterLast('/').trim()
            val dot = lastSeg.lastIndexOf('.')
            if (dot <= 0 || dot >= lastSeg.length - 1) return ""
            val ext = lastSeg.substring(dot + 1).lowercase(Locale.ROOT)
            if (ext.length !in 2..6 || !ext.all { it in 'a'..'z' || it in '0'..'9' }) return ""
            return ".$ext"
        }

        fun formatMimeShortLabel(mime: String): String {
            val norm = normalizeMime(mime)
            return when (norm) {
                "application/vnd.android.package-archive" -> "APK"
                "application/pdf" -> "PDF"
                "application/zip", "application/x-zip-compressed" -> "ZIP"
                "application/x-rar-compressed", "application/vnd.rar" -> "RAR"
                "application/x-7z-compressed" -> "7Z"
                "application/octet-stream" -> "octet-stream"
                else -> norm
            }
        }

        fun isPureHostPattern(pattern: String): Boolean {
            val p = normalizeHostPattern(pattern)
            if (p.isEmpty() || !p.contains('.')) return false
            if (p.startsWith('.') || p.endsWith('.') || p.contains("..")) return false
            if (p.contains("://")) return false
            return p.none { it == '/' || it == '?' || it == '#' || it == ':' || it == '@' || it.isWhitespace() }
        }

        fun extractHostFromUri(dataUri: String): String {
            val trimmed = dataUri.trim()
            if (trimmed.isEmpty()) return ""
            val sep = trimmed.indexOf("://")
            if (sep <= 0) return ""
            val schemePart = trimmed.substring(0, sep)
            if (!schemePart.first().isLetter() ||
                !schemePart.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
            ) {
                return ""
            }
            val afterScheme = trimmed.substring(sep + 3)
            val authEnd = afterScheme.indexOfAny(charArrayOf('/', '\\', '?', '#'))
            val authority = if (authEnd >= 0) afterScheme.substring(0, authEnd) else afterScheme
            val at = authority.lastIndexOf('@')
            val hostPort = if (at >= 0) authority.substring(at + 1) else authority
            val host = if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close >= 0) hostPort.substring(0, close + 1) else hostPort
            } else {
                val colon = hostPort.indexOf(':')
                if (colon >= 0) hostPort.substring(0, colon) else hostPort
            }
            return host.trim().lowercase(Locale.ROOT)
        }

        fun fromJsonObject(obj: JSONObject): JumpRule? {
            val caller = obj.optString("callerPkg").trim()
            if (caller.isEmpty()) return null
            val target = obj.optString("targetPkg", ANY_PKG).trim().ifEmpty { ANY_PKG }
            val scheme = obj.optString("scheme", "").trim()
            val hostPattern = normalizeHostPattern(obj.optString("hostPattern", ""))
            val actionMatch = obj.optString("actionMatch", "").trim()
            val mimeMatch = normalizeMime(obj.optString("mimeMatch", ""))
            val targetAction = obj.optString("targetAction", "").trim()
            val action = JumpRuleAction.fromStringOrNull(obj.optString("action")) ?: return null
            val reroute = obj.optString("reroutePkg", "").trim()
            val rerouteComponent = obj.optString("rerouteComponent", "").trim()
            if (action == JumpRuleAction.REROUTE && reroute.isEmpty()) return null
            // 拒绝无任何限定条件的全局通配规则 (* -> *)，防止损坏/手改 JSON 导入后误拦全部跨应用跳转
            if (caller == ANY_PKG &&
                target == ANY_PKG &&
                scheme.isEmpty() &&
                hostPattern.isEmpty() &&
                actionMatch.isEmpty() &&
                mimeMatch.isEmpty()
            ) {
                return null
            }
            val id = obj.optString("id").trim().ifEmpty { UUID.randomUUID().toString() }
            val enabled = obj.optBoolean("enabled", true)
            return JumpRule(
                id = id,
                callerPkg = caller,
                targetPkg = target,
                scheme = scheme,
                hostPattern = hostPattern,
                actionMatch = actionMatch,
                mimeMatch = mimeMatch,
                targetAction = targetAction,
                action = action,
                reroutePkg = reroute,
                rerouteComponent = rerouteComponent,
                enabled = enabled
            )
        }

        fun findMatchingRules(
            rules: List<JumpRule>,
            callerPkg: String,
            targetPkg: String,
            scheme: String,
            dataUri: String = "",
            eventAction: String = "",
            eventMimeType: String = ""
        ): List<JumpRule> {
            val matched = ArrayList<JumpRule>()
            for (rule in rules) {
                if (rule.matches(callerPkg, targetPkg, scheme, dataUri, eventAction, eventMimeType)) {
                    matched.add(rule)
                }
            }
            if (matched.size > 1) {
                matched.sortByDescending { it.specificityScore() }
            }
            return matched
        }

        fun findMatchingRule(
            rules: List<JumpRule>,
            callerPkg: String,
            targetPkg: String,
            scheme: String,
            dataUri: String = "",
            eventAction: String = "",
            eventMimeType: String = ""
        ): JumpRule? = findMatchingRules(rules, callerPkg, targetPkg, scheme, dataUri, eventAction, eventMimeType).firstOrNull()
    }
}

enum class JumpDisposition {
    ALLOWED,
    BLOCKED,
    REROUTED,
    ASKED;

    companion object {
        fun fromString(value: String?): JumpDisposition = when (value?.uppercase(Locale.ROOT)) {
            "BLOCKED" -> BLOCKED
            "REROUTED" -> REROUTED
            "ASKED" -> ASKED
            else -> ALLOWED
        }
    }
}

data class JumpEvent(
    val id: Long,
    val timestamp: Long,
    val callerPkg: String,
    val targetPkg: String,
    val targetClass: String,
    val action: String,
    val dataUri: String,
    val scheme: String,
    val mimeType: String,
    val disposition: JumpDisposition,
    val reroutedToPkg: String = "",
    val reroutedToClass: String = "",
    val matchedRuleId: String = ""
) {
    val isWebLink: Boolean
        get() = scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)

    val isCustomScheme: Boolean
        get() = scheme.isNotEmpty() && !isWebLink &&
            !scheme.equals("content", ignoreCase = true) &&
            !scheme.equals("file", ignoreCase = true) &&
            !scheme.equals("android-app", ignoreCase = true)

    val isPickImages: Boolean
        get() = action.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true)

    val isOpenDocument: Boolean
        get() = action.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)

    val isRestrictedPicker: Boolean
        get() = isPickImages || isOpenDocument

    /** 供 UI 一键建议的域名（如 https://www.github.com/foo -> github.com）。 */
    fun suggestedDomain(): String {
        if (!isWebLink) return ""
        val host = JumpRule.extractHostFromUri(dataUri)
        if (host.isEmpty() || !host.contains('.')) return ""
        val stripped = host.removePrefix("www.")
        return if (stripped.contains('.')) stripped else host
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("id", id)
        put("ts", timestamp)
        put("caller", callerPkg)
        put("target", targetPkg)
        put("cls", targetClass)
        put("action", action)
        put("uri", dataUri)
        put("scheme", scheme)
        put("mime", mimeType)
        put("disp", disposition.name)
        if (reroutedToPkg.isNotEmpty()) put("reroute", reroutedToPkg)
        if (reroutedToClass.isNotEmpty()) put("rerouteCls", reroutedToClass)
        if (matchedRuleId.isNotEmpty()) put("ruleId", matchedRuleId)
    }

    companion object {
        fun toJsonArrayString(events: List<JumpEvent>, maxChars: Int = Int.MAX_VALUE): String {
            val sb = StringBuilder(minOf(events.size * 256, 32_768))
            sb.append('[')
            var written = 0
            for (e in events) {
                val itemJson = e.toJsonObject().toString()
                val nextLen = sb.length + (if (written > 0) 1 else 0) + itemJson.length + 1
                if (written > 0 && nextLen > maxChars) break
                if (written > 0) sb.append(',')
                sb.append(itemJson)
                written++
            }
            sb.append(']')
            return sb.toString()
        }

        fun fromJsonArrayString(json: String?): List<JumpEvent> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                val out = ArrayList<JumpEvent>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val caller = o.optString("caller")
                    val target = o.optString("target")
                    if (caller.isEmpty() || target.isEmpty()) continue
                    out.add(
                        JumpEvent(
                            id = o.optLong("id", i.toLong()),
                            timestamp = o.optLong("ts", 0L),
                            callerPkg = caller,
                            targetPkg = target,
                            targetClass = o.optString("cls", ""),
                            action = o.optString("action", ""),
                            dataUri = o.optString("uri", ""),
                            scheme = o.optString("scheme", ""),
                            mimeType = o.optString("mime", ""),
                            disposition = JumpDisposition.fromString(o.optString("disp")),
                            reroutedToPkg = o.optString("reroute", ""),
                            reroutedToClass = o.optString("rerouteCls", ""),
                            matchedRuleId = o.optString("ruleId", "")
                        )
                    )
                }
                out
            }.getOrDefault(emptyList())
        }
    }
}

/** App 进程内缓存由 system_server 推送过来的跨应用跳转事件。 */
object JumpEventCache {
    private const val CLEAR_ACK_GRACE_MS = 1_500L
    private val lock = Any()
    private var clearGeneration = 0L
    private var awaitingClearAck = false
    private var lastClearedAtMs = 0L

    @Volatile
    private var cachedEvents: List<JumpEvent> = emptyList()

    @Volatile
    private var lastSyncedAt: Long = 0L

    fun updateFromJson(json: String?, isClearAck: Boolean = false): Boolean {
        val startGen = synchronized(lock) { clearGeneration }
        val parsed = JumpEvent.fromJsonArrayString(json)
        val now = System.currentTimeMillis()
        return synchronized(lock) {
            if (!isClearAck && clearGeneration != startGen) return@synchronized false
            if (isClearAck) {
                awaitingClearAck = false
                val changed = cachedEvents != parsed
                cachedEvents = parsed
                lastSyncedAt = now
                return@synchronized changed
            }
            if (awaitingClearAck) {
                if (now - lastClearedAtMs > CLEAR_ACK_GRACE_MS) {
                    awaitingClearAck = false
                    val changed = cachedEvents != parsed
                    cachedEvents = parsed
                    lastSyncedAt = now
                    return@synchronized changed
                } else {
                    val freshOnly = parsed.filter { it.timestamp >= lastClearedAtMs }
                    if (freshOnly.isNotEmpty() || parsed.isEmpty()) {
                        val changed = cachedEvents != freshOnly
                        cachedEvents = freshOnly
                        lastSyncedAt = now
                        return@synchronized changed
                    }
                    return@synchronized false
                }
            }
            val changed = cachedEvents != parsed
            cachedEvents = parsed
            lastSyncedAt = now
            changed
        }
    }

    fun clear() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            clearGeneration++
            awaitingClearAck = true
            lastClearedAtMs = now
            cachedEvents = emptyList()
            lastSyncedAt = now
        }
    }

    fun snapshot(): List<JumpEvent> = cachedEvents

    fun lastSyncedTime(): Long = lastSyncedAt
}

/**
 * 外链安全提示中转页解包器：仅匹配明确白名单内的外链提示页（如酷安 / 知乎 / CSDN / 掘金 / 微博 / QQ），
 * 绝不盲目拆普通站点的 ?url= / ?target=，避免破坏 OAuth 登录与支付回调。
 */
object JumpLinkUnwrapper {

    data class UnwrapResult(
        val unwrappedUrl: String,
        val wrapperPackages: Set<String>
    )

    private data class WrapperRule(
        val hosts: Set<String>,
        val pathPrefixes: Set<String> = emptySet(),
        val queryParams: List<String>,
        val wrapperPackages: Set<String> = emptySet()
    )

    private const val MAX_DEPTH = 2

    private val RULES: List<WrapperRule> = listOf(
        WrapperRule(
            hosts = setOf("www.coolapk.com", "coolapk.com"),
            pathPrefixes = setOf("/link"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.coolapk.market")
        ),
        WrapperRule(
            hosts = setOf("link.zhihu.com"),
            queryParams = listOf("target"),
            wrapperPackages = setOf("com.zhihu.android")
        ),
        WrapperRule(
            hosts = setOf("link.csdn.net"),
            queryParams = listOf("target"),
            wrapperPackages = setOf("net.csdn.csdnplus")
        ),
        WrapperRule(
            hosts = setOf("link.juejin.cn"),
            queryParams = listOf("target"),
            wrapperPackages = setOf("im.juejin.android")
        ),
        WrapperRule(
            hosts = setOf("www.jianshu.com", "jianshu.com"),
            pathPrefixes = setOf("/go-wild"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.jianshu.haruki")
        ),
        WrapperRule(
            hosts = setOf("www.douban.com", "douban.com"),
            pathPrefixes = setOf("/link2"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.douban.frodo")
        ),
        WrapperRule(
            hosts = setOf("sspai.com", "www.sspai.com"),
            pathPrefixes = setOf("/link"),
            queryParams = listOf("target"),
            wrapperPackages = setOf("com.sspai.client")
        ),
        WrapperRule(
            hosts = setOf("gitee.com", "www.gitee.com"),
            pathPrefixes = setOf("/link"),
            queryParams = listOf("target")
        ),
        WrapperRule(
            hosts = setOf("weibo.cn", "m.weibo.cn"),
            pathPrefixes = setOf("/sinaurl"),
            queryParams = listOf("u", "toasturl", "url"),
            wrapperPackages = setOf("com.sina.weibo", "com.weico.international")
        ),
        WrapperRule(
            hosts = setOf("c.pc.qq.com"),
            pathPrefixes = setOf("/middlem.html", "/middleb.html", "/ios.html", "/pc.html", "/index.html"),
            queryParams = listOf("pfurl", "url"),
            wrapperPackages = setOf("com.tencent.mobileqq", "com.tencent.tim")
        ),
        WrapperRule(
            hosts = setOf("docs.qq.com"),
            pathPrefixes = setOf("/scenario/link.html"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.tencent.docs")
        ),
        WrapperRule(
            hosts = setOf("www.oschina.net", "oschina.net"),
            pathPrefixes = setOf("/action/gotolink"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("net.oschina.app")
        ),
        WrapperRule(
            hosts = setOf("afdian.com", "www.afdian.com", "afdian.net"),
            pathPrefixes = setOf("/link"),
            queryParams = listOf("target")
        ),
        WrapperRule(
            hosts = setOf("hd.nowcoder.com"),
            pathPrefixes = setOf("/link.html"),
            queryParams = listOf("target")
        ),
        WrapperRule(
            hosts = setOf("ld246.com", "link.ld246.com"),
            pathPrefixes = setOf("/forward"),
            queryParams = listOf("goto")
        ),
        WrapperRule(
            hosts = setOf("www.yuque.com", "yuque.com"),
            pathPrefixes = setOf("/r/goto"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.yuque.mobile.android.app")
        ),
        WrapperRule(
            hosts = setOf("weixin110.qq.com"),
            pathPrefixes = setOf("/cgi-bin/mmspamsupport-bin/newredirectconfirmcgi"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.tencent.mm")
        ),
        WrapperRule(
            hosts = setOf("steamcommunity.com"),
            pathPrefixes = setOf("/linkfilter"),
            queryParams = listOf("u", "url"),
            wrapperPackages = setOf("com.valvesoftware.android.steam.community")
        ),
        WrapperRule(
            hosts = setOf("www.youtube.com", "m.youtube.com"),
            pathPrefixes = setOf("/redirect"),
            queryParams = listOf("q"),
            wrapperPackages = setOf("com.google.android.youtube")
        ),
        WrapperRule(
            hosts = setOf("out.reddit.com"),
            queryParams = listOf("url"),
            wrapperPackages = setOf("com.reddit.frontpage")
        ),
        WrapperRule(
            hosts = setOf("l.facebook.com", "lm.facebook.com", "l.instagram.com"),
            pathPrefixes = setOf("/l.php"),
            queryParams = listOf("u"),
            wrapperPackages = setOf("com.facebook.katana", "com.instagram.android")
        )
    )

    private val RULES_BY_HOST: Map<String, List<WrapperRule>> by lazy {
        val map = HashMap<String, MutableList<WrapperRule>>()
        for (rule in RULES) {
            for (h in rule.hosts) {
                map.getOrPut(h) { ArrayList() }.add(rule)
            }
        }
        map
    }

    internal val KNOWN_BROWSER_WRAPPER_SCHEMES = setOf(
        "mibrowser", "ucbrowser", "qqbrowser", "quark", "baiduboxapp",
        "sogoumse", "vivobrowser", "heytapbrowser", "oppubrowser",
        "honorbrowser", "huaweibrowser", "samsunginternet"
    )

    private val STANDARD_NON_WRAPPER_SCHEMES = setOf(
        "http", "https", "content", "file", "intent", "package",
        "android-app", "market", "mailto", "tel", "sms", "smsto",
        "geo", "javascript", "data", "about", "blob"
    )

    private val PRIORITY_EMBEDDED_PARAMS = listOf(
        "web_url", "web_url_v2", "weburl", "url", "target_url", "targeturl",
        "open_url", "jump_url", "redirect_url", "dest_url",
        "load_url", "loadurl", "page_url", "pageurl", "h5_url", "h5url", "link_url",
        "pfurl", "href", "link", "target", "dest", "u"
    )

    // 明确表示目标网页的参数名才允许省略 http(s):// 协议头（如小爱识屏发出的 web_url=portal.anthropic.com），
    // 不包含过于宽泛的 target/dest/u，避免误伤普通页面标识或包名参数。
    private val BARE_WEB_URL_PARAMS = listOf(
        "web_url", "web_url_v2", "weburl", "url", "target_url", "targeturl",
        "open_url", "jump_url", "redirect_url", "dest_url",
        "load_url", "loadurl", "page_url", "pageurl", "h5_url", "h5url", "link_url",
        "pfurl", "href", "link"
    )

    private val NON_WEB_FILE_EXTENSIONS = setOf(
        "apk", "aab", "ipa", "exe", "msi", "dmg", "pkg", "deb", "rpm", "iso",
        "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "tgz",
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "rtf", "csv", "log", "ini", "cfg", "conf",
        "html", "htm", "xhtml", "mht", "mhtml", "php", "jsp", "asp", "aspx",
        "js", "mjs", "cjs", "ts", "jsx", "tsx", "css", "scss", "less", "json", "xml", "yaml", "yml", "toml",
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico", "heic", "heif", "avif", "tif", "tiff", "psd",
        "mp3", "mp4", "m4a", "m4v", "mkv", "avi", "mov", "flv", "wmv", "webm", "wav", "flac", "ogg", "aac",
        "java", "kt", "kts", "class", "dex", "jar", "aar", "so", "dll", "dylib", "c", "cpp", "h", "hpp", "swift",
        "bak", "tmp", "temp", "part", "crdownload", "bin", "dat", "db", "sqlite"
    )

    private val ANDROID_PACKAGE_PREFIXES = setOf(
        "com", "org", "net", "io", "android", "miui", "xiaomi"
    )

    private val COMMON_WEB_TLDS = setOf(
        "com", "cn", "org", "net", "edu", "gov", "co", "uk", "jp", "de", "fr", "io", "dev"
    )

    private val IGNORED_EMBEDDED_PARAMS = setOf(
        "icon", "img", "image", "pic", "cover", "thumb", "thumbnail",
        "avatar", "logo", "banner", "poster",
        "referer", "referrer", "from_url", "back_url", "back_web_url",
        "return_url", "origin_url",
        "callback", "callback_url", "redirect_uri", "notify_url",
        "cancel_url", "fail_url", "success_url", "fallback_url", "error_url",
        "schema"
    )

    private val IGNORED_EMBEDDED_SUFFIXES = arrayOf(
        "_icon", "_img", "_image", "_pic", "_logo", "_avatar", "_cover",
        "_thumb", "_callback", "_referer", "_referrer"
    )

    private fun percentDecodeUtf8(raw: String): String {
        if ('%' !in raw) return raw
        val bytes = java.io.ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val utf8 = c.toString().toByteArray(Charsets.UTF_8)
            bytes.write(utf8)
            i++
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun extractSchemePure(rawUrl: String): String {
        val colon = rawUrl.indexOf(':')
        if (colon <= 0) return ""
        val scheme = rawUrl.substring(0, colon)
        if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return ""
        return scheme.lowercase(Locale.ROOT)
    }

    private fun extractPathPure(rawUrl: String): String {
        val noQuery = rawUrl.substringBefore('?').substringBefore('#')
        val sep = noQuery.indexOf("://")
        if (sep < 0) return ""
        val slash = noQuery.indexOf('/', sep + 3)
        return if (slash >= 0) percentDecodeUtf8(noQuery.substring(slash)) else ""
    }

    private fun parseQueryParamsPure(rawUrl: String): List<Pair<String, String>> {
        val qIdx = rawUrl.indexOf('?')
        if (qIdx < 0) return emptyList()
        val endIdx = rawUrl.indexOf('#', startIndex = qIdx + 1).let { if (it < 0) rawUrl.length else it }
        if (qIdx + 1 >= endIdx) return emptyList()
        val query = rawUrl.substring(qIdx + 1, endIdx)
        val out = ArrayList<Pair<String, String>>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = percentDecodeUtf8(part.substring(0, eq))
            val v = percentDecodeUtf8(part.substring(eq + 1))
            if (k.isNotEmpty()) out.add(k to v)
        }
        return out
    }

    internal fun isCustomWrapperScheme(scheme: String?): Boolean {
        val norm = scheme?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return norm.isNotEmpty() && norm !in STANDARD_NON_WRAPPER_SCHEMES
    }

    fun extractEmbeddedWebUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val scheme = uri?.scheme?.lowercase(Locale.ROOT) ?: extractSchemePure(rawUrl)
        if (!isCustomWrapperScheme(scheme)) return null

        val paramsByLower = LinkedHashMap<String, MutableList<String>>()
        if (uri != null && uri.isHierarchical && !uri.encodedQuery.isNullOrEmpty()) {
            val paramNames = runCatching { uri.queryParameterNames }.getOrNull().orEmpty()
            for (name in paramNames) {
                val lower = name.lowercase(Locale.ROOT)
                val vals = runCatching { uri.getQueryParameters(name) }.getOrNull().orEmpty()
                if (vals.isNotEmpty()) {
                    paramsByLower.getOrPut(lower) { ArrayList() }.addAll(vals)
                }
            }
        } else if (rawUrl.contains('?')) {
            for ((k, v) in parseQueryParamsPure(rawUrl)) {
                paramsByLower.getOrPut(k.lowercase(Locale.ROOT)) { ArrayList() }.add(v)
            }
        }
        if (paramsByLower.isEmpty()) return null

        // 1. 优先按常见网页目标参数名匹配带显式 http(s):// 的完整网址
        for (preferred in PRIORITY_EMBEDDED_PARAMS) {
            val rawValues = paramsByLower[preferred] ?: continue
            for (rawValue in rawValues) {
                val extracted = validateHttpUrl(rawValue)
                if (extracted != null) return extracted
            }
        }

        // 2. 在明确网址参数（web_url/url 等）中兼容省略协议头的裸域名/路径（如小爱识屏 web_url=portal.anthropic.com）
        for (preferred in BARE_WEB_URL_PARAMS) {
            val rawValues = paramsByLower[preferred] ?: continue
            for (rawValue in rawValues) {
                val extracted = validateBareWebUrl(rawValue)
                if (extracted != null) return extracted
            }
        }

        // 3. 兜底扫描其他非忽略参数中的显式 http(s):// 网址
        for ((lowerName, rawValues) in paramsByLower) {
            if (lowerName in PRIORITY_EMBEDDED_PARAMS) continue
            if (lowerName in IGNORED_EMBEDDED_PARAMS) continue
            if (IGNORED_EMBEDDED_SUFFIXES.any { lowerName.endsWith(it) }) continue
            for (rawValue in rawValues) {
                val extracted = validateHttpUrl(rawValue)
                if (extracted != null) return extracted
            }
        }
        return null
    }

    /**
     * 若 URL 命中白名单内的公开外链中转页（host + pathPrefix 均匹配），返回该中转站域名；
     * 普通网页与未命中前缀的页面返回 null（供诊断脱敏安全保留中转站排障线索）。
     */
    internal fun matchKnownWrapperHost(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        val host = JumpRule.extractHostFromUri(trimmed).trimEnd('.')
        if (host.isEmpty()) return null
        val candidates = RULES_BY_HOST[host] ?: return null
        val rawPath = runCatching { Uri.parse(trimmed)?.path }.getOrNull() ?: extractPathPure(trimmed)
        val normalizedPath = rawPath.trimEnd('/').lowercase(Locale.ROOT)
        val matched = candidates.any { rule ->
            rule.pathPrefixes.isEmpty() || rule.pathPrefixes.any { prefix ->
                normalizedPath == prefix || normalizedPath.startsWith("$prefix/")
            }
        }
        return if (matched) host else null
    }

    fun unwrap(rawUrl: String): UnwrapResult? {
        if (rawUrl.isBlank()) return null
        var current = rawUrl
        val matchedWrapperPkgs = HashSet<String>()
        var changed = false

        repeat(MAX_DEPTH) {
            val step = unwrapOnce(current) ?: return@repeat
            if (step.first == current) return@repeat
            current = step.first
            matchedWrapperPkgs.addAll(step.second)
            changed = true
        }
        return if (changed && current != rawUrl) UnwrapResult(current, matchedWrapperPkgs) else null
    }

    private fun unwrapOnce(rawUrl: String): Pair<String, Set<String>>? {
        val lower = rawUrl.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        val host = JumpRule.extractHostFromUri(rawUrl)
        if (host.isEmpty()) return null
        val candidates = RULES_BY_HOST[host] ?: return null

        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val rawPath = uri?.path ?: extractPathPure(rawUrl)
        val normalizedPath = rawPath.trimEnd('/').lowercase(Locale.ROOT)
        val pureParams by lazy { parseQueryParamsPure(rawUrl) }

        for (rule in candidates) {
            val pathMatches = rule.pathPrefixes.isEmpty() || rule.pathPrefixes.any { prefix ->
                normalizedPath == prefix || normalizedPath.startsWith("$prefix/")
            }
            if (!pathMatches) continue

            for (param in rule.queryParams) {
                val rawParam = if (uri != null) {
                    runCatching { uri.getQueryParameter(param) }.getOrNull()
                } else {
                    pureParams.firstOrNull { it.first == param }?.second
                } ?: continue
                val extracted = validateHttpUrl(rawParam) ?: continue
                return Pair(extracted, rule.wrapperPackages)
            }
        }
        return null
    }

    private fun validateHttpUrl(rawCandidate: String): String? {
        var s = rawCandidate.trim()
        if (s.isEmpty()) return null
        val lowerOnce = s.lowercase(Locale.ROOT)
        if (lowerOnce.startsWith("http%3a") || lowerOnce.startsWith("https%3a")) {
            s = (runCatching { Uri.decode(s) }.getOrNull() ?: percentDecodeUtf8(s)).trim()
        }
        val lower = s.lowercase(Locale.ROOT)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        if (s.any { it < ' ' }) return null
        val schemeEnd = s.indexOf("://") + 3
        val authorityEnd = s.indexOfAny(charArrayOf('/', '?', '#'), startIndex = schemeEnd)
            .let { if (it < 0) s.length else it }
        val authority = s.substring(schemeEnd, authorityEnd)
        if (authority.isEmpty() || authority.any { it <= ' ' }) return null
        if (s.indexOf(' ', startIndex = authorityEnd) >= 0) {
            s = s.substring(0, authorityEnd) + s.substring(authorityEnd).replace(" ", "%20")
        }
        val host = JumpRule.extractHostFromUri(s)
        if (host.isEmpty() || !host.contains('.')) return null
        return s
    }

    /**
     * 严格校验并补全省略协议头的网页地址（支持 protocol-relative `//host/...`、裸域名/路径 `portal.anthropic.com/docs` 与 IPv4），
     * 过滤其他协议、邮箱、相对路径、常见文件后缀与 Android 包名，避免误把普通参数当网页改道。
     */
    private fun validateBareWebUrl(rawCandidate: String): String? {
        var s = rawCandidate.trim()
        if (s.isEmpty() || s.any { it < ' ' }) return null

        if ('/' !in s && '?' !in s && '#' !in s) {
            val lowerRaw = s.lowercase(Locale.ROOT)
            if (lowerRaw.startsWith("%2f%2f") || "%2f" in lowerRaw || "%3f" in lowerRaw || "%3a" in lowerRaw) {
                s = (runCatching { Uri.decode(s) }.getOrNull() ?: percentDecodeUtf8(s)).trim()
                if (s.isEmpty() || s.any { it < ' ' }) return null
            }
        }

        val lower = s.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return validateHttpUrl(s)
        }
        if (s.startsWith("//")) {
            return validateHttpUrl("https:$s")
        }
        if (s.startsWith('/') || s.startsWith('.') || s.startsWith('?') || s.startsWith('#')) return null

        val firstSep = s.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) s.length else it }
        val authority = s.substring(0, firstSep)
        if (authority.isEmpty() || '@' in authority || authority.any { it <= ' ' }) return null

        val colonIdx = authority.indexOf(':')
        val hostRaw = if (colonIdx >= 0) {
            if (authority.indexOf(':', startIndex = colonIdx + 1) >= 0) return null
            val portStr = authority.substring(colonIdx + 1)
            val port = portStr.toIntOrNull()
            if (port == null || port !in 1..65535 || !portStr.all { it.isDigit() }) return null
            authority.substring(0, colonIdx)
        } else {
            authority
        }

        val host = hostRaw.lowercase(Locale.ROOT)
        if (host.isEmpty() || !host.contains('.') || host.startsWith('.') || host.endsWith('.') || ".." in host) {
            return null
        }

        val labels = host.split('.')
        if (labels.size < 2) return null

        val isIpv4 = labels.size == 4 && labels[0] != "0" && labels.all { part ->
            part.isNotEmpty() &&
                part.length <= 3 &&
                (part.length == 1 || !part.startsWith('0')) &&
                part.all { it.isDigit() } &&
                (part.toIntOrNull() ?: 256) in 0..255
        }
        if (isIpv4) {
            return validateHttpUrl("http://$s")
        }

        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (!label.first().isLetterOrDigit() || !label.last().isLetterOrDigit()) return null
            if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return null
        }

        val tld = labels.last()
        val isPunycodeTld = tld.startsWith("xn--") && tld.length in 6..63 &&
            tld.substring(4).all { it in 'a'..'z' || it in '0'..'9' }
        val isAlphaTld = tld.length in 2..24 && tld.all { it in 'a'..'z' }
        if (!isAlphaTld && !isPunycodeTld) return null
        if (tld in NON_WEB_FILE_EXTENSIONS) return null
        if (labels.size >= 3 && labels[0] in ANDROID_PACKAGE_PREFIXES && tld !in COMMON_WEB_TLDS) {
            return null
        }

        return validateHttpUrl("https://$s")
    }
}

/**
 * 拆壳工具：安全提取被 Intent.createChooser (ACTION_CHOOSER) 包裹的「打开/查看/安装/编辑/系统选图与文件选择器」类内层 Intent。
 */
internal object JumpChooserUnwrapper {
    private val UNWRAPPABLE_INNER_ACTIONS = setOf(
        Intent.ACTION_VIEW,
        JumpRule.ACTION_INSTALL_PACKAGE,
        Intent.ACTION_EDIT,
        JumpRule.ACTION_PICK_IMAGES,
        JumpRule.ACTION_OPEN_DOCUMENT
    )

    private const val PROPAGATED_OUTER_FLAGS =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION or
            Intent.FLAG_ACTIVITY_NEW_TASK

    fun unwrapViewChooserIntent(outerChooser: Intent): Intent? {
        if (outerChooser.action != Intent.ACTION_CHOOSER) return null
        val rawInner = runCatching {
            @Suppress("DEPRECATION")
            outerChooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        }.getOrNull() ?: return null
        val innerAction = rawInner.action.orEmpty()
        if (innerAction !in UNWRAPPABLE_INNER_ACTIONS) return null
        val isRestrictedPicker = innerAction.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) ||
            innerAction.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)

        val unwrapped = Intent(rawInner)
        val outerFlags = outerChooser.flags and PROPAGATED_OUTER_FLAGS
        if (outerFlags != 0) {
            unwrapped.addFlags(outerFlags)
        }
        val outerClip = outerChooser.clipData
        if (unwrapped.clipData == null && outerClip != null) {
            unwrapped.clipData = outerClip
        }

        val effectiveClip = unwrapped.clipData ?: outerClip
        val clipUri = runCatching {
            effectiveClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        }.getOrNull()
        val clipMime = runCatching {
            val desc = effectiveClip?.description
            if (desc != null && desc.mimeTypeCount > 0) {
                desc.getMimeType(0)?.takeIf { it.isNotBlank() && it != "*/*" }
            } else {
                null
            }
        }.getOrNull()

        val normInnerMime = JumpRule.normalizeMime(unwrapped.type.orEmpty())
        val normClipMime = JumpRule.normalizeMime(clipMime.orEmpty())
        val isInnerGeneric = normInnerMime.isEmpty() ||
            normInnerMime == "*/*" ||
            normInnerMime == "application/octet-stream"
        val isClipSpecific = normClipMime.isNotEmpty() &&
            normClipMime != "*/*" &&
            normClipMime != "application/octet-stream"
        var preferredMime = when {
            isInnerGeneric && isClipSpecific -> clipMime
            normInnerMime.isEmpty() -> clipMime
            else -> unwrapped.type
        }

        val effectiveDataUri = unwrapped.data ?: clipUri
        if (preferredMime.isNullOrBlank() && effectiveDataUri != null) {
            val dataScheme = effectiveDataUri.scheme
            if (dataScheme.equals("content", ignoreCase = true) || dataScheme.equals("file", ignoreCase = true)) {
                val ext = JumpRule.extractFileExtensionKeyword(effectiveDataUri.toString()).removePrefix(".")
                if (ext.isNotEmpty()) {
                    preferredMime = runCatching {
                        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                }
            }
        }

        if (unwrapped.data == null && clipUri != null) {
            if (!preferredMime.isNullOrBlank()) {
                unwrapped.setDataAndType(clipUri, preferredMime)
            } else {
                unwrapped.data = clipUri
            }
        } else if (!preferredMime.isNullOrBlank() && preferredMime != unwrapped.type) {
            unwrapped.setDataAndType(unwrapped.data, preferredMime)
        }

        if (!isRestrictedPicker && unwrapped.data == null && unwrapped.type.isNullOrBlank()) return null
        return unwrapped
    }
}
