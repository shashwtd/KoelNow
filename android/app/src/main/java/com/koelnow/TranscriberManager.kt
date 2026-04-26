package com.koelnow

import ai.moonshine.voice.JNI
import ai.moonshine.voice.MicTranscriber
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.TranscriptEventListener
import android.content.Context
import android.util.Log
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Singleton wrapper around [MicTranscriber]. Keeps the loaded ONNX model
 * resident across overlay invocations so subsequent launches don't pay
 * the model-load cost again, but explicitly tears down the microphone
 * AudioRecord every time we stop so the privacy indicator only shows
 * while the overlay is actively listening.
 *
 * The Moonshine library's public API only exposes start()/stop() that
 * toggle a boolean; the actual mic capture thread is started once and
 * runs until process death. To get clean lifecycle behaviour we drive
 * the private internals via reflection:
 *
 *   - private void MicTranscriber.startProcessing()
 *       spawns a MicCaptureProcessor thread (opens AudioRecord) and an
 *       audio-processing thread.
 *   - private MicCaptureProcessor MicTranscriber.micCaptureProcessor
 *       used as the Thread target so we can find & interrupt it.
 *   - private boolean MicTranscriber.isMicCaptureLoopStarted
 *       guards startMicCaptureLoop; we reset it after teardown.
 *
 * On the audio side, MicCaptureProcessor.run() correctly responds to
 * Thread.interrupt(): once the blocking AudioRecord.read() returns
 * (within ~16ms), it falls out of the loop and calls audioRecord.stop()
 * + audioRecord.release(), which is what makes the system mic indicator
 * disappear.
 *
 * We deliberately never call MicTranscriber.onMicPermissionGranted()
 * (which would auto-fire an internal CompletableFuture chain that calls
 * startProcessing the moment the model is loaded, racing with our
 * controlled lifecycle). The OS-level RECORD_AUDIO grant is sufficient
 * for the AudioRecord constructor to succeed.
 */
object TranscriberManager {

  private const val TAG = "TranscriberManager"
  private const val MIC_LOOP_INNER_CLASS = "ai.moonshine.voice.MicTranscriber\$1"
  private const val MODEL_ASSET_DIR = "medium-streaming-en"
  private const val MODEL_ARCH = JNI.MOONSHINE_MODEL_ARCH_MEDIUM_STREAMING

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

  private var transcriber: MicTranscriber? = null
  private val listeners = CopyOnWriteArrayList<Listener>()
  private val lock = Any()

  // Cached reflection handles. Looked up once on first load.
  private var startProcessingMethod: Method? = null
  private var micCaptureProcessorField: Field? = null
  private var isMicCaptureLoopStartedField: Field? = null
  private var threadTargetField: Field? = null
  private val loadExecutor = Executors.newSingleThreadExecutor()

  fun addListener(l: Listener) {
    listeners.add(l)
  }

  fun removeListener(l: Listener) {
    listeners.remove(l)
  }

