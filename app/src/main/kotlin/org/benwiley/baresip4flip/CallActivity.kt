package org.benwiley.baresip4flip

import android.app.Activity
import android.app.Presentation
import android.content.Intent
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

import org.benwiley.ztesoftkeys.ZteSoftKeys

class CallActivity : Activity() {

    private lateinit var name: TextView
    private lateinit var state: TextView
    private lateinit var typed: TextView
    private lateinit var list: RowList

    private val handler = Handler(Looper.getMainLooper())
    private var external: Presentation? = null
    private var externalText: TextView? = null
    private var tones: ToneGenerator? = null
    private var goingHome = false
    private var selectDown = false
    private var wasRinging = false
    private val listener: () -> Unit = { refresh() }
    private var resumed = false

    private val tick = object : Runnable {
        override fun run() {
            showTime()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        // With "answer on screen wake", turning the screen on ourselves would answer the call
        if (BaresipService.call?.state == BaresipService.CallState.RINGING &&
            !Store(this).flag("wake_answers")
        ) setTurnScreenOn(true)
        volumeControlStream = AudioManager.STREAM_VOICE_CALL

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        name = RowList.header(this, 24f)
        state = RowList.header(this, 18f)
        typed = RowList.header(this, 18f)
        list = RowList(this)
        root.addView(name)
        root.addView(state)
        root.addView(typed)
        root.addView(list.view)
        setContentView(root)

        BaresipService.listeners.add(listener)
        showExternal()
        refresh()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        refresh()
    }

    override fun onStart() {
        super.onStart()
        refresh()
        handler.post(tick)
    }

    override fun onResume() {
        super.onResume()
        goingHome = false
        resumed = true
        BaresipService.uiResumed()
        ZteSoftKeys.initialize(this)
        updateSoftKeys()
    }

    override fun onPause() {
        ZteSoftKeys.deinitialize()
        resumed = false
        BaresipService.uiPaused()
        super.onPause()
    }

    fun updateSoftKeys() {
        if (!resumed) return
        val speaker = BaresipService.call?.speaker == true
        val dialing = BaresipService.call?.state == BaresipService.CallState.DIALING
        val ringing = BaresipService.call?.state == BaresipService.CallState.RINGING
        if (dialing) {
            ZteSoftKeys.set(
                this,
                ZteSoftKeys.Key(KeyEvent.KEYCODE_SOFT_LEFT, "Fin"),
                ZteSoftKeys.Key(KeyEvent.KEYCODE_DPAD_CENTER, "OK"),
                ZteSoftKeys.Key(KeyEvent.KEYCODE_SOFT_RIGHT, if (speaker) "Désactiver" else "Haut-parleur")
            )
        } else if (ringing) {
            ZteSoftKeys.set(
                this,
                ZteSoftKeys.Key(KeyEvent.KEYCODE_SOFT_LEFT, "Fin"),
                ZteSoftKeys.Key(KeyEvent.KEYCODE_DPAD_CENTER, "OK"),
                null
            )
        } else {
            ZteSoftKeys.set(
                this,
                ZteSoftKeys.Key(KeyEvent.KEYCODE_SOFT_LEFT, "Fin"),
                ZteSoftKeys.Key(KeyEvent.KEYCODE_DPAD_CENTER, "OK"),
                ZteSoftKeys.Key(KeyEvent.KEYCODE_SOFT_RIGHT, if (speaker) "Désactiver" else "Haut-parleur")
            )
        }
    }

    fun goHome() {
        goingHome = true
        startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /**
     * Android keeps the End key to itself and sends the phone to the home screen. So being
     * sent home from this screen, other than by the "Home screen" row, ends the call.
     * This is not called for Back, closing the flip or the screen turning off.
     */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!goingHome) BaresipService.instance?.hangup()
    }

