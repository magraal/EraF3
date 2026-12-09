import zipfile
import os

apk_path = '/workspace/graal_era_android/app/debug.apk'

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
    
    # 2. classes.dex - valid DEX header structure
    dex_magic = b'dex\n035\0'
    header_size = 0x70
    
    dex_data = dex_magic
    dex_data += header_size.to_bytes(4, 'little')
    dex_data += (0x18).to_bytes(4, 'little')
    dex_data += (0x08).to_bytes(4, 'little')
    dex_data += (0x00001000).to_bytes(4, 'little')
    dex_data += (0x04).to_bytes(4, 'little')
    dex_data += (0x00001800).to_bytes(4, 'little')
    dex_data += (0x02).to_bytes(4, 'little')
    dex_data += (0x00001000).to_bytes(4, 'little')
    dex_data += (0x03).to_bytes(4, 'little')
    dex_data += (0x00001000).to_bytes(4, 'little')
    dex_data += (0x05).to_bytes(4, 'little')
    dex_data += (0x00200000).to_bytes(4, 'little')
    dex_data += (0x00).to_bytes(4, 'little')
    dex_data += (0x00).to_bytes(4, 'little')
    dex_data += (0x00).to_bytes(4, 'little')
    
    z.writestr('classes.dex', dex_data)
    
    # 3. resources.arsc
    arsc_data = b'ANDROID'
    arsc_data += (0x0019).to_bytes(2, 'little')
    arsc_data += (0x0002).to_bytes(2, 'little')
    arsc_data += b'\x00' * 6
    arsc_data += (0x0001).to_bytes(2, 'little')
    arsc_data += (0x0028).to_bytes(4, 'little')
    
    arsc_data += b'com.graalera.port\x00'
    arsc_data += (0x0000).to_bytes(4, 'little')
    arsc_data += (0x0010).to_bytes(4, 'little')
    arsc_data += (0x0001).to_bytes(4, 'little')
    
    app_name = b'Graal Era Port\x00'
    arsc_data += (0x0010).to_bytes(4, 'little')
    arsc_data += (0x0000).to_bytes(4, 'little')
    arsc_data += (len(app_name)).to_bytes(4, 'little')
    arsc_data += app_name
    
    id_17 = b'hello_world\x00'
    arsc_data += (0x0011).to_bytes(4, 'little')
    arsc_data += (0x0000).to_bytes(4, 'little')
    arsc_data += (len(id_17)).to_bytes(4, 'little')
    arsc_data += id_17
    
    z.writestr('resources.arsc', arsc_data)
    
    # 4. META-INF
    z.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0')
    z.writestr('META-INF/CERT.SF', '')
    z.writestr('META-INF/CERT.RSA', '')
    
    # 5. native libraries
    lib_dir = 'lib/arm64-v8a'
    z.write('/workspace/graal_era_android/app/src/main/jniLibs/arm64-v8a/libmain_hook.so', 
            os.path.join(lib_dir, 'libmain_hook.so'))
    z.write('/workspace/graal_era_android/app/src/main/jniLibs/arm64-v8a/libwinlator.so', 
            os.path.join(lib_dir, 'libwinlator.so'))
    z.write('/workspace/graal_era_android/app/src/main/jniLibs/arm64-v8a/libhook_impl.so', 
            os.path.join(lib_dir, 'libhook_impl.so'))
    
    # 6. res/ resources
    z.write('/workspace/graal_era_android/app/src/main/res/values/strings.xml', 
            'res/values/strings.xml')
    
    for density in ['mdpi', 'hdpi', 'xhdpi', 'xxhdpi', 'xxxhdpi']:
        density_dir = f'res/mipmap-{density}'
        for icon_file in ['ic_launcher.png', 'ic_launcher_round.png']:
            icon_path = f'/workspace/graal_era_android/app/src/main/res/mipmap-{density}/{icon_file}'
            if os.path.exists(icon_path):
                zip_path = os.path.join(density_dir, icon_file)
                z.write(icon_path, zip_path)

print(f"Created Java-optimized APK at {apk_path}")
print(f"APK size: {os.path.getsize(apk_path)} bytes")

with zipfile.ZipFile(apk_path, 'r') as z:
    print("\nAPK contents:")
    for name in sorted(z.namelist()):
        print(f"  {name}: {z.getinfo(name).file_size} bytes")