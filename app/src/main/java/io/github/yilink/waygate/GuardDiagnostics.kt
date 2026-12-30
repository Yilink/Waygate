package io.github.yilink.waygate

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * system_server 侧仅记录真实异常/降级/失败路径的 32 条环形缓冲：
 * - 正常跳转路径零调用、零分配；
 * - 连续相同错误自动合并计数 (xN)，防止单点异常冲掉开机初始化诊断；
 * - 永不落盘、永不写入原始 dataUri 或隐私路径。
 */
internal class GuardDiagErrorBuffer(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    companion object {
        const val DEFAULT_MAX_ENTRIES = 32
        const val MAX_DETAIL_CHARS = 160
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    }

    private data class Entry(
        val key: String,
        val lastTime: String,
        val count: Int
    ) {
        fun format(): String = if (count > 1) "[$lastTime] $key (x$count)" else "[$lastTime] $key"
    }

    private val lock = Any()
    private val entries = ArrayDeque<Entry>(maxEntries)

    fun record(tag: String, detail: String, nowMs: Long = System.currentTimeMillis()) {
        val cleanTag = GuardDiagnostics.sanitizeSingleLine(tag, maxLen = 40).ifEmpty { "ERR" }
        val cleanDetail = GuardDiagnostics.sanitizeDiagText(detail, maxLen = MAX_DETAIL_CHARS)
        val key = if (cleanDetail.isNotEmpty()) "$cleanTag: $cleanDetail" else cleanTag
        val time = runCatching {
            Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalTime().format(TIME_FMT)
        }.getOrDefault("--:--:--")

        synchronized(lock) {
            val last = entries.lastOrNull()
            if (last != null && last.key == key) {
                entries.removeLast()
                entries.addLast(last.copy(lastTime = time, count = last.count + 1))
                return
            }
            while (entries.size >= maxEntries) {
                entries.removeFirst()
            }
            entries.addLast(Entry(key = key, lastTime = time, count = 1))
        }
    }

    fun snapshot(): List<String> = synchronized(lock) {
        entries.map { it.format() }
    }

    fun toJsonArrayString(): String {
        val list = snapshot()
        val arr = JSONArray()
        for (line in list) arr.put(line)
        return arr.toString()
    }
}

/** App 进程内存缓存由 system_server 顺路回传的最近异常/降级摘要（最多 32 条）。 */
object GuardDiagCache {
    @Volatile
    private var cachedErrors: List<String> = emptyList()

    fun updateFromJson(json: String?) {
        val parsed = parseJsonArray(json) ?: return
        cachedErrors = parsed
    }

    fun clear() {
        cachedErrors = emptyList()
    }

    fun snapshot(): List<String> = cachedErrors

    internal fun parseJsonArray(json: String?): List<String>? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val arr = JSONArray(json)
            val limit = arr.length().coerceAtMost(GuardDiagErrorBuffer.DEFAULT_MAX_ENTRIES)
            val out = ArrayList<String>(limit)
            for (i in 0 until arr.length()) {
                if (out.size >= GuardDiagErrorBuffer.DEFAULT_MAX_ENTRIES) break
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) out.add(item.take(240))
            }
            out
        }.getOrNull()
    }
}

internal data class SystemComponentProbe(
    val defaultHome: String,
    val hasIntentResolver: Boolean,
    val defaultApkInstaller: String,
    val defaultImagePicker: String,
    val defaultFilePicker: String
)

internal data class GuardDiagSnapshot(
    val versionName: String,
    val versionCode: Int,
    val packageName: String,
    val manufacturer: String,
    val brand: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val buildDisplay: String,
    val securityPatch: String,
    val locale: String,
    val capabilities: HookCapabilities,
    val probe: SystemComponentProbe,
    val config: GuardConfig,
    val recentEvents: List<JumpEvent>,
    val hookErrors: List<String>,
    val generatedAtMs: Long = System.currentTimeMillis()
)

/**
 * 按需生成已脱敏诊断报告（点击「复制诊断信息」时才即时采集，日常零开销）：
 * - 严格脱敏普通网页域名（仅保留白名单内已知公开外链中转页域名）、路径/查询参数/凭据/IP 地址、content/file 路径与文件名、深链参数、电话、邮箱及异常原始消息；
 * - 汇总版本、机型/ROM、4 项 Hook 状态、跨 ROM 关键系统组件探测、规则分类计数、最近 10 条脱敏事件与 system_server 异常摘要。
 */
