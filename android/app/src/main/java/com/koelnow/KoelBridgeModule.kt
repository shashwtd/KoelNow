package com.koelnow

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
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
      val ok = activity.startListeningInternal()
      promise.resolve(ok)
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
