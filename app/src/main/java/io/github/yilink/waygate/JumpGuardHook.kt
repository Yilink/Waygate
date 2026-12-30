package io.github.yilink.waygate

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.widget.Toast
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 核心两阶段 ActivityStarter 守门员 Hook：
 * - 阶段一（mGlobalLock 外）：Hook Request.resolveActivity，安全执行改道重解析、询问替换、外链直达与多用户回退；
 * - 阶段二（mGlobalLock 内）：Hook ActivityStarter.executeRequest，仅执行纯内存决策消费、RESULT_CANCELED 补发与 SafeActivityOptions 清理。
 */
internal class JumpGuardHook(private val module: XposedModule) {

    companion object {
        private const val TAG = ModuleConstants.TAG

        private const val MAX_JUMP_EVENTS = 200
        private const val MAX_PUSH_JSON_CHARS = 96 * 1024
        private const val LIVE_PUSH_WINDOW_MS = 25_000L
        private const val BLOCK_TOAST_THROTTLE_MS = 1_500L
        private const val PENDING_ASK_TTL_MS = ModuleConstants.PENDING_ASK_TTL_MS
        private const val MAX_PENDING_ASKS = 32
        private const val WAKEPATH_REPLAY_TTL_MS = 30_000L
        private const val MAX_WAKEPATH_REPLAYS = 16
        private const val REROUTE_LOOP_TTL_MS = 1_500L
        private const val MAX_RECENT_REROUTES = 32
        private const val UID_PKG_CACHE_TTL_MS = 30_000L
        private const val PENDING_DECISION_TTL_MS = 10_000L
        private const val HOME_LAUNCHER_CACHE_TTL_MS = 60_000L
        // AOSP ActivityManager.START_ABORTED = 102：内部明确中止（避免 waitResultIfNeeded/MetricsLogger 误等空 ActivityRecord），
        // 对外仍经 ActivityStarter.getExternalResult 转为 START_SUCCESS (0)，不会让调用方崩溃。
        private const val START_ABORTED = 102

        private val PICK_IMAGES_ONLY_EXTRAS = arrayOf(
            "android.provider.extra.PICK_IMAGES_MAX",
            "android.provider.extra.PICK_IMAGES_LAUNCH_TAB",
            "android.provider.extra.PICK_IMAGES_ACCENT_COLOR",
            "android.provider.extra.PICK_IMAGES_IN_ORDER",
            "android.provider.extra.PICK_IMAGES_PRE_SELECTED_URIS"
        )

        private val PROTECTED_TARGET_PACKAGES = JumpRule.HARD_PROTECTED_TARGET_PACKAGES
        private val RESOLVER_TARGET_PACKAGES = JumpRule.RESOLVER_TARGET_PACKAGES

        private val STATIC_HOME_LAUNCHER_PACKAGES = setOf(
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
            "com.hihonor.android.launcher"
        )
    }

    private data class CachedUidPkg(
        val pkg: String,
        val cachedAt: Long
    )

    private data class PendingAsk(
        val createdAt: Long,
        val origIntent: Intent,
        val unwrappedChooserIntent: Intent? = null,
        val origActivityInfo: ActivityInfo?,
        val origResolveInfo: Any?,
        val origResolvedType: String?,
        val origComponentSpecified: Any?,
        val origIntentGrants: Any?,
        val origEphemeralIntent: Any?,
        val origCaller: Any?,
        val origCallingPackage: String?,
        val origCallingFeatureId: String?,
        val origCallingUid: Int,
        val origCallingPid: Int,
        val origEffectiveCallingUid: Int,
        val origEffectiveCallingPid: Int,
        val origUserId: Int,
        val origResultTo: Any?,
        val origResultWho: String?,
        val origRequestCode: Int,
        val origIntentCreatorUid: Int = -1,
        val origIntentCreatorPackage: String? = null,
        val callerPkg: String,
        val targetPkg: String,
        val targetClass: String,
        val action: String,
        val dataUri: String,
        val scheme: String,
        val mimeType: String
    )

    private data class PendingWakePathReplay(
        val createdAt: Long,
        val callerPkg: String,
        val action: String,
        val fullDataUri: String,
        val reroutePkg: String,
        val rerouteComponent: String,
        val origTargetPkg: String,
        val origTargetClass: String,
        val hops: Int = 0
    )

    private sealed class PendingRequestDecision(
        val createdAt: Long = SystemClock.elapsedRealtime()
    ) {
        var expectedIntent: Intent? = null

        class AlreadyHandled : PendingRequestDecision()
        class SilentDrop : PendingRequestDecision()
        class CancelAsk(
            val resultTo: Any?,
            val resultWho: String?,
            val requestCode: Int
        ) : PendingRequestDecision()
        class Block(
            val callerPkg: String,
            val targetPkg: String,
            val targetClass: String,
            val action: String,
            val dataUri: String,
            val scheme: String,
            val mimeType: String,
            val matchedRuleId: String,
            val userId: Int,
            val debugLogging: Boolean,
            val showToast: Boolean
        ) : PendingRequestDecision()
    }

    private val jumpEventsLock = Any()
    private val jumpEvents = ArrayDeque<JumpEvent>(MAX_JUMP_EVENTS)
    private val jumpEventSeq = AtomicLong(1L)
    private val diagErrors = GuardDiagErrorBuffer()
    private val uidPkgCache = LinkedHashMap<Int, CachedUidPkg>(128, 0.75f, true)
    private val pendingAsksLock = Any()
    private val pendingAsks = LinkedHashMap<String, PendingAsk>(16)
    private val wakePathReplaysLock = Any()
    private val wakePathReplays = LinkedHashMap<String, PendingWakePathReplay>(8)

    @Volatile
    private var hasPendingWakePathReplay = false

    private val recentReroutesLock = Any()
    private val recentReroutes = LinkedHashMap<String, Long>(16)
    private val pendingDecisionsLock = Any()
    private val pendingDecisions = IdentityHashMap<Any, PendingRequestDecision>(16)
    private val inInternalResolve = ThreadLocal<Boolean>()

    @Volatile
    private var lastLiveSyncRequestAt = 0L

    private val jumpPushPending = AtomicBoolean(false)

    @Volatile
    private var lastBlockToastAt = 0L

    @Volatile
    private var cachedDynamicHomeLaunchers: Set<String> = emptySet()

    @Volatile
    private var lastHomeLauncherRefreshAt = -HOME_LAUNCHER_CACHE_TTL_MS

    @Volatile
    private var mUserHandleOf: Method? = null

    @Volatile
    private var mCreateContextAsUser: Method? = null

    @Volatile
    private var mSafeOptionsAbort: Method? = null

    @Volatile
    private var cachedAtmsGetPmInternal: Method? = null

    @Volatile
    private var cachedAtmsGetProcessController: Method? = null

    @Volatile
    private var cachedPmInternalQueryActivities: Method? = null

    @Volatile
    private var cachedWpcInfoField: Field? = null

    @Volatile
    private var cachedWpcGetPid: Method? = null

    @Volatile
    private var cachedAtmsGlobalLockField: Field? = null

    fun onLiveSyncRequested() {
        lastLiveSyncRequestAt = SystemClock.elapsedRealtime()
        pushJumpEventsToApp()
    }

    fun onClearEventsRequested() {
        synchronized(jumpEventsLock) { jumpEvents.clear() }
        lastLiveSyncRequestAt = SystemClock.elapsedRealtime()
        pushJumpEventsToApp(isClearAck = true)
    }

    fun clearPendingDecisions() {
        synchronized(pendingDecisionsLock) { pendingDecisions.clear() }
    }

    internal fun recordDiagError(tag: String, detail: String) {
        diagErrors.record(tag, detail)
    }

    internal fun snapshotDiagErrorsJson(): String = diagErrors.toJsonArrayString()

