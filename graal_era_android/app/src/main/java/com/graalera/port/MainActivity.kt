package com.graalera.port

import android.app.Activity
import android.os.Bundle
import android.widget.FrameLayout
import android.widget.TextView

class MainActivity : Activity() {
    companion object {
        init {
            try {
                System.loadLibrary("winlator")
                System.loadLibrary("main_hook")
                System.loadLibrary("hook_impl")
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        // Create a simple view to ensure the activity doesn't crash
        val view = TextView(this)
        view.text = "Loading Graal Era..."
        view.setTextSize(24f)
        
        val layout = FrameLayout(this)
        layout.addView(view)
        
        setContentView(layout)
    }
}