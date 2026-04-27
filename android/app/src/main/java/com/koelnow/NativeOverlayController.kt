package com.koelnow

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.Executors

enum class OverlayPhase {
  IDLE,
  LISTENING,
  THINKING,
  DONE,
  ERROR
}

data class OverlayUiState(
  val phase: OverlayPhase = OverlayPhase.IDLE,
  val sttState: SttEngineManager.State = SttEngineManager.State.UNLOADED,
  val finalLines: List<String> = emptyList(),
  val partial: String = "",
  val reply: String = "",
  val actions: List<AssistantAction> = emptyList(),
  val errorMessage: String = ""
)

class NativeOverlayController(
  context: Context,
  private val host: Host,
  private val grokClient: GrokClient = GrokClient()
) {

  interface Host {
    fun render(state: OverlayUiState)
    fun hasMicPermission(): Boolean
    fun requestMicPermission()
    fun dismissOverlay()
  }

  private val appContext = context.applicationContext
  private val mainHandler = Handler(Looper.getMainLooper())
  private val workExecutor = Executors.newSingleThreadExecutor()

  private var uiState = OverlayUiState()
  private var finalLines = mutableListOf<String>()
  private var pendingAutoStart = false
  private var heardSpeech = false
  private var isDetached = false
  private var firstPartialLogged = false
  private var waitingForFinalResult = false

  private val autoDismissRunnable = Runnable {
    host.dismissOverlay()
  }

  private val transcriberListener = SttEngineManager.Listener { update ->
    mainHandler.post {
      if (isDetached) return@post
      handleTranscriberUpdate(update)
    }
  }

  fun attach() {
    isDetached = false
    SttEngineManager.addListener(transcriberListener)
    syncTranscriberSnapshot()
  }

  fun detach() {
    isDetached = true
    clearTimers()
    SttEngineManager.removeListener(transcriberListener)
    workExecutor.shutdownNow()
  }

  fun startOverlaySession() {
    clearTimers()
    finalLines = mutableListOf()
    heardSpeech = false
    pendingAutoStart = true
    firstPartialLogged = false
    waitingForFinalResult = false
    uiState = OverlayUiState(
      phase = OverlayPhase.LISTENING,
      sttState = SttEngineManager.state
    )
    render()

    if (!host.hasMicPermission()) {
      host.requestMicPermission()
      return
    }

    SttEngineManager.onMicPermissionGranted()
    ensureListening()
  }

  fun onMicPermissionResult(granted: Boolean) {
    if (!granted) {
      pendingAutoStart = false
      SttEngineManager.markPermissionDenied()
      uiState = uiState.copy(
        phase = OverlayPhase.ERROR,
        sttState = SttEngineManager.State.NEEDS_PERMISSION,
        errorMessage = "Microphone access needed"
      )
      render()
      return
    }

    SttEngineManager.onMicPermissionGranted()
    ensureListening()
  }

  fun onMicButtonPressed() {
    when (uiState.phase) {
      OverlayPhase.LISTENING -> requestFinalResult()
      OverlayPhase.DONE -> host.dismissOverlay()
      OverlayPhase.IDLE, OverlayPhase.ERROR -> startOverlaySession()
      OverlayPhase.THINKING -> Unit
    }
  }

  private fun requestFinalResult() {
    clearTimers()
    waitingForFinalResult = true
    SttEngineManager.stop()
    mainHandler.postDelayed({
      if (!waitingForFinalResult || uiState.phase != OverlayPhase.LISTENING) return@postDelayed
      waitingForFinalResult = false
      val transcript = buildTranscript()
      if (transcript.isNotBlank()) {
        stopAndSend()
      } else {
        uiState = uiState.copy(
          phase = OverlayPhase.IDLE,
          partial = "",
          finalLines = emptyList()
        )
        render()
      }
    }, FINAL_RESULT_WAIT_MS)
  }

  private fun ensureListening() {
    when (SttEngineManager.state) {
      SttEngineManager.State.READY -> startTranscriberNow()
      SttEngineManager.State.LISTENING -> {
        SttEngineManager.stop()
        startTranscriberNow()
      }

      SttEngineManager.State.LOADING -> {
        // Wait for READY.
      }

      SttEngineManager.State.UNLOADED,
      SttEngineManager.State.ERROR -> SttEngineManager.ensureLoadedAsync(appContext)

      SttEngineManager.State.NEEDS_PERMISSION -> {
        if (host.hasMicPermission()) {
          SttEngineManager.onMicPermissionGranted()
          SttEngineManager.ensureLoadedAsync(appContext)
        } else {
          host.requestMicPermission()
        }
      }
    }
  }

  private fun startTranscriberNow() {
    if (!pendingAutoStart) return
    pendingAutoStart = false
    val started = SttEngineManager.start()
    if (!started) {
      pendingAutoStart = true
      SttEngineManager.ensureLoadedAsync(appContext)
    }
  }

  private fun stopAndSend() {
    waitingForFinalResult = false
    clearTimers()
    val transcript = buildTranscript().normalizeTranscript()
    if (transcript.isBlank()) {
      SttEngineManager.stop()
      uiState = uiState.copy(
        phase = OverlayPhase.IDLE,
        partial = "",
        finalLines = emptyList(),
        reply = "",
        actions = emptyList(),
        errorMessage = ""
      )
      render()
      return
    }

    uiState = uiState.copy(
      phase = OverlayPhase.THINKING,
      partial = "",
      finalLines = listOf(transcript),
      reply = "",
      actions = emptyList(),
      errorMessage = ""
    )
    finalLines = mutableListOf(transcript)
    render()

    SttEngineManager.stop()
    OverlayLatencyTracker.mark("grok_request_start")

    workExecutor.execute {
      try {
        val result = grokClient.processTranscript(transcript) { call ->
          ClockActions.execute(appContext, call.name, call.args)
        }
        OverlayLatencyTracker.mark("grok_response_received")
        mainHandler.post {
          if (isDetached) return@post
          uiState = uiState.copy(
            phase = OverlayPhase.DONE,
            reply = result.reply.ifBlank { fallbackReply(result.actions) },
            actions = result.actions,
            errorMessage = ""
          )
          render()
          mainHandler.removeCallbacks(autoDismissRunnable)
          mainHandler.postDelayed(autoDismissRunnable, AUTO_DISMISS_MS)
        }
      } catch (t: Throwable) {
        mainHandler.post {
          if (isDetached) return@post
          uiState = uiState.copy(
            phase = OverlayPhase.ERROR,
            errorMessage = t.message ?: "Something went wrong"
          )
          render()
        }
      }
    }
  }

  private fun handleTranscriberUpdate(update: SttEngineManager.Update) {
    when (update) {
      is SttEngineManager.Update.Partial -> {
        if (uiState.phase != OverlayPhase.LISTENING) return
        val cleaned = update.text.normalizeTranscript()
        uiState = uiState.copy(partial = cleaned)
        render()
        if (cleaned.isNotEmpty()) {
          heardSpeech = true
          if (!firstPartialLogged) {
            firstPartialLogged = true
            OverlayLatencyTracker.mark("first_partial_transcript")
          }
        }
      }

      is SttEngineManager.Update.LineCompleted -> {
        if (uiState.phase != OverlayPhase.LISTENING) return
        val cleaned = update.text.normalizeTranscript()
        if (cleaned.isNotEmpty()) {
          heardSpeech = true
          finalLines = ArrayList(finalLines).apply { add(cleaned) }
        }
        uiState = uiState.copy(
          finalLines = finalLines.toList(),
          partial = ""
        )
        render()
        stopAndSend()
      }

      is SttEngineManager.Update.StateChanged -> {
        uiState = uiState.copy(sttState = update.state)
        when (update.state) {
          SttEngineManager.State.READY -> {
            if (pendingAutoStart && host.hasMicPermission()) {
              startTranscriberNow()
            } else {
              render()
            }
          }

          SttEngineManager.State.LISTENING -> {
            OverlayLatencyTracker.mark("transcriber_listening")
            if (uiState.phase != OverlayPhase.THINKING && uiState.phase != OverlayPhase.DONE) {
              uiState = uiState.copy(phase = OverlayPhase.LISTENING)
            }
            render()
          }

          SttEngineManager.State.NEEDS_PERMISSION -> {
            uiState = uiState.copy(
              phase = OverlayPhase.ERROR,
              errorMessage = "Microphone access needed"
            )
            render()
          }

          SttEngineManager.State.ERROR -> {
            uiState = uiState.copy(
              phase = OverlayPhase.ERROR,
              errorMessage = if (uiState.errorMessage.isNotBlank()) uiState.errorMessage else "Android STT error"
            )
            render()
          }

          SttEngineManager.State.UNLOADED,
          SttEngineManager.State.LOADING -> render()
        }
      }

      is SttEngineManager.Update.Error -> {
        waitingForFinalResult = false
        uiState = uiState.copy(
          phase = OverlayPhase.ERROR,
          errorMessage = update.message
        )
        render()
      }
    }
  }

  private fun syncTranscriberSnapshot() {
    uiState = uiState.copy(
      sttState = SttEngineManager.state,
      partial = SttEngineManager.currentPartial
    )
    render()
  }

  private fun clearTimers() {
    mainHandler.removeCallbacks(autoDismissRunnable)
  }

  private fun buildTranscript(): String {
    val combined = buildList {
      addAll(finalLines)
      if (uiState.partial.isNotBlank()) add(uiState.partial)
    }
    return combined.joinToString(" ").normalizeTranscript()
  }

  private fun fallbackReply(actions: List<AssistantAction>): String {
    val first = actions.firstOrNull() ?: return "Done."
    if (!first.result.ok) return "Something went wrong."

    return when (first.name) {
      "set_alarm" -> "Alarm set for ${formatClockTime(first.args.optInt("hour"), first.args.optInt("minute"))}."
      "set_timer" -> "${formatDuration(first.args.optInt("seconds"))} timer started."
      "set_reminder" -> "Reminder set for ${formatClockTime(first.args.optInt("hour"), first.args.optInt("minute"))}."
      "open_clock_app" -> "Opened Clock to manage alarms."
      else -> "Done."
    }
  }

  private fun formatClockTime(hour: Int, minute: Int): String {
    val suffix = if (hour >= 12) "PM" else "AM"
    val hour12 = hour % 12
    val normalizedHour = if (hour12 == 0) 12 else hour12
    return "$normalizedHour:${minute.toString().padStart(2, '0')} $suffix"
  }

  private fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return "0s"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    val parts = mutableListOf<String>()
    if (h > 0) parts += "${h}h"
    if (m > 0) parts += "${m}m"
    if (s > 0) parts += "${s}s"
    return parts.joinToString(" ")
  }

  private fun render() {
    host.render(uiState)
  }

  private fun String.normalizeTranscript(): String =
    replace("\\s+".toRegex(), " ").trim()

  companion object {
    private const val FINAL_RESULT_WAIT_MS = 2_200L
    private const val AUTO_DISMISS_MS = 4_800L
  }
}
