// Copyright (C) 2026 The Isoline Project
// SPDX-License-Identifier: Apache-2.0

package org.isoline.bridge

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * `sh <command>`: runs a command as the shell user, what adb shell may do, through
 * isoline_shelld. A command that only reads asks once per program, with "always" for that
 * program; anything else asks every time, showing the whole command.
 */
class ShellTools(private val context: Context, private val gate: Gatekeeper) {
    fun sh(args: List<String>): String {
        val timeout = args.firstOrNull()?.takeIf { it.startsWith(TIMEOUT) }
        val rest = if (timeout != null) args.drop(1) else args
        if (rest.isEmpty()) return Reply.usage(USAGE)
        val seconds = if (timeout == null) DEFAULT_TIMEOUT_S else timeout.removePrefix(TIMEOUT).toIntOrNull()?.takeIf { it in 1..MAX_TIMEOUT_S } ?: return Reply.usage(USAGE)
        val command = if (rest.size == 1) rest[0] else rest.joinToString(" ") { quote(it) }
        if (command.isBlank() || command.length > MAX_COMMAND) return Reply.usage(USAGE)
        val reads = readOnly(command)
        val allowed = if (reads != null) {
            gate.allow("sh", context.getString(R.string.what_sh_read, command), Level.ASK, scope = "sh:$reads")
        } else {
            gate.allow("sh", context.getString(R.string.what_sh, command), Level.CHANGE)
        }
        if (!allowed) return Reply.denied("the user said no, or did not answer in time")
        return try {
            send(command, seconds)
        } catch (e: IOException) {
            Reply.error("the shell service did not answer: ${e.message}")
        }
    }

    private fun send(command: String, seconds: Int): String {
        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.RESERVED))
            socket.soTimeout = (seconds + 10) * 1000
            val bytes = command.toByteArray(Charsets.UTF_8)
            val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(seconds * 1000).putInt(bytes.size)
            socket.outputStream.apply {
                write(head.array())
                write(bytes)
                flush()
            }
            val input = DataInputStream(socket.inputStream)
            val top = ByteArray(9).also { input.readFully(it) }
            val buffer = ByteBuffer.wrap(top).order(ByteOrder.LITTLE_ENDIAN)
            val status = buffer.getInt(0)
            val cut = top[4].toInt() != 0
            val length = buffer.getInt(5)
            if (length < 0 || length > MAX_OUTPUT) throw IOException("bad answer")
            val out = String(ByteArray(length).also { input.readFully(it) }, Charsets.UTF_8)
            return when (status) {
                NOT_RUN -> Reply.error("the command could not be started")
                TIMED_OUT -> Reply.error("the command did not finish within $seconds s; it was stopped. Output so far:\n$out")
                REFUSED -> Reply.error(out)
                else -> Reply.ok(JSONObject().put("exit", status).put("output", out).put("cut", cut))
            }
        }
    }

    companion object {
        private const val SOCKET = "isoline_shell"
        private const val TIMEOUT = "--timeout="
        private const val DEFAULT_TIMEOUT_S = 30
        private const val MAX_TIMEOUT_S = 50
        private const val MAX_COMMAND = 2000
        private const val MAX_OUTPUT = 256 * 1024
        private const val NOT_RUN = -1
        private const val TIMED_OUT = -2
        private const val REFUSED = -3
        const val USAGE = "sh [--timeout=seconds, 1 to 50] <command>"

        private val PLAIN = Regex("[A-Za-z0-9_./:=@%+,-]+")

        /** Shell syntax that could run or redirect something past the first program. */
        private val SYNTAX = Regex("[;&|`$<>(){}\\\\'\"*?!~#\\[\\]\\n\\r\\t]")

        private fun quote(arg: String) = if (PLAIN.matches(arg)) arg else "'" + arg.replace("'", "'\\''") + "'"

        private val READ_PROGRAMS = setOf(
            "getprop", "id", "uname", "uptime", "df", "free", "ps", "whoami", "getenforce", "pwd", "pidof", "printenv",
        )

        /** Programs that read files: "always" covers only the exact command, not every file. */
        private val FILE_PROGRAMS = setOf("ls", "cat", "head", "tail", "wc", "stat", "du", "find", "lsof")
        private val FIND_WRITES = setOf("-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprint0", "-fprintf", "-fls")
        private val LOGCAT_FLAGS = setOf("-d", "-s")
        private val LOGCAT_OPTIONS = setOf("-t", "-T", "-b", "-v")
        private val LOGCAT_VALUE = Regex("[A-Za-z0-9_.:,-]+")
        private val LOGCAT_FILTER = Regex("[A-Za-z0-9_.-]+:[VDIWEFS]")
        private val LOGCAT_ID = Regex("--(pid|uid)=[0-9,]+")
        private val CMD_READS = mapOf(
            "package" to setOf("list", "path", "dump", "has-feature"),
            "wifi" to setOf("status", "list-networks", "list-scan-results", "get-country-code"),
            "appops" to setOf("get", "query-op"),
            "notification" to setOf("list"),
            "role" to setOf("get-role-holders"),
            "location" to setOf("is-location-enabled"),
            "jobscheduler" to setOf("get-job-state"),
        )
        private val IP_READS = setOf("addr", "a", "address", "route", "r", "link", "l", "neigh", "n", "rule")
        private val IP_WRITES = setOf("add", "del", "delete", "set", "flush", "change", "replace", "append")

        private fun logcatReads(args: List<String>): Boolean {
            if ("-d" !in args) return false
            var i = 0
            while (i < args.size) {
                val a = args[i]
                when {
                    a in LOGCAT_FLAGS || LOGCAT_FILTER.matches(a) || LOGCAT_ID.matches(a) -> i++
                    a in LOGCAT_OPTIONS && i + 1 < args.size && LOGCAT_VALUE.matches(args[i + 1]) -> i += 2
                    else -> return false
                }
            }
            return true
        }

        /**
         * The scope an "always" answer covers when [command] only reads: a plain command, no shell
         * syntax, on the read list with arguments that only read. Null for anything else.
         */
        fun readOnly(command: String): String? {
            if (SYNTAX.containsMatchIn(command)) return null
            val words = command.trim().split(Regex(" +"))
            val program = words.first()
            val args = words.drop(1)
            val reads = when (program) {
                in READ_PROGRAMS -> true
                "date" -> args.all { it.startsWith("+") }
                "find" -> args.none { it in FIND_WRITES }
                in FILE_PROGRAMS -> true
                "top" -> "-n" in args
                "logcat" -> logcatReads(args)
                "dumpsys" -> args.isEmpty() || (args.size == 1 && (args[0] == "-l" || !args[0].startsWith("-")))
                "pm" -> args.firstOrNull() in setOf("list", "path", "dump", "has-feature")
                "settings" -> args.firstOrNull() in setOf("get", "list")
                "service" -> args.firstOrNull() in setOf("list", "check")
                "wm" -> args.size == 1 && args[0] in setOf("size", "density")
                "cmd" -> args.size >= 2 && CMD_READS[args[0]]?.contains(args[1]) == true
                "ip" -> (args.firstOrNull() in IP_READS || (args.size >= 2 && args[0] in setOf("-4", "-6") && args[1] in IP_READS)) && args.none { it in IP_WRITES }
                else -> false
            }
            return when {
                !reads -> null
                program in FILE_PROGRAMS -> words.joinToString(" ")
                else -> program
            }
        }
    }
}