    /** 安装 ActivityStarter 两阶段 Hook，返回 (resolveActivityHooked, executeRequestHooked)。 */
    fun install(classLoader: ClassLoader): Pair<Boolean, Boolean> {
        var resolveActivityHooked = false
        var executeRequestHooked = false
        runCatching {
            val starterClass = Class.forName("com.android.server.wm.ActivityStarter", false, classLoader)
            val requestClass = Class.forName("com.android.server.wm.ActivityStarter\$Request", false, classLoader)

            val executeRequestMethod = starterClass.declaredMethods.firstOrNull { m ->
                m.name == "executeRequest" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == requestClass
            } ?: run {
                recordDiagError("HOOK_INIT", "ActivityStarter.executeRequest not found")
                return@runCatching
            }

            val fCallingPackage = requestClass.getDeclaredField("callingPackage").apply { isAccessible = true }
            val fCallingUid = requestClass.getDeclaredField("callingUid").apply { isAccessible = true }
            val fCallingPid = runCatching {
                requestClass.getDeclaredField("callingPid").apply { isAccessible = true }
            }.getOrNull()
            val fRealCallingUid = requestClass.getDeclaredField("realCallingUid").apply { isAccessible = true }
            val fRealCallingPid = runCatching {
                requestClass.getDeclaredField("realCallingPid").apply { isAccessible = true }
            }.getOrNull()
            val fCaller = runCatching {
                requestClass.getDeclaredField("caller").apply { isAccessible = true }
            }.getOrNull()
            val fCallingFeatureId = runCatching {
                requestClass.getDeclaredField("callingFeatureId").apply { isAccessible = true }
            }.getOrNull()
            val fFilterCallingUid = runCatching {
                requestClass.getDeclaredField("filterCallingUid").apply { isAccessible = true }
            }.getOrNull()
            val fUserId = runCatching {
                requestClass.getDeclaredField("userId").apply { isAccessible = true }
            }.getOrNull()
            val fIntent = requestClass.getDeclaredField("intent").apply { isAccessible = true }
            val fActivityInfo = requestClass.getDeclaredField("activityInfo").apply { isAccessible = true }
            val fResolveInfo = requestClass.getDeclaredField("resolveInfo").apply { isAccessible = true }
            val fResolvedType = runCatching {
                requestClass.getDeclaredField("resolvedType").apply { isAccessible = true }
            }.getOrNull()
            val fResultTo = runCatching {
                requestClass.getDeclaredField("resultTo").apply { isAccessible = true }
            }.getOrNull()
            val fResultWho = runCatching {
                requestClass.getDeclaredField("resultWho").apply { isAccessible = true }
            }.getOrNull()
            val fRequestCode = runCatching {
                requestClass.getDeclaredField("requestCode").apply { isAccessible = true }
            }.getOrNull()
            val fIntentGrants = runCatching {
                requestClass.getDeclaredField("intentGrants").apply { isAccessible = true }
            }.getOrNull()
            val fEphemeralIntent = runCatching {
                requestClass.getDeclaredField("ephemeralIntent").apply { isAccessible = true }
            }.getOrNull()
            val fActivityOptions = runCatching {
                requestClass.getDeclaredField("activityOptions").apply { isAccessible = true }
            }.getOrNull()
            // Android 16+ IntentRedirect Hardening 字段（A12–A15 上为 null 自动跳过）
            val fIntentCreatorUid = runCatching {
                requestClass.getDeclaredField("intentCreatorUid").apply { isAccessible = true }
            }.getOrNull()
            val fIntentCreatorPackage = runCatching {
                requestClass.getDeclaredField("intentCreatorPackage").apply { isAccessible = true }
            }.getOrNull()
            val fComponentSpecified = requestClass.getDeclaredField("componentSpecified").apply { isAccessible = true }
            val mResolveActivity = runCatching {
                requestClass.declaredMethods.firstOrNull { m ->
                    m.name == "resolveActivity" && m.parameterTypes.size == 1
                }?.apply { isAccessible = true }
            }.getOrNull()

            val activityRecordClass = runCatching {
                Class.forName("com.android.server.wm.ActivityRecord", false, classLoader)
            }.getOrNull()
            val mForTokenLocked = runCatching {
                activityRecordClass?.declaredMethods?.firstOrNull { m ->
                    m.name == "forTokenLocked" &&
                        m.parameterTypes.size == 1 &&
                        IBinder::class.java.isAssignableFrom(m.parameterTypes[0])
                }?.apply { isAccessible = true }
            }.getOrNull()
            val mSendResult = runCatching {
                val methods = activityRecordClass?.declaredMethods?.filter { m ->
                    m.name == "sendResult" &&
                        m.parameterTypes.size in 6..8 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[1] == String::class.java &&
                        m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[3] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[4] == Intent::class.java
                }.orEmpty()
                // 按 A12–A16+ 标准重载优先级精确匹配：
                // 1) A12–A14 6参 (..., NeededUriGrants)
                // 2) A15–A16 7参 (..., IBinder, NeededUriGrants)
                // 3) A14 7参 (..., NeededUriGrants, boolean)
                // 4) A15–A17+ 8参 (..., IBinder, NeededUriGrants, boolean)
                (methods.firstOrNull { it.parameterTypes.size == 6 }
                    ?: methods.firstOrNull {
                        it.parameterTypes.size == 7 && IBinder::class.java.isAssignableFrom(it.parameterTypes[5])
                    }
                    ?: methods.firstOrNull {
                        it.parameterTypes.size == 7 && it.parameterTypes[6] == Boolean::class.javaPrimitiveType
                    }
                    ?: methods.firstOrNull {
                        it.parameterTypes.size == 8 && it.parameterTypes[7] == Boolean::class.javaPrimitiveType
                    })?.apply { isAccessible = true }
            }.getOrNull()
            if (mSendResult == null) {
                recordDiagError("HOOK_WARN", "ActivityRecord.sendResult overload not matched")
            }

            val supervisorClass = runCatching {
                Class.forName("com.android.server.wm.ActivityTaskSupervisor", false, classLoader)
            }.getOrNull()
            val fSupervisorService = runCatching {
                supervisorClass?.getDeclaredField("mService")?.apply { isAccessible = true }
            }.getOrNull()

            fun getAtmsService(supervisor: Any?): Any? {
                if (supervisor == null || fSupervisorService == null) return null
                return runCatching { fSupervisorService.get(supervisor) }.getOrNull()
            }

            fun resolveProcessController(supervisor: Any?, caller: Any?): Any? {
                if (caller == null) return null
                val atms = getAtmsService(supervisor) ?: return null
                return runCatching {
                    val lockField = cachedAtmsGlobalLockField ?: atms.javaClass.getDeclaredField("mGlobalLock").apply {
                        isAccessible = true
                    }.also { cachedAtmsGlobalLockField = it }
                    val globalLock = lockField.get(atms) ?: return@runCatching null
                    val m = cachedAtmsGetProcessController ?: atms.javaClass.declaredMethods.firstOrNull {
                        it.name == "getProcessController" && it.parameterTypes.size == 1 &&
                            it.parameterTypes[0].name.endsWith("IApplicationThread")
                    }?.apply { isAccessible = true }.also { cachedAtmsGetProcessController = it }
                    synchronized(globalLock) {
                        m?.invoke(atms, caller)
                    }
                }.getOrNull()
            }

            fun extractWpcUid(wpc: Any?): Int? {
                if (wpc == null) return null
                return runCatching {
                    val f = cachedWpcInfoField ?: wpc.javaClass.getDeclaredField("mInfo").apply {
                        isAccessible = true
                    }.also { cachedWpcInfoField = it }
                    (f.get(wpc) as? ApplicationInfo)?.uid
                }.getOrNull()
            }

            fun extractWpcPid(wpc: Any?): Int? {
                if (wpc == null) return null
                return runCatching {
                    val m = cachedWpcGetPid ?: wpc.javaClass.getDeclaredMethod("getPid").apply {
                        isAccessible = true
                    }.also { cachedWpcGetPid = it }
                    m.invoke(wpc) as? Int
                }.getOrNull()
            }

            fun queryActivitiesViaPmInternal(
                supervisor: Any?,
                probe: Intent,
                resolvedType: String?,
                userId: Int
            ): List<ResolveInfo>? {
                val atms = getAtmsService(supervisor) ?: return null
                return runCatching {
                    val mGetPm = cachedAtmsGetPmInternal ?: atms.javaClass.declaredMethods.firstOrNull {
                        it.name == "getPackageManagerInternalLocked" && it.parameterTypes.isEmpty()
                    }?.apply { isAccessible = true }.also { cachedAtmsGetPmInternal = it }
                    val pmInternal = mGetPm?.invoke(atms) ?: return@runCatching null
                    val mQuery = cachedPmInternalQueryActivities ?: run {
                        var c: Class<*>? = pmInternal.javaClass
                        var found: Method? = null
                        while (c != null && c != Any::class.java && found == null) {
                            found = c.declaredMethods.firstOrNull { m ->
                                (m.name == "queryIntentActivities" || m.name == "queryIntentActivitiesInternal") &&
                                    m.parameterTypes.size == 5 &&
                                    m.parameterTypes[0] == Intent::class.java &&
                                    m.parameterTypes[1] == String::class.java &&
                                    (m.parameterTypes[2] == Long::class.javaPrimitiveType || m.parameterTypes[2] == Int::class.javaPrimitiveType) &&
                                    m.parameterTypes[3] == Int::class.javaPrimitiveType &&
                                    m.parameterTypes[4] == Int::class.javaPrimitiveType
                            }?.apply { isAccessible = true }
                            c = c.superclass
                        }
                        found.also { cachedPmInternalQueryActivities = it }
                    } ?: return@runCatching null
                    fun invokeQuery(flags: Int): List<ResolveInfo>? {
                        val flagsArg: Any = if (mQuery.parameterTypes[2] == Long::class.javaPrimitiveType) {
                            flags.toLong()
                        } else {
                            flags
                        }
                        @Suppress("UNCHECKED_CAST")
                        return mQuery.invoke(pmInternal, probe, resolvedType, flagsArg, Process.SYSTEM_UID, userId) as? List<ResolveInfo>
                    }
                    val direct = invokeQuery(PackageManager.MATCH_DEFAULT_ONLY)
                    val isWebProbe = probe.action == Intent.ACTION_VIEW &&
                        (probe.data?.scheme.equals("http", ignoreCase = true) ||
                            probe.data?.scheme.equals("https", ignoreCase = true))
                    if (direct.isNullOrEmpty() && isWebProbe) {
                        invokeQuery(PackageManager.MATCH_ALL) ?: direct
                    } else {
                        direct
                    }
                }.getOrNull()
            }

            fun invokeResolveActivitySafely(request: Any, supervisor: Any): Any? {
                val m = mResolveActivity ?: return null
                val savedUid = (fCallingUid.get(request) as? Int) ?: -1
                val savedPid = (fCallingPid?.get(request) as? Int) ?: -1
                val prev = inInternalResolve.get()
                inInternalResolve.set(true)
                return try {
                    m.invoke(request, supervisor)
                } finally {
                    inInternalResolve.set(prev)
                    if (savedPid > 0) {
                        val afterPid = (fCallingPid?.get(request) as? Int) ?: -1
                        if (afterPid < 0) fCallingPid?.set(request, savedPid)
                    }
                    if (savedUid >= 0) {
                        val afterUid = (fCallingUid.get(request) as? Int) ?: -1
                        if (afterUid < 0) fCallingUid.set(request, savedUid)
                    }
                }
            }

            fun cancelPendingResultLocked(resultToToken: Any?, resultWho: String?, requestCode: Int) {
                if (resultToToken == null || requestCode < 0) return
                runCatching {
                    val record = mForTokenLocked?.invoke(null, resultToToken) ?: return@runCatching
                    val send = mSendResult ?: return@runCatching
                    val pTypes = send.parameterTypes
                    when (pTypes.size) {
                        6 -> send.invoke(record, -1, resultWho, requestCode, Activity.RESULT_CANCELED, null, null)
                        7 -> {
                            val lastArg: Any? = if (pTypes[6] == Boolean::class.javaPrimitiveType) false else null
                            send.invoke(record, -1, resultWho, requestCode, Activity.RESULT_CANCELED, null, null, lastArg)
                        }
                        8 -> {
                            val lastArg: Any? = if (pTypes[7] == Boolean::class.javaPrimitiveType) false else null
                            send.invoke(record, -1, resultWho, requestCode, Activity.RESULT_CANCELED, null, null, null, lastArg)
                        }
                    }
                }
            }

            fun abortActivityOptions(request: Any) {
                runCatching {
                    val opts = fActivityOptions?.get(request) ?: return@runCatching
                    val abortMethod = mSafeOptionsAbort ?: opts.javaClass.declaredMethods.firstOrNull {
                        it.name == "abort" && it.parameterTypes.isEmpty()
                    }?.apply { isAccessible = true }.also { mSafeOptionsAbort = it }
                    abortMethod?.invoke(opts)
                }
            }

            fun rerouteRequestTo(
                request: Any,
                supervisor: Any,
                origIntent: Intent,
                origAction: String,
                origResolvedType: String?,
                reroutePkg: String,
                rerouteComponent: String = "",
                allowPackageFallback: Boolean = true,
                targetAction: String = "",
                userId: Int = 0,
                forResult: Boolean = false
            ): Triple<Boolean, String?, String?> {
                if (mResolveActivity == null) return Triple(false, null, null)
                var lastResolved: String? = null
                var lastCandidateUri: String? = null
                var activeUserId = userId
                val isChooserMode = reroutePkg == JumpRule.REROUTE_CHOOSER
                val isDowngrade = targetAction.equals(JumpRule.ACTION_GET_CONTENT, ignoreCase = true)

                fun tryResolve(
                    candidateIntent: Intent,
                    compSpecified: Boolean,
                    resolvedTypeOverride: String? = candidateIntent.type
                ): Boolean {
                    lastCandidateUri = candidateIntent.dataString
                    fIntent.set(request, candidateIntent)
                    fResolvedType?.set(request, resolvedTypeOverride)
                    fIntentGrants?.set(request, null)
                    fActivityInfo.set(request, null)
                    fResolveInfo.set(request, null)
                    fComponentSpecified.set(request, compSpecified)
                    // 清理 Android 16 IntentRedirect 字段，防止上轮解析残留跨应用 creatorToken 误伤改道目标
                    fIntentCreatorUid?.set(request, -1)
                    fIntentCreatorPackage?.set(request, null)
                    if (!isChooserMode) {
                        fFilterCallingUid?.set(request, Process.SYSTEM_UID)
                    }
                    val resolveRet = invokeResolveActivitySafely(request, supervisor)
                    if (resolveRet is Int && resolveRet != 0) {
                        lastResolved = "denied($resolveRet)"
                        return false
                    }
                    val resolved = fActivityInfo.get(request) as? ActivityInfo
                    lastResolved = resolved?.let { "${it.packageName}/${it.name}" }
                    if (resolved == null) return false
                    if (isChooserMode) return true
                    val isForwarder = isSystemForwarderActivity(resolved)
                    return resolved.packageName == reroutePkg || isForwarder
                }

                fun tryResolveExplicitComponent(candidateIntent: Intent): Boolean {
                    val resolvedTypeForCandidate = candidateIntent.type
                        ?: if (isDowngrade) null else origResolvedType
                    val explicitIntent = Intent(candidateIntent).apply {
                        `package` = reroutePkg
                        component = ComponentName(reroutePkg, rerouteComponent)
                    }
                    if (!tryResolve(explicitIntent, true, resolvedTypeForCandidate)) return false
                    val resolved = fActivityInfo.get(request) as? ActivityInfo ?: return false
                    if (resolved.packageName == reroutePkg) {
                        return resolved.exported && resolved.permission.isNullOrEmpty()
                    }
                    return true
                }

                fun tryResolveDirect(candidateIntent: Intent): Boolean {
                    val resolvedTypeForCandidate = candidateIntent.type
                        ?: if (isDowngrade) null else origResolvedType
                    candidateIntent.`package` = reroutePkg
                    if (tryResolve(candidateIntent, false, resolvedTypeForCandidate)) return true

                    val probe = Intent(candidateIntent).apply {
                        component = null
                        `package` = reroutePkg
                        runCatching { putExtra(ModuleConstants.EXTRA_RAW_QUERY, true) }
                    }
                    val pmList = queryActivitiesViaPmInternal(supervisor, probe, resolvedTypeForCandidate, activeUserId)
                    val pickedComp = if (pmList != null) {
                        pickEligibleComponent(pmList, reroutePkg, forResult)
                    } else {
                        MainHook.getSystemContext()?.let { ctx ->
                            resolveFirstActivityInPackage(ctx, candidateIntent, reroutePkg, activeUserId, forResult)
                        }
                    }
                    if (pickedComp != null) {
                        val explicitIntent = Intent(candidateIntent).apply { component = pickedComp }
                        if (tryResolve(explicitIntent, true, explicitIntent.type ?: resolvedTypeForCandidate)) {
                            return true
                        }
                    }
                    return false
                }

                val ok = runCatching {
                    var newIntent = Intent(origIntent).apply {
                        component = null
                    }

                    // 第三方安装器普遍仅接 ACTION_VIEW + APK MIME，改道 INSTALL_PACKAGE 时自动转换
                    if (targetAction.equals(Intent.ACTION_VIEW, ignoreCase = true) &&
                        origAction.equals(JumpRule.ACTION_INSTALL_PACKAGE, ignoreCase = true)
                    ) {
                        newIntent.action = Intent.ACTION_VIEW
                        newIntent.setDataAndType(newIntent.data, JumpRule.APK_MIME)
                    }

                    // Action 降级转换（如 PICK_IMAGES / OPEN_DOCUMENT -> GET_CONTENT）
                    if (isDowngrade) {
                        val origExtraMimes = runCatching {
                            newIntent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
                        }.getOrNull()?.filter { it.isNotBlank() }.orEmpty()
                        val origAllowMultiple = runCatching {
                            newIntent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                        }.getOrDefault(false)
                        val maxPick = if (origAction.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true)) {
                            runCatching {
                                newIntent.getIntExtra("android.provider.extra.PICK_IMAGES_MAX", 1)
                            }.getOrDefault(1)
                        } else {
                            1
                        }

                        var synthesizedExtraMimes: Array<String>? = null
                        val rawType = newIntent.type?.takeIf { it.isNotBlank() }
                        val effectiveMime = when {
                            rawType != null -> rawType
                            origExtraMimes.size == 1 -> origExtraMimes[0]
                            origExtraMimes.size > 1 -> "*/*"
                            origAction.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) -> {
                                synthesizedExtraMimes = arrayOf("image/*", "video/*")
                                "*/*"
                            }
                            else -> "*/*"
                        }

                        newIntent.action = Intent.ACTION_GET_CONTENT
                        newIntent.setDataAndType(null, effectiveMime)

                        val extrasOk = runCatching {
                            for (key in PICK_IMAGES_ONLY_EXTRAS) {
                                newIntent.removeExtra(key)
                            }
                            if (synthesizedExtraMimes != null) {
                                newIntent.putExtra(Intent.EXTRA_MIME_TYPES, synthesizedExtraMimes)
                            }
                            if (maxPick > 1) {
                                newIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            }
                            true
                        }.getOrDefault(false)
                        if (!extrasOk) {
                            newIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                                setDataAndType(null, effectiveMime)
                                flags = origIntent.flags
                                origIntent.categories?.forEach { addCategory(it) }
                                if (origExtraMimes.isNotEmpty()) {
                                    putExtra(Intent.EXTRA_MIME_TYPES, origExtraMimes.toTypedArray())
                                } else if (synthesizedExtraMimes != null) {
                                    putExtra(Intent.EXTRA_MIME_TYPES, synthesizedExtraMimes)
                                }
                                if (maxPick > 1 || origAllowMultiple) {
                                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                }
                            }
                        }
                    }

                    if (isChooserMode) {
                        if (isDowngrade) {
                            newIntent.removeCategory(Intent.CATEGORY_OPENABLE)
                            runCatching { newIntent.putExtra(ModuleConstants.EXTRA_CHOOSER_FLATTEN_PRIORITY, true) }
                        }
                        newIntent.`package` = null
                        val chooser = Intent.createChooser(newIntent, null)
                        return@runCatching tryResolve(chooser, false, null)
                    }

                    val embeddedWebUrl: String? = if (
                        !isDowngrade &&
                        (origAction == Intent.ACTION_VIEW || origAction.isEmpty()) &&
                        origIntent.type.isNullOrBlank() &&
                        origResolvedType.isNullOrBlank()
                    ) {
                        val extracted = JumpLinkUnwrapper.extractEmbeddedWebUrl(origIntent.dataString)
                        if (extracted != null && MainHook.cachedConfig?.jumpUnwrapLinks == true) {
                            JumpLinkUnwrapper.unwrap(extracted)?.unwrappedUrl ?: extracted
                        } else {
                            extracted
                        }
                    } else {
                        null
                    }

                    fun buildEmbeddedWebIntent(webUrl: String): Intent? {
                        val parsed = runCatching { Uri.parse(webUrl) }.getOrNull() ?: return null
                        val safeFlags = origIntent.flags and (
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                            ).inv()
                        return Intent(Intent.ACTION_VIEW, parsed).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                            flags = safeFlags
                        }
                    }

