package com.koelnow

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate
import expo.modules.ReactActivityDelegateWrapper

/**
 * Translucent ReactActivity that hosts the overlay UI.
 *
 * Responsibilities beyond hosting RN:
 *   - shows over the lock screen
 *   - loads the Moonshine model (lazily, via [TranscriberManager])
 *   - handles RECORD_AUDIO runtime permission
 *   - lets [KoelBridgeModule.startListening] kick off transcription via
 *     [startListeningInternal], so the JS side has a clean async API.
 */
class OverlayActivity : ReactActivity() {

  private lateinit var micPermissionLauncher: ActivityResultLauncher<String>
  private var pendingStartAfterPermission = false

  override fun onCreate(savedInstanceState: Bundle?) {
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
      if (granted) {
        TranscriberManager.onMicPermissionGranted()
        if (pendingStartAfterPermission) {
          pendingStartAfterPermission = false
          TranscriberManager.start()
        }
      } else {
        pendingStartAfterPermission = false
      }
    }

    super.onCreate(null)

    TranscriberManager.ensureLoaded(this)
    if (hasMicPermission()) {
      TranscriberManager.onMicPermissionGranted()
    }
  }

  override fun onDestroy() {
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
   * Called from [KoelBridgeModule.startListening]. Returns true if we
   * actually started listening; false if we had to ask for mic permission
   * (in which case listening will start once the user grants it).
   */
  fun startListeningInternal(): Boolean {
    TranscriberManager.ensureLoaded(this)
    return if (hasMicPermission()) {
      TranscriberManager.onMicPermissionGranted()
      TranscriberManager.start()
    } else {
      pendingStartAfterPermission = true
      micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
      false
    }
  }

  private fun hasMicPermission(): Boolean =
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
}
