package com.koelnow

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayList
import java.util.Calendar

object ClockActions {

  data class ActionResult(
    val ok: Boolean,
    val error: String? = null
  ) {
    fun toJson(): JSONObject = JSONObject().apply {
      put("ok", ok)
      if (error != null) put("error", error)
    }
  }

  fun execute(context: Context, name: String, args: JSONObject): ActionResult = when (name) {
    "set_alarm" -> setAlarm(
      context = context,
      hour = args.optInt("hour", 0),
      minute = args.optInt("minute", 0),
      label = args.optNullableString("label"),
      days = jsonArrayToStrings(args.optJSONArray("days"))
    )

    "set_timer" -> setTimer(
      context = context,
      seconds = args.optInt("seconds", 0),
      label = args.optNullableString("label")
    )

    "set_reminder" -> setReminder(
      context = context,
      hour = args.optInt("hour", 0),
      minute = args.optInt("minute", 0),
      title = args.optString("title", "")
    )

    "open_clock_app" -> openClockApp(context)
    else -> ActionResult(false, "Unknown tool: $name")
  }

  fun setAlarm(
    context: Context,
    hour: Int,
    minute: Int,
    label: String?,
    days: List<String>?
  ): ActionResult = try {
    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      putExtra(AlarmClock.EXTRA_HOUR, hour)
      putExtra(AlarmClock.EXTRA_MINUTES, minute)
      putExtra(AlarmClock.EXTRA_SKIP_UI, true)
      if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)

      val mappedDays = days?.mapNotNull(::mapToCalendarDay).orEmpty()
      if (mappedDays.isNotEmpty()) {
        putExtra(AlarmClock.EXTRA_DAYS, ArrayList(mappedDays))
      }
    }
    context.startActivity(intent)
    ActionResult(true)
  } catch (t: Throwable) {
    ActionResult(false, t.message ?: "Failed to set alarm")
  }

  fun setTimer(
    context: Context,
    seconds: Int,
    label: String?
  ): ActionResult = try {
    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      putExtra(AlarmClock.EXTRA_LENGTH, seconds)
      putExtra(AlarmClock.EXTRA_SKIP_UI, true)
      if (!label.isNullOrBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
    }
    context.startActivity(intent)
    ActionResult(true)
  } catch (t: Throwable) {
    ActionResult(false, t.message ?: "Failed to set timer")
  }

  fun setReminder(
    context: Context,
    hour: Int,
    minute: Int,
    title: String
  ): ActionResult = try {
    val label = if (title.isNotBlank()) "Reminder: $title" else "Reminder"
    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      putExtra(AlarmClock.EXTRA_HOUR, hour)
      putExtra(AlarmClock.EXTRA_MINUTES, minute)
      putExtra(AlarmClock.EXTRA_MESSAGE, label)
      putExtra(AlarmClock.EXTRA_SKIP_UI, true)
    }
    context.startActivity(intent)
    ActionResult(true)
  } catch (t: Throwable) {
    ActionResult(false, t.message ?: "Failed to set reminder")
  }

  fun openClockApp(context: Context): ActionResult = try {
    val intent = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
    ActionResult(true)
  } catch (t: Throwable) {
    ActionResult(false, t.message ?: "Failed to open clock")
  }

  private fun jsonArrayToStrings(array: JSONArray?): List<String>? {
    if (array == null || array.length() == 0) return null
    val result = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
      val value = array.optString(i, "").trim()
      if (value.isNotEmpty()) result.add(value)
    }
    return result.ifEmpty { null }
  }

  private fun mapToCalendarDay(s: String?): Int? = when (s?.trim()?.uppercase()) {
    "SUN", "SUNDAY" -> Calendar.SUNDAY
    "MON", "MONDAY" -> Calendar.MONDAY
    "TUE", "TUESDAY" -> Calendar.TUESDAY
    "WED", "WEDNESDAY" -> Calendar.WEDNESDAY
    "THU", "THURSDAY" -> Calendar.THURSDAY
    "FRI", "FRIDAY" -> Calendar.FRIDAY
    "SAT", "SATURDAY" -> Calendar.SATURDAY
    else -> null
  }

  private fun JSONObject.optNullableString(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return optString(name, "").trim().takeIf { it.isNotEmpty() }
  }
}