                    fun supportsNativeIntent(candidateIntent: Intent, requiredComp: String): Boolean {
                        val probe = Intent(candidateIntent).apply {
                            component = null
                            `package` = reroutePkg
                            runCatching { putExtra(ModuleConstants.EXTRA_RAW_QUERY, true) }
                        }
                        val pmList = queryActivitiesViaPmInternal(supervisor, probe, origResolvedType, activeUserId)
                            ?: MainHook.getSystemContext()?.let { ctx ->
                                val token = Binder.clearCallingIdentity()
                                try {
                                    getContextForUser(ctx, activeUserId).packageManager.queryIntentActivities(
                                        probe,
                                        PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_ALL
                                    )
                                } catch (_: Throwable) {
                                    null
                                } finally {
                                    Binder.restoreCallingIdentity(token)
                                }
                            }
                        return pmList?.any { ri ->
                            val ai = ri.activityInfo
                            ai != null &&
                                ai.packageName == reroutePkg &&
                                ai.exported &&
                                ai.permission.isNullOrEmpty() &&
                                (requiredComp.isEmpty() || ai.name == requiredComp)
                        } == true
                    }

                    val unwrappedWebIntent = embeddedWebUrl?.let { buildEmbeddedWebIntent(it) }

                    fun attemptResolveForActiveUser(): Boolean {
                        val candidateBase = Intent(newIntent)
                        if (rerouteComponent.isNotEmpty()) {
                            val tryNativeExplicit = unwrappedWebIntent == null || supportsNativeIntent(candidateBase, rerouteComponent)
                            if (tryNativeExplicit) {
                                if (tryResolveExplicitComponent(candidateBase)) return true
                                if (isDowngrade && candidateBase.hasCategory(Intent.CATEGORY_OPENABLE)) {
                                    val relaxed = Intent(candidateBase).apply { removeCategory(Intent.CATEGORY_OPENABLE) }
                                    if (tryResolveExplicitComponent(relaxed)) return true
                                }
                            }
                            if (unwrappedWebIntent != null && tryResolveExplicitComponent(unwrappedWebIntent)) {
                                if (MainHook.cachedConfig?.debugLogging == true) {
                                    Log.i(TAG, "[Waygate] REROUTE_UNWRAP_WEB: $reroutePkg/$rerouteComponent")
                                }
                                return true
                            }
                            if (MainHook.cachedConfig?.debugLogging == true) {
                                Log.w(TAG, "[Waygate] REROUTE_COMPONENT_FALLBACK: $reroutePkg/$rerouteComponent unavailable (last=$lastResolved)")
                            }
                            if (!allowPackageFallback) return false
                        }

                        if (tryResolveDirect(candidateBase)) return true
                        if (isDowngrade && candidateBase.hasCategory(Intent.CATEGORY_OPENABLE)) {
                            val relaxed = Intent(candidateBase).apply { removeCategory(Intent.CATEGORY_OPENABLE) }
                            if (tryResolveDirect(relaxed)) return true
                        }
                        if (unwrappedWebIntent != null && tryResolveDirect(Intent(unwrappedWebIntent))) {
                            if (MainHook.cachedConfig?.debugLogging == true) {
                                Log.i(TAG, "[Waygate] REROUTE_UNWRAP_WEB: $reroutePkg")
                            }
                            return true
                        }

                        val ctx = MainHook.getSystemContext()
                        if (ctx != null &&
                            targetAction.isEmpty() &&
                            origIntent.data == null &&
                            origIntent.type == null &&
                            origResolvedType.isNullOrBlank() &&
                            (origAction.isEmpty() || origAction == Intent.ACTION_MAIN)
                        ) {
                            val launchIntent = resolveLaunchIntentForPackage(ctx, reroutePkg, activeUserId)
                            if (launchIntent != null && tryResolve(launchIntent, true, launchIntent.type)) {
                                return true
                            }
                        }
                        return false
                    }

                    if (attemptResolveForActiveUser()) return@runCatching true

