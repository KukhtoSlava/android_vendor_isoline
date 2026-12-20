/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.isoline.bridge

import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** How much a tool needs before it runs. */
enum class Level {
    /** Runs at once: nothing in it is worth a question. */
    FREE,

    /** Asks the user in the bridge's window, unless they chose "always" for this exact request. */
    ASK,

    /** Changes the phone: asks every time, with no "always". */
    CHANGE,
}

/**
 * Decides whether a request runs and writes every decision to the audit log
 * (files/audit.log, readable over adb only). The question is asked in ConfirmActivity, a
 * window of this app's uid, so nothing in the launcher's Linux can draw it or answer it.
 *
 * One question at a time: a request that would ask while another waits is refused at once,
 * so parallel requests can neither stack windows nor hold every binder thread of the bridge.
 */
class Gatekeeper(private val context: Context) {

    private val prefs = context.getSharedPreferences("decisions", Context.MODE_PRIVATE)

    /**
     * [tool] names the kind of request (for the log), [what] is shown to the user, and
     * [scope] is what "always" remembers: as narrow as the request, so allowing one secure
     * setting or one site does not allow the others.
     */
    fun allow(tool: String, request: String, level: Level, scope: String = tool): Boolean {
        val what = visible(request)
        val decision = when {
            level == Level.FREE -> "free"
            level == Level.ASK && prefs.getBoolean(ALWAYS + scope, false) -> "always"
            else -> ask(scope, what, canAlways = level == Level.ASK)
        }
        audit(tool, what, decision)
        return decision == "free" || decision == "always" || decision.startsWith("allowed")
    }

    /** Text from Linux shown as it is: line breaks as ⏎, and no control characters or direction overrides that could reorder it. */
    private fun visible(text: String): String = buildString {
        for (c in text) {
            when {
                c == '\n' -> append(" ⏎ ")
                Character.getType(c) == Character.CONTROL.toInt() || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' -> append("\uFFFD")
                else -> append(c)
            }
        }
    }

    private fun ask(scope: String, what: String, canAlways: Boolean): String {
        val id = UUID.randomUUID().toString()
        val answer = CompletableFuture<Answer>()
        synchronized(lock) {
            if (pending != null) return BUSY
            pending = id to answer
        }
        try {
            context.startActivity(
                Intent(context, ConfirmActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                    .putExtra(ConfirmActivity.EXTRA_ID, id)
                    .putExtra(ConfirmActivity.EXTRA_WHAT, what)
                    .putExtra(ConfirmActivity.EXTRA_CAN_ALWAYS, canAlways),
            )
            val result = try {
                answer.get(ASK_TIMEOUT_S, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                ConfirmActivity.close(id)
                Answer.DENY
            }
            if (result == Answer.ALWAYS && canAlways) prefs.edit().putBoolean(ALWAYS + scope, true).apply()
            return when (result) {
                Answer.ONCE -> "allowed"
                Answer.ALWAYS -> if (canAlways) "allowed always" else "allowed"
                Answer.DENY -> "denied"
            }
        } finally {
            synchronized(lock) { pending = null }
        }
    }

    private fun audit(tool: String, what: String, decision: String) {
        val line = "${LocalDateTime.now().format(TIME)} $tool $decision: ${what.replace('\n', ' ')}\n"
        // Logcat gets no details: the text can hold message bodies, numbers or commands.
        Log.i(BridgeProvider.TAG, "$tool $decision")
        synchronized(Gatekeeper::class.java) {
            val log = File(context.filesDir, "audit.log")
            // Keeps the newer half once it grows past the limit.
            if (log.length() > AUDIT_MAX) log.writeText(log.readText().takeLast((AUDIT_MAX / 2).toInt()))
            log.appendText(line)
        }
    }

    enum class Answer { ONCE, ALWAYS, DENY }

    companion object {
        private const val ALWAYS = "always:"
        private const val BUSY = "denied (another question waits)"
        private const val ASK_TIMEOUT_S = 60L
        private const val AUDIT_MAX = 256 * 1024L
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        private val lock = Any()
        private var pending: Pair<String, CompletableFuture<Answer>>? = null

        fun isPending(id: String) = synchronized(lock) { pending?.first == id }

        /** From ConfirmActivity: the user's answer to request [id]; an answer to an old one is dropped. */
        fun answer(id: String, answer: Answer) {
            val current = synchronized(lock) { pending }
            if (current?.first == id) current.second.complete(answer)
        }
    }
}
