package io.github.yilink.waygate

import android.net.Uri

/**
 * 模块唯一标识与跨进程契约常量单一真源。
 * 后续若更名或更换 applicationId，只需同步修改此处、build.gradle.kts、AndroidManifest.xml 与 module.prop。
 */
object ModuleConstants {
    const val TAG = "Waygate"
    const val MODULE_PACKAGE = BuildConfig.APPLICATION_ID
    const val ASK_ACTIVITY_CLASS = "$MODULE_PACKAGE.JumpAskActivity"
    const val REPO_URL = "https://github.com/Yilink/Waygate"
    const val REPO_DISPLAY = "github.com/Yilink/Waygate"

    const val PROVIDER_AUTHORITY = "$MODULE_PACKAGE.provider"
    val CONTENT_URI: Uri = Uri.parse("content://$PROVIDER_AUTHORITY/rules")
    val EVENTS_SYNC_URI: Uri = Uri.parse("content://$PROVIDER_AUTHORITY/events_sync")
    val EVENTS_CLEAR_URI: Uri = Uri.parse("content://$PROVIDER_AUTHORITY/events_clear")
    val EVENTS_UPDATED_URI: Uri = Uri.parse("content://$PROVIDER_AUTHORITY/events_updated")

    const val METHOD_GET_RULES = "getRules"
    const val METHOD_NOTIFY_CHANGED = "notifyChanged"
    const val METHOD_PUSH_EVENTS = "pushJumpEvents"

    const val EXTRA_RULES_JSON = "rules_json"
    const val EXTRA_EVENTS_JSON = "events_json"
    const val EXTRA_DIAG_ERRORS_JSON = "diag_errors_json"
    const val EXTRA_CLEAR_ACK = "clear_ack"
    const val EXTRA_ASK_SECRET = "wg_ask_secret"
    const val EXTRA_HOOK_RESOLVE_OK = "wg_hook_resolve_ok"
    const val EXTRA_HOOK_EXECUTE_OK = "wg_hook_execute_ok"
    const val EXTRA_HOOK_QUERY_OK = "wg_hook_query_ok"

    const val EXTRA_RAW_QUERY = "$MODULE_PACKAGE.EXTRA_RAW_QUERY"
    const val ACTION_JUMP_REPLAY = "$MODULE_PACKAGE.ACTION_JUMP_REPLAY"
    const val ACTION_JUMP_CANCEL = "$MODULE_PACKAGE.ACTION_JUMP_CANCEL"
    const val EXTRA_CHOOSER_FLATTEN_PRIORITY = "$MODULE_PACKAGE.EXTRA_CHOOSER_FLATTEN_PRIORITY"

    const val EXTRA_ASK_TOKEN = "wg_ask_token"
    const val EXTRA_ASK_CALLER = "wg_ask_caller"
    const val EXTRA_ASK_TARGET = "wg_ask_target"
    const val EXTRA_ASK_TARGET_CLASS = "wg_ask_target_class"
    const val EXTRA_ASK_ACTION = "wg_ask_action"
    const val EXTRA_ASK_URI = "wg_ask_uri"
    const val EXTRA_ASK_SCHEME = "wg_ask_scheme"
    const val EXTRA_ASK_MIME = "wg_ask_mime"
    const val EXTRA_ASK_RULE_ID = "wg_ask_rule_id"
    const val EXTRA_ASK_RULE_CALLER = "wg_ask_rule_caller"
    const val EXTRA_ASK_RULE_TARGET = "wg_ask_rule_target"
    const val EXTRA_ASK_RULE_SCHEME = "wg_ask_rule_scheme"
    const val EXTRA_ASK_RULE_HOST = "wg_ask_rule_host"
    const val EXTRA_ASK_RULE_ACTION = "wg_ask_rule_action"
    const val EXTRA_ASK_RULE_MIME = "wg_ask_rule_mime"
    const val EXTRA_REPLAY_REROUTE_PKG = "wg_replay_reroute_pkg"
    const val EXTRA_REPLAY_REROUTE_COMPONENT = "wg_replay_reroute_component"

    const val DUMMY_APK_URI = "content://waygate.invalid/app.apk"
    const val DUMMY_FILE_URI_PREFIX = "content://waygate.invalid/file"

    /** 询问弹窗与 system_server 挂起令牌的统一有效期（毫秒）。 */
    const val PENDING_ASK_TTL_MS = 60_000L
}
