package io.github.yilink.waygate

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Typeface
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

private val reroutePickerRequestSeq = AtomicInteger(0)

internal data class RerouteTarget(
    val pkg: String,
    val componentClass: String = ""
)

internal data class RerouteFooterAction(
    val label: String,
    val checked: Boolean = false,
    val warning: Boolean = false,
    val destructive: Boolean = false,
    val onClick: () -> Unit
)

internal data class RerouteActivityEntry(
    val pkg: String,
    val className: String,
    val label: String,
    val shortClassName: String
)

internal data class RerouteAppGroup(
    val pkg: String,
    val appLabel: String,
    val isSystemApp: Boolean,
    val allowPackageDefault: Boolean,
    val entries: List<RerouteActivityEntry>
)

internal data class RerouteQueryResult(
    val groups: List<RerouteAppGroup>,
    val embeddedWebUrl: String? = null,
    val hasEmbeddedWebCandidates: Boolean = false
)

internal fun formatShortActivityName(pkg: String, cls: String): String = when {
    cls.startsWith("$pkg.") -> cls.removePrefix(pkg)
    else -> cls
}

private fun vendorTagForPackage(context: Context, pkg: String): String = when {
    pkg.startsWith("com.google.") -> "Google"
    pkg.startsWith("com.miui.") || pkg.startsWith("com.xiaomi.") || pkg == "com.android.fileexplorer" ->
        context.getString(R.string.jump_vendor_xiaomi)
    pkg.startsWith("com.android.") -> context.getString(R.string.jump_vendor_system)
    else -> pkg.substringAfterLast('.').ifBlank { pkg }
}

/**
 * 查询可承接 probeIntent 的改道候选，并按包名聚合全部 exported 且无权限限制的子 Activity 入口。
 * 纯轻量元信息提取（不提前解码任何图标，也不重复调用 getApplicationInfo），确保全量应用候选也能在后台几十毫秒完成。
 */
