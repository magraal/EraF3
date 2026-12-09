package com.winlator;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.view.View;

public class MainActivity extends Activity {
    static {
        System.loadLibrary("winlator");
        System.loadLibrary("main_hook");
        System.loadLibrary("hook_impl");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        
        // Set up the UI
        FrameLayout container = new FrameLayout(this);
        TextView statusText = new TextView(this);
        statusText.setText("Starting Graal Era...");
        statusText.setTextSize(18);
        statusText.setTextColor(0xFFFFFFFF);
        statusText.setPadding(16, 120, 16, 16);
        statusText.setGravity(17);
        container.addView(statusText);
        
        // Try to initialize the emulator in a thread
        new Thread(() -> {
            try {
                // Initialize Winlator - this will load the game EXE and start emulation
                // The native library should handle game loading and rendering
                initializeEmulator();
                runOnUiThread(() -> {
                    statusText.setText("Graal Era Running");
                });
            } catch (Exception e) {
                Log.e("MainActivity", "Emulator init failed", e);
                runOnUiThread(() -> {
                    statusText.setText("Error: " + e.getMessage());
                });
            }
        }).start();
        
        setContentView(container);
    }
    
    private native void initializeEmulator();
}