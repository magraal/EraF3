#!/usr/bin/env python3
import subprocess
import os
import sys

# Try to sign the APK using jarsigner
apk_path = '/workspace/graal_era_android/app/debug.apk'

# Check if keytool and jarsigner exist
keytool_path = '/usr/lib/jvm/java-17-openjdk/bin/keytool'
jarsigner_path = '/usr/lib/jvm/java-17-openjdk/bin/jarsigner'

if not os.path.exists(keytool_path) or not os.path.exists(jarsigner_path):
    print("keytool or jarsigner not found at expected paths")
    sys.exit(1)

# Create a debug keystore
keystore = '/tmp/debug.keystore'
try:
    # Use correct keytool options
    result = subprocess.run([
        keytool_path, '-genkey', '-alias', 'androiddebugkey',
        '-keyalg', 'RSA', '-keysize', '2048', '-validity', '99999',
        '-dname', 'cn=Android Debug,o=Android,c=US',
        '-keystore', keystore, '-storepass', 'android', '-keypass', 'android'
    ], capture_output=True, text=True)
    
    if result.returncode != 0:
        print("keytool error:", result.stderr)
        sys.exit(1)
    
    # Sign the APK (without -sigv1 option)
    result = subprocess.run([
        jarsigner_path, '-verbose',
        '-keystore', keystore, '-storepass', 'android', '-keypass', 'android',
        apk_path, 'androiddebugkey'
    ], capture_output=True, text=True)
    
    if result.returncode != 0:
        print("jarsigner error:", result.stderr)
        sys.exit(1)
    
    print("APK signed successfully")
    
    # Verify the APK
    result = subprocess.run(['jarsigner', '-verify', apk_path], capture_output=True, text=True)
    print("Verification stdout:", result.stdout[-100:])
    print("Verification stderr:", result.stderr[-100:] if result.stderr else "")
except Exception as e:
    print("Error:", e)
    sys.exit(1)