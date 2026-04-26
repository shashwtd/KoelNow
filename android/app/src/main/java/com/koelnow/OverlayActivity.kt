package com.koelnow

import android.Manifest
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Translucent native activity that hosts the assistant overlay UI.
 *
 * The hot path stays inside Android/Kotlin: render the card immediately,
 * subscribe directly to Moonshine updates, and only use React Native for the
 * normal launcher app.
 */
class OverlayActivity : AppCompatActivity(), NativeOverlayController.Host {

  private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
  private lateinit var controller: NativeOverlayController

  private lateinit var overlayRoot: View
  private lateinit var backdropView: View
  private lateinit var cardView: View
  private lateinit var mainText: TextView
  private lateinit var actionList: LinearLayout
  private lateinit var statusPill: View
  private lateinit var statusDot: View
  private lateinit var statusText: TextView
  private lateinit var micButton: FrameLayout
  private lateinit var pulseRing: View
  private lateinit var thinkingSpinner: ProgressBar
  private lateinit var micDot: View
  private lateinit var stopSquare: View
  private lateinit var checkMark: TextView

  private var pulseAnimator: AnimatorSet? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    Log.d(TAG, "onCreate")
    OverlayLatencyTracker.mark("overlay_activity_onCreate")
    configureWindow()

    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_overlay)

    bindViews()
    styleViews()
    installFirstDrawMarker()

    controller = NativeOverlayController(this, this)
    controller.attach()

    micPermissionLauncher = registerForActivityResult(
      ActivityResultContracts.RequestPermission()
    ) { granted ->
      Log.d(TAG, "Mic permission result: granted=$granted")
      controller.onMicPermissionResult(granted)
    }

    backdropView.setOnClickListener { finish() }
    cardView.setOnClickListener { /* absorb backdrop taps */ }
    micButton.setOnClickListener { controller.onMicButtonPressed() }

    onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
      override fun handleOnBackPressed() {
        finish()
      }
    })

    TranscriberManager.ensureLoadedAsync(applicationContext)
    autoStart()
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    autoStart()
  }

  override fun onStop() {
    super.onStop()
    if (isFinishing) return
    Log.d(TAG, "onStop: releasing mic (overlay no longer visible)")
    TranscriberManager.stop()
  }

  override fun onDestroy() {
    Log.d(TAG, "onDestroy")
    pulseAnimator?.cancel()
    controller.detach()
    TranscriberManager.stop()
    super.onDestroy()
  }

  override fun finish() {
    TranscriberManager.stop()
    super.finish()
    @Suppress("DEPRECATION")
    overridePendingTransition(0, R.anim.slide_down)
  }

  /**
   * Kicks off transcription. Called automatically on overlay open and can
   * still be called from the RN bridge if needed.
   */
  fun autoStart() {
    Log.d(TAG, "autoStart, hasMic=${hasMicPermission()}")
    OverlayLatencyTracker.mark("overlay_autoStart")
    controller.startOverlaySession()
  }

  override fun hasMicPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
      PackageManager.PERMISSION_GRANTED

  override fun requestMicPermission() {
    try {
      micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    } catch (t: Throwable) {
      Log.e(TAG, "Permission launcher failed", t)
      controller.onMicPermissionResult(false)
    }
  }

  override fun dismissOverlay() {
    finish()
  }

  override fun render(state: OverlayUiState) {
    renderMainContent(state)
    renderActions(state.actions)
    renderStatus(state)
    renderMicButton(state.phase)
  }

  private fun bindViews() {
    overlayRoot = findViewById(R.id.overlayRoot)
    backdropView = findViewById(R.id.backdropView)
    cardView = findViewById(R.id.cardView)
    mainText = findViewById(R.id.mainText)
    actionList = findViewById(R.id.actionList)
    statusPill = findViewById(R.id.statusPill)
    statusDot = findViewById(R.id.statusDot)
    statusText = findViewById(R.id.statusText)
    micButton = findViewById(R.id.micButton)
    pulseRing = findViewById(R.id.pulseRing)
    thinkingSpinner = findViewById(R.id.thinkingSpinner)
    micDot = findViewById(R.id.micDot)
    stopSquare = findViewById(R.id.stopSquare)
    checkMark = findViewById(R.id.checkMark)
  }

  private fun styleViews() {
    cardView.background = roundedRect(
      fillColor = Color.BLACK,
      radiusDp = 28f,
      strokeWidthDp = 1f,
      strokeColor = Color.argb((255 * 0.22f).toInt(), 255, 255, 255)
    )
    cardView.elevation = dp(24f)

    statusPill.background = roundedRect(
      fillColor = Color.argb((255 * 0.06f).toInt(), 255, 255, 255),
      radiusDp = 999f
    )
    statusDot.background = oval(Color.argb((255 * 0.4f).toInt(), 255, 255, 255))
    micDot.background = oval(Color.argb((255 * 0.85f).toInt(), 255, 255, 255))
    stopSquare.background = roundedRect(
      fillColor = Color.BLACK,
      radiusDp = 3f
    )
    pulseRing.background = oval(
      fillColor = Color.TRANSPARENT,
      strokeWidthDp = 1.5f,
      strokeColor = Color.parseColor("#3DDC84")
    )
  }

  private fun installFirstDrawMarker() {
    val listener = object : ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (overlayRoot.viewTreeObserver.isAlive) {
          overlayRoot.viewTreeObserver.removeOnPreDrawListener(this)
        }
        OverlayLatencyTracker.mark("overlay_first_frame")
        return true
      }
    }
    overlayRoot.viewTreeObserver.addOnPreDrawListener(listener)
  }

  private fun renderMainContent(state: OverlayUiState) {
    actionList.visibility = View.GONE

    when {
      state.phase == OverlayPhase.DONE && state.reply.isNotBlank() -> {
        mainText.textSize = 22f
        mainText.setTextColor(Color.WHITE)
        mainText.text = state.reply
      }

      state.phase == OverlayPhase.ERROR -> {
        mainText.textSize = 18f
        mainText.text = SpannableStringBuilder().apply {
          val first = state.errorMessage.ifBlank { "Something went wrong." }
          append(first)
          val hintStart = length
          append("\nTap mic to try again.")
          setSpan(
            ForegroundColorSpan(Color.parseColor("#FF6B6B")),
            0,
            hintStart,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
          )
          setSpan(
            ForegroundColorSpan(Color.argb((255 * 0.55f).toInt(), 255, 255, 255)),
            hintStart,
            length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
          )
        }
      }

      state.finalLines.isNotEmpty() || state.partial.isNotBlank() -> {
        mainText.textSize = 22f
        mainText.text = SpannableStringBuilder().apply {
          var cursor = 0
          state.finalLines.forEach { line ->
            val chunk = "$line "
            append(chunk)
            setSpan(
              ForegroundColorSpan(Color.WHITE),
              cursor,
              cursor + chunk.length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            cursor += chunk.length
          }
          if (state.partial.isNotBlank()) {
            append(state.partial)
            setSpan(
              ForegroundColorSpan(Color.argb((255 * 0.55f).toInt(), 255, 255, 255)),
              cursor,
              length,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
          }
        }
      }

      else -> {
        val placeholder = when {
          state.phase == OverlayPhase.THINKING -> "Thinking..."
          state.sttState == TranscriberManager.State.UNLOADED ||
            state.sttState == TranscriberManager.State.LOADING -> "Loading Moonshine..."
          state.phase == OverlayPhase.LISTENING -> "Go ahead, I'm listening..."
          else -> "Tap the mic to talk."
        }
        mainText.textSize = 18f
        mainText.setTextColor(Color.argb((255 * 0.55f).toInt(), 255, 255, 255))
        mainText.text = placeholder
      }
    }
  }

  private fun renderActions(actions: List<AssistantAction>) {
    actionList.removeAllViews()
    if (actions.isEmpty()) {
      actionList.visibility = View.GONE
      return
    }

    actionList.visibility = View.VISIBLE
    actions.forEach { action ->
      val line = TextView(this).apply {
        setTextColor(Color.argb((255 * 0.7f).toInt(), 255, 255, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        text = formatAction(action)
      }
      actionList.addView(line)
    }
  }

  private fun renderStatus(state: OverlayUiState) {
    statusText.text = when {
      state.phase == OverlayPhase.THINKING -> "THINKING"
      state.phase == OverlayPhase.DONE -> "DONE"
      state.phase == OverlayPhase.ERROR -> "ERROR"
      state.phase == OverlayPhase.LISTENING -> "LISTENING"
      state.sttState == TranscriberManager.State.LOADING ||
        state.sttState == TranscriberManager.State.UNLOADED -> "MOONSHINE"
      else -> "READY"
    }

    val dotColor = when (state.phase) {
      OverlayPhase.LISTENING, OverlayPhase.DONE -> Color.parseColor("#3DDC84")
      OverlayPhase.ERROR -> Color.parseColor("#FF6B6B")
      else -> Color.argb((255 * 0.4f).toInt(), 255, 255, 255)
    }
    statusDot.background = oval(dotColor)
  }

  private fun renderMicButton(phase: OverlayPhase) {
    val fillColor = when (phase) {
      OverlayPhase.LISTENING -> Color.parseColor("#3DDC84")
      OverlayPhase.DONE -> Color.argb((255 * 0.18f).toInt(), 61, 220, 132)
      else -> Color.argb((255 * 0.10f).toInt(), 255, 255, 255)
    }
    val strokeColor = when (phase) {
      OverlayPhase.LISTENING, OverlayPhase.DONE -> Color.parseColor("#3DDC84")
      else -> Color.argb((255 * 0.18f).toInt(), 255, 255, 255)
    }

    micButton.background = oval(
      fillColor = fillColor,
      strokeWidthDp = 1f,
      strokeColor = strokeColor
    )

    thinkingSpinner.visibility = if (phase == OverlayPhase.THINKING) View.VISIBLE else View.GONE
    micDot.visibility = if (phase == OverlayPhase.IDLE || phase == OverlayPhase.ERROR) View.VISIBLE else View.GONE
    stopSquare.visibility = if (phase == OverlayPhase.LISTENING) View.VISIBLE else View.GONE
    checkMark.visibility = if (phase == OverlayPhase.DONE) View.VISIBLE else View.GONE
    micButton.isEnabled = phase != OverlayPhase.THINKING
    micButton.alpha = if (phase == OverlayPhase.THINKING) 0.85f else 1f

    if (phase == OverlayPhase.LISTENING) {
      startPulse()
    } else {
      stopPulse()
    }
  }

  private fun startPulse() {
    if (pulseAnimator?.isRunning == true) return
    pulseRing.visibility = View.VISIBLE
    pulseRing.alpha = 0.55f
    pulseRing.scaleX = 1f
    pulseRing.scaleY = 1f

    val scaleX = ObjectAnimator.ofFloat(pulseRing, View.SCALE_X, 1f, 2.6f)
    val scaleY = ObjectAnimator.ofFloat(pulseRing, View.SCALE_Y, 1f, 2.6f)
    val alpha = ObjectAnimator.ofFloat(pulseRing, View.ALPHA, 0.55f, 0f)

    pulseAnimator = AnimatorSet().apply {
      listOf(scaleX, scaleY, alpha).forEach { animator ->
        animator.duration = 1_400L
        animator.repeatCount = ValueAnimator.INFINITE
        animator.repeatMode = ValueAnimator.RESTART
      }
      playTogether(scaleX, scaleY, alpha)
      start()
    }
  }

  private fun stopPulse() {
    pulseAnimator?.cancel()
    pulseAnimator = null
    pulseRing.visibility = View.GONE
    pulseRing.alpha = 0f
    pulseRing.scaleX = 1f
    pulseRing.scaleY = 1f
  }

  private fun formatAction(action: AssistantAction): String {
    if (!action.result.ok) {
      return "${action.name} failed: ${action.result.error.orEmpty()}"
    }

    return when (action.name) {
      "set_alarm" -> {
        val time = action.args.optInt("hour").toString().padStart(2, '0') +
          ":" + action.args.optInt("minute").toString().padStart(2, '0')
        val days = action.args.optJSONArray("days")?.let { array ->
          buildList {
            for (i in 0 until array.length()) {
              val value = array.optString(i, "").trim()
              if (value.isNotEmpty()) add(value)
            }
          }
        }.orEmpty()
        val label = action.args.optString("label", "")
        buildString {
          append("Alarm $time")
          if (days.isNotEmpty()) append(" (${days.joinToString(", ")})")
          if (label.isNotBlank()) append(" - $label")
        }
      }

      "set_timer" -> buildString {
        append("Timer ${formatDuration(action.args.optInt("seconds"))}")
        val label = action.args.optString("label", "")
        if (label.isNotBlank()) append(" - $label")
      }

      "set_reminder" -> {
        val time = action.args.optInt("hour").toString().padStart(2, '0') +
          ":" + action.args.optInt("minute").toString().padStart(2, '0')
        val title = action.args.optString("title", "")
        if (title.isBlank()) "Reminder $time" else "Reminder $time - $title"
      }

      "open_clock_app" -> "Manage alarms in Clock"
      else -> action.name
    }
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

  private fun configureWindow() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      setShowWhenLocked(true)
      setTurnScreenOn(true)
    } else {
      @Suppress("DEPRECATION")
      window.addFlags(
        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
          WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
          WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
      )
    }
  }

  private fun roundedRect(
    fillColor: Int,
    radiusDp: Float,
    strokeWidthDp: Float = 0f,
    strokeColor: Int = Color.TRANSPARENT
  ): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    setColor(fillColor)
    cornerRadius = dp(radiusDp)
    if (strokeWidthDp > 0f) {
      setStroke(dp(strokeWidthDp).toInt(), strokeColor)
    }
  }

  private fun oval(
    fillColor: Int,
    strokeWidthDp: Float = 0f,
    strokeColor: Int = Color.TRANSPARENT
  ): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(fillColor)
    if (strokeWidthDp > 0f) {
      setStroke(dp(strokeWidthDp).toInt(), strokeColor)
    }
  }

  private fun dp(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

  companion object {
    private const val TAG = "OverlayActivity"
  }
}
