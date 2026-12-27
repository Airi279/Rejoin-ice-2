package com.example.system

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * Receives the authenticated [android.os.IBinder] from [RootVirtualDisplayDaemon]
 * so the app can hand a GPU [android.view.Surface] (from TextureView) across processes
 * via Binder for zero-copy 30–60 FPS Virtual Display streaming.
 *
 * Security: every call requires a constant-time match against the per-install
 * 128-bit random token stored in `filesDir/vdisp.token`.
 */
class VirtualDisplayBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method != VirtualDisplayManager.METHOD_REGISTER_BINDER || extras == null) {
            return null
        }
        val suppliedToken = extras.getString(VirtualDisplayManager.EXTRA_TOKEN).orEmpty()
        if (!VirtualDisplayManager.verifyBinderToken(ctx, suppliedToken)) {
            return Bundle().apply { putBoolean("ok", false) }
        }
        val binder = extras.getBinder(VirtualDisplayManager.EXTRA_BINDER)
        if (binder == null || !binder.isBinderAlive) {
            return Bundle().apply { putBoolean("ok", false) }
        }
        VirtualDisplayManager.onDaemonBinderReceived(binder)
        return Bundle().apply { putBoolean("ok", true) }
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
