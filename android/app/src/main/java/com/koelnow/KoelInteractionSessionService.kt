package com.koelnow

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * Factory that creates a [KoelInteractionSession] every time the user
 * invokes the assistant. The session is short-lived: it exists for the
 * duration of one assistant invocation.
 */
class KoelInteractionSessionService : VoiceInteractionSessionService() {

  override fun onNewSession(args: Bundle?): VoiceInteractionSession {
    return KoelInteractionSession(this)
  }
}
