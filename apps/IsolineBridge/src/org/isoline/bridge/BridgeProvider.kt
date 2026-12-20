/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.isoline.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.session.MediaSessionManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log

/**
 * The bridge's entry: ContentResolver.call(content://org.isoline.bridge, "call", null,
 * {args: String[]}) returns {reply: String}, in the launcher's `omalauncher` answer format:
 * "ok" and then JSON on the next line, or "usage: ...", "denied: ..." or "error: ...".
 *
 * "media-sessions" returns {tokens: the active MediaSession.Tokens} for the launcher's media
 * widget, which builds its own MediaControllers from them (a token needs no permission), so
 * the widget works without notification access. Polled every few seconds: not audited.
 *
 * Only the launcher built into the system may call. Every process of its Linux shares its
 * uid, so the uid says "Linux in the launcher", not "the agent": the gatekeeper is what
 * stands between them and anything sensitive.
 */
class BridgeProvider : ContentProvider() {

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = context!!
        val uid = Binder.getCallingUid()
        if (method == METHOD_MEDIA_SESSIONS) {
            if (!isLauncher(context, uid)) return Bundle()
            val token = Binder.clearCallingIdentity()
            try {
                val sessions = context.getSystemService(MediaSessionManager::class.java).getActiveSessions(null)
                return Bundle().apply { putParcelableArrayList(KEY_TOKENS, ArrayList(sessions.map { it.sessionToken })) }
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }
        val reply = when {
            method != METHOD -> Reply.usage("unknown method '$method'")
            !isLauncher(context, uid) -> {
                Log.w(TAG, "refused a call from uid $uid")
                Reply.denied("only the Isoline launcher may use the bridge")
            }
            else -> {
                val args = extras?.getStringArray(KEY_ARGS)?.toList().orEmpty()
                // Our own identity from here on: the permissions are the bridge's, not the caller's.
                val token = Binder.clearCallingIdentity()
                try {
                    Tools(context, Gatekeeper(context)).run(args)
                } catch (e: Exception) {
                    Log.w(TAG, "${args.firstOrNull()} failed", e)
                    Reply.error("${args.firstOrNull()} failed: ${e.message}")
                } finally {
                    Binder.restoreCallingIdentity(token)
                }
            }
        }
        return Bundle().apply { putString(KEY_REPLY, reply) }
    }

    private fun isLauncher(context: Context, uid: Int): Boolean {
        val info = try {
            context.packageManager.getApplicationInfo(LAUNCHER, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return false
        }
        // A user-installed app could take the name only after the system one is gone; it
        // would not be a system app.
        return info.uid == uid && info.flags and ApplicationInfo.FLAG_SYSTEM != 0
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0

    companion object {
        const val TAG = "IsolineBridge"
        const val METHOD = "call"
        const val KEY_ARGS = "args"
        const val KEY_REPLY = "reply"
        const val METHOD_MEDIA_SESSIONS = "media-sessions"
        const val KEY_TOKENS = "tokens"
        const val LAUNCHER = "org.isoline.launcher"
    }
}

/** Answers in the launcher's format; it passes them on to Linux as they are. */
object Reply {
    fun ok(json: Any?) = "ok" + (json?.let { "\n$it" } ?: "")
    fun usage(message: String) = "usage: $message"
    fun denied(message: String) = "denied: $message"
    fun error(message: String) = "error: $message"
}
