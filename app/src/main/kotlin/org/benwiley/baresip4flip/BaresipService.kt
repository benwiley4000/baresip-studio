package org.benwiley.baresip4flip

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import java.net.InetAddress
import kotlin.math.roundToInt
import kotlin.system.exitProcess

private const val TAG = "Baresip4Flip"

/**
 * Runs the baresip engine and owns the (single) call. Everything here runs on the
 * main thread, except the engine thread and the native callbacks into uaEvent().
 */
class BaresipService : Service() {

    enum class CallState { DIALING, RINGING, CONNECTED }

    class ActiveCall(var callp: Long, val number: String, val incoming: Boolean) {
        var state = if (incoming) CallState.RINGING else CallState.DIALING
        var connectedAt = 0L
        var speaker = false
        var rejected = false
        var name = number
    }

    private enum class Engine { STOPPED, STARTING, RUNNING, STOPPING }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: Store
    private lateinit var am: AudioManager
    private lateinit var nm: NotificationManager
    private lateinit var cm: ConnectivityManager
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock

    private var engine = Engine.STOPPED
    private var restartPending = false
    private var stopPending = false
    private var quitting = false
    private var checking = false
    private var uap = 0L
    @Volatile
    private var acceptingSince = 0L

    private val networks = LinkedHashSet<Network>()
    private var addresses: Map<String, String> = emptyMap()
    private var dnsServers: List<InetAddress> = emptyList()
    private var activeNetwork: Network? = null

    private var ringtone: Ringtone? = null
    private var tone: ToneGenerator? = null
    private var focus: AudioFocusRequest? = null
    private var savedVolume = -1
    private val effects = ArrayList<AudioEffect>()
    private var lidWasClosed = false
    private var screenReceiver: BroadcastReceiver? = null
    private var callShownInForeground = false

    private external fun baresipStart(
        path: String, addresses: String, dnsServers: String, logLevel: Int, software: String
    )

