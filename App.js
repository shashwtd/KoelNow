import { StatusBar } from 'expo-status-bar';
import React from 'react';
import { StyleSheet, Text, View } from 'react-native';

export default function App() {
  return (
    <View style={styles.container}>
      <Text style={styles.title}>
        Koel Now
      </Text>
      <Text style={styles.subtitle}>
        Android STT enabled. Long-press the side button to summon Koel.
      </Text>
      <StatusBar style="auto" />
    </View>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: '#ddede1',
    alignItems: 'center',
    justifyContent: 'center',
  },
  title: {
    fontFamily: 'Inter',
    fontSize: 40,
    fontWeight: 'bold',
    color: '#4c7356',
    letterSpacing: -2,
    marginBottom: 12,
  },
  subtitle: {
    fontSize: 15,
    fontWeight: '600',
    color: '#27402f',
    textAlign: 'center',
    paddingHorizontal: 32,
  },
});
