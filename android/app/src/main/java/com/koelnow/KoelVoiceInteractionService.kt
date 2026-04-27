package com.koelnow

import android.service.voice.VoiceInteractionService

/**
 * Registers Koel Now as the system's digital assistant.
 *
 * The system binds to this service after the user picks Koel Now in
 * Settings -> Apps -> Default apps -> Digital assistant. Once bound, a
 * long-press on the side/power button (or whichever gesture the OEM maps
 * to "assistant") triggers a session via [KoelInteractionSessionService].
 */
class KoelVoiceInteractionService : VoiceInteractionService()
