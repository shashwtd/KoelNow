package com.koelnow

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Wrapper around Android's built-in SpeechRecognizer.
 *
 * This is online/offline depending on device services and user settings.
 * The overlay consumes these state transitions through [SttEngineManager].
 */
object AndroidSttManager {

  private const val TAG = "AndroidSttManager"

  enum class State { UNLOADED, LOADING, READY, LISTENING, ERROR, NEEDS_PERMISSION }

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

  @Volatile var currentPartial: String = ""
    private set

  private val listeners = CopyOnWriteArrayList<Listener>()
  private val mainHandler = Handler(Looper.getMainLooper())
  private val lock = Any()

  private var appContext: Context? = null
  private var recognizer: SpeechRecognizer? = null
  private var listening = false
  private var lastPartial = ""
  private var manualStop = false
  private var completedCurrentSession = false

  private val stopFallbackRunnable = Runnable {
    if (!listening || completedCurrentSession) return@Runnable
    listening = false
    completedCurrentSession = true
    val fallback = lastPartial.normalize()
    currentPartial = ""
    if (fallback.isNotBlank()) {
      emit(Update.LineCompleted(fallback))
    }
    if (state == State.LISTENING) setState(State.READY)
    manualStop = false
  }

  fun addListener(l: Listener) {
    listeners.add(l)
  }

  fun removeListener(l: Listener) {
    listeners.remove(l)
  }

  fun ensureLoaded(context: Context) {
    synchronized(lock) {
      val s = state
      if (recognizer != null && (s == State.READY || s == State.LISTENING || s == State.LOADING)) {
        return
      }
      val app = context.applicationContext
      appContext = app
      if (!SpeechRecognizer.isRecognitionAvailable(app)) {
        setState(State.ERROR)
        emit(Update.Error("Android speech recognition not available on this device"))
        return
      }
      setState(State.LOADING)
      mainHandler.post {
        try {
          recognizer?.destroy()
          recognizer = SpeechRecognizer.createSpeechRecognizer(app).apply {
            setRecognitionListener(createListener())
          }
          setState(State.READY)
        } catch (t: Throwable) {
          Log.e(TAG, "ensureLoaded failed", t)
          setState(State.ERROR)
          emit(Update.Error(t.message ?: "Failed to initialize Android STT"))
          recognizer = null
        }
      }
    }
  }

  fun ensureLoadedAsync(context: Context) {
    mainHandler.post { ensureLoaded(context) }
  }

  fun onMicPermissionGranted() {
    if (state == State.NEEDS_PERMISSION) {
      setState(State.READY)
    }
  }

  fun markPermissionDenied() {
    setState(State.NEEDS_PERMISSION)
  }

  fun start(): Boolean {
    val sr = recognizer
    if (sr == null) {
      val ctx = appContext ?: return false
      ensureLoaded(ctx)
      return false
    }
    mainHandler.post {
      try {
        manualStop = false
        listening = true
        completedCurrentSession = false
        currentPartial = ""
        lastPartial = ""
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
          putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
          putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
          putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 700L)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
          putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext?.packageName)
        }
        sr.startListening(intent)
        setState(State.LISTENING)
      } catch (t: Throwable) {
        Log.e(TAG, "start failed", t)
        setState(State.ERROR)
        emit(Update.Error(t.message ?: "Failed to start Android STT"))
      }
    }
    return true
  }

  fun stop() {
    val sr = recognizer ?: return
    mainHandler.post {
      try {
        manualStop = true
        if (listening) {
          sr.stopListening()
          mainHandler.removeCallbacks(stopFallbackRunnable)
          mainHandler.postDelayed(stopFallbackRunnable, STOP_FALLBACK_MS)
        } else {
          if (state == State.LISTENING) setState(State.READY)
        }
      } catch (_: Throwable) {
      }
    }
  }

  fun isListening(): Boolean = state == State.LISTENING

  private fun createListener(): RecognitionListener = object : RecognitionListener {
    override fun onReadyForSpeech(params: Bundle?) = Unit
    override fun onBeginningOfSpeech() = Unit
    override fun onRmsChanged(rmsdB: Float) = Unit
    override fun onBufferReceived(buffer: ByteArray?) = Unit

    override fun onEndOfSpeech() {
      // Wait for onResults/onError. Android's final transcript is usually
      // much better than partials, so do not end the overlay here.
    }

    override fun onError(error: Int) {
      mainHandler.removeCallbacks(stopFallbackRunnable)
      listening = false
      val fallback = lastPartial.normalize()
      if (!completedCurrentSession && fallback.isNotBlank()) {
        completedCurrentSession = true
        currentPartial = ""
        emit(Update.LineCompleted(fallback))
        if (state == State.LISTENING) setState(State.READY)
        manualStop = false
        return
      }

      val msg = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech detected"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Speech timeout"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
          setState(State.NEEDS_PERMISSION)
          "Microphone access needed"
        }
        else -> "Android STT error ($error)"
      }
      if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
        setState(State.ERROR)
      } else if (!manualStop && state != State.ERROR) {
        setState(State.READY)
      }
      if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
        emit(Update.Error(msg))
      }
      manualStop = false
    }

    override fun onResults(results: Bundle?) {
      mainHandler.removeCallbacks(stopFallbackRunnable)
      if (completedCurrentSession) return
      completedCurrentSession = true
      val text = results.bestResult().normalize()
      currentPartial = ""
      if (text.isNotBlank()) {
        emit(Update.LineCompleted(text))
      }
      listening = false
      if (state == State.LISTENING) setState(State.READY)
      manualStop = false
    }

    override fun onPartialResults(partialResults: Bundle?) {
      val text = partialResults.bestResult().normalize()
      if (text == lastPartial) return
      lastPartial = text
      currentPartial = text
      emit(Update.Partial(text))
    }

    override fun onEvent(eventType: Int, params: Bundle?) = Unit
  }

  private fun Bundle?.bestResult(): String {
    val list = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
    return list?.firstOrNull().orEmpty()
  }

  private fun String.normalize(): String = replace("\\s+".toRegex(), " ").trim()

  private fun setState(newState: State) {
    state = newState
    emit(Update.StateChanged(newState))
  }

  private fun emit(update: Update) {
    for (l in listeners) {
      try {
        l.onUpdate(update)
      } catch (_: Throwable) {
      }
    }
  }

  private const val STOP_FALLBACK_MS = 1_800L
}