    private external fun baresipStop(force: Boolean)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        store = Store(this)
        am = getSystemService(AudioManager::class.java)
        nm = getSystemService(NotificationManager::class.java)
        cm = getSystemService(ConnectivityManager::class.java)
        createChannels()
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baresip4flip:service")
        wakeLock.setReferenceCounted(false)
        @Suppress("DEPRECATION")
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "baresip4flip:wifi")
        wifiLock.setReferenceCounted(false)
        cm.registerNetworkCallback(
            NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            networkCallback, main
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // After startForegroundService() a notification must be posted, even if only briefly
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true && call == null)
            startForegroundAs(STATUS_ID, statusNotification(), false)
        updateForeground()
        if (intent?.action == ACTION_QUIT) {
            quitting = true
            hangup()
            stopEngine()
            return START_NOT_STICKY
        } else if (intent?.action == ACTION_CHECK) {
            if (engine == Engine.STOPPED) {
                checking = true
                wakeLock.acquire()
                wifiLock.acquire()
                startEngine()
                main.postDelayed(checkTimeout, CHECK_TIMEOUT_MS)
            }
            return START_NOT_STICKY
        } else {
            // Opened normally while checking: keep running
            endCheck()
            wakeLock.acquire()
            wifiLock.acquire()
            startEngine()
        }
        return if (store.flag("background")) START_STICKY else START_NOT_STICKY
    }

    // Voicemail check

    private val checkTimeout = Runnable { finishCheck() }

    private fun endCheck() {
        checking = false
        main.removeCallbacks(checkTimeout)
    }

    /** Stops again after a voicemail check, unless a call or the app is now using the service. */
    fun finishCheck() {
        if (!checking) return
        endCheck()
        if (call == null && !uiOpen) {
            quitting = true
            stopEngine()
        } else {
            checkDone?.invoke()
            checkDone = null
        }
    }

    /** Called after neither in-app activity has resumed for the UI transition grace period. */
    private fun onUiBackgrounded() {
        if (!store.flag("background") && call == null && !quitting) {
            quitting = true
            stopEngine()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!store.flag("background") && call == null) {
            quitting = true
            stopEngine()
        }
    }

    override fun onDestroy() {
        cm.unregisterNetworkCallback(networkCallback)
        main.removeCallbacksAndMessages(null)
        stopRinging()
        stopTone()
        if (wakeLock.isHeld) wakeLock.release()
        if (wifiLock.isHeld) wifiLock.release()
        instance = null
        checkDone?.invoke()
        checkDone = null
        super.onDestroy()
    }

    // Engine

    private fun startEngine() {
        quitting = false
        when (engine) {
            Engine.RUNNING -> return
            Engine.STARTING -> { stopPending = false; return }
            Engine.STOPPING -> { restartPending = true; return }
            Engine.STOPPED -> {}
        }
        engine = Engine.STARTING
        registration = "Starting…"
        @Suppress("DEPRECATION")
        networks.addAll(cm.allNetworks)
        dnsServers = currentDnsServers()
        addresses = linkAddresses()
        activeNetwork = cm.activeNetwork
        val addressList = addresses.entries.joinToString(";") { "${it.key};${it.value}" }
        val dns = dnsServers
        Thread {
            try {
                Config.write(this, dns)
                baresipStart(
                    filesDir.absolutePath, addressList, Config.dnsList(dns).joinToString(","), store.logLevel(),
                    "Baresip4Flip (Android ${Build.VERSION.RELEASE})"
                )
            } catch (e: Exception) {
                Log.e(TAG, "Engine failed: $e")
            }
            main.post { engineExited() }
        }.start()
    }

    private fun stopEngine() {
        restartPending = false
        when (engine) {
            Engine.STARTING -> stopPending = true
            Engine.RUNNING -> {
                engine = Engine.STOPPING
                baresipStop(false)
                main.postDelayed(forceStop, 5000)
            }
            Engine.STOPPING -> {}
            Engine.STOPPED -> finishService()
        }
    }

    private val forceStop = Runnable { if (engine == Engine.STOPPING) baresipStop(true) }

    private fun engineExited() {
        engine = Engine.STOPPED
        uap = 0L
        main.removeCallbacks(forceStop)
        call?.let { endCall(it, "SIP engine stopped") }
        registration = "Stopped"
        notifyListeners()
        if (restartPending) {
            restartPending = false
            startEngine()
        } else finishService()
    }

    private fun finishService() {
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
        // baresip is not designed to be restarted in place, so end the process after quitting
        if (quitting)
            Handler(Looper.getMainLooper()).postDelayed({
                if (!uiOpen && instance == null) exitProcess(0)
            }, 500)
    }

    /** Called from native code once the engine is up. */
    @Suppress("unused")
    fun started() {
        main.post {
            engine = Engine.RUNNING
            if (stopPending) {
                stopPending = false
                stopEngine()
                return@post
            }
            // Turned on before registering, so that the attempt shows in the log
            if (store.flag("debug_log")) Api.uag_enable_sip_trace(true)
            if (uap != 0L) Api.ua_register(uap)
            else registration = if (store.hasAccount()) "Account error" else "No account"
            refreshStatus()
            call?.let { if (!it.incoming && it.callp == 0L) connect(it) }
            updateNetwork()
        }
    }

    @Suppress("unused")
    fun stopped(error: String) {
        if (error.isNotEmpty()) Log.e(TAG, "baresip stopped: $error")
    }

    /** SIP messaging is not supported, but the native code expects these two. */
    @Suppress("unused", "UNUSED_PARAMETER")
    fun messageEvent(uap: Long, peer: String, type: String, body: ByteArray) {}

    @Suppress("unused", "UNUSED_PARAMETER")
    fun messageResponse(code: Int, reason: String, time: String) {}

    // Account

    fun applyAccount() {
        if (engine != Engine.RUNNING || call != null) return
        if (uap != 0L) Api.ua_destroy(uap)
        uap = 0L
        Config.writeAccount(this)
        // Keep the last server-reported voicemail counts across UA/account re-registration.
        // The next MWI NOTIFY supplies a fresh count snapshot for comparison.
        val line = store.accountLine()
        if (line.isEmpty()) registration = "No account"
        else {
            uap = Api.ua_alloc(line)
            if (uap == 0L) registration = "Account error"
            else {
                registration = "Registering…"
                Api.ua_register(uap)
            }
        }
        refreshStatus()
    }

    // Native events

    @Suppress("unused")
    fun uaEvent(event: String, ua: Long, callp: Long) {
        val parts = event.split(",")
        if (parts[0] == "incoming call") {
            // Must be handled synchronously: the SIP message is only valid during this callback.
            // Here "callp" points to that message.
            val busy = call != null || am.mode == AudioManager.MODE_IN_CALL ||
                    SystemClock.elapsedRealtime() - acceptingSince < 2000
            if (busy) {
                Api.sip_treply(callp, 486, "Busy Here")
                Api.bevent_stop(parts.last().toLong())
                val peer = userPart(parts.drop(1).dropLast(1).joinToString(","))
                main.post {
                    store.addHistory(peer, Store.MISSED)
                    notifyMissed(peer)
                    notifyListeners()
                }
            } else {
                acceptingSince = SystemClock.elapsedRealtime()
                Api.ua_accept(ua, callp)
            }
            return
        }
        main.post { handleEvent(event, parts, ua, callp) }
    }

    private fun handleEvent(event: String, parts: List<String>, ua: Long, callp: Long) {
        val current = call?.takeIf { it.callp == callp && callp != 0L }
        when (parts[0]) {
            "create" -> uap = ua
            "registering" -> { registration = "Registering…"; refreshStatus() }
            "unregistering" -> { registration = "Unregistering…"; refreshStatus() }
            "registered" -> { registration = REGISTERED; refreshStatus() }
            "registering failed" -> {
                registration = "Failed: " + event.substringAfter(",", "unknown error")
                Log.w(TAG, "Registration $registration")
                refreshStatus()
            }
            "call incoming" -> incomingCall(ua, callp, userPart(event.substringAfter(",")))
            "call ringing" -> if (current != null) startRingback()
            "call progress" -> if (current != null) {
                // The server sends its own audio (early media) when the direction includes receive
                if ((parts[1].toInt() and Api.SDP_RECVONLY) != 0) stopTone() else startRingback()
            }
            "call answered" -> if (current != null) stopTone()
            "call established" -> if (current != null) {
                stopRinging()
                stopTone()
                current.state = CallState.CONNECTED
                current.connectedAt = SystemClock.elapsedRealtime()
                startCallAudio(current)
                showCall(current, false)
                notifyListeners()
            }
            "call closed" -> if (current != null) {
                val busy = parts.last() == "busy"
                if (busy) playBusy()
                val reason = parts.getOrElse(1) { "" }.trim()
                // Only report failures of outgoing calls that never connected
                val failed = !current.incoming && current.connectedAt == 0L &&
                        reason.firstOrNull()?.let { it in "456" } == true
                endCall(current, if (failed) "Call failed: $reason" else "", keepTone = busy)
            }
            "mwi notify" -> handleMwiNotification(event)
            "recorder sessionid" -> parts[1].toIntOrNull()?.let { startEffects(it) }
        }
    }

    /**
     * Baresip's MWI subscription sends the mailbox's current counts immediately after it
     * subscribes, then sends further updates when the mailbox changes. During a scheduled
     * check, that first count snapshot is the poll result; we do not wait for a new voicemail.
     */
    private fun handleMwiNotification(event: String) {
        val match = Regex(
            "Voice-Message:\\s*(\\d+)\\s*/\\s*(\\d+)",
            RegexOption.IGNORE_CASE
        ).find(event) ?: return

        val newCount = match.groupValues[1].toIntOrNull() ?: return
        val oldCount = match.groupValues[2].toIntOrNull() ?: return
        val previousNewCount = store.updateVoicemailCounts(newCount, oldCount)
        val increase = newCount - previousNewCount

        if (increase > 0) {
            alert(
                VOICEMAIL_ID,
                "VOICEMAIL",
                if (increase == 1) "1 new voicemail" else "$increase new voicemails"
            )
        } else if (newCount == 0) {
            nm.cancel(VOICEMAIL_ID)
        }

        refreshStatus()

        // A valid count snapshot completes a scheduled check, even when the count is unchanged.
        if (checking) finishCheck()
    }

    private fun userPart(uri: String): String {
        val decoded = Uri.decode(uri.substringAfter("<").substringBefore(">"))
        return decoded.removePrefix("sip:").removePrefix("tel:")
            .substringBefore("@").substringBefore(";")
    }

    // Calls

    fun dial(number: String) {
        if (call != null) return
        if (!store.hasAccount()) return toast("Set up the account first")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return toast("Microphone permission is needed")
        if (am.mode == AudioManager.MODE_IN_CALL) return toast("A mobile call is in progress")
        val newCall = ActiveCall(0L, number, false)
        newCall.name = Contacts.nameOf(this, number)
        call = newCall
        stopTone()
        startCallAudio(newCall)
        showCall(newCall, false)
        if (engine == Engine.RUNNING) connect(newCall)
        else {
            startEngine()
            main.postDelayed({
                if (call === newCall && newCall.callp == 0L) endCall(newCall, "Not connected")
            }, 15000)
        }
        notifyListeners()
    }

    private fun connect(target: ActiveCall) {
        if (uap == 0L) return endCall(target, "Account error")
        target.callp = Api.ua_call_alloc(uap, 0L, Api.VIDMODE_OFF)
        if (target.callp == 0L) return endCall(target, "Call failed")
        if (Api.call_connect(target.callp, store.sipUri(target.number)) != 0) {
            Api.call_destroy(target.callp)
            endCall(target, "Call failed")
        }
    }

    private fun incomingCall(ua: Long, callp: Long, number: String) {
        acceptingSince = 0L
        if (call != null) {
            Api.ua_hangup(ua, callp, 486, "Busy Here")
            store.addHistory(number, Store.MISSED)
            notifyMissed(number)
            notifyListeners()
            return
        }
        val newCall = ActiveCall(callp, number, true)
        newCall.name = Contacts.nameOf(this, number)
        call = newCall
        startRinging()
        showCall(newCall, true)
        openCallScreen()
        notifyListeners()
    }

    fun answer() {
        val current = call ?: return
        if (current.state != CallState.RINGING) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return toast("Microphone permission is needed")
        stopRinging()
        current.state = CallState.DIALING
        startCallAudio(current)
        Api.ua_answer(uap, current.callp, Api.VIDMODE_OFF)
        showCall(current, false)
        notifyListeners()
    }

    /** Ends or rejects the call. */
    fun hangup() {
        val current = call ?: return
        if (current.callp != 0L) {
            if (current.state == CallState.RINGING) {
                current.rejected = true
                Api.ua_hangup(uap, current.callp, 486, "Busy Here")
            } else Api.ua_hangup(uap, current.callp, 0, "")
        }
        // Don't wait for the "call closed" event to update the UI
        endCall(current, "")
    }

    /** Ends an incoming call and tells the server that it was unwanted (SIP 607). */
    fun reportSpam() {
        val current = call ?: return
        if (!current.incoming || current.callp == 0L) return
        if (current.state == CallState.RINGING) {
            // Not answered yet: reject with the response code itself
            current.rejected = true
            Api.ua_hangup(uap, current.callp, 607, "Unwanted")
        } else {
            Api.call_set_unwanted(current.callp)
            Api.ua_hangup(uap, current.callp, 0, "")
        }
        endCall(current, "")
        toast("Ended and reported as spam")
    }

    fun sendTone(digit: Char) {
        val current = call ?: return
        if (current.callp != 0L && current.state != CallState.RINGING)
            Api.call_send_digit(current.callp, digit)
    }

    fun toggleSpeaker() {
        val current = call ?: return
        current.speaker = !current.speaker
        setSpeaker(current.speaker)
        notifyListeners()
    }

    private fun endCall(ended: ActiveCall, message: String, keepTone: Boolean = false) {
        if (call !== ended) return
        call = null
        val type = when {
            !ended.incoming -> Store.OUT
            ended.connectedAt == 0L && !ended.rejected -> Store.MISSED
            else -> Store.IN
        }
        store.addHistory(ended.number, type)
        stopRinging()
        if (!keepTone) stopTone()
        stopCallAudio()
        callShownInForeground = false
        updateForeground()
        nm.cancel(CALL_ID)
        if (type == Store.MISSED) notifyMissed(ended.number)
        if (message.isNotEmpty()) toast(message)
        notifyListeners()
        if (!store.flag("background") && !uiOpen) {
            quitting = true
            stopEngine()
        }
    }

    // Audio

    private fun startCallAudio(current: ActiveCall) {
        if (focus == null) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(voiceAttributes()).build()
            am.requestAudioFocus(request)
            focus = request
            val percent = store.get("call_volume").toIntOrNull() ?: 0
            if (percent > 0) {
                savedVolume = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(
                    AudioManager.STREAM_VOICE_CALL, (max * percent / 100.0).roundToInt(), 0
                )
            }
        }
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        setSpeaker(current.speaker)
    }

    private fun stopCallAudio() {
        if (focus == null) return
        setSpeaker(false)
        if (savedVolume >= 0)
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, savedVolume, 0)
        savedVolume = -1
        am.mode = AudioManager.MODE_NORMAL
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
        effects.forEach { it.release() }
        effects.clear()
    }

    private fun setSpeaker(on: Boolean) {
        if (Build.VERSION.SDK_INT >= 31) {
            val speaker = am.availableCommunicationDevices
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            if (on && speaker != null) am.setCommunicationDevice(speaker)
            else am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
    }

    private fun startEffects(session: Int) {
        if (session <= 0) return
        effects.forEach { it.release() }
        effects.clear()
        try {
            val created = listOf(
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session) else null,
                if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session) else null,
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session) else null
            )
            for (effect in created.filterNotNull()) {
                effect.enabled = true
                effects.add(effect)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio effects unavailable: $e")
        }
    }

    private fun voiceAttributes() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private fun startTone(type: Int, duration: Int = -1) {
        stopTone()
        try {
            tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70).also {
                it.startTone(type, duration)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "No tone: $e")
        }
    }

    private fun startRingback() {
        if (tone == null) startTone(ToneGenerator.TONE_SUP_RINGTONE)
    }

    private fun playBusy() = startTone(ToneGenerator.TONE_SUP_BUSY, 1400)

    private fun stopTone() {
        tone?.release()
        tone = null
    }

    // Ringing and flip open

    private fun startRinging() {
        val saved = store.get("ringtone")
        val uri = if (saved.isEmpty()) android.provider.Settings.System.DEFAULT_RINGTONE_URI
        else Uri.parse(saved)
        ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
            audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
            isLooping = true
            play()
        }
        if (am.ringerMode != AudioManager.RINGER_MODE_SILENT)
            getSystemService(Vibrator::class.java).vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 600, 1000), 0),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
            )
        lidWasClosed = lidClosed(resources.configuration)
        if (store.flag("wake_answers") &&
            !getSystemService(PowerManager::class.java).isInteractive
        ) {
            val since = SystemClock.elapsedRealtime()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (SystemClock.elapsedRealtime() - since > 1000) answer()
                }
            }
            registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON))
            screenReceiver = receiver
        }
    }

    private fun stopRinging() {
        ringtone?.stop()
        ringtone = null
        getSystemService(Vibrator::class.java).cancel()
        screenReceiver?.let { unregisterReceiver(it) }
        screenReceiver = null
    }

    private fun lidClosed(config: Configuration) =
        config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_YES ||
                config.navigationHidden == Configuration.NAVIGATIONHIDDEN_YES

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val closed = lidClosed(newConfig)
        Log.i(TAG, "Configuration changed, lid closed: $closed")
        val opened = lidWasClosed && !closed
        lidWasClosed = closed
        if (opened && call?.state == CallState.RINGING) answer()
    }

    // Network


    private val networkChanged = Runnable { updateNetwork() }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed { networks.add(network) }
        override fun onLost(network: Network) = changed { networks.remove(network) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
            changed { networks.add(network) }

        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) =
            changed { networks.add(network) }

        private fun changed(update: () -> Unit) {
            update()
            main.removeCallbacks(networkChanged)
            main.postDelayed(networkChanged, 1000)
        }
    }

    private fun linkAddresses(): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (network in networks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) continue
            val props = cm.getLinkProperties(network) ?: continue
            val name = props.interfaceName ?: continue
            for (link in props.linkAddresses)
                if (link.scope == OsConstants.RT_SCOPE_UNIVERSE)
                    link.address.hostAddress?.let { result[it] = name }
        }
        return result
    }

    private fun currentDnsServers(): List<InetAddress> =
        (listOfNotNull(cm.activeNetwork) + networks)
            .flatMap { cm.getLinkProperties(it)?.dnsServers ?: emptyList() }
            .distinct()

    private fun updateNetwork() {
        if (engine != Engine.RUNNING) return
        var changed = false
        val dns = currentDnsServers()
        if (dns != dnsServers &&
            Api.net_use_nameserver(Config.dnsList(dns).joinToString(",")) == 0
        ) {
            dnsServers = dns
            changed = true
        }
        val new = linkAddresses()
        for ((address, name) in new)
            if (address !in addresses) {
                Api.net_add_address_ifname(address, name)
                changed = true
            }
        for (address in addresses.keys)
            if (address !in new) {
                Api.net_rm_address(address)
                changed = true
            }
        addresses = new
        if (cm.activeNetwork != activeNetwork) changed = true
        activeNetwork = cm.activeNetwork
        // During a call, also re-invite so the audio moves to the new address
        if (changed && activeNetwork != null) Api.uag_reset_transp(true, call != null)
    }

    // Notifications

    private fun createChannels() {
        nm.createNotificationChannel(
            NotificationChannel(STATUS_CHANNEL, "Status", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CALL_CHANNEL, "Ongoing call", NotificationManager.IMPORTANCE_LOW)
        )
        // Silent: the service plays the ringtone itself
        val incoming = NotificationChannel(
            INCOMING_CHANNEL, "Incoming call", NotificationManager.IMPORTANCE_HIGH
        )
        incoming.setSound(null, null)
        incoming.enableVibration(false)
        nm.createNotificationChannel(incoming)
        nm.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL, "Missed calls and voicemail",
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private fun pending(intent: Intent): PendingIntent = PendingIntent.getActivity(
        this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun callIntent() = Intent(this, CallActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun statusNotification(): Notification =
        Notification.Builder(this, STATUS_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle(registration)
            .setContentText(registration)
            .setContentIntent(pending(Intent(this, MainActivity::class.java)))
            .setOngoing(true)
            .build()

    // Missed calls and voicemail

    private fun alert(id: Int, tab: String, title: String) {
        val intent = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_TAB, tab)
        nm.notify(
            id, Notification.Builder(this, ALERT_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_call)
                .setContentTitle(title)
                .setContentText(title)
                // A separate request code per tab keeps the extras apart
                .setContentIntent(
                    PendingIntent.getActivity(
                        this, id, intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                )
                .setAutoCancel(true)
                .build()
        )
    }

    private fun notifyMissed(number: String) {
        // Start counting again once the last notification has been seen or dismissed
        val showing = nm.activeNotifications.any { it.id == MISSED_ID }
        val count = if (showing) (store.get("missed").toIntOrNull() ?: 0) + 1 else 1
        store.set("missed", "$count")
        alert(
            MISSED_ID, "HISTORY",
            if (count == 1) "Missed call: ${Contacts.nameOf(this, number)}"
            else "$count missed calls"
        )
    }

    private fun showCall(current: ActiveCall, incoming: Boolean) {
        val text = current.name + if (incoming) " (incoming)" else " (in progress)"
        val builder = Notification.Builder(this, if (incoming) INCOMING_CHANNEL else CALL_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle(text)
            .setContentText(text)
            .setContentIntent(pending(callIntent()))
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
        if (incoming) builder.setFullScreenIntent(pending(callIntent()), true)
        // Remove the incoming heads-up before posting the ongoing call on its own channel
        if (!incoming && callShownInForeground) {
            @Suppress("DEPRECATION")
            stopForeground(true)
            nm.cancel(CALL_ID)
        }
        callShownInForeground = true
        startForegroundAs(CALL_ID, builder.build(), !incoming)
    }

    /**
     * Without a call there is no notification. That needs the battery optimization exemption:
     * without it Android would soon stop the service, so the status notification stays.
     */
    fun updateForeground() {
        val current = call
        if (current != null) showCall(current, current.state == CallState.RINGING)
        else if (needsStatusNotification(this))
            startForegroundAs(STATUS_ID, statusNotification(), false)
        else {
            @Suppress("DEPRECATION")
            stopForeground(true)
            nm.cancel(STATUS_ID)
        }
    }

    private fun startForegroundAs(id: Int, notification: Notification, microphone: Boolean) {
        val sdk = Build.VERSION.SDK_INT
        if (sdk < 29) return startForeground(id, notification)
        var type = if (sdk >= 34 && call == null) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        if (sdk >= 30 && microphone) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            startForeground(id, notification, type)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: $e")
        }
    }

    private fun refreshStatus() {
        if (call == null && engine != Engine.STOPPED && needsStatusNotification(this))
            nm.notify(STATUS_ID, statusNotification())
        notifyListeners()
    }

    /**
     * The full screen intent only opens the call screen when the phone is idle. Starting the
     * activity directly also works while in use, if "show over other apps" is allowed.
     */
    private fun openCallScreen() {
        try {
            startActivity(callIntent())
        } catch (e: Exception) {
            Log.w(TAG, "Could not open call screen: $e")
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    companion object {
        const val REGISTERED = "Registered"
        private const val ACTION_QUIT = "quit"
        private const val ACTION_CHECK = "check"
        private const val CHECK_TIMEOUT_MS = 90_000L

        /** Tells the voicemail job that its check is over. */
        var checkDone: (() -> Unit)? = null
        private const val STATUS_CHANNEL = "status"
        private const val CALL_CHANNEL = "call"
        private const val INCOMING_CHANNEL = "incoming"
        private const val STATUS_ID = 1
        private const val CALL_ID = 2
        const val MISSED_ID = 3
        const val VOICEMAIL_ID = 4
        private const val ALERT_CHANNEL = "alerts"
        private const val EXTRA_FOREGROUND = "foreground"

        var instance: BaresipService? = null
            private set

        @Volatile
        var call: ActiveCall? = null
            private set

        var registration = "Stopped"
            private set

        /** Whether either in-app screen is foreground-visible (not merely retained in the back stack). */
        var uiOpen = false
            private set

        // MainActivity and CallActivity live in separate tasks. Give the next in-app Activity
        // time to resume before treating an onPause as the user leaving the app.
        private const val UI_BACKGROUND_DELAY_MS = 500L
        private val uiHandler = Handler(Looper.getMainLooper())
        private val uiBackgroundRunnable = Runnable {
            uiOpen = false
            instance?.onUiBackgrounded()
        }

        fun uiResumed() {
            uiHandler.removeCallbacks(uiBackgroundRunnable)
            uiOpen = true
        }

        fun uiPaused() {
            uiHandler.removeCallbacks(uiBackgroundRunnable)
            uiHandler.postDelayed(uiBackgroundRunnable, UI_BACKGROUND_DELAY_MS)
        }

        /** UI callbacks, run on the main thread whenever something changes. */
        val listeners = LinkedHashSet<() -> Unit>()

        private fun notifyListeners() = listeners.toList().forEach { it() }

        init {
            System.loadLibrary("baresip")
        }

        fun needsStatusNotification(context: Context) =
            !context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)

        fun start(context: Context) = command(context, null)

        /** Ensure the engine is available when the main UI returns to the foreground. */
        fun ensureRunning(context: Context) {
            val service = instance
            if (service == null || service.quitting ||
                service.engine == Engine.STOPPING || service.engine == Engine.STOPPED
            ) start(context)
        }

        fun checkVoicemail(context: Context) = command(context, ACTION_CHECK)

        fun quit(context: Context) {
            if (instance != null) command(context, ACTION_QUIT)
        }

        private fun command(context: Context, action: String?) {
            val intent = Intent(context, BaresipService::class.java).setAction(action)
            if (!needsStatusNotification(context))
                try {
                    context.startService(intent)
                    return
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Background start refused: $e")
                }
            context.startForegroundService(intent.putExtra(EXTRA_FOREGROUND, true))
        }

        /** Places a call, starting the service first if needed. */
        fun dial(context: Context, number: String) {
            val service = instance
            if (service != null) service.dial(number)
            else {
                start(context)
                // The service is created on the next turn of the main loop
                Handler(Looper.getMainLooper()).postDelayed({ instance?.dial(number) }, 500)
            }
        }
    }
}