internal object GuardDiagnostics {
    const val MAX_REPORT_EVENTS = 10
    private val DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SCHEME_REGEX = Regex("^[a-z][a-z0-9+.-]{0,31}$")
    private val MIME_CORE_REGEX = Regex("^(\\*|[a-z0-9!#$&^_.+-]+)/(\\*|[a-z0-9!#$&^_.+-]+)$")
    private val HIERARCHICAL_URI_REGEX = Regex("""\b([a-zA-Z][a-zA-Z0-9+.-]{1,31})://[^\s"'<>)\]]+""")
    private val OPAQUE_SENSITIVE_URI_REGEX = Regex(
        """\b(mailto|tel|sms|smsto|data|javascript|file|content):(?!//)[^\s"'<>)\]]+""",
        RegexOption.IGNORE_CASE
    )
    private val LOCAL_PATH_REGEX = Regex(
        """(?<![A-Za-z0-9_.-])/(?:storage|sdcard|data|mnt|proc|cache|Users|home)/[^\s"'<>)\]]+"""
    )
    private val EMAIL_REGEX = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val IPV4_WITH_OPT_PORT_REGEX = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?::\d{1,5})?\b""")
    private val IPV6_BRACKET_REGEX = Regex(
        """\[(?:[0-9a-fA-F:.]*::[0-9a-fA-F:.]*|(?:[0-9a-fA-F]{1,4}:){3,7}[0-9a-fA-F]{1,4})(?:%[^\]\s]+)?\](?::\d{1,5})?"""
    )

    fun collectSnapshot(
        context: Context,
        config: GuardConfig,
        events: List<JumpEvent>,
        hookErrors: List<String> = GuardDiagCache.snapshot()
    ): GuardDiagSnapshot = GuardDiagSnapshot(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        packageName = ModuleConstants.MODULE_PACKAGE,
        manufacturer = Build.MANUFACTURER.orEmpty(),
        brand = Build.BRAND.orEmpty(),
        model = Build.MODEL.orEmpty(),
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
        buildDisplay = Build.DISPLAY.orEmpty(),
        securityPatch = Build.VERSION.SECURITY_PATCH.orEmpty(),
        locale = Locale.getDefault().toString(),
        capabilities = GuardStore.getHookCapabilities(context),
        probe = probeSystemComponents(context),
        config = config,
        recentEvents = events,
        hookErrors = hookErrors
    )

    fun collectAndBuildReport(
        context: Context,
        config: GuardConfig,
        events: List<JumpEvent>,
        hookErrors: List<String> = GuardDiagCache.snapshot(),
        includeRecentEvents: Boolean = true
    ): String = formatReport(
        snapshot = collectSnapshot(context, config, events, hookErrors),
        includeRecentEvents = includeRecentEvents
    )

    @Suppress("DEPRECATION")
    fun probeSystemComponents(context: Context): SystemComponentProbe {
        val pm = context.packageManager
        fun resolveDefaultPkg(intent: Intent): String = runCatching {
            val ri = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            ri?.activityInfo?.packageName?.takeIf { it.isNotBlank() } ?: "none"
        }.getOrDefault("error")

        val defaultHome = resolveDefaultPkg(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        )
        val hasIntentResolver = runCatching {
            pm.getPackageInfo("com.android.intentresolver", 0)
            true
        }.getOrDefault(false)
        val defaultApkInstaller = resolveDefaultPkg(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(ModuleConstants.DUMMY_APK_URI), JumpRule.APK_MIME)
            }
        )
        val defaultImagePicker = resolveDefaultPkg(
            Intent(JumpRule.ACTION_PICK_IMAGES).apply { type = "image/*" }
        )
        val defaultFilePicker = resolveDefaultPkg(
            Intent(JumpRule.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
        )
        return SystemComponentProbe(
            defaultHome = defaultHome,
            hasIntentResolver = hasIntentResolver,
            defaultApkInstaller = defaultApkInstaller,
            defaultImagePicker = defaultImagePicker,
            defaultFilePicker = defaultFilePicker
        )
    }

    private fun isIpv4NumericPart(part: String): Boolean {
        if (part.isEmpty()) return false
        if (part.startsWith("0x")) {
            val hex = part.substring(2)
            return hex.isNotEmpty() && hex.length <= 8 && hex.all { it in '0'..'9' || it in 'a'..'f' }
        }
        return part.length <= 10 && part.all { it in '0'..'9' }
    }

    internal fun isIpLiteral(rawHost: String): Boolean {
        val host = rawHost.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (host.isEmpty()) return false
        // IPv6（含正常 [::1]、带 zone id、未闭合方括号或裸冒号形式）
        if (host.startsWith('[') || host.endsWith(']') || ':' in host) return true
        // IPv4（含标准四段、尾点、简写 127.1、单整数、八进制与十六进制写法）
        val parts = host.split('.')
        if (parts.isEmpty() || parts.size > 4) return false
        return parts.all { isIpv4NumericPart(it) }
    }

    internal fun sanitizeSingleLine(raw: String, maxLen: Int = 160): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(minOf(raw.length, maxLen + 16))
        for (c in raw) {
            sb.append(if (c < ' ' || c == '\u007F') ' ' else c)
        }
        return sb.toString().replace(WHITESPACE_REGEX, " ").trim().take(maxLen)
    }

    /**
     * 对任意诊断自由文本（如错误缓冲/异常符号）做兜底脱敏，剔除换行/控制字符、URI、本地路径、IP 与邮箱。
     */
    internal fun sanitizeDiagText(raw: String, maxLen: Int = 240): String {
        val cleaned = sanitizeSingleLine(raw, maxLen = maxOf(maxLen * 2, 512))
        if (cleaned.isEmpty()) return ""
        var out = HIERARCHICAL_URI_REGEX.replace(cleaned) { m ->
            "${m.groupValues[1].lowercase(Locale.ROOT)}://<redacted>"
        }
        out = OPAQUE_SENSITIVE_URI_REGEX.replace(out) { m ->
            "${m.groupValues[1].lowercase(Locale.ROOT)}:<redacted>"
        }
        out = LOCAL_PATH_REGEX.replace(out, "<path>")
        out = EMAIL_REGEX.replace(out, "<email>")
        out = IPV6_BRACKET_REGEX.replace(out, "<ip>")
        out = IPV4_WITH_OPT_PORT_REGEX.replace(out) { m ->
            val validOctets = (1..4).all { idx -> (m.groupValues[idx].toIntOrNull() ?: 256) in 0..255 }
            if (validOctets) "<ip>" else m.value
        }
        return out.replace(WHITESPACE_REGEX, " ").trim().take(maxLen)
    }

    private fun isReflectiveLookupError(err: Throwable): Boolean =
        err is ClassNotFoundException ||
            err is NoSuchFieldException ||
            err is NoSuchMethodException ||
            err is NoClassDefFoundError

    /**
     * 格式化 system_server 异常摘要：
     * - 运行期默认永不输出原始 err.message（避免 Android SecurityException / FileUriExposedException 内嵌用户路径或 URI）；
     * - 始终保留异常类名与首个 Waygate / 顶层栈帧，便于定位具体兼容位置；
     * - 仅在开机挂接阶段遇到反射符号缺失类异常时，附带经脱敏的缺失符号名。
     */
    fun formatThrowableSummary(err: Throwable, includeReflectiveSymbol: Boolean = false): String {
        val errName = sanitizeSingleLine(err.javaClass.simpleName, 64).ifEmpty { "Throwable" }
        val causeName = err.cause
            ?.takeIf { it !== err }
            ?.javaClass
            ?.simpleName
            ?.let { sanitizeSingleLine(it, 64) }
            ?.takeIf { it.isNotEmpty() && it != errName }
        val frames = runCatching { err.stackTrace }.getOrNull().orEmpty()
        val moduleFrame = frames.firstOrNull { it.className.startsWith("${ModuleConstants.MODULE_PACKAGE}.") }
        val topFrame = frames.firstOrNull()

        fun formatFrame(el: StackTraceElement): String {
            val simpleClass = sanitizeSingleLine(el.className.substringAfterLast('.'), 48)
            val method = sanitizeSingleLine(el.methodName, 48)
            return if (el.lineNumber > 0) "$simpleClass.$method:${el.lineNumber}" else "$simpleClass.$method"
        }

        val parts = ArrayList<String>(4)
        val head = if (includeReflectiveSymbol && isReflectiveLookupError(err)) {
            val sym = sanitizeDiagText(err.message.orEmpty(), maxLen = 72)
            if (sym.isNotEmpty()) "$errName($sym)" else errName
        } else {
            errName
        }
        parts.add(head)
        if (moduleFrame != null) {
            parts.add("@ ${formatFrame(moduleFrame)}")
        }
        if (topFrame != null && topFrame != moduleFrame) {
            parts.add("(top=${formatFrame(topFrame)})")
        }
        if (causeName != null) {
            parts.add("cause=$causeName")
        }
        return parts.joinToString(" ").take(GuardDiagErrorBuffer.MAX_DETAIL_CHARS)
    }

    internal fun sanitizeScheme(rawScheme: String): String {
        val trimmed = rawScheme.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return ""
        return if (SCHEME_REGEX.matches(trimmed)) trimmed else ""
    }

    internal fun sanitizeMime(rawMime: String): String {
        val core = rawMime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (core.isEmpty()) return ""
        return if (MIME_CORE_REGEX.matches(core)) core.take(80) else "<redacted>"
    }

    /**
     * 严格脱敏 URI（面向公开 GitHub Issue）：
     * - http/https：
     *   1) 仅当命中 Waygate 白名单公开外链中转页（host + pathPrefix）时保留该中转站域名，其余所有域名（含公网、内网、单标签、子域名）统一隐藏为 <redacted>；
     *   2) IP 字面量（IPv4/IPv6/非标准与畸形写法）统一替换为 <ip>；
     *   3) 始终剔除 user:pass@、端口、路径（含反斜杠）、query、fragment 与控制字符；
     * - content/file/自定义协议/tel/mailto：仅保留合法协议名 + <redacted>，绝不泄露文件名、token、号码或邮箱。
     */
    fun sanitizeUri(rawUri: String, eventScheme: String = ""): String {
        val trimmed = rawUri.trim()
        val uriScheme = run {
            val colon = trimmed.indexOf(':')
            if (colon > 0) sanitizeScheme(trimmed.substring(0, colon)) else ""
        }
        val explicitScheme = sanitizeScheme(eventScheme)
        val detectedScheme = when {
            uriScheme.isNotEmpty() -> uriScheme
            explicitScheme.isNotEmpty() -> explicitScheme
            else -> ""
        }
        if (trimmed.isEmpty()) {
            return if (detectedScheme.isNotEmpty()) "$detectedScheme://<redacted>" else ""
        }
        val isHttpLike = (detectedScheme == "http" || detectedScheme == "https") &&
            (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true))
        if (isHttpLike) {
            val host = JumpRule.extractHostFromUri(trimmed)
            if (host.isEmpty()) return "$detectedScheme://<redacted>"
            val rest = trimmed.substring(trimmed.indexOf("://") + 3)
            val idx = rest.indexOfAny(charArrayOf('/', '\\', '?', '#'))
            val afterAuth = if (idx >= 0) rest.substring(idx) else ""
            val hasExtra = afterAuth.isNotEmpty() && afterAuth != "/"

            if (isIpLiteral(host)) {
                return if (hasExtra) "$detectedScheme://<ip>/<redacted>" else "$detectedScheme://<ip>"
            }
            val knownWrapperHost = JumpLinkUnwrapper.matchKnownWrapperHost(trimmed)
            if (knownWrapperHost != null) {
                return if (hasExtra) "$detectedScheme://$knownWrapperHost/<redacted>" else "$detectedScheme://$knownWrapperHost"
            }
            return "$detectedScheme://<redacted>"
        }
        if (detectedScheme.isNotEmpty()) {
            val hasAuthoritySep = trimmed.startsWith("$detectedScheme://", ignoreCase = true)
            return if (hasAuthoritySep) "$detectedScheme://<redacted>" else "$detectedScheme:<redacted>"
        }
        return "<redacted>"
    }

    fun formatReport(
        snapshot: GuardDiagSnapshot,
        includeRecentEvents: Boolean = true
    ): String {
        val zone = ZoneId.systemDefault()
        val generatedAt = runCatching {
            Instant.ofEpochMilli(snapshot.generatedAtMs).atZone(zone).format(DATE_TIME_FMT)
        }.getOrDefault("unknown")

        val rules = snapshot.config.jumpRules
        val enabledCount = rules.count { it.enabled }
        val categoryCounts = rules.groupingBy { JumpRuleClassifier.classify(it) }.eachCount()
        val categorySummary = JumpRuleCategory.entries.joinToString(", ") { cat ->
            "${cat.name}=${categoryCounts[cat] ?: 0}"
        }

        val caps = snapshot.capabilities
        val probe = snapshot.probe
        val cfg = snapshot.config

        return buildString {
            appendLine("=== Waygate Diagnostics ===")
            appendLine("Generated : $generatedAt")
            appendLine("App       : ${sanitizeSingleLine(snapshot.versionName, 40)} (${snapshot.versionCode}) [${sanitizeSingleLine(snapshot.packageName, 80)}]")
            appendLine("Device    : ${sanitizeSingleLine(snapshot.manufacturer, 64)} / ${sanitizeSingleLine(snapshot.brand, 64)} / ${sanitizeSingleLine(snapshot.model, 64)}")
            appendLine("Android   : ${sanitizeSingleLine(snapshot.androidRelease, 32)} (API ${snapshot.sdkInt}) | Patch: ${sanitizeSingleLine(snapshot.securityPatch, 32).ifEmpty { "unknown" }} | Locale: ${sanitizeSingleLine(snapshot.locale, 32)}")
            appendLine("Build     : ${sanitizeSingleLine(snapshot.buildDisplay, 96).ifEmpty { "unknown" }}")
            appendLine()
            appendLine("[Hooks]")
            appendLine("activeSinceBoot       : ${caps.activeSinceBoot}")
            appendLine("resolveActivityHooked : ${caps.resolveActivityHooked}")
            appendLine("executeRequestHooked  : ${caps.executeRequestHooked}")
            appendLine("queryActivitiesHooked : ${caps.queryActivitiesHooked}")
            appendLine()
            appendLine("[System Environment]")
            appendLine("defaultHome         : ${sanitizeDiagText(probe.defaultHome, 96)}")
            appendLine("intentResolverPkg   : ${if (probe.hasIntentResolver) "installed" else "absent"}")
            appendLine("defaultApkInstaller : ${sanitizeDiagText(probe.defaultApkInstaller, 96)}")
            appendLine("defaultImagePicker  : ${sanitizeDiagText(probe.defaultImagePicker, 96)}")
            appendLine("defaultFilePicker   : ${sanitizeDiagText(probe.defaultFilePicker, 96)}")
            appendLine()
            appendLine("[Config]")
            appendLine("guard=${cfg.jumpGuardEnabled}, monitor=${cfg.jumpMonitorEnabled}, unwrap=${cfg.jumpUnwrapLinks}, toast=${cfg.jumpBlockToast}, debug=${cfg.debugLogging}")
            appendLine("rules : total=${rules.size}, enabled=$enabledCount ($categorySummary)")
            appendLine()
            appendLine("[Recent Events (sanitized, max $MAX_REPORT_EVENTS)]")
            if (!includeRecentEvents) {
                appendLine("omitted by user")
            } else {
                val eventsToPrint = snapshot.recentEvents.take(MAX_REPORT_EVENTS)
                if (eventsToPrint.isEmpty()) {
                    appendLine("none")
                } else {
                    for (ev in eventsToPrint) {
                        val time = if (ev.timestamp > 0L) {
                            runCatching {
                                Instant.ofEpochMilli(ev.timestamp).atZone(zone).toLocalTime().format(TIME_FMT)
                            }.getOrDefault("--:--:--")
                        } else {
                            "--:--:--"
                        }
                        val callerPkg = sanitizeDiagText(ev.callerPkg, 96).ifEmpty { "-" }
                        val targetPkg = sanitizeDiagText(ev.targetPkg, 96).ifEmpty { "-" }
                        val actionShort = sanitizeDiagText(ev.action.substringAfterLast('.'), 64).ifEmpty { "-" }
                        val scheme = when {
                            ev.scheme.isBlank() -> "-"
                            else -> sanitizeScheme(ev.scheme).ifEmpty { "<redacted>" }
                        }
                        val mime = sanitizeMime(ev.mimeType).ifEmpty { "-" }
                        val disp = if (ev.reroutedToPkg.isNotEmpty()) {
                            "${ev.disposition.name} => ${sanitizeDiagText(ev.reroutedToPkg, 96)}"
                        } else {
                            ev.disposition.name
                        }
                        val safeUri = sanitizeUri(ev.dataUri, ev.scheme).ifEmpty { "-" }
                        appendLine("- $time | $callerPkg -> $targetPkg | $actionShort | $scheme | $mime | $disp | $safeUri")
                    }
                }
            }
            appendLine()
            appendLine("[System Server Errors (max ${GuardDiagErrorBuffer.DEFAULT_MAX_ENTRIES})]")
            val safeErrors = snapshot.hookErrors
                .take(GuardDiagErrorBuffer.DEFAULT_MAX_ENTRIES)
                .map { sanitizeDiagText(it, maxLen = 240) }
                .filter { it.isNotEmpty() }
            if (safeErrors.isEmpty()) {
                appendLine("none")
            } else {
                for (safeLine in safeErrors) {
                    appendLine("- $safeLine")
                }
            }
            if (!caps.activeSinceBoot || !caps.resolveActivityHooked || !caps.executeRequestHooked) {
                appendLine()
                appendLine("[Note]")
                appendLine("One or more core hooks are inactive/unavailable. Please also attach LSPosed Manager logs when reporting.")
            }
        }.trimEnd()
    }
}
