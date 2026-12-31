package org.benwiley.baresip4flip

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Settings, the single SIP account, call history and voicemail counts. */
class Store(context: Context) {

    val prefs: SharedPreferences = context.getSharedPreferences("flip", Context.MODE_PRIVATE)

    fun get(key: String): String = prefs.getString(key, null) ?: DEFAULTS[key] ?: ""
    fun set(key: String, value: String) = prefs.edit().putString(key, value).apply()

    /**
     * Saves the latest server-reported voicemail counts before a short-lived check service exits.
     * Returns the previous new-message count so the caller can detect newly arrived messages.
     */
    fun updateVoicemailCounts(newCount: Int, oldCount: Int): Int {
        val previousNewCount = get("vm_new").toIntOrNull() ?: 0
        prefs.edit()
            .putString("vm_new", newCount.toString())
            .putString("vm_old", oldCount.toString())
            .commit()
        return previousNewCount
    }
    fun flag(key: String): Boolean = get(key) == "yes"
    fun toggle(key: String) = set(key, if (flag(key)) "no" else "yes")

    /** 0 logs everything from the SIP engine, 2 only keeps warnings (which logcat never shows). */
    fun logLevel() = if (flag("debug_log")) 0 else 2

    fun hasAccount() = get("user").isNotEmpty() && get("domain").isNotEmpty()

    /** SIP URI for a number, "name@host" or full SIP URI. */
    fun sipUri(target: String): String {
        if (target.startsWith("sip:")) return target
        var number = target
        if (!number.contains("@")) {
            number = number.filter { it.isLetterOrDigit() || it in "+*#_" }
            // VoIP.ms does not accept a leading "+"
            if (get("domain").lowercase().endsWith("voip.ms") && number.startsWith("+"))
                number = if (number.startsWith("+1")) number.drop(1) else "011" + number.drop(1)
            number = "$number@${get("domain")}"
        }
        return "sip:$number;transport=${get("transport")}"
    }

    /** The line for baresip's "accounts" file, or "" if there is no account yet. */
    fun accountLine(): String {
        if (!hasAccount()) return ""
        val transport = get("transport")
        val user = get("user")
        val line = StringBuilder()
        if (get("display").isNotEmpty()) line.append("\"${get("display")}\" ")
        line.append("<sip:$user@${get("domain")};transport=$transport>")
        line.append(";auth_user=\"${get("auth_user").ifEmpty { user }}\"")
        line.append(";auth_pass=\"${get("password")}\"")
        var proxy = get("outbound")
        if (proxy.isNotEmpty()) {
            if (!proxy.startsWith("sip:")) proxy = "sip:$proxy"
            if (!proxy.contains("transport=")) proxy = "$proxy;transport=$transport"
            line.append(";outbound=\"$proxy\";sipnat=outbound")
        }
        var stun = get("stun")
        if (stun.isNotEmpty()) {
            if (!stun.startsWith("stun:")) stun = "stun:$stun"
            line.append(";medianat=stun;stunserver=\"$stun\"")
        }
        if (get("mediaenc").isNotEmpty()) line.append(";mediaenc=${get("mediaenc")}")
        val vm = get("voicemail")
        if (vm.isEmpty()) line.append(";mwi=no")
        else line.append(";mwi=yes;vm_uri=\"${sipUri(vm)}\"")
        line.append(";100rel=no;ptime=20;regint=${get("regint").toIntOrNull() ?: 300}")
        line.append(";regq=0.5;pubint=0;inreq_allowed=yes")
        return line.toString()
    }

    data class Entry(val number: String, val type: String, val time: Long)

    /** Newest first. */
    fun history(): List<Entry> {
        val array = JSONArray(prefs.getString("history", "[]"))
        return (0 until array.length()).map {
            val o = array.getJSONObject(it)
            Entry(o.getString("number"), o.getString("type"), o.getLong("time"))
        }
    }

    fun addHistory(number: String, type: String) {
        val array = JSONArray()
        for (e in (listOf(Entry(number, type, System.currentTimeMillis())) + history()).take(500))
            array.put(JSONObject().put("number", e.number).put("type", e.type).put("time", e.time))
        prefs.edit().putString("history", array.toString()).apply()
    }

    companion object {
        const val IN = "in"
        const val OUT = "out"
        const val MISSED = "missed"

        private val DEFAULTS = mapOf(
            "transport" to "udp",
            "regint" to "300",
            "voicemail" to "*97",
            "background" to "yes",
            "vm_check" to "yes",
            "verify_server" to "yes",
            "wake_answers" to "no",
            "call_volume" to "0",
            "mic_gain" to "1.0",
            "vm_new" to "0",
            "vm_old" to "0",
        )
    }
}
