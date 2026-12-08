package com.graalera.port

import android.app.Activity
import android.os.Bundle

class MainActivity : Activity() {
    companion object {
        init {
            System.loadLibrary("winlator")
            System.loadLibrary("main_hook")
            System.loadLibrary("hook_impl")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }
}