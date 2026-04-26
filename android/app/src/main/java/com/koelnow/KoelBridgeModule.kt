package com.koelnow

import android.content.Intent
import android.provider.AlarmClock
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

  private val transcriberListener = TranscriberManager.Listener { update ->
    when (update) {
      is TranscriberManager.Update.Partial ->
        emit("onPartialTranscript", Arguments.createMap().apply { putString("text", update.text) })

      is TranscriberManager.Update.LineCompleted ->
        emit("onLineCompleted", Arguments.createMap().apply { putString("text", update.text) })

      is TranscriberManager.Update.StateChanged ->
        emit("onTranscriberState", Arguments.createMap().apply { putString("state", update.state.name) })

      is TranscriberManager.Update.Error ->
        emit("onTranscriberError", Arguments.createMap().apply { putString("message", update.message) })
    }
  }

  init {
    TranscriberManager.addListener(transcriberListener)
  }

  override fun getName(): String = NAME

  override fun invalidate() {
    TranscriberManager.removeListener(transcriberListener)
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
    TranscriberManager.stop()
    promise.resolve(null)
  }

  @ReactMethod
  fun getTranscriberState(promise: Promise) {
    val map = Arguments.createMap().apply {
      putString("state", TranscriberManager.state.name)
      putString("partial", TranscriberManager.currentPartial)
    }
    promise.resolve(map)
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
    try {
      val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(AlarmClock.EXTRA_HOUR, hour)
        putExtra(AlarmClock.EXTRA_MINUTES, minute)
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
        if (days != null && days.size() > 0) {
          val mapped = ArrayList<Int>(days.size())
          for (i in 0 until days.size()) {
            mapToCalendarDay(days.getString(i))?.let { mapped.add(it) }
          }
          if (mapped.isNotEmpty()) {
            putExtra(AlarmClock.EXTRA_DAYS, mapped)
          }
        }
      }
      reactApplicationContext.startActivity(intent)
      promise.resolve(true)
    } catch (e: Throwable) {
      promise.reject("E_ALARM", e.message ?: "Failed to set alarm", e)
    }
  }

  @ReactMethod
  fun setTimer(seconds: Int, label: String?, promise: Promise) {
    try {
      val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
      }
      reactApplicationContext.startActivity(intent)
      promise.resolve(true)
    } catch (e: Throwable) {
      promise.reject("E_TIMER", e.message ?: "Failed to set timer", e)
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
    try {
      val label = if (title.isNotBlank()) "Reminder: $title" else "Reminder"
      val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(AlarmClock.EXTRA_HOUR, hour)
        putExtra(AlarmClock.EXTRA_MINUTES, minute)
        putExtra(AlarmClock.EXTRA_MESSAGE, label)
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
      }
      reactApplicationContext.startActivity(intent)
      promise.resolve(true)
    } catch (e: Throwable) {
      promise.reject("E_REMINDER", e.message ?: "Failed to set reminder", e)
    }
  }

  @ReactMethod
  fun openClockApp(promise: Promise) {
    try {
      val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      reactApplicationContext.startActivity(intent)
      promise.resolve(true)
    } catch (e: Throwable) {
      promise.reject("E_OPEN_CLOCK", e.message ?: "Failed to open clock", e)
    }
  }

  private fun mapToCalendarDay(s: String?): Int? = when (s?.trim()?.uppercase()) {
    "SUN", "SUNDAY" -> java.util.Calendar.SUNDAY
    "MON", "MONDAY" -> java.util.Calendar.MONDAY
    "TUE", "TUESDAY" -> java.util.Calendar.TUESDAY
    "WED", "WEDNESDAY" -> java.util.Calendar.WEDNESDAY
    "THU", "THURSDAY" -> java.util.Calendar.THURSDAY
    "FRI", "FRIDAY" -> java.util.Calendar.FRIDAY
    "SAT", "SATURDAY" -> java.util.Calendar.SATURDAY
    else -> null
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
