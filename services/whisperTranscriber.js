import { PermissionsAndroid, Platform } from 'react-native';
import { initWhisper } from 'whisper.rn';

const MODEL_ASSET = require('../assets/ggml-tiny.en.bin');

let contextPromise = null;

function normalizeTranscript(text) {
  return (text || '').replace(/\s+/g, ' ').trim();
}

function delay(ms, value) {
  return new Promise((resolve) => setTimeout(() => resolve(value), ms));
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

export async function getWhisperContext() {
  if (!contextPromise) {
    contextPromise = initWhisper({
      filePath: MODEL_ASSET,
      useGpu: true,
    });
  }
  return contextPromise;
}

export async function startWhisperSession({ onPartial, onState, onError } = {}) {
  const hasMic = await ensureMicPermission();
  if (!hasMic) {
    throw new Error('Microphone access needed');
  }

  onState?.('LOADING_MODEL');
  const context = await getWhisperContext();

  let latestText = '';
  let endResolver = null;
  let endResolved = false;

  const endPromise = new Promise((resolve) => {
    endResolver = resolve;
  });

  const resolveEnd = (value) => {
    if (endResolved) return;
    endResolved = true;
    endResolver?.(normalizeTranscript(value || latestText));
  };

  const realtime = await context.transcribeRealtime({
    language: 'en',
    realtimeAudioSec: 30,
    realtimeAudioSliceSec: 3,
    realtimeAudioMinSec: 0.5,
    maxLen: 1,
    beamSize: 1,
    useVad: false,
  });

  realtime.subscribe((event) => {
    if (event?.error) {
      onError?.(event.error);
      return;
    }

    const text = normalizeTranscript(event?.data?.result);
    if (text) {
      latestText = text;
      onPartial?.(text);
    }

    if (event && event.isCapturing === false) {
      resolveEnd(text || latestText);
    }
  });

  onState?.('LISTENING');

  return {
    engine: 'whisper',
    getText: () => normalizeTranscript(latestText),
    stop: async () => {
      try {
        await realtime.stop();
      } catch (e) {
        onError?.(e?.message || String(e));
      }

      // The native module emits the final transcript asynchronously after
      // stop(). Wait briefly, then fall back to the best partial we have.
      return Promise.race([endPromise, delay(900, latestText)]);
    },
  };
}
