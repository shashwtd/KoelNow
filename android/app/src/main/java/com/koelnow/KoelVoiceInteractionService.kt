package com.koelnow

import android.content.Intent
import android.service.voice.VoiceInteractionService
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Registers Koel Now as the system's digital assistant.
 *
 * The system binds to this service after the user picks Koel Now in
 * Settings -> Apps -> Default apps -> Digital assistant. Once bound, a
 * long-press on the side/power button (or whichever gesture the OEM maps
 * to "assistant") triggers a session via [KoelInteractionSessionService].
 *
 * We also use [onReady] as a chance to ensure [WarmService] is running so
 * the process and Moonshine model stay warm.
 */
class KoelVoiceInteractionService : VoiceInteractionService() {

  override fun onReady() {
    super.onReady()
    Log.d(TAG, "VoiceInteractionService onReady")
    ensureWarmServiceRunning()
  }

  private fun ensureWarmServiceRunning() {
    try {
      val intent = Intent(this, WarmService::class.java)
      ContextCompat.startForegroundService(this, intent)
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to start WarmService from VoiceInteractionService", t)
    }
  }

  companion object {
    private const val TAG = "KoelVoiceInteraction"
  }
}
