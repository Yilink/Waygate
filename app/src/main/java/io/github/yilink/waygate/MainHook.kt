package io.github.yilink.waygate

import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.database.ContentObserver
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.UUID

/**
 * Waygate LSPosed 入口（仅需勾选 system / 系统框架单个作用域）：
 * - 负责启动阶段检测、规则异步同步、本开机随机 ASK 密钥签发与 Hook 能力回传；
 * - 负责极简 GET_CONTENT 候选 priority 展平（用于「每次选择」系统面板展开全部第三方图库/文件管理器）；
 * - 将全部 ActivityStarter 守门员逻辑委托给独立的 JumpGuardHook。
 */
class MainHook : XposedModule() {

    companion object {
        private const val TAG = ModuleConstants.TAG
        private const val DEBUG = false

        @Volatile
        internal var cachedConfig: GuardConfig? = null

        @Volatile
        internal var observerRegistered = false

        @Volatile
        internal var eventsObserverRegistered = false

        @Volatile
        private var moduleUid = -1

        @Volatile
        private var resolverAppId = -1

        @Volatile
        internal var resolveActivityHooked = false

        @Volatile
        internal var executeRequestHooked = false

        @Volatile
        internal var queryActivitiesHooked = false

        // 仅在本次 system_server 进程生命周期内有效，随 METHOD_GET_RULES 同步给 Waygate 私有存储，用于校验 JumpAskActivity 合法来源
        internal val askSessionSecret: String = UUID.randomUUID().toString()

        internal val workerThread = HandlerThread("Waygate-Worker").apply {
            setUncaughtExceptionHandler { _, throwable ->
                Log.e(TAG, "Caught unhandled exception in Waygate-Worker:\n${Log.getStackTraceString(throwable)}")
            }
            start()
        }
        internal val workerHandler = Handler(workerThread.looper)

        internal fun getSystemContext(): Context? {
            return runCatching {
                val activityThreadClass = Class.forName("android.app.ActivityThread")
                val currentActivityThreadMethod = activityThreadClass.getDeclaredMethod("currentActivityThread")
                val activityThread = currentActivityThreadMethod.invoke(null)
                val getSystemContextMethod = activityThreadClass.getDeclaredMethod("getSystemContext")
                getSystemContextMethod.invoke(activityThread) as? Context
            }.getOrNull()
        }

        internal fun isModuleCaller(callingUid: Int, context: Context? = null): Boolean {
            if (callingUid <= 0) return false
            val appId = callingUid % 100_000
            if (moduleUid > 0 && appId == (moduleUid % 100_000)) return true
            val ctx = context ?: getSystemContext() ?: return false
            val token = Binder.clearCallingIdentity()
            return try {
                val pkgs = ctx.packageManager.getPackagesForUid(callingUid)
                if (pkgs?.contains(ModuleConstants.MODULE_PACKAGE) == true) {
                    moduleUid = callingUid
                    true
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }

        internal fun isIntentResolverCaller(callingUid: Int, context: Context? = null): Boolean {
            if (callingUid <= 0) return false
            val appId = callingUid % 100_000
            if (resolverAppId > 0) return appId == resolverAppId
            val ctx = context ?: getSystemContext() ?: return false
            val token = Binder.clearCallingIdentity()
            return try {
                val ai = ctx.packageManager.getApplicationInfo("com.android.intentresolver", 0)
                val resolvedAppId = ai.uid % 100_000
                resolverAppId = resolvedAppId
                appId == resolvedAppId
            } catch (_: Throwable) {
                false
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
    }

    @Volatile
    private var servicesReady = false
    private val refreshLock = Any()
    private var refreshAt = Long.MAX_VALUE
    private var retryDelayMs = 1_000L

    private val jumpGuardHook by lazy { JumpGuardHook(this) }

    private val refreshTask = Runnable {
        runCatching {
            synchronized(refreshLock) { refreshAt = Long.MAX_VALUE }
            if (!servicesReady) {
                servicesReady = runCatching {
                    Class.forName("android.os.SystemProperties")
                        .getMethod("get", String::class.java)
                        .invoke(null, "sys.boot_completed") == "1"
                }.getOrDefault(false)
            }
            if (!servicesReady) {
                scheduleRefresh(1_000L)
            } else if (refreshRules()) {
                retryDelayMs = 1_000L
            } else {
                scheduleRefresh(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun scheduleRefresh(delayMs: Long = 0L) {
        synchronized(refreshLock) {
            val at = SystemClock.uptimeMillis() + delayMs
            if (refreshAt <= at) return
            workerHandler.removeCallbacks(refreshTask)
            refreshAt = at
            workerHandler.postAtTime(refreshTask, at)
        }
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (DEBUG) {
            log(Log.INFO, TAG, "onModuleLoaded: process=${param.processName}, isSystemServer=${param.isSystemServer}")
        }
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        val classLoader = param.classLoader
        val sdkInt = Build.VERSION.SDK_INT

        // PHASE_THIRD_PARTY_APPS_CAN_START (600): ContentProvider 此时可安全拉起
        var bootPhaseUnavailable = false
        runCatching {
            Class.forName("com.android.server.SystemServiceManager", false, classLoader)
                .declaredMethods.filter {
                    it.name == "startBootPhase" && it.parameterTypes.lastOrNull() == Int::class.javaPrimitiveType
                }.forEach { method ->
                    hook(method).intercept { chain ->
                        val result = chain.proceed()
                        runCatching {
                            val phase = chain.args.lastOrNull() as? Int ?: return@runCatching
                            if (phase >= 600 && !servicesReady) {
                                servicesReady = true
                                scheduleRefresh()
                            }
                        }
                        result
                    }
                }
        }.onFailure {
            bootPhaseUnavailable = true
            log(Log.WARN, TAG, "Boot-phase hook unavailable; using boot-completed fallback")
        }
        scheduleRefresh(1_000L)

        // 1. 仅用于「每次选择 (__chooser__)」降级时归零 GET_CONTENT 候选的 priority，展开全部第三方图库/文件管理器
        queryActivitiesHooked = runCatching {
            val ipmBaseClass = runCatching {
                Class.forName("com.android.server.pm.IPackageManagerBase", false, classLoader)
            }.getOrElse {
                Class.forName("com.android.server.pm.PackageManagerService", false, classLoader)
            }
            hookQueryIntentActivitiesForChooserFlatten(ipmBaseClass, classLoader)
        }.onFailure {
            jumpGuardHook.recordDiagError(
                "QUERY_HOOK_FAIL",
                GuardDiagnostics.formatThrowableSummary(it, includeReflectiveSymbol = true)
            )
        }.getOrDefault(false)

        // 2. 核心两阶段 ActivityStarter Hook
        val (resolveOk, executeOk) = jumpGuardHook.install(classLoader)
        resolveActivityHooked = resolveOk
        executeRequestHooked = executeOk
        if (bootPhaseUnavailable) {
            jumpGuardHook.recordDiagError("BOOT_PHASE_WARN", "startBootPhase hook unavailable; using boot-completed fallback")
        }

        log(
            Log.INFO,
            TAG,
            "Waygate initialized on Android $sdkInt | Hooks: [resolveActivity=$resolveOk, executeRequest=$executeOk, queryFlatten=$queryActivitiesHooked]"
        )
    }

    private fun refreshRules(): Boolean {
        val token = Binder.clearCallingIdentity()
        return try {
            val context = getSystemContext() ?: return false
            if (!observerRegistered) {
                context.contentResolver.registerContentObserver(
                    ModuleConstants.CONTENT_URI, true,
                    object : ContentObserver(workerHandler) {
                        override fun onChange(selfChange: Boolean) { runCatching { scheduleRefresh() } }
                    }
                )
                observerRegistered = true
            }
            if (!eventsObserverRegistered) {
                runCatching {
                    context.contentResolver.registerContentObserver(
                        ModuleConstants.EVENTS_SYNC_URI, false,
                        object : ContentObserver(workerHandler) {
                            override fun onChange(selfChange: Boolean) {
                                runCatching { jumpGuardHook.onLiveSyncRequested() }
                            }
                        }
                    )
                    context.contentResolver.registerContentObserver(
                        ModuleConstants.EVENTS_CLEAR_URI, false,
                        object : ContentObserver(workerHandler) {
                            override fun onChange(selfChange: Boolean) {
                                runCatching { jumpGuardHook.onClearEventsRequested() }
                            }
                        }
                    )
                    eventsObserverRegistered = true
                }
            }

            val extras = Bundle().apply {
                putString(ModuleConstants.EXTRA_ASK_SECRET, askSessionSecret)
                putBoolean(ModuleConstants.EXTRA_HOOK_RESOLVE_OK, resolveActivityHooked)
                putBoolean(ModuleConstants.EXTRA_HOOK_EXECUTE_OK, executeRequestHooked)
                putBoolean(ModuleConstants.EXTRA_HOOK_QUERY_OK, queryActivitiesHooked)
                putString(ModuleConstants.EXTRA_DIAG_ERRORS_JSON, jumpGuardHook.snapshotDiagErrorsJson())
            }
            val bundle = context.contentResolver.call(
                ModuleConstants.CONTENT_URI,
                ModuleConstants.METHOD_GET_RULES,
                null,
                extras
            )
            val json = bundle?.getString(ModuleConstants.EXTRA_RULES_JSON)
            val config = GuardConfig.parseResponse(json) ?: return false
            // 在启用规则前先预热动态桌面列表，避免第三方桌面在开机首分钟出现保护空窗
            jumpGuardHook.refreshDynamicHomeLaunchers()
            cachedConfig = config
            if (!config.jumpGuardEnabled) {
                jumpGuardHook.clearPendingDecisions()
            }
            runCatching {
                val ai = context.packageManager.getApplicationInfo("com.android.intentresolver", 0)
                resolverAppId = ai.uid % 100_000
            }
            if (config.debugLogging) {
                Log.i(TAG, "Rules synced: enabled=${config.jumpGuardEnabled}, rules=${config.jumpRules.size}")
            }
            true
        } catch (t: Throwable) {
            if (cachedConfig?.debugLogging == true) {
                Log.w(TAG, "Failed to refresh rules async: ${t.message}")
            }
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun hookQueryIntentActivitiesForChooserFlatten(
        ipmBaseClass: Class<*>,
        classLoader: ClassLoader
    ): Boolean {
        return runCatching {
            val queryMethod = ipmBaseClass.declaredMethods.firstOrNull { m ->
                m.name == "queryIntentActivities" &&
                    m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == Intent::class.java &&
                    m.parameterTypes[1] == String::class.java &&
                    (m.parameterTypes[2] == Long::class.javaPrimitiveType || m.parameterTypes[2] == Int::class.javaPrimitiveType) &&
                    m.parameterTypes[3] == Int::class.javaPrimitiveType
            } ?: run {
                jumpGuardHook.recordDiagError("QUERY_HOOK_WARN", "queryIntentActivities 4-arg signature not found")
                return@runCatching false
            }

            val sliceClass = Class.forName("android.content.pm.ParceledListSlice", false, classLoader)
            val sliceConstructor: Constructor<*> = sliceClass.getConstructor(List::class.java)
            val getListMethod: Method = sliceClass.getMethod("getList")

            hook(queryMethod).intercept { chain ->
                val cfg = cachedConfig
                val shouldFlatten = if (cfg != null && cfg.jumpGuardEnabled) {
                    runCatching {
                        val intent = chain.args.firstOrNull() as? Intent
                        if (intent != null && Intent.ACTION_GET_CONTENT == intent.action) {
                            val callingUid = Binder.getCallingUid()
                            val isResolverOrSystem = (callingUid % 100_000) == Process.SYSTEM_UID ||
                                isIntentResolverCaller(callingUid)
                            isResolverOrSystem &&
                                intent.getBooleanExtra(ModuleConstants.EXTRA_CHOOSER_FLATTEN_PRIORITY, false)
                        } else {
                            false
                        }
                    }.getOrDefault(false)
                } else {
                    false
                }
                if (shouldFlatten) {
                    val rawResult = chain.proceed() ?: return@intercept null
                    return@intercept flattenGetContentPriorities(rawResult, getListMethod, sliceConstructor, cfg?.debugLogging == true)
                }
                chain.proceed()
            }
            true
        }.onFailure {
            jumpGuardHook.recordDiagError(
                "QUERY_HOOK_FAIL",
                GuardDiagnostics.formatThrowableSummary(it, includeReflectiveSymbol = true)
            )
            log(Log.WARN, TAG, "Failed to hook queryIntentActivities for chooser flatten: ${it.message}")
        }.getOrDefault(false)
    }

    private fun flattenGetContentPriorities(
        rawSlice: Any,
        getListMethod: Method,
        sliceConstructor: Constructor<*>,
        debugLogging: Boolean
    ): Any {
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val originalList = getListMethod.invoke(rawSlice) as? List<ResolveInfo> ?: return rawSlice
            if (originalList.isEmpty()) return rawSlice
            val normalized = originalList.map { ri ->
                ResolveInfo(ri).apply {
                    priority = 0
                    isDefault = true
                }
            }
            if (debugLogging) {
                Log.i(TAG, "[Waygate] Flattened GET_CONTENT chooser priorities: items=${normalized.size}")
            }
            sliceConstructor.newInstance(normalized)
        }.getOrDefault(rawSlice)
    }
}