  /**
   * Loads the Moonshine model from APK assets if not already loaded.
   * Idempotent and synchronous: callers should expect a brief block on
   * first call (model file IO + ONNX init).
   */
  fun ensureLoaded(context: Context) {
    synchronized(lock) {
      val s = state
      if (transcriber != null && (s == State.READY || s == State.LISTENING || s == State.LOADING)) {
        Log.d(TAG, "ensureLoaded: already in state $s, skipping")
        return
      }

      Log.d(TAG, "ensureLoaded: starting model load")
      OverlayLatencyTracker.mark("model_load_begin")
      setState(State.LOADING)
      try {
        val t = MicTranscriber()
        t.addListener { event ->
          event.accept(object : TranscriptEventListener() {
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
        val modelDir = mirrorModelAssetsToFiles(context)
        t.loadFromFiles(modelDir.absolutePath, MODEL_ARCH)
        cacheReflection()
        transcriber = t
        Log.d(TAG, "ensureLoaded: model loaded")
        OverlayLatencyTracker.mark("model_load_ready")
        setState(State.READY)
      } catch (err: Throwable) {
        Log.e(TAG, "ensureLoaded: failed", err)
        setState(State.ERROR)
        emit(Update.Error(err.message ?: "Unknown error loading transcriber"))
        transcriber = null
      }
    }
  }

  fun ensureLoadedAsync(context: Context) {
    val appContext = context.applicationContext
    val s = state
    if (transcriber != null && (s == State.READY || s == State.LISTENING || s == State.LOADING)) {
      Log.d(TAG, "ensureLoadedAsync: already in state $s, skipping")
      return
    }

    loadExecutor.execute {
      ensureLoaded(appContext)
    }
  }

  /**
   * Called when the OS-level RECORD_AUDIO permission has been granted.
   * We do NOT forward to MicTranscriber.onMicPermissionGranted() on
   * purpose - see the class kdoc.
   */
  fun onMicPermissionGranted() {
    Log.d(TAG, "onMicPermissionGranted (OS-level)")
    if (state == State.NEEDS_PERMISSION) setState(State.READY)
  }

  fun markPermissionDenied() {
    Log.d(TAG, "markPermissionDenied")
    setState(State.NEEDS_PERMISSION)
  }

  fun start(): Boolean {
    synchronized(lock) {
      val t = transcriber
      if (t == null) {
        Log.w(TAG, "start: transcriber is null")
        return false
      }
      return try {
        Log.d(TAG, "start: ensuring mic capture loops are running")
        ensureMicCaptureLoopsRunning(t)
        Log.d(TAG, "start: calling MicTranscriber.start()")
        t.start()
        setState(State.LISTENING)
        true
      } catch (e: Throwable) {
        Log.e(TAG, "start: failed", e)
        setState(State.ERROR)
        emit(Update.Error(e.message ?: "Failed to start transcriber"))
        false
      }
    }
  }

  fun stop() {
    synchronized(lock) {
      val t = transcriber ?: return
      try {
        Log.d(TAG, "stop: MicTranscriber.stop()")
        t.stop()
      } catch (_: Throwable) {
        // best-effort
      }
      // Aggressively tear down the mic capture so the system mic
      // indicator turns off and the AudioRecord is released.
      teardownMicCaptureLoops(t)
      if (state == State.LISTENING) setState(State.READY)
    }
  }

  fun isListening(): Boolean = state == State.LISTENING

  // ---------------------------------------------------------------------
  // Reflection plumbing
  // ---------------------------------------------------------------------

  private fun cacheReflection() {
    if (startProcessingMethod != null) return
    try {
      val cls = MicTranscriber::class.java
      startProcessingMethod = cls.getDeclaredMethod("startProcessing").apply { isAccessible = true }
      micCaptureProcessorField = cls.getDeclaredField("micCaptureProcessor").apply { isAccessible = true }
      isMicCaptureLoopStartedField = cls.getDeclaredField("isMicCaptureLoopStarted").apply { isAccessible = true }
      threadTargetField = Thread::class.java.getDeclaredField("target").apply { isAccessible = true }
      Log.d(TAG, "cacheReflection: ok")
    } catch (e: Throwable) {
      Log.e(TAG, "cacheReflection: failed - mic teardown will be best-effort", e)
    }
  }

  private fun ensureMicCaptureLoopsRunning(t: MicTranscriber) {
    val flagField = isMicCaptureLoopStartedField
    val startMethod = startProcessingMethod
    if (flagField == null || startMethod == null) {
      Log.w(TAG, "ensureMicCaptureLoopsRunning: reflection unavailable, skipping")
      return
    }
    val started = try { flagField.getBoolean(t) } catch (_: Throwable) { false }
    if (started) {
      Log.d(TAG, "ensureMicCaptureLoopsRunning: already started, skipping")
      return
    }
    try {
      startMethod.invoke(t)
      Log.d(TAG, "ensureMicCaptureLoopsRunning: invoked startProcessing()")
    } catch (e: Throwable) {
      Log.e(TAG, "ensureMicCaptureLoopsRunning: startProcessing() failed", e)
    }
  }

  private fun teardownMicCaptureLoops(t: MicTranscriber) {
    val targetField = threadTargetField
    val procField = micCaptureProcessorField
    val flagField = isMicCaptureLoopStartedField
    if (targetField == null || procField == null || flagField == null) {
      Log.w(TAG, "teardownMicCaptureLoops: reflection unavailable, mic may stay live")
      return
    }

    val processor = try { procField.get(t) } catch (_: Throwable) { null }
    val allThreads = Thread.getAllStackTraces().keys

    var interrupted = 0
    for (thread in allThreads) {
      val target = try { targetField.get(thread) } catch (_: Throwable) { null } ?: continue

      val isMicCapture = processor != null && target === processor
      val isAudioProcessing = target.javaClass.name == MIC_LOOP_INNER_CLASS &&
        outerInstance(target) === t

      if (isMicCapture || isAudioProcessing) {
        try {
          Log.d(TAG, "teardownMicCaptureLoops: interrupting ${thread.name} (capture=$isMicCapture, processing=$isAudioProcessing)")
          thread.interrupt()
          interrupted++
        } catch (_: Throwable) {
          // ignore
        }
      }
    }
    Log.d(TAG, "teardownMicCaptureLoops: interrupted $interrupted thread(s)")

    // Reset the guard flag and clear the captured processor reference so
    // the next start() can spin up a fresh AudioRecord cleanly.
    try { flagField.setBoolean(t, false) } catch (_: Throwable) {}
    try { procField.set(t, null) } catch (_: Throwable) {}
  }

  private fun outerInstance(target: Any): Any? = try {
    val f = target.javaClass.getDeclaredField("this\$0")
    f.isAccessible = true
    f.get(target)
  } catch (_: Throwable) {
    null
  }

  private fun mirrorModelAssetsToFiles(context: Context): File {
    val assetNames = context.assets.list(MODEL_ASSET_DIR)
      ?: throw IllegalStateException("Moonshine assets missing: $MODEL_ASSET_DIR")

    if (assetNames.isEmpty()) {
      throw IllegalStateException("Moonshine asset directory is empty: $MODEL_ASSET_DIR")
    }

    val outDir = File(context.filesDir, "moonshine-models/$MODEL_ASSET_DIR")
    if (!outDir.exists() && !outDir.mkdirs()) {
      throw IllegalStateException("Failed to create model cache dir: ${outDir.absolutePath}")
    }

    val alreadyCopied = assetNames.all { name ->
      val f = File(outDir, name)
      f.isFile && f.length() > 0L
    }
    if (alreadyCopied) {
      Log.d(TAG, "mirrorModelAssetsToFiles: using cached model at ${outDir.absolutePath}")
      return outDir
    }

    Log.d(TAG, "mirrorModelAssetsToFiles: copying $MODEL_ASSET_DIR assets to ${outDir.absolutePath}")
    for (name in assetNames) {
      context.assets.open("$MODEL_ASSET_DIR/$name").use { input ->
        File(outDir, name).outputStream().use { output ->
          input.copyTo(output)
        }
      }
    }
    return outDir
  }

  // ---------------------------------------------------------------------
  // Listener fan-out
  // ---------------------------------------------------------------------

  private fun setState(newState: State) {
    state = newState
    Log.d(TAG, "state -> $newState")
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
}
