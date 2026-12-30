package io.github.yilink.waygate

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.webkit.MimeTypeMap
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.materialswitch.MaterialSwitch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class JumpGuardActivity : AppCompatActivity() {

    private enum class EventFilter {
        ALL, BLOCKED, ASKED, REROUTED, SCHEME, WEB
    }

    private enum class RuleFilter {
        ALL, WEB, PICKER_FILE, APK, SCHEME, APP_JUMP, DISABLED
    }

    private companion object {
        const val TAB_TIMELINE = 0
        const val TAB_RULES = 1
        const val TAB_SETTINGS = 2
        const val HEARTBEAT_INTERVAL_MS = 3_000L
        const val PREFS_NAME = "waygate_ui_prefs"
        const val PREF_HIDE_TIMELINE_NOISE = "jump_hide_noise"
        const val STATE_CURRENT_TAB = "state_current_tab"
    }

    private lateinit var appMeta: AppMetaCache
    private lateinit var adapter: JumpGuardAdapter
    private lateinit var headerBar: View
    private lateinit var tvTitle: TextView
    private lateinit var btnSearch: View
    private lateinit var btnRefresh: View
    private lateinit var btnAddRule: View
    private lateinit var btnMore: View
    private lateinit var searchBox: View
    private lateinit var etSearch: EditText
    private lateinit var rvList: RecyclerView
    private lateinit var emptyView: View
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySub: TextView
    private lateinit var filterScroll: HorizontalScrollView
    private lateinit var filterChipContainer: LinearLayout
    private lateinit var summaryBar: View
    private lateinit var dotLive: View
    private lateinit var tvSummary: TextView
    private lateinit var tvSummaryAction: TextView
    private lateinit var settingsScroll: ScrollView
    private lateinit var settingsContainer: LinearLayout
    private lateinit var bottomNav: BottomNavigationView

    // 设置页持久化控件引用，避免切换开关时重建视图打断动画
    private var settingsBuilt = false
    private var bindingSettings = false
    private lateinit var settingsStatusCard: LinearLayout
    private lateinit var ivSettingsStatusIcon: ImageView
    private lateinit var ivSettingsStatusChevron: ImageView
    private lateinit var tvSettingsStatusTitle: TextView
    private lateinit var tvSettingsStatusSub: TextView
    private lateinit var swSettingGuard: MaterialSwitch
    private lateinit var swSettingUnwrap: MaterialSwitch
    private lateinit var swSettingToast: MaterialSwitch
    private lateinit var swSettingMonitor: MaterialSwitch
    private lateinit var swSettingNoise: MaterialSwitch
    private lateinit var swSettingDebug: MaterialSwitch

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentTab = TAB_TIMELINE
    private var currentFilter = EventFilter.ALL
    private var currentRuleFilter = RuleFilter.ALL
    private var searchOpen = false
    private var searchQuery = ""
    private var hideTimelineNoise = true
    private var ruleConfig: GuardConfig = GuardConfig()
    private var allEvents: List<JumpEvent> = emptyList()
    private val filterChipViews = LinkedHashMap<EventFilter, TextView>()
    private val ruleChipViews = LinkedHashMap<RuleFilter, TextView>()
    private var chipMode = -1
    private var lastRuleChipSignature = ""
    private val fullTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

    private val searchBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeSearch()
    }

    private val pickerTestLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val uriSummary = when {
            result.resultCode != RESULT_OK || data == null -> null
            data.data != null -> data.data.toString()
            data.clipData != null && data.clipData!!.itemCount > 0 ->
                "${data.clipData!!.itemCount} items (${data.clipData!!.getItemAt(0).uri})"
            else -> null
        }
        if (uriSummary != null) {
            Toast.makeText(this, getString(R.string.jump_test_picker_result, uriSummary), Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, R.string.jump_test_picker_canceled, Toast.LENGTH_SHORT).show()
        }
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val ok = runCatching {
            val json = GuardBackup.exportToJson(GuardStore.load(this))
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            } ?: error("Cannot open output stream")
        }.isSuccess
        Toast.makeText(
            this,
            if (ok) R.string.backup_toast_export_ok else R.string.backup_toast_export_failed,
            Toast.LENGTH_SHORT
        ).show()
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val text = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull()
        val parsed = text?.let { GuardBackup.parseBackupJson(it) }
        if (parsed == null) {
            Toast.makeText(this, R.string.backup_toast_import_invalid, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val imported = parsed.config
        val current = GuardStore.load(this)
        val preview = GuardBackup.previewImport(current, imported, parsed.skippedRuleCount)
        val baseMsg = getString(
            R.string.backup_import_preview_msg,
            preview.totalImportedRules,
            preview.newRulesCount,
            preview.duplicateRulesCount
        )
        val finalMsg = if (preview.skippedInvalidCount > 0) {
            "$baseMsg\n\n${getString(R.string.backup_import_skipped_note, preview.skippedInvalidCount)}"
        } else {
            baseMsg
        }
        showHyperConfirmSheet(
            title = getString(R.string.backup_import_preview_title),
            message = finalMsg,
            positiveText = getString(R.string.backup_action_merge),
            negativeText = getString(R.string.action_cancel),
            secondaryActionText = getString(R.string.backup_action_replace),
            onSecondaryAction = {
                updateConfig(GuardBackup.replace(GuardStore.load(this), imported))
                Toast.makeText(
                    this,
                    getString(R.string.backup_toast_import_replaced, imported.jumpRules.size),
                    Toast.LENGTH_SHORT
                ).show()
            }
        ) {
            updateConfig(GuardBackup.merge(GuardStore.load(this), imported))
            Toast.makeText(
                this,
                getString(R.string.backup_toast_import_merged, preview.newRulesCount),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val eventsUpdatedObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            val latest = JumpEventCache.snapshot()
            if (latest == allEvents) return
            allEvents = latest
            if (currentTab == TAB_TIMELINE) {
                render()
            }
        }
    }

    private val rulesChangedObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            val latest = GuardStore.load(this@JumpGuardActivity)
            if (latest == ruleConfig) return
            ruleConfig = latest
            render()
        }
    }

    private val syncHeartbeat = object : Runnable {
        override fun run() {
            requestEventsSync()
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupHyperEdgeToEdge()
        setContentView(R.layout.activity_jump_guard)

        appMeta = AppMetaCache(this)
        appMeta.warmUpLauncherAppsAsync()
        if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt(STATE_CURRENT_TAB, TAB_TIMELINE)
        }
        hideTimelineNoise = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(PREF_HIDE_TIMELINE_NOISE, true)
        ruleConfig = GuardStore.load(this)
        allEvents = JumpEventCache.snapshot()

        val root = findViewById<View>(R.id.jumpGuardRoot)
        headerBar = findViewById(R.id.headerBar)
        tvTitle = findViewById(R.id.tvTitle)
        btnSearch = findViewById(R.id.btnSearch)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnAddRule = findViewById(R.id.btnAddRule)
        btnMore = findViewById(R.id.btnMore)
        searchBox = findViewById(R.id.searchBox)
        etSearch = findViewById(R.id.etSearch)
        rvList = findViewById(R.id.rvList)
        emptyView = findViewById(R.id.emptyView)
        tvEmptyTitle = findViewById(R.id.tvEmptyTitle)
        tvEmptySub = findViewById(R.id.tvEmptySub)
        filterScroll = findViewById(R.id.filterScroll)
        filterChipContainer = findViewById(R.id.filterChipContainer)
        summaryBar = findViewById(R.id.summaryBar)
        dotLive = findViewById(R.id.dotLive)
        tvSummary = findViewById(R.id.tvSummary)
        tvSummaryAction = findViewById(R.id.tvSummaryAction)
        settingsScroll = findViewById(R.id.settingsScroll)
        settingsContainer = findViewById(R.id.settingsContainer)
        bottomNav = findViewById(R.id.bottomNav)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.hyperSystemAndCutoutInsets()
            view.setPadding(bars.left, bars.top, bars.right, 0)
            insets
        }

        onBackPressedDispatcher.addCallback(this, searchBackCallback)

        btnSearch.setOnClickListener { openSearch() }
        findViewById<View>(R.id.btnCloseSearch).setOnClickListener { closeSearch() }
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val next = s?.toString().orEmpty().trim()
                if (next != searchQuery) {
                    searchQuery = next
                    render()
                }
            }
        })
        btnRefresh.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            v.animate().rotationBy(360f).setDuration(360L).setInterpolator(HYPER_EASE_OUT).start()
            requestEventsSync()
        }
        btnAddRule.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            showCreateDomainRuleSheet()
        }
        btnMore.setOnClickListener { anchor -> showMoreMenu(anchor) }

        val initialNavId = when (currentTab) {
            TAB_RULES -> R.id.nav_rules
            TAB_SETTINGS -> R.id.nav_settings
            else -> R.id.nav_timeline
        }
        if (bottomNav.selectedItemId != initialNavId) {
            bottomNav.selectedItemId = initialNavId
        }
        setupBottomNav()

        adapter = JumpGuardAdapter(
            appMeta = appMeta,
            onEventClick = { event -> showEventActionSheet(event) },
            onDefaultKindClick = { kind -> showDefaultKindSheet(kind) },
            onRuleToggle = { entry, enabled ->
                val ids = entry.rules.map { it.id }.toHashSet()
                mutateConfig { cfg ->
                    cfg.copy(
                        jumpRules = cfg.jumpRules.map {
                            if (it.id in ids) it.copy(enabled = enabled) else it
                        }
                    )
                }
            },
            onRuleClick = { entry ->
                val kind = entry.defaultKind
                if (kind != null && entry.enabled) {
                    showDefaultKindPicker(kind, entry.primary.callerPkg)
                } else {
                    showRuleActionSheet(entry.primary)
                }
            }
        )

        rvList.layoutManager = LinearLayoutManager(this)
        rvList.itemAnimator = null
        rvList.adapter = adapter
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CURRENT_TAB, currentTab)
    }

    override fun onResume() {
        super.onResume()
        ruleConfig = GuardStore.load(this)
        allEvents = JumpEventCache.snapshot()
        render()
        contentResolver.registerContentObserver(
            ModuleConstants.EVENTS_UPDATED_URI,
            false,
            eventsUpdatedObserver
        )
        contentResolver.registerContentObserver(
            ModuleConstants.CONTENT_URI,
            true,
            rulesChangedObserver
        )
        mainHandler.removeCallbacks(syncHeartbeat)
        mainHandler.post(syncHeartbeat)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(syncHeartbeat)
        runCatching { contentResolver.unregisterContentObserver(eventsUpdatedObserver) }
        runCatching { contentResolver.unregisterContentObserver(rulesChangedObserver) }
    }

    private fun setupBottomNav() {
        bottomNav.setOnItemSelectedListener { item ->
            val targetTab = when (item.itemId) {
                R.id.nav_timeline -> TAB_TIMELINE
                R.id.nav_rules -> TAB_RULES
                R.id.nav_settings -> TAB_SETTINGS
                else -> return@setOnItemSelectedListener false
            }
            switchTab(targetTab)
            true
        }
        bottomNav.setOnItemReselectedListener { item ->
            if (item.itemId == R.id.nav_timeline || item.itemId == R.id.nav_rules) {
                rvList.smoothScrollToPosition(0)
            } else if (item.itemId == R.id.nav_settings) {
                settingsScroll.smoothScrollTo(0, 0)
            }
        }
    }

    private fun switchTab(newTab: Int) {
        if (currentTab == newTab) {
            if (newTab != TAB_SETTINGS) rvList.smoothScrollToPosition(0)
            return
        }
        currentTab = newTab
        bottomNav.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (newTab == TAB_SETTINGS && searchOpen) {
            closeSearch()
        } else if (searchOpen) {
            etSearch.setHint(
                if (newTab == TAB_TIMELINE) R.string.jump_search_events_hint else R.string.jump_search_rules_hint
            )
        }
        render()
        if (newTab != TAB_SETTINGS) {
            rvList.scrollToPosition(0)
        }
    }

    private fun showMoreMenu(anchor: View) {
        val items = when (currentTab) {
            TAB_TIMELINE -> listOf(
                PopupMenuItem(getString(R.string.menu_jump_test)) { showTestJumpSheet() },
                PopupMenuItem(getString(R.string.menu_jump_stats)) { showTopJumpersSheet() },
                PopupMenuItem(
                    label = getString(R.string.menu_jump_clear),
                    enabled = allEvents.isNotEmpty(),
                    destructive = true
                ) { clearTimeline() }
            )
            TAB_RULES -> listOf(
                PopupMenuItem(getString(R.string.menu_jump_add_domain_rule)) { showCreateDomainRuleSheet() },
                PopupMenuItem(
                    label = getString(R.string.menu_jump_clear_rules),
                    enabled = ruleConfig.jumpRules.isNotEmpty(),
                    destructive = true
                ) { confirmClearAllRules() }
            )
            else -> emptyList()
        }
        if (items.isNotEmpty()) showPopupMenuItems(anchor, items)
    }

    private fun showModuleStatusDialog() {
        requestEventsSync()
        val caps = GuardStore.getHookCapabilities(this)
        val okText = getString(R.string.status_state_ok)
        val inactiveText = getString(R.string.status_state_inactive)
        val unavailText = getString(R.string.status_state_unavailable)

        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val okColor = ContextCompat.getColor(this, R.color.hyper_success)
        val warnColor = ContextCompat.getColor(this, R.color.hyper_warning)
        val errColor = md3Error()
        val dividerColor = md3OutlineVariant()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(20))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                setText(R.string.status_dialog_title)
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        header.addView(
            TextView(this).apply {
                text = "v${BuildConfig.VERSION_NAME}"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(this@JumpGuardActivity.md3OnSecondaryContainer())
                setBackgroundResource(R.drawable.bg_chip_selected)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        )

        val rowsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_code_box)
            setPadding(dp(14), dp(4), dp(14), dp(4))
        }

        val items = listOf(
            Triple(
                getString(R.string.status_row_framework),
                if (caps.activeSinceBoot) okText else inactiveText,
                if (caps.activeSinceBoot) okColor else errColor
            ),
            Triple(
                getString(R.string.status_row_stage1),
                if (caps.resolveActivityHooked) okText else if (caps.activeSinceBoot) unavailText else inactiveText,
                if (caps.resolveActivityHooked) okColor else if (caps.activeSinceBoot) warnColor else errColor
            ),
            Triple(
                getString(R.string.status_row_stage2),
                if (caps.executeRequestHooked) okText else if (caps.activeSinceBoot) unavailText else inactiveText,
                if (caps.executeRequestHooked) okColor else if (caps.activeSinceBoot) warnColor else errColor
            ),
            Triple(
                getString(R.string.status_row_chooser),
                if (caps.queryActivitiesHooked) okText else if (caps.activeSinceBoot) unavailText else inactiveText,
                if (caps.queryActivitiesHooked) okColor else if (caps.activeSinceBoot) warnColor else errColor
            )
        )
        items.forEachIndexed { idx, (label, value, color) ->
            if (idx > 0) {
                rowsCard.addView(
                    View(this).apply { setBackgroundColor(dividerColor) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                )
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(11), 0, dp(11))
            }
            row.addView(
                TextView(this).apply {
                    text = label
                    textSize = 14f
                    setTextColor(primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(
                TextView(this).apply {
                    text = value
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(color)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(12)
                }
            )
            rowsCard.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(rowsCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(
            TextView(this).apply {
                setText(R.string.status_scope_note)
                textSize = 12.5f
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        val onPrimaryColor = md3OnPrimary()
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnGotIt = TextView(this).apply {
            setText(R.string.action_got_it)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_btn_sheet_neutral)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener { dialog.dismiss() }
        }
        val btnCopyDiag = TextView(this).apply {
            setText(R.string.action_diagnostics)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_intro_btn)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener { v ->
                openDiagnosticsPreview(v, dialog)
            }
        }
        btnRow.addView(btnGotIt, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) })
        btnRow.addView(btnCopyDiag, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
        )

        showHyperDockedSheet(dialog, contentRoot = root)
    }

    private fun openDiagnosticsPreview(triggerView: View, dialog: AlertDialog) {
        triggerView.isEnabled = false
        triggerView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val appCtx = applicationContext
        val cfgSnapshot = ruleConfig
        val eventsSnapshot = JumpEventCache.snapshot().ifEmpty { allEvents }
        AppMetaCache.bgExecutor.execute {
            val snapshot = GuardDiagnostics.collectSnapshot(
                context = appCtx,
                config = cfgSnapshot,
                events = eventsSnapshot
            )
            AppMetaCache.mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                dialog.dismiss()
                showDiagnosticsPreviewDialog(snapshot)
            }
        }
    }

    private fun showDiagnosticsPreviewDialog(snapshot: GuardDiagSnapshot) {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val onPrimaryColor = md3OnPrimary()

        val recentCount = snapshot.recentEvents.size.coerceAtMost(GuardDiagnostics.MAX_REPORT_EVENTS)
        val hasEvents = recentCount > 0
        var includeEvents = hasEvents
        var currentReport = GuardDiagnostics.formatReport(snapshot, includeRecentEvents = !hasEvents || includeEvents)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            setPadding(dp(22), dp(12), dp(22), dp(22))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )

        root.addView(
            TextView(this).apply {
                setText(R.string.diag_preview_title)
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        val previewText = TextView(this).apply {
            text = currentReport
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(primaryColor)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextIsSelectable(true)
        }

        val toggleDescView = TextView(this).apply {
            text = when {
                !hasEvents -> getString(R.string.diag_include_events_empty)
                includeEvents -> getString(R.string.diag_include_events_desc, recentCount)
                else -> getString(R.string.diag_include_events_omitted)
            }
            textSize = 12.5f
            setTextColor(secondaryColor)
        }
        val toggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_code_box)
            clipToOutline = true
            setPadding(dp(14), dp(10), dp(14), dp(10))
            if (hasEvents) {
                foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
            } else {
                alpha = 0.65f
            }
        }
        val toggleTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toggleTextCol.addView(TextView(this).apply {
            setText(R.string.diag_include_events_title)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
        })
        toggleTextCol.addView(
            toggleDescView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        )
        val swIncludeEvents = MaterialSwitch(this).apply {
            isChecked = includeEvents
            isEnabled = hasEvents
            setOnCheckedChangeListener { buttonView, isChecked ->
                buttonView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                includeEvents = isChecked
                currentReport = GuardDiagnostics.formatReport(snapshot, includeRecentEvents = isChecked)
                previewText.text = currentReport
                toggleDescView.text = if (isChecked) {
                    getString(R.string.diag_include_events_desc, recentCount)
                } else {
                    getString(R.string.diag_include_events_omitted)
                }
            }
        }
        if (hasEvents) {
            toggleRow.setOnClickListener { swIncludeEvents.toggle() }
        }
        toggleRow.addView(toggleTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toggleRow.addView(
            swIncludeEvents,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            }
        )
        root.addView(
            toggleRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        val maxPreviewH = (windowManager.currentWindowMetrics.bounds.height() * 0.40f)
            .toInt()
            .coerceIn(dp(150), dp(360))
        val previewScroll = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxPreviewH, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedHeightSpec)
            }
        }.apply {
            setBackgroundResource(R.drawable.bg_code_box)
            clipToOutline = true
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                previewText,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        root.addView(
            previewScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            TextView(this).apply {
                setText(R.string.diag_preview_disclaimer)
                textSize = 12f
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        val dialog = AlertDialog.Builder(this).setView(root).create()

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = TextView(this).apply {
            setText(R.string.action_cancel)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_btn_sheet_neutral)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener { dialog.dismiss() }
        }
        val btnCopy = TextView(this).apply {
            setText(R.string.action_copy_diagnostics)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_intro_btn)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                runCatching {
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Waygate Diagnostics", currentReport))
                }
                Toast.makeText(
                    this@JumpGuardActivity,
                    R.string.toast_diagnostics_copied,
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) })
        btnRow.addView(btnCopy, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        )

        showHyperDockedSheet(dialog, contentRoot = root)
    }

    private fun showAboutDialog() {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val accentColor = md3Primary()
        val dividerColor = md3OutlineVariant()
        val okColor = ContextCompat.getColor(this, R.color.hyper_success)
        val warnColor = ContextCompat.getColor(this, R.color.hyper_warning)
        val errColor = md3Error()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(24))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ImageView(this).apply {
                setImageResource(R.mipmap.ic_launcher_round)
                scaleType = ImageView.ScaleType.FIT_CENTER
            },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) }
        )
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            TextView(this).apply {
                setText(R.string.app_name)
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        titleRow.addView(
            TextView(this).apply {
                text = "v${BuildConfig.VERSION_NAME}"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(this@JumpGuardActivity.md3OnSecondaryContainer())
                setBackgroundResource(R.drawable.bg_chip_selected)
                setPadding(dp(9), dp(3), dp(9), dp(3))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        titleCol.addView(titleRow)
        titleCol.addView(
            TextView(this).apply {
                setText(R.string.about_tagline)
                textSize = 12.5f
                setTextColor(secondaryColor)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(3)
            }
        )
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(
            header,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        fun copyRepoUrl(toastRes: Int = R.string.about_repo_copied) {
            runCatching {
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("Waygate GitHub", ModuleConstants.REPO_URL))
            }
            Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show()
        }

        fun openRepoUrl() {
            val opened = runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ModuleConstants.REPO_URL)))
            }.isSuccess
            if (opened) {
                dialog.dismiss()
            } else {
                copyRepoUrl(R.string.about_open_repo_failed)
            }
        }

        val groupCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_code_box)
            clipToOutline = true
        }

        fun addGroupRow(
            iconRes: Int,
            iconTint: Int,
            titleRes: Int,
            subtitle: String,
            trailingRes: Int,
            onClick: () -> Unit,
            onLongClick: (() -> Unit)? = null
        ) {
            if (groupCard.childCount > 0) {
                groupCard.addView(
                    View(this).apply { setBackgroundColor(dividerColor) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(14)
                        marginEnd = dp(14)
                    }
                )
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener { v ->
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
                if (onLongClick != null) {
                    setOnLongClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onLongClick()
                        true
                    }
                }
            }
            row.addView(
                ImageView(this).apply {
                    setImageResource(iconRes)
                    setColorFilter(iconTint)
                },
                LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) }
            )
            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(
                TextView(this).apply {
                    setText(titleRes)
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            textCol.addView(
                TextView(this).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            )
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(
                ImageView(this).apply {
                    setImageResource(trailingRes)
                    setColorFilter(secondaryColor)
                },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(10) }
            )
            groupCard.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        addGroupRow(
            iconRes = R.drawable.ic_opt_link,
            iconTint = accentColor,
            titleRes = R.string.about_github_title,
            subtitle = ModuleConstants.REPO_DISPLAY,
            trailingRes = R.drawable.ic_open_with,
            onClick = { openRepoUrl() },
            onLongClick = { copyRepoUrl() }
        )

        val caps = GuardStore.getHookCapabilities(this)
        val okHookCount = listOf(
            caps.activeSinceBoot,
            caps.resolveActivityHooked,
            caps.executeRequestHooked,
            caps.queryActivitiesHooked
        ).count { it }
        val (statusSub, statusIconTint) = when {
            !caps.activeSinceBoot -> getString(R.string.about_status_sub_inactive) to errColor
            caps.isDegraded -> getString(R.string.about_status_sub_degraded) to warnColor
            ruleConfig.jumpGuardEnabled -> getString(R.string.about_status_sub_active, okHookCount) to okColor
            else -> getString(R.string.about_status_sub_paused, okHookCount) to secondaryColor
        }
        addGroupRow(
            iconRes = R.drawable.ic_jump_guard,
            iconTint = statusIconTint,
            titleRes = R.string.about_status_title,
            subtitle = statusSub,
            trailingRes = R.drawable.ic_chevron_right,
            onClick = {
                dialog.dismiss()
                showModuleStatusDialog()
            }
        )

        root.addView(groupCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        showHyperDockedSheet(dialog, contentRoot = root)
    }

    private fun confirmClearAllRules() {
        val logicalCount = buildDisplayRuleEntries(ruleConfig.jumpRules).size
        if (logicalCount == 0) return
        showHyperConfirmSheet(
            title = getString(R.string.jump_clear_rules_title),
            message = getString(R.string.jump_clear_rules_msg, logicalCount),
            positiveText = getString(R.string.jump_clear_rules_confirm),
            negativeText = getString(R.string.action_cancel),
            destructive = true
        ) {
            mutateConfig { it.copy(jumpRules = emptyList()) }
            Toast.makeText(this, R.string.jump_toast_rules_cleared, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openSearch() {
        searchOpen = true
        searchBackCallback.isEnabled = true
        headerBar.visibility = View.GONE
        searchBox.visibility = View.VISIBLE
        etSearch.setHint(
            if (currentTab == TAB_TIMELINE) R.string.jump_search_events_hint else R.string.jump_search_rules_hint
        )
        etSearch.requestFocus()
        etSearch.post {
            WindowCompat.getInsetsController(window, etSearch).show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun closeSearch() {
        if (!searchOpen) return
        searchOpen = false
        searchBackCallback.isEnabled = false
        WindowCompat.getInsetsController(window, etSearch).hide(WindowInsetsCompat.Type.ime())
        etSearch.clearFocus()
        if (etSearch.text.isNotEmpty()) {
            etSearch.setText("")
        }
        searchQuery = ""
        searchBox.visibility = View.GONE
        headerBar.visibility = View.VISIBLE
        render()
    }

    private fun setHideTimelineNoise(hide: Boolean) {
        if (hideTimelineNoise == hide) return
        hideTimelineNoise = hide
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_HIDE_TIMELINE_NOISE, hide)
            .apply()
        render()
    }

    private fun isTimelineNoise(event: JumpEvent): Boolean {
        if (event.disposition != JumpDisposition.ALLOWED) return false
        if (event.callerPkg == packageName) return false
        if (event.callerPkg == "android") return true
        if (event.targetPkg == packageName) return true
        return event.action == Intent.ACTION_MAIN && event.dataUri.isEmpty()
    }

    /** 合并连续完全相同的跳转记录（包含 dataUri，避免不同链接被误合并）。 */
    private fun mergeConsecutiveEvents(events: List<JumpEvent>): List<MergedJumpEvent> {
        if (events.isEmpty()) return emptyList()
        val out = ArrayList<MergedJumpEvent>(events.size)
        for (ev in events) {
            val prev = out.lastOrNull()
            if (prev != null &&
                prev.event.callerPkg == ev.callerPkg &&
                prev.event.targetPkg == ev.targetPkg &&
                prev.event.action == ev.action &&
                prev.event.scheme == ev.scheme &&
                prev.event.dataUri == ev.dataUri &&
                prev.event.disposition == ev.disposition &&
                prev.event.reroutedToPkg == ev.reroutedToPkg &&
                prev.event.reroutedToClass == ev.reroutedToClass
            ) {
                out[out.lastIndex] = prev.copy(count = prev.count + 1)
            } else {
                out.add(MergedJumpEvent(ev))
            }
        }
        return out
    }

    private fun matchesEventSearch(event: JumpEvent, q: String): Boolean {
        if (q.isEmpty()) return true
        val callerLabel = appMeta.get(event.callerPkg).label
        val targetLabel = appMeta.get(event.targetPkg).label
        val rerouteLabel = if (event.reroutedToPkg.isNotEmpty()) appMeta.get(event.reroutedToPkg).label else ""
        return callerLabel.contains(q, ignoreCase = true) ||
            targetLabel.contains(q, ignoreCase = true) ||
            rerouteLabel.contains(q, ignoreCase = true) ||
            event.callerPkg.contains(q, ignoreCase = true) ||
            event.targetPkg.contains(q, ignoreCase = true) ||
            event.reroutedToPkg.contains(q, ignoreCase = true) ||
            event.dataUri.contains(q, ignoreCase = true) ||
            event.scheme.contains(q, ignoreCase = true) ||
            event.mimeType.contains(q, ignoreCase = true) ||
            event.action.contains(q, ignoreCase = true)
    }

    private fun matchesRuleSearch(rule: JumpRule, q: String): Boolean {
        if (q.isEmpty()) return true
        val callerLabel = appMeta.get(rule.callerPkg).label
        val targetLabel = if (rule.targetPkg != JumpRule.ANY_PKG) appMeta.get(rule.targetPkg).label else ""
        val rerouteLabel = if (rule.reroutePkg.isNotEmpty()) appMeta.get(rule.reroutePkg).label else ""
        return callerLabel.contains(q, ignoreCase = true) ||
            targetLabel.contains(q, ignoreCase = true) ||
            rerouteLabel.contains(q, ignoreCase = true) ||
            rule.callerPkg.contains(q, ignoreCase = true) ||
            rule.targetPkg.contains(q, ignoreCase = true) ||
            rule.reroutePkg.contains(q, ignoreCase = true) ||
            rule.hostPattern.contains(q, ignoreCase = true) ||
            rule.scheme.contains(q, ignoreCase = true) ||
            rule.mimeMatch.contains(q, ignoreCase = true) ||
            rule.actionMatch.contains(q, ignoreCase = true)
    }

    private fun startOfDay(ts: Long): Long {
        if (ts <= 0L) return 0L
        return java.util.Calendar.getInstance().apply {
            timeInMillis = ts
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun formatDayLabel(dayStart: Long): String {
        if (dayStart <= 0L) return getString(R.string.jump_date_unknown)
        val today = startOfDay(System.currentTimeMillis())
        val oneDay = 24L * 60 * 60 * 1000
        return when {
            dayStart == today -> getString(R.string.jump_date_today)
            today - dayStart in (oneDay - 3_600_000L)..(oneDay + 3_600_000L) -> getString(R.string.jump_date_yesterday)
            else -> {
                val locale = java.util.Locale.getDefault()
                val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdEEE")
                java.text.SimpleDateFormat(pattern, locale).format(java.util.Date(dayStart))
            }
        }
    }

    private fun renderTimelineChips() {
        val selectedText = md3OnSecondaryContainer()
        val secondary = md3OnSurfaceVariant()
        if (chipMode != TAB_TIMELINE || filterChipViews.isEmpty()) {
            chipMode = TAB_TIMELINE
            lastRuleChipSignature = ""
            ruleChipViews.clear()
            filterChipContainer.removeAllViews()
            filterChipViews.clear()
            // 前半为「处理结果」，后半为「请求类型」，中间用竖线分隔
            val specs = listOf(
                EventFilter.ALL to R.string.filter_all,
                EventFilter.REROUTED to R.string.filter_rerouted,
                EventFilter.BLOCKED to R.string.filter_blocked,
                EventFilter.ASKED to R.string.filter_asked,
                EventFilter.WEB to R.string.filter_web,
                EventFilter.SCHEME to R.string.filter_scheme
            )
            specs.forEachIndexed { idx, (filter, labelRes) ->
                if (filter == EventFilter.WEB) {
                    filterChipContainer.addView(
                        View(this).apply { setBackgroundColor(md3OutlineVariant()) },
                        LinearLayout.LayoutParams(dp(1), dp(18)).apply {
                            marginStart = dp(10)
                            marginEnd = dp(2)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    )
                }
                val chip = TextView(this).apply {
                    text = getString(labelRes)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.95f)
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        if (currentFilter != filter) {
                            currentFilter = filter
                            render()
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                filterChipContainer.addView(chip, lp)
                filterChipViews[filter] = chip
            }
            filterScroll.scrollTo(0, 0)
        }
        filterChipViews.forEach { (filter, view) ->
            val selected = filter == currentFilter
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            view.setTextColor(if (selected) selectedText else secondary)
            view.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun renderRuleChips(byCategory: Map<JumpRuleCategory, List<DisplayRuleEntry>>, disabledCount: Int) {
        val specs = ArrayList<Pair<RuleFilter, String>>()
        specs.add(RuleFilter.ALL to getString(R.string.filter_all))
        val catToFilter = listOf(
            JumpRuleCategory.WEB to RuleFilter.WEB,
            JumpRuleCategory.PICKER_FILE to RuleFilter.PICKER_FILE,
            JumpRuleCategory.APK to RuleFilter.APK,
            JumpRuleCategory.SCHEME to RuleFilter.SCHEME,
            JumpRuleCategory.APP_JUMP to RuleFilter.APP_JUMP
        )
        catToFilter.forEach { (cat, filter) ->
            val count = byCategory[cat]?.size ?: 0
            if (count > 0 || currentRuleFilter == filter) {
                specs.add(filter to getString(cat.chipRes, count))
            }
        }
        if (disabledCount > 0 || currentRuleFilter == RuleFilter.DISABLED) {
            specs.add(RuleFilter.DISABLED to getString(R.string.jump_rule_filter_disabled, disabledCount))
        }

        val signature = specs.joinToString("|") { "${it.first.name}:${it.second}" }
        val selectedText = md3OnSecondaryContainer()
        val secondary = md3OnSurfaceVariant()
        if (chipMode != TAB_RULES || signature != lastRuleChipSignature) {
            val modeSwitched = chipMode != TAB_RULES
            chipMode = TAB_RULES
            lastRuleChipSignature = signature
            filterChipViews.clear()
            ruleChipViews.clear()
            filterChipContainer.removeAllViews()
            specs.forEachIndexed { idx, (filter, label) ->
                val chip = TextView(this).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.95f)
                    setOnClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        if (currentRuleFilter != filter) {
                            currentRuleFilter = filter
                            render()
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                filterChipContainer.addView(chip, lp)
                ruleChipViews[filter] = chip
            }
            if (modeSwitched) filterScroll.scrollTo(0, 0)
        }
        ruleChipViews.forEach { (filter, view) ->
            val selected = filter == currentRuleFilter
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            view.setTextColor(if (selected) selectedText else secondary)
            view.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun renderDisabledBannerIfNeeded() {
        val caps = GuardStore.getHookCapabilities(this)
        when {
            !caps.activeSinceBoot -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_fail)
                tvSummary.text = getString(R.string.status_inactive_banner)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.status_details_action)
                tvSummaryAction.setOnClickListener { showModuleStatusDialog() }
            }
            caps.isDegraded -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_checking)
                tvSummary.text = getString(R.string.status_degraded_banner)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.status_details_action)
                tvSummaryAction.setOnClickListener { showModuleStatusDialog() }
            }
            !ruleConfig.jumpGuardEnabled -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_checking)
                tvSummary.text = getString(R.string.jump_summary_disabled)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.jump_summary_enable_action)
                tvSummaryAction.setOnClickListener { mutateConfig { it.copy(jumpGuardEnabled = true) } }
            }
            else -> {
                summaryBar.visibility = View.GONE
            }
        }
    }

    private fun formatDefaultRuleValue(rule: JumpRule?): String = when {
        rule == null -> getString(R.string.jump_default_system)
        rule.action == JumpRuleAction.ALLOW -> getString(R.string.jump_default_keep_original)
        rule.action == JumpRuleAction.BLOCK -> getString(R.string.jump_default_blocked)
        rule.action == JumpRuleAction.ASK -> getString(R.string.jump_default_ask_dialog)
        rule.action == JumpRuleAction.REROUTE && rule.reroutePkg == JumpRule.REROUTE_CHOOSER ->
            getString(R.string.jump_default_ask_chooser)
        else -> appMeta.formatRerouteTarget(rule.reroutePkg, rule.rerouteComponent)
    }

    /** 将「选图片 / 选文件 / 安装包」的底层配对兄弟规则合并为 1 条逻辑卡片，同时严格保留最新时间顺序。 */
    private fun buildDisplayRuleEntries(rules: List<JumpRule>): List<DisplayRuleEntry> {
        val out = ArrayList<DisplayRuleEntry>(rules.size)
        val mergedIndex = HashMap<String, Int>()
        for (rule in rules) {
            val kind = GuardDefaults.kindOf(rule, includeDisabled = true)
            if (kind != null) {
                val key = "${rule.callerPkg}|${kind.name}|${rule.action.name}|${rule.reroutePkg}|${rule.rerouteComponent}|${rule.enabled}"
                val existingIdx = mergedIndex[key]
                if (existingIdx != null) {
                    val prev = out[existingIdx]
                    out[existingIdx] = prev.copy(rules = prev.rules + rule)
                    continue
                }
                mergedIndex[key] = out.size
                out.add(DisplayRuleEntry(primary = rule, rules = listOf(rule), defaultKind = kind))
            } else {
                out.add(DisplayRuleEntry(primary = rule, rules = listOf(rule), defaultKind = null))
            }
        }
        return out
    }

    private fun render() {
        tvTitle.setText(
            when (currentTab) {
                TAB_TIMELINE -> R.string.app_name
                TAB_RULES -> R.string.title_tab_rules
                else -> R.string.title_tab_settings
            }
        )

        btnSearch.visibility = if (currentTab != TAB_SETTINGS) View.VISIBLE else View.GONE
        btnRefresh.visibility = if (currentTab == TAB_TIMELINE) View.VISIBLE else View.GONE
        btnAddRule.visibility = if (currentTab == TAB_RULES) View.VISIBLE else View.GONE
        btnMore.visibility = if (currentTab != TAB_SETTINGS) View.VISIBLE else View.GONE

        when (currentTab) {
            TAB_TIMELINE -> {
                settingsScroll.visibility = View.GONE
                rvList.visibility = View.VISIBLE
                renderTimeline()
            }
            TAB_RULES -> {
                settingsScroll.visibility = View.GONE
                rvList.visibility = View.VISIBLE
                renderRules()
            }
            else -> {
                filterScroll.visibility = View.GONE
                summaryBar.visibility = View.GONE
                rvList.visibility = View.GONE
                emptyView.visibility = View.GONE
                settingsScroll.visibility = View.VISIBLE
                renderSettings()
            }
        }
    }

    private fun buildDefaultStripRow(): JumpGuardRow.DefaultQuickStrip {
        val items = DefaultKind.entries.map { kind ->
            val globalRule = GuardDefaults.ruleFor(ruleConfig, kind, JumpRule.ANY_PKG)
            val exceptions = GuardDefaults.exceptionCallers(ruleConfig, kind).size
            val caption = when {
                globalRule != null && exceptions > 0 ->
                    getString(R.string.jump_default_strip_with_extra, formatDefaultRuleValue(globalRule), exceptions)
                globalRule != null -> formatDefaultRuleValue(globalRule)
                exceptions > 0 -> getString(R.string.jump_default_strip_apps_only, exceptions)
                else -> getString(R.string.jump_default_system)
            }
            DefaultStripItem(
                kind = kind,
                caption = caption,
                active = globalRule != null || exceptions > 0
            )
        }
        return JumpGuardRow.DefaultQuickStrip(items)
    }

    /** 点顶部「选择图片 / 选择文件 / 安装应用包」弹出紧凑贴底管理面板（全局默认 + 单应用例外，含 ALLOW 豁免）。 */
    private fun showDefaultKindSheet(kind: DefaultKind) {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val accentColor = md3Primary()
        val dividerColor = md3OutlineVariant()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(20))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )
        root.addView(
            TextView(this).apply {
                setText(kind.titleRes)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        var rowIdx = 0
        fun addRow(
            icon: android.graphics.drawable.Drawable?,
            title: String,
            value: String,
            highlightValue: Boolean,
            accentTitle: Boolean = false,
            onClick: () -> Unit
        ) {
            if (rowIdx++ > 0) {
                root.addView(
                    View(this).apply { setBackgroundColor(dividerColor) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                )
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(2), dp(10), dp(2), dp(10))
                foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dialog.dismiss()
                    onClick()
                }
            }
            val iconHolder = android.widget.FrameLayout(this)
            val iconSize = if (accentTitle) dp(20) else dp(28)
            iconHolder.addView(
                ImageView(this).apply { setImageDrawable(icon) },
                android.widget.FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
            )
            row.addView(iconHolder, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
            row.addView(
                TextView(this).apply {
                    text = title
                    textSize = 15f
                    setTextColor(if (accentTitle) accentColor else primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (value.isNotEmpty()) {
                row.addView(
                    TextView(this).apply {
                        text = value
                        textSize = 13.5f
                        setTextColor(if (highlightValue) accentColor else secondaryColor)
                        maxWidth = dp(136)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dp(10)
                    }
                )
            }
            row.addView(
                ImageView(this).apply { setImageResource(R.drawable.ic_chevron_right) },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(2) }
            )
            root.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        val globalRule = GuardDefaults.ruleFor(ruleConfig, kind, JumpRule.ANY_PKG)
        val globalIcon = globalRule
            ?.takeIf { it.action == JumpRuleAction.REROUTE && it.reroutePkg != JumpRule.REROUTE_CHOOSER }
            ?.let { appMeta.get(it.reroutePkg).icon }
            ?: ContextCompat.getDrawable(this, kind.iconRes)?.mutate()?.apply {
                setTint(primaryColor)
            }
        addRow(
            icon = globalIcon,
            title = getString(R.string.jump_default_global_title),
            value = formatDefaultRuleValue(globalRule),
            highlightValue = globalRule != null
        ) {
            showDefaultKindPicker(kind, JumpRule.ANY_PKG)
        }

        val exceptionCallers = GuardDefaults.exceptionCallers(ruleConfig, kind)
        for (pkg in exceptionCallers) {
            val meta = appMeta.get(pkg)
            val rule = GuardDefaults.ruleFor(ruleConfig, kind, pkg)
            addRow(
                icon = meta.icon,
                title = meta.label,
                value = formatDefaultRuleValue(rule),
                highlightValue = rule != null && rule.action != JumpRuleAction.ALLOW
            ) {
                showDefaultKindPicker(kind, pkg)
            }
        }

        val addIcon = ContextCompat.getDrawable(this, R.drawable.ic_add)?.mutate()?.apply {
            setTint(accentColor)
        }
        addRow(
            icon = addIcon,
            title = getString(R.string.jump_default_add_app),
            value = "",
            highlightValue = false,
            accentTitle = true
        ) {
            showCallerAppPickerSheet { pickedPkg ->
                showDefaultKindPicker(kind, pickedPkg)
            }
        }

        showHyperDockedSheet(dialog, contentRoot = root)
    }

    private fun showDefaultKindPicker(kind: DefaultKind, callerPkg: String) {
        val isGlobal = callerPkg == JumpRule.ANY_PKG
        val current = GuardDefaults.ruleFor(ruleConfig, kind, callerPkg)
        val global = GuardDefaults.ruleFor(ruleConfig, kind, JumpRule.ANY_PKG)
        val isChooser = current?.action == JumpRuleAction.REROUTE &&
            current.reroutePkg == JumpRule.REROUTE_CHOOSER

        fun saveDefault(action: JumpRuleAction?, pkg: String = "", cls: String = "") {
            mutateConfig { GuardDefaults.apply(it, kind, callerPkg, action, pkg, cls) }
        }

        val footer = ArrayList<RerouteFooterAction>()
        if (isGlobal) {
            footer.add(
                RerouteFooterAction(
                    label = getString(R.string.jump_default_system),
                    checked = current == null
                ) { saveDefault(null) }
            )
            footer.add(
                RerouteFooterAction(
                    label = getString(R.string.jump_default_ask_chooser),
                    checked = isChooser
                ) { saveDefault(JumpRuleAction.REROUTE, JumpRule.REROUTE_CHOOSER) }
            )
        } else {
            val resetLabel = if (global != null) {
                getString(R.string.jump_default_follow_named, formatDefaultRuleValue(global))
            } else {
                getString(R.string.jump_default_system)
            }
            footer.add(
                RerouteFooterAction(
                    label = resetLabel,
                    checked = current == null
                ) { saveDefault(null) }
            )
            if (global != null) {
                footer.add(
                    RerouteFooterAction(
                        label = getString(R.string.jump_default_keep_original),
                        checked = current?.action == JumpRuleAction.ALLOW
                    ) { saveDefault(JumpRuleAction.ALLOW) }
                )
            }
            footer.add(
                RerouteFooterAction(
                    label = getString(R.string.jump_default_ask_chooser),
                    checked = isChooser
                ) { saveDefault(JumpRuleAction.REROUTE, JumpRule.REROUTE_CHOOSER) }
            )
        }

        val who = if (isGlobal) getString(R.string.jump_default_global_title) else appMeta.getLabel(callerPkg)
        showReroutePickerDialog(
            appMeta = appMeta,
            probeIntent = GuardDefaults.probeIntent(kind),
            title = "$who · ${getString(kind.titleRes)}",
            excludeCallerPkg = if (isGlobal) "" else callerPkg,
            includeChooserOption = false,
            selectedPkg = current?.takeIf { it.action == JumpRuleAction.REROUTE && !isChooser }?.reroutePkg,
            collapseAfter = 0,
            footerActions = footer,
            onNoCandidates = {
                Toast.makeText(this, R.string.jump_reroute_no_candidates, Toast.LENGTH_SHORT).show()
            }
        ) { target, _ ->
            saveDefault(JumpRuleAction.REROUTE, target.pkg, target.componentClass)
        }
    }

    private fun renderTimeline() {
        filterScroll.visibility = View.VISIBLE
        renderTimelineChips()

        val byFilter = when (currentFilter) {
            EventFilter.ALL -> allEvents
            EventFilter.BLOCKED -> allEvents.filter { it.disposition == JumpDisposition.BLOCKED }
            EventFilter.ASKED -> allEvents.filter { it.disposition == JumpDisposition.ASKED }
            EventFilter.REROUTED -> allEvents.filter { it.disposition == JumpDisposition.REROUTED }
            EventFilter.SCHEME -> allEvents.filter { it.isCustomScheme }
            EventFilter.WEB -> allEvents.filter { it.isWebLink }
        }
        val searched = if (searchQuery.isEmpty()) byFilter else byFilter.filter { matchesEventSearch(it, searchQuery) }
        val allowNoiseFold = currentFilter == EventFilter.ALL && searchQuery.isEmpty()
        val visible = if (allowNoiseFold && hideTimelineNoise) {
            searched.filterNot { isTimelineNoise(it) }
        } else {
            searched
        }
        val merged = mergeConsecutiveEvents(visible)

        // 仅在异常 / 停用 / 暂停时显示状态警示条，正常运行时隐藏以减少首屏层级
        val caps = GuardStore.getHookCapabilities(this)
        when {
            !caps.activeSinceBoot -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_fail)
                tvSummary.text = getString(R.string.status_inactive_banner)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.status_details_action)
                tvSummaryAction.setOnClickListener { showModuleStatusDialog() }
            }
            caps.isDegraded -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_checking)
                tvSummary.text = getString(R.string.status_degraded_banner)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.status_details_action)
                tvSummaryAction.setOnClickListener { showModuleStatusDialog() }
            }
            !ruleConfig.jumpGuardEnabled -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_checking)
                tvSummary.text = getString(R.string.jump_summary_disabled)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.jump_summary_enable_action)
                tvSummaryAction.setOnClickListener { mutateConfig { it.copy(jumpGuardEnabled = true) } }
            }
            !ruleConfig.jumpMonitorEnabled -> {
                summaryBar.visibility = View.VISIBLE
                dotLive.setBackgroundResource(R.drawable.bg_status_circle_checking)
                tvSummary.text = getString(R.string.jump_summary_paused)
                tvSummaryAction.visibility = View.VISIBLE
                tvSummaryAction.setText(R.string.jump_summary_resume_action)
                tvSummaryAction.setOnClickListener { mutateConfig { it.copy(jumpMonitorEnabled = true) } }
            }
            else -> {
                summaryBar.visibility = View.GONE
            }
        }

        val rows = ArrayList<JumpGuardRow>(merged.size + 8)
        // 按自然日分组：每天一个日期标题 + 一张独立圆角卡片
        val dayBlocks = ArrayList<Pair<Long, MutableList<MergedJumpEvent>>>()
        for (item in merged) {
            val day = startOfDay(item.event.timestamp)
            if (dayBlocks.isEmpty() || dayBlocks.last().first != day) {
                dayBlocks.add(day to mutableListOf(item))
            } else {
                dayBlocks.last().second.add(item)
            }
        }
        for ((day, items) in dayBlocks) {
            rows.add(JumpGuardRow.DateHeader(formatDayLabel(day)))
            val lastIdx = items.lastIndex
            items.forEachIndexed { idx, item ->
                val pos = when {
                    items.size == 1 -> GroupPosition.SINGLE
                    idx == 0 -> GroupPosition.TOP
                    idx == lastIdx -> GroupPosition.BOTTOM
                    else -> GroupPosition.MIDDLE
                }
                rows.add(JumpGuardRow.EventItem(item.event, item.count, pos))
            }
        }
        adapter.submit(rows)
        if (rows.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            if (allEvents.isEmpty() || allowNoiseFold) {
                tvEmptyTitle.setText(R.string.jump_empty_timeline_title)
                tvEmptySub.setText(R.string.jump_empty_timeline_sub)
            } else {
                tvEmptyTitle.setText(R.string.jump_empty_filter_title)
                tvEmptySub.setText(R.string.jump_empty_filter_sub)
            }
        } else {
            emptyView.visibility = View.GONE
        }
    }

    private fun renderRules() {
        emptyView.visibility = View.GONE
        renderDisabledBannerIfNeeded()

        val allEntries = buildDisplayRuleEntries(ruleConfig.jumpRules)
        val byCategory = allEntries.groupBy { JumpRuleClassifier.classify(it.primary) }
        val disabledCount = allEntries.count { !it.enabled }

        if (allEntries.isNotEmpty()) {
            filterScroll.visibility = View.VISIBLE
            renderRuleChips(byCategory, disabledCount)
        } else {
            filterScroll.visibility = View.GONE
            currentRuleFilter = RuleFilter.ALL
        }

        val rows = ArrayList<JumpGuardRow>(allEntries.size + 2)
        if (searchQuery.isEmpty() && currentRuleFilter == RuleFilter.ALL) {
            rows.add(buildDefaultStripRow())
        }

        if (allEntries.isEmpty()) {
            rows.add(JumpGuardRow.EmptyRulesHint(filtered = false))
        } else {
            val filteredByChip = when (currentRuleFilter) {
                RuleFilter.ALL -> allEntries
                RuleFilter.WEB -> byCategory[JumpRuleCategory.WEB].orEmpty()
                RuleFilter.PICKER_FILE -> byCategory[JumpRuleCategory.PICKER_FILE].orEmpty()
                RuleFilter.APK -> byCategory[JumpRuleCategory.APK].orEmpty()
                RuleFilter.SCHEME -> byCategory[JumpRuleCategory.SCHEME].orEmpty()
                RuleFilter.APP_JUMP -> byCategory[JumpRuleCategory.APP_JUMP].orEmpty()
                RuleFilter.DISABLED -> allEntries.filter { !it.enabled }
            }
            val searched = if (searchQuery.isEmpty()) {
                filteredByChip
            } else {
                filteredByChip.filter { entry -> entry.rules.any { matchesRuleSearch(it, searchQuery) } }
            }
            if (searched.isEmpty()) {
                rows.add(JumpGuardRow.EmptyRulesHint(filtered = true))
            } else {
                // 严格按最新时间倒序平铺（已启用在前、已停用沉底），刚配的规则永远稳居第 1 条
                val ordered = if (currentRuleFilter == RuleFilter.DISABLED) {
                    searched
                } else {
                    searched.filter { it.enabled } + searched.filterNot { it.enabled }
                }
                ordered.forEach { rows.add(JumpGuardRow.RuleItem(it)) }
            }
        }
        adapter.submit(rows)
    }

    private fun renderSettings() {
        ensureSettingsViewsBuilt()
        val caps = GuardStore.getHookCapabilities(this)
        val logicalRuleCount = buildDisplayRuleEntries(ruleConfig.jumpRules).size
        when {
            !caps.activeSinceBoot -> {
                val fg = md3OnErrorContainer()
                settingsStatusCard.setBackgroundResource(R.drawable.bg_status_card_error)
                ivSettingsStatusIcon.setImageResource(R.drawable.ic_jump_guard)
                ivSettingsStatusIcon.setColorFilter(fg)
                tvSettingsStatusTitle.setText(R.string.settings_status_inactive_title)
                tvSettingsStatusTitle.setTextColor(fg)
                tvSettingsStatusSub.setText(R.string.settings_status_inactive_sub)
                tvSettingsStatusSub.setTextColor(fg)
                tvSettingsStatusSub.alpha = 0.85f
                ivSettingsStatusChevron.setColorFilter(fg)
            }
            caps.isDegraded -> {
                val fg = md3OnSurface()
                val subFg = md3OnSurfaceVariant()
                settingsStatusCard.setBackgroundResource(R.drawable.bg_group_single)
                ivSettingsStatusIcon.setImageResource(R.drawable.ic_jump_guard)
                ivSettingsStatusIcon.setColorFilter(ContextCompat.getColor(this, R.color.hyper_warning))
                tvSettingsStatusTitle.setText(R.string.settings_status_degraded_title)
                tvSettingsStatusTitle.setTextColor(fg)
                tvSettingsStatusSub.setText(R.string.settings_status_degraded_sub)
                tvSettingsStatusSub.setTextColor(subFg)
                tvSettingsStatusSub.alpha = 1f
                ivSettingsStatusChevron.setColorFilter(subFg)
            }
            ruleConfig.jumpGuardEnabled -> {
                val fg = md3OnPrimaryContainer()
                settingsStatusCard.setBackgroundResource(R.drawable.bg_status_card_active)
                ivSettingsStatusIcon.setImageResource(R.drawable.ic_check)
                ivSettingsStatusIcon.setColorFilter(fg)
                tvSettingsStatusTitle.setText(R.string.settings_status_active_title)
                tvSettingsStatusTitle.setTextColor(fg)
                tvSettingsStatusSub.text = getString(
                    R.string.settings_status_active_sub,
                    BuildConfig.VERSION_NAME,
                    logicalRuleCount
                )
                tvSettingsStatusSub.setTextColor(fg)
                tvSettingsStatusSub.alpha = 0.82f
                ivSettingsStatusChevron.setColorFilter(fg)
            }
            else -> {
                val fg = md3OnSurface()
                val subFg = md3OnSurfaceVariant()
                settingsStatusCard.setBackgroundResource(R.drawable.bg_group_single)
                ivSettingsStatusIcon.setImageResource(R.drawable.ic_jump_guard)
                ivSettingsStatusIcon.setColorFilter(subFg)
                tvSettingsStatusTitle.setText(R.string.jump_summary_disabled)
                tvSettingsStatusTitle.setTextColor(fg)
                tvSettingsStatusSub.text = getString(
                    R.string.settings_status_active_sub,
                    BuildConfig.VERSION_NAME,
                    logicalRuleCount
                )
                tvSettingsStatusSub.setTextColor(subFg)
                tvSettingsStatusSub.alpha = 1f
                ivSettingsStatusChevron.setColorFilter(subFg)
            }
        }
        bindingSettings = true
        if (swSettingGuard.isChecked != ruleConfig.jumpGuardEnabled) swSettingGuard.isChecked = ruleConfig.jumpGuardEnabled
        if (swSettingUnwrap.isChecked != ruleConfig.jumpUnwrapLinks) swSettingUnwrap.isChecked = ruleConfig.jumpUnwrapLinks
        if (swSettingToast.isChecked != ruleConfig.jumpBlockToast) swSettingToast.isChecked = ruleConfig.jumpBlockToast
        if (swSettingMonitor.isChecked != ruleConfig.jumpMonitorEnabled) swSettingMonitor.isChecked = ruleConfig.jumpMonitorEnabled
        if (swSettingNoise.isChecked != hideTimelineNoise) swSettingNoise.isChecked = hideTimelineNoise
        if (swSettingDebug.isChecked != ruleConfig.debugLogging) swSettingDebug.isChecked = ruleConfig.debugLogging
        bindingSettings = false
    }

    private fun ensureSettingsViewsBuilt() {
        if (settingsBuilt) return
        settingsBuilt = true
        settingsContainer.removeAllViews()

        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val accentColor = md3Primary()
        val dividerColor = md3OutlineVariant()

        // 1. 顶部莫奈状态主卡片（参考 LSPosed / Shizuku Material 3 质感）
        settingsStatusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_status_card_active)
            clipToOutline = true
            foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
            setPadding(dp(18), dp(18), dp(14), dp(18))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.985f)
            setOnClickListener { showModuleStatusDialog() }
        }
        ivSettingsStatusIcon = ImageView(this)
        settingsStatusCard.addView(
            ivSettingsStatusIcon,
            LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(14) }
        )
        val statusTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tvSettingsStatusTitle = TextView(this).apply {
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSettingsStatusSub = TextView(this).apply {
            textSize = 13f
            setTextColor(secondaryColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusTextCol.addView(tvSettingsStatusTitle)
        statusTextCol.addView(
            tvSettingsStatusSub,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        )
        settingsStatusCard.addView(statusTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        ivSettingsStatusChevron = ImageView(this).apply { setImageResource(R.drawable.ic_chevron_right) }
        settingsStatusCard.addView(
            ivSettingsStatusChevron,
            LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) }
        )
        settingsContainer.addView(
            settingsStatusCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        fun addSection(titleRes: Int, buildCard: (LinearLayout) -> Unit) {
            settingsContainer.addView(
                TextView(this).apply {
                    setText(titleRes)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(accentColor)
                    setPadding(dp(8), dp(18), dp(8), dp(8))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_group_single)
                clipToOutline = true
            }
            buildCard(card)
            settingsContainer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        fun addDivider(card: LinearLayout) {
            if (card.childCount > 0) {
                card.addView(
                    View(this).apply { setBackgroundColor(dividerColor) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(16)
                        marginEnd = dp(16)
                    }
                )
            }
        }

        fun addToggle(card: LinearLayout, titleRes: Int, descRes: Int, onChanged: (Boolean) -> Unit): MaterialSwitch {
            addDivider(card)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
            }
            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(this).apply {
                setText(titleRes)
                textSize = 15.5f
                setTextColor(primaryColor)
            })
            textCol.addView(
                TextView(this).apply {
                    setText(descRes)
                    textSize = 12.5f
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                }
            )
            val sw = MaterialSwitch(this).apply {
                setOnCheckedChangeListener { buttonView, isChecked ->
                    if (bindingSettings) return@setOnCheckedChangeListener
                    buttonView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onChanged(isChecked)
                }
            }
            row.setOnClickListener { sw.toggle() }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(14)
            })
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            return sw
        }

        fun addAction(
            card: LinearLayout,
            titleRes: Int,
            descText: String? = null,
            previewSwatchColor: Int? = null,
            onClick: () -> Unit
        ) {
            addDivider(card)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(16), dp(12), dp(14), dp(12))
                foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
            }
            val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textCol.addView(TextView(this).apply {
                setText(titleRes)
                textSize = 15.5f
                setTextColor(primaryColor)
            })
            if (!descText.isNullOrEmpty()) {
                textCol.addView(
                    TextView(this).apply {
                        text = descText
                        textSize = 12.5f
                        setTextColor(secondaryColor)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(2)
                    }
                )
            }
            row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (previewSwatchColor != null) {
                row.addView(
                    View(this).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(previewSwatchColor)
                        }
                    },
                    LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginStart = dp(10) }
                )
            }
            row.addView(
                ImageView(this).apply { setImageResource(R.drawable.ic_chevron_right) },
                LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(8) }
            )
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 2. 守门
        addSection(R.string.settings_section_core) { card ->
            swSettingGuard = addToggle(card, R.string.switch_jump_guard_title, R.string.switch_jump_guard_desc) {
                mutateConfig { cfg -> cfg.copy(jumpGuardEnabled = it) }
            }
            swSettingUnwrap = addToggle(card, R.string.jump_unwrap_short_title, R.string.jump_unwrap_short_desc) {
                mutateConfig { cfg -> cfg.copy(jumpUnwrapLinks = it) }
            }
            swSettingToast = addToggle(card, R.string.switch_jump_toast_title, R.string.switch_jump_toast_desc) {
                mutateConfig { cfg -> cfg.copy(jumpBlockToast = it) }
            }
        }

        // 3. 记录
        addSection(R.string.settings_section_capture) { card ->
            swSettingMonitor = addToggle(card, R.string.switch_jump_monitor_title, R.string.switch_jump_monitor_desc) {
                mutateConfig { cfg -> cfg.copy(jumpMonitorEnabled = it) }
            }
            swSettingNoise = addToggle(card, R.string.switch_jump_noise_title, R.string.switch_jump_noise_desc) {
                setHideTimelineNoise(it)
            }
        }

        // 4. 备份
        addSection(R.string.settings_section_backup) { card ->
            addAction(card, R.string.backup_export_title, getString(R.string.backup_export_desc)) {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date())
                exportBackupLauncher.launch("waygate-backup-$stamp.json")
            }
            addAction(card, R.string.backup_import_title, getString(R.string.backup_import_desc)) {
                importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }

        // 5. 其他
        addSection(R.string.settings_section_tools) { card ->
            addAction(
                card,
                R.string.settings_theme_color_title,
                ThemePalette.currentSummary(this),
                previewSwatchColor = accentColor
            ) {
                showThemeColorSheet()
            }
            swSettingDebug = addToggle(card, R.string.switch_debug_log_title, R.string.switch_debug_log_desc) {
                mutateConfig { cfg -> cfg.copy(debugLogging = it) }
            }
            addAction(card, R.string.settings_version_title, "v${BuildConfig.VERSION_NAME}") {
                showAboutDialog()
            }
        }
    }

    private fun showThemeColorSheet() {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val accentColor = md3Primary()
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val dynamicEnabled = ThemePalette.isDynamicEnabled(this)
        val currentPreset = ThemePalette.getPreset(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(24))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )
        root.addView(
            TextView(this).apply {
                setText(R.string.settings_theme_color_title)
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        fun applyAndRecreate() {
            dialog.dismiss()
            recreate()
        }

        // 1. 壁纸动态取色开关卡
        val dynamicRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_code_box)
            clipToOutline = true
            foreground = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true
            isFocusable = true
        }
        val dynamicTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        dynamicTextCol.addView(TextView(this).apply {
            setText(R.string.theme_color_dynamic)
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
        })
        dynamicTextCol.addView(
            TextView(this).apply {
                setText(R.string.theme_color_dynamic_desc)
                textSize = 12.5f
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        )
        val swDynamic = MaterialSwitch(this).apply {
            isChecked = dynamicEnabled
            setOnCheckedChangeListener { buttonView, isChecked ->
                buttonView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                ThemePalette.setDynamicEnabled(this@JumpGuardActivity, isChecked)
                applyAndRecreate()
            }
        }
        dynamicRow.setOnClickListener { swDynamic.toggle() }
        dynamicRow.addView(dynamicTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        dynamicRow.addView(swDynamic, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(12)
        })
        root.addView(dynamicRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. 内置 6 套 MD3 预设色板（点任一色块即自动关闭动态取色并立即切换）
        root.addView(
            TextView(this).apply {
                setText(R.string.theme_color_presets_label)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
                bottomMargin = dp(12)
            }
        )

        val checkTint = if (isNight) Color.parseColor("#141414") else Color.WHITE
        val presets = ThemeColorPreset.entries
        val cols = 3
        presets.chunked(cols).forEachIndexed { rowIdx, rowPresets ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowPresets.forEach { preset ->
                val isSelected = !dynamicEnabled && preset == currentPreset
                val swatchFill = preset.previewColor(this)
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.93f)
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        if (dynamicEnabled || currentPreset != preset) {
                            ThemePalette.setPreset(this@JumpGuardActivity, preset)
                            applyAndRecreate()
                        } else {
                            dialog.dismiss()
                        }
                    }
                }
                val outerRing = FrameLayout(this).apply {
                    background = if (isSelected) {
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke(dp(2), swatchFill)
                        }
                    } else {
                        null
                    }
                }
                val circle = FrameLayout(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(swatchFill)
                    }
                }
                if (isSelected) {
                    circle.addView(
                        ImageView(this).apply {
                            setImageResource(R.drawable.ic_check)
                            setColorFilter(checkTint)
                        },
                        FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                    )
                }
                outerRing.addView(circle, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
                cell.addView(outerRing, LinearLayout.LayoutParams(dp(54), dp(54)))
                cell.addView(
                    TextView(this).apply {
                        setText(preset.labelRes)
                        textSize = 12.5f
                        typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        setTextColor(if (isSelected) accentColor else secondaryColor)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(6)
                    }
                )
                row.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            repeat(cols - rowPresets.size) {
                row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            root.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (rowIdx > 0) topMargin = dp(10)
                }
            )
        }

        showHyperDockedSheet(dialog, contentRoot = root)
    }

    /** 将任意 JumpRule 翻译成一句极简人话，供抓包操作栏与规则编辑底栏实时预览。 */
    private fun formatRuleHumanPreview(rule: JumpRule, includeAction: Boolean): String {
        val who = if (rule.callerPkg == JumpRule.ANY_PKG) {
            getString(R.string.jump_rule_any_app)
        } else {
            appMeta.get(rule.callerPkg).label
        }
        val subject = when {
            rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) ->
                getString(R.string.grid_opt_pick_image)
            rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true) ->
                getString(R.string.grid_opt_pick_file)
            rule.mimeMatch.isNotEmpty() -> {
                val norm = JumpRule.normalizeMime(rule.mimeMatch)
                if (norm == GuardDefaults.NON_IMAGE_MIME) getString(R.string.jump_mime_non_image)
                else JumpRule.formatMimeShortLabel(rule.mimeMatch)
            }
            rule.hostPattern.isNotEmpty() -> rule.hostPattern
            rule.scheme == JumpRule.SCHEME_WEB -> getString(R.string.jump_rule_web_links)
            rule.scheme.isNotEmpty() -> "${rule.scheme}://"
            rule.targetPkg != JumpRule.ANY_PKG -> appMeta.get(rule.targetPkg).label
            else -> getString(R.string.jump_rule_any_app)
        }
        val base = "$who → $subject"
        if (!includeAction) return base
        val actText = when (rule.action) {
            JumpRuleAction.BLOCK -> getString(R.string.jump_domain_action_block_short)
            JumpRuleAction.ASK -> getString(R.string.jump_domain_action_ask_short)
            JumpRuleAction.ALLOW -> getString(R.string.jump_domain_action_allow_short)
            JumpRuleAction.REROUTE -> {
                if (rule.reroutePkg.isNotEmpty()) {
                    "${getString(R.string.jump_domain_action_reroute_short)} ${appMeta.formatRerouteTarget(rule.reroutePkg, rule.rerouteComponent)}"
                } else {
                    getString(R.string.jump_domain_action_reroute_short)
                }
            }
        }
        return "$base · $actText"
    }

    private fun requestEventsSync() {
        runCatching {
            contentResolver.notifyChange(ModuleConstants.EVENTS_SYNC_URI, null)
        }
    }

    private fun clearTimeline() {
        JumpEventCache.clear()
        allEvents = emptyList()
        render()
        runCatching {
            contentResolver.notifyChange(ModuleConstants.EVENTS_CLEAR_URI, null)
        }
        Toast.makeText(this, R.string.jump_toast_cleared, Toast.LENGTH_SHORT).show()
    }

    private fun mutateConfig(transform: (GuardConfig) -> GuardConfig) {
        val latest = GuardStore.load(this)
        updateConfig(transform(latest))
    }

    private fun updateConfig(newConfig: GuardConfig) {
        ruleConfig = newConfig
        GuardStore.save(this, newConfig)
        runCatching {
            contentResolver.call(
                ModuleConstants.CONTENT_URI,
                ModuleConstants.METHOD_NOTIFY_CHANGED,
                null,
                null
            )
        }
        render()
    }

    private fun addOrReplaceRule(newRule: JumpRule) {
        mutateConfig { cfg ->
            val cleaned = cfg.jumpRules.filterNot {
                it.callerPkg == newRule.callerPkg &&
                    it.targetPkg == newRule.targetPkg &&
                    it.scheme.equals(newRule.scheme, ignoreCase = true) &&
                    it.hostPattern.equals(newRule.hostPattern, ignoreCase = true) &&
                    it.actionMatch.equals(newRule.actionMatch, ignoreCase = true) &&
                    it.mimeMatch.equals(newRule.mimeMatch, ignoreCase = true)
            }
            cfg.copy(jumpRules = listOf(newRule) + cleaned)
        }
        Toast.makeText(this, R.string.jump_toast_rule_added, Toast.LENGTH_SHORT).show()
    }

    private fun removeRuleById(ruleId: String) {
        mutateConfig { cfg ->
            cfg.copy(jumpRules = cfg.jumpRules.filterNot { it.id == ruleId })
        }
        Toast.makeText(this, R.string.jump_toast_rule_removed, Toast.LENGTH_SHORT).show()
    }

    // ─────────────────── 点击抓包记录：一步直达澎湃风 4 列改道网格 ───────────────────

    private fun buildProbeIntentForEvent(event: JumpEvent): Intent {
        GuardDefaults.kindOf(event)?.let { return GuardDefaults.probeIntent(it) }
        val isGenericAppLaunch = event.dataUri.isEmpty() && event.mimeType.isEmpty() &&
            (event.action.isEmpty() || event.action == Intent.ACTION_MAIN)
        if (isGenericAppLaunch) {
            return Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        return Intent(event.action.ifEmpty { Intent.ACTION_VIEW }).apply {
            if (event.dataUri.isNotEmpty()) {
                val uri = runCatching { Uri.parse(event.dataUri) }.getOrNull()
                if (uri != null) {
                    val effectiveMime = event.mimeType.ifEmpty {
                        if (uri.scheme.equals("content", ignoreCase = true) ||
                            uri.scheme.equals("file", ignoreCase = true)
                        ) {
                            val ext = JumpRule.extractFileExtensionKeyword(event.dataUri).removePrefix(".")
                            if (ext.isNotEmpty()) {
                                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext).orEmpty()
                            } else {
                                ""
                            }
                        } else {
                            ""
                        }
                    }
                    if (effectiveMime.isNotEmpty()) setDataAndType(uri, effectiveMime) else data = uri
                }
            } else if (event.mimeType.isNotEmpty()) {
                type = event.mimeType
            }
            putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
        }
    }

    private fun showEventRawDetailSheet(
        event: JumpEvent,
        protectedHint: Boolean = false,
        removableRule: JumpRule? = null
    ) {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val descColor = md3OnSurfaceVariant()
        val dangerColor = md3Error()

        val detailLines = StringBuilder().apply {
            appendLine("Caller : ${event.callerPkg}")
            appendLine("Target : ${event.targetPkg}${if (event.targetClass.isNotEmpty()) "/${event.targetClass.removePrefix(event.targetPkg)}" else ""}")
            if (event.reroutedToPkg.isNotEmpty()) {
                val clsSuffix = if (event.reroutedToClass.isNotEmpty()) {
                    "/${formatShortActivityName(event.reroutedToPkg, event.reroutedToClass)}"
                } else {
                    ""
                }
                appendLine("Reroute: ${event.reroutedToPkg}$clsSuffix")
            }
            if (event.action.isNotEmpty()) appendLine("Action : ${event.action}")
            if (event.scheme.isNotEmpty()) appendLine("Scheme : ${event.scheme}://")
            if (event.mimeType.isNotEmpty()) appendLine("MIME   : ${event.mimeType}")
            if (event.dataUri.isNotEmpty()) appendLine("URI    : ${event.dataUri}")
            if (event.timestamp > 0L) append("Time   : ${fullTimeFormat.format(Date(event.timestamp))}")
        }.toString().trimEnd()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(20))
        }
        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )
        root.addView(
            TextView(this).apply {
                setText(R.string.jump_sheet_detail_title)
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )
        root.addView(
            TextView(this).apply {
                text = detailLines
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setLineSpacing(dp(4).toFloat(), 1f)
                setTextColor(descColor)
                setBackgroundResource(R.drawable.bg_code_box)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                setTextIsSelectable(true)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        if (protectedHint) {
            root.addView(
                TextView(this).apply {
                    setText(R.string.jump_inspector_protected_hint)
                    textSize = 12.5f
                    setTextColor(secondaryColor)
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(10), dp(8), dp(2))
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (removableRule != null) {
            btnRow.addView(
                TextView(this).apply {
                    setText(R.string.jump_sheet_remove_rule)
                    textSize = 14.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(dangerColor)
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_btn_sheet_neutral)
                    isClickable = true
                    isFocusable = true
                    attachHyperPressEffect(0.97f)
                    setOnClickListener {
                        dialog.dismiss()
                        removeRuleWithSiblings(removableRule)
                    }
                },
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            )
        }
        btnRow.addView(
            TextView(this).apply {
                setText(R.string.jump_sheet_copy_detail)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_btn_sheet_neutral)
                isClickable = true
                isFocusable = true
                attachHyperPressEffect(0.97f)
                setOnClickListener {
                    val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Intent Details", detailLines))
                    Toast.makeText(this@JumpGuardActivity, R.string.jump_toast_detail_copied, Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            },
            LinearLayout.LayoutParams(0, dp(42), 1f)
        )
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        )
        showHyperDockedSheet(dialog, contentRoot = root)
    }

    private fun removeRuleWithSiblings(rule: JumpRule) {
        val kind = GuardDefaults.kindOf(rule, includeDisabled = true)
        if (kind != null) {
            mutateConfig { GuardDefaults.apply(it, kind, rule.callerPkg, action = null) }
            Toast.makeText(this, R.string.jump_toast_rule_removed, Toast.LENGTH_SHORT).show()
        } else {
            removeRuleById(rule.id)
        }
    }

    private fun showEventActionSheet(event: JumpEvent) {
        val callerMeta = appMeta.get(event.callerPkg)
        val targetMeta = appMeta.get(event.targetPkg)
        val domain = event.suggestedDomain()
        val defaultKind = GuardDefaults.kindOf(event)
        val isHardProtected = JumpRule.isHardProtectedEvent(event.callerPkg, event.targetPkg) ||
            JumpRule.isSelfPackageManagementAction(event.targetPkg, event.action, event.dataUri)

        val isResolverTarget = event.targetPkg in JumpRule.RESOLVER_TARGET_PACKAGES ||
            event.targetPkg == JumpRule.REROUTE_CHOOSER
        val isForwarder = event.targetClass.endsWith("IntentForwarderActivity")
        val isNonUnwrappedChooser = event.action == Intent.ACTION_CHOOSER

        // 优先取当前实际会命中的最高优先级启用规则，确保刚新建/修改的规则立即在底栏准确回显
        val currentEffectiveRule = JumpRule.findMatchingRules(
            ruleConfig.jumpRules,
            event.callerPkg,
            event.targetPkg,
            event.scheme,
            event.dataUri,
            event.action,
            event.mimeType
        ).firstOrNull { rule ->
            val isSpecific = rule.scheme.isNotEmpty() ||
                rule.hostPattern.isNotEmpty() ||
                rule.actionMatch.isNotEmpty() ||
                rule.mimeMatch.isNotEmpty()
            !(isResolverTarget && (isNonUnwrappedChooser || isForwarder || !isSpecific))
        }
        val removableRule = currentEffectiveRule
            ?: event.matchedRuleId.takeIf { it.isNotEmpty() }?.let { id ->
                ruleConfig.jumpRules.firstOrNull { it.enabled && it.id == id }
            }

        if (isHardProtected) {
            showEventRawDetailSheet(event, protectedHint = true, removableRule = removableRule)
            return
        }

        val eventScope = buildEventRuleScope(event)
        val hasConcreteScope = eventScope.scheme.isNotEmpty() ||
            eventScope.mimeMatch.isNotEmpty() ||
            eventScope.hostPattern.isNotEmpty()
        val canActOnPair = !isResolverTarget && !isNonUnwrappedChooser && !isForwarder
        val canScopeCaller = event.callerPkg.isNotEmpty() && event.callerPkg != JumpRule.ANY_PKG &&
            (defaultKind != null || domain.isNotEmpty() || eventScope.targetPkg == JumpRule.ANY_PKG)

        val hasDomainMode = defaultKind == null && domain.isNotEmpty()
        val hasSchemeMode = defaultKind == null && !hasDomainMode && event.isCustomScheme
        val modeOptions = when {
            hasDomainMode -> listOf(
                getString(R.string.jump_inspector_mode_domain, domain),
                getString(R.string.jump_inspector_mode_all_web)
            )
            hasSchemeMode && canActOnPair -> listOf(
                getString(R.string.jump_inspector_mode_scheme, event.scheme),
                getString(R.string.jump_inspector_mode_pair)
            )
            else -> emptyList()
        }

        val initialModeIndex = when {
            hasDomainMode && removableRule != null &&
                removableRule.hostPattern.isEmpty() &&
                removableRule.scheme == JumpRule.SCHEME_WEB -> 1
            hasSchemeMode && canActOnPair && removableRule != null &&
                removableRule.scheme.isEmpty() &&
                removableRule.targetPkg == event.targetPkg -> 1
            else -> 0
        }
        val initialScopeCallerOnly = when {
            !canScopeCaller -> false
            hasSchemeMode && canActOnPair && initialModeIndex == 1 -> true
            removableRule != null -> removableRule.callerPkg != JumpRule.ANY_PKG
            else -> true
        }
        var activeScopeCallerOnly = initialScopeCallerOnly
        var activeModeIdx = initialModeIndex

        val previewText = when {
            event.dataUri.isNotEmpty() -> event.dataUri
            defaultKind != null -> null
            event.mimeType.isNotEmpty() -> "${JumpRule.formatMimeShortLabel(event.mimeType)} · ${event.action.substringAfterLast('.')}"
            event.action.isNotEmpty() -> event.action.substringAfterLast('.')
            else -> null
        }
        val onCopyPreview: (() -> Unit)? = if (event.dataUri.isNotEmpty()) {
            {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Intent URI", event.dataUri))
                Toast.makeText(this, R.string.jump_toast_uri_copied, Toast.LENGTH_SHORT).show()
            }
        } else {
            null
        }

        fun effectiveCallerForAction(): String =
            if (canScopeCaller && !activeScopeCallerOnly) JumpRule.ANY_PKG else event.callerPkg

        // 统一规则生成单一真源：确保询问、拦截与改道在「域名 / 全部网页 / 协议 / 整个应用对」下生成完全一致的匹配范围
        fun buildEventRuleForAction(
            action: JumpRuleAction,
            callerOverride: String = effectiveCallerForAction(),
            reroutePkg: String = "",
            rerouteComponent: String = ""
        ): JumpRule {
            val specificMode = activeModeIdx == 0
            return when {
                hasDomainMode && specificMode -> JumpRule(
                    callerPkg = callerOverride,
                    targetPkg = JumpRule.ANY_PKG,
                    scheme = JumpRule.SCHEME_WEB,
                    hostPattern = domain,
                    action = action,
                    reroutePkg = reroutePkg,
                    rerouteComponent = rerouteComponent
                )
                hasDomainMode -> JumpRule(
                    callerPkg = callerOverride,
                    targetPkg = JumpRule.ANY_PKG,
                    scheme = JumpRule.SCHEME_WEB,
                    action = action,
                    reroutePkg = reroutePkg,
                    rerouteComponent = rerouteComponent
                )
                hasSchemeMode && specificMode -> JumpRule(
                    callerPkg = callerOverride,
                    targetPkg = JumpRule.ANY_PKG,
                    scheme = event.scheme,
                    action = action,
                    reroutePkg = reroutePkg,
                    rerouteComponent = rerouteComponent
                )
                hasSchemeMode -> JumpRule(
                    callerPkg = event.callerPkg,
                    targetPkg = event.targetPkg,
                    action = action,
                    reroutePkg = reroutePkg,
                    rerouteComponent = rerouteComponent
                )
                hasConcreteScope -> JumpRule(
                    callerPkg = if (canScopeCaller) callerOverride else event.callerPkg,
                    targetPkg = eventScope.targetPkg,
                    scheme = eventScope.scheme,
                    hostPattern = eventScope.hostPattern,
                    actionMatch = eventScope.actionMatch,
                    mimeMatch = eventScope.mimeMatch,
                    action = action,
                    reroutePkg = reroutePkg,
                    rerouteComponent = rerouteComponent
                )
                else -> JumpRule(
                    callerPkg = event.callerPkg,
                    targetPkg = event.targetPkg,
                    action = action,
                    reroutePkg = reroutePkg,
                    rerouteComponent = rerouteComponent
                )
            }
        }

        fun applyAskOrBlock(action: JumpRuleAction) {
            val caller = effectiveCallerForAction()
            if (defaultKind != null && !event.isRestrictedPicker) {
                mutateConfig { GuardDefaults.apply(it, defaultKind, caller, action) }
                Toast.makeText(this, R.string.jump_toast_rule_added, Toast.LENGTH_SHORT).show()
                return
            }
            addOrReplaceRule(buildEventRuleForAction(action, callerOverride = caller))
        }

        fun findRuleForActiveSelection(): JumpRule? {
            val isInitialSelection = activeScopeCallerOnly == initialScopeCallerOnly &&
                activeModeIdx == initialModeIndex
            val exact = if (defaultKind != null) {
                GuardDefaults.ruleFor(ruleConfig, defaultKind, effectiveCallerForAction())
            } else {
                val probe = buildEventRuleForAction(JumpRuleAction.ASK)
                ruleConfig.jumpRules.firstOrNull {
                    it.enabled &&
                        it.callerPkg == probe.callerPkg &&
                        it.targetPkg == probe.targetPkg &&
                        it.scheme.equals(probe.scheme, ignoreCase = true) &&
                        it.hostPattern.equals(probe.hostPattern, ignoreCase = true) &&
                        it.actionMatch.equals(probe.actionMatch, ignoreCase = true) &&
                        it.mimeMatch.equals(probe.mimeMatch, ignoreCase = true)
                }
            }
            return exact ?: if (isInitialSelection) removableRule else null
        }

        val canAskOrBlock = !event.isRestrictedPicker &&
            (canActOnPair || hasDomainMode || hasSchemeMode || (isResolverTarget && hasConcreteScope) || defaultKind == DefaultKind.APK)

        val initialMatchedAction = findRuleForActiveSelection()?.action
        val footerActions = ArrayList<RerouteFooterAction>()
        if (canAskOrBlock) {
            footerActions.add(
                RerouteFooterAction(
                    label = getString(R.string.jump_action_ask_pair_short),
                    checked = initialMatchedAction == JumpRuleAction.ASK,
                    warning = true
                ) { applyAskOrBlock(JumpRuleAction.ASK) }
            )
            footerActions.add(
                RerouteFooterAction(
                    label = getString(R.string.jump_inspector_action_block),
                    checked = initialMatchedAction == JumpRuleAction.BLOCK,
                    destructive = true
                ) { applyAskOrBlock(JumpRuleAction.BLOCK) }
            )
        }

        val title = "${callerMeta.label} · ${JumpGuardAdapter.describeEventSubject(this, appMeta, event)}"
        val selectedPkg = findRuleForActiveSelection()?.takeIf { it.action == JumpRuleAction.REROUTE }?.reroutePkg
        showReroutePickerDialog(
            appMeta = appMeta,
            probeIntent = buildProbeIntentForEvent(event),
            title = title,
            headerSecondaryLabel = getString(R.string.jump_sheet_detail_btn),
            onHeaderSecondary = { showEventRawDetailSheet(event, removableRule = removableRule) },
            headerActionLabel = if (removableRule != null) getString(R.string.jump_sheet_remove_rule) else null,
            onHeaderAction = removableRule?.let { r -> { removeRuleWithSiblings(r) } },
            previewText = previewText,
            onCopyPreview = onCopyPreview,
            onPreviewClick = { showEventRawDetailSheet(event, removableRule = removableRule) },
            excludeCallerPkg = event.callerPkg,
            excludeOriginalTargetPkg = if (defaultKind != null) "" else event.targetPkg,
            excludeOriginalTargetClass = if (defaultKind != null) "" else event.targetClass,
            includeChooserOption = defaultKind != null,
            scopeCallerPkg = if (canScopeCaller) event.callerPkg else null,
            initialScopeCallerOnly = initialScopeCallerOnly,
            onScopeChanged = { activeScopeCallerOnly = it },
            modeOptions = modeOptions,
            initialModeIndex = initialModeIndex,
            onModeChanged = { activeModeIdx = it },
            scopeLockedModes = if (hasSchemeMode && canActOnPair) setOf(1) else emptySet(),
            rulePreviewProvider = if (modeOptions.size >= 2) {
                {
                    val previewRule = buildEventRuleForAction(JumpRuleAction.ASK)
                    getString(R.string.jump_rule_preview_prefix, formatRuleHumanPreview(previewRule, includeAction = false))
                }
            } else {
                null
            },
            selectedPkg = selectedPkg,
            selectedPkgProvider = {
                findRuleForActiveSelection()?.takeIf { it.action == JumpRuleAction.REROUTE }?.reroutePkg
            },
            collapseAfter = 0,
            footerActions = footerActions,
            footerCheckedProvider = if (canAskOrBlock) {
                { idx ->
                    val act = findRuleForActiveSelection()?.action
                    (idx == 0 && act == JumpRuleAction.ASK) || (idx == 1 && act == JumpRuleAction.BLOCK)
                }
            } else {
                null
            },
            onNoCandidates = {
                showEventRawDetailSheet(event, removableRule = removableRule)
            }
        ) { target, effectiveCallerPkg ->
            if (defaultKind != null) {
                mutateConfig {
                    GuardDefaults.apply(it, defaultKind, effectiveCallerPkg, JumpRuleAction.REROUTE, target.pkg, target.componentClass)
                }
                Toast.makeText(this, R.string.jump_toast_rule_added, Toast.LENGTH_SHORT).show()
            } else {
                addOrReplaceRule(
                    buildEventRuleForAction(
                        action = JumpRuleAction.REROUTE,
                        callerOverride = effectiveCallerPkg,
                        reroutePkg = target.pkg,
                        rerouteComponent = target.componentClass
                    )
                )
            }
        }
    }

    private data class EventRuleScope(
        val targetPkg: String,
        val scheme: String,
        val hostPattern: String,
        val actionMatch: String,
        val mimeMatch: String
    )

    private fun buildEventRuleScope(event: JumpEvent): EventRuleScope {
        val isResolverTarget = event.targetPkg in JumpRule.RESOLVER_TARGET_PACKAGES ||
            event.targetPkg == JumpRule.REROUTE_CHOOSER
        val ruleScheme = when {
            event.isWebLink -> JumpRule.SCHEME_WEB
            event.isCustomScheme -> event.scheme
            else -> ""
        }
        val ruleMime = if (ruleScheme.isEmpty() && event.mimeType.isNotEmpty()) {
            JumpRule.normalizeMime(event.mimeType)
        } else {
            ""
        }
        val isGenericMime = ruleMime == "application/octet-stream" || ruleMime == "*/*"
        val extKeyword = if (ruleScheme.isEmpty() && event.dataUri.isNotEmpty()) {
            JumpRule.extractFileExtensionKeyword(event.dataUri)
        } else {
            ""
        }
        val ruleHostPattern = if ((isGenericMime || (isResolverTarget && ruleMime.isEmpty())) && extKeyword.isNotEmpty()) {
            extKeyword
        } else {
            ""
        }
        // 有明确 scheme 时不附加 actionMatch，保证走系统选择器与走默认应用生成的规则完全一致可去重；
        // 无 scheme/MIME/后缀的选择器事件绝不生成泛化 ACTION_VIEW 核弹规则。
        val ruleActionMatch = if (ruleScheme.isEmpty() &&
            (ruleMime.isNotEmpty() || (isResolverTarget && ruleHostPattern.isNotEmpty())) &&
            event.action.isNotEmpty()
        ) {
            event.action
        } else {
            ""
        }
        val ruleTarget = when {
            ruleScheme.isNotEmpty() -> JumpRule.ANY_PKG
            ruleHostPattern.isNotEmpty() -> JumpRule.ANY_PKG
            ruleMime.isNotEmpty() && !isGenericMime -> JumpRule.ANY_PKG
            isResolverTarget && ruleMime.isNotEmpty() -> JumpRule.ANY_PKG
            else -> event.targetPkg
        }
        return EventRuleScope(
            targetPkg = ruleTarget,
            scheme = ruleScheme,
            hostPattern = ruleHostPattern,
            actionMatch = ruleActionMatch,
            mimeMatch = ruleMime
        )
    }

    private fun showCreateDomainRuleSheet() {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val selectedChipColor = md3OnSecondaryContainer()
        val onPrimaryColor = md3OnPrimary()

        var selectedCallerPkg = JumpRule.ANY_PKG
        var selectedAction = JumpRuleAction.REROUTE

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(14), dp(24), dp(22))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        )
        root.addView(
            TextView(this).apply {
                setText(R.string.menu_jump_add_domain_rule)
                textSize = 19f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        )

        val editPattern = EditText(this).apply {
            setHint(R.string.jump_add_domain_hint)
            textSize = 15.5f
            setTextColor(primaryColor)
            setHintTextColor(secondaryColor)
            setBackgroundResource(R.drawable.bg_input_field)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            isSingleLine = true
            gravity = Gravity.CENTER_VERTICAL
        }
        root.addView(editPattern, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 生效范围（全局 / 指定来源应用）
        root.addView(
            TextView(this).apply {
                setText(R.string.jump_scope_label)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
                bottomMargin = dp(8)
            }
        )

        val scopeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var chipScopeGlobal: TextView
        lateinit var chipScopeCaller: TextView

        fun updateScopeSection() {
            val isGlobal = selectedCallerPkg == JumpRule.ANY_PKG
            chipScopeGlobal.setBackgroundResource(if (isGlobal) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            chipScopeGlobal.setTextColor(if (isGlobal) selectedChipColor else secondaryColor)
            chipScopeGlobal.typeface = if (isGlobal) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            chipScopeCaller.setBackgroundResource(if (!isGlobal) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            chipScopeCaller.setTextColor(if (!isGlobal) selectedChipColor else secondaryColor)
            chipScopeCaller.typeface = if (!isGlobal) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            if (isGlobal) {
                chipScopeCaller.setText(R.string.jump_scope_pick_caller)
            } else {
                val meta = appMeta.get(selectedCallerPkg)
                chipScopeCaller.text = getString(R.string.jump_scope_caller_dropdown, meta.label)
            }
        }

        chipScopeGlobal = TextView(this).apply {
            setText(R.string.jump_scope_global)
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.96f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                selectedCallerPkg = JumpRule.ANY_PKG
                updateScopeSection()
            }
        }
        chipScopeCaller = TextView(this).apply {
            setText(R.string.jump_scope_pick_caller)
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.96f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                showCallerAppPickerSheet { pkg ->
                    selectedCallerPkg = pkg
                    updateScopeSection()
                }
            }
        }
        scopeRow.addView(chipScopeGlobal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        scopeRow.addView(chipScopeCaller, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(scopeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 处置方式（改道 / 询问 / 拦截）
        root.addView(
            TextView(this).apply {
                setText(R.string.jump_domain_action_label)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
                bottomMargin = dp(8)
            }
        )

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val actionChips = LinkedHashMap<JumpRuleAction, TextView>()
        lateinit var btnConfirm: TextView

        fun updateActionSection() {
            actionChips.forEach { (act, chip) ->
                val active = act == selectedAction
                chip.setBackgroundResource(if (active) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
                chip.setTextColor(if (active) selectedChipColor else secondaryColor)
                chip.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            btnConfirm.setText(
                if (selectedAction == JumpRuleAction.REROUTE) {
                    R.string.jump_domain_btn_next_target
                } else {
                    R.string.jump_domain_btn_save
                }
            )
        }

        val actionSpecs = listOf(
            JumpRuleAction.REROUTE to R.string.jump_domain_action_reroute_short,
            JumpRuleAction.ASK to R.string.jump_domain_action_ask_short,
            JumpRuleAction.BLOCK to R.string.jump_domain_action_block_short
        )
        actionSpecs.forEachIndexed { idx, (act, labelRes) ->
            val chip = TextView(this).apply {
                setText(labelRes)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(9), dp(8), dp(9))
                isClickable = true
                isFocusable = true
                attachHyperPressEffect(0.96f)
                setOnClickListener {
                    if (selectedAction != act) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        selectedAction = act
                        updateActionSection()
                    }
                }
            }
            actionChips[act] = chip
            actionRow.addView(
                chip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
            )
        }
        root.addView(actionRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = TextView(this).apply {
            setText(R.string.action_cancel)
            textSize = 15.5f
            setTextColor(primaryColor)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_btn_sheet_neutral)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener { dialog.dismiss() }
        }
        btnConfirm = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_intro_btn)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener {
                val pattern = JumpRule.normalizeHostPattern(editPattern.text.toString())
                if (pattern.isEmpty()) {
                    Toast.makeText(this@JumpGuardActivity, R.string.jump_add_domain_empty, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val isBareScheme = pattern.endsWith("://") && pattern.length > 3
                val isFileExt = JumpRule.isFileExtensionPattern(pattern)
                val ruleScheme = when {
                    isBareScheme -> pattern.removeSuffix("://")
                    JumpRule.isPureHostPattern(pattern) -> JumpRule.SCHEME_WEB
                    else -> ""
                }
                val ruleHostPattern = if (isBareScheme) "" else pattern
                val ruleActionMatch = if (isFileExt) Intent.ACTION_VIEW else ""
                dialog.dismiss()
                if (selectedAction == JumpRuleAction.REROUTE) {
                    val probe = when {
                        isBareScheme -> Intent(Intent.ACTION_VIEW, Uri.parse("$ruleScheme://")).apply {
                            putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
                        }
                        isFileExt -> {
                            val ext = pattern.removePrefix(".")
                            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                                ?.takeIf { it.isNotBlank() } ?: "*/*"
                            Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(Uri.parse("${ModuleConstants.DUMMY_FILE_URI_PREFIX}$pattern"), mime)
                                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
                            }
                        }
                        else -> {
                            val probeUri = if (pattern.contains("://")) pattern else "https://$pattern/"
                            Intent(
                                Intent.ACTION_VIEW,
                                runCatching { Uri.parse(probeUri) }.getOrNull() ?: Uri.parse("https://example.com/")
                            ).apply {
                                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
                            }
                        }
                    }
                    showReroutePickerDialog(
                        appMeta = appMeta,
                        probeIntent = probe,
                        excludeCallerPkg = if (selectedCallerPkg != JumpRule.ANY_PKG) selectedCallerPkg else "",
                        includeWebBrowsers = isBareScheme &&
                            ruleScheme.lowercase(Locale.ROOT) in JumpLinkUnwrapper.KNOWN_BROWSER_WRAPPER_SCHEMES,
                        onNoCandidates = {
                            Toast.makeText(this@JumpGuardActivity, R.string.jump_reroute_no_candidates, Toast.LENGTH_SHORT).show()
                        }
                    ) { target, _ ->
                        addOrReplaceRule(
                            JumpRule(
                                callerPkg = selectedCallerPkg,
                                targetPkg = JumpRule.ANY_PKG,
                                scheme = ruleScheme,
                                hostPattern = ruleHostPattern,
                                actionMatch = ruleActionMatch,
                                action = JumpRuleAction.REROUTE,
                                reroutePkg = target.pkg,
                                rerouteComponent = target.componentClass
                            )
                        )
                    }
                } else {
                    addOrReplaceRule(
                        JumpRule(
                            callerPkg = selectedCallerPkg,
                            targetPkg = JumpRule.ANY_PKG,
                            scheme = ruleScheme,
                            hostPattern = ruleHostPattern,
                            actionMatch = ruleActionMatch,
                            action = selectedAction
                        )
                    )
                }
            }
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) })
        btnRow.addView(btnConfirm, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(20)
            }
        )

        updateScopeSection()
        updateActionSection()
        showHyperDockedSheet(dialog, contentRoot = root, enableIme = true)
        editPattern.requestFocus()
        editPattern.post {
            dialog.window?.let { win ->
                WindowCompat.getInsetsController(win, editPattern).show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun showCallerAppPickerSheet(onPicked: (String) -> Unit) {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val dividerColor = md3OutlineVariant()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(18))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )
        root.addView(
            TextView(this).apply {
                setText(R.string.jump_caller_picker_title)
                textSize = 18.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(primaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        val searchBox = EditText(this).apply {
            setHint(R.string.jump_caller_picker_search_hint)
            textSize = 14.5f
            setTextColor(primaryColor)
            setHintTextColor(secondaryColor)
            setBackgroundResource(R.drawable.bg_input_field)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isSingleLine = true
        }
        root.addView(
            searchBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        )

        val listHeight = (resources.displayMetrics.heightPixels * 0.45f).toInt().coerceIn(dp(220), dp(420))
        val listSlot = FrameLayout(this)
        val loadingSpinner = FrameLayout(this).apply {
            addView(ProgressBar(this@JumpGuardActivity), FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        }
        val tvPickerEmpty = TextView(this).apply {
            setText(R.string.jump_caller_picker_empty)
            textSize = 13.5f
            gravity = Gravity.CENTER
            setTextColor(secondaryColor)
            visibility = View.GONE
        }

        val dialogWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(dialogWrapper).create()

        var dismissed = false
        dialog.setOnDismissListener { dismissed = true }

        class CallerRowVH(
            view: View,
            val divider: View,
            val ivIcon: ImageView,
            val tvLabel: TextView,
            val tvPkg: TextView
        ) : RecyclerView.ViewHolder(view) {
            var boundPkg: String = ""
        }

        val pickerAdapter = object : RecyclerView.Adapter<CallerRowVH>() {
            private var items: List<LauncherAppEntry> = emptyList()

            fun submit(newItems: List<LauncherAppEntry>) {
                items = newItems
                notifyDataSetChanged()
            }

            override fun getItemCount(): Int = items.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CallerRowVH {
                val wrapper = LinearLayout(this@JumpGuardActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val divider = View(this@JumpGuardActivity).apply {
                    setBackgroundColor(dividerColor)
                }
                wrapper.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
                val row = LinearLayout(this@JumpGuardActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                    setBackgroundResource(R.drawable.bg_item_ripple)
                    isClickable = true
                    isFocusable = true
                }
                val ivIcon = ImageView(this@JumpGuardActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                row.addView(ivIcon, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(12) })
                val col = LinearLayout(this@JumpGuardActivity).apply { orientation = LinearLayout.VERTICAL }
                val tvLabel = TextView(this@JumpGuardActivity).apply {
                    textSize = 15f
                    setTextColor(primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvPkg = TextView(this@JumpGuardActivity).apply {
                    textSize = 11.5f
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                col.addView(tvLabel)
                col.addView(tvPkg)
                row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                wrapper.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                return CallerRowVH(wrapper, divider, ivIcon, tvLabel, tvPkg)
            }

            override fun onBindViewHolder(holder: CallerRowVH, position: Int) {
                val entry = items[position]
                holder.divider.visibility = if (position == 0) View.GONE else View.VISIBLE
                holder.tvLabel.text = entry.label
                holder.tvPkg.text = entry.pkg
                holder.boundPkg = entry.pkg

                val cached = appMeta.getCachedIcon(entry.pkg)
                if (cached != null) {
                    holder.ivIcon.setBackgroundResource(0)
                    holder.ivIcon.setImageDrawable(cached)
                } else {
                    holder.ivIcon.setImageDrawable(null)
                    holder.ivIcon.setBackgroundResource(R.drawable.bg_grid_icon_tile)
                    appMeta.loadIconAsync(entry.pkg) { drawable ->
                        if (holder.boundPkg == entry.pkg) {
                            holder.ivIcon.setBackgroundResource(0)
                            holder.ivIcon.setImageDrawable(drawable)
                        }
                    }
                }
                (holder.itemView as ViewGroup).getChildAt(1).setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dialog.dismiss()
                    onPicked(entry.pkg)
                }
            }
        }

        val rvApps = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@JumpGuardActivity)
            adapter = pickerAdapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = false
        }
        listSlot.addView(rvApps, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        listSlot.addView(loadingSpinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        listSlot.addView(tvPickerEmpty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(listSlot, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, listHeight))

        var launchableEntries: List<LauncherAppEntry> = appMeta.getCachedLaunchableApps().orEmpty()
        var launchableSet: Set<String> = launchableEntries.map { it.pkg }.toHashSet()
        var loaded = appMeta.getCachedLaunchableApps() != null
        var searchSeq = 0

        fun applyFilter(query: String) {
            if (!loaded) return
            loadingSpinner.visibility = View.GONE
            val seq = ++searchSeq
            val q = query.trim().lowercase(Locale.getDefault())
            val base = if (q.isEmpty()) {
                launchableEntries
            } else {
                launchableEntries.filter { entry ->
                    entry.label.lowercase(Locale.getDefault()).contains(q) ||
                        entry.pkg.lowercase(Locale.getDefault()).contains(q)
                }
            }
            pickerAdapter.submit(base)
            tvPickerEmpty.visibility = if (base.isEmpty()) View.VISIBLE else View.GONE
            rvApps.visibility = if (base.isEmpty()) View.GONE else View.VISIBLE

            // 输入含 "." 的包名时在后台补充搜索无桌面图标的系统/后台应用，零阻塞主线程
            if (q.contains('.')) {
                val baseSnapshot = base
                val launchSetSnapshot = launchableSet
                AppMetaCache.bgExecutor.execute {
                    val extra = runCatching {
                        packageManager.getInstalledApplications(PackageManager.MATCH_ALL)
                            .asSequence()
                            .filter { it.packageName !in launchSetSnapshot && it.packageName.lowercase(Locale.getDefault()).contains(q) }
                            .take(15)
                            .map { LauncherAppEntry(it.packageName, appMeta.getLabelFromAppInfo(it.packageName, it)) }
                            .toList()
                    }.getOrDefault(emptyList())
                    if (extra.isNotEmpty()) {
                        val combined = baseSnapshot + extra
                        AppMetaCache.mainHandler.post {
                            if (dismissed || isFinishing || isDestroyed || seq != searchSeq) return@post
                            pickerAdapter.submit(combined)
                            tvPickerEmpty.visibility = View.GONE
                            rvApps.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                applyFilter(s?.toString().orEmpty())
            }
        })

        if (loaded) {
            applyFilter("")
        } else {
            rvApps.visibility = View.GONE
            loadingSpinner.visibility = View.VISIBLE
            appMeta.loadLaunchableAppsAsync { entries ->
                if (dismissed || isFinishing || isDestroyed) return@loadLaunchableAppsAsync
                launchableEntries = entries
                launchableSet = entries.map { it.pkg }.toHashSet()
                loaded = true
                applyFilter(searchBox.text?.toString().orEmpty())
            }
        }
        showHyperDockedSheet(dialog, contentRoot = root, enableIme = true)
    }

    private fun buildProbeIntentForRule(rule: JumpRule): Intent {
        val isRestrictedPicker = rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) ||
            rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)
        val probeMime = rule.mimeMatch.takeUnless { it.startsWith("!") }.orEmpty()
        if (isRestrictedPicker || rule.targetAction.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true)) {
            val mime = probeMime.ifEmpty {
                if (rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true)) "image/*" else "*/*"
            }
            return Intent(Intent.ACTION_GET_CONTENT).apply {
                type = mime
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        val act = rule.actionMatch.ifEmpty { Intent.ACTION_VIEW }
        if (rule.mimeMatch.isNotEmpty()) {
            if (rule.mimeMatch.startsWith("!")) {
                return Intent(act).apply {
                    type = "*/*"
                    putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
                }
            }
            val extSuffix = if (JumpRule.isFileExtensionPattern(rule.hostPattern)) rule.hostPattern else ""
            return Intent(act).apply {
                setDataAndType(Uri.parse("${ModuleConstants.DUMMY_FILE_URI_PREFIX}$extSuffix"), rule.mimeMatch)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        if (JumpRule.isFileExtensionPattern(rule.hostPattern)) {
            val ext = rule.hostPattern.removePrefix(".")
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?.takeIf { it.isNotBlank() } ?: "*/*"
            return Intent(act).apply {
                setDataAndType(Uri.parse("${ModuleConstants.DUMMY_FILE_URI_PREFIX}${rule.hostPattern}"), mime)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        if (rule.scheme == JumpRule.SCHEME_WEB || JumpRule.isPureHostPattern(rule.hostPattern)) {
            val host = if (JumpRule.isPureHostPattern(rule.hostPattern)) rule.hostPattern else "example.com"
            return Intent(Intent.ACTION_VIEW, Uri.parse("https://$host/")).apply {
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        if (rule.scheme.isNotEmpty()) {
            val sampleEmbeddedUri = allEvents.firstOrNull { ev ->
                ev.scheme.equals(rule.scheme, ignoreCase = true) &&
                    ev.dataUri.isNotEmpty() &&
                    JumpLinkUnwrapper.extractEmbeddedWebUrl(ev.dataUri) != null
            }?.dataUri
            val probeUri = sampleEmbeddedUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                ?: Uri.parse("${rule.scheme}://")
            return Intent(Intent.ACTION_VIEW, probeUri).apply {
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        if (rule.hostPattern.isNotEmpty()) {
            val uriStr = if (rule.hostPattern.contains("://")) rule.hostPattern else "https://example.com/${rule.hostPattern.trimStart('/')}"
            return Intent(Intent.ACTION_VIEW, runCatching { Uri.parse(uriStr) }.getOrNull() ?: Uri.parse("https://example.com/")).apply {
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        if (rule.targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES) {
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    Uri.parse(ModuleConstants.DUMMY_APK_URI),
                    JumpRule.APK_MIME
                )
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }
        return Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
        }
    }

    private fun showRuleActionSheet(rule: JumpRule) {
        val primaryColor = md3OnSurface()
        val secondaryColor = md3OnSurfaceVariant()
        val accentColor = md3Primary()
        val selectedChipColor = md3OnSecondaryContainer()
        val onPrimaryColor = md3OnPrimary()
        val warningColor = ContextCompat.getColor(this, R.color.hyper_warning)
        val dangerColor = md3Error()

        val isRestrictedPicker = rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) ||
            rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)
        val isDowngradeCapable = isRestrictedPicker ||
            rule.targetAction.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true)
        val canEditHostPattern = rule.hostPattern.isNotEmpty() && !isDowngradeCapable

        var selectedCallerPkg = rule.callerPkg
        var selectedAction = rule.action
        var selectedReroutePkg = rule.reroutePkg
        var selectedRerouteComp = rule.rerouteComponent
        var currentPattern = rule.hostPattern

        fun buildPreviewRule(): JumpRule {
            val normalizedPat = if (canEditHostPattern) JumpRule.normalizeHostPattern(currentPattern) else rule.hostPattern
            val nextTargetAction = when {
                selectedAction == JumpRuleAction.REROUTE && isDowngradeCapable -> JumpRule.ACTION_GET_CONTENT
                selectedAction == JumpRuleAction.REROUTE -> rule.targetAction
                else -> ""
            }
            return rule.copy(
                callerPkg = selectedCallerPkg,
                hostPattern = normalizedPat,
                action = selectedAction,
                targetAction = nextTargetAction,
                reroutePkg = if (selectedAction == JumpRuleAction.REROUTE) selectedReroutePkg else "",
                rerouteComponent = if (selectedAction == JumpRuleAction.REROUTE) selectedRerouteComp else ""
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(22))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        // 标题行：左侧标题 +（非编辑关键词时）一行精炼匹配对象，右侧轻量红字「删除」
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            setText(R.string.jump_rule_edit_title)
            textSize = 18.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
        })
        if (!canEditHostPattern) {
            val targetDesc = when {
                rule.actionMatch.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) -> getString(R.string.grid_opt_pick_image)
                rule.actionMatch.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true) -> getString(R.string.grid_opt_pick_file)
                rule.mimeMatch.isNotEmpty() -> JumpRule.formatMimeShortLabel(rule.mimeMatch)
                rule.targetPkg != JumpRule.ANY_PKG -> appMeta.get(rule.targetPkg).label
                rule.scheme == JumpRule.SCHEME_WEB -> getString(R.string.jump_rule_web_links)
                rule.scheme.isNotEmpty() -> "${rule.scheme}://"
                rule.actionMatch.isNotEmpty() -> rule.actionMatch.substringAfterLast('.')
                else -> ""
            }
            if (targetDesc.isNotEmpty()) {
                titleCol.addView(
                    TextView(this).apply {
                        text = targetDesc
                        textSize = 12.5f
                        setTextColor(secondaryColor)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(2)
                    }
                )
            }
        }
        titleRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        titleRow.addView(
            TextView(this).apply {
                setText(R.string.action_delete)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(dangerColor)
                setPadding(dp(10), dp(6), dp(2), dp(6))
                background = ContextCompat.getDrawable(this@JumpGuardActivity, R.drawable.bg_item_ripple)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    dialog.dismiss()
                    removeRuleById(rule.id)
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(titleRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        var editPattern: EditText? = null
        if (canEditHostPattern) {
            root.addView(
                TextView(this).apply {
                    setText(R.string.jump_rule_pattern_label)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(secondaryColor)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                    bottomMargin = dp(6)
                }
            )
            editPattern = EditText(this).apply {
                setText(rule.hostPattern)
                setSelection(rule.hostPattern.length)
                setHint(R.string.jump_add_domain_hint)
                textSize = 14.5f
                setTextColor(primaryColor)
                setHintTextColor(secondaryColor)
                setBackgroundResource(R.drawable.bg_input_field)
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isSingleLine = true
            }
            root.addView(editPattern, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 生效范围（单行搞定：全局生效 | 仅限某应用 ▾）
        root.addView(
            TextView(this).apply {
                setText(R.string.jump_scope_label)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
                bottomMargin = dp(8)
            }
        )
        val scopeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var chipScopeGlobal: TextView
        lateinit var chipScopeCaller: TextView
        lateinit var targetSection: LinearLayout
        lateinit var ivTargetIcon: ImageView
        lateinit var tvTargetLabel: TextView
        lateinit var tvEditPreview: TextView
        lateinit var btnConfirm: TextView
        val actionChips = LinkedHashMap<JumpRuleAction, TextView>()

        fun updateEditPreview() {
            val preview = buildPreviewRule()
            tvEditPreview.text = getString(
                R.string.jump_rule_edit_preview,
                formatRuleHumanPreview(preview, includeAction = true)
            )
        }

        fun updateActionSection() {
            actionChips.forEach { (act, chip) ->
                val sel = act == selectedAction
                chip.setBackgroundResource(if (sel) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
                chip.setTextColor(
                    when {
                        !sel -> secondaryColor
                        act == JumpRuleAction.BLOCK -> dangerColor
                        act == JumpRuleAction.ASK -> warningColor
                        else -> selectedChipColor
                    }
                )
                chip.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            val showTargetRow = selectedAction == JumpRuleAction.REROUTE && selectedReroutePkg.isNotEmpty()
            targetSection.visibility = if (showTargetRow) View.VISIBLE else View.GONE
            if (showTargetRow) {
                val meta = appMeta.get(selectedReroutePkg)
                ivTargetIcon.setImageDrawable(meta.icon)
                tvTargetLabel.text = appMeta.formatRerouteTarget(selectedReroutePkg, selectedRerouteComp)
            }
            btnConfirm.setText(
                if (selectedAction == JumpRuleAction.REROUTE && selectedReroutePkg.isEmpty()) {
                    R.string.jump_domain_btn_next_target
                } else {
                    R.string.jump_domain_btn_save
                }
            )
            updateEditPreview()
        }

        fun updateScopeSection() {
            val isGlobal = selectedCallerPkg == JumpRule.ANY_PKG
            chipScopeGlobal.setBackgroundResource(if (isGlobal) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            chipScopeGlobal.setTextColor(if (isGlobal) selectedChipColor else secondaryColor)
            chipScopeGlobal.typeface = if (isGlobal) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            chipScopeCaller.setBackgroundResource(if (!isGlobal) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected)
            chipScopeCaller.setTextColor(if (!isGlobal) selectedChipColor else secondaryColor)
            chipScopeCaller.typeface = if (!isGlobal) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

            if (isGlobal) {
                chipScopeCaller.setText(R.string.jump_scope_pick_caller)
            } else {
                val meta = appMeta.get(selectedCallerPkg)
                chipScopeCaller.text = getString(R.string.jump_scope_caller_dropdown, meta.label)
            }
            updateEditPreview()
        }

        chipScopeGlobal = TextView(this).apply {
            setText(R.string.jump_scope_global)
            textSize = 13.5f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.96f)
            setOnClickListener {
                if (selectedCallerPkg != JumpRule.ANY_PKG) {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    selectedCallerPkg = JumpRule.ANY_PKG
                    updateScopeSection()
                }
            }
        }
        chipScopeCaller = TextView(this).apply {
            setText(R.string.jump_scope_pick_caller)
            textSize = 13.5f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.96f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                showCallerAppPickerSheet { pickedPkg ->
                    selectedCallerPkg = pickedPkg
                    updateScopeSection()
                }
            }
        }
        scopeRow.addView(chipScopeGlobal, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        scopeRow.addView(chipScopeCaller, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(scopeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 处置方式（改道 / 询问 / 拦截 三向互切）
        root.addView(
            TextView(this).apply {
                setText(R.string.jump_domain_action_label)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
                bottomMargin = dp(8)
            }
        )
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val actionSpecs = buildList {
            add(JumpRuleAction.REROUTE to R.string.jump_domain_action_reroute_short)
            add(JumpRuleAction.ASK to R.string.jump_domain_action_ask_short)
            add(JumpRuleAction.BLOCK to R.string.jump_domain_action_block_short)
            if (rule.action == JumpRuleAction.ALLOW) {
                add(JumpRuleAction.ALLOW to R.string.jump_domain_action_allow_short)
            }
        }
        actionSpecs.forEachIndexed { idx, (act, labelRes) ->
            val chip = TextView(this).apply {
                setText(labelRes)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(9), dp(8), dp(9))
                isClickable = true
                isFocusable = true
                attachHyperPressEffect(0.96f)
                setOnClickListener {
                    if (selectedAction != act) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        selectedAction = act
                        updateActionSection()
                    }
                }
            }
            actionChips[act] = chip
            actionRow.addView(
                chip,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
            )
        }
        root.addView(actionRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        fun openTargetPicker(onPickedTarget: (RerouteTarget) -> Unit) {
            val preview = buildPreviewRule()
            val probe = buildProbeIntentForRule(preview)
            val isKnownBrowserWrapper = preview.scheme.isNotEmpty() &&
                preview.scheme.lowercase(Locale.ROOT) in JumpLinkUnwrapper.KNOWN_BROWSER_WRAPPER_SCHEMES
            showReroutePickerDialog(
                appMeta = appMeta,
                probeIntent = probe,
                excludeCallerPkg = if (preview.callerPkg != JumpRule.ANY_PKG) preview.callerPkg else "",
                excludeOriginalTargetPkg = if (preview.targetPkg != JumpRule.ANY_PKG) preview.targetPkg else "",
                includeChooserOption = isDowngradeCapable,
                includeWebBrowsers = isKnownBrowserWrapper,
                fallbackBrowsersIfSelectedUnmatched = preview.scheme.isNotEmpty(),
                selectedPkg = selectedReroutePkg.takeIf { it.isNotEmpty() },
                onNoCandidates = {
                    Toast.makeText(this, R.string.jump_reroute_no_candidates, Toast.LENGTH_SHORT).show()
                }
            ) { target, _ ->
                onPickedTarget(target)
            }
        }

        // 改道目标展示与一键更换
        targetSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        targetSection.addView(
            TextView(this).apply {
                setText(R.string.jump_rule_target_label)
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(secondaryColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
                bottomMargin = dp(6)
            }
        )
        val targetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_code_box)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.985f)
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                openTargetPicker { target ->
                    selectedReroutePkg = target.pkg
                    selectedRerouteComp = target.componentClass
                    updateActionSection()
                }
            }
        }
        ivTargetIcon = ImageView(this)
        tvTargetLabel = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(primaryColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        targetRow.addView(ivTargetIcon, LinearLayout.LayoutParams(dp(26), dp(26)))
        targetRow.addView(tvTargetLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        targetRow.addView(
            TextView(this).apply {
                setText(R.string.jump_scope_change_caller)
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(accentColor)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        )
        targetSection.addView(targetRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(targetSection, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        tvEditPreview = TextView(this).apply {
            textSize = 12.5f
            setTextColor(secondaryColor)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        root.addView(
            tvEditPreview,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        )

        fun commitEditedRule(finalRule: JumpRule) {
            mutateConfig { cfg ->
                val withoutDuplicates = cfg.jumpRules.filterNot {
                    it.id != finalRule.id &&
                        it.callerPkg == finalRule.callerPkg &&
                        it.targetPkg == finalRule.targetPkg &&
                        it.scheme.equals(finalRule.scheme, ignoreCase = true) &&
                        it.hostPattern.equals(finalRule.hostPattern, ignoreCase = true) &&
                        it.actionMatch.equals(finalRule.actionMatch, ignoreCase = true) &&
                        it.mimeMatch.equals(finalRule.mimeMatch, ignoreCase = true)
                }
                val replaced = if (withoutDuplicates.any { it.id == finalRule.id }) {
                    withoutDuplicates.map { if (it.id == finalRule.id) finalRule else it }
                } else {
                    listOf(finalRule) + withoutDuplicates
                }
                cfg.copy(jumpRules = replaced)
            }
            Toast.makeText(this, R.string.jump_toast_rule_added, Toast.LENGTH_SHORT).show()
        }

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = TextView(this).apply {
            setText(R.string.action_cancel)
            textSize = 15.5f
            setTextColor(primaryColor)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_btn_sheet_neutral)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener { dialog.dismiss() }
        }
        btnConfirm = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(onPrimaryColor)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_intro_btn)
            isClickable = true
            isFocusable = true
            attachHyperPressEffect(0.975f)
            setOnClickListener {
                if (canEditHostPattern) {
                    val normalized = JumpRule.normalizeHostPattern(editPattern?.text?.toString().orEmpty())
                    if (normalized.isEmpty()) {
                        Toast.makeText(this@JumpGuardActivity, R.string.jump_add_domain_empty, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    currentPattern = normalized
                }
                val candidate = buildPreviewRule()
                val isSpecific = candidate.scheme.isNotEmpty() || candidate.hostPattern.isNotEmpty() ||
                    candidate.actionMatch.isNotEmpty() || candidate.mimeMatch.isNotEmpty()
                if (candidate.action == JumpRuleAction.BLOCK &&
                    candidate.targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
                    candidate.callerPkg == JumpRule.ANY_PKG &&
                    !isSpecific
                ) {
                    Toast.makeText(
                        this@JumpGuardActivity,
                        R.string.jump_rule_global_installer_block_denied,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                if (candidate.action == JumpRuleAction.REROUTE && candidate.reroutePkg.isEmpty()) {
                    dialog.dismiss()
                    openTargetPicker { target ->
                        commitEditedRule(
                            candidate.copy(
                                reroutePkg = target.pkg,
                                rerouteComponent = target.componentClass
                            )
                        )
                    }
                    return@setOnClickListener
                }
                dialog.dismiss()
                commitEditedRule(candidate)
            }
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) })
        btnRow.addView(btnConfirm, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(
            btnRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
        )

        editPattern?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                currentPattern = s?.toString().orEmpty()
                updateEditPreview()
            }
        })

        updateScopeSection()
        updateActionSection()
        showHyperDockedSheet(dialog, contentRoot = root, enableIme = canEditHostPattern)
    }

    private fun showTestJumpSheet() {
        showHyperGridSheet(
            title = getString(R.string.jump_test_title),
            options = listOf(
                HyperGridOption(R.drawable.ic_opt_image, getString(R.string.grid_opt_pick_image)),
                HyperGridOption(R.drawable.ic_opt_file, getString(R.string.grid_opt_pick_file)),
                HyperGridOption(R.drawable.ic_opt_web, getString(R.string.grid_opt_web)),
                HyperGridOption(R.drawable.ic_qs_settings, getString(R.string.grid_opt_settings)),
                HyperGridOption(R.drawable.ic_opt_store, getString(R.string.grid_opt_store))
            ),
            columns = 4
        ) { which ->
            runCatching {
                when (which) {
                    0 -> {
                        val i = Intent(JumpRule.ACTION_PICK_IMAGES).apply {
                            type = "image/*"
                            putExtra("android.provider.extra.PICK_IMAGES_MAX", 9)
                        }
                        pickerTestLauncher.launch(i)
                    }
                    1 -> {
                        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        pickerTestLauncher.launch(i)
                    }
                    2 -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")))
                    3 -> startActivity(Intent(Settings.ACTION_SETTINGS))
                    else -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.tencent.mm")))
                }
            }.onFailure {
                Toast.makeText(this, it.message ?: "Failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showTopJumpersSheet() {
        if (allEvents.isEmpty()) {
            Toast.makeText(this, R.string.jump_stats_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val grouped = allEvents.groupBy { it.callerPkg }
            .map { (pkg, list) ->
                Triple(pkg, list.size, list.count { it.disposition == JumpDisposition.BLOCKED })
            }
            .sortedByDescending { it.second }
            .take(10)

        val lines = grouped.mapIndexed { idx, (pkg, total, blocked) ->
            "${idx + 1}. " + getString(R.string.jump_stats_row, appMeta.get(pkg).label, total, blocked)
        }.joinToString("\n")

        showHyperInfoSheet(
            title = getString(R.string.jump_stats_title),
            message = lines
        )
    }
}
