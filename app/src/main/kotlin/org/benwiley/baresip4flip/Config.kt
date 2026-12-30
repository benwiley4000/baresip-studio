package org.benwiley.baresip4flip

import android.content.Context
import java.io.File
import java.net.InetAddress

/** Writes the files baresip reads at startup. */
object Config {

    fun dnsList(servers: List<InetAddress>): List<String> =
        servers.mapNotNull { it.hostAddress }
            .map { if (it.contains(":")) "[$it]:53" else "$it:53" }

    fun write(context: Context, dns: List<InetAddress>) {
        val store = Store(context)
        val dir = context.filesDir

        val caBundle = File(dir, "ca_bundle.crt")
        caBundle.writeBytes(byteArrayOf())
        File("/system/etc/security/cacerts").listFiles()?.forEach {
            caBundle.appendText(it.readText().substringBefore("Certificate:"))
        }

        val config = StringBuilder(context.assets.open("config.static").bufferedReader().readText())
        config.append('\n')
        // The order here is the codec preference order
        for (module in listOf("opus", "libg722", "g711", "g729"))
            config.append("module $module.so\n")
        val micGain = store.get("mic_gain")
        if (micGain != "1.0") config.append("module augain.so\n")
        config.append("augain $micGain\n")
        config.append("log_level ${store.logLevel()}\n")
        config.append("sip_cuser_random yes\n")
        config.append("sip_verify_server ${store.get("verify_server")}\n")
        config.append("sip_cafile ${caBundle.absolutePath}\n")
        config.append("opus_bitrate 28000\n")
        config.append("opus_packet_loss 1\n")
        config.append("dyn_dns yes\n")
        for (server in dnsList(dns)) config.append("dns_server $server\n")
        File(dir, "config").writeText(config.toString())

        writeAccount(context)
    }

    fun writeAccount(context: Context) {
        val line = Store(context).accountLine()
        File(context.filesDir, "accounts").writeText(if (line.isEmpty()) "" else "$line\n")
    }
}
