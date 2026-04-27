package com.koelnow

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.DeviceEventManagerModule

/**
 * Native module exposed to JS as `NativeModules.KoelBridge`.
 *
 * Methods:
 *   - dismissOverlay()             close the assistant overlay
 *   - isOverlay() -> Boolean       true if currently inside the overlay activity
 *   - startListening()             starts microphone transcription
 *   - stopListening()              stops microphone transcription
 *   - getTranscriberState() -> {state, partial}  current snapshot for first paint
 *
 * Events (subscribe via NativeEventEmitter):
 *   - onPartialTranscript    { text }
 *   - onLineCompleted        { text }
 *   - onTranscriberState     { state }    // UNLOADED | LOADING | READY | LISTENING | ERROR
 *   - onTranscriberError     { message }
 */
class KoelBridgeModule(reactContext: ReactApplicationContext) :
  ReactContextBaseJavaModule(reactContext) {

  private val transcriberListener = SttEngineManager.Listener { update ->
    when (update) {
      is SttEngineManager.Update.Partial ->
        emit("onPartialTranscript", Arguments.createMap().apply { putString("text", update.text) })

      is SttEngineManager.Update.LineCompleted ->
        emit("onLineCompleted", Arguments.createMap().apply { putString("text", update.text) })

      is SttEngineManager.Update.StateChanged ->
        emit("onTranscriberState", Arguments.createMap().apply { putString("state", update.state.name) })

      is SttEngineManager.Update.Error ->
        emit("onTranscriberError", Arguments.createMap().apply { putString("message", update.message) })
    }
  }

  init {
    SttEngineManager.addListener(transcriberListener)
  }

  override fun getName(): String = NAME

  override fun invalidate() {
    SttEngineManager.removeListener(transcriberListener)
    super.invalidate()
  }

  // --- Overlay lifecycle ---

  @ReactMethod
  fun dismissOverlay() {
    val activity = reactApplicationContext.currentActivity ?: return
    if (activity is OverlayActivity) {
      activity.runOnUiThread { activity.finish() }
    }
  }

  @ReactMethod
  fun isOverlay(promise: Promise) {
    promise.resolve(reactApplicationContext.currentActivity is OverlayActivity)
  }

  // --- Transcription ---

  @ReactMethod
  fun startListening(promise: Promise) {
    val activity = reactApplicationContext.currentActivity
    if (activity !is OverlayActivity) {
      promise.reject("E_NO_OVERLAY", "startListening can only be called from the overlay")
      return
    }
    activity.runOnUiThread {
      activity.autoStart()
      promise.resolve(true)
    }
  }

  @ReactMethod
  fun retryStart(promise: Promise) {
    val activity = reactApplicationContext.currentActivity
    if (activity !is OverlayActivity) {
      promise.reject("E_NO_OVERLAY", "retryStart can only be called from the overlay")
      return
    }
    activity.runOnUiThread {
      activity.autoStart()
      promise.resolve(true)
    }
  }

  @ReactMethod
  fun stopListening(promise: Promise) {
    SttEngineManager.stop()
    promise.resolve(null)
  }

  @ReactMethod
  fun getTranscriberState(promise: Promise) {
    val map = Arguments.createMap().apply {
      putString("state", SttEngineManager.state.name)
      putString("partial", SttEngineManager.currentPartial)
      putString("engine", "android")
    }
    promise.resolve(map)
  }

  @ReactMethod
  fun getSttEngine(promise: Promise) {
    promise.resolve("android")
  }

  @ReactMethod
  fun getAvailableSttEngines(promise: Promise) {
    val arr = Arguments.createArray()
    arr.pushString("android")
    promise.resolve(arr)
  }

  @ReactMethod
  fun setSttEngine(engine: String, promise: Promise) {
    if (engine.equals("android", ignoreCase = true)) {
      promise.resolve("android")
    } else {
      promise.reject("E_STT_ENGINE", "Only Android STT is supported in this build")
    }
  }

  // --- Clock features ---
  //
  // These all use the Android-standard AlarmClock intents so they show
  // up in whatever clock app the user has installed. EXTRA_SKIP_UI makes
  // them silent (no clock app appears) when supported.

  @ReactMethod
  fun setAlarm(
    hour: Int,
    minute: Int,
    label: String?,
    days: ReadableArray?,
    promise: Promise
  ) {
    val result = ClockActions.setAlarm(
      context = reactApplicationContext,
      hour = hour,
      minute = minute,
      label = label,
      days = days?.let { readableArray ->
        buildList {
          for (i in 0 until readableArray.size()) {
            val value = readableArray.getString(i)?.trim().orEmpty()
            if (value.isNotEmpty()) add(value)
          }
        }
      }
    )
    if (result.ok) {
      promise.resolve(true)
    } else {
      promise.reject("E_ALARM", result.error ?: "Failed to set alarm")
    }
  }

  @ReactMethod
  fun setTimer(seconds: Int, label: String?, promise: Promise) {
    val result = ClockActions.setTimer(reactApplicationContext, seconds, label)
    if (result.ok) {
      promise.resolve(true)
    } else {
      promise.reject("E_TIMER", result.error ?: "Failed to set timer")
    }
  }

  /**
   * Reminder = one-shot alarm with a labelled message. The user's clock
   * app handles the rest. We translate (year, month, day, hour, minute)
   * into the next-occurrence-of (hour, minute), since EXTRA_SET_ALARM
   * only takes hour+minute. If the requested date is more than 24h out,
   * the user will see the alarm earlier than intended on the same time -
   * for now we just clip to the next occurrence; full date scheduling
   * needs an in-app AlarmManager which we'll add later.
   */
  @ReactMethod
  fun setReminder(hour: Int, minute: Int, title: String, promise: Promise) {
    val result = ClockActions.setReminder(reactApplicationContext, hour, minute, title)
    if (result.ok) {
      promise.resolve(true)
    } else {
      promise.reject("E_REMINDER", result.error ?: "Failed to set reminder")
    }
  }

  @ReactMethod
  fun openClockApp(promise: Promise) {
    val result = ClockActions.openClockApp(reactApplicationContext)
    if (result.ok) {
      promise.resolve(true)
    } else {
      promise.reject("E_OPEN_CLOCK", result.error ?: "Failed to open clock")
    }
  }

  // Required for NativeEventEmitter to compile cleanly.
  @ReactMethod fun addListener(@Suppress("UNUSED_PARAMETER") eventName: String) {}
  @ReactMethod fun removeListeners(@Suppress("UNUSED_PARAMETER") count: Int) {}

  private fun emit(name: String, params: WritableMap) {
    reactApplicationContext
      .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
      .emit(name, params)
  }

  companion object {
    const val NAME = "KoelBridge"
  }
}
