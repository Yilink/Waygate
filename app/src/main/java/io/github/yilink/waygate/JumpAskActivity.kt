package io.github.yilink.waygate

import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.webkit.MimeTypeMap
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 透明询问弹窗页：当跨应用跳转命中 ASK 规则时，由 system_server 无阻塞切到此页，
 * 在原应用上方弹出澎湃风圆角底栏，供用户选择放行 / 拒绝 / 永久拦截 / 改道。
 */
class JumpAskActivity : AppCompatActivity() {

    private lateinit var appMeta: AppMetaCache
    private val mainHandler = Handler(Looper.getMainLooper())
    private var keepAliveForSubDialog = false
    private var activeToken = ""
    private var activeDialog: AlertDialog? = null
    private var actionDispatched = false
    private val askTimeoutRunnable = Runnable {
        if (isFinishing || actionDispatched || activeToken.isEmpty()) return@Runnable
        val tokenToCancel = activeToken
        cancelOriginal(tokenToCancel)
        val d = activeDialog
        activeDialog = null
        keepAliveForSubDialog = true
        runCatching { d?.dismiss() }
        keepAliveForSubDialog = false
        Toast.makeText(this, R.string.jump_ask_timeout_toast, Toast.LENGTH_SHORT).show()
        finishQuietly()
    }

    private fun scheduleAskTimeout() {
        mainHandler.removeCallbacks(askTimeoutRunnable)
        // 略早于 system_server 的 60s TTL 触发，确保原 startActivityForResult 能及时收到 RESULT_CANCELED
        val delayMs = (ModuleConstants.PENDING_ASK_TTL_MS - 1_500L).coerceAtLeast(5_000L)
        mainHandler.postDelayed(askTimeoutRunnable, delayMs)
    }

    private fun cancelAskTimeout() {
        mainHandler.removeCallbacks(askTimeoutRunnable)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupHyperEdgeToEdge()
        appMeta = AppMetaCache(this)
        handleAskIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        cancelAskTimeout()
        if (!actionDispatched && activeToken.isNotEmpty()) {
            cancelOriginal(activeToken)
        }
        val prevDialog = activeDialog
        activeDialog = null
        keepAliveForSubDialog = true
        runCatching { prevDialog?.dismiss() }
        keepAliveForSubDialog = false
        actionDispatched = false
        setIntent(intent)
        handleAskIntent(intent)
    }

    override fun onDestroy() {
        cancelAskTimeout()
        val d = activeDialog
        activeDialog = null
        runCatching { d?.dismiss() }
        if (isFinishing && !isChangingConfigurations && !actionDispatched && activeToken.isNotEmpty()) {
            cancelOriginal(activeToken)
        }
        super.onDestroy()
    }

    private fun handleAskIntent(askIntent: Intent) {
        // P0 安全校验：仅接受本次开机由 system_server 签发密钥的合法询问请求，拒绝第三方应用伪造弹窗篡改规则
        val secret = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_SECRET)
        if (!GuardStore.verifyAskSecret(this, secret)) {
            activeToken = ""
            finishQuietly()
            return
        }

