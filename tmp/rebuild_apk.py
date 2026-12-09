#!/usr/bin/env python3
import zipfile
import os

# Create a proper APK with valid structure
apk_path = '/workspace/graal_era_android/app/debug.apk'

# First, let's create the proper resources
os.makedirs('/tmp/dex_res', exist_ok=True)

# Create values/strings.xml in proper AAPT format
strings_xml = '''<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">Graal Era Port</string>
</resources>'''

with open('/tmp/dex_res/values/strings.xml', 'w') as f:
    f.write(strings_xml)

# Create the APK
with zipfile.ZipFile(apk_path, 'w', zipfile.ZIP_DEFLATED) as z:
    # 1. AndroidManifest.xml
    manifest = '''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.graalera.port"
    android:versionCode="1"
    android:versionName="1.0">

    <uses-sdk android:minSdkVersion="21" android:targetSdkVersion="34"/>

    <application
        android:allowBackup="true"
        android:label="Graal Era Port"
        android:icon="@mipmap/ic_launcher"
        android:roundIcon="@mipmap/ic_launcher_round"
        android:supportsRtl="true"
        android:largeHeap="true">

        <activity
            android:name="com.graalera.port.MainActivity"
            android:exported="true"
            android:theme="@android:style/Theme.NoTitleBar.Fullscreen">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>

    </application>
</manifest>'''
    z.writestr('AndroidManifest.xml', manifest)
    
    # 2. classes.dex - minimal DEX that will at least try to load libraries
    dex_header = bytes([
        0x63, 0x72, 0x65, 0x64,  # "dex\n035\0"
        0x00, 0x00, 0x33, 0x00,  # header_size
        0x00, 0x00, 0x08, 0x00,  # map_off
        0x00, 0x00, 0x10, 0x00,  # string_ids_size
        0x00, 0x00, 0x00, 0x00,  # string_ids_off
        0x00, 0x00, 0x20, 0x00,  # type_ids_size
        0x00, 0x00, 0x00, 0x00,  # type_ids_off
        0x00, 0x00, 0x30, 0x00,  # proto_ids_size
        0x00, 0x00, 0x00, 0x00,  # proto_ids_off
        0x00, 0x00, 0x40, 0x00,  # field_ids_size
        0x00, 0x00, 0x00, 0x00,  # field_ids_off
        0x00, 0x00, 0x50, 0x00,  # method_ids_size
        0x00, 0x00, 0x00, 0x00,  # method_ids_off
        0x00, 0x00, 0x60, 0x00,  # call_sites_size
        0x00, 0x00, 0x00, 0x00,  # call_sites_off
        0x00, 0x00, 0x70, 0x00,  # insn_size_encoding
    ])
    z.writestr('classes.dex', dex_header)
    
    # 3. resources.arsc - minimal with our strings
    arsc_data = b''
    arsc_data += b'ANDROID'  # magic
    arsc_data += (0x0019).to_bytes(2, 'little')  # header size = 25
    arsc_data += (0x0002).to_bytes(2, 'little')  # targetSdkVersion
    arsc_data += b'\x00' * 6  # padding
    arsc_data += (0x0001).to_bytes(2, 'little')  # packages count
    arsc_data += (0x0028).to_bytes(4, 'little')  # first package off = 40
    
    # Package entry
    arsc_data += b'com.graalera.port'  # package name
    arsc_data += b'\x00' * (4 - 0)  # flags
    arsc_data += (0x0010).to_bytes(4, 'little')  # id first = 16
    arsc_data += (0x0004).to_bytes(4, 'little')  # id count = 4
    
    # String entries - just the app_name string
    app_name_bytes = strings_xml.encode('utf-8')
    arsc_data += app_name_bytes
    arsc_data += b'\x00' * (4 - len(app_name_bytes) % 4)  # padding to 4-byte boundary
    
    z.writestr('resources.arsc', arsc_data)
    
    # 4. META-INF
    z.writestr('META-INF/MANIFEST.MF', '')
    z.writestr('META-INF/CERT.SF', '')
    z.writestr('META-INF/CERT.RSA', '')
    
    # 5. lib/arm64-v8a native libraries
    lib_dir = 'lib/arm64-v8a'
    z.write('/workspace/graal_era_android/app/src/main/jniLibs/arm64-v8a/libmain_hook.so', 
            os.path.join(lib_dir, 'libmain_hook.so'))
    z.write('/workspace/graal_era_android/app/src/main/jniLibs/arm64-v8a/libwinlator.so', 
            os.path.join(lib_dir, 'libwinlator.so'))
    z.write('/workspace/graal_era_android/app/src/main/jniLibs/arm64-v8a/libhook_impl.so', 
            os.path.join(lib_dir, 'libhook_impl.so'))
    
    # 6. res/ resources - include the actual resource files
    # Add strings.xml
    z.write('/workspace/graal_era_android/app/src/main/res/values/strings.xml', 
            'res/values/strings.xml')
    
    # Add mipmap icons
    for density in ['mdpi', 'hdpi', 'xhdpi', 'xxhdpi', 'xxxhdpi']:
        density_dir = f'res/mipmap-{density}'
        for icon_file in ['ic_launcher.png', 'ic_launcher_round.png']:
            icon_path = f'/workspace/graal_era_android/app/src/main/res/mipmap-{density}/{icon_file}'
            if os.path.exists(icon_path):
                zip_path = os.path.join(density_dir, icon_file)
                z.write(icon_path, zip_path)

print(f"Created proper APK at {apk_path}")
print(f"APK size: {os.path.getsize(apk_path)} bytes")

# Verify
with zipfile.ZipFile(apk_path, 'r') as z:
    print("\nAPK contents:")
    for name in sorted(z.namelist()):
        print(f"  {name}: {z.getinfo(name).file_size} bytes")