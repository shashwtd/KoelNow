package com.koelnow

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

object SttEngineManager {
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

  @Volatile
  var state: State = State.UNLOADED
    private set

  @Volatile
  var currentPartial: String = ""
    private set

  private val listeners = CopyOnWriteArrayList<Listener>()
  private var appContext: Context? = null

  private val androidListener = AndroidSttManager.Listener { update ->
    when (update) {
      is AndroidSttManager.Update.Partial -> {
        currentPartial = update.text
        emit(Update.Partial(update.text))
      }
      is AndroidSttManager.Update.LineCompleted -> {
        currentPartial = ""
        emit(Update.LineCompleted(update.text))
      }
      is AndroidSttManager.Update.StateChanged -> {
        state = mapAndroidState(update.state)
        emit(Update.StateChanged(state))
      }
      is AndroidSttManager.Update.Error -> emit(Update.Error(update.message))
    }
  }

  fun install(context: Context) {
    val app = context.applicationContext
    appContext = app
    AndroidSttManager.addListener(androidListener)
    syncSnapshot()
  }

  fun addListener(l: Listener) {
    listeners.add(l)
  }

  fun removeListener(l: Listener) {
    listeners.remove(l)
  }

  fun ensureLoaded(context: Context) {
    appContext = context.applicationContext
    AndroidSttManager.ensureLoaded(context)
    syncSnapshot()
  }

  fun ensureLoadedAsync(context: Context) {
    appContext = context.applicationContext
    AndroidSttManager.ensureLoadedAsync(context)
    syncSnapshot()
  }

  fun onMicPermissionGranted() {
    AndroidSttManager.onMicPermissionGranted()
    syncSnapshot()
  }

  fun markPermissionDenied() {
    AndroidSttManager.markPermissionDenied()
    syncSnapshot()
  }

  fun start(): Boolean {
    val started = AndroidSttManager.start()
    syncSnapshot()
    return started
  }

  fun stop() {
    AndroidSttManager.stop()
    syncSnapshot()
  }

  fun isListening(): Boolean = state == State.LISTENING

  private fun syncSnapshot() {
    state = mapAndroidState(AndroidSttManager.state)
    currentPartial = AndroidSttManager.currentPartial
    emit(Update.StateChanged(state))
  }

  private fun mapAndroidState(state: AndroidSttManager.State): State = when (state) {
    AndroidSttManager.State.UNLOADED -> State.UNLOADED
    AndroidSttManager.State.LOADING -> State.LOADING
    AndroidSttManager.State.READY -> State.READY
    AndroidSttManager.State.LISTENING -> State.LISTENING
    AndroidSttManager.State.ERROR -> State.ERROR
    AndroidSttManager.State.NEEDS_PERMISSION -> State.NEEDS_PERMISSION
  }

  private fun emit(update: Update) {
    for (l in listeners) {
      try {
        l.onUpdate(update)
      } catch (_: Throwable) {
      }
    }
  }
}
