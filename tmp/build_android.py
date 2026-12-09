#!/usr/bin/env python3
import subprocess
import os
import sys

os.environ['ANDROID_HOME'] = '/opt/android-sdk'
os.environ['PATH'] = '/opt/android-sdk/cmdline-tools/latest/bin:' + os.environ.get('PATH', '')

# Check what's available
result = subprocess.run(['ls', '/opt/android-sdk/cmdline-tools/latest/bin/'], capture_output=True, text=True)
print("cmdline tools bin:", result.stdout, result.stderr)

result = subprocess.run(['ls', '/opt/android-sdk/build-tools/'], capture_output=True, text=True)
print("build-tools:", result.stdout, result.stderr)

result = subprocess.run(['ls', '/opt/android-sdk/platforms/'], capture_output=True, text=True)
print("platforms:", result.stdout, result.stderr)