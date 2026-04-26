package com.koelnow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Restarts [WarmService] after device boot so the assistant is ready
 * without the user having to open the app first.
 *
 * Note: BOOT_COMPLETED is delivered shortly after the user unlocks the
 * device for the first time after boot. Direct-boot scenarios are not
 * supported here.
 */
class BootReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
        intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
      return
    }
    val serviceIntent = Intent(context, WarmService::class.java)
    ContextCompat.startForegroundService(context, serviceIntent)
  }
}
