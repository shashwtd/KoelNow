/**
 * xAI / Grok client for Koel Now.
 *
 * The assistant pipeline is:
 *   transcript (string) ─▶ processTranscript() ─▶ Grok with tools
 *   ─▶ tool_calls executed locally via NativeModules.KoelBridge
 *   ─▶ assistant text response shown in UI.
 *
 * We use the OpenAI-compatible chat completions endpoint with
 * function/tool calling. Grok decides which tool(s) to invoke based
 * on the user's spoken request.
 *
 * Set EXPO_PUBLIC_GROK_API_KEY in .env (and restart metro) to enable.
 */

import { NativeModules } from 'react-native';

const { KoelBridge } = NativeModules;

const XAI_BASE = 'https://api.x.ai/v1';
// Fast, cheap, function-calling capable. Good for short voice intents.
const DEFAULT_MODEL = 'grok-4-1-fast-non-reasoning';

const TOOLS = [
  {
    type: 'function',
    function: {
      name: 'set_alarm',
      description:
        'Set an alarm at a specific time. Use this when the user wants to be woken up or alerted at a clock time. Time is 24-hour.',
      parameters: {
        type: 'object',
        properties: {
          hour: { type: 'integer', minimum: 0, maximum: 23 },
          minute: { type: 'integer', minimum: 0, maximum: 59 },
          label: {
            type: 'string',
            description: 'Short label shown on the alarm (optional).',
          },
          days: {
            type: 'array',
            description:
              'Days of week the alarm should repeat. Empty/omit for one-time.',
            items: {
              type: 'string',
              enum: ['MON', 'TUE', 'WED', 'THU', 'FRI', 'SAT', 'SUN'],
            },
          },
        },
        required: ['hour', 'minute'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'set_timer',
      description:
        'Start a countdown timer. Use this for "in N minutes/hours/seconds" requests.',
      parameters: {
        type: 'object',
        properties: {
          seconds: {
            type: 'integer',
            minimum: 1,
            maximum: 86400,
            description: 'Total countdown in seconds.',
          },
          label: { type: 'string' },
        },
        required: ['seconds'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'set_reminder',
      description:
        'Set a reminder at a specific clock time today/tomorrow. Use this when the user wants to be reminded to do something. Time is 24-hour.',
      parameters: {
        type: 'object',
        properties: {
          hour: { type: 'integer', minimum: 0, maximum: 23 },
          minute: { type: 'integer', minimum: 0, maximum: 59 },
          title: {
            type: 'string',
            description:
              'What to remind the user about, e.g. "take medicine".',
          },
        },
        required: ['hour', 'minute', 'title'],
      },
    },
  },
  {
    type: 'function',
    function: {
      name: 'open_clock_app',
      description:
        'Open the system clock / alarms app so the user can view, edit, delete, cancel, or manage existing alarms and timers. Android does not expose a reliable public API for third-party apps to list/delete another clock app’s saved alarms directly, so use this tool for view/delete/manage requests.',
      parameters: { type: 'object', properties: {} },
    },
  },
];

function buildSystemPrompt() {
  const now = new Date();
  const dayName = now.toLocaleDateString(undefined, { weekday: 'long' });
  const dateStr = now.toLocaleDateString(undefined, {
    year: 'numeric',
    month: 'long',
    day: 'numeric',
  });
  const timeStr = now.toLocaleTimeString(undefined, {
    hour: '2-digit',
    minute: '2-digit',
  });
  return [
    `You are Koel, a fast, friendly Android voice assistant.`,
    `Right now it is ${dayName}, ${dateStr}, ${timeStr} (user's local time).`,
    ``,
    `When the user asks to create an alarm, timer, or reminder, ALWAYS call the appropriate tool. Do not ask follow-up questions if you can make a reasonable assumption.`,
    `When the user asks to view alarms/timers, delete/cancel an existing alarm/timer, or manage clock items, call open_clock_app. Android does not let us reliably list/delete saved alarms from another clock app directly yet, so say you opened Clock for them to manage it.`,
    `Defaults:`,
    `- "in N minutes/hours" → set_timer with seconds = N * 60 / 3600.`,
    `- "wake me up at 7" → set_alarm at 07:00 (assume morning unless context says otherwise).`,
    `- "remind me to X at 9pm" → set_reminder at 21:00.`,
    `- "every weekday" → days = MON..FRI.`,
    ``,
    `After calling a tool, write ONE short confirmation sentence (max ~12 words) for the user, e.g. "Alarm set for 7 AM.", "30-minute timer started.", or "Opened Clock to manage alarms."`,
    `If the request is ambiguous or not actionable with the available tools, just answer briefly in plain text.`,
  ].join('\n');
}

class GrokError extends Error {
  constructor(message, { status, body } = {}) {
    super(message);
    this.name = 'GrokError';
    this.status = status;
    this.body = body;
  }
}

async function chatCompletion({ apiKey, model, messages, tools }) {
  const res = await fetch(`${XAI_BASE}/chat/completions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${apiKey}`,
    },
    body: JSON.stringify({
      model,
      messages,
      tools,
      tool_choice: 'auto',
      temperature: 0.2,
    }),
  });

  if (!res.ok) {
    const body = await res.text().catch(() => '');
    throw new GrokError(`Grok API ${res.status}`, { status: res.status, body });
  }
  return res.json();
}

const TOOL_EXECUTORS = {
  async set_alarm(args) {
    const { hour, minute, label, days } = args || {};
    await KoelBridge.setAlarm(
      Number(hour),
      Number(minute),
      label ?? null,
      Array.isArray(days) ? days : null,
    );
    return { ok: true, hour, minute, label: label ?? null, days: days ?? [] };
  },
  async set_timer(args) {
    const { seconds, label } = args || {};
    await KoelBridge.setTimer(Number(seconds), label ?? null);
    return { ok: true, seconds, label: label ?? null };
  },
  async set_reminder(args) {
    const { hour, minute, title } = args || {};
    await KoelBridge.setReminder(Number(hour), Number(minute), String(title || ''));
    return { ok: true, hour, minute, title };
  },
  async open_clock_app() {
    await KoelBridge.openClockApp();
    return { ok: true };
  },
};

async function executeToolCall(call) {
  const name = call?.function?.name;
  let args = {};
  try {
    args = call?.function?.arguments ? JSON.parse(call.function.arguments) : {};
  } catch (e) {
    return { ok: false, error: `Bad JSON args for ${name}: ${e.message}` };
  }
  const fn = TOOL_EXECUTORS[name];
  if (!fn) return { ok: false, error: `Unknown tool: ${name}` };
  try {
    return await fn(args);
  } catch (e) {
    return { ok: false, error: e?.message || String(e) };
  }
}

/**
 * Run a single transcript through Grok, execute any tool calls it
 * requests, and return the final assistant message string + a list of
 * action summaries for the UI.
 *
 * @param {string} transcript - The transcribed user utterance.
 * @returns {Promise<{ reply: string, actions: Array<{name:string, args:object, result:object}> }>}
 */
export async function processTranscript(transcript) {
  const apiKey = process.env.EXPO_PUBLIC_GROK_API_KEY;
  if (!apiKey) {
    throw new GrokError(
      'Missing EXPO_PUBLIC_GROK_API_KEY. Add it to .env and restart metro.',
    );
  }

  const messages = [
    { role: 'system', content: buildSystemPrompt() },
    { role: 'user', content: transcript },
  ];

  let data = await chatCompletion({
    apiKey,
    model: DEFAULT_MODEL,
    messages,
    tools: TOOLS,
  });

  const actions = [];

  // Single-step tool loop. Voice intents almost never need >1 round-trip,
  // but we cap at 3 to be safe.
  for (let step = 0; step < 3; step++) {
    const choice = data.choices?.[0];
    const msg = choice?.message;
    if (!msg) break;

    const toolCalls = msg.tool_calls || [];
    if (toolCalls.length === 0) {
      return {
        reply: (msg.content || '').trim(),
        actions,
      };
    }

    messages.push({
      role: 'assistant',
      content: msg.content || '',
      tool_calls: toolCalls,
    });

    for (const call of toolCalls) {
      const result = await executeToolCall(call);
      let argsObj = {};
      try {
        argsObj = call.function?.arguments
          ? JSON.parse(call.function.arguments)
          : {};
      } catch {
        argsObj = {};
      }
      actions.push({
        name: call.function?.name || 'unknown',
        args: argsObj,
        result,
      });
      messages.push({
        role: 'tool',
        tool_call_id: call.id,
        content: JSON.stringify(result),
      });
    }

    data = await chatCompletion({
      apiKey,
      model: DEFAULT_MODEL,
      messages,
      tools: TOOLS,
    });
  }

  const finalMsg = data.choices?.[0]?.message?.content?.trim() || '';
  return { reply: finalMsg, actions };
}

export { GrokError };
