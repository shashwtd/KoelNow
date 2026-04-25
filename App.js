import { StatusBar } from 'expo-status-bar';
import React from 'react';
import { StyleSheet, Text, View } from 'react-native';

export default function App() {
  return (
    <View style={styles.container}>
      <Text style={{
        fontFamily: 'Inter',
        fontSize: 40,
        fontWeight: 'bold',
        color: '#4c7356',
        letterSpacing: -2,
      }}>
        Welcome Back!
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
});