internal fun queryRerouteCandidates(
    context: Context,
    appMeta: AppMetaCache,
    probeIntent: Intent,
    excludeCallerPkg: String = "",
    excludeOriginalTargetPkg: String = "",
    excludeOriginalTargetClass: String = "",
    includeWebBrowsers: Boolean = false,
    fallbackBrowsersForUnmatchedPkg: String? = null
): RerouteQueryResult {
    val pm = context.packageManager
    val probeScheme = probeIntent.data?.scheme
    val isWebViewProbe = probeIntent.action == Intent.ACTION_VIEW &&
        (probeScheme.equals("http", ignoreCase = true) || probeScheme.equals("https", ignoreCase = true))
    val embeddedWebUrl = if (
        !isWebViewProbe &&
        (probeIntent.action == Intent.ACTION_VIEW || probeIntent.action.isNullOrEmpty()) &&
        probeIntent.type.isNullOrBlank()
    ) {
        JumpLinkUnwrapper.extractEmbeddedWebUrl(probeIntent.dataString)?.let { extracted ->
            JumpLinkUnwrapper.unwrap(extracted)?.unwrappedUrl ?: extracted
        }
    } else {
        null
    }

    val nativeList: List<ResolveInfo> = runCatching {
        // Android 12+ 对 http/https 使用 MATCH_DEFAULT_ONLY 会触发 DomainVerification 过滤，
        // 隐藏未认证的第三方客户端或认证域名下的浏览器；改用 MATCH_ALL + exported/permission 校验可完整列出两端。
        val directFlags = if (isWebViewProbe) {
            PackageManager.MATCH_ALL
        } else {
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL
        }
        val direct = pm.queryIntentActivities(probeIntent, directFlags)
        val extraBrowsers = if (isWebViewProbe) {
            val browserProbe = Intent(Intent.ACTION_VIEW, Uri.parse("https://waygate.invalid/")).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
            pm.queryIntentActivities(
                browserProbe,
                PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL
            )
        } else {
            emptyList()
        }
        direct + extraBrowsers
    }.getOrDefault(emptyList())

    val needsSchemeBrowserFallback = !isWebViewProbe &&
        embeddedWebUrl == null &&
        (probeIntent.action == Intent.ACTION_VIEW || probeIntent.action.isNullOrEmpty()) &&
        probeIntent.type.isNullOrBlank() &&
        JumpLinkUnwrapper.isCustomWrapperScheme(probeScheme) &&
        (includeWebBrowsers ||
            (!fallbackBrowsersForUnmatchedPkg.isNullOrEmpty() &&
                fallbackBrowsersForUnmatchedPkg != JumpRule.REROUTE_CHOOSER &&
                nativeList.none { it.activityInfo?.packageName == fallbackBrowsersForUnmatchedPkg }))

    val embeddedWebList: List<ResolveInfo> = if (embeddedWebUrl != null) {
        runCatching {
            val parsedWebUri = Uri.parse(embeddedWebUrl)
            val webProbe = Intent(Intent.ACTION_VIEW, parsedWebUri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
            val browserProbe = Intent(Intent.ACTION_VIEW, Uri.parse("https://waygate.invalid/")).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
            pm.queryIntentActivities(webProbe, PackageManager.MATCH_ALL) +
                pm.queryIntentActivities(
                    browserProbe,
                    PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL
                )
        }.getOrDefault(emptyList())
    } else if (needsSchemeBrowserFallback) {
        runCatching {
            val browserProbe = Intent(Intent.ACTION_VIEW, Uri.parse("https://waygate.invalid/")).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
            pm.queryIntentActivities(
                browserProbe,
                PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL
            )
        }.getOrDefault(emptyList())
    } else {
        emptyList()
    }

    val grouped = LinkedHashMap<String, MutableList<RerouteActivityEntry>>()
    val appLabels = HashMap<String, String>()
    val systemFlags = HashMap<String, Boolean>()
    val seenComponents = HashSet<String>()
    var addedEmbeddedWeb = false

    fun collectResolveInfos(list: List<ResolveInfo>, fromEmbeddedWeb: Boolean) {
        for (ri in list) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName.orEmpty()
            val cls = ai.name.orEmpty()
            if (pkg.isEmpty() || cls.isEmpty()) continue
            if (!ai.exported || !ai.permission.isNullOrEmpty()) continue
            if (pkg == "com.android.intentresolver" || pkg == "android") continue
            if (excludeCallerPkg.isNotEmpty() && pkg == excludeCallerPkg) continue

            val isOriginalTargetPkg = excludeOriginalTargetPkg.isNotEmpty() &&
                excludeOriginalTargetPkg != "com.android.intentresolver" &&
                excludeOriginalTargetPkg != "android" &&
                pkg == excludeOriginalTargetPkg
            if (isOriginalTargetPkg) {
                if (fromEmbeddedWeb || excludeOriginalTargetClass.isEmpty() || cls == excludeOriginalTargetClass) {
                    continue
                }
            }

            val compKey = "$pkg/$cls"
            if (!seenComponents.add(compKey)) continue

            val appInfo = ai.applicationInfo
            val appLabel = appLabels.getOrPut(pkg) {
                appMeta.getLabelFromAppInfo(pkg, appInfo)
            }
            if (!systemFlags.containsKey(pkg)) {
                systemFlags[pkg] = ((appInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            }

            val hasCustomActivityLabel = ri.labelRes != 0 || ri.nonLocalizedLabel != null ||
                ai.labelRes != 0 || ai.nonLocalizedLabel != null
            val rawLabel = if (hasCustomActivityLabel) {
                runCatching { ri.loadLabel(pm)?.toString()?.trim().orEmpty() }.getOrDefault("")
            } else {
                appLabel
            }
            val shortCls = formatShortActivityName(pkg, cls)
            val entryLabel = rawLabel.ifEmpty { cls.substringAfterLast('.').ifBlank { cls } }

            grouped.getOrPut(pkg) { ArrayList() }.add(
                RerouteActivityEntry(
                    pkg = pkg,
                    className = cls,
                    label = entryLabel,
                    shortClassName = shortCls
                )
            )
            if (fromEmbeddedWeb) {
                addedEmbeddedWeb = true
            }
        }
    }

    collectResolveInfos(nativeList, fromEmbeddedWeb = false)
    if (embeddedWebList.isNotEmpty()) {
        collectResolveInfos(embeddedWebList, fromEmbeddedWeb = true)
    }

    val groups = grouped.map { (pkg, entries) ->
        val isOrigTarget = excludeOriginalTargetPkg.isNotEmpty() && pkg == excludeOriginalTargetPkg
        RerouteAppGroup(
            pkg = pkg,
            appLabel = appLabels[pkg] ?: appMeta.getLabel(pkg),
            isSystemApp = systemFlags[pkg] == true,
            allowPackageDefault = !isOrigTarget,
            entries = entries
        )
    }.sortedBy { it.appLabel.lowercase(Locale.getDefault()) }

    return RerouteQueryResult(
        groups = groups,
        embeddedWebUrl = embeddedWebUrl,
        hasEmbeddedWebCandidates = addedEmbeddedWeb
    )
}

private sealed class RerouteGridCell {
    data class Chooser(val selected: Boolean) : RerouteGridCell()
    data class App(
        val group: RerouteAppGroup,
        val singleSpecificEntry: RerouteActivityEntry?,
        val displayLabel: String,
        val selected: Boolean,
        val badgeText: String?
    ) : RerouteGridCell()
    data class More(val hiddenCount: Int) : RerouteGridCell()
}

private class RerouteGridAdapter(
    private val context: Context,
    private val appMeta: AppMetaCache,
    private val primaryColor: Int,
    private val secondaryColor: Int,
    private val accentColor: Int,
    private val onAccentColor: Int,
    private val onChooserClick: () -> Unit,
    private val onAppClick: (RerouteAppGroup, RerouteActivityEntry?) -> Unit,
    private val onMoreClick: () -> Unit
) : RecyclerView.Adapter<RerouteGridAdapter.CellVH>() {

    private var items: List<RerouteGridCell> = emptyList()

    fun submit(newItems: List<RerouteGridCell>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CellVH {
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(12))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.93f)
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val iconBox = FrameLayout(context)
        val iconImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val specialTile = FrameLayout(context).apply {
            clipToOutline = true
            visibility = View.GONE
        }
        val specialIcon = ImageView(context)
        specialTile.addView(specialIcon, FrameLayout.LayoutParams(context.dp(26), context.dp(26), Gravity.CENTER))

        val checkWrap = FrameLayout(context).apply {
            setBackgroundResource(R.drawable.bg_check_badge_dot)
            visibility = View.GONE
        }
        checkWrap.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(onAccentColor)
            },
            FrameLayout.LayoutParams(context.dp(11), context.dp(11), Gravity.CENTER)
        )

        val badgeView = TextView(context).apply {
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(accentColor)
            setBackgroundResource(R.drawable.bg_badge_rerouted)
            setPadding(context.dp(5), context.dp(1), context.dp(5), context.dp(1))
            includeFontPadding = false
            visibility = View.GONE
        }

        iconBox.addView(iconImage, FrameLayout.LayoutParams(context.dp(52), context.dp(52), Gravity.CENTER))
        iconBox.addView(specialTile, FrameLayout.LayoutParams(context.dp(52), context.dp(52), Gravity.CENTER))
        iconBox.addView(checkWrap, FrameLayout.LayoutParams(context.dp(18), context.dp(18), Gravity.BOTTOM or Gravity.END))
        iconBox.addView(
            badgeView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )
        cell.addView(iconBox, LinearLayout.LayoutParams(context.dp(58), context.dp(58)))

        val labelView = TextView(context).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        cell.addView(
            labelView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6)
            }
        )
        return CellVH(cell, iconBox, iconImage, specialTile, specialIcon, checkWrap, badgeView, labelView)
    }

    override fun onBindViewHolder(holder: CellVH, position: Int) {
        val item = items[position]
        fun applySelectionChrome(selected: Boolean, badgeText: String?) {
            val iconSize = if (selected) context.dp(48) else context.dp(52)
            holder.iconBox.setBackgroundResource(if (selected) R.drawable.bg_icon_selected_ring else 0)
            (holder.iconImage.layoutParams as FrameLayout.LayoutParams).apply {
                width = iconSize
                height = iconSize
            }
            (holder.specialTile.layoutParams as FrameLayout.LayoutParams).apply {
                width = iconSize
                height = iconSize
            }
            holder.checkWrap.visibility = if (selected) View.VISIBLE else View.GONE
            if (!selected && badgeText != null) {
                holder.badgeView.text = badgeText
                holder.badgeView.visibility = View.VISIBLE
            } else {
                holder.badgeView.visibility = View.GONE
            }
        }

        when (item) {
            is RerouteGridCell.Chooser -> {
                holder.boundKey = "chooser"
                applySelectionChrome(selected = item.selected, badgeText = null)
                holder.iconImage.visibility = View.GONE
                holder.specialTile.visibility = View.VISIBLE
                holder.specialTile.setBackgroundResource(R.drawable.bg_badge_rerouted)
                holder.specialIcon.rotation = 0f
                holder.specialIcon.setImageResource(R.drawable.ic_open_with)
                holder.specialIcon.setColorFilter(accentColor)
                holder.labelView.text = context.getString(R.string.jump_reroute_chooser_short)
                holder.labelView.setTextColor(accentColor)
                holder.labelView.typeface = if (item.selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                holder.itemView.setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onChooserClick()
                }
            }
            is RerouteGridCell.More -> {
                holder.boundKey = "more"
                applySelectionChrome(selected = false, badgeText = null)
                holder.iconImage.visibility = View.GONE
                holder.specialTile.visibility = View.VISIBLE
                holder.specialTile.setBackgroundResource(R.drawable.bg_grid_icon_tile)
                holder.specialIcon.setImageResource(R.drawable.ic_more_vert)
                holder.specialIcon.rotation = 90f
                holder.specialIcon.setColorFilter(secondaryColor)
                holder.labelView.text = context.getString(R.string.jump_reroute_more_count, item.hiddenCount)
                holder.labelView.setTextColor(secondaryColor)
                holder.labelView.typeface = Typeface.DEFAULT
                holder.itemView.setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onMoreClick()
                }
            }
            is RerouteGridCell.App -> {
                applySelectionChrome(selected = item.selected, badgeText = item.badgeText)
                holder.specialTile.visibility = View.GONE
                holder.iconImage.visibility = View.VISIBLE
                holder.labelView.text = item.displayLabel
                holder.labelView.setTextColor(if (item.selected) accentColor else primaryColor)
                holder.labelView.typeface = if (item.selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

                val pkg = item.group.pkg
                val cls = item.singleSpecificEntry?.className.orEmpty()
                val key = if (cls.isNotEmpty()) "$pkg/$cls" else pkg
                holder.boundKey = key

                val cached = if (cls.isNotEmpty()) {
                    appMeta.getCachedComponentIcon(pkg, cls)
                } else {
                    appMeta.getCachedIcon(pkg)
                }
                if (cached != null) {
                    holder.iconImage.setBackgroundResource(0)
                    holder.iconImage.setImageDrawable(cached)
                } else {
                    holder.iconImage.setImageDrawable(null)
                    holder.iconImage.setBackgroundResource(R.drawable.bg_grid_icon_tile)
                    if (cls.isNotEmpty()) {
                        appMeta.loadComponentIconAsync(pkg, cls) { drawable ->
                            if (holder.boundKey == key) {
                                holder.iconImage.setBackgroundResource(0)
                                holder.iconImage.setImageDrawable(drawable)
                            }
                        }
                    } else {
                        appMeta.loadIconAsync(pkg) { drawable ->
                            if (holder.boundKey == key) {
                                holder.iconImage.setBackgroundResource(0)
                                holder.iconImage.setImageDrawable(drawable)
                            }
                        }
                    }
                }

                holder.itemView.setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onAppClick(item.group, item.singleSpecificEntry)
                }
            }
        }
    }

    class CellVH(
        view: View,
        val iconBox: FrameLayout,
        val iconImage: ImageView,
        val specialTile: FrameLayout,
        val specialIcon: ImageView,
        val checkWrap: FrameLayout,
        val badgeView: TextView,
        val labelView: TextView
    ) : RecyclerView.ViewHolder(view) {
        var boundKey: String = ""
    }
}

