package com.graalera.port;

import android.app.Activity;
import android.os.Bundle;
import android.widget.FrameLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        
        // Set up the UI
        TextView textView = new TextView(this);
        textView.setText("Loading Graal Era...");
        textView.setTextSize(20);
        textView.setPadding(20, 80, 20, 20);
        
        FrameLayout layout = new FrameLayout(this);
        layout.addView(textView);
        setContentView(layout);
        
        // Load native libraries
        System.loadLibrary("main_hook");
        System.loadLibrary("winlator");
        System.loadLibrary("hook_impl");
    }
}