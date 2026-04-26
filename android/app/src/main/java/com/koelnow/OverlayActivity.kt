package com.koelnow

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate
import expo.modules.ReactActivityDelegateWrapper

/**
 * Translucent ReactActivity that hosts the overlay UI.
 *
 * Whisper is now the default STT engine and is driven from JS via
 * whisper.rn. Moonshine remains wired through KoelBridge.startListening()
 * for future A/B testing, but we deliberately do not auto-start it here
 * because that would compete for the microphone with Whisper.
 */
class OverlayActivity : ReactActivity() {

  private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
  private var pendingStartAfterPermission = false

  override fun onCreate(savedInstanceState: Bundle?) {
    Log.d(TAG, "onCreate")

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

    micPermissionLauncher = registerForActivityResult(
      ActivityResultContracts.RequestPermission()
    ) { granted ->
      Log.d(TAG, "Mic permission result: granted=$granted, pendingStart=$pendingStartAfterPermission")
      if (granted) {
        TranscriberManager.onMicPermissionGranted()
        if (pendingStartAfterPermission) {
          pendingStartAfterPermission = false
          TranscriberManager.start()
        }
      } else {
        pendingStartAfterPermission = false
        TranscriberManager.markPermissionDenied()
      }
    }

    super.onCreate(null)

    // Keep Moonshine warm for later engine switching, but do not start it.
    TranscriberManager.ensureLoaded(this)
  }

  override fun onStop() {
    super.onStop()
    // onStop only fires when the overlay is no longer visible at all
    // (Home, recents, or another fullscreen app on top). The translucent
    // permission dialog does NOT trigger onStop, so this is the right
    // place to release the mic for "user navigated away without
    // dismissing" cases.
    if (isFinishing) return
    Log.d(TAG, "onStop: releasing mic (overlay no longer visible)")
    TranscriberManager.stop()
  }

  override fun onDestroy() {
    Log.d(TAG, "onDestroy")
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
   * Kicks off transcription. Called automatically on overlay open and
   * whenever the JS side asks (e.g. if the user taps a retry button).
   */
  fun autoStart() {
    Log.d(TAG, "autoStart, hasMic=${hasMicPermission()}")
    TranscriberManager.ensureLoaded(this)
    if (hasMicPermission()) {
      TranscriberManager.onMicPermissionGranted()
      TranscriberManager.start()
      return
    }

    pendingStartAfterPermission = true
    val showRationale = ActivityCompat.shouldShowRequestPermissionRationale(
      this, Manifest.permission.RECORD_AUDIO
    )
    Log.d(TAG, "Requesting mic permission, showRationale=$showRationale")
    try {
      micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    } catch (t: Throwable) {
      Log.e(TAG, "Permission launcher failed", t)
      pendingStartAfterPermission = false
      TranscriberManager.markPermissionDenied()
    }
  }

  fun hasMicPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
      PackageManager.PERMISSION_GRANTED

  override fun getMainComponentName(): String = "KoelOverlay"

  override fun createReactActivityDelegate(): ReactActivityDelegate {
    return ReactActivityDelegateWrapper(
      this,
      BuildConfig.IS_NEW_ARCHITECTURE_ENABLED,
      object : DefaultReactActivityDelegate(
        this,
        mainComponentName,
        fabricEnabled
      ) {}
    )
  }

  companion object {
    private const val TAG = "OverlayActivity"
  }
}
