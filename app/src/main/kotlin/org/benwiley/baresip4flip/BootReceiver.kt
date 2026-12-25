package org.benwiley.baresip4flip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED)
            return
        if (Store(context).flag("background")) BaresipService.start(context)
        else VoicemailJob.schedule(context)
    }
}