                    // 兼容双开/分身/工作空间（userId > 0，覆盖小米 999、三星/OPPO/类原生等）：
                    // 若改道目标仅装在主用户 User 0 且无跨用户 content:// 输入 URI，则尝试切 User 0 重试
                    val hasContentInputUri = !isDowngrade &&
                        (origIntent.data?.scheme.equals("content", ignoreCase = true) ||
                            origIntent.clipData != null)
                    if (userId > 0 && !hasContentInputUri) {
                        activeUserId = 0
                        fUserId?.set(request, 0)
                        if (attemptResolveForActiveUser()) return@runCatching true
                        fUserId?.set(request, userId)
                    }
                    false
                }.getOrDefault(false)
                return Triple(ok, lastResolved, if (ok) lastCandidateUri else null)
            }

            fun handleResolvedRequest(request: Any, supervisor: Any) {
                fun putPendingDecision(req: Any, decision: PendingRequestDecision) {
                    val boundIntent = runCatching { fIntent.get(req) as? Intent }.getOrNull()
                    this@JumpGuardHook.putPendingDecision(req, decision, boundIntent)
                }
                var intent = fIntent.get(request) as? Intent ?: return
                var aInfo = fActivityInfo.get(request) as? ActivityInfo
                val action = intent.action ?: ""
                val origCaller = fCaller?.get(request)
                val rawCaller = fCallingPackage.get(request) as? String
                val origCallingFeatureId = fCallingFeatureId?.get(request) as? String
                val origCallingUid = (fCallingUid.get(request) as? Int) ?: -1
                val origCallingPid = (fCallingPid?.get(request) as? Int) ?: -1
                val origRealCallingUid = (fRealCallingUid.get(request) as? Int) ?: -1
                val origRealCallingPid = (fRealCallingPid?.get(request) as? Int) ?: -1
                val origUserId = (fUserId?.get(request) as? Int) ?: 0
                val origResultTo = fResultTo?.get(request)
                val origResultWho = fResultWho?.get(request) as? String
                val origRequestCode = (fRequestCode?.get(request) as? Int) ?: -1
                val origFilterCallingUid = (fFilterCallingUid?.get(request) as? Int) ?: -1
                val origIntentCreatorUid = (fIntentCreatorUid?.get(request) as? Int) ?: -1
                val origIntentCreatorPackage = fIntentCreatorPackage?.get(request) as? String

                var resolvedWpcLoaded = false
                var resolvedWpc: Any? = null
                fun getCallerWpc(): Any? {
                    if (!resolvedWpcLoaded) {
                        resolvedWpcLoaded = true
                        resolvedWpc = if (origCaller != null) resolveProcessController(supervisor, origCaller) else null
                    }
                    return resolvedWpc
                }
                fun resolveEffectiveCallingUid(): Int = when {
                    origCallingUid >= 0 -> origCallingUid
                    else -> extractWpcUid(getCallerWpc()) ?: origRealCallingUid
                }
                fun resolveEffectiveCallingPid(): Int = when {
                    origCallingPid > 0 -> origCallingPid
                    else -> extractWpcPid(getCallerWpc()) ?: origRealCallingPid
                }
                val callerPkg = if (!rawCaller.isNullOrBlank()) {
                    rawCaller
                } else {
                    resolvePackageForUid(resolveEffectiveCallingUid()) ?: ""
                }
                if (callerPkg.isEmpty()) return

                if (action == Intent.ACTION_GET_CONTENT) {
                    runCatching {
                        if (intent.hasExtra(ModuleConstants.EXTRA_CHOOSER_FLATTEN_PRIORITY)) {
                            intent.removeExtra(ModuleConstants.EXTRA_CHOOSER_FLATTEN_PRIORITY)
                        }
                    }
                }

                val config = MainHook.cachedConfig
                val forResult = origResultTo != null &&
                    (origRequestCode >= 0 || (intent.flags and Intent.FLAG_ACTIVITY_FORWARD_RESULT) != 0)

                // 0a & 0b. 内部令牌校验：严格校验真实内核 UID 为本模块，防止伪造 callerPkg
                if (action == ModuleConstants.ACTION_JUMP_CANCEL || action == ModuleConstants.ACTION_JUMP_REPLAY) {
                    val isRealModule = MainHook.isModuleCaller(resolveEffectiveCallingUid()) ||
                        MainHook.isModuleCaller(origRealCallingUid)
                    if (!isRealModule) {
                        putPendingDecision(request, PendingRequestDecision.SilentDrop())
                        return
                    }
                }

                // 0a. 询问弹窗拒绝 / 关闭 / 永久拦截：在 executeRequest 锁内向原调用方补发 RESULT_CANCELED
                if (action == ModuleConstants.ACTION_JUMP_CANCEL) {
                    val token = runCatching { intent.getStringExtra(ModuleConstants.EXTRA_ASK_TOKEN) }.getOrNull()
                    val pending = if (!token.isNullOrBlank()) takePendingAsk(token) else null
                    putPendingDecision(
                        request,
                        PendingRequestDecision.CancelAsk(
                            resultTo = pending?.origResultTo,
                            resultWho = pending?.origResultWho,
                            requestCode = pending?.origRequestCode ?: -1
                        )
                    )
                    return
                }

                // 0b. 询问弹窗回放一次性放行 / 改道令牌
                if (action == ModuleConstants.ACTION_JUMP_REPLAY) {
                    val token = runCatching { intent.getStringExtra(ModuleConstants.EXTRA_ASK_TOKEN) }.getOrNull()
                    val rerouteOverride = runCatching { intent.getStringExtra(ModuleConstants.EXTRA_REPLAY_REROUTE_PKG) }.getOrNull().orEmpty()
                    val rerouteComponentOverride = runCatching { intent.getStringExtra(ModuleConstants.EXTRA_REPLAY_REROUTE_COMPONENT) }.getOrNull().orEmpty()
                    val pending = if (!token.isNullOrBlank()) takePendingAsk(token) else null
                    if (pending == null) {
                        putPendingDecision(request, PendingRequestDecision.SilentDrop())
                        return
                    }

                    val expectsResult = pending.origResultTo != null &&
                        (pending.origRequestCode >= 0 ||
                            (pending.origIntent.flags and Intent.FLAG_ACTIVITY_FORWARD_RESULT) != 0)
                    val replayIntent = Intent(pending.origIntent).apply {
                        if (!expectsResult) {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    }

                    val origCallerAlive = pending.origCaller != null &&
                        resolveProcessController(supervisor, pending.origCaller) != null
                    if (origCallerAlive) {
                        fCaller?.set(request, pending.origCaller)
                        fCallingUid.set(request, -1)
                        fCallingPid?.set(request, -1)
                    } else {
                        fCaller?.set(request, null)
                        fCallingUid.set(request, pending.origEffectiveCallingUid)
                        fCallingPid?.set(request, pending.origEffectiveCallingPid)
                    }
                    fCallingPackage.set(request, pending.origCallingPackage ?: pending.callerPkg)
                    fCallingFeatureId?.set(request, pending.origCallingFeatureId)
                    fFilterCallingUid?.set(request, pending.origEffectiveCallingUid)
                    fUserId?.set(request, pending.origUserId)
                    fResultTo?.set(request, pending.origResultTo)
                    fResultWho?.set(request, pending.origResultWho)
                    fRequestCode?.set(request, pending.origRequestCode)
                    fResolvedType?.set(request, pending.origResolvedType)

                    val isRestrictedPicker = pending.action.equals(JumpRule.ACTION_PICK_IMAGES, ignoreCase = true) ||
                        pending.action.equals(JumpRule.ACTION_OPEN_DOCUMENT, ignoreCase = true)
                    val isSameExactTarget = rerouteOverride == pending.targetPkg &&
                        (rerouteComponentOverride.isEmpty() || rerouteComponentOverride == pending.targetClass)
                    if (rerouteOverride.isNotEmpty() && (!isSameExactTarget || isRestrictedPicker)) {
                        val rerouteSourceIntent = (pending.unwrappedChooserIntent?.let { Intent(it) } ?: Intent(pending.origIntent)).apply {
                            if (!expectsResult) {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        }
                        val (ok, resolvedInfo, effectiveUri) = rerouteRequestTo(
                            request = request,
                            supervisor = supervisor,
                            origIntent = rerouteSourceIntent,
                            origAction = pending.action,
                            origResolvedType = pending.unwrappedChooserIntent?.type ?: pending.origResolvedType,
                            reroutePkg = rerouteOverride,
                            rerouteComponent = rerouteComponentOverride,
                            allowPackageFallback = rerouteOverride != pending.targetPkg || isRestrictedPicker,
                            targetAction = if (isRestrictedPicker) JumpRule.ACTION_GET_CONTENT else "",
                            userId = pending.origUserId,
                            forResult = expectsResult
                        )
                        if (ok) {
                            val resolvedAi = fActivityInfo.get(request) as? ActivityInfo
                            val effectiveOutAction = if (isRestrictedPicker) JumpRule.ACTION_GET_CONTENT else pending.action
                            val viaSystemConfirm = isSystemForwarderActivity(resolvedAi)
                            val isChooserOverride = rerouteOverride == JumpRule.REROUTE_CHOOSER
                            if (isChooserOverride) {
                                if (viaSystemConfirm || resolvedAi?.packageName in RESOLVER_TARGET_PACKAGES) {
                                    recordWakePathReplay(
                                        PendingWakePathReplay(
                                            createdAt = SystemClock.elapsedRealtime(),
                                            callerPkg = pending.callerPkg,
                                            action = effectiveOutAction,
                                            fullDataUri = effectiveUri ?: rerouteSourceIntent.dataString ?: pending.dataUri,
                                            reroutePkg = "",
                                            rerouteComponent = "",
                                            origTargetPkg = pending.targetPkg,
                                            origTargetClass = pending.targetClass,
                                            hops = 0
                                        )
                                    )
                                }
                                if (config?.debugLogging == true) {
                                    Log.i(TAG, "[Waygate] ASK_REROUTE_CHOOSER: ${pending.callerPkg} -> ${pending.targetPkg} => $rerouteOverride ($resolvedInfo)")
                                }
                                recordJumpEvent(
                                    callerPkg = pending.callerPkg,
                                    targetPkg = pending.targetPkg.ifEmpty { "android" },
                                    targetClass = pending.targetClass,
                                    action = pending.action,
                                    dataUri = pending.dataUri,
                                    scheme = pending.scheme,
                                    mimeType = pending.mimeType,
                                    disposition = JumpDisposition.REROUTED,
                                    reroutedToPkg = rerouteOverride
                                )
                            } else if (viaSystemConfirm) {
                                recordWakePathReplay(
                                    PendingWakePathReplay(
                                        createdAt = SystemClock.elapsedRealtime(),
                                        callerPkg = pending.callerPkg,
                                        action = effectiveOutAction,
                                        fullDataUri = effectiveUri ?: rerouteSourceIntent.dataString ?: pending.dataUri,
                                        reroutePkg = rerouteOverride,
                                        rerouteComponent = rerouteComponentOverride,
                                        origTargetPkg = pending.targetPkg,
                                        origTargetClass = pending.targetClass,
                                        hops = 0
                                    )
                                )
                                if (config?.debugLogging == true) {
                                    Log.i(TAG, "[Waygate] ASK_REROUTE_CONFIRM: ${pending.callerPkg} -> ${pending.targetPkg} => $rerouteOverride (via $resolvedInfo)")
                                }
                            } else {
                                val resolvedClass = if (rerouteComponentOverride.isNotEmpty()) {
                                    resolvedAi
                                        ?.takeIf { it.packageName == rerouteOverride }
                                        ?.name
                                        .orEmpty()
                                } else {
                                    ""
                                }
                                if (config?.debugLogging == true) {
                                    Log.i(TAG, "[Waygate] ASK_REROUTE_OK: ${pending.callerPkg} -> ${pending.targetPkg} => $rerouteOverride ($resolvedInfo)")
                                }
                                recordJumpEvent(
                                    callerPkg = pending.callerPkg,
                                    targetPkg = pending.targetPkg,
                                    targetClass = pending.targetClass,
                                    action = pending.action,
                                    dataUri = pending.dataUri,
                                    scheme = pending.scheme,
                                    mimeType = pending.mimeType,
                                    disposition = JumpDisposition.REROUTED,
                                    reroutedToPkg = rerouteOverride,
                                    reroutedToClass = resolvedClass
                                )
                            }
                            putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                            return
                        }
                        recordDiagError(
                            "ASK_REROUTE_FAIL",
                            "${pending.callerPkg} -> ${pending.targetPkg} => $rerouteOverride (resolved=${resolvedInfo ?: "null"})"
                        )
                        if (config?.debugLogging == true) {
                            Log.w(TAG, "[Waygate] ASK_REROUTE_FAILED: ${pending.callerPkg} -> ${pending.targetPkg} => $rerouteOverride (resolved=$resolvedInfo)")
                        }
                        showRerouteFailedToast(rerouteOverride, pending.origUserId)
                        putPendingDecision(
                            request,
                            PendingRequestDecision.CancelAsk(
                                resultTo = pending.origResultTo,
                                resultWho = pending.origResultWho,
                                requestCode = pending.origRequestCode
                            )
                        )
                        return
                    }

                    // 仅本次放行
                    fIntent.set(request, replayIntent)
                    fResolvedType?.set(request, pending.origResolvedType)
                    fActivityInfo.set(request, pending.origActivityInfo)
                    fResolveInfo.set(request, pending.origResolveInfo)
                    fComponentSpecified.set(request, pending.origComponentSpecified)
                    fIntentGrants?.set(request, pending.origIntentGrants)
                    fEphemeralIntent?.set(request, pending.origEphemeralIntent)
                    fIntentCreatorUid?.set(request, pending.origIntentCreatorUid)
                    fIntentCreatorPackage?.set(request, pending.origIntentCreatorPackage)
                    if (pending.origActivityInfo == null) {
                        runCatching { invokeResolveActivitySafely(request, supervisor) }
                    }
                    val allowResolvedAi = fActivityInfo.get(request) as? ActivityInfo
                    val viaIntermediate = isSystemForwarderActivity(allowResolvedAi) ||
                        allowResolvedAi?.packageName in RESOLVER_TARGET_PACKAGES
                    if (viaIntermediate) {
                        val rawInnerUri = runCatching {
                            @Suppress("DEPRECATION")
                            pending.origIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.dataString
                        }.getOrNull()?.takeIf { it.isNotEmpty() }
                        recordWakePathReplay(
                            PendingWakePathReplay(
                                createdAt = SystemClock.elapsedRealtime(),
                                callerPkg = pending.callerPkg,
                                action = pending.action,
                                fullDataUri = rawInnerUri
                                    ?: pending.unwrappedChooserIntent?.dataString
                                    ?: pending.origIntent.dataString
                                    ?: pending.dataUri,
                                reroutePkg = "",
                                rerouteComponent = "",
                                origTargetPkg = pending.targetPkg,
                                origTargetClass = pending.targetClass,
                                hops = 0
                            )
                        )
                        if (config?.debugLogging == true) {
                            Log.i(TAG, "[Waygate] ASK_ALLOW_INTERMEDIATE: ${pending.callerPkg} -> ${pending.targetPkg}")
                        }
                    } else {
                        if (config?.debugLogging == true) {
                            Log.i(TAG, "[Waygate] ASK_ALLOW_ONCE: ${pending.callerPkg} -> ${pending.targetPkg}")
                        }
                        recordJumpEvent(
                            callerPkg = pending.callerPkg,
                            targetPkg = pending.targetPkg,
                            targetClass = pending.targetClass,
                            action = pending.action,
                            dataUri = pending.dataUri,
                            scheme = pending.scheme,
                            mimeType = pending.mimeType,
                            disposition = JumpDisposition.ALLOWED
                        )
                    }
                    putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                    return
                }

                // 配置尚未加载成功时不改写任何系统行为，防止未授权修改或启动期误干预
                if (config == null || !config.jumpGuardEnabled) return

                var targetPkg = aInfo?.packageName
                    ?: intent.component?.packageName
                    ?: intent.`package`
                    ?: ""
                if (targetPkg.isEmpty() && action.isEmpty()) return
                if (targetPkg.isNotEmpty() && callerPkg == targetPkg) return

                // 过滤任意桌面点图标、返回桌面、系统内部常规跳转等高噪音路径
                if (isHomeLauncherPackage(targetPkg)) return
                if ((isHomeLauncherPackage(callerPkg) || callerPkg == "com.android.systemui") &&
                    action == Intent.ACTION_MAIN
                ) return
                if (callerPkg == "android" && targetPkg == "com.android.systemui") return

                var targetClass = aInfo?.name ?: intent.component?.className ?: ""
                var fullDataUri = intent.dataString ?: ""
                val rawFullDataUri = fullDataUri
                var dataUri = fullDataUri.take(512)
                var scheme = intent.scheme ?: ""
                val origRType = fResolvedType?.get(request) as? String
                val mimeType = intent.type ?: origRType ?: ""
                var origRInfo = fResolveInfo.get(request)
                var origCompSpec = fComponentSpecified.get(request)
                val origIntentGrants = fIntentGrants?.get(request)
                var origEphemeralIntent = fEphemeralIntent?.get(request)

                // 外链安全提示中转页自动解包直达（仅在已加载配置且显式开启时执行）
                if (config.jumpUnwrapLinks &&
                    callerPkg != "android" &&
                    !isProtectedTarget(targetPkg) &&
                    action == Intent.ACTION_VIEW &&
                    mimeType.isEmpty() &&
                    fullDataUri.isNotEmpty()
                ) {
                    val unwrap = JumpLinkUnwrapper.unwrap(fullDataUri)
                    if (unwrap != null) {
                        val parsedNew = runCatching { Uri.parse(unwrap.unwrappedUrl) }.getOrNull()
                        if (parsedNew != null) {
                            val unwrappedIntent = Intent(intent).apply { data = parsedNew }
                            val isImplicitIntent = (origCompSpec as? Boolean) != true && intent.component == null
                            if (isImplicitIntent || targetPkg in unwrap.wrapperPackages || targetPkg in RESOLVER_TARGET_PACKAGES) {
                                val savedIntent = intent
                                val savedAInfo = aInfo
                                val savedRInfo = origRInfo
                                val savedCompSpec = origCompSpec
                                val savedEphemeral = origEphemeralIntent
                                unwrappedIntent.component = null
                                unwrappedIntent.`package` = null
                                val reOk = runCatching {
                                    fIntent.set(request, unwrappedIntent)
                                    fActivityInfo.set(request, null)
                                    fResolveInfo.set(request, null)
                                    fComponentSpecified.set(request, false)
                                    val ret = invokeResolveActivitySafely(request, supervisor)
                                    val newAi = fActivityInfo.get(request) as? ActivityInfo
                                    (ret !is Int || ret == 0) && newAi != null
                                }.getOrDefault(false)
                                if (reOk) {
                                    intent = (fIntent.get(request) as? Intent) ?: unwrappedIntent
                                    aInfo = fActivityInfo.get(request) as? ActivityInfo
                                    origRInfo = fResolveInfo.get(request)
                                    origCompSpec = fComponentSpecified.get(request)
                                    origEphemeralIntent = fEphemeralIntent?.get(request)
                                    targetPkg = aInfo?.packageName
                                        ?: intent.component?.packageName
                                        ?: intent.`package`
                                        ?: targetPkg
                                    targetClass = aInfo?.name ?: intent.component?.className ?: ""
                                    fullDataUri = intent.dataString ?: unwrap.unwrappedUrl
                                    dataUri = fullDataUri.take(512)
                                    scheme = intent.scheme ?: ""
                                    if (config.debugLogging) {
                                        Log.i(TAG, "[Waygate] UNWRAP(re-resolve): $callerPkg -> $targetPkg")
                                    }
                                    if (targetPkg.isNotEmpty() && callerPkg == targetPkg) {
                                        putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                                        return
                                    }
                                } else {
                                    runCatching {
                                        fIntent.set(request, savedIntent)
                                        fActivityInfo.set(request, savedAInfo)
                                        fResolveInfo.set(request, savedRInfo)
                                        fComponentSpecified.set(request, savedCompSpec)
                                        fEphemeralIntent?.set(request, savedEphemeral)
                                    }
                                }
                            } else {
                                fIntent.set(request, unwrappedIntent)
                                fEphemeralIntent?.set(request, Intent(unwrappedIntent))
                                intent = unwrappedIntent
                                origEphemeralIntent = fEphemeralIntent?.get(request)
                                fullDataUri = unwrappedIntent.dataString ?: unwrap.unwrappedUrl
                                dataUri = fullDataUri.take(512)
                                scheme = unwrappedIntent.scheme ?: ""
                                if (config.debugLogging) {
                                    Log.i(TAG, "[Waygate] UNWRAP: $callerPkg -> $targetPkg")
                                }
                            }
                        }
                    }
                }

                fun restoreOriginalRequest() {
                    runCatching {
                        fIntent.set(request, intent)
                        fResolvedType?.set(request, origRType)
                        fActivityInfo.set(request, aInfo)
                        fResolveInfo.set(request, origRInfo)
                        fComponentSpecified.set(request, origCompSpec)
                        fIntentGrants?.set(request, origIntentGrants)
                        fEphemeralIntent?.set(request, origEphemeralIntent)
                        fUserId?.set(request, origUserId)
                        fResultTo?.set(request, origResultTo)
                        fResultWho?.set(request, origResultWho)
                        fRequestCode?.set(request, origRequestCode)
                        fFilterCallingUid?.set(request, origFilterCallingUid)
                        fCallingUid.set(request, origCallingUid)
                        fCallingPid?.set(request, origCallingPid)
                        fIntentCreatorUid?.set(request, origIntentCreatorUid)
                        fIntentCreatorPackage?.set(request, origIntentCreatorPackage)
                    }
                }

                val isProtected = JumpRule.isHardProtectedEvent(callerPkg, targetPkg) ||
                    isHomeLauncherPackage(targetPkg) ||
                    JumpRule.isSelfPackageManagementAction(targetPkg, action, fullDataUri)

                // 0c. 系统中间页（链式启动确认框 / 双开选择页 / 系统打开方式选择器）回放续接
                val isIntermediateCallerReplay = hasPendingWakePathReplay &&
                    origRealCallingUid >= 0 &&
                    ((origRealCallingUid % 100_000) == Process.SYSTEM_UID ||
                        MainHook.isIntentResolverCaller(origRealCallingUid))
                val clipFallbackUri = if (rawFullDataUri.isEmpty()) {
                    runCatching {
                        intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri?.toString()
                    }.getOrNull()
                } else {
                    null
                }
                val wakePathReplay = if (!isProtected && isIntermediateCallerReplay) {
                    takeWakePathReplay(callerPkg, action, rawFullDataUri)
                        ?: (if (fullDataUri != rawFullDataUri) takeWakePathReplay(callerPkg, action, fullDataUri) else null)
                        ?: (if (!clipFallbackUri.isNullOrEmpty()) takeWakePathReplay(callerPkg, action, clipFallbackUri) else null)
                } else {
                    null
                }
                if (wakePathReplay != null) {
                    val desiredPkg = wakePathReplay.reroutePkg
                    val desiredComp = wakePathReplay.rerouteComponent
                    if (desiredPkg.isEmpty()) {
                        if (aInfo == null && targetPkg.isNotEmpty()) {
                            fFilterCallingUid?.set(request, Process.SYSTEM_UID)
                            runCatching { invokeResolveActivitySafely(request, supervisor) }
                            aInfo = fActivityInfo.get(request) as? ActivityInfo
                        }
                        if (isSystemForwarderActivity(aInfo) && wakePathReplay.hops < 2) {
                            recordWakePathReplay(
                                wakePathReplay.copy(
                                    createdAt = SystemClock.elapsedRealtime(),
                                    hops = wakePathReplay.hops + 1
                                )
                            )
                        } else {
                            recordJumpEvent(
                                callerPkg = callerPkg,
                                targetPkg = targetPkg,
                                targetClass = targetClass,
                                action = action,
                                dataUri = dataUri,
                                scheme = scheme,
                                mimeType = mimeType,
                                disposition = JumpDisposition.ALLOWED
                            )
                        }
                        putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                        return
                    }
                    val alreadyMatchesDesired = aInfo != null &&
                        targetPkg == desiredPkg &&
                        (desiredComp.isEmpty() || targetClass == desiredComp)
                    if (alreadyMatchesDesired) {
                        recordJumpEvent(
                            callerPkg = callerPkg,
                            targetPkg = wakePathReplay.origTargetPkg.ifEmpty { targetPkg },
                            targetClass = wakePathReplay.origTargetClass.ifEmpty { targetClass },
                            action = action,
                            dataUri = dataUri,
                            scheme = scheme,
                            mimeType = mimeType,
                            disposition = JumpDisposition.REROUTED,
                            reroutedToPkg = desiredPkg,
                            reroutedToClass = if (desiredComp.isNotEmpty()) targetClass else ""
                        )
                        putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                        return
                    }
                    val (ok, resolvedInfo, effectiveUri) = rerouteRequestTo(
                        request = request,
                        supervisor = supervisor,
                        origIntent = intent,
                        origAction = action,
                        origResolvedType = origRType,
                        reroutePkg = desiredPkg,
                        rerouteComponent = desiredComp,
                        allowPackageFallback = aInfo == null || desiredPkg != targetPkg,
                        userId = origUserId,
                        forResult = forResult
                    )
                    if (ok) {
                        val resolvedAi = fActivityInfo.get(request) as? ActivityInfo
                        if (isSystemForwarderActivity(resolvedAi) && wakePathReplay.hops < 2) {
                            recordWakePathReplay(
                                wakePathReplay.copy(
                                    createdAt = SystemClock.elapsedRealtime(),
                                    fullDataUri = effectiveUri ?: wakePathReplay.fullDataUri,
                                    hops = wakePathReplay.hops + 1
                                )
                            )
                        } else {
                            val resolvedClass = if (desiredComp.isNotEmpty()) {
                                resolvedAi?.takeIf { it.packageName == desiredPkg }?.name.orEmpty()
                            } else {
                                ""
                            }
                            recordJumpEvent(
                                callerPkg = callerPkg,
                                targetPkg = wakePathReplay.origTargetPkg.ifEmpty { targetPkg },
                                targetClass = wakePathReplay.origTargetClass.ifEmpty { targetClass },
                                action = action,
                                dataUri = dataUri,
                                scheme = scheme,
                                mimeType = mimeType,
                                disposition = JumpDisposition.REROUTED,
                                reroutedToPkg = desiredPkg,
                                reroutedToClass = resolvedClass
                            )
                        }
                        putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                        return
                    }
                    recordDiagError(
                        "REPLAY_REROUTE_FAIL",
                        "$callerPkg -> $targetPkg => $desiredPkg (resolved=${resolvedInfo ?: "null"})"
                    )
                    if (config.debugLogging) {
                        Log.w(TAG, "[Waygate] WAKEPATH_REPLAY_REROUTE_FAILED: $callerPkg -> $targetPkg => $desiredPkg (resolved=$resolvedInfo)")
                    }
                    showRerouteFailedToast(desiredPkg, origUserId)
                    putPendingDecision(
                        request,
                        PendingRequestDecision.CancelAsk(
                            resultTo = origResultTo,
                            resultWho = origResultWho,
                            requestCode = origRequestCode
                        )
                    )
                    return
                }

                val chooserUnwrapped = if (!isProtected && action == Intent.ACTION_CHOOSER) {
                    JumpChooserUnwrapper.unwrapViewChooserIntent(intent)
                } else {
                    null
                }
                if (chooserUnwrapped != null &&
                    config.jumpUnwrapLinks &&
                    chooserUnwrapped.action == Intent.ACTION_VIEW &&
                    chooserUnwrapped.type.isNullOrBlank() &&
                    !chooserUnwrapped.dataString.isNullOrBlank()
                ) {
                    val unwrappedLink = JumpLinkUnwrapper.unwrap(chooserUnwrapped.dataString!!)
                    if (unwrappedLink != null) {
                        runCatching { Uri.parse(unwrappedLink.unwrappedUrl) }.getOrNull()?.let { parsed ->
                            chooserUnwrapped.data = parsed
                        }
                    }
                }
                val effectiveAction = chooserUnwrapped?.action?.ifEmpty { action } ?: action
                val effectiveFullDataUri = chooserUnwrapped?.dataString ?: fullDataUri
                val effectiveDataUri = effectiveFullDataUri.take(512)
                val effectiveScheme = chooserUnwrapped?.scheme ?: scheme
                val effectiveMimeType = chooserUnwrapped?.type?.ifEmpty { mimeType } ?: mimeType

                val matchedRules = if (!isProtected && config.jumpRules.isNotEmpty()) {
                    JumpRule.findMatchingRules(
                        config.jumpRules,
                        callerPkg,
                        targetPkg,
                        effectiveScheme,
                        effectiveFullDataUri,
                        effectiveAction,
                        effectiveMimeType
                    )
                } else {
                    emptyList()
                }

                for (matchedRule in matchedRules) {
                    val isSpecificRule = matchedRule.scheme.isNotEmpty() ||
                        matchedRule.hostPattern.isNotEmpty() ||
                        matchedRule.actionMatch.isNotEmpty() ||
                        matchedRule.mimeMatch.isNotEmpty()
                    val skipResolverTarget = targetPkg in RESOLVER_TARGET_PACKAGES &&
                        ((action == Intent.ACTION_CHOOSER && chooserUnwrapped == null) ||
                            targetClass.endsWith("IntentForwarderActivity") ||
                            !isSpecificRule)
                    if (skipResolverTarget) continue

                    when (matchedRule.action) {
                        JumpRuleAction.ALLOW -> break
                        JumpRuleAction.BLOCK -> {
                            if (targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
                                matchedRule.callerPkg == JumpRule.ANY_PKG &&
                                !isSpecificRule
                            ) continue
                            putPendingDecision(
                                request,
                                PendingRequestDecision.Block(
                                    callerPkg = callerPkg,
                                    targetPkg = targetPkg.ifEmpty { "android" },
                                    targetClass = targetClass,
                                    action = effectiveAction,
                                    dataUri = effectiveDataUri,
                                    scheme = effectiveScheme,
                                    mimeType = effectiveMimeType,
                                    matchedRuleId = matchedRule.id,
                                    userId = origUserId,
                                    debugLogging = config.debugLogging,
                                    showToast = config.jumpBlockToast
                                )
                            )
                            return
                        }
                        JumpRuleAction.ASK -> {
                            if (targetPkg.isNotEmpty() && (action != Intent.ACTION_CHOOSER || chooserUnwrapped != null)) {
                                val token = putPendingAsk(
                                    PendingAsk(
                                        createdAt = SystemClock.elapsedRealtime(),
                                        origIntent = Intent(intent),
                                        unwrappedChooserIntent = chooserUnwrapped?.let { Intent(it) },
                                        origActivityInfo = aInfo,
                                        origResolveInfo = origRInfo,
                                        origResolvedType = origRType,
                                        origComponentSpecified = origCompSpec,
                                        origIntentGrants = origIntentGrants,
                                        origEphemeralIntent = origEphemeralIntent,
                                        origCaller = origCaller,
                                        origCallingPackage = rawCaller,
                                        origCallingFeatureId = origCallingFeatureId,
                                        origCallingUid = origCallingUid,
                                        origCallingPid = origCallingPid,
                                        origEffectiveCallingUid = resolveEffectiveCallingUid(),
                                        origEffectiveCallingPid = resolveEffectiveCallingPid(),
                                        origUserId = origUserId,
                                        origResultTo = origResultTo,
                                        origResultWho = origResultWho,
                                        origRequestCode = origRequestCode,
                                        origIntentCreatorUid = origIntentCreatorUid,
                                        origIntentCreatorPackage = origIntentCreatorPackage,
                                        callerPkg = callerPkg,
                                        targetPkg = targetPkg,
                                        targetClass = targetClass,
                                        action = effectiveAction,
                                        dataUri = effectiveDataUri,
                                        scheme = effectiveScheme,
                                        mimeType = effectiveMimeType
                                    )
                                )

                                val askIntent = Intent().apply {
                                    component = ComponentName(
                                        ModuleConstants.MODULE_PACKAGE,
                                        ModuleConstants.ASK_ACTIVITY_CLASS
                                    )
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                                    putExtra(ModuleConstants.EXTRA_ASK_SECRET, MainHook.askSessionSecret)
                                    putExtra(ModuleConstants.EXTRA_ASK_TOKEN, token)
                                    putExtra(ModuleConstants.EXTRA_ASK_CALLER, callerPkg)
                                    putExtra(ModuleConstants.EXTRA_ASK_TARGET, targetPkg)
                                    putExtra(ModuleConstants.EXTRA_ASK_TARGET_CLASS, targetClass)
                                    putExtra(ModuleConstants.EXTRA_ASK_ACTION, effectiveAction)
                                    putExtra(ModuleConstants.EXTRA_ASK_URI, effectiveFullDataUri.take(4096))
                                    putExtra(ModuleConstants.EXTRA_ASK_SCHEME, effectiveScheme)
                                    putExtra(ModuleConstants.EXTRA_ASK_MIME, effectiveMimeType)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_ID, matchedRule.id)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_CALLER, matchedRule.callerPkg)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_TARGET, matchedRule.targetPkg)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_SCHEME, matchedRule.scheme)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_HOST, matchedRule.hostPattern)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_ACTION, matchedRule.actionMatch)
                                    putExtra(ModuleConstants.EXTRA_ASK_RULE_MIME, matchedRule.mimeMatch)
                                }

                                val askOk = runCatching {
                                    fIntent.set(request, askIntent)
                                    fResolvedType?.set(request, null)
                                    fIntentGrants?.set(request, null)
                                    fActivityInfo.set(request, null)
                                    fResolveInfo.set(request, null)
                                    fComponentSpecified.set(request, true)
                                    fFilterCallingUid?.set(request, Process.SYSTEM_UID)
                                    fUserId?.set(request, 0)
                                    fResultTo?.set(request, null)
                                    fResultWho?.set(request, null)
                                    fRequestCode?.set(request, -1)
                                    // 清理 Android 16 IntentRedirect 残留字段，避免跨应用转发 Intent 命中询问时误拦截 JumpAskActivity
                                    fIntentCreatorUid?.set(request, -1)
                                    fIntentCreatorPackage?.set(request, null)
                                    invokeResolveActivitySafely(request, supervisor)
                                    val resolved = fActivityInfo.get(request) as? ActivityInfo
                                    resolved?.packageName == ModuleConstants.MODULE_PACKAGE
                                }.getOrDefault(false)

                                if (askOk) {
                                    abortActivityOptions(request)
                                    runCatching { fActivityOptions?.set(request, null) }
                                    if (config.debugLogging) {
                                        Log.i(TAG, "[Waygate] ASK: $callerPkg -> $targetPkg (rule=${matchedRule.id})")
                                    }
                                    recordJumpEvent(
                                        callerPkg = callerPkg,
                                        targetPkg = targetPkg,
                                        targetClass = targetClass,
                                        action = effectiveAction,
                                        dataUri = effectiveDataUri,
                                        scheme = effectiveScheme,
                                        mimeType = effectiveMimeType,
                                        disposition = JumpDisposition.ASKED,
                                        matchedRuleId = matchedRule.id
                                    )
                                    putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                                    return
                                } else {
                                    recordDiagError("ASK_LAUNCH_FAIL", "$callerPkg -> $targetPkg (JumpAskActivity unresolved)")
                                    takePendingAsk(token)
                                    restoreOriginalRequest()
                                }
                            }
                        }
                        JumpRuleAction.REROUTE -> {
                            val reroutePkg = matchedRule.reroutePkg
                            val rerouteComponent = matchedRule.rerouteComponent
                            val targetAction = matchedRule.targetAction.ifEmpty {
                                if (effectiveAction.equals(JumpRule.ACTION_INSTALL_PACKAGE, ignoreCase = true) &&
                                    reroutePkg != targetPkg
                                ) {
                                    Intent.ACTION_VIEW
                                } else {
                                    ""
                                }
                            }
                            val actionChanging = targetAction.isNotEmpty() && !targetAction.equals(effectiveAction, ignoreCase = true)
                            val selfReroute = reroutePkg == callerPkg && !actionChanging
                            val isSameTargetPackage = reroutePkg == targetPkg
                            val isSameExactTarget = aInfo != null && isSameTargetPackage &&
                                (rerouteComponent.isEmpty() || rerouteComponent == targetClass)
                            val loopBlocked = !actionChanging && isRecentRerouteLoop(callerPkg, effectiveAction, effectiveFullDataUri)
                            val redundantChooserReroute = chooserUnwrapped != null && !actionChanging && reroutePkg == JumpRule.REROUTE_CHOOSER
                            if (action == Intent.ACTION_CHOOSER && chooserUnwrapped == null) continue
                            if (!actionChanging && (isSameExactTarget || redundantChooserReroute)) {
                                break
                            }
                            if (reroutePkg.isNotEmpty() && !selfReroute && !loopBlocked) {
                                val (reroutedOk, resolvedInfo, effectiveUri) = rerouteRequestTo(
                                    request = request,
                                    supervisor = supervisor,
                                    origIntent = chooserUnwrapped ?: intent,
                                    origAction = effectiveAction,
                                    origResolvedType = chooserUnwrapped?.type ?: origRType,
                                    reroutePkg = reroutePkg,
                                    rerouteComponent = rerouteComponent,
                                    allowPackageFallback = !isSameTargetPackage || actionChanging,
                                    targetAction = targetAction,
                                    userId = origUserId,
                                    forResult = forResult
                                )

                                if (reroutedOk) {
                                    val resolvedAi = fActivityInfo.get(request) as? ActivityInfo
                                    val effectiveOutAction = targetAction.ifEmpty { effectiveAction }
                                    val viaSystemConfirm = isSystemForwarderActivity(resolvedAi)
                                    val isChooserReroute = reroutePkg == JumpRule.REROUTE_CHOOSER
                                    if (!actionChanging && !isChooserReroute) {
                                        recordRecentRerouteTarget(reroutePkg, effectiveAction, effectiveUri ?: effectiveFullDataUri)
                                    }
                                    if (isChooserReroute) {
                                        if (viaSystemConfirm || resolvedAi?.packageName in RESOLVER_TARGET_PACKAGES) {
                                            recordWakePathReplay(
                                                PendingWakePathReplay(
                                                    createdAt = SystemClock.elapsedRealtime(),
                                                    callerPkg = callerPkg,
                                                    action = effectiveOutAction,
                                                    fullDataUri = effectiveUri ?: effectiveFullDataUri,
                                                    reroutePkg = "",
                                                    rerouteComponent = "",
                                                    origTargetPkg = targetPkg,
                                                    origTargetClass = targetClass,
                                                    hops = 0
                                                )
                                            )
                                        }
                                        if (config.debugLogging) {
                                            Log.i(TAG, "[Waygate] REROUTE_CHOOSER: $callerPkg -> $targetPkg => $reroutePkg ($resolvedInfo)")
                                        }
                                        recordJumpEvent(
                                            callerPkg = callerPkg,
                                            targetPkg = targetPkg.ifEmpty { "android" },
                                            targetClass = targetClass,
                                            action = effectiveAction,
                                            dataUri = effectiveDataUri,
                                            scheme = effectiveScheme,
                                            mimeType = effectiveMimeType,
                                            disposition = JumpDisposition.REROUTED,
                                            reroutedToPkg = reroutePkg,
                                            matchedRuleId = matchedRule.id
                                        )
                                    } else if (viaSystemConfirm) {
                                        recordWakePathReplay(
                                            PendingWakePathReplay(
                                                createdAt = SystemClock.elapsedRealtime(),
                                                callerPkg = callerPkg,
                                                action = effectiveOutAction,
                                                fullDataUri = effectiveUri ?: effectiveFullDataUri,
                                                reroutePkg = reroutePkg,
                                                rerouteComponent = rerouteComponent,
                                                origTargetPkg = targetPkg,
                                                origTargetClass = targetClass,
                                                hops = 0
                                            )
                                        )
                                    } else {
                                        val resolvedClass = if (rerouteComponent.isNotEmpty()) {
                                            resolvedAi?.takeIf { it.packageName == reroutePkg }?.name.orEmpty()
                                        } else {
                                            ""
                                        }
                                        if (config.debugLogging) {
                                            Log.i(TAG, "[Waygate] REROUTE_OK: $callerPkg -> $targetPkg => $reroutePkg ($resolvedInfo)")
                                        }
                                        recordJumpEvent(
                                            callerPkg = callerPkg,
                                            targetPkg = targetPkg.ifEmpty { reroutePkg },
                                            targetClass = targetClass,
                                            action = effectiveAction,
                                            dataUri = effectiveDataUri,
                                            scheme = effectiveScheme,
                                            mimeType = effectiveMimeType,
                                            disposition = JumpDisposition.REROUTED,
                                            reroutedToPkg = reroutePkg,
                                            reroutedToClass = resolvedClass,
                                            matchedRuleId = matchedRule.id
                                        )
                                    }
                                    putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                                    return
                                } else {
                                    recordDiagError(
                                        "REROUTE_FALLBACK",
                                        "$callerPkg -> $targetPkg => $reroutePkg (resolved=${resolvedInfo ?: "null"})"
                                    )
                                    if (config.debugLogging) {
                                        Log.w(TAG, "[Waygate] REROUTE_FALLBACK: $callerPkg -> $targetPkg => $reroutePkg failed (resolved=$resolvedInfo)")
                                    }
                                    restoreOriginalRequest()
                                }
                            }
                        }
                    }
                }

                // 默认放行：交由 recordJumpEvent 统一检查 jumpMonitorEnabled
                if (targetPkg.isNotEmpty()) {
                    recordJumpEvent(
                        callerPkg = callerPkg,
                        targetPkg = targetPkg,
                        targetClass = targetClass,
                        action = effectiveAction,
                        dataUri = effectiveDataUri,
                        scheme = effectiveScheme,
                        mimeType = effectiveMimeType,
                        disposition = JumpDisposition.ALLOWED
                    )
                    putPendingDecision(request, PendingRequestDecision.AlreadyHandled())
                }
            }

            // 阶段一（mGlobalLock 之外）：Hook Request.resolveActivity
            if (mResolveActivity != null) {
                module.hook(mResolveActivity).intercept { chain ->
                    val cfg = MainHook.cachedConfig
                    if (cfg == null || !cfg.jumpGuardEnabled) return@intercept chain.proceed()
                    val result = chain.proceed()
                    if (inInternalResolve.get() == true) return@intercept result
                    if (result is Int && result != 0) return@intercept result
                    val request = chain.thisObject ?: return@intercept result
                    val supervisor = chain.args.firstOrNull() ?: return@intercept result
                    runCatching {
                        handleResolvedRequest(request, supervisor)
                    }.onFailure { err ->
                        recordDiagError("STAGE1_ERR", GuardDiagnostics.formatThrowableSummary(err))
                        if (cfg.debugLogging) {
                            Log.w(TAG, "[Waygate] handleResolvedRequest failed: ${err.javaClass.simpleName}: ${err.message}")
                        }
                    }
                    result
                }
                resolveActivityHooked = true
            }

            // 阶段二（mGlobalLock 之内）：纯内存决策消费、RESULT_CANCELED 补发与 SafeActivityOptions 清理
            // 注意：全部自定义决策逻辑包裹在 runCatching 内，chain.proceed() 严格放在外部，确保任何 ROM 异常都不会导致 system_server 崩溃
            module.hook(executeRequestMethod).intercept { chain ->
                val cfg = MainHook.cachedConfig
                if (cfg == null || !cfg.jumpGuardEnabled) return@intercept chain.proceed()
                val shortCircuitRet = runCatching {
                    val request = chain.args.firstOrNull() ?: return@runCatching null
                    val currentIntent = runCatching { fIntent.get(request) as? Intent }.getOrNull()
                    when (val decision = takePendingDecision(request, currentIntent)) {
                        is PendingRequestDecision.AlreadyHandled -> null
                        is PendingRequestDecision.SilentDrop -> {
                            abortActivityOptions(request)
                            START_ABORTED
                        }
                        is PendingRequestDecision.CancelAsk -> {
                            cancelPendingResultLocked(decision.resultTo, decision.resultWho, decision.requestCode)
                            abortActivityOptions(request)
                            START_ABORTED
                        }
                        is PendingRequestDecision.Block -> {
                            cancelPendingResultLocked(
                                fResultTo?.get(request),
                                fResultWho?.get(request) as? String,
                                (fRequestCode?.get(request) as? Int) ?: -1
                            )
                            abortActivityOptions(request)
                            if (decision.debugLogging) {
                                Log.i(TAG, "[Waygate] BLOCK: ${decision.callerPkg} -> ${decision.targetPkg} (rule=${decision.matchedRuleId})")
                            }
                            recordJumpEvent(
                                callerPkg = decision.callerPkg,
                                targetPkg = decision.targetPkg,
                                targetClass = decision.targetClass,
                                action = decision.action,
                                dataUri = decision.dataUri,
                                scheme = decision.scheme,
                                mimeType = decision.mimeType,
                                disposition = JumpDisposition.BLOCKED,
                                matchedRuleId = decision.matchedRuleId
                            )
                            if (decision.showToast) {
                                showBlockedJumpToast(decision.callerPkg, decision.targetPkg, decision.userId)
                            }
                            START_ABORTED
                        }
                        null -> {
                            val intent = fIntent.get(request) as? Intent ?: return@runCatching null
                            val action = intent.action ?: ""
                            if (action == ModuleConstants.ACTION_JUMP_REPLAY || action == ModuleConstants.ACTION_JUMP_CANCEL) {
                                abortActivityOptions(request)
                                return@runCatching START_ABORTED
                            }
                            val config = MainHook.cachedConfig ?: return@runCatching null
                            if (!config.jumpGuardEnabled) return@runCatching null

                            val rawCallerPkg = (fCallingPackage.get(request) as? String)?.takeIf { it.isNotBlank() }
                            val callerUid = ((fCallingUid.get(request) as? Int) ?: -1).let { u ->
                                if (u >= 0) u else ((fRealCallingUid.get(request) as? Int) ?: -1)
                            }
                            val callerPkg = rawCallerPkg ?: lookupCachedPackageForUid(callerUid)
                                ?: return@runCatching null
                            val aInfo = fActivityInfo.get(request) as? ActivityInfo
                            val targetPkg = aInfo?.packageName
                                ?: intent.component?.packageName
                                ?: intent.`package`
                                ?: ""
                            if (targetPkg.isEmpty()) return@runCatching null
                            if (callerPkg == targetPkg) return@runCatching null
                            if (isHomeLauncherPackageFast(targetPkg)) return@runCatching null
                            if ((isHomeLauncherPackageFast(callerPkg) || callerPkg == "com.android.systemui") &&
                                action == Intent.ACTION_MAIN
                            ) return@runCatching null
                            if (callerPkg == "android" && targetPkg == "com.android.systemui") return@runCatching null

                            val targetClass = aInfo?.name ?: intent.component?.className ?: ""
                            val fullDataUri = intent.dataString ?: ""
                            val scheme = intent.scheme ?: ""
                            val mimeType = intent.type ?: (fResolvedType?.get(request) as? String) ?: ""
                            val userId = (fUserId?.get(request) as? Int) ?: 0
                            val isProtected = JumpRule.isHardProtectedEvent(callerPkg, targetPkg) ||
                                isHomeLauncherPackageFast(targetPkg) ||
                                JumpRule.isSelfPackageManagementAction(targetPkg, action, fullDataUri)
                            val chooserUnwrapped = if (!isProtected && action == Intent.ACTION_CHOOSER) {
                                JumpChooserUnwrapper.unwrapViewChooserIntent(intent)
                            } else {
                                null
                            }
                            val effectiveAction = chooserUnwrapped?.action?.ifEmpty { action } ?: action
                            val effectiveFullDataUri = chooserUnwrapped?.dataString ?: fullDataUri
                            val effectiveDataUri = effectiveFullDataUri.take(512)
                            val effectiveScheme = chooserUnwrapped?.scheme ?: scheme
                            val effectiveMimeType = chooserUnwrapped?.type?.ifEmpty { mimeType } ?: mimeType

                            if (!isProtected && config.jumpRules.isNotEmpty()) {
                                val rules = JumpRule.findMatchingRules(
                                    config.jumpRules,
                                    callerPkg,
                                    targetPkg,
                                    effectiveScheme,
                                    effectiveFullDataUri,
                                    effectiveAction,
                                    effectiveMimeType
                                )
                                for (r in rules) {
                                    val isSpecific = r.scheme.isNotEmpty() ||
                                        r.hostPattern.isNotEmpty() ||
                                        r.actionMatch.isNotEmpty() ||
                                        r.mimeMatch.isNotEmpty()
                                    val skipResolver = targetPkg in RESOLVER_TARGET_PACKAGES &&
                                        ((action == Intent.ACTION_CHOOSER && chooserUnwrapped == null) ||
                                            targetClass.endsWith("IntentForwarderActivity") ||
                                            !isSpecific)
                                    if (skipResolver) continue
                                    if (r.action != JumpRuleAction.BLOCK) break
                                    if (targetPkg in JumpRule.PACKAGE_INSTALLER_PACKAGES &&
                                        r.callerPkg == JumpRule.ANY_PKG &&
                                        !isSpecific
                                    ) continue
                                    cancelPendingResultLocked(
                                        fResultTo?.get(request),
                                        fResultWho?.get(request) as? String,
                                        (fRequestCode?.get(request) as? Int) ?: -1
                                    )
                                    abortActivityOptions(request)
                                    if (config.debugLogging) {
                                        Log.i(TAG, "[Waygate] BLOCK(fast): $callerPkg -> $targetPkg (rule=${r.id})")
                                    }
                                    recordJumpEvent(
                                        callerPkg = callerPkg,
                                        targetPkg = targetPkg,
                                        targetClass = targetClass,
                                        action = effectiveAction,
                                        dataUri = effectiveDataUri,
                                        scheme = effectiveScheme,
                                        mimeType = effectiveMimeType,
                                        disposition = JumpDisposition.BLOCKED,
                                        matchedRuleId = r.id
                                    )
                                    if (config.jumpBlockToast) {
                                        showBlockedJumpToast(callerPkg, targetPkg, userId)
                                    }
                                    return@runCatching START_ABORTED
                                }
                            }
                            recordJumpEvent(
                                callerPkg = callerPkg,
                                targetPkg = targetPkg,
                                targetClass = targetClass,
                                action = effectiveAction,
                                dataUri = effectiveDataUri,
                                scheme = effectiveScheme,
                                mimeType = effectiveMimeType,
                                disposition = JumpDisposition.ALLOWED
                            )
                            null
                        }
                    }
                }.onFailure { err ->
                    recordDiagError("STAGE2_ERR", GuardDiagnostics.formatThrowableSummary(err))
                    if (cfg.debugLogging) {
                        Log.w(TAG, "[Waygate] executeRequest hook failed, falling through: ${err.javaClass.simpleName}: ${err.message}")
                    }
                }.getOrNull()
                if (shortCircuitRet != null) return@intercept shortCircuitRet
                chain.proceed()
            }
            executeRequestHooked = true
            if (!resolveActivityHooked) {
                recordDiagError("HOOK_DEGRADED", "ActivityStarter\$Request.resolveActivity not found (fast-block only)")
                module.log(Log.WARN, TAG, "ActivityStarter\$Request.resolveActivity not found; running executeRequest fast-path only")
            }
        }.onFailure {
            recordDiagError("HOOK_INIT_FAIL", GuardDiagnostics.formatThrowableSummary(it, includeReflectiveSymbol = true))
            module.log(Log.WARN, TAG, "Failed to hook ActivityStarter:\n${Log.getStackTraceString(it)}")
        }
        return Pair(resolveActivityHooked, executeRequestHooked)
    }

    /** 动态识别任意 OEM 及第三方桌面（Nova/Lawnchair/ColorOS/OneUI 等），无需依赖写死列表。 */
    private fun isHomeLauncherPackage(pkg: String): Boolean {
        if (pkg.isEmpty()) return false
        if (pkg in STATIC_HOME_LAUNCHER_PACKAGES) return true
        val now = SystemClock.elapsedRealtime()
        if (now - lastHomeLauncherRefreshAt > HOME_LAUNCHER_CACHE_TTL_MS) {
            lastHomeLauncherRefreshAt = now
            MainHook.workerHandler.post { refreshDynamicHomeLaunchers() }
        }
        return pkg in cachedDynamicHomeLaunchers
    }

    /** 锁内快速判断（零 IPC、零分配）。 */
    private fun isHomeLauncherPackageFast(pkg: String): Boolean =
        pkg.isNotEmpty() && (pkg in STATIC_HOME_LAUNCHER_PACKAGES || pkg in cachedDynamicHomeLaunchers)

    private fun isProtectedTarget(pkg: String): Boolean =
        pkg in PROTECTED_TARGET_PACKAGES || isHomeLauncherPackage(pkg)

    internal fun refreshDynamicHomeLaunchers() {
        val ctx = MainHook.getSystemContext() ?: return
        val token = Binder.clearCallingIdentity()
        try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val list = ctx.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            val pkgs = list.mapNotNull { ri ->
                val ai = ri.activityInfo ?: return@mapNotNull null
                val pkg = ai.packageName.orEmpty()
                val cls = ai.name.orEmpty()
                if (JumpRule.isRealHomeLauncherCandidate(pkg, cls, ri.priority)) pkg else null
            }.toSet()
            if (pkgs.isNotEmpty()) {
                cachedDynamicHomeLaunchers = pkgs
                lastHomeLauncherRefreshAt = SystemClock.elapsedRealtime()
            }
        } catch (_: Throwable) {
            // ignore
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun lookupCachedPackageForUid(uid: Int): String? {
        if (uid <= 0) return null
        if ((uid % 100_000) == Process.SYSTEM_UID) return "android"
        val now = SystemClock.elapsedRealtime()
        synchronized(uidPkgCache) {
            val cached = uidPkgCache[uid] ?: return null
            return if (now - cached.cachedAt <= UID_PKG_CACHE_TTL_MS) cached.pkg else null
        }
    }

    private fun resolvePackageForUid(uid: Int): String? {
        if (uid <= 0) return null
        if ((uid % 100_000) == Process.SYSTEM_UID) return "android"
        val now = SystemClock.elapsedRealtime()
        synchronized(uidPkgCache) {
            val cached = uidPkgCache[uid]
            if (cached != null) {
                if (now - cached.cachedAt <= UID_PKG_CACHE_TTL_MS) return cached.pkg
                uidPkgCache.remove(uid)
            }
        }
        val ctx = MainHook.getSystemContext() ?: return null
        val token = Binder.clearCallingIdentity()
        return try {
            val pkg = ctx.packageManager.getPackagesForUid(uid)?.firstOrNull()
            if (!pkg.isNullOrBlank()) {
                synchronized(uidPkgCache) {
                    if (uidPkgCache.size >= 256) {
                        val firstKey = uidPkgCache.keys.firstOrNull()
                        if (firstKey != null) uidPkgCache.remove(firstKey)
                    }
                    uidPkgCache[uid] = CachedUidPkg(pkg, SystemClock.elapsedRealtime())
                }
            }
            pkg
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /** 统一记录入口：严格遵守 jumpMonitorEnabled 开关，关闭监控后绝不新增任何类型（含拦截/询问/改道）记录。 */
    private fun recordJumpEvent(
        callerPkg: String,
        targetPkg: String,
        targetClass: String,
        action: String,
        dataUri: String,
        scheme: String,
        mimeType: String,
        disposition: JumpDisposition,
        reroutedToPkg: String = "",
        reroutedToClass: String = "",
        matchedRuleId: String = ""
    ) {
        if (MainHook.cachedConfig?.jumpMonitorEnabled != true) return
        val event = JumpEvent(
            id = jumpEventSeq.getAndIncrement(),
            timestamp = System.currentTimeMillis(),
            callerPkg = callerPkg,
            targetPkg = targetPkg,
            targetClass = targetClass,
            action = action,
            dataUri = dataUri,
            scheme = scheme,
            mimeType = mimeType,
            disposition = disposition,
            reroutedToPkg = reroutedToPkg,
            reroutedToClass = reroutedToClass,
            matchedRuleId = matchedRuleId
        )
        synchronized(jumpEventsLock) {
            if (jumpEvents.size >= MAX_JUMP_EVENTS) {
                jumpEvents.removeFirst()
            }
            jumpEvents.addLast(event)
        }
        val lastSync = lastLiveSyncRequestAt
        if (lastSync > 0L && SystemClock.elapsedRealtime() - lastSync <= LIVE_PUSH_WINDOW_MS) {
            scheduleJumpEventsPush()
        }
    }

    private fun scheduleJumpEventsPush() {
        if (!jumpPushPending.compareAndSet(false, true)) return
        val posted = MainHook.workerHandler.postDelayed({
            jumpPushPending.set(false)
            runCatching { pushJumpEventsToApp() }
        }, 250L)
        if (!posted) jumpPushPending.set(false)
    }

    private fun pushJumpEventsToApp(isClearAck: Boolean = false) {
        val token = Binder.clearCallingIdentity()
        try {
            val snapshot = synchronized(jumpEventsLock) { jumpEvents.toList().asReversed() }
            val json = JumpEvent.toJsonArrayString(snapshot, MAX_PUSH_JSON_CHARS)
            val ctx = MainHook.getSystemContext() ?: return
            ctx.contentResolver.call(
                ModuleConstants.CONTENT_URI,
                ModuleConstants.METHOD_PUSH_EVENTS,
                null,
                Bundle().apply {
                    putString(ModuleConstants.EXTRA_EVENTS_JSON, json)
                    putString(ModuleConstants.EXTRA_DIAG_ERRORS_JSON, snapshotDiagErrorsJson())
                    if (isClearAck) putBoolean(ModuleConstants.EXTRA_CLEAR_ACK, true)
                }
            )
        } catch (_: Throwable) {
            // 模块未运行或处于重启间隙，静默跳过
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun showBlockedJumpToast(callerPkg: String, targetPkg: String, userId: Int = 0) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBlockToastAt < BLOCK_TOAST_THROTTLE_MS) return
        lastBlockToastAt = now

        MainHook.workerHandler.post {
            runCatching {
                val ctx = MainHook.getSystemContext() ?: return@runCatching
                val callerLabel = resolveAppLabelForToast(ctx, callerPkg, userId)
                val targetLabel = resolveAppLabelForToast(ctx, targetPkg, userId)
                val isZh = runCatching {
                    ctx.resources.configuration.locales[0].language.equals("zh", ignoreCase = true)
                }.getOrDefault(Locale.getDefault().language.equals("zh", ignoreCase = true))
                val msg = if (isZh) {
                    "已拦截跳转：$callerLabel → $targetLabel"
                } else {
                    "Blocked jump: $callerLabel → $targetLabel"
                }
                val uiHandler = runCatching {
                    Class.forName("com.android.server.UiThread")
                        .getMethod("getHandler")
                        .invoke(null) as? Handler
                }.getOrNull() ?: Handler(Looper.getMainLooper())
                uiHandler.post {
                    runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    private fun showRerouteFailedToast(targetPkg: String, userId: Int = 0) {
        MainHook.workerHandler.post {
            runCatching {
                val ctx = MainHook.getSystemContext() ?: return@runCatching
                val targetLabel = resolveAppLabelForToast(ctx, targetPkg, userId)
                val isZh = runCatching {
                    ctx.resources.configuration.locales[0].language.equals("zh", ignoreCase = true)
                }.getOrDefault(Locale.getDefault().language.equals("zh", ignoreCase = true))
                val msg = if (isZh) {
                    "改道失败：无法用 $targetLabel 打开"
                } else {
                    "Reroute failed: cannot open with $targetLabel"
                }
                val uiHandler = runCatching {
                    Class.forName("com.android.server.UiThread")
                        .getMethod("getHandler")
                        .invoke(null) as? Handler
                }.getOrNull() ?: Handler(Looper.getMainLooper())
                uiHandler.post {
                    runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
                }
            }
        }
    }

    private fun getContextForUser(baseCtx: Context, userId: Int): Context {
        if (userId <= 0) return baseCtx
        return runCatching {
            val userOf = mUserHandleOf ?: UserHandle::class.java.getMethod(
                "of",
                Int::class.javaPrimitiveType
            ).also { mUserHandleOf = it }
            val createAsUser = mCreateContextAsUser ?: Context::class.java.getMethod(
                "createContextAsUser",
                UserHandle::class.java,
                Int::class.javaPrimitiveType
            ).also { mCreateContextAsUser = it }
            val uh = userOf.invoke(null, userId) as? UserHandle ?: return@runCatching baseCtx
            (createAsUser.invoke(baseCtx, uh, 0) as? Context) ?: baseCtx
        }.getOrDefault(baseCtx)
    }

    private fun resolveAppLabelForToast(ctx: Context, pkg: String, userId: Int = 0): String {
        val token = Binder.clearCallingIdentity()
        return try {
            val userCtx = getContextForUser(ctx, userId)
            val pm = userCtx.packageManager
            val ai = runCatching { pm.getApplicationInfo(pkg, 0) }
                .getOrElse { ctx.packageManager.getApplicationInfo(pkg, 0) }
            pm.getApplicationLabel(ai).toString().ifBlank { pkg }
        } catch (_: Throwable) {
            pkg.substringAfterLast('.')
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun pickEligibleComponent(
        list: List<ResolveInfo>,
        targetPkg: String,
        forResult: Boolean
    ): ComponentName? {
        val eligible = list.mapNotNull { it.activityInfo }.filter { ai ->
            ai.packageName == targetPkg && ai.exported && ai.permission.isNullOrEmpty()
        }
        val picked = if (forResult) {
            eligible.firstOrNull { ai ->
                ai.launchMode != ActivityInfo.LAUNCH_SINGLE_TASK &&
                    ai.launchMode != ActivityInfo.LAUNCH_SINGLE_INSTANCE
            } ?: eligible.firstOrNull()
        } else {
            eligible.firstOrNull()
        }
        return picked?.let { ComponentName(it.packageName, it.name) }
    }

    private fun resolveFirstActivityInPackage(
        ctx: Context,
        intent: Intent,
        targetPkg: String,
        userId: Int = 0,
        forResult: Boolean = false
    ): ComponentName? {
        val token = Binder.clearCallingIdentity()
        return try {
            val userCtx = getContextForUser(ctx, userId)
            val probe = Intent(intent).apply {
                component = null
                `package` = targetPkg
                runCatching { putExtra(ModuleConstants.EXTRA_RAW_QUERY, true) }
            }
            val list = userCtx.packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            val directPick = pickEligibleComponent(list, targetPkg, forResult)
            if (directPick != null) return directPick
            val isWebProbe = probe.action == Intent.ACTION_VIEW &&
                (probe.data?.scheme.equals("http", ignoreCase = true) ||
                    probe.data?.scheme.equals("https", ignoreCase = true))
            if (isWebProbe) {
                val allList = userCtx.packageManager.queryIntentActivities(probe, PackageManager.MATCH_ALL)
                pickEligibleComponent(allList, targetPkg, forResult)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun resolveLaunchIntentForPackage(ctx: Context, targetPkg: String, userId: Int = 0): Intent? {
        val token = Binder.clearCallingIdentity()
        return try {
            getContextForUser(ctx, userId).packageManager.getLaunchIntentForPackage(targetPkg)
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun putPendingDecision(
        request: Any,
        decision: PendingRequestDecision,
        expectedIntent: Intent? = null
    ) {
        decision.expectedIntent = expectedIntent
        val now = SystemClock.elapsedRealtime()
        synchronized(pendingDecisionsLock) {
            if (pendingDecisions.size >= 32) {
                val iter = pendingDecisions.entries.iterator()
                while (iter.hasNext()) {
                    if (now - iter.next().value.createdAt > PENDING_DECISION_TTL_MS) iter.remove()
                }
                if (pendingDecisions.size >= 128) pendingDecisions.clear()
            }
            pendingDecisions[request] = decision
        }
    }

    private fun takePendingDecision(request: Any, currentIntent: Intent?): PendingRequestDecision? {
        val decision = synchronized(pendingDecisionsLock) {
            pendingDecisions.remove(request)
        } ?: return null
        if (SystemClock.elapsedRealtime() - decision.createdAt > PENDING_DECISION_TTL_MS) {
            return null
        }
        val expected = decision.expectedIntent
        if (expected != null && currentIntent !== expected) {
            return null
        }
        return decision
    }

    private fun putPendingAsk(entry: PendingAsk): String {
        val token = UUID.randomUUID().toString()
        val now = SystemClock.elapsedRealtime()
        synchronized(pendingAsksLock) {
            val iter = pendingAsks.entries.iterator()
            while (iter.hasNext()) {
                val e = iter.next()
                if (now - e.value.createdAt > PENDING_ASK_TTL_MS) iter.remove()
            }
            while (pendingAsks.size >= MAX_PENDING_ASKS) {
                val firstKey = pendingAsks.keys.firstOrNull() ?: break
                pendingAsks.remove(firstKey)
            }
            pendingAsks[token] = entry
        }
        return token
    }

    private fun takePendingAsk(token: String): PendingAsk? {
        val now = SystemClock.elapsedRealtime()
        synchronized(pendingAsksLock) {
            val entry = pendingAsks.remove(token) ?: return null
            return if (now - entry.createdAt <= PENDING_ASK_TTL_MS) entry else null
        }
    }

    private fun isSystemForwarderActivity(ai: ActivityInfo?): Boolean {
        if (ai == null) return false
        if (ai.packageName == "com.miui.securitycore") return true
        return ai.packageName == "com.miui.securitycenter" &&
            (ai.name.contains("wakepath", ignoreCase = true) ||
                ai.name.endsWith("ConfirmStartActivity"))
    }

    private fun recordWakePathReplay(entry: PendingWakePathReplay) {
        val key = "${entry.callerPkg}|${entry.action}|${entry.fullDataUri}"
        val now = SystemClock.elapsedRealtime()
        synchronized(wakePathReplaysLock) {
            val iter = wakePathReplays.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value.createdAt > WAKEPATH_REPLAY_TTL_MS) iter.remove()
            }
            while (wakePathReplays.size >= MAX_WAKEPATH_REPLAYS) {
                val firstKey = wakePathReplays.keys.firstOrNull() ?: break
                wakePathReplays.remove(firstKey)
            }
            wakePathReplays[key] = entry
            hasPendingWakePathReplay = true
        }
    }

    private fun takeWakePathReplay(callerPkg: String, action: String, fullDataUri: String): PendingWakePathReplay? {
        val key = "$callerPkg|$action|$fullDataUri"
        val now = SystemClock.elapsedRealtime()
        synchronized(wakePathReplaysLock) {
            val iter = wakePathReplays.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value.createdAt > WAKEPATH_REPLAY_TTL_MS) iter.remove()
            }
            val entry = wakePathReplays.remove(key)
            hasPendingWakePathReplay = wakePathReplays.isNotEmpty()
            return entry
        }
    }

    private fun recordRecentRerouteTarget(targetPkg: String, action: String, fullDataUri: String) {
        val key = "$targetPkg|$action|$fullDataUri"
        val now = SystemClock.elapsedRealtime()
        synchronized(recentReroutesLock) {
            val iter = recentReroutes.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value > REROUTE_LOOP_TTL_MS) iter.remove()
            }
            while (recentReroutes.size >= MAX_RECENT_REROUTES) {
                val firstKey = recentReroutes.keys.firstOrNull() ?: break
                recentReroutes.remove(firstKey)
            }
            recentReroutes[key] = now
        }
    }

    private fun isRecentRerouteLoop(callerPkg: String, action: String, fullDataUri: String): Boolean {
        val key = "$callerPkg|$action|$fullDataUri"
        val now = SystemClock.elapsedRealtime()
        synchronized(recentReroutesLock) {
            val ts = recentReroutes[key] ?: return false
            if (now - ts <= REROUTE_LOOP_TTL_MS) return true
            recentReroutes.remove(key)
            return false
        }
    }
}