    override fun onStop() {
        handler.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() {
        BaresipService.listeners.remove(listener)
        external?.dismiss()
        tones?.release()
        super.onDestroy()
    }

    private fun refresh() {
        // The call is over (or never started): close the screen
        val call = BaresipService.call ?: return finish()
        name.text = call.name
        val speaker = call.speaker
        val dialing = call.state == BaresipService.CallState.DIALING
        val ringing = call.state == BaresipService.CallState.RINGING
        val rows = if (dialing) listOf(
            Row(if (speaker) "🔊 Haut-parleur : activé" else "🔈 Haut-parleur: désactivé") {
                BaresipService.instance?.toggleSpeaker()
            },
            Row("✖ Fin") { BaresipService.instance?.hangup() },
            Row("🏠 Home screen") {
                goHome()
            },
        ) else if (ringing) listOf(
            Row("📞 Répondre") { BaresipService.instance?.answer() },
            Row("✖ Rejeter") { BaresipService.instance?.hangup() },
            Row("🚫 Spam") { BaresipService.instance?.reportSpam() }
        ) else listOf(
            Row(if (speaker) "🔊 Haut-parleur : activé" else "🔈 Haut-parleur: désactivé") {
                BaresipService.instance?.toggleSpeaker()
            },
            Row("✖ Fin") { BaresipService.instance?.hangup() },
            Row("🏠 Home screen") {
                goHome()
            },
            Row("🚫 Spam") { BaresipService.instance?.reportSpam() }
        )
        list.show(rows, if (ringing != wasRinging) 0 else list.selected)
        wasRinging = ringing
        showTime()
        updateSoftKeys()
    }

    private fun showTime() {
        val call = BaresipService.call ?: return
        state.text = when (call.state) {
            BaresipService.CallState.RINGING -> "Incoming call"
            BaresipService.CallState.DIALING -> "Calling…"
            BaresipService.CallState.CONNECTED -> DateUtils.formatElapsedTime(
                (SystemClock.elapsedRealtime() - call.connectedAt) / 1000
            )
        }
        externalText?.text = "${call.name}\n${state.text}"
    }

    /**
     * There is no standard API for a flip phone's outer screen. This works if the phone
     * exposes it to apps as a "presentation" display, and does nothing otherwise.
     */
    private fun showExternal() {
        val display = getSystemService(DisplayManager::class.java)
            .getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull() ?: return
        try {
            val presentation = Presentation(this, display)
            val text = TextView(presentation.context)
            text.setTextColor(Color.WHITE)
            text.setBackgroundColor(Color.BLACK)
            text.textSize = 16f
            text.gravity = android.view.Gravity.CENTER
            presentation.window?.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            presentation.setContentView(text)
            presentation.show()
            external = presentation
            externalText = text
        } catch (e: RuntimeException) {
            android.util.Log.w("Baresip4Flip", "External screen unavailable: $e")
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val call = BaresipService.call ?: return super.dispatchKeyEvent(event)
        val service = BaresipService.instance ?: return super.dispatchKeyEvent(event)
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val ringing = call.state == BaresipService.CallState.RINGING
        val char = keypadChar(code)
        when {
            code == KeyEvent.KEYCODE_DPAD_UP -> if (down) list.move(-1)
            code == KeyEvent.KEYCODE_DPAD_DOWN -> if (down) list.move(1)
            isSelectKey(code) -> if (down) selectDown = true
            else if (selectDown) {
                selectDown = false
                list.activate()
            }
            code == KeyEvent.KEYCODE_CALL -> if (!down && ringing) service.answer()
            code == KeyEvent.KEYCODE_SOFT_LEFT -> if (!down) service.hangup()
            code == KeyEvent.KEYCODE_SOFT_RIGHT -> if (!down && !ringing) service.toggleSpeaker()
            char != null -> if (down && event.repeatCount == 0 && !ringing) sendTone(char)
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    private fun sendTone(char: Char) {
        BaresipService.instance?.sendTone(char)
        typed.text = "${typed.text}$char".takeLast(16)
        val tone = when (char) {
            '*' -> ToneGenerator.TONE_DTMF_S
            '#' -> ToneGenerator.TONE_DTMF_P
            else -> ToneGenerator.TONE_DTMF_0 + (char - '0')
        }
        try {
            val generator = tones ?: ToneGenerator(AudioManager.STREAM_VOICE_CALL, 50)
            tones = generator
            generator.startTone(tone, 120)
        } catch (_: RuntimeException) {
        }
    }
}
