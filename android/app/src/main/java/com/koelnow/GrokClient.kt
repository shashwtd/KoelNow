package com.koelnow

import android.text.format.DateFormat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

data class ToolCall(
  val id: String,
  val name: String,
  val args: JSONObject
)

data class AssistantAction(
  val name: String,
  val args: JSONObject,
  val result: ClockActions.ActionResult
)

data class AssistantResult(
  val reply: String,
  val actions: List<AssistantAction>
)

class GrokException(message: String, cause: Throwable? = null) : Exception(message, cause)

class GrokClient(
  private val apiKey: String = BuildConfig.GROK_API_KEY
) {

  fun processTranscript(
    transcript: String,
    toolExecutor: (ToolCall) -> ClockActions.ActionResult
  ): AssistantResult {
    if (apiKey.isBlank()) {
      throw GrokException("Missing GROK API key. Add EXPO_PUBLIC_GROK_API_KEY to .env and rebuild.")
    }

    val messages = JSONArray().apply {
      put(JSONObject().apply {
        put("role", "system")
        put("content", buildSystemPrompt())
      })
      put(JSONObject().apply {
        put("role", "user")
        put("content", transcript)
      })
    }

    var data = chatCompletion(messages)
    val actions = mutableListOf<AssistantAction>()

    repeat(MAX_TOOL_STEPS) {
      val message = data.optJSONArray("choices")
        ?.optJSONObject(0)
        ?.optJSONObject("message")
        ?: return@repeat

      val toolCalls = message.optJSONArray("tool_calls")
      if (toolCalls == null || toolCalls.length() == 0) {
        val reply = message.optString("content", "").trim()
        return AssistantResult(
          reply = if (reply.isNotEmpty()) reply else fallbackReply(actions),
          actions = actions
        )
      }

      messages.put(JSONObject().apply {
        put("role", "assistant")
        put("content", message.opt("content"))
        put("tool_calls", toolCalls)
      })

      for (i in 0 until toolCalls.length()) {
        val callJson = toolCalls.optJSONObject(i) ?: continue
        val functionJson = callJson.optJSONObject("function") ?: continue
        val name = functionJson.optString("name", "")
        val args = parseArgs(functionJson.optString("arguments", "{}"))
        val call = ToolCall(
          id = callJson.optString("id", "tool_$i"),
          name = name,
          args = args
        )
        val result = toolExecutor(call)
        actions += AssistantAction(name = name, args = args, result = result)
        messages.put(JSONObject().apply {
          put("role", "tool")
          put("tool_call_id", call.id)
          put("content", result.toJson().toString())
        })
      }

      data = chatCompletion(messages)
    }

    val reply = data.optJSONArray("choices")
      ?.optJSONObject(0)
      ?.optJSONObject("message")
      ?.optString("content", "")
      ?.trim()
      .orEmpty()

    return AssistantResult(
      reply = if (reply.isNotEmpty()) reply else fallbackReply(actions),
      actions = actions
    )
  }

  private fun chatCompletion(messages: JSONArray): JSONObject {
    val connection = (URL("$XAI_BASE/chat/completions").openConnection() as HttpURLConnection).apply {
      requestMethod = "POST"
      setRequestProperty("Content-Type", "application/json")
      setRequestProperty("Authorization", "Bearer $apiKey")
      doOutput = true
      connectTimeout = 15_000
      readTimeout = 30_000
    }

    val requestBody = JSONObject().apply {
      put("model", DEFAULT_MODEL)
      put("messages", messages)
      put("tools", TOOLS)
      put("tool_choice", "auto")
      put("temperature", 0.2)
    }

    try {
      connection.outputStream.bufferedWriter().use { it.write(requestBody.toString()) }
      val code = connection.responseCode
      val stream = if (code in 200..299) connection.inputStream else connection.errorStream
      val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()

      if (code !in 200..299) {
        throw GrokException("Grok API $code${if (body.isNotBlank()) ": $body" else ""}")
      }

      return JSONObject(body)
    } catch (t: Throwable) {
      throw GrokException(t.message ?: "Grok request failed", t)
    } finally {
      connection.disconnect()
    }
  }

  private fun buildSystemPrompt(): String {
    val now = ZonedDateTime.now()
    val locale = Locale.getDefault()
    val dayName = now.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
    val dateStr = now.format(DateTimeFormatter.ofPattern("MMMM d, yyyy", locale))
    val timePattern = if (DateFormat.is24HourFormat(KoelNowAppContext.appContext)) "HH:mm" else "hh:mm a"
    val timeStr = now.format(DateTimeFormatter.ofPattern(timePattern, locale))

    return listOf(
      "You are Koel, a fast, friendly Android voice assistant.",
      "Right now it is $dayName, $dateStr, $timeStr (user's local time).",
      "",
      "When the user asks to create an alarm, timer, or reminder, ALWAYS call the appropriate tool.",
      "Do not ask follow-up questions if you can make a reasonable assumption.",
      "When the user asks to view alarms/timers, delete/cancel an existing alarm/timer, or manage clock items, call open_clock_app.",
      "Android does not let us reliably list/delete saved alarms from another clock app directly yet, so say you opened Clock for them to manage it.",
      "Defaults:",
      "- \"in N minutes/hours\" -> set_timer with seconds = N * 60 / 3600.",
      "- \"wake me up at 7\" -> set_alarm at 07:00 (assume morning unless context says otherwise).",
      "- \"remind me to X at 9pm\" -> set_reminder at 21:00.",
      "- \"every weekday\" -> days = MON..FRI.",
      "",
      "After calling a tool, write ONE short confirmation sentence (max ~12 words) for the user.",
      "If the request is ambiguous or not actionable with the available tools, answer briefly in plain text."
    ).joinToString("\n")
  }

  private fun parseArgs(raw: String): JSONObject = try {
    JSONObject(raw.ifBlank { "{}" })
  } catch (_: Throwable) {
    JSONObject()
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

  companion object {
    private const val XAI_BASE = "https://api.x.ai/v1"
    private const val DEFAULT_MODEL = "grok-4-1-fast-non-reasoning"
    private const val MAX_TOOL_STEPS = 3

    private val TOOLS = JSONArray().apply {
      put(tool("set_alarm",
        "Set an alarm at a specific time. Use this when the user wants to be woken up or alerted at a clock time. Time is 24-hour.",
        JSONObject().apply {
          put("type", "object")
          put("properties", JSONObject().apply {
            put("hour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
            put("minute", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 59))
            put("label", JSONObject().put("type", "string").put("description", "Short label shown on the alarm (optional)."))
            put("days", JSONObject().apply {
              put("type", "array")
              put("description", "Days of week the alarm should repeat. Empty/omit for one-time.")
              put("items", JSONObject().apply {
                put("type", "string")
                put("enum", JSONArray().apply {
                  put("MON")
                  put("TUE")
                  put("WED")
                  put("THU")
                  put("FRI")
                  put("SAT")
                  put("SUN")
                })
              })
            })
          })
          put("required", JSONArray().put("hour").put("minute"))
        }
      ))

      put(tool("set_timer",
        "Start a countdown timer. Use this for \"in N minutes/hours/seconds\" requests.",
        JSONObject().apply {
          put("type", "object")
          put("properties", JSONObject().apply {
            put("seconds", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 86400).put("description", "Total countdown in seconds."))
            put("label", JSONObject().put("type", "string"))
          })
          put("required", JSONArray().put("seconds"))
        }
      ))

      put(tool("set_reminder",
        "Set a reminder at a specific clock time today/tomorrow. Use this when the user wants to be reminded to do something. Time is 24-hour.",
        JSONObject().apply {
          put("type", "object")
          put("properties", JSONObject().apply {
            put("hour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
            put("minute", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 59))
            put("title", JSONObject().put("type", "string").put("description", "What to remind the user about, e.g. \"take medicine\"."))
          })
          put("required", JSONArray().put("hour").put("minute").put("title"))
        }
      ))

      put(tool("open_clock_app",
        "Open the system clock / alarms app so the user can view, edit, delete, cancel, or manage existing alarms and timers. Android does not expose a reliable public API for third-party apps to list/delete another clock app’s saved alarms directly, so use this tool for view/delete/manage requests.",
        JSONObject().apply {
          put("type", "object")
          put("properties", JSONObject())
        }
      ))
    }

    private fun tool(name: String, description: String, parameters: JSONObject): JSONObject =
      JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
          put("name", name)
          put("description", description)
          put("parameters", parameters)
        })
      }
  }
}

/**
 * Small holder so non-Application classes can ask Android framework helpers
 * questions that require a Context without threading it through every method.
 */
object KoelNowAppContext {
  @Volatile
  lateinit var appContext: android.content.Context
    private set

  fun install(context: android.content.Context) {
    appContext = context.applicationContext
  }
}
