/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.isoline.bridge

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap

/**
 * The gatekeeper's question: what Linux asks for, and allow once, always, or deny. Closing
 * it any other way denies; the gatekeeper closes it when the question times out.
 */
class ConfirmActivity : Activity() {

    private var answered = false
    private var id: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getStringExtra(EXTRA_ID)
        val what = intent.getStringExtra(EXTRA_WHAT)
        if (id == null || what == null || !Gatekeeper.isPending(id)) return finish()
        this.id = id
        open[id] = this

        fun reply(answer: Gatekeeper.Answer) {
            answered = true
            Gatekeeper.answer(id, answer)
        }

        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(R.string.confirm_title)
            .setMessage(getString(R.string.confirm_message, what))
            .setPositiveButton(R.string.confirm_once) { _, _ -> reply(Gatekeeper.Answer.ONCE) }
        if (intent.getBooleanExtra(EXTRA_CAN_ALWAYS, false)) {
            builder.setNeutralButton(R.string.confirm_always) { _, _ -> reply(Gatekeeper.Answer.ALWAYS) }
        }
        val dialog = builder
            .setNegativeButton(R.string.confirm_deny) { _, _ -> reply(Gatekeeper.Answer.DENY) }
            .setOnDismissListener {
                if (!answered) reply(Gatekeeper.Answer.DENY)
                finish()
            }
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        // A tap that reaches the buttons through another app's window does not count.
        dialog.window?.decorView?.filterTouchesWhenObscured = true
    }

    override fun onDestroy() {
        id?.let {
            open.remove(it, this)
            if (!answered) Gatekeeper.answer(it, Gatekeeper.Answer.DENY)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_WHAT = "what"
        const val EXTRA_CAN_ALWAYS = "can_always"

        private val open = ConcurrentHashMap<String, ConfirmActivity>()
        private val main = Handler(Looper.getMainLooper())

        /** The question [id] timed out: its window goes, its answer no longer counts. */
        fun close(id: String) {
            main.post { open[id]?.let { it.answered = true; it.finish() } }
        }
    }
}
