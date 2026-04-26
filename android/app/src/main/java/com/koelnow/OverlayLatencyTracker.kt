package com.koelnow

import android.os.SystemClock
import android.util.Log

/**
 * Lightweight invocation profiler for the assistant hot path.
 *
 * We only keep one active invocation because the assistant overlay is
 * single-task and user-driven. The logs are easy to grep in logcat and let us
 * compare cold vs warm launches without wiring up a full tracing stack.
 */
object OverlayLatencyTracker {

  private const val TAG = "KoelLatency"

  @Volatile
  private var invocationStartedAtMs: Long = -1L

  fun beginInvocation(source: String) {
    invocationStartedAtMs = SystemClock.elapsedRealtime()
    Log.d(TAG, "begin[$source]")
  }

  fun mark(event: String) {
    val now = SystemClock.elapsedRealtime()
    val startedAt = invocationStartedAtMs
    if (startedAt <= 0L) {
      Log.d(TAG, "$event @${now}ms")
      return
    }

    Log.d(TAG, "$event +${now - startedAt}ms")
  }
}
