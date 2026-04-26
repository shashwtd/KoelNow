package com.koelnow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the app process alive and preloads the
 * Moonshine model in the background. Without this, Android can kill the
 * process to reclaim memory, and the first long-press of the side button
 * after a kill suffers a cold-start delay.
 *
 * On Android 14+ (API 34) we declare foregroundServiceType=specialUse in
 * the manifest and pass the matching constant to startForeground. The
 * "specialUse" subtype is documented in the manifest via a <property>.
 */
class WarmService : Service() {

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    startInForeground()
    TranscriberManager.ensureLoadedAsync(applicationContext)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun startInForeground() {
    val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle("Koel Now is ready")
      .setContentText("Long-press the side button to summon the assistant.")
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setOngoing(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .build()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(NotificationManager::class.java) ?: return
      if (nm.getNotificationChannel(CHANNEL_ID) == null) {
        val channel = NotificationChannel(
          CHANNEL_ID,
          "Koel Now background",
          NotificationManager.IMPORTANCE_LOW
        ).apply {
          description = "Keeps Koel Now ready so the assistant launches instantly."
          setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
      }
    }
  }

  companion object {
    private const val CHANNEL_ID = "koel_now_warm"
    private const val NOTIFICATION_ID = 1001
  }
}
