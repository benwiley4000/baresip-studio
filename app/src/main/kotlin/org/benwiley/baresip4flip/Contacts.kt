package org.benwiley.baresip4flip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import java.text.Normalizer

/**
 * Read-only view of the Android contacts, with T9 matching.
 */
object Contacts {

    // Compile regexes once instead of recreating them for every contact.
    private val marksRegex = Regex("\\p{M}+")
    private val separatorsRegex = Regex("[^\\p{L}\\p{N}]+")

    /**
     * Lowercase words without accents.
     */
    private fun wordsOf(text: String): List<String> =
        separatorsRegex.split(
            marksRegex.replace(
                Normalizer.normalize(text, Normalizer.Form.NFD), ""
            ).lowercase()
        ).filter { it.isNotEmpty() }

    class Entry(val name: String, val number: String, val label: String) {

        private val digits = number.filter {
            it.isDigit() || it == '*' || it == '#'
        }

        private val keys: List<String>
        private val words: List<String>

        init {
            words = wordsOf(name)

            val coded = words.map { word ->
                word.map { t9(it) }.joinToString("")
            }

            // "John Smith" matches both from "John" and from "Smith"
            keys = coded.indices.map {
                coded.drop(it).joinToString("")
            }
        }

        /**
         * Every word typed must start some word of the name.
         * Accepts preprocessed query words to avoid repeating normalization.
         */
        fun matchesName(queryWords: List<String>): Boolean =
            queryWords.all { typed ->
                words.any { it.startsWith(typed) }
            }

        /**
         * Convenience version for individual queries.
         */
        fun matchesName(query: String): Boolean =
            matchesName(wordsOf(query))

        /**
         * Keypad (T9) match, used by the dialer.
         */
        fun matches(query: String): Boolean =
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
            arrayOf(
                Phone.DISPLAY_NAME,
                Phone.NUMBER,
                Phone.TYPE,
                Phone.LABEL
            ),
            null,
            null,
            "${Phone.DISPLAY_NAME} COLLATE LOCALIZED ASC"
        )?.use {

            while (it.moveToNext()) {
                val number = it.getString(1) ?: continue
                val name = it.getString(0) ?: number

                if (!seen.add(
                        name + "|" + number.filter { c -> c.isDigit() }
                    )
                ) continue

                val label = Phone.getTypeLabel(
                    context.resources,
                    it.getInt(2),
                    it.getString(3)
                )

                result.add(Entry(name, number, label.toString()))
            }
        }

        all = result
    }

    /**
     * Returns contacts matching a name query.
     * The query is normalized only once, not once per contact.
     */
    fun matchingName(query: String): Sequence<Entry> {
        val queryWords = wordsOf(query)
        val entries = all

        // Empty search: return everything without testing each contact.
        if (queryWords.isEmpty()) return entries.asSequence()

        return entries.asSequence().filter {
            it.matchesName(queryWords)
        }
    }

    /**
     * Contact name for a number, or the number itself.
     */
    fun nameOf(context: Context, number: String): String {
        if (!allowed(context) || number.isEmpty())
            return number.ifEmpty { "Unknown" }

        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(number)
        )

        return try {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: number
        } catch (_: Exception) {
            number
        }
    }
}
