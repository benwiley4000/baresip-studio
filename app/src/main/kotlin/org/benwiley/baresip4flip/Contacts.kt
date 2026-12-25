package org.benwiley.baresip4flip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import java.text.Normalizer

/** Read-only view of the Android contacts, with T9 matching. */
object Contacts {

    class Entry(val name: String, val number: String, val label: String) {
        private val digits = number.filter { it.isDigit() || it == '*' || it == '#' }
        private val keys: List<String>

        init {
            val words = Normalizer.normalize(name, Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
                .lowercase()
                .split(Regex("[^a-z0-9]+"))
                .filter { it.isNotEmpty() }
                .map { word -> word.map { t9(it) }.joinToString("") }
            // "John Smith" matches both from "John" and from "Smith"
            keys = words.indices.map { words.drop(it).joinToString("") }
        }

        fun matches(query: String) =
            keys.any { it.startsWith(query) } || digits.contains(query)
    }

    @Volatile
    var all: List<Entry> = emptyList()
        private set

    private fun t9(c: Char): Char = when (c) {
        in "abc" -> '2'
        in "def" -> '3'
        in "ghi" -> '4'
        in "jkl" -> '5'
        in "mno" -> '6'
        in "pqrs" -> '7'
        in "tuv" -> '8'
        in "wxyz" -> '9'
        else -> c
    }

    private fun allowed(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED

    fun load(context: Context) {
        if (!allowed(context)) return
        val result = ArrayList<Entry>()
        val seen = HashSet<String>()
        context.contentResolver.query(
            Phone.CONTENT_URI,
            arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL),
            null, null, "${Phone.DISPLAY_NAME} COLLATE LOCALIZED ASC"
        )?.use {
            while (it.moveToNext()) {
                val number = it.getString(1) ?: continue
                val name = it.getString(0) ?: number
                if (!seen.add(name + "|" + number.filter { c -> c.isDigit() })) continue
                val label = Phone.getTypeLabel(context.resources, it.getInt(2), it.getString(3))
                result.add(Entry(name, number, label.toString()))
            }
        }
        all = result
    }

    /** Contact name for a number, or the number itself. */
    fun nameOf(context: Context, number: String): String {
        if (!allowed(context) || number.isEmpty()) return number.ifEmpty { "Unknown" }
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)
        )
        return try {
            context.contentResolver.query(
                uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { if (it.moveToFirst()) it.getString(0) else null } ?: number
        } catch (_: Exception) {
            number
        }
    }
}
