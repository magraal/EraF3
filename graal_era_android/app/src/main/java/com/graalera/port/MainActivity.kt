package com.graalera.port

import android.app.NativeActivity
import android.os.Bundle

public class MainActivity extends NativeActivity {
    static {
        // Native libraries are loaded by the system via AndroidManifest.xml
        // System.loadLibrary("main_hook");
        // System.loadLibrary("winlator");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // The native side (libmain_hook.so / libwinlator.so) handles everything
        // Era.exe launching happens in the native onLoad / initialization
    }
}