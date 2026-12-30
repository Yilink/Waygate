package io.github.yilink.waygate

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.materialswitch.MaterialSwitch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal data class AppVisualMeta(
    val label: String,
    val icon: Drawable?,
    val isSystem: Boolean = false
)

internal data class LauncherAppEntry(
    val pkg: String,
    val label: String
)

internal class AppMetaCache(private val context: Context) {
    private val pm = context.packageManager
    private val labelCache = ConcurrentHashMap<String, String>()
    private val systemFlagCache = ConcurrentHashMap<String, Boolean>()
    private val iconCache = ConcurrentHashMap<String, Drawable>()
    private val compLabelCache = ConcurrentHashMap<String, String>()
    private val compIconCache = ConcurrentHashMap<String, Drawable>()
    @Volatile
    private var launchableAppsCache: List<LauncherAppEntry>? = null

    private val fallbackIcon: Drawable? by lazy {
        ContextCompat.getDrawable(context, R.drawable.ic_jump_guard)?.mutate()?.apply {
            setTint(context.md3OnSurfaceVariant())
        }
    }
    private val chooserIcon: Drawable? by lazy {
        ContextCompat.getDrawable(context, R.drawable.ic_open_with)?.mutate()?.apply {
            setTint(context.md3Primary())
        }
    }

