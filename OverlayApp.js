import React from 'react';
import {
  ActivityIndicator,
  Animated,
  BackHandler,
  Easing,
  NativeModules,
  Pressable,
  StatusBar,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import { processTranscript } from './services/grok';
import { startWhisperSession } from './services/whisperTranscriber';

const { KoelBridge } = NativeModules;

// UI phase machine, layered on top of the native transcriber state.
//   idle      – first paint or after dismiss prep
//   listening – mic is open, partial transcript flowing
//   thinking  – mic stopped, transcript sent to Grok
//   done      – Grok replied, action(s) executed, showing confirmation
//   error     – something failed; tap to retry
const PHASE = {
  IDLE: 'idle',
  LISTENING: 'listening',
  THINKING: 'thinking',
  DONE: 'done',
  ERROR: 'error',
};

function dismissOverlay() {
  KoelBridge?.dismissOverlay?.();
}

function PulseRing({ active }) {
  const pulse = React.useRef(new Animated.Value(0)).current;
  React.useEffect(() => {
    if (!active) {
      pulse.stopAnimation();
      pulse.setValue(0);
      return;
    }
    const loop = Animated.loop(
      Animated.timing(pulse, {
        toValue: 1,
        duration: 1400,
        easing: Easing.out(Easing.quad),
        useNativeDriver: true,
      }),
    );
    loop.start();
    return () => loop.stop();
  }, [active, pulse]);

  if (!active) return null;
  const ringStyle = {
    transform: [
      { scale: pulse.interpolate({ inputRange: [0, 1], outputRange: [1, 2.6] }) },
    ],
    opacity: pulse.interpolate({ inputRange: [0, 1], outputRange: [0.55, 0] }),
  };
  return <Animated.View style={[styles.pulseRing, ringStyle]} pointerEvents="none" />;
}

/**
 * Round mic / stop button. Tap behaviour depends on phase:
 *   listening → stop + send to Grok
 *   idle/error/needs-permission → start (or retry permission)
 *   thinking  → disabled
 */
function MicButton({ phase, onPress, disabled }) {
  const isListening = phase === PHASE.LISTENING;
  const isThinking = phase === PHASE.THINKING;
  const isDone = phase === PHASE.DONE;
  return (
    <Pressable
      onPress={disabled ? undefined : onPress}
      hitSlop={12}
      style={({ pressed }) => [
        styles.micButton,
        isListening && styles.micButtonListening,
        isDone && styles.micButtonDone,
        pressed && !disabled && { opacity: 0.7 },
      ]}
    >
      <PulseRing active={isListening} />
      {isThinking ? (
        <ActivityIndicator size="small" color="#fff" />
      ) : isListening ? (
        <View style={styles.stopSquare} />
      ) : isDone ? (
        <Text style={styles.checkMark}>✓</Text>
      ) : (
        <View style={styles.micDot} />
      )}
    </Pressable>
  );
}

export default function OverlayApp() {
  const [sttState, setSttState] = React.useState('UNLOADED');
  const [phase, setPhase] = React.useState(PHASE.IDLE);
  const [partial, setPartial] = React.useState('');
  const [reply, setReply] = React.useState('');
  const [actions, setActions] = React.useState([]);
  const [errorMsg, setErrorMsg] = React.useState('');

  const sessionRef = React.useRef(null);
  const transcriptRef = React.useRef('');
  const phaseRef = React.useRef(PHASE.IDLE);
  const sentRef = React.useRef(false);
  const dismissTimerRef = React.useRef(null);

  React.useEffect(() => {
    transcriptRef.current = partial;
  }, [partial]);

  React.useEffect(() => {
    phaseRef.current = phase;
  }, [phase]);

  const clearDismissTimer = React.useCallback(() => {
    if (dismissTimerRef.current) {
      clearTimeout(dismissTimerRef.current);
      dismissTimerRef.current = null;
    }
  }, []);

  const sendToGrok = React.useCallback(async (spokenText) => {
    if (sentRef.current) return;
    const transcript = (spokenText || transcriptRef.current || '').replace(/\s+/g, ' ').trim();
    if (!transcript) {
      setPhase(PHASE.IDLE);
      return;
    }
    sentRef.current = true;
    setPhase(PHASE.THINKING);
    try {
      const { reply: r, actions: a } = await processTranscript(transcript);
      const actionList = a || [];
      setActions(actionList);
      setReply(r || fallbackReplyForActions(actionList) || 'Done.');
      setPhase(PHASE.DONE);
      clearDismissTimer();
      dismissTimerRef.current = setTimeout(() => {
        dismissOverlay();
      }, 4800);
    } catch (e) {
      setErrorMsg(e?.message || 'Something went wrong');
      setPhase(PHASE.ERROR);
      sentRef.current = false;
    }
  }, [clearDismissTimer]);

  const stopAndSend = React.useCallback(() => {
    setPhase(PHASE.THINKING);
    const session = sessionRef.current;
    sessionRef.current = null;

    Promise.resolve(session?.stop?.())
      .then((finalText) => {
        const text = (finalText || transcriptRef.current || '').replace(/\s+/g, ' ').trim();
        if (text) {
          transcriptRef.current = text;
          setPartial(text);
        }
        sendToGrok(text);
      })
      .catch((e) => {
        setErrorMsg(e?.message || 'Failed to stop Whisper');
        setPhase(PHASE.ERROR);
      });
  }, [sendToGrok]);

  const startListening = React.useCallback(async () => {
    clearDismissTimer();
    setReply('');
    setActions([]);
    setErrorMsg('');
    setPartial('');
    transcriptRef.current = '';
    sentRef.current = false;

    try {
      setPhase(PHASE.LISTENING);
      const session = await startWhisperSession({
        onPartial: (text) => {
          const cleaned = (text || '').replace(/\s+/g, ' ').trim();
          transcriptRef.current = cleaned;
          setPartial(cleaned);
        },
        onState: (nextState) => {
          setSttState(nextState);
          if (nextState === 'LISTENING') setPhase(PHASE.LISTENING);
        },
        onError: (message) => {
          setErrorMsg(message || 'Whisper error');
          if (phaseRef.current !== PHASE.THINKING && phaseRef.current !== PHASE.DONE) {
            setPhase(PHASE.ERROR);
          }
        },
      });
      sessionRef.current = session;
    } catch (e) {
      setErrorMsg(e?.message || 'Failed to start Whisper');
      setPhase(PHASE.ERROR);
    }
  }, [clearDismissTimer]);

  React.useEffect(() => {
    startListening();

    const back = BackHandler.addEventListener('hardwareBackPress', () => {
      dismissOverlay();
      return true;
    });

    return () => {
      clearDismissTimer();
      back.remove();
      sessionRef.current?.stop?.().catch(() => {});
      sessionRef.current = null;
      KoelBridge?.stopListening?.().catch(() => {});
    };
  }, [clearDismissTimer, startListening]);

  const handleMicPress = () => {
    if (phase === PHASE.LISTENING) {
      stopAndSend();
    } else if (phase === PHASE.IDLE || phase === PHASE.ERROR || phase === PHASE.DONE) {
      startListening();
    }
  };

  const hasTranscript = partial.length > 0;

  let mainContent;
  if (phase === PHASE.DONE && reply) {
    mainContent = (
      <View>
        <Text style={styles.replyText}>{reply}</Text>
        {actions.length > 0 && (
          <View style={styles.actionList}>
            {actions.map((a, i) => (
              <Text key={i} style={styles.actionLine}>
                {formatAction(a)}
              </Text>
            ))}
          </View>
        )}
      </View>
    );
  } else if (phase === PHASE.ERROR) {
    mainContent = (
      <Text style={styles.errorText}>
        {errorMsg || 'Something went wrong.'}
        {'\n'}
        <Text style={styles.errorHint}>Tap mic to try again.</Text>
      </Text>
    );
  } else if (hasTranscript) {
    mainContent = (
      <Text style={styles.transcript}>{partial}</Text>
    );
  } else {
    let placeholder;
    if (phase === PHASE.THINKING) placeholder = 'Thinking\u2026';
    else if (sttState === 'UNLOADED' || sttState === 'LOADING_MODEL') placeholder = 'Loading Whisper\u2026';
    else if (phase === PHASE.LISTENING) placeholder = 'Go ahead, I\u2019m listening\u2026';
    else placeholder = 'Tap the mic to talk.';
    mainContent = <Text style={styles.placeholder}>{placeholder}</Text>;
  }

  const statusLabel = (() => {
    if (phase === PHASE.THINKING) return 'THINKING';
    if (phase === PHASE.DONE) return 'DONE';
    if (phase === PHASE.ERROR) return 'ERROR';
    if (phase === PHASE.LISTENING) return 'LISTENING';
    if (sttState === 'LOADING_MODEL' || sttState === 'UNLOADED') return 'WHISPER';
    return 'READY';
  })();

  const micDisabled = phase === PHASE.THINKING;

  return (
    <View style={styles.root}>
      <StatusBar barStyle="light-content" backgroundColor="transparent" translucent />
      <Pressable style={styles.backdrop} onPress={dismissOverlay} />

      <View style={styles.cardWrap} pointerEvents="box-none">
        <View style={styles.card}>
          <View style={styles.transcriptArea}>{mainContent}</View>
          <View style={styles.footerRow}>
            <View style={styles.statusPill}>
              <View
                style={[
                  styles.statusDot,
                  phase === PHASE.LISTENING && styles.statusDotActive,
                  phase === PHASE.DONE && styles.statusDotDone,
                  phase === PHASE.ERROR && styles.statusDotError,
                ]}
              />
              <Text style={styles.statusText}>{statusLabel}</Text>
            </View>
            <MicButton phase={phase} onPress={handleMicPress} disabled={micDisabled} />
          </View>
        </View>
      </View>
    </View>
  );
}

function fallbackReplyForActions(actions) {
  const first = actions?.[0];
  if (!first || first.result?.ok === false) return '';

  switch (first.name) {
    case 'set_alarm':
      return `Alarm set for ${formatClockTime(first.args?.hour, first.args?.minute)}.`;
    case 'set_timer':
      return `${formatDuration(Number(first.args?.seconds))} timer started.`;
    case 'set_reminder':
      return `Reminder set for ${formatClockTime(first.args?.hour, first.args?.minute)}.`;
    case 'open_clock_app':
      return 'Opening Clock.';
    default:
      return 'Done.';
  }
}

function formatAction({ name, args = {}, result }) {
  if (result && result.ok === false) {
    return `\u2715 ${name} failed: ${result.error || ''}`;
  }
  switch (name) {
    case 'set_alarm': {
      const t = pad(args.hour) + ':' + pad(args.minute);
      const days = args.days?.length ? ` (${args.days.join(', ')})` : '';
      const label = args.label ? ` — ${args.label}` : '';
      return `\u23F0 Alarm ${t}${days}${label}`;
    }
    case 'set_timer': {
      return `\u23F1 Timer ${formatDuration(args.seconds)}${args.label ? ' — ' + args.label : ''}`;
    }
    case 'set_reminder': {
      const t = pad(args.hour) + ':' + pad(args.minute);
      return `\uD83D\uDD14 Reminder ${t} — ${args.title || ''}`;
    }
    case 'open_clock_app':
      return '\u29D6 Opened clock';
    default:
      return `\u2713 ${name}`;
  }
}

function formatClockTime(hour, minute) {
  const h = Number(hour ?? 0);
  const m = Number(minute ?? 0);
  const suffix = h >= 12 ? 'PM' : 'AM';
  const hour12 = h % 12 || 12;
  return `${hour12}:${pad(m)} ${suffix}`;
}

function pad(n) {
  return String(n ?? 0).padStart(2, '0');
}

function formatDuration(seconds) {
  const totalSeconds = Number(seconds);
  if (!Number.isFinite(totalSeconds)) return '';
  const h = Math.floor(totalSeconds / 3600);
  const m = Math.floor((totalSeconds % 3600) / 60);
  const s = totalSeconds % 60;
  const parts = [];
  if (h) parts.push(`${h}h`);
  if (m) parts.push(`${m}m`);
  if (s) parts.push(`${s}s`);
  return parts.join(' ') || '0s';
}

const styles = StyleSheet.create({
  root: {
    flex: 1,
    justifyContent: 'flex-end',
    backgroundColor: 'rgba(0, 0, 0, 0.55)',
  },
  backdrop: {
    ...StyleSheet.absoluteFillObject,
  },
  cardWrap: {
    paddingHorizontal: 14,
    paddingBottom: 28,
  },
  card: {
    backgroundColor: '#000',
    borderRadius: 28,
    paddingHorizontal: 22,
    paddingTop: 22,
    paddingBottom: 18,
    minHeight: 220,
    shadowColor: '#000',
    shadowOpacity: 0.5,
    shadowRadius: 30,
    shadowOffset: { width: 0, height: 8 },
    elevation: 24,
    borderWidth: StyleSheet.hairlineWidth,
    borderColor: 'rgba(255, 255, 255, 0.08)',
  },
  transcriptArea: {
    flex: 1,
    minHeight: 120,
    justifyContent: 'flex-start',
  },
  transcript: {
    fontSize: 22,
    lineHeight: 30,
    color: '#fff',
    fontWeight: '500',
    letterSpacing: -0.4,
  },
  finalText: {
    color: '#fff',
  },
  partialText: {
    color: 'rgba(255, 255, 255, 0.55)',
  },
  replyText: {
    fontSize: 22,
    lineHeight: 30,
    color: '#fff',
    fontWeight: '500',
    letterSpacing: -0.4,
  },
  actionList: {
    marginTop: 14,
    gap: 4,
  },
  actionLine: {
    fontSize: 14,
    color: 'rgba(255, 255, 255, 0.7)',
    fontWeight: '500',
  },
  errorText: {
    fontSize: 18,
    color: '#ff6b6b',
    fontWeight: '500',
    lineHeight: 26,
  },
  errorHint: {
    color: 'rgba(255, 255, 255, 0.55)',
    fontSize: 14,
    fontWeight: '500',
  },
  placeholder: {
    fontSize: 18,
    color: 'rgba(255, 255, 255, 0.55)',
    fontWeight: '500',
    letterSpacing: -0.2,
    lineHeight: 26,
  },
  footerRow: {
    marginTop: 18,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
  },
  statusPill: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingHorizontal: 12,
    paddingVertical: 6,
    borderRadius: 999,
    backgroundColor: 'rgba(255, 255, 255, 0.06)',
  },
  statusDot: {
    width: 7,
    height: 7,
    borderRadius: 999,
    backgroundColor: 'rgba(255, 255, 255, 0.4)',
    marginRight: 8,
  },
  statusDotActive: {
    backgroundColor: '#3ddc84',
  },
  statusDotDone: {
    backgroundColor: '#3ddc84',
  },
  statusDotError: {
    backgroundColor: '#ff6b6b',
  },
  statusText: {
    fontSize: 12,
    color: 'rgba(255, 255, 255, 0.75)',
    letterSpacing: 0.4,
    fontWeight: '600',
    textTransform: 'uppercase',
  },
  micButton: {
    width: 52,
    height: 52,
    borderRadius: 999,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: 'rgba(255, 255, 255, 0.10)',
    borderWidth: 1,
    borderColor: 'rgba(255, 255, 255, 0.18)',
  },
  micButtonListening: {
    backgroundColor: '#3ddc84',
    borderColor: '#3ddc84',
  },
  micButtonDone: {
    backgroundColor: 'rgba(61, 220, 132, 0.18)',
    borderColor: '#3ddc84',
  },
  micDot: {
    width: 14,
    height: 14,
    borderRadius: 999,
    backgroundColor: 'rgba(255, 255, 255, 0.85)',
  },
  stopSquare: {
    width: 14,
    height: 14,
    borderRadius: 3,
    backgroundColor: '#000',
  },
  checkMark: {
    color: '#3ddc84',
    fontSize: 22,
    fontWeight: '700',
    lineHeight: 24,
  },
  pulseRing: {
    position: 'absolute',
    width: 52,
    height: 52,
    borderRadius: 999,
    borderWidth: 1.5,
    borderColor: '#3ddc84',
  },
});
