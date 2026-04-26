import React from 'react';
import {
  Animated,
  BackHandler,
  Easing,
  NativeEventEmitter,
  NativeModules,
  Pressable,
  StatusBar,
  StyleSheet,
  Text,
  View,
} from 'react-native';

const { KoelBridge } = NativeModules;
const events = new NativeEventEmitter(KoelBridge);

const STATE_LABEL = {
  UNLOADED: 'Loading model…',
  LOADING: 'Loading model…',
  READY: 'Tap to speak',
  LISTENING: 'Listening',
  ERROR: 'Something went wrong',
};

function dismissOverlay() {
  if (KoelBridge?.dismissOverlay) KoelBridge.dismissOverlay();
}

/**
 * Pulsing dot that shows microphone is hot. Two layered circles where the
 * outer one breathes outward and fades. Pure RN Animated, no extra deps.
 */
function PulseIndicator({ active }) {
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

  const ringStyle = {
    transform: [
      {
        scale: pulse.interpolate({ inputRange: [0, 1], outputRange: [1, 2.6] }),
      },
    ],
    opacity: pulse.interpolate({ inputRange: [0, 1], outputRange: [0.55, 0] }),
  };

  return (
    <View style={styles.pulseWrap} pointerEvents="none">
      {active && <Animated.View style={[styles.pulseRing, ringStyle]} />}
      <View style={[styles.pulseDot, active ? styles.pulseDotActive : null]} />
    </View>
  );
}

export default function OverlayApp() {
  const [state, setState] = React.useState('UNLOADED');
  const [partial, setPartial] = React.useState('');
  const [finalLines, setFinalLines] = React.useState([]);
  const [error, setError] = React.useState(null);

  React.useEffect(() => {
    KoelBridge?.getTranscriberState?.()
      .then((snap) => {
        if (snap?.state) setState(snap.state);
        if (snap?.partial) setPartial(snap.partial);
      })
      .catch(() => {});

    const subs = [
      events.addListener('onPartialTranscript', ({ text }) => {
        setPartial(text || '');
      }),
      events.addListener('onLineCompleted', ({ text }) => {
        if (text && text.trim().length > 0) {
          setFinalLines((prev) => [...prev, text.trim()]);
        }
        setPartial('');
      }),
      events.addListener('onTranscriberState', ({ state: s }) => {
        setState(s);
      }),
      events.addListener('onTranscriberError', ({ message }) => {
        setError(message || 'Unknown error');
      }),
    ];

    KoelBridge?.startListening?.().catch(() => {});

    const back = BackHandler.addEventListener('hardwareBackPress', () => {
      dismissOverlay();
      return true;
    });

    return () => {
      subs.forEach((s) => s.remove());
      back.remove();
      KoelBridge?.stopListening?.();
    };
  }, []);

  const isListening = state === 'LISTENING';
  const transcriptLines = [...finalLines];
  if (partial) transcriptLines.push(partial);
  const hasTranscript = transcriptLines.length > 0;

  return (
    <View style={styles.root}>
      <StatusBar barStyle="light-content" backgroundColor="transparent" translucent />

      <Pressable style={styles.backdrop} onPress={dismissOverlay} />

      <View style={styles.cardWrap} pointerEvents="box-none">
        <View style={styles.card}>
          <View style={styles.transcriptArea}>
            {hasTranscript ? (
              <Text style={styles.transcript}>
                {finalLines.map((line, i) => (
                  <Text key={`f-${i}`} style={styles.finalText}>
                    {line + (partial || i < finalLines.length - 1 ? ' ' : '')}
                  </Text>
                ))}
                {partial ? <Text style={styles.partialText}>{partial}</Text> : null}
              </Text>
            ) : (
              <Text style={styles.placeholder}>
                {error
                  ? error
                  : isListening
                    ? 'Go ahead, I\u2019m listening\u2026'
                    : STATE_LABEL[state] || ''}
              </Text>
            )}
          </View>

          <View style={styles.footerRow}>
            <View style={styles.statusPill}>
              <View style={[styles.statusDot, isListening && styles.statusDotActive]} />
              <Text style={styles.statusText}>
                {isListening ? 'Listening' : STATE_LABEL[state] || 'Idle'}
              </Text>
            </View>
            <PulseIndicator active={isListening} />
          </View>
        </View>
      </View>
    </View>
  );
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
  placeholder: {
    fontSize: 18,
    color: 'rgba(255, 255, 255, 0.45)',
    fontWeight: '500',
    letterSpacing: -0.2,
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
  statusText: {
    fontSize: 12,
    color: 'rgba(255, 255, 255, 0.75)',
    letterSpacing: 0.4,
    fontWeight: '600',
    textTransform: 'uppercase',
  },
  pulseWrap: {
    width: 44,
    height: 44,
    alignItems: 'center',
    justifyContent: 'center',
  },
  pulseDot: {
    width: 14,
    height: 14,
    borderRadius: 999,
    backgroundColor: 'rgba(255, 255, 255, 0.25)',
  },
  pulseDotActive: {
    backgroundColor: '#3ddc84',
  },
  pulseRing: {
    position: 'absolute',
    width: 18,
    height: 18,
    borderRadius: 999,
    borderWidth: 1.5,
    borderColor: '#3ddc84',
  },
});
