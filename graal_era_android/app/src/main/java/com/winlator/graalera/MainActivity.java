package com.winlator.graalera;

import android.app.Activity;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;

/**
 * MainActivity for Graal Era.
 *
 * On startup it:
 *   1. Attaches a full-screen SurfaceView (native window for game rendering).
 *   2. Checks the game folder on Android storage (/sdcard/GraalEra, then the app's
 *      external files directory) for Era.exe and data files.
 *   3. If the game files are missing, shows the exact folder path on screen.
 *   4. If they are present, launches the game immediately and streams live
 *      stdout/stderr launch logs on screen.
 *
 * The static "Graal Era Running" placeholder screen has been removed entirely.
 */
public class MainActivity extends Activity {
    static {
        System.loadLibrary("winlator");
        System.loadLibrary("main_hook");
        System.loadLibrary("hook_impl");
        System.loadLibrary("graalera");
    }

    private SurfaceView surfaceView;
    private TextView logText;
    private StringBuilder logBuilder = new StringBuilder();
    private boolean nativeInitialized = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout container = new FrameLayout(this);
        container.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // Full-screen SurfaceView for native game rendering.
        surfaceView = new SurfaceView(this);
        surfaceView.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        container.addView(surfaceView);

        // Scrollable log overlay (green text on semi-transparent black).
        ScrollView scrollView = new ScrollView(this);
        logText = new TextView(this);
        logText.setTextSize(12);
        logText.setTextColor(0xFF00FF00);
        logText.setBackgroundColor(0x80000000);
        logText.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        scrollView.addView(logText);
        container.addView(scrollView);

        setContentView(container);

        log("Graal Era starting...");
        log("SurfaceView attached");

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                log("Surface created");
                initializeNativeWindow(holder.getSurface());
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                log("Surface changed: " + width + "x" + height);
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                log("Surface destroyed");
            }
        });

        // If the surface is already ready, initialize immediately.
        if (surfaceView.getHolder().getSurface().isValid()) {
            log("Surface already valid, initializing native window...");
            initializeNativeWindow(surfaceView.getHolder().getSurface());
        }

        // Start the game on a background thread once the surface is ready.
        new Thread(() -> {
            try {
                // Give the surface a moment to initialize.
                Thread.sleep(500);
                startGame();
            } catch (Throwable t) {
                Log.e("MainActivity", "startGame failed", t);
                runOnUiThread(() -> logText.setText("Error: " + t.getMessage()));
            }
        }).start();
    }

    private void log(String message) {
        Log.d("MainActivity", message);
        logBuilder.append(message).append("\n");
        runOnUiThread(() -> logText.setText(logBuilder.toString()));
    }

    private void initializeNativeWindow(Object surface) {
        if (nativeInitialized) {
            return;
        }
        try {
            initializeEmulator(surface);
            nativeInitialized = true;
            log("Native window initialized");
        } catch (Throwable t) {
            Log.e("MainActivity", "initializeEmulator failed", t);
            runOnUiThread(() -> logText.setText("Native init error: " + t.getMessage()));
        }
    }

    /**
     * Returns the game directory: prefers /sdcard/GraalEra, falls back to the
     * app's external files directory.
     */
    private File getGameDir() {
        File sdcardGraalEra = new File(Environment.getExternalStorageDirectory(), "GraalEra");
        File appExternal = getExternalFilesDir(null);

        log("Checking /sdcard/GraalEra: " + sdcardGraalEra.getAbsolutePath() +
                " exists=" + sdcardGraalEra.exists());
        log("Checking app external files dir: " +
                (appExternal != null ? appExternal.getAbsolutePath() : "null"));

        if (sdcardGraalEra.exists()) {
            return sdcardGraalEra;
        }
        if (appExternal != null && appExternal.exists()) {
            return appExternal;
        }
        // Default to /sdcard/GraalEra so the user knows where to paste files.
        return sdcardGraalEra;
    }

    private void startGame() throws Exception {
        File gameDir = getGameDir();
        log("Game directory: " + gameDir.getAbsolutePath());

        if (!gameDir.exists()) {
            runOnUiThread(() -> logText.setText(
                "GAME FILES MISSING\n\n" +
                "Copy your game files to:\n" + gameDir.getAbsolutePath() + "\n\n" +
                "Required: Era.exe and data files"));
            return;
        }

        File exe = new File(gameDir, "Era.exe");
        if (!exe.exists()) {
            runOnUiThread(() -> logText.setText(
                "Era.exe not found in:\n" + gameDir.getAbsolutePath()));
            return;
        }

        log("Found Era.exe: " + exe.getAbsolutePath());
        log("Launching game...");

        ProcessBuilder pb = new ProcessBuilder(exe.getAbsolutePath());
        pb.directory(exe.getParentFile());
        pb.redirectErrorStream(true);

        Process process = pb.start();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()));
        String line;
        while ((line = reader.readLine()) != null) {
            log("GAME: " + line);
        }

        int exitCode = process.waitFor();
        log("Game process exited with code: " + exitCode);
    }

    private native void initializeEmulator(Object surface);
}
