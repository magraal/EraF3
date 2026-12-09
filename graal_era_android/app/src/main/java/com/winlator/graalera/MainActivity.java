package com.winlator.graalera;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private boolean librariesLoaded = false;
    
    static {
        try {
            System.loadLibrary("winlator");
            System.loadLibrary("main_hook");
            System.loadLibrary("hook_impl");
        } catch (UnsatisfiedLinkError e) {
            Log.e("MainActivity", "Failed to load native libraries", e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout container = new FrameLayout(this);
        container.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        TextView statusText = new TextView(this);
        statusText.setText("Loading Graal Era...");
        statusText.setTextSize(18);
        statusText.setTextColor(Color.WHITE);
        statusText.setGravity(Gravity.CENTER);
        statusText.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        container.addView(statusText);

        setContentView(container);

        // Try to initialize the emulator in a thread
        new Thread(() -> {
            try {
                // Initialize Winlator - this will load the game EXE and start emulation
                // The native library should handle game loading and rendering
                initializeEmulator();
                librariesLoaded = true;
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
    }

    private native void initializeEmulator();
}