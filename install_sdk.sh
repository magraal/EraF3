#!/bin/bash
# Install Android SDK
set -e

ANDROID_SDK_ROOT=/opt/android-sdk
mkdir -p $ANDROID_SDK_ROOT/cmdline-tools/latest

# Download command line tools
cd /tmp
wget --user-agent="Mozilla/5.0" "https://dl.google.com/android/repository/commandlinetools-linux-11054431_latest.zip" -O cmdline-tools.zip 2>&1

# Extract and setup
unzip -q cmdline-tools.zip -d /opt/android-sdk/cmdline-tools/latest/
rm cmdline-tools.zip

# Accept licenses
mkdir -p /opt/android-sdk/.android
echo "8933bad161b05b9333dd41b4bc1a813e" > /opt/android-sdk/.android/licenses/list

# Install platforms and build tools
sdkmanager "platforms;android-34" "build-tools;34.0.0" 2>&1

echo "Android SDK installed successfully"