    companion object {
        internal val bgExecutor: ExecutorService = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "waygate-meta-loader").apply { isDaemon = true }
        }
        internal val mainHandler = Handler(Looper.getMainLooper())
    }

    private fun fallbackLabel(pkg: String): String = when (pkg) {
        JumpRule.ANY_PKG -> context.getString(R.string.jump_rule_any_app)
        JumpRule.REROUTE_CHOOSER -> context.getString(R.string.jump_reroute_chooser_label)
        "android" -> "Android"
        else -> pkg.substringAfterLast('.').ifBlank { pkg }
    }

    fun getLabel(pkg: String): String {
        if (pkg == JumpRule.ANY_PKG || pkg == JumpRule.REROUTE_CHOOSER) return fallbackLabel(pkg)
        labelCache[pkg]?.let { return it }
        val resolved = runCatching {
            val ai = pm.getApplicationInfo(pkg, 0)
            systemFlagCache[pkg] = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            pm.getApplicationLabel(ai).toString().ifBlank { pkg }
        }.getOrElse { fallbackLabel(pkg) }
        labelCache[pkg] = resolved
        return resolved
    }

    /** 复用 ResolveInfo 已自带的 ApplicationInfo 解析名称与系统标记，避免额外 getApplicationInfo IPC 与图标解码。 */
    fun getLabelFromAppInfo(pkg: String, appInfo: ApplicationInfo?): String {
        if (pkg == JumpRule.ANY_PKG || pkg == JumpRule.REROUTE_CHOOSER) return fallbackLabel(pkg)
        if (appInfo != null && !systemFlagCache.containsKey(pkg)) {
            systemFlagCache[pkg] = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        }
        labelCache[pkg]?.let { return it }
        val resolved = if (appInfo != null) {
            runCatching { pm.getApplicationLabel(appInfo).toString().ifBlank { pkg } }
                .getOrElse { fallbackLabel(pkg) }
        } else {
            getLabel(pkg)
        }
        labelCache[pkg] = resolved
        return resolved
    }

    fun isSystemApp(pkg: String): Boolean {
        systemFlagCache[pkg]?.let { return it }
        val sys = runCatching {
            (pm.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM) != 0
        }.getOrDefault(false)
        systemFlagCache[pkg] = sys
        return sys
    }

    fun getCachedIcon(pkg: String): Drawable? = when (pkg) {
        JumpRule.ANY_PKG -> fallbackIcon
        JumpRule.REROUTE_CHOOSER -> chooserIcon
        else -> iconCache[pkg]
    }

    fun loadIconAsync(pkg: String, onLoaded: (Drawable?) -> Unit) {
        getCachedIcon(pkg)?.let { cached ->
            onLoaded(cached)
            return
        }
        bgExecutor.execute {
            val icon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull() ?: fallbackIcon
            if (icon != null) iconCache[pkg] = icon
            mainHandler.post { onLoaded(icon) }
        }
    }

    fun getCachedComponentIcon(pkg: String, cls: String): Drawable? {
        if (cls.isEmpty()) return getCachedIcon(pkg)
        return compIconCache["$pkg/$cls"] ?: getCachedIcon(pkg)
    }

    fun loadComponentIconAsync(pkg: String, cls: String, onLoaded: (Drawable?) -> Unit) {
        if (cls.isEmpty()) {
            loadIconAsync(pkg, onLoaded)
            return
        }
        val key = "$pkg/$cls"
        compIconCache[key]?.let { cached ->
            onLoaded(cached)
            return
        }
        bgExecutor.execute {
            val icon = runCatching { pm.getActivityIcon(ComponentName(pkg, cls)) }.getOrNull()
                ?: iconCache[pkg]
                ?: runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                ?: fallbackIcon
            if (icon != null) {
                compIconCache[key] = icon
                iconCache.putIfAbsent(pkg, icon)
            }
            mainHandler.post { onLoaded(icon) }
        }
    }

    fun getCachedLaunchableApps(): List<LauncherAppEntry>? = launchableAppsCache

    fun warmUpLauncherAppsAsync() {
        if (launchableAppsCache != null) return
        bgExecutor.execute {
            runCatching { queryLaunchableAppsSync() }
        }
    }

    fun loadLaunchableAppsAsync(onLoaded: (List<LauncherAppEntry>) -> Unit) {
        launchableAppsCache?.let { cached ->
            onLoaded(cached)
            return
        }
        bgExecutor.execute {
            val list = runCatching { queryLaunchableAppsSync() }.getOrDefault(emptyList())
            mainHandler.post { onLoaded(list) }
        }
    }

    private fun queryLaunchableAppsSync(): List<LauncherAppEntry> {
        launchableAppsCache?.let { return it }
        val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val seen = HashSet<String>()
        val entries = ArrayList<LauncherAppEntry>()
        for (ri in pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName.orEmpty()
            if (pkg.isEmpty() || pkg == "android" || pkg == "com.android.intentresolver") continue
            if (!seen.add(pkg)) continue
            val label = getLabelFromAppInfo(pkg, ai.applicationInfo)
            entries.add(LauncherAppEntry(pkg, label))
        }
        val sorted = entries.sortedBy { it.label.lowercase(Locale.getDefault()) }
        launchableAppsCache = sorted
        return sorted
    }

    fun get(pkg: String): AppVisualMeta {
        if (pkg == JumpRule.ANY_PKG) {
            return AppVisualMeta(context.getString(R.string.jump_rule_any_app), fallbackIcon, isSystem = false)
        }
        if (pkg == JumpRule.REROUTE_CHOOSER) {
            return AppVisualMeta(context.getString(R.string.jump_reroute_chooser_label), chooserIcon, isSystem = false)
        }
        val cachedLabel = labelCache[pkg]
        val cachedIcon = iconCache[pkg]
        val cachedSys = systemFlagCache[pkg]
        if (cachedLabel != null && cachedIcon != null && cachedSys != null) {
            return AppVisualMeta(cachedLabel, cachedIcon, cachedSys)
        }
        val meta = runCatching {
            val ai = pm.getApplicationInfo(pkg, 0)
            val label = cachedLabel ?: pm.getApplicationLabel(ai).toString().ifBlank { pkg }
            val icon = cachedIcon ?: runCatching { pm.getApplicationIcon(ai) }.getOrNull() ?: fallbackIcon
            val isSys = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            labelCache[pkg] = label
            systemFlagCache[pkg] = isSys
            if (icon != null) iconCache[pkg] = icon
            AppVisualMeta(label, icon, isSys)
        }.getOrElse {
            val shortName = fallbackLabel(pkg)
            labelCache[pkg] = shortName
            systemFlagCache[pkg] = false
            AppVisualMeta(shortName, fallbackIcon, isSystem = false)
        }
        return meta
    }

    fun getComponentLabel(pkg: String, cls: String): String {
        if (pkg.isEmpty() || cls.isEmpty()) return ""
        val key = "$pkg/$cls"
        compLabelCache[key]?.let { return it }
        val resolved = runCatching {
            val ai = pm.getActivityInfo(ComponentName(pkg, cls), 0)
            ai.loadLabel(pm)?.toString()?.trim().orEmpty()
        }.getOrDefault("")
        val shortCls = cls.substringAfterLast('.').ifBlank { cls }
        val appLabel = getLabel(pkg)
        val display = when {
            resolved.isNotEmpty() && !resolved.equals(appLabel, ignoreCase = true) -> resolved
            else -> shortCls
        }
        compLabelCache[key] = display
        return display
    }

    fun formatRerouteTarget(pkg: String, cls: String): String {
        val base = getLabel(pkg)
        if (cls.isEmpty() || pkg == JumpRule.REROUTE_CHOOSER) return base
        val comp = getComponentLabel(pkg, cls)
        return if (comp.isNotEmpty() && !comp.equals(base, ignoreCase = true)) "$base · $comp" else base
    }
}