        val token = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_TOKEN).orEmpty()
        val callerPkg = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_CALLER).orEmpty()
        val targetPkg = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_TARGET).orEmpty()
        val targetClass = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_TARGET_CLASS).orEmpty()
        val action = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_ACTION).orEmpty()
        val dataUri = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_URI).orEmpty()
        val scheme = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_SCHEME).orEmpty()
        val mimeType = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_MIME).orEmpty()
        val matchedRuleId = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_ID).orEmpty()
        val matchedRuleCaller = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_CALLER).orEmpty()
        val matchedRuleTarget = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_TARGET).orEmpty()
        val matchedRuleScheme = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_SCHEME).orEmpty()
        val matchedRuleHost = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_HOST).orEmpty()
        val matchedRuleAction = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_ACTION).orEmpty()
        val matchedRuleMime = askIntent.getStringExtra(ModuleConstants.EXTRA_ASK_RULE_MIME).orEmpty()

        if (token.isEmpty() || callerPkg.isEmpty() || targetPkg.isEmpty()) {
            activeToken = ""
            finishQuietly()
            return
        }

        activeToken = token
        actionDispatched = false
        scheduleAskTimeout()
        showAskSheet(
            token = token,
            callerPkg = callerPkg,
            targetPkg = targetPkg,
            targetClass = targetClass,
            action = action,
            dataUri = dataUri,
            scheme = scheme,
            mimeType = mimeType,
            matchedRuleId = matchedRuleId,
            matchedRuleCaller = matchedRuleCaller,
            matchedRuleTarget = matchedRuleTarget,
            matchedRuleScheme = matchedRuleScheme,
            matchedRuleHost = matchedRuleHost,
            matchedRuleAction = matchedRuleAction,
            matchedRuleMime = matchedRuleMime
        )
    }

    private fun showAskSheet(
        token: String,
        callerPkg: String,
        targetPkg: String,
        targetClass: String,
        action: String,
        dataUri: String,
        scheme: String,
        mimeType: String,
        matchedRuleId: String,
        matchedRuleCaller: String,
        matchedRuleTarget: String,
        matchedRuleScheme: String,
        matchedRuleHost: String,
        matchedRuleAction: String,
        matchedRuleMime: String
    ) {
        val callerMeta = appMeta.get(callerPkg)
        val targetMeta = appMeta.get(targetPkg)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(22))
        }
        root.addView(
            View(this).apply { setBackgroundResource(R.drawable.bg_handle_bar) },
            LinearLayout.LayoutParams(dp(38), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundResource(R.drawable.bg_sheet_docked)
            clipToOutline = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                root,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()

        // 标题行：来源图标 -> 目标图标 + 询问标签
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ImageView(this).apply { setImageDrawable(callerMeta.icon) }, LinearLayout.LayoutParams(dp(30), dp(30)))
        header.addView(
            TextView(this).apply {
                text = " → "
                textSize = 16f
                setTextColor(this@JumpAskActivity.md3OnSurfaceVariant())
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        header.addView(ImageView(this).apply { setImageDrawable(targetMeta.icon) }, LinearLayout.LayoutParams(dp(30), dp(30)))
        header.addView(
            TextView(this).apply {
                setText(R.string.jump_ask_sheet_title)
                textSize = 18f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(this@JumpAskActivity.md3OnSurface())
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        )
        header.addView(
            TextView(this).apply {
                setText(R.string.jump_rule_badge_ask)
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(3), dp(8), dp(3))
                setBackgroundResource(R.drawable.bg_badge_asked)
                setTextColor(ContextCompat.getColor(this@JumpAskActivity, R.color.hyper_warning))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 副标题：「A 想跳转到 B」
        root.addView(
            TextView(this).apply {
                text = getString(R.string.jump_ask_subtitle, callerMeta.label, targetMeta.label)
                textSize = 15f
                setTextColor(this@JumpAskActivity.md3OnSurfaceVariant())
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        // 轻量摘要行 + 可原地展开的 Intent X-Ray 代码框（平时清爽，极客随点随看）
        val summaryLine = when {
            dataUri.isNotEmpty() -> dataUri
            mimeType.isNotEmpty() -> "$mimeType · ${action.substringAfterLast('.')}"
            action.isNotEmpty() -> action.substringAfterLast('.')
            else -> targetPkg
        }
        val detail = StringBuilder().apply {
            appendLine("Caller : $callerPkg")
            appendLine("Target : $targetPkg${if (targetClass.isNotEmpty()) "/${targetClass.removePrefix(targetPkg)}" else ""}")
            if (action.isNotEmpty()) appendLine("Action : $action")
            if (scheme.isNotEmpty()) appendLine("Scheme : $scheme://")
            if (mimeType.isNotEmpty()) appendLine("MIME   : $mimeType")
            if (dataUri.isNotEmpty()) append("URI    : ${dataUri.take(512)}")
        }.toString().trimEnd()

        val summaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_code_box)
            setPadding(dp(12), dp(9), dp(10), dp(9))
        }
        val tvSummaryText = TextView(this).apply {
            text = summaryLine
            textSize = 12f
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setTextColor(this@JumpAskActivity.md3OnSurfaceVariant())
        }
        val tvToggleDetail = TextView(this).apply {
            setText(R.string.jump_ask_detail_expand)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(this@JumpAskActivity.md3Primary())
            setPadding(dp(8), dp(2), dp(2), dp(2))
        }
        summaryRow.addView(tvSummaryText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        summaryRow.addView(tvToggleDetail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(
            summaryRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        )

        val detailBox = TextView(this).apply {
            text = detail
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            setTextColor(this@JumpAskActivity.md3OnSurfaceVariant())
            setBackgroundResource(R.drawable.bg_code_box)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
            visibility = View.GONE
        }
        root.addView(
            detailBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )
        var detailExpanded = false
        summaryRow.setOnClickListener {
            detailExpanded = !detailExpanded
            detailBox.visibility = if (detailExpanded) View.VISIBLE else View.GONE
            tvToggleDetail.setText(if (detailExpanded) R.string.jump_ask_detail_collapse else R.string.jump_ask_detail_expand)
        }

        fun makePill(label: String, bgRes: Int, textColor: Int, bold: Boolean = true, onClick: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                textSize = 14.5f
                setTextColor(textColor)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), 0, dp(10), 0)
                setBackgroundResource(bgRes)
                isClickable = true
                isFocusable = true
                attachHyperPressEffect(0.975f)
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onClick()
                }
            }

        val primaryText = md3OnSurface()
        val onPrimaryText = md3OnPrimary()
        val accentText = md3Primary()
        val dangerText = md3Error()

        // 第一排主按钮：拒绝 / 仅本次放行
        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        topRow.addView(
            makePill(
                label = getString(R.string.jump_ask_deny_once),
                bgRes = R.drawable.bg_btn_sheet_neutral,
                textColor = primaryText,
                bold = false
            ) {
                cancelOriginal(token)
                dialog.dismiss()
                finishQuietly()
            },
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(10) }
        )
        topRow.addView(
            makePill(
                label = getString(R.string.jump_ask_allow_once),
                bgRes = R.drawable.bg_intro_btn,
                textColor = onPrimaryText,
                bold = true
            ) {
                actionDispatched = true
                activeDialog = null
                replayOriginal(token, null)
                runCatching { dialog.dismiss() }
            },
            LinearLayout.LayoutParams(0, dp(42), 1f)
        )
        root.addView(
            topRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        )

        // 第二排次按钮并排：改道打开… | 永久拦截（从 4 排精简为 2 排，单手更顺手）
        val bottomRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (action != Intent.ACTION_CHOOSER) {
            bottomRow.addView(
                makePill(
                    label = getString(R.string.jump_ask_reroute_short),
                    bgRes = R.drawable.bg_btn_sheet_neutral,
                    textColor = accentText,
                    bold = true
                ) {
                    keepAliveForSubDialog = true
                    activeDialog = null
                    runCatching { dialog.dismiss() }
                    showReroutePicker(token, callerPkg, targetPkg, targetClass, action, dataUri, mimeType) {
                        if (!isFinishing && !actionDispatched) {
                            showAskSheet(
                                token = token,
                                callerPkg = callerPkg,
                                targetPkg = targetPkg,
                                targetClass = targetClass,
                                action = action,
                                dataUri = dataUri,
                                scheme = scheme,
                                mimeType = mimeType,
                                matchedRuleId = matchedRuleId,
                                matchedRuleCaller = matchedRuleCaller,
                                matchedRuleTarget = matchedRuleTarget,
                                matchedRuleScheme = matchedRuleScheme,
                                matchedRuleHost = matchedRuleHost,
                                matchedRuleAction = matchedRuleAction,
                                matchedRuleMime = matchedRuleMime
                            )
                        }
                    }
                },
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(10) }
            )
        }
        bottomRow.addView(
            makePill(
                label = getString(R.string.jump_ask_block_forever_short),
                bgRes = R.drawable.bg_btn_sheet_neutral,
                textColor = dangerText,
                bold = true
            ) {
                cancelOriginal(token)
                activeDialog = null
                runCatching { dialog.dismiss() }
                savePermanentBlock(
                    callerPkg = callerPkg,
                    targetPkg = targetPkg,
                    matchedRuleId = matchedRuleId,
                    matchedRuleCaller = matchedRuleCaller,
                    matchedRuleTarget = matchedRuleTarget,
                    matchedRuleScheme = matchedRuleScheme,
                    matchedRuleHost = matchedRuleHost,
                    matchedRuleAction = matchedRuleAction,
                    matchedRuleMime = matchedRuleMime
                )
                finishQuietly()
            },
            LinearLayout.LayoutParams(0, dp(40), 1f)
        )
        root.addView(
            bottomRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        )

        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                if (!keepAliveForSubDialog && !isFinishing) {
                    if (!actionDispatched) cancelOriginal(token)
                    finishQuietly()
                }
            }
        }
        activeDialog = dialog
        showHyperDockedSheet(dialog, contentRoot = root)
    }

    private fun showReroutePicker(
        token: String,
        callerPkg: String,
        targetPkg: String,
        targetClass: String,
        action: String,
        dataUri: String,
        mimeType: String,
        onBackToAsk: () -> Unit
    ) {
        val isPickImages = action.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true)
        val isOpenDocument = action.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)
        val isRestrictedPicker = isPickImages || isOpenDocument
        val isGenericAppLaunch = dataUri.isEmpty() && mimeType.isEmpty() &&
            (action.isEmpty() || action == Intent.ACTION_MAIN)

        val probeIntent = when {
            isRestrictedPicker -> Intent(Intent.ACTION_GET_CONTENT).apply {
                type = mimeType.ifEmpty { if (isPickImages) "image/*" else "*/*" }
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
            isGenericAppLaunch -> Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
            else -> Intent(action.ifEmpty { Intent.ACTION_VIEW }).apply {
                if (dataUri.isNotEmpty()) {
                    val uri = runCatching { Uri.parse(dataUri) }.getOrNull()
                    if (uri != null) {
                        val effectiveMime = mimeType.ifEmpty {
                            if (uri.scheme.equals("content", ignoreCase = true) ||
                                uri.scheme.equals("file", ignoreCase = true)
                            ) {
                                val ext = JumpRule.extractFileExtensionKeyword(dataUri).removePrefix(".")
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
                } else if (mimeType.isNotEmpty()) {
                    type = mimeType
                }
                putExtra(ModuleConstants.EXTRA_RAW_QUERY, true)
            }
        }

        showReroutePickerDialog(
            appMeta = appMeta,
            probeIntent = probeIntent,
            excludeCallerPkg = callerPkg,
            excludeOriginalTargetPkg = if (isRestrictedPicker) "" else targetPkg,
            excludeOriginalTargetClass = if (isRestrictedPicker) "" else targetClass,
            includeChooserOption = isRestrictedPicker,
            onDialogReady = { dialog ->
                keepAliveForSubDialog = false
                activeDialog = dialog
            },
            onDialogDismissed = { dialog, picked ->
                if (activeDialog === dialog) {
                    activeDialog = null
                    if (!picked && !keepAliveForSubDialog && !isFinishing && !actionDispatched) {
                        onBackToAsk()
                    }
                }
            },
            onNoCandidates = {
                keepAliveForSubDialog = false
                Toast.makeText(this, R.string.jump_reroute_no_candidates, Toast.LENGTH_SHORT).show()
                onBackToAsk()
            }
        ) { target, _ ->
            keepAliveForSubDialog = false
            actionDispatched = true
            activeDialog = null
            replayOriginal(token, target.pkg, target.componentClass)
        }
    }

    private fun replayOriginal(token: String, reroutePkg: String?, rerouteComponent: String = "") {
        cancelAskTimeout()
        actionDispatched = true
        runCatching {
            val replay = Intent(ModuleConstants.ACTION_JUMP_REPLAY).apply {
                setClassName(packageName, JumpAskActivity::class.java.name)
                putExtra(ModuleConstants.EXTRA_ASK_TOKEN, token)
                if (!reroutePkg.isNullOrBlank()) {
                    putExtra(ModuleConstants.EXTRA_REPLAY_REROUTE_PKG, reroutePkg)
                }
                if (rerouteComponent.isNotBlank()) {
                    putExtra(ModuleConstants.EXTRA_REPLAY_REROUTE_COMPONENT, rerouteComponent)
                }
            }
            startActivity(replay)
        }
        finishQuietly()
    }

    private fun cancelOriginal(token: String) {
        cancelAskTimeout()
        if (actionDispatched || token.isEmpty()) return
        actionDispatched = true
        runCatching {
            val cancel = Intent(ModuleConstants.ACTION_JUMP_CANCEL).apply {
                setClassName(packageName, JumpAskActivity::class.java.name)
                putExtra(ModuleConstants.EXTRA_ASK_TOKEN, token)
            }
            startActivity(cancel)
        }
    }

    private fun savePermanentBlock(
        callerPkg: String,
        targetPkg: String,
        matchedRuleId: String,
        matchedRuleCaller: String,
        matchedRuleTarget: String,
        matchedRuleScheme: String,
        matchedRuleHost: String,
        matchedRuleAction: String,
        matchedRuleMime: String
    ) {
        val current = GuardStore.load(this)
        val existingRule = matchedRuleId.takeIf { it.isNotEmpty() }?.let { id ->
            current.jumpRules.firstOrNull { it.id == id }
        }
        val baseCaller = existingRule?.callerPkg ?: matchedRuleCaller.ifEmpty { callerPkg }
        val baseTarget = existingRule?.targetPkg ?: matchedRuleTarget.ifEmpty {
            if (matchedRuleHost.isNotEmpty() ||
                matchedRuleMime.isNotEmpty() ||
                matchedRuleScheme.isNotEmpty() ||
                matchedRuleAction.isNotEmpty() ||
                targetPkg in JumpRule.RESOLVER_TARGET_PACKAGES
            ) {
                JumpRule.ANY_PKG
            } else {
                targetPkg
            }
        }
        val baseScheme = existingRule?.scheme ?: matchedRuleScheme
        val baseHost = existingRule?.hostPattern ?: matchedRuleHost
        val baseAction = existingRule?.actionMatch ?: matchedRuleAction
        val baseMime = existingRule?.mimeMatch ?: matchedRuleMime
        val isSpecific = baseScheme.isNotEmpty() || baseHost.isNotEmpty() || baseAction.isNotEmpty() || baseMime.isNotEmpty()
        // 禁止将全局系统安装器询问升级为无条件全局拦截，自动收窄为当前来源 App
        val effectiveCaller = if (baseTarget in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
            baseCaller == JumpRule.ANY_PKG &&
            !isSpecific
        ) {
            callerPkg
        } else {
            baseCaller
        }
        val newRule = if (existingRule != null && effectiveCaller == existingRule.callerPkg) {
            existingRule.copy(
                action = JumpRuleAction.BLOCK,
                reroutePkg = "",
                rerouteComponent = "",
                targetAction = "",
                enabled = true
            )
        } else {
            JumpRule(
                callerPkg = effectiveCaller,
                targetPkg = baseTarget,
                scheme = baseScheme,
                hostPattern = baseHost,
                actionMatch = baseAction,
                mimeMatch = baseMime,
                action = JumpRuleAction.BLOCK
            )
        }
        val cleaned = current.jumpRules.filterNot {
            (matchedRuleId.isNotEmpty() && it.id == matchedRuleId && effectiveCaller == baseCaller) ||
                (it.callerPkg == newRule.callerPkg &&
                    it.targetPkg == newRule.targetPkg &&
                    it.scheme.equals(newRule.scheme, ignoreCase = true) &&
                    it.hostPattern.equals(newRule.hostPattern, ignoreCase = true) &&
                    it.actionMatch.equals(newRule.actionMatch, ignoreCase = true) &&
                    it.mimeMatch.equals(newRule.mimeMatch, ignoreCase = true))
        }
        GuardStore.save(this, current.copy(jumpRules = listOf(newRule) + cleaned))
        runCatching {
            contentResolver.call(
                ModuleConstants.CONTENT_URI,
                ModuleConstants.METHOD_NOTIFY_CHANGED,
                null,
                null
            )
        }
        Toast.makeText(this, R.string.jump_toast_rule_added, Toast.LENGTH_SHORT).show()
    }

    private fun Int.spToFloat(): Float = this.toFloat()

    @Suppress("DEPRECATION")
    private fun finishQuietly() {
        finish()
        overridePendingTransition(0, 0)
    }
}
