package com.koelnow

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.util.Log

/**
 * The actual session that runs when the user long-presses the side button.
 *
 * Strategy: instead of rendering inside the session's own window, we
 * immediately launch [OverlayActivity] via [startAssistantActivity] and
 * hide ourselves. The activity is a translucent native overlay.
 *
 * Using [startAssistantActivity] (rather than a regular startActivity) is
 * important: it grants the activity permission to draw over the keyguard
 * and over any foreground app, just like Google Assistant does.
 */
class KoelInteractionSession(context: Context) : VoiceInteractionSession(context) {

  override fun onShow(args: Bundle?, showFlags: Int) {
    super.onShow(args, showFlags)
    Log.d(TAG, "Session onShow flags=$showFlags")
    OverlayLatencyTracker.beginInvocation("assistant_session")

    val intent = Intent(context, OverlayActivity::class.java).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
      addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
      addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }

    try {
      startAssistantActivity(intent)
    } catch (t: Throwable) {
      Log.e(TAG, "startAssistantActivity failed, falling back to startActivity", t)
      context.startActivity(intent)
    }

    // Hide the session's own window. The overlay activity is now in charge.
    hide()
  }

  override fun onHide() {
    super.onHide()
    Log.d(TAG, "Session onHide")
  }

  companion object {
    private const val TAG = "KoelInteractionSession"
  }
}
