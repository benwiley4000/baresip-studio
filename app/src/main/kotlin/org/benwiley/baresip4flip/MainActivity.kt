package org.benwiley.baresip4flip

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

import org.benwiley.ztesoftkeys.ZteSoftKeys

import android.telephony.PhoneNumberUtils

class MainActivity : Activity() {

    private enum class Tab(val icon: String) {
        DIALER("📞"), CONTACTS("👤"), HISTORY("🕘"), VOICEMAIL("📼"), SETTINGS("⚙️"), ACCOUNT("🔑")
    }

    private lateinit var store: Store
    private lateinit var header: TextView
    private lateinit var search: EditText
    private lateinit var list: RowList
    private lateinit var tabViews: List<TextView>
    private lateinit var status: TextView

    private var tab = Tab.DIALER
    private var number = ""
    private var accountChanged = false
    private var resumed = false
    private val serviceListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        setContentView(buildLayout())
        requestNeededPermissions()
        if (!store.hasAccount()) tab = Tab.ACCOUNT
        BaresipService.start(this)
        if (store.hasAccount() && store.flag("background") && !store.flag("asked_battery") &&
            BaresipService.needsStatusNotification(this)
        ) {
            store.set("asked_battery", "yes")
            open(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    override fun onResume() {
        super.onResume()
        BaresipService.listeners.add(serviceListener)
        BaresipService.uiResumed()
        // Restart if shutdown began while the app was in the background.
        BaresipService.ensureRunning(this)
        loadContacts()
        resumed = true
        // Battery optimization may have changed in Settings
        if (BaresipService.call == null) BaresipService.instance?.updateForeground()
        openRequestedTab(intent)
        ZteSoftKeys.initialize(this)
        // restoreDefault doesn't seem to work
        ZteSoftKeys.set(
            this,
            null,
            ZteSoftKeys.Key(KeyEvent.KEYCODE_DPAD_CENTER, "Sélectionner"),
            ZteSoftKeys.Key(KeyEvent.KEYCODE_BACK, null, R.drawable.ic_back)
        )
        refresh()
    }

    override fun onPause() {
        resumed = false
        BaresipService.listeners.remove(serviceListener)
        ZteSoftKeys.deinitialize()
        BaresipService.uiPaused()
        super.onPause()
    }

    override fun onStop() {
        applyAccount()
        VoicemailJob.schedule(this)
        super.onStop()
    }

    override fun onDestroy() {
        // Without "run in background" the app only listens while it is visible.
        if (isFinishing && !store.flag("background") && BaresipService.call == null)
            BaresipService.quit(this)
        super.onDestroy()
    }

    private fun buildLayout(): View {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        status = RowList.header(this, 10f)
        status.gravity = Gravity.CENTER
        status.setPadding(2, 2, 2, 2)
        root.addView(status, LinearLayout.LayoutParams(MATCH, WRAP))
        header = RowList.header(this, 24f)
        root.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))
        search = EditText(this)
        search.setSingleLine()
        search.visibility = View.GONE
        search.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        search.hint = "Search name"
        search.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
        search.imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        search.setCompoundDrawablesRelativeWithIntrinsicBounds(
            android.R.drawable.ic_menu_search, 0, 0, 0
        )
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (tab == Tab.CONTACTS) refresh(resetSelection = true)
            }
        })
        search.setOnEditorActionListener { _, _, _ ->
            list.activate()
            true
        }
        root.addView(search, LinearLayout.LayoutParams(MATCH, WRAP))
        list = RowList(this)
        root.addView(list.view, LinearLayout.LayoutParams(MATCH, 0, 1f))
        val bar = LinearLayout(this)
        tabViews = Tab.entries.map { item ->
            RowList.header(this, 17f).also { view ->
                view.text = item.icon
                view.setPadding(2, 2, 2, 2)
                view.setOnClickListener { showTab(item) }
                bar.addView(view, LinearLayout.LayoutParams(0, WRAP, 1f))
            }
        }
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        return root
    }

    private fun showTab(next: Tab) {
        if (tab == Tab.ACCOUNT && next != Tab.ACCOUNT) applyAccount()
        tab = next
        search.text.clear()
        refresh(resetSelection = true)
    }

    private fun refresh(resetSelection: Boolean = false) {
        tabViews.forEachIndexed { index, view ->
            view.setBackgroundColor(if (index == tab.ordinal) RowList.ACCENT else 0)
        }
        status.text = if (BaresipService.registration == BaresipService.REGISTERED) ("🟢 Connected") else ("🔴 Not connected")
        header.visibility = if (tab == Tab.DIALER) View.VISIBLE else View.GONE
        showSearch(tab == Tab.CONTACTS)
        header.text = when (tab) {
            Tab.DIALER -> PhoneNumberUtils.formatNumber(number).ifEmpty { "Enter number" }
            else -> ""
        }
        val rows = when (tab) {
            Tab.DIALER -> dialerRows()
            Tab.CONTACTS -> contactRows()
            Tab.HISTORY -> historyRows()
            Tab.VOICEMAIL -> voicemailRows()
            Tab.SETTINGS -> settingsRows()
            Tab.ACCOUNT -> accountRows()
        }
        val first = when (tab) {
            Tab.DIALER -> -1
            Tab.VOICEMAIL -> rows.size - 1
            else -> 0
        }
        var selection = if (resetSelection) first else list.selected
        // Only the dialer can have nothing highlighted
        if (tab != Tab.DIALER && selection < 0) selection = 0
        list.show(rows, selection)
        // Looking at a list counts as having seen its notification
        if (resumed) {
            val nm = getSystemService(NotificationManager::class.java)
            if (tab == Tab.HISTORY) nm.cancel(BaresipService.MISSED_ID)
            if (tab == Tab.VOICEMAIL) nm.cancel(BaresipService.VOICEMAIL_ID)
        }
    }

    /** The search field keeps the focus while shown; up and down only move the highlight. */
    private fun showSearch(show: Boolean) {
        val wasShown = search.visibility == View.VISIBLE
        search.visibility = if (show) View.VISIBLE else View.GONE
        val input = getSystemService(InputMethodManager::class.java)
        if (show) {
            if (!search.hasFocus() || !wasShown) {
                search.requestFocus()
                search.post { input.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT) }
            }
        } else if (wasShown) {
            search.clearFocus()
            input.hideSoftInputFromWindow(search.windowToken, 0)
        }
    }

    private fun openRequestedTab(intent: Intent) {
        val name = intent.getStringExtra(EXTRA_TAB) ?: return
        intent.removeExtra(EXTRA_TAB)
        Tab.entries.firstOrNull { it.name == name }?.let { showTab(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openRequestedTab(intent)
    }

    // Keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val char = keypadChar(code)
        val typing = tab == Tab.DIALER
        val erase = code == KeyEvent.KEYCODE_DEL || code == KeyEvent.KEYCODE_CLEAR ||
                code == KeyEvent.KEYCODE_BACK
        when {
            code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (down) {
                    val step = if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                    showTab(Tab.entries[(tab.ordinal + step + Tab.entries.size) % Tab.entries.size])
                }
            }
            code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) list.move(
                    if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1,
                    if (tab == Tab.DIALER) -1 else 0
                )
            }
            isSelectKey(code) -> if (released(event)) select()
            code == KeyEvent.KEYCODE_CALL -> if (released(event)) {
                // In the settings tabs the call key does nothing
                if (tab != Tab.SETTINGS && tab != Tab.ACCOUNT) select()
            }
            char != null && typing -> if (down) type(char, event)
            erase && typing && number.isNotEmpty() -> {
                if (down) erase(event.repeatCount > 0)
                // Swallow the release too, so that Back does not also leave the screen
                if (code == KeyEvent.KEYCODE_BACK) backUsed = down
            }
            // Phones whose Clear key is Back: delete from the search field while it has text
            code == KeyEvent.KEYCODE_BACK && tab == Tab.CONTACTS && search.text.isNotEmpty() -> {
                if (down) eraseSearch(event.repeatCount > 0)
                backUsed = down
            }
            code == KeyEvent.KEYCODE_BACK -> {
                val pressedHere = released(event)
                if (!down) {
                    // The release of a press that deleted the last character
                    if (backUsed) backUsed = false
                    else if (pressedHere) {
                        if (tab != Tab.DIALER) showTab(Tab.DIALER) else finish()
                    }
                }
            }
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private var backUsed = false
    private var pressed = 0

    /** True on the release of a key that was also pressed on this screen (not in a dialog). */
    private fun released(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            pressed = event.keyCode
            return false
        }
        val matches = pressed == event.keyCode
        pressed = 0
        return matches
    }

    private fun type(char: Char, event: KeyEvent) {
        if (event.repeatCount == 0) number += char
        // Holding 0 types "+"
        else if (event.repeatCount == 1 && char == '0') number = number.dropLast(1) + "+"
        refresh(resetSelection = true)
    }

    private fun erase(all: Boolean) {
        number = if (all) "" else number.dropLast(1)
        refresh(resetSelection = true)
    }

    private fun eraseSearch(all: Boolean) {
        val text = search.text
        val cursor = search.selectionEnd
        if (all) text.clear() else if (cursor > 0) text.delete(cursor - 1, cursor)
    }

    private fun select() {
        if (tab == Tab.DIALER && list.selected < 0) {
            if (number.isNotEmpty()) call(number)
            else if (BaresipService.call != null) openCall()
        } else list.activate()
    }

    private fun call(target: String) {
        applyAccount()
        BaresipService.dial(this, target)
        number = ""
        search.text.clear()
        refresh(resetSelection = true)
        if (BaresipService.call != null) openCall()
    }

    private fun openCall() = startActivity(Intent(this, CallActivity::class.java))

    // Tabs

    private fun contactRow(contact: Contacts.Entry) =
        Row(contact.name, "${contact.label} ${contact.number}") { call(contact.number) }

    private fun dialerRows(): List<Row> {
        // With a call running, offer a way back to it
        val current = BaresipService.call
        if (current != null && number.isEmpty())
            return listOf(Row("Return to call", current.name) { openCall() })
        if (number.isEmpty()) return emptyList()
        return Contacts.all.asSequence().filter { it.matches(number) }.take(8)
            .map { contactRow(it) }.toList()
    }

    private fun contactRows(): List<Row> =
        Contacts.matchingName(search.text.toString())
            .map(::contactRow)
            .toList()

    private fun historyRows(): List<Row> {
        // Consecutive calls with the same number and direction share a row
        val groups = ArrayList<Pair<Store.Entry, Int>>()
        for (entry in store.history()) {
            val last = groups.lastOrNull()
            if (last != null && last.first.number == entry.number && last.first.type == entry.type)
                groups[groups.size - 1] = last.first to last.second + 1
            else groups.add(entry to 1)
        }
        if (groups.isEmpty()) return listOf(Row("No calls yet"))
        val names = HashMap<String, String>()
        return groups.map { (entry, count) ->
            val name = names.getOrPut(entry.number) { Contacts.nameOf(this, entry.number) }
            val kind = when (entry.type) {
                Store.OUT -> "↗ Out"
                Store.MISSED -> "✖ Missed"
                else -> "↙ In"
            }
            val time = DateUtils.formatDateTime(
                this, entry.time,
                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or
                        DateUtils.FORMAT_ABBREV_ALL
            )
            Row(if (count > 1) "$name ($count)" else name, "$kind · $time") { call(entry.number) }
        }
    }

    private fun voicemailRows(): List<Row> {
        val box = store.get("voicemail")
        return listOf(
            Row("New messages: ${store.get("vm_new")}"),
            Row("Saved messages: ${store.get("vm_old")}"),
            if (box.isEmpty()) Row("No voicemail number", "Set it on the account tab")
            else Row("▶ Call voicemail", box) { call(box) }
        )
    }

    private fun settingsRows(): List<Row> {
        val power = getSystemService(PowerManager::class.java)
        val gain = store.get("mic_gain")
        val volume = store.get("call_volume")
        return listOf(
            toggleRow("Run in background", "background"),
            toggleRow("Check voicemail when off", "vm_check"),
            Row("Ringtone", ringtoneName()) { pickRingtone() },
            Row("Call volume", if (volume == "0") "System" else "$volume %") {
                choose(
                    "Call volume", "call_volume",
                    listOf("0" to "System", "50" to "50 %", "75" to "75 %", "100" to "100 %")
                )
            },
            Row("Microphone gain", "$gain× (after restart)") {
                choose("Microphone gain", "mic_gain",
                    listOf("1.0", "1.5", "2.0", "3.0").map { it to "$it×" })
            },
            toggleRow("Answer on screen wake", "wake_answers"),
            toggleRow("Verify TLS cert (after restart)", "verify_server"),
            Row(
                "Battery optimization",
                if (power.isIgnoringBatteryOptimizations(packageName)) "Exempt" else "Exempt to hide notification"
            ) {
                open(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
            },
            Row(
                "Show over other apps",
                if (Settings.canDrawOverlays(this)) "Allowed" else "Needed to pop up calls"
            ) {
                open(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            },
            toggleRow("Debug log (after restart)", "debug_log"),
            Row("Permissions", "Microphone and contacts") { requestNeededPermissions() },
            Row("Quit", "Stop listening for calls") {
                VoicemailJob.schedule(this)
                BaresipService.quit(this)
                finishAndRemoveTask()
            }
        )
    }

    private fun accountRows(): List<Row> {
        return listOf(
            Row("Status", BaresipService.registration) {
                BaresipService.start(this)
                accountChanged = true
                applyAccount()
            },
            textRow("Server / domain", "domain", "e.g. atlanta1.voip.ms"),
            textRow("Username", "user", "VoIP.ms: 123456 or 123456_sub"),
            textRow("Password", "password", secret = true),
            textRow("Auth user", "auth_user", "Blank: same as username"),
            textRow("Display name", "display"),
            textRow("Outbound proxy", "outbound", "Usually blank"),
            choiceRow(
                "Transport", "transport",
                listOf("udp" to "UDP", "tcp" to "TCP", "tls" to "TLS")
            ),
            choiceRow(
                "Media encryption", "mediaenc",
                listOf(
                    "" to "None", "srtp" to "SRTP", "srtp-mand" to "SRTP required",
                    "dtls_srtp" to "DTLS-SRTP", "zrtp" to "ZRTP"
                )
            ),
            textRow("STUN server", "stun", "Usually blank"),
            textRow("Register every (s)", "regint"),
            textRow("Voicemail number", "voicemail", "VoIP.ms: *97")
        )
    }

    // Rows and dialogs

    private fun toggleRow(title: String, key: String) =
        Row(title, if (store.flag(key)) "On" else "Off") {
            store.toggle(key)
            refresh()
        }

    private fun choiceRow(title: String, key: String, choices: List<Pair<String, String>>) =
        Row(title, choices.firstOrNull { it.first == store.get(key) }?.second ?: "") {
            choose(title, key, choices)
        }

    private fun choose(title: String, key: String, choices: List<Pair<String, String>>) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(
                choices.map { it.second }.toTypedArray(),
                choices.indexOfFirst { it.first == store.get(key) }
            ) { dialog, which ->
                save(key, choices[which].first)
                dialog.dismiss()
            }
            .show()
    }

    private fun textRow(title: String, key: String, hint: String = "", secret: Boolean = false): Row {
        val value = store.get(key)
        val shown = when {
            value.isEmpty() -> hint
            secret -> "••••••"
            else -> value
        }
        return Row(title, shown) {
            val input = EditText(this)
            input.setSingleLine()
            input.inputType = when {
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                key == "regint" -> InputType.TYPE_CLASS_NUMBER
                key == "display" -> InputType.TYPE_CLASS_TEXT
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                        InputType.TYPE_TEXT_VARIATION_URI
            }
            input.imeOptions = EditorInfo.IME_ACTION_DONE
            input.setText(value)
            input.setSelection(input.text.length)
            val done = {
                // Quotes would break the account line
                val text = input.text.toString().replace("\"", "")
                save(key, if (key == "password") text else text.trim())
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("OK") { _, _ -> done() }
                .setNegativeButton("Cancel", null)
                .create()
            input.setOnEditorActionListener { _, _, _ ->
                done()
                dialog.dismiss()
                true
            }
            dialog.show()
            input.requestFocus()
        }
    }

    private fun save(key: String, value: String) {
        if (value != store.get(key)) {
            store.set(key, value)
            if (tab == Tab.ACCOUNT) accountChanged = true
        }
        refresh()
    }

    private fun applyAccount() {
        if (!accountChanged || BaresipService.call != null) return
        accountChanged = false
        BaresipService.instance?.applyAccount()
    }

    private fun ringtoneName(): String {
        val saved = store.get("ringtone")
        if (saved.isEmpty()) return "Default"
        return RingtoneManager.getRingtone(this, Uri.parse(saved))?.getTitle(this) ?: "Default"
    }

    private fun pickRingtone() {
        val saved = store.get("ringtone")
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
            .putExtra(
                RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                if (saved.isEmpty()) Settings.System.DEFAULT_RINGTONE_URI else Uri.parse(saved)
            )
        try {
            startActivityForResult(intent, RINGTONE)
        } catch (_: Exception) {
            save("ringtone", "")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != RINGTONE || resultCode != RESULT_OK) return
        @Suppress("DEPRECATION")
        val uri = data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        save("ringtone", uri?.toString() ?: "")
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            AlertDialog.Builder(this).setMessage("Not available on this phone")
                .setPositiveButton("OK", null).show()
        }
    }

    // Permissions and contacts

    private fun requestNeededPermissions() {
        val wanted = mutableListOf(
            Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, results: IntArray) {
        loadContacts()
    }

    private fun loadContacts() {
        Thread {
            Contacts.load(applicationContext)
            runOnUiThread { refresh() }
        }.start()
    }

    companion object {
        const val EXTRA_TAB = "tab"
        private const val RINGTONE = 2
        private const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
    }
}