/**
 * 统一的 Material 3 贴底改道目标选择面板：
 * - 候选查询完全走后台线程（零图标预解码、零排序 IPC），切换范围纯内存过滤；
 * - 使用 4 列 RecyclerView 虚拟化网格 + 异步按需图标加载，即使 200+ 全量应用也能秒开流畅滚动。
 */
internal fun Activity.showReroutePickerDialog(
    appMeta: AppMetaCache,
    probeIntent: Intent,
    title: String = getString(R.string.jump_reroute_picker_title),
    headerSecondaryLabel: String? = null,
    onHeaderSecondary: (() -> Unit)? = null,
    headerActionLabel: String? = null,
    onHeaderAction: (() -> Unit)? = null,
    previewText: String? = null,
    onCopyPreview: (() -> Unit)? = null,
    onPreviewClick: (() -> Unit)? = null,
    excludeCallerPkg: String = "",
    excludeOriginalTargetPkg: String = "",
    excludeOriginalTargetClass: String = "",
    includeChooserOption: Boolean = false,
    includeWebBrowsers: Boolean = false,
    fallbackBrowsersIfSelectedUnmatched: Boolean = false,
    scopeCallerPkg: String? = null,
    initialScopeCallerOnly: Boolean = false,
    onScopeChanged: ((callerOnly: Boolean) -> Unit)? = null,
    modeOptions: List<String> = emptyList(),
    initialModeIndex: Int = 0,
    onModeChanged: ((index: Int) -> Unit)? = null,
    scopeLockedModes: Set<Int> = emptySet(),
    rulePreviewProvider: (() -> String)? = null,
    selectedPkg: String? = null,
    selectedPkgProvider: (() -> String?)? = null,
    collapseAfter: Int = 0,
    footerActions: List<RerouteFooterAction> = emptyList(),
    footerCheckedProvider: ((index: Int) -> Boolean)? = null,
    onDialogReady: ((AlertDialog) -> Unit)? = null,
    onDialogDismissed: ((dialog: AlertDialog, picked: Boolean) -> Unit)? = null,
    onNoCandidates: (() -> Unit)? = null,
    onPicked: (target: RerouteTarget, effectiveCallerPkg: String) -> Unit
) {
    val hasScopeToggle = !scopeCallerPkg.isNullOrEmpty() && scopeCallerPkg != JumpRule.ANY_PKG
    var scopeCallerOnly = hasScopeToggle && initialScopeCallerOnly

    val primaryColor = md3OnSurface()
    val secondaryColor = md3OnSurfaceVariant()
    val accentColor = md3Primary()
    val onAccentColor = md3OnPrimary()
    val onSecondaryContainerColor = md3OnSecondaryContainer()
    val warningColor = ContextCompat.getColor(this, R.color.hyper_warning)
    val dangerColor = md3Error()
    val dividerColor = md3OutlineVariant()

    val usedPkgs = runCatching {
        GuardStore.load(this).jumpRules.mapNotNull { it.reroutePkg.takeIf { p -> p.isNotEmpty() } }.toSet()
    }.getOrDefault(emptySet())

    fun sortGroupsForGrid(raw: List<RerouteAppGroup>): List<RerouteAppGroup> =
        raw.sortedWith(
            compareByDescending<RerouteAppGroup> { it.pkg in usedPkgs }
                .thenByDescending { it.isSystemApp }
                .thenBy { it.appLabel.lowercase(Locale.getDefault()) }
        )

    fun filterForScope(allGroups: List<RerouteAppGroup>, callerOnly: Boolean): List<RerouteAppGroup> =
        if (hasScopeToggle && callerOnly) {
            allGroups.filter { it.pkg != scopeCallerPkg }
        } else {
            allGroups
        }

    fun openSheet(preloadedResult: RerouteQueryResult) {
        if (isFinishing || isDestroyed) return

        val sheetRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            setPadding(dp(18), dp(12), dp(18), dp(20))
        }
        val dialog = AlertDialog.Builder(this).setView(sheetRoot).create()

        // 顶部手柄
        sheetRoot.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )

        // 标题行
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            TextView(this).apply {
                text = title
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (!headerSecondaryLabel.isNullOrEmpty() && onHeaderSecondary != null) {
            titleRow.addView(
                TextView(this).apply {
                    text = headerSecondaryLabel
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(secondaryColor)
                    setPadding(dp(8), dp(4), dp(6), dp(4))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.95f)
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        dialog.dismiss()
                        onHeaderSecondary()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(4)
                }
            )
        }
        if (!headerActionLabel.isNullOrEmpty() && onHeaderAction != null) {
            titleRow.addView(
                TextView(this).apply {
                    text = headerActionLabel
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(dangerColor)
                    setPadding(dp(10), dp(4), dp(2), dp(4))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.95f)
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        dialog.dismiss()
                        onHeaderAction()
                    }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                }
            )
        }
        sheetRoot.addView(
            titleRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
        )

        if (!previewText.isNullOrEmpty()) {
            val previewRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (onPreviewClick != null) {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onPreviewClick()
                    }
                }
            }
            previewRow.addView(
                TextView(this).apply {
                    text = previewText
                    textSize = 13f
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (onCopyPreview != null) {
                previewRow.addView(
                    ImageView(this).apply {
                        setImageResource(R.drawable.ic_copy)
                        setColorFilter(secondaryColor)
                        setPadding(dp(6), dp(2), dp(2), dp(2))
                        isClickable = true
                        isFocusable = true
                        attachHyperPressEffect(0.92f)
                        setOnClickListener { v ->
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onCopyPreview()
                        }
                    },
                    LinearLayout.LayoutParams(dp(26), dp(22)).apply { marginStart = dp(6) }
                )
            }
            sheetRoot.addView(
                previewRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(6)
                    rightMargin = dp(6)
                    topMargin = dp(4)
                }
            )
        }

        var hasPicked = false
        dialog.setOnDismissListener {
            onDialogDismissed?.invoke(dialog, hasPicked)
        }

        fun dispatchPick(target: RerouteTarget) {
            if (hasPicked) return
            hasPicked = true
            val caller = when {
                hasScopeToggle -> if (scopeCallerOnly) scopeCallerPkg!! else JumpRule.ANY_PKG
                excludeCallerPkg.isNotEmpty() -> excludeCallerPkg
                else -> JumpRule.ANY_PKG
            }
            dialog.dismiss()
            onPicked(target, caller)
        }

        fun showSubEntriesSheet(group: RerouteAppGroup) {
            val subRoot = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_sheet_docked)
                clipToOutline = true
                setPadding(dp(20), dp(10), dp(20), dp(22))
            }
            subRoot.addView(
                View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
                LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
            )
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val ivHeaderIcon = ImageView(this)
            appMeta.loadIconAsync(group.pkg) { ivHeaderIcon.setImageDrawable(it) }
            header.addView(ivHeaderIcon, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) })
            header.addView(
                TextView(this).apply {
                    text = group.appLabel
                    textSize = 17f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            subRoot.addView(
                header,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            )

            val entriesList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val entriesScroll = ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                addView(entriesList, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            val subDialog = AlertDialog.Builder(this).setView(subRoot).create()

            var idx = 0
            fun addSubDivider() {
                if (idx++ > 0) {
                    entriesList.addView(
                        View(this).apply { setBackgroundColor(dividerColor) },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                    )
                }
            }
            if (group.allowPackageDefault) {
                addSubDivider()
                val defaultRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(12), dp(4), dp(12))
                    setBackgroundResource(R.drawable.bg_item_ripple)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        subDialog.dismiss()
                        dispatchPick(RerouteTarget(group.pkg, ""))
                    }
                }
                val ivDefIcon = ImageView(this)
                appMeta.loadIconAsync(group.pkg) { ivDefIcon.setImageDrawable(it) }
                defaultRow.addView(ivDefIcon, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(12) })
                val dCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                dCol.addView(TextView(this).apply {
                    setText(R.string.jump_reroute_entry_default)
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(accentColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                dCol.addView(TextView(this).apply {
                    text = getString(R.string.jump_reroute_entry_default_desc, group.appLabel)
                    textSize = 11.5f
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                defaultRow.addView(dCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                entriesList.addView(defaultRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            for (entry in group.entries) {
                addSubDivider()
                val entryRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(12), dp(4), dp(12))
                    setBackgroundResource(R.drawable.bg_item_ripple)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        subDialog.dismiss()
                        dispatchPick(RerouteTarget(group.pkg, entry.className))
                    }
                }
                val ivEntryIcon = ImageView(this)
                appMeta.loadComponentIconAsync(entry.pkg, entry.className) { ivEntryIcon.setImageDrawable(it) }
                entryRow.addView(ivEntryIcon, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(12) })
                val eCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                eCol.addView(TextView(this).apply {
                    text = entry.label
                    textSize = 15f
                    setTextColor(primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                eCol.addView(TextView(this).apply {
                    text = entry.shortClassName
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                entryRow.addView(eCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                entriesList.addView(entryRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            val totalSubItems = group.entries.size + if (group.allowPackageDefault) 1 else 0
            val maxSubHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt()
            val scrollLp = if (totalSubItems > 6) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxSubHeight)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            subRoot.addView(entriesScroll, scrollLp)
            showHyperDockedSheet(subDialog, contentRoot = subRoot)
        }

        // 4 列 RecyclerView 网格 + 空状态
        val contentSlot = FrameLayout(this)
        val emptyTextView = TextView(this).apply {
            setText(R.string.jump_reroute_no_candidates)
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextColor(secondaryColor)
            setPadding(dp(8), dp(24), dp(8), dp(24))
            visibility = View.GONE
        }

        var expandedAll = false
        val allLoadedGroups: List<RerouteAppGroup> = preloadedResult.groups
        var currentRawGroups: List<RerouteAppGroup> = emptyList()
        lateinit var renderCandidates: (List<RerouteAppGroup>, Boolean) -> Unit

        val gridAdapter = RerouteGridAdapter(
            context = this,
            appMeta = appMeta,
            primaryColor = primaryColor,
            secondaryColor = secondaryColor,
            accentColor = accentColor,
            onAccentColor = onAccentColor,
            onChooserClick = { dispatchPick(RerouteTarget(JumpRule.REROUTE_CHOOSER, "")) },
            onAppClick = { group, singleSpecificEntry ->
                if (group.entries.size >= 2) {
                    showSubEntriesSheet(group)
                } else if (singleSpecificEntry != null) {
                    dispatchPick(RerouteTarget(group.pkg, singleSpecificEntry.className))
                } else {
                    dispatchPick(RerouteTarget(group.pkg, ""))
                }
            },
            onMoreClick = {
                expandedAll = true
                renderCandidates(currentRawGroups, false)
            }
        )
        val rvGrid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@showReroutePickerDialog, 4)
            adapter = gridAdapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = false
        }

        contentSlot.addView(rvGrid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentSlot.addView(emptyTextView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        renderCandidates = { rawGroups: List<RerouteAppGroup>, resetExpand: Boolean ->
            currentRawGroups = rawGroups
            if (resetExpand) expandedAll = false
            val groups = sortGroupsForGrid(rawGroups)
            if (groups.isEmpty() && !includeChooserOption) {
                rvGrid.visibility = View.GONE
                emptyTextView.visibility = View.VISIBLE
            } else {
                emptyTextView.visibility = View.GONE
                rvGrid.visibility = View.VISIBLE

                val baseEntries = groups.map { group ->
                    val singleSpecificEntry = if (group.entries.size == 1 && !group.allowPackageDefault) {
                        group.entries[0]
                    } else {
                        null
                    }
                    val rawLabel = if (singleSpecificEntry != null) {
                        if (!singleSpecificEntry.label.equals(group.appLabel, ignoreCase = true)) {
                            singleSpecificEntry.label
                        } else {
                            singleSpecificEntry.className.substringAfterLast('.').ifBlank { singleSpecificEntry.shortClassName }
                        }
                    } else {
                        group.appLabel
                    }
                    Triple(group, singleSpecificEntry, rawLabel)
                }
                val repeatedLabels = baseEntries.groupingBy { it.third }.eachCount().filterValues { it > 1 }.keys
                val resolvedEntries = baseEntries.map { (group, singleSpecificEntry, rawLabel) ->
                    val displayLabel = if (rawLabel in repeatedLabels) {
                        "$rawLabel·${vendorTagForPackage(this, group.pkg)}"
                    } else {
                        rawLabel
                    }
                    Triple(group, singleSpecificEntry, displayLabel)
                }

                val chooserOffset = if (includeChooserOption) 1 else 0
                val totalSlots = resolvedEntries.size + chooserOffset
                val shouldCollapse = collapseAfter > 0 && !expandedAll && totalSlots > collapseAfter
                val currentSelectedPkg = selectedPkgProvider?.invoke() ?: selectedPkg
                val visibleEntries = if (!shouldCollapse) {
                    resolvedEntries
                } else {
                    val maxApps = (collapseAfter - 1 - chooserOffset).coerceAtLeast(1)
                    val head = resolvedEntries.take(maxApps)
                    val chosen = currentSelectedPkg?.let { sp -> resolvedEntries.firstOrNull { it.first.pkg == sp } }
                    if (chosen == null || head.any { it.first.pkg == chosen.first.pkg }) {
                        head
                    } else {
                        head.dropLast(1) + chosen
                    }
                }
                val hiddenCount = (resolvedEntries.size - visibleEntries.size).coerceAtLeast(0)

                val cells = ArrayList<RerouteGridCell>(visibleEntries.size + chooserOffset + if (hiddenCount > 0) 1 else 0)
                if (includeChooserOption) {
                    cells.add(RerouteGridCell.Chooser(selected = currentSelectedPkg == JumpRule.REROUTE_CHOOSER))
                }
                for ((group, singleSpecificEntry, displayLabel) in visibleEntries) {
                    cells.add(
                        RerouteGridCell.App(
                            group = group,
                            singleSpecificEntry = singleSpecificEntry,
                            displayLabel = displayLabel,
                            selected = !currentSelectedPkg.isNullOrEmpty() && group.pkg == currentSelectedPkg,
                            badgeText = if (group.entries.size >= 2) "${group.entries.size}" else null
                        )
                    )
                }
                if (hiddenCount > 0) {
                    cells.add(RerouteGridCell.More(hiddenCount))
                }

                val rowCount = (cells.size + 3) / 4
                val maxGridHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                rvGrid.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (rowCount > 3) maxGridHeight else ViewGroup.LayoutParams.WRAP_CONTENT
                )
                gridAdapter.submit(cells)
            }
        }

        var tvRulePreview: TextView? = null
        fun refreshRulePreview() {
            val text = rulePreviewProvider?.invoke().orEmpty()
            tvRulePreview?.let { tv ->
                if (text.isNotEmpty()) {
                    tv.text = text
                    tv.visibility = View.VISIBLE
                } else {
                    tv.visibility = View.GONE
                }
            }
        }

        val useInlineFormula = hasScopeToggle && modeOptions.size >= 2
        var updateScopeChipsFn: (() -> Unit)? = null
        var refreshFooterActionsFn: (() -> Unit)? = null

        if (useInlineFormula) {
            val callerLabel = appMeta.getLabel(scopeCallerPkg!!)
            val callerOnlyText = getString(R.string.jump_scope_caller_only, callerLabel)
            val globalText = getString(R.string.jump_scope_global)
            var activeMode = initialModeIndex.coerceIn(0, modeOptions.lastIndex)
            var preferredScopeCallerOnly = scopeCallerOnly

            fun createDropdownPill(): Triple<LinearLayout, TextView, TextView> {
                val pill = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_chip_selected)
                    setPadding(dp(12), dp(8), dp(9), dp(8))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.96f)
                }
                val tvLabel = TextView(this).apply {
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(onSecondaryContainerColor)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvCaret = TextView(this).apply {
                    text = "▾"
                    textSize = 11.5f
                    setTextColor(onSecondaryContainerColor)
                    includeFontPadding = false
                }
                pill.addView(tvLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                pill.addView(
                    tvCaret,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(4)
                    }
                )
                return Triple(pill, tvLabel, tvCaret)
            }

            val (scopePill, tvScopeLabel, tvScopeCaret) = createDropdownPill()
            val (modePill, tvModeLabel, _) = createDropdownPill()
            val arrowView = ImageView(this).apply {
                setImageResource(R.drawable.ic_arrow_forward_small)
                setColorFilter(secondaryColor)
            }

            fun isScopeLocked(): Boolean = activeMode in scopeLockedModes

            fun updateFormulaRow() {
                val locked = isScopeLocked()
                tvScopeLabel.text = if (scopeCallerOnly || locked) callerOnlyText else globalText
                tvScopeCaret.visibility = if (locked) View.GONE else View.VISIBLE
                scopePill.isEnabled = !locked
                scopePill.isClickable = !locked
                scopePill.setBackgroundResource(if (locked) R.drawable.bg_chip_unselected else R.drawable.bg_chip_selected)
                tvScopeLabel.setTextColor(if (locked) secondaryColor else onSecondaryContainerColor)
                tvScopeLabel.typeface = if (locked) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
                tvModeLabel.text = modeOptions[activeMode]
            }
            updateScopeChipsFn = {
                preferredScopeCallerOnly = scopeCallerOnly
                updateFormulaRow()
            }

            fun applyScopeSelection(newCallerOnly: Boolean) {
                preferredScopeCallerOnly = newCallerOnly
                if (scopeCallerOnly != newCallerOnly) {
                    scopeCallerOnly = newCallerOnly
                    updateFormulaRow()
                    onScopeChanged?.invoke(newCallerOnly)
                    refreshFooterActionsFn?.invoke()
                    refreshRulePreview()
                    renderCandidates(filterForScope(allLoadedGroups, newCallerOnly), true)
                }
            }

            scopePill.setOnClickListener { anchor ->
                if (isScopeLocked()) return@setOnClickListener
                anchor.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                showPopupMenuItems(
                    anchor = anchor,
                    items = listOf(
                        PopupMenuItem(
                            label = callerOnlyText,
                            checked = scopeCallerOnly,
                            action = { applyScopeSelection(true) }
                        ),
                        PopupMenuItem(
                            label = globalText,
                            checked = !scopeCallerOnly,
                            action = { applyScopeSelection(false) }
                        )
                    ),
                    alignStart = true
                )
            }

            modePill.setOnClickListener { anchor ->
                anchor.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                showPopupMenuItems(
                    anchor = anchor,
                    items = modeOptions.mapIndexed { idx, label ->
                        PopupMenuItem(
                            label = label,
                            checked = idx == activeMode,
                            action = {
                                if (activeMode != idx) {
                                    activeMode = idx
                                    val locked = isScopeLocked()
                                    val desiredScope = if (locked) true else preferredScopeCallerOnly
                                    val scopeChanged = scopeCallerOnly != desiredScope
                                    scopeCallerOnly = desiredScope
                                    updateFormulaRow()
                                    onModeChanged?.invoke(idx)
                                    if (scopeChanged) {
                                        onScopeChanged?.invoke(desiredScope)
                                        refreshFooterActionsFn?.invoke()
                                        renderCandidates(filterForScope(allLoadedGroups, desiredScope), true)
                                    } else {
                                        refreshFooterActionsFn?.invoke()
                                        if (selectedPkgProvider != null) {
                                            renderCandidates(filterForScope(allLoadedGroups, scopeCallerOnly), false)
                                        }
                                    }
                                    refreshRulePreview()
                                }
                            }
                        )
                    },
                    alignStart = false
                )
            }

            updateFormulaRow()
            val formulaRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            formulaRow.addView(scopePill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            formulaRow.addView(
                arrowView,
                LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                    marginStart = dp(6)
                    marginEnd = dp(6)
                }
            )
            formulaRow.addView(modePill, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            sheetRoot.addView(
                formulaRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                    topMargin = dp(12)
                }
            )
        } else {
            if (hasScopeToggle) {
                val callerLabel = appMeta.getLabel(scopeCallerPkg!!)
                val scopeRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                lateinit var chipCallerOnly: TextView
                lateinit var chipGlobal: TextView

                val updater = {
                    chipCallerOnly.setBackgroundResource(if (scopeCallerOnly) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
                    chipCallerOnly.setTextColor(if (scopeCallerOnly) onSecondaryContainerColor else secondaryColor)
                    chipCallerOnly.typeface = if (scopeCallerOnly) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

                    chipGlobal.setBackgroundResource(if (!scopeCallerOnly) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
                    chipGlobal.setTextColor(if (!scopeCallerOnly) onSecondaryContainerColor else secondaryColor)
                    chipGlobal.typeface = if (!scopeCallerOnly) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                }
                updateScopeChipsFn = updater

                chipCallerOnly = TextView(this).apply {
                    text = getString(R.string.jump_scope_caller_only, callerLabel)
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.96f)
                    setOnClickListener {
                        if (!scopeCallerOnly) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            scopeCallerOnly = true
                            updater()
                            onScopeChanged?.invoke(true)
                            refreshFooterActionsFn?.invoke()
                            refreshRulePreview()
                            renderCandidates(filterForScope(allLoadedGroups, true), true)
                        }
                    }
                }
                chipGlobal = TextView(this).apply {
                    setText(R.string.jump_scope_global)
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.96f)
                    setOnClickListener {
                        if (scopeCallerOnly) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            scopeCallerOnly = false
                            updater()
                            onScopeChanged?.invoke(false)
                            refreshFooterActionsFn?.invoke()
                            refreshRulePreview()
                            renderCandidates(filterForScope(allLoadedGroups, false), true)
                        }
                    }
                }
                scopeRow.addView(chipCallerOnly, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                })
                scopeRow.addView(chipGlobal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                updater()
                sheetRoot.addView(
                    scopeRow,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        leftMargin = dp(4)
                        rightMargin = dp(4)
                        topMargin = dp(12)
                    }
                )
            }

            if (modeOptions.size >= 2) {
                var activeMode = initialModeIndex.coerceIn(0, modeOptions.lastIndex)
                val modeRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val modeViews = ArrayList<TextView>(modeOptions.size)
                fun updateModeChips() {
                    modeViews.forEachIndexed { idx, view ->
                        val sel = idx == activeMode
                        view.setBackgroundResource(if (sel) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
                        view.setTextColor(if (sel) onSecondaryContainerColor else secondaryColor)
                        view.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    }
                }
                modeOptions.forEachIndexed { idx, label ->
                    val chip = TextView(this).apply {
                        text = label
                        textSize = 12.5f
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(dp(10), dp(7), dp(10), dp(7))
                        isClickable = true
                        isFocusable = true
                        attachHyperPressEffect(0.96f)
                        setOnClickListener {
                            if (activeMode != idx) {
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                activeMode = idx
                                updateModeChips()
                                onModeChanged?.invoke(idx)
                                refreshFooterActionsFn?.invoke()
                                if (selectedPkgProvider != null) {
                                    renderCandidates(filterForScope(allLoadedGroups, scopeCallerOnly), false)
                                }
                                refreshRulePreview()
                            }
                        }
                    }
                    modeViews.add(chip)
                    modeRow.addView(
                        chip,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (idx > 0) marginStart = dp(8)
                        }
                    )
                }
                updateModeChips()
                sheetRoot.addView(
                    modeRow,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        leftMargin = dp(4)
                        rightMargin = dp(4)
                        topMargin = dp(12)
                    }
                )
            }
        }

        if (!useInlineFormula && rulePreviewProvider != null) {
            tvRulePreview = TextView(this).apply {
                textSize = 12f
                setTextColor(secondaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            sheetRoot.addView(
                tvRulePreview,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(6)
                    rightMargin = dp(6)
                    topMargin = dp(10)
                }
            )
            refreshRulePreview()
        }

        sheetRoot.addView(
            View(this).apply { setBackgroundColor(dividerColor) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
                topMargin = dp(14)
                bottomMargin = dp(12)
            }
        )

        sheetRoot.addView(contentSlot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (footerActions.isNotEmpty()) {
            val footerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val footerButtons = ArrayList<Pair<TextView, RerouteFooterAction>>(footerActions.size)
            fun bindFooterButtonStyle(btn: TextView, action: RerouteFooterAction, checked: Boolean) {
                val color = when {
                    action.destructive -> dangerColor
                    action.warning -> warningColor
                    checked -> accentColor
                    else -> primaryColor
                }
                val bgRes = when {
                    checked && action.destructive -> R.drawable.bg_badge_blocked
                    checked && action.warning -> R.drawable.bg_badge_asked
                    checked -> R.drawable.bg_chip_selected
                    else -> R.drawable.bg_btn_sheet_neutral
                }
                btn.text = if (checked && (action.warning || action.destructive)) {
                    "✓ ${action.label}"
                } else {
                    action.label
                }
                btn.typeface = if (checked || action.destructive || action.warning) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                btn.setTextColor(color)
                btn.setBackgroundResource(bgRes)
            }
            footerActions.forEachIndexed { idx, action ->
                val btn = TextView(this).apply {
                    textSize = 13.5f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(8), 0, dp(8), 0)
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.97f)
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        hasPicked = true
                        dialog.dismiss()
                        action.onClick()
                    }
                }
                val initialChecked = footerCheckedProvider?.invoke(idx) ?: action.checked
                bindFooterButtonStyle(btn, action, initialChecked)
                footerButtons.add(btn to action)
                footerRow.addView(
                    btn,
                    LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                        if (idx > 0) marginStart = dp(8)
                    }
                )
            }
            refreshFooterActionsFn = {
                footerButtons.forEachIndexed { idx, (btn, action) ->
                    val checked = footerCheckedProvider?.invoke(idx) ?: action.checked
                    bindFooterButtonStyle(btn, action, checked)
                }
            }
            sheetRoot.addView(
                footerRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                    topMargin = dp(14)
                }
            )
        }

        val scoped = filterForScope(allLoadedGroups, scopeCallerOnly)
        if (hasScopeToggle && scopeCallerOnly && scoped.isEmpty() && !includeChooserOption && footerActions.isEmpty() && allLoadedGroups.isNotEmpty()) {
            scopeCallerOnly = false
            updateScopeChipsFn?.invoke()
            onScopeChanged?.invoke(false)
            refreshFooterActionsFn?.invoke()
            refreshRulePreview()
            renderCandidates(allLoadedGroups, false)
        } else {
            onScopeChanged?.invoke(scopeCallerOnly)
            refreshFooterActionsFn?.invoke()
            renderCandidates(scoped, false)
        }

        onDialogReady?.invoke(dialog)
        showHyperDockedSheet(dialog, contentRoot = sheetRoot)
    }

    // 统一先在后台线程轻量查询候选（零图标预解码，约 20ms），拿到确切行数后再按最终高度一步干脆展开，杜绝半截二次跳变
    val reqSeq = reroutePickerRequestSeq.incrementAndGet()
    val queryExcludeCaller = if (hasScopeToggle) "" else excludeCallerPkg
    AppMetaCache.bgExecutor.execute {
        val res = queryRerouteCandidates(
            context = applicationContext,
            appMeta = appMeta,
            probeIntent = probeIntent,
            excludeCallerPkg = queryExcludeCaller,
            excludeOriginalTargetPkg = excludeOriginalTargetPkg,
            excludeOriginalTargetClass = excludeOriginalTargetClass,
            includeWebBrowsers = includeWebBrowsers,
            fallbackBrowsersForUnmatchedPkg = if (fallbackBrowsersIfSelectedUnmatched) selectedPkg else null
        )
        AppMetaCache.mainHandler.post {
            if (isFinishing || isDestroyed || reqSeq != reroutePickerRequestSeq.get()) return@post
            val scoped = filterForScope(res.groups, scopeCallerOnly)
            val hasAny = scoped.isNotEmpty() ||
                (hasScopeToggle && res.groups.isNotEmpty()) ||
                includeChooserOption ||
                footerActions.isNotEmpty()
            if (!hasAny) {
                onNoCandidates?.invoke()
            } else {
                openSheet(preloadedResult = res)
            }
        }
    }
}
