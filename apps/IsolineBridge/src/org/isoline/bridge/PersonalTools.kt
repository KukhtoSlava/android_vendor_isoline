/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.isoline.bridge

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * The user's own data, which the launcher's uid (shared with every Linux process) never
 * holds: calendar, contacts, texts and calls. Reading asks once, with "always" for the
 * same request; sending a text or placing a call asks every time and shows what goes
 * out. One-time codes in texts are masked, so they never reach Linux.
 */
class PersonalTools(private val context: Context, private val gate: Gatekeeper) {

    private val resolver = context.contentResolver

    private val country: String
        get() = context.getSystemService(TelephonyManager::class.java)?.simCountryIso?.uppercase()?.ifEmpty { null } ?: Locale.getDefault().country

    fun calendar(args: List<String>): String {
        val days = when (args.size) {
            0 -> DEFAULT_DAYS
            1 -> args[0].toIntOrNull()?.takeIf { it in 1..MAX_DAYS } ?: return Reply.usage(CALENDAR_USAGE)
            else -> return Reply.usage(CALENDAR_USAGE)
        }
        if (!gate.allow("calendar", context.getString(R.string.what_calendar, days), Level.ASK, "calendar:$days")) return denied()
        val now = System.currentTimeMillis()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, now - DAY_MS)
            ContentUris.appendId(it, now + days * DAY_MS)
        }.build()
        val columns = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val events = JSONArray()
        resolver.query(uri, columns, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext() && events.length() < MAX_ROWS) {
                if (c.getLong(2) < now) continue
                events.put(
                    JSONObject()
                        .put("title", c.getString(0).orEmpty())
                        .put("start", c.getLong(1) / 1000)
                        .put("end", c.getLong(2) / 1000)
                        .put("allDay", c.getInt(3) == 1)
                        .put("location", c.getString(4).orEmpty())
                        .put("calendar", c.getString(5).orEmpty()),
                )
            }
        }
        return Reply.ok(events)
    }

    fun contacts(args: List<String>): String {
        val query = args.joinToString(" ").trim()
        val what = if (query.isEmpty()) context.getString(R.string.what_contacts_all) else context.getString(R.string.what_contacts, query)
        if (!gate.allow("contacts", what, Level.ASK, "contacts:$query")) return denied()
        val uri = if (query.isEmpty()) {
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        } else {
            Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(query))
        }
        val columns = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        val people = LinkedHashMap<Long, JSONObject>()
        resolver.query(uri, columns, null, null, "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC")?.use { c ->
            while (c.moveToNext()) {
                val person = people.getOrPut(c.getLong(0)) {
                    if (people.size >= MAX_ROWS) return@use
                    JSONObject().put("name", c.getString(1).orEmpty()).put("phones", JSONArray())
                }
                val phones = person.getJSONArray("phones")
                val number = c.getString(2).orEmpty()
                if ((0 until phones.length()).none { PhoneNumberUtils.areSamePhoneNumber(phones.getString(it), number, country) }) phones.put(number)
            }
        }
        return Reply.ok(JSONArray(people.values))
    }

    fun sms(args: List<String>): String =
        when (args.firstOrNull()) {
            "list", null -> smsList(args.drop(1))
            "send" -> smsSend(args.drop(1))
            else -> Reply.usage(SMS_USAGE)
        }

    private fun smsList(args: List<String>): String {
        val count = args.getOrNull(0)?.let { it.toIntOrNull()?.takeIf { n -> n in 1..MAX_ROWS } ?: return Reply.usage(SMS_USAGE) } ?: DEFAULT_COUNT
        val number = args.getOrNull(1)
        if (args.size > 2) return Reply.usage(SMS_USAGE)
        val what = if (number == null) context.getString(R.string.what_sms_list, count) else context.getString(R.string.what_sms_list_from, count, number)
        if (!gate.allow("sms.list", what, Level.ASK, "sms.list:$count:${number.orEmpty()}")) return denied()
        val columns = arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.BODY, Telephony.Sms.READ)
        val texts = JSONArray()
        resolver.query(Telephony.Sms.CONTENT_URI, columns, null, null, "${Telephony.Sms.DATE} DESC")?.use { c ->
            while (c.moveToNext() && texts.length() < count) {
                val address = c.getString(0).orEmpty()
                if (number != null && !PhoneNumberUtils.areSamePhoneNumber(address, number, country)) continue
                texts.put(
                    JSONObject()
                        .put("number", address)
                        .put("name", nameOf(address) ?: JSONObject.NULL)
                        .put("time", c.getLong(1) / 1000)
                        .put("sent", c.getInt(2) == Telephony.Sms.MESSAGE_TYPE_SENT)
                        .put("read", c.getInt(4) == 1)
                        .put("text", maskCodes(c.getString(3).orEmpty(), fromService(address))),
                )
            }
        }
        return Reply.ok(texts)
    }

    private fun smsSend(args: List<String>): String {
        if (args.size < 2) return Reply.usage(SMS_USAGE)
        val number = phone(args[0])
        val text = args.drop(1).joinToString(" ").trim()
        if (!PhoneNumberUtils.isGlobalPhoneNumber(number)) return Reply.usage("sms send <number> <text>: $number is not a phone number")
        if (text.isEmpty() || text.length > MAX_SMS_CHARS) return Reply.usage("sms send <number> <text>: 1 to $MAX_SMS_CHARS characters")
        val sms = context.getSystemService(SmsManager::class.java) ?: return Reply.error("this phone can't send texts")
        val parts = sms.divideMessage(text)
        if (parts.size > MAX_SMS_PARTS) return Reply.usage("sms send <number> <text>: at most $MAX_SMS_PARTS SMS parts, this is ${parts.size}")
        val to = nameOf(number)?.let { "$it ($number)" } ?: number
        if (!gate.allow("sms.send", context.getString(R.string.what_sms_send, to, text, parts.size), Level.CHANGE)) return denied()
        sms.sendMultipartTextMessage(number, null, parts, null, null)
        return Reply.ok(JSONObject().put("number", number).put("name", nameOf(number) ?: JSONObject.NULL).put("text", text))
    }

    fun calls(args: List<String>): String {
        val count = when (args.size) {
            0 -> DEFAULT_COUNT
            1 -> args[0].toIntOrNull()?.takeIf { it in 1..MAX_ROWS } ?: return Reply.usage(CALLS_USAGE)
            else -> return Reply.usage(CALLS_USAGE)
        }
        if (!gate.allow("calls", context.getString(R.string.what_calls, count), Level.ASK, "calls:$count")) return denied()
        val columns = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION)
        val calls = JSONArray()
        resolver.query(CallLog.Calls.CONTENT_URI, columns, null, null, "${CallLog.Calls.DATE} DESC")?.use { c ->
            while (c.moveToNext() && calls.length() < count) {
                calls.put(
                    JSONObject()
                        .put("number", c.getString(0).orEmpty())
                        .put("name", c.getString(1) ?: JSONObject.NULL)
                        .put("type", CALL_TYPES[c.getInt(2)] ?: "other")
                        .put("time", c.getLong(3) / 1000)
                        .put("seconds", c.getLong(4)),
                )
            }
        }
        return Reply.ok(calls)
    }

    fun call(args: List<String>): String {
        val number = args.singleOrNull()?.let(::phone)?.takeIf { PhoneNumberUtils.isGlobalPhoneNumber(it) } ?: return Reply.usage("call <number>")
        val to = nameOf(number)?.let { "$it ($number)" } ?: number
        if (!gate.allow("call", context.getString(R.string.what_call, to), Level.CHANGE)) return denied()
        context.startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return Reply.ok(JSONObject().put("number", number).put("name", nameOf(number) ?: JSONObject.NULL))
    }

    private fun phone(text: String) = text.filterNot { it == ' ' || it == '-' || it == '(' || it == ')' }

    private fun nameOf(number: String): String? = runCatching {
        resolver.query(
            Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    private fun denied() = Reply.denied("the user said no, or did not answer in time")

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val DEFAULT_DAYS = 7
        private const val MAX_DAYS = 90
        private const val DEFAULT_COUNT = 20
        private const val MAX_ROWS = 200
        private const val MAX_SMS_CHARS = 1600
        private const val MAX_SMS_PARTS = 10

        const val CALENDAR_USAGE = "calendar [days]"
        const val SMS_USAGE = "sms [list [count] [number]] | sms send <number> <text>"
        const val CALLS_USAGE = "calls [count]"

        private val CALL_TYPES = mapOf(
            CallLog.Calls.INCOMING_TYPE to "incoming",
            CallLog.Calls.OUTGOING_TYPE to "outgoing",
            CallLog.Calls.MISSED_TYPE to "missed",
            CallLog.Calls.REJECTED_TYPE to "rejected",
            CallLog.Calls.BLOCKED_TYPE to "blocked",
            CallLog.Calls.VOICEMAIL_TYPE to "voicemail",
        )

        private val CODE_WORDS = Regex(
            "code|kod|код|código|codice|parol|парол|password|passwort|hasło|haslo|passcode|otp|pin|verif|weryfik|подтвержд|" +
                "confirm|login|вход|autoryz|auth|2fa|token|одноразов|jednorazow|bestätig|验证|認証",
            RegexOption.IGNORE_CASE,
        )
        private val CODE = Regex("(?<![\\p{L}\\p{Nd}])[\\p{L}\\p{Nd}-]*\\p{Nd}[\\p{L}\\p{Nd}-]*(?![\\p{L}\\p{Nd}])")

        private fun fromService(address: String) = address.any(Char::isLetter) || address.count(Char::isDigit) <= 6

        /**
         * One-time codes never reach Linux: in a text from a service (a short or named sender) or one
         * that talks about a code, every 3-12 character word with a digit in it is hidden.
         */
        fun maskCodes(text: String, fromService: Boolean = false): String =
            if (fromService || CODE_WORDS.containsMatchIn(text)) CODE.replace(text) { m -> if (m.value.length in 3..12) "•".repeat(m.value.length) else m.value } else text
    }
}
