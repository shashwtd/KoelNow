package com.koelnow

import ai.moonshine.voice.JNI
import ai.moonshine.voice.MicTranscriber
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.TranscriptEventListener
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Singleton wrapper around [MicTranscriber]. Keeps the loaded model
 * resident across overlay invocations so subsequent launches don't pay
 * the model-load cost again.
 *
 * Thread-safety: calls into MicTranscriber go on the caller's thread (we
 * call from the UI thread). Listeners are invoked from whatever thread
 * the library uses internally; the bridge module forwards them onto JS
 * via the React event emitter.
 */
object TranscriberManager {

  enum class State { UNLOADED, LOADING, READY, LISTENING, ERROR }

  /** Public listener type so other parts of the app can subscribe. */
  fun interface Listener {
    fun onUpdate(update: Update)
  }

  sealed class Update {
    data class Partial(val text: String) : Update()
    data class LineCompleted(val text: String) : Update()
    data class StateChanged(val state: State) : Update()
    data class Error(val message: String) : Update()
  }

  @Volatile var state: State = State.UNLOADED
    private set

  /** The most recent partial line of transcription. */
  @Volatile var currentPartial: String = ""
    private set

  private var transcriber: MicTranscriber? = null
  private val listeners = CopyOnWriteArrayList<Listener>()

  fun addListener(l: Listener) {
    listeners.add(l)
  }

  fun removeListener(l: Listener) {
    listeners.remove(l)
  }

  /**
   * Loads the Moonshine model from APK assets if not already loaded.
   * Idempotent; safe to call from every overlay invocation.
   *
   * @param activity the host activity. Required by Moonshine to register
   *                 lifecycle / permission callbacks. ReactActivity is an
   *                 AppCompatActivity, so passing the OverlayActivity
   *                 works.
   */
  fun ensureLoaded(activity: AppCompatActivity) {
    if (transcriber != null && state != State.UNLOADED && state != State.ERROR) {
      return
    }

    setState(State.LOADING)
    try {
      val t = MicTranscriber()
      t.addListener { event ->
        event.accept(object : TranscriptEventListener {
          override fun onLineTextChanged(e: TranscriptEvent.LineTextChanged) {
            val text = e.line.text ?: ""
            currentPartial = text
            emit(Update.Partial(text))
          }

          override fun onLineCompleted(e: TranscriptEvent.LineCompleted) {
            val text = e.line.text ?: ""
            currentPartial = ""
            emit(Update.LineCompleted(text))
          }
        })
      }
      t.loadFromAssets(activity, "base-en", JNI.MOONSHINE_MODEL_ARCH_BASE)
      transcriber = t
      setState(State.READY)
    } catch (t: Throwable) {
      setState(State.ERROR)
      emit(Update.Error(t.message ?: "Unknown error loading transcriber"))
      transcriber = null
    }
  }

  fun onMicPermissionGranted() {
    transcriber?.onMicPermissionGranted()
  }

  fun start(): Boolean {
    val t = transcriber ?: return false
    return try {
      t.start()
      setState(State.LISTENING)
      true
    } catch (e: Throwable) {
      setState(State.ERROR)
      emit(Update.Error(e.message ?: "Failed to start transcriber"))
      false
    }
  }

  fun stop() {
    val t = transcriber ?: return
    try {
      t.stop()
    } catch (_: Throwable) {
      // best-effort
    }
    if (state == State.LISTENING) setState(State.READY)
  }

  fun isListening(): Boolean = state == State.LISTENING

  private fun setState(newState: State) {
    state = newState
    emit(Update.StateChanged(newState))
  }

  private fun emit(update: Update) {
    for (l in listeners) {
      try {
        l.onUpdate(update)
      } catch (_: Throwable) {
        // never let a listener crash the manager
      }
    }
  }
}