internal data class MergedJumpEvent(
    val event: JumpEvent,
    val count: Int = 1
)

internal data class DefaultStripItem(
    val kind: DefaultKind,
    val caption: String,
    val active: Boolean
)

/** 规则列表逻辑展示条目：将「选图片 / 选文件」底层的配对兄弟规则合并为 1 张干净卡片。 */
internal data class DisplayRuleEntry(
    val primary: JumpRule,
    val rules: List<JumpRule>,
    val defaultKind: DefaultKind? = null
) {
    val enabled: Boolean get() = primary.enabled
}

internal enum class GroupPosition {
    SINGLE,
    TOP,
    MIDDLE,
    BOTTOM
}

internal sealed class JumpGuardRow {
    data class EventItem(
        val event: JumpEvent,
        val count: Int = 1,
        val groupPos: GroupPosition = GroupPosition.SINGLE
    ) : JumpGuardRow()
    data class DateHeader(val label: String) : JumpGuardRow()
    data class DefaultQuickStrip(val items: List<DefaultStripItem>) : JumpGuardRow()
    data class RuleItem(val entry: DisplayRuleEntry) : JumpGuardRow()
    data class EmptyRulesHint(val filtered: Boolean = false) : JumpGuardRow()
}

internal class JumpGuardAdapter(
    private val appMeta: AppMetaCache,
    private val onEventClick: (JumpEvent) -> Unit,
    private val onDefaultKindClick: (DefaultKind) -> Unit,
    private val onRuleToggle: (DisplayRuleEntry, Boolean) -> Unit,
    private val onRuleClick: (DisplayRuleEntry) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_EVENT = 0
        private const val TYPE_DEFAULT_STRIP = 1
        private const val TYPE_RULE = 2
        private const val TYPE_EMPTY_RULES = 3
        private const val TYPE_DATE_HEADER = 4

        internal fun formatRuleConditionSummary(ctx: Context, rule: JumpRule): String {
            val parts = ArrayList<String>()
            if (rule.targetAction.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true)) {
                parts.add(ctx.getString(R.string.jump_rule_downgrade_tag))
            }
            if (rule.actionMatch.isNotEmpty() &&
                !rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) &&
                !rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)
            ) {
                parts.add(rule.actionMatch.substringAfterLast('.'))
            }
            if (rule.mimeMatch.isNotEmpty()) {
                val norm = JumpRule.normalizeMime(rule.mimeMatch)
                parts.add(
                    if (norm == GuardDefaults.NON_IMAGE_MIME) ctx.getString(R.string.jump_mime_non_image)
                    else rule.mimeMatch
                )
            }
            if (rule.hostPattern.isNotEmpty()) parts.add(ctx.getString(R.string.jump_rule_match_pattern, rule.hostPattern))
            if (rule.scheme == JumpRule.SCHEME_WEB) {
                parts.add("http/https")
            } else if (rule.scheme.isNotEmpty()) {
                parts.add("${rule.scheme}://")
            }
            if (rule.callerPkg != JumpRule.ANY_PKG) parts.add(rule.callerPkg)
            if (rule.targetPkg != JumpRule.ANY_PKG) parts.add("→ ${rule.targetPkg}")
            return parts.joinToString(" · ").ifEmpty { ctx.getString(R.string.jump_rule_any_app) }
        }

        internal fun describeEventSubject(ctx: Context, appMeta: AppMetaCache, event: JumpEvent): String {
            val act = event.action.substringAfterLast('.')
            val scheme = event.scheme.lowercase(Locale.ROOT)
            val mime = JumpRule.normalizeMime(event.mimeType)
            return when {
                JumpRule.isApkRequest(event.action, event.mimeType, event.dataUri) ||
                    (event.targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
                        !JumpRule.isSelfPackageManagementAction(event.targetPkg, event.action, event.dataUri)) ->
                    ctx.getString(R.string.jump_default_kind_apk)
                event.isPickImages ||
                    (event.action.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) && mime.startsWith("image/")) ||
                    (act == "PICK" && mime.startsWith("image/")) ->
                    ctx.getString(R.string.jump_default_kind_image)
                event.isOpenDocument || event.action.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) ->
                    ctx.getString(R.string.jump_default_kind_file)
                act == "OPEN_DOCUMENT_TREE" -> ctx.getString(R.string.jump_desc_pick_folder)
                act == "CREATE_DOCUMENT" -> ctx.getString(R.string.jump_desc_save_file)
                act == "SEND" || act == "SEND_MULTIPLE" -> ctx.getString(R.string.jump_desc_share)
                event.isWebLink -> {
                    val host = JumpRule.extractHostFromUri(event.dataUri).removePrefix("www.")
                    host.ifEmpty { ctx.getString(R.string.grid_opt_web) }
                }
                scheme == "market" || scheme == "mimarket" -> ctx.getString(R.string.jump_desc_store)
                scheme == "package" -> ctx.getString(R.string.jump_desc_app_detail)
                scheme == "content" || scheme == "file" -> {
                    val ext = JumpRule.extractFileExtensionKeyword(event.dataUri).removePrefix(".").uppercase(Locale.ROOT)
                    if (ext.isNotEmpty()) ctx.getString(R.string.jump_desc_open_ext, ext)
                    else ctx.getString(R.string.jump_desc_open_file)
                }
                scheme.isNotEmpty() -> "$scheme://"
                event.targetPkg in JumpRule.RESOLVER_TARGET_PACKAGES -> ctx.getString(R.string.jump_desc_choose_app)
                act == "MAIN" || act == "VIEW" || act.isEmpty() -> ctx.getString(R.string.jump_desc_launch)
                else -> act
            }
        }
    }

    private val rows = ArrayList<JumpGuardRow>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun submit(newRows: List<JumpGuardRow>) {
        val oldRows = rows.toList()
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldRows.size
            override fun getNewListSize(): Int = newRows.size

            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val o = oldRows[oldItemPosition]
                val n = newRows[newItemPosition]
                return when {
                    o is JumpGuardRow.EventItem && n is JumpGuardRow.EventItem -> o.event.id == n.event.id
                    o is JumpGuardRow.RuleItem && n is JumpGuardRow.RuleItem -> o.entry.primary.id == n.entry.primary.id
                    o is JumpGuardRow.DefaultQuickStrip && n is JumpGuardRow.DefaultQuickStrip -> true
                    o is JumpGuardRow.EmptyRulesHint && n is JumpGuardRow.EmptyRulesHint -> true
                    o is JumpGuardRow.DateHeader && n is JumpGuardRow.DateHeader -> o.label == n.label
                    else -> false
                }
            }

            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                oldRows[oldItemPosition] == newRows[newItemPosition]
        })
        rows.clear()
        rows.addAll(newRows)
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is JumpGuardRow.EventItem -> TYPE_EVENT
        is JumpGuardRow.DateHeader -> TYPE_DATE_HEADER
        is JumpGuardRow.DefaultQuickStrip -> TYPE_DEFAULT_STRIP
        is JumpGuardRow.RuleItem -> TYPE_RULE
        is JumpGuardRow.EmptyRulesHint -> TYPE_EMPTY_RULES
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val inflater = LayoutInflater.from(ctx)
        return when (viewType) {
            TYPE_EVENT -> EventVH(inflater.inflate(R.layout.item_jump_event, parent, false))
            TYPE_DATE_HEADER -> {
                val tv = TextView(ctx).apply {
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ctx.md3OnSurfaceVariant())
                    setPadding(ctx.dp(6), ctx.dp(14), ctx.dp(6), ctx.dp(8))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                DateHeaderVH(tv)
            }
            TYPE_DEFAULT_STRIP -> {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = ctx.dp(2)
                        bottomMargin = ctx.dp(10)
                    }
                }
                StripVH(row)
            }
            TYPE_EMPTY_RULES -> {
                val titleView = TextView(ctx).apply {
                    textSize = 15.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ctx.md3OnSurface())
                }
                val subView = TextView(ctx).apply {
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setLineSpacing(ctx.dp(4).toFloat(), 1f)
                    setTextColor(ctx.md3OnSurfaceVariant())
                }
                val container = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(ctx.dp(24), ctx.dp(48), ctx.dp(24), ctx.dp(24))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    addView(titleView)
                    addView(
                        subView,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = ctx.dp(8) }
                    )
                }
                EmptyHintVH(container, titleView, subView)
            }
            else -> RuleVH(inflater.inflate(R.layout.item_jump_rule, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is JumpGuardRow.EventItem -> bindEvent(holder as EventVH, row.event, row.count, row.groupPos)
            is JumpGuardRow.DateHeader -> (holder as DateHeaderVH).tv.text = row.label
            is JumpGuardRow.DefaultQuickStrip -> bindDefaultStrip((holder as StripVH).row, row.items)
            is JumpGuardRow.RuleItem -> bindRule(holder as RuleVH, row.entry)
            is JumpGuardRow.EmptyRulesHint -> {
                val h = holder as EmptyHintVH
                h.tvTitle.setText(if (row.filtered) R.string.jump_empty_rules_filter_title else R.string.jump_empty_rules_title)
                h.tvSub.setText(if (row.filtered) R.string.jump_empty_rules_filter_sub else R.string.jump_empty_rules_sub)
            }
        }
    }

    // ─────────────────── 规则页顶部轻量 3 项默认快捷条 ───────────────────

    private fun bindDefaultStrip(row: LinearLayout, items: List<DefaultStripItem>) {
        val ctx = row.context
        val primaryColor = ctx.md3OnSurface()
        val secondaryColor = ctx.md3OnSurfaceVariant()
        val accentColor = ctx.md3Primary()
        row.removeAllViews()
        items.forEachIndexed { idx, item ->
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundResource(R.drawable.bg_card_item)
                clipToOutline = true
                foreground = ContextCompat.getDrawable(ctx, R.drawable.bg_item_ripple)
                setPadding(ctx.dp(8), ctx.dp(10), ctx.dp(8), ctx.dp(10))
                isClickable = true
                isFocusable = true
                attachHyperPressEffect(0.96f)
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onDefaultKindClick(item.kind)
                }
            }
            card.addView(TextView(ctx).apply {
                setText(item.kind.titleRes)
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            card.addView(
                TextView(ctx).apply {
                    text = item.caption
                    textSize = 11.5f
                    setTextColor(if (item.active) accentColor else secondaryColor)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(3)
                }
            )
            row.addView(
                card,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = ctx.dp(8)
                }
            )
        }
    }

    // ─────────────────── 抓包时间线行（复合大图标 + 清爽人话摘要） ───────────────────

    private fun bindEvent(h: EventVH, event: JumpEvent, repeatCount: Int, groupPos: GroupPosition) {
        val ctx = h.itemView.context
        h.itemView.setBackgroundResource(
            when (groupPos) {
                GroupPosition.SINGLE -> R.drawable.bg_group_single
                GroupPosition.TOP -> R.drawable.bg_group_top
                GroupPosition.MIDDLE -> R.drawable.bg_group_mid
                GroupPosition.BOTTOM -> R.drawable.bg_group_bottom
            }
        )
        h.eventDivider.visibility =
            if (groupPos == GroupPosition.TOP || groupPos == GroupPosition.MIDDLE) View.VISIBLE else View.GONE

        val caller = appMeta.get(event.callerPkg)
        val isRerouted = event.disposition == JumpDisposition.REROUTED && event.reroutedToPkg.isNotEmpty()
        val displayTargetPkg = if (isRerouted) event.reroutedToPkg else event.targetPkg
        val target = appMeta.get(displayTargetPkg)

        // 首行：来源 → 去向（只保留左侧一个图标，避免两枚图标互相抢视线）（改道时为实际去向，拦截时为被阻止的原目标并加删除线）
        h.ivCallerIcon.setImageDrawable(caller.icon)
        h.tvCallerName.text = caller.label
        val targetLabel = when {
            displayTargetPkg in JumpRule.RESOLVER_TARGET_PACKAGES -> ctx.getString(R.string.jump_reroute_chooser_label)
            isRerouted && event.reroutedToClass.isNotEmpty() ->
                appMeta.formatRerouteTarget(event.reroutedToPkg, event.reroutedToClass)
            else -> target.label
        }
        h.tvTargetName.text = targetLabel
        val blocked = event.disposition == JumpDisposition.BLOCKED
        h.tvTargetName.paintFlags = if (blocked) {
            h.tvTargetName.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
        } else {
            h.tvTargetName.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        }
        h.tvTargetName.setTextColor(if (blocked) ctx.md3OnSurfaceVariant() else ctx.md3OnSurface())

        // 次行：做了什么（人话动作 / 域名 / 协议）
        val subject = describeEventSubject(ctx, appMeta, event)
        h.tvIntentSummary.text = if (repeatCount > 1) {
            ctx.getString(R.string.jump_desc_repeat_suffix, subject, repeatCount)
        } else {
            subject
        }
        h.tvTime.text = if (event.timestamp > 0L) timeFormat.format(Date(event.timestamp)) else ""

        // 右下角状态胶囊：放行为常态不显示，其余状态与规则页徽章同色同形
        when (event.disposition) {
            JumpDisposition.ALLOWED -> h.tvStatusBadge.visibility = View.GONE
            JumpDisposition.BLOCKED -> {
                h.tvStatusBadge.visibility = View.VISIBLE
                h.tvStatusBadge.setText(R.string.jump_rule_badge_block)
                h.tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_blocked)
                h.tvStatusBadge.setTextColor(ctx.md3Error())
            }
            JumpDisposition.REROUTED -> {
                h.tvStatusBadge.visibility = View.VISIBLE
                h.tvStatusBadge.setText(R.string.jump_rule_badge_reroute)
                h.tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_rerouted)
                h.tvStatusBadge.setTextColor(ctx.md3OnPrimaryContainer())
            }
            JumpDisposition.ASKED -> {
                h.tvStatusBadge.visibility = View.VISIBLE
                h.tvStatusBadge.setText(R.string.jump_rule_badge_ask)
                h.tvStatusBadge.setBackgroundResource(R.drawable.bg_badge_asked)
                h.tvStatusBadge.setTextColor(ContextCompat.getColor(ctx, R.color.hyper_warning))
            }
        }

        h.itemView.setOnClickListener {
            onEventClick(event)
        }
    }

    // ─────────────────── 按时间倒序平铺的守门规则卡片 ───────────────────

    private fun bindRule(h: RuleVH, entry: DisplayRuleEntry) {
        val ctx = h.itemView.context
        val rule = entry.primary
        val caller = appMeta.get(rule.callerPkg)
        val subject = entry.defaultKind?.let { ctx.getString(it.titleRes) } ?: formatRuleSubject(ctx, rule)

        h.ivCallerIcon.setImageDrawable(caller.icon)
        // 箭头全局只表示「去向」，首行用圆点连接「谁 · 做什么」，去向留给次行的 → 
        h.tvRuleTitle.text = "${caller.label} · $subject"
        h.itemView.alpha = if (rule.enabled) 1f else 0.50f

        val extra = if (entry.defaultKind != null) "" else buildExtraCondition(ctx, rule)
        when (rule.action) {
            JumpRuleAction.BLOCK -> {
                h.tvRuleActionBadge.setText(R.string.jump_rule_badge_block)
                h.tvRuleActionBadge.setBackgroundResource(R.drawable.bg_badge_blocked)
                h.tvRuleActionBadge.setTextColor(ctx.md3Error())
                h.tvRuleSubtitle.text = extra
            }
            JumpRuleAction.ASK -> {
                h.tvRuleActionBadge.setText(R.string.jump_rule_badge_ask)
                h.tvRuleActionBadge.setBackgroundResource(R.drawable.bg_badge_asked)
                h.tvRuleActionBadge.setTextColor(ContextCompat.getColor(ctx, R.color.hyper_warning))
                h.tvRuleSubtitle.text = extra
            }
            JumpRuleAction.REROUTE -> {
                val rerouteLabel = appMeta.formatRerouteTarget(rule.reroutePkg, rule.rerouteComponent)
                h.tvRuleActionBadge.setText(R.string.jump_rule_badge_reroute)
                h.tvRuleActionBadge.setBackgroundResource(R.drawable.bg_badge_rerouted)
                h.tvRuleActionBadge.setTextColor(ctx.md3OnPrimaryContainer())
                h.tvRuleSubtitle.text = if (extra.isNotEmpty()) "→ $rerouteLabel · $extra" else "→ $rerouteLabel"
            }
            JumpRuleAction.ALLOW -> {
                h.tvRuleActionBadge.setText(R.string.jump_rule_badge_allow)
                h.tvRuleActionBadge.setBackgroundResource(R.drawable.bg_badge_allowed)
                h.tvRuleActionBadge.setTextColor(ctx.md3OnSurfaceVariant())
                h.tvRuleSubtitle.text = extra.ifEmpty { ctx.getString(R.string.jump_default_keep_original) }
            }
        }

        h.switchEnabled.setOnCheckedChangeListener(null)
        h.switchEnabled.isChecked = rule.enabled
        h.switchEnabled.setOnCheckedChangeListener { _, checked ->
            h.switchEnabled.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onRuleToggle(entry, checked)
        }

        h.itemView.setOnClickListener {
            onRuleClick(entry)
        }
    }

    // ─────────────────── 共享格式化辅助 ───────────────────

    private fun formatRuleSubject(ctx: Context, rule: JumpRule): String = when {
        rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) ->
            ctx.getString(R.string.grid_opt_pick_image)
        rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true) ->
            ctx.getString(R.string.grid_opt_pick_file)
        rule.actionMatch.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) &&
            JumpRule.normalizeMime(rule.mimeMatch).startsWith("image/") ->
            ctx.getString(R.string.grid_opt_pick_image)
        rule.actionMatch.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) &&
            (rule.mimeMatch.isEmpty() ||
                JumpRule.normalizeMime(rule.mimeMatch) == "*/*" ||
                JumpRule.normalizeMime(rule.mimeMatch) == GuardDefaults.NON_IMAGE_MIME) ->
            ctx.getString(R.string.grid_opt_pick_file)
        rule.mimeMatch.isNotEmpty() -> {
            val norm = JumpRule.normalizeMime(rule.mimeMatch)
            val mimeLabel = if (norm == GuardDefaults.NON_IMAGE_MIME) {
                ctx.getString(R.string.jump_mime_non_image)
            } else {
                JumpRule.formatMimeShortLabel(rule.mimeMatch)
            }
            if (rule.hostPattern.isNotEmpty()) "$mimeLabel (${rule.hostPattern})" else mimeLabel
        }
        rule.hostPattern.isNotEmpty() -> rule.hostPattern
        rule.targetPkg != JumpRule.ANY_PKG -> appMeta.get(rule.targetPkg).label
        rule.scheme == JumpRule.SCHEME_WEB -> ctx.getString(R.string.jump_rule_web_links)
        rule.scheme.isNotEmpty() -> "${rule.scheme}://"
        rule.actionMatch.isNotEmpty() -> rule.actionMatch.substringAfterLast('.')
        else -> ctx.getString(R.string.jump_rule_any_app)
    }

    private fun buildExtraCondition(ctx: Context, rule: JumpRule): String {
        val parts = ArrayList<String>()
        if (rule.targetAction.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true)) {
            parts.add(ctx.getString(R.string.jump_rule_downgrade_tag))
        }
        if (rule.scheme.isNotEmpty() && rule.scheme != JumpRule.SCHEME_WEB && rule.hostPattern.isNotEmpty()) {
            parts.add("${rule.scheme}://")
        }
        if (rule.actionMatch.isNotEmpty() &&
            !rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) &&
            !rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true) &&
            !rule.actionMatch.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true) &&
            !rule.actionMatch.equals(Intent.ACTION_VIEW, ignoreCase = true)
        ) {
            parts.add(rule.actionMatch.substringAfterLast('.'))
        }
        if (rule.targetPkg != JumpRule.ANY_PKG && (rule.hostPattern.isNotEmpty() || rule.mimeMatch.isNotEmpty())) {
            parts.add(appMeta.get(rule.targetPkg).label)
        }
        return parts.joinToString(" · ")
    }

    private class EventVH(view: View) : RecyclerView.ViewHolder(view) {
        val ivCallerIcon: ImageView = view.findViewById(R.id.ivCallerIcon)
        val tvCallerName: TextView = view.findViewById(R.id.tvCallerName)
        val tvTargetName: TextView = view.findViewById(R.id.tvTargetName)
        val tvStatusBadge: TextView = view.findViewById(R.id.tvStatusBadge)
        val tvIntentSummary: TextView = view.findViewById(R.id.tvIntentSummary)
        val tvTime: TextView = view.findViewById(R.id.tvTime)
        val eventDivider: View = view.findViewById(R.id.eventDivider)
    }

    private class DateHeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private class StripVH(val row: LinearLayout) : RecyclerView.ViewHolder(row)

    private class EmptyHintVH(
        view: View,
        val tvTitle: TextView,
        val tvSub: TextView
    ) : RecyclerView.ViewHolder(view)

    private class RuleVH(view: View) : RecyclerView.ViewHolder(view) {
        val ivCallerIcon: ImageView = view.findViewById(R.id.ivRuleCallerIcon)
        val tvRuleTitle: TextView = view.findViewById(R.id.tvRuleTitle)
        val tvRuleActionBadge: TextView = view.findViewById(R.id.tvRuleActionBadge)
        val tvRuleSubtitle: TextView = view.findViewById(R.id.tvRuleSubtitle)
        val switchEnabled: MaterialSwitch = view.findViewById(R.id.switchRuleEnabled)

        init {
            view.attachHyperPressEffect(0.985f)
        }
    }
}
