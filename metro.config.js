// Learn more https://docs.expo.io/guides/customizing-metro
const { getDefaultConfig } = require('expo/metro-config');

/** @type {import('expo/metro-config').MetroConfig} */
const config = getDefaultConfig(__dirname);

// whisper.rn loads bundled GGML model files via require(...). Metro needs
// to treat those binaries as assets instead of source files.
config.resolver.assetExts.push('bin');

module.exports = config;
