import { PermissionsAndroid, Platform } from 'react-native';
import LiveAudioStream from '@fugood/react-native-audio-pcm-stream';
import { Buffer } from 'safe-buffer';

const SAMPLE_RATE = 16000;
const CHANNELS = 1;
const DG_ENDPOINT = 'wss://api.deepgram.com/v1/listen';

function normalizeTranscript(text) {
  return (text || '').replace(/\s+/g, ' ').trim();
}

function delay(ms, value) {
  return new Promise((resolve) => setTimeout(() => resolve(value), ms));
}

function env(name) {
  return process.env[name] || '';
}

export async function ensureMicPermission() {
  if (Platform.OS !== 'android') return true;

  const permission = PermissionsAndroid.PERMISSIONS.RECORD_AUDIO;
  const alreadyGranted = await PermissionsAndroid.check(permission);
  if (alreadyGranted) return true;

  const result = await PermissionsAndroid.request(permission, {
    title: 'Microphone access',
    message: 'Koel needs microphone access to listen while the assistant is open.',
    buttonPositive: 'Allow',
    buttonNegative: 'Not now',
  });

  return result === PermissionsAndroid.RESULTS.GRANTED;
}

function deepgramUrl() {
  const params = new URLSearchParams({
    model: env('EXPO_PUBLIC_DEEPGRAM_MODEL') || 'nova-3',
    language: 'en-US',
    encoding: 'linear16',
    sample_rate: String(SAMPLE_RATE),
    channels: String(CHANNELS),
    interim_results: 'true',
    endpointing: '300',
    utterance_end_ms: '1000',
    vad_events: 'true',
    smart_format: 'true',
    punctuate: 'true',
  });

  return `${DG_ENDPOINT}?${params.toString()}`;
}

function toArrayBuffer(base64Audio) {
  const bytes = Buffer.from(base64Audio, 'base64');
  return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
}

export async function startDeepgramSession({ onPartial, onState, onError } = {}) {
  const apiKey = env('EXPO_PUBLIC_DEEPGRAM_API_KEY') || env('DEEPGRAM_API_KEY');
  if (!apiKey) {
    throw new Error('Missing EXPO_PUBLIC_DEEPGRAM_API_KEY in .env');
  }

  const hasMic = await ensureMicPermission();
  if (!hasMic) {
    throw new Error('Microphone access needed');
  }

  onState?.('CONNECTING');

  let ws = null;
  let isStopping = false;
  let isStarted = false;
  let keepAliveTimer = null;
  let finalText = '';
  let interimText = '';
  let finishResolver = null;

  const finishPromise = new Promise((resolve) => {
    finishResolver = resolve;
  });

  const currentText = () => normalizeTranscript([finalText, interimText].filter(Boolean).join(' '));

  function emitText() {
    onPartial?.(currentText());
  }

  function cleanupAudio() {
    try {
      if (isStarted) LiveAudioStream.stop();
    } catch (e) {
      onError?.(e?.message || String(e));
    }
    isStarted = false;
  }

  function cleanupSocket() {
    if (keepAliveTimer) {
      clearInterval(keepAliveTimer);
      keepAliveTimer = null;
    }
  }

  function resolveFinal() {
    cleanupSocket();
    cleanupAudio();
    finishResolver?.(currentText());
  }

  await new Promise((resolve, reject) => {
    let settled = false;

    ws = new WebSocket(deepgramUrl(), undefined, {
      headers: {
        Authorization: `Token ${apiKey}`,
      },
    });
    ws.binaryType = 'arraybuffer';

    ws.onopen = () => {
      settled = true;
      onState?.('LISTENING');

      LiveAudioStream.init({
        sampleRate: SAMPLE_RATE,
        channels: CHANNELS,
        bitsPerSample: 16,
        audioSource: 6,
        bufferSize: 4096,
        wavFile: '',
      });

      LiveAudioStream.on('data', (base64Audio) => {
        if (!ws || ws.readyState !== WebSocket.OPEN || isStopping) return;
        try {
          ws.send(toArrayBuffer(base64Audio));
        } catch (e) {
          onError?.(e?.message || String(e));
        }
      });

      LiveAudioStream.start();
      isStarted = true;

      keepAliveTimer = setInterval(() => {
        if (ws?.readyState === WebSocket.OPEN && !isStopping) {
          ws.send(JSON.stringify({ type: 'KeepAlive' }));
        }
      }, 8000);

      resolve();
    };

    ws.onmessage = (event) => {
      try {
        const payload = JSON.parse(event.data);
        if (payload.type !== 'Results') return;

        const transcript = normalizeTranscript(
          payload.channel?.alternatives?.[0]?.transcript,
        );
        if (!transcript) return;

        if (payload.is_final) {
          finalText = normalizeTranscript([finalText, transcript].filter(Boolean).join(' '));
          interimText = '';
        } else {
          interimText = transcript;
        }

        emitText();
      } catch (e) {
        onError?.(e?.message || String(e));
      }
    };

    ws.onerror = (event) => {
      const message = event?.message || 'Deepgram connection error';
      onError?.(message);
      if (!settled) {
        settled = true;
        reject(new Error(message));
      }
    };

    ws.onclose = () => {
      resolveFinal();
    };
  });

  return {
    engine: 'deepgram',
    getText: currentText,
    stop: async () => {
      isStopping = true;
      cleanupAudio();

      try {
        if (ws?.readyState === WebSocket.OPEN) {
          ws.send(JSON.stringify({ type: 'CloseStream' }));
        }
      } catch (e) {
        onError?.(e?.message || String(e));
      }

      try {
        setTimeout(() => {
          try {
            if (ws?.readyState === WebSocket.OPEN) ws.close();
          } catch {
            // ignore
          }
        }, 250);
      } catch {
        // ignore
      }

      return Promise.race([finishPromise, delay(1200, currentText())]);
    },
  };
}
