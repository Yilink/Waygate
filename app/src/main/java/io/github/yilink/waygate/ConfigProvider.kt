package io.github.yilink.waygate

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

class ConfigProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun isSystemUid(uid: Int): Boolean =
        uid >= 0 && (uid % 100_000) == Process.SYSTEM_UID

    private fun isAuthorizedCaller(uid: Int): Boolean =
        uid == Process.myUid() || isSystemUid(uid)

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val callingUid = Binder.getCallingUid()
        return when (method) {
            ModuleConstants.METHOD_GET_RULES -> {
                if (!isAuthorizedCaller(callingUid)) return null
                if (isSystemUid(callingUid)) {
                    GuardStore.saveSystemReceipt(
                        context = ctx,
                        askSecret = extras?.getString(ModuleConstants.EXTRA_ASK_SECRET),
                        resolveOk = extras?.getBoolean(ModuleConstants.EXTRA_HOOK_RESOLVE_OK, false) == true,
                        executeOk = extras?.getBoolean(ModuleConstants.EXTRA_HOOK_EXECUTE_OK, false) == true,
                        queryOk = extras?.getBoolean(ModuleConstants.EXTRA_HOOK_QUERY_OK, false) == true
                    )
                    GuardDiagCache.updateFromJson(extras?.getString(ModuleConstants.EXTRA_DIAG_ERRORS_JSON))
                }
                val config = GuardStore.loadOrNull(ctx) ?: return null
                Bundle().apply {
                    putString(ModuleConstants.EXTRA_RULES_JSON, config.toJson())
                }
            }
            ModuleConstants.METHOD_NOTIFY_CHANGED -> {
                if (!isAuthorizedCaller(callingUid)) return null
                ctx.contentResolver.notifyChange(ModuleConstants.CONTENT_URI, null)
                Bundle().apply { putBoolean("result", true) }
            }
            ModuleConstants.METHOD_PUSH_EVENTS -> {
                if (!isSystemUid(callingUid)) return null
                GuardDiagCache.updateFromJson(extras?.getString(ModuleConstants.EXTRA_DIAG_ERRORS_JSON))
                val isClearAck = extras?.getBoolean(ModuleConstants.EXTRA_CLEAR_ACK, false) == true
                val changed = JumpEventCache.updateFromJson(
                    extras?.getString(ModuleConstants.EXTRA_EVENTS_JSON),
                    isClearAck
                )
                if (changed || isClearAck) {
                    ctx.contentResolver.notifyChange(ModuleConstants.EVENTS_UPDATED_URI, null)
                }
                Bundle().apply { putBoolean("result", true) }
            }
            else -> super.call(method, arg, extras)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
