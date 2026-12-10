package com.winlator.graalera;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;

/**
 * MainActivity for Graal Era.
 *
 * On startup it:
 *   1. Attaches a full-screen SurfaceView (native window for game rendering).
 *   2. Requests storage permissions if not yet granted.
 *   3. Checks /sdcard/GraalEra (then the app's external files dir) for Era.exe.
 *   4. If missing, shows the exact folder path on screen.
 *   5. If present, copies Box64 (bundled in assets) into the app's private
 *      executable directory and launches Era.exe through Box64 -- never by
 *      exec'ing the Windows PE directly from /sdcard (which is mounted noexec).
 *   6. Streams live stdout/stderr launch logs on screen.
 *
 * The static "Graal Era Running" placeholder screen has been removed entirely.
 */
public class MainActivity extends Activity {
    private static final int REQUEST_STORAGE_PERMISSION = 1001;
    private static final int REQUEST_MANAGE_STORAGE = 1002;

    private static final String GAME_DIR_NAME = "GraalEra";
    private static final String BOX64_ASSET = "box64/box64-0.4.4.tzst";
    private static final String BOX64_COPY_NAME = "box64";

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

        // Request storage permissions, then start the game.
        requestStoragePermission();
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+: need MANAGE_EXTERNAL_STORAGE for broad access.
            if (!Environment.isExternalStorageManager()) {
                log("Requesting MANAGE_EXTERNAL_STORAGE permission...");
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, REQUEST_MANAGE_STORAGE);
            } else {
                log("Storage permission already granted.");
                startGameThread();
            }
        } else {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                log("Storage permission already granted.");
                startGameThread();
            } else {
                log("Requesting storage permissions...");
                requestPermissions(
                        new String[]{
                                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        },
                        REQUEST_STORAGE_PERMISSION);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_STORAGE_PERMISSION) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                log("Storage permission granted.");
                startGameThread();
            } else {
                log("Storage permission denied. Game files on /sdcard may not be accessible.");
                startGameThread();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_MANAGE_STORAGE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && Environment.isExternalStorageManager()) {
                log("MANAGE_EXTERNAL_STORAGE granted.");
            } else {
                log("MANAGE_EXTERNAL_STORAGE not granted.");
            }
            startGameThread();
        }
    }

    private void startGameThread() {
        new Thread(() -> {
            try {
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
        File sdcardGraalEra = new File(Environment.getExternalStorageDirectory(), GAME_DIR_NAME);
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
        return sdcardGraalEra;
    }

    /**
     * Returns the Box64 runtime binary from jniLibs. Android packages native
     * libraries from jniLibs/ into the APK and extracts them into
     * applicationInfo.nativeLibraryDir with executable permissions, avoiding
     * the "error=13 Permission denied" that occurs when running binaries
     * copied into app_native/ or /sdcard (which are mounted noexec / W^X).
     */
    private File prepareBox64FromJniLibs() {
        String abi = System.getProperty("os.arch"); // e.g. "aarch64"
        String nativeLibDir = getApplicationInfo().nativeLibraryDir;
        File box64 = new File(nativeLibDir, "libbox64.so");

        log("Box64 native library dir: " + nativeLibDir);
        log("Box64 path: " + box64.getAbsolutePath());
        log("Box64 exists: " + box64.exists());
        log("Box64 readable: " + box64.canRead());
        log("Box64 executable: " + box64.canExecute());
        log("OS arch: " + abi);

        // Fallback: explicitly chmod +x if not executable (some Android
        // versions strip exec bits from extracted native libs).
        if (box64.exists() && !box64.canExecute()) {
            log("Box64 not executable, attempting chmod 755...");
            ProcessBuilder chmod = new ProcessBuilder("chmod", "755", box64.getAbsolutePath());
            try {
                Process chmodProc = chmod.start();
                int chmodResult = chmodProc.waitFor();
                log("chmod 755 result: " + chmodResult);
            } catch (IOException | InterruptedException e) {
                log("chmod failed: " + e.getMessage());
            }
            log("Box64 executable after chmod: " + box64.canExecute());
        }

        // Log exact permissions for debugging error=13.
        try {
            Process ls = new ProcessBuilder("ls", "-l", box64.getAbsolutePath()).start();
            BufferedReader lsReader = new BufferedReader(
                    new InputStreamReader(ls.getInputStream()));
            String lsLine;
            while ((lsLine = lsReader.readLine()) != null) {
                log("LS: " + lsLine);
            }
        } catch (IOException e) {
            log("ls failed: " + e.getMessage());
        }

        if (!box64.exists()) {
            throw new IllegalStateException(
                "libbox64.so not found in nativeLibraryDir: " + nativeLibDir +
                "\nEnsure libbox64.so is packaged in src/main/jniLibs/arm64-v8a/");
        }
        if (!box64.canExecute()) {
            throw new IllegalStateException(
                "libbox64.so exists but is not executable after chmod: " +
                box64.getAbsolutePath() + "\n" +
                "Android may be blocking execution from nativeLibraryDir.");
        }

        return box64;
    }

    private void startGame() throws Exception {
        File gameDir = getGameDir();
        log("Game directory: " + gameDir.getAbsolutePath());

        // Verify storage permissions before touching /sdcard.
        boolean storageReady = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                storageReady = false;
                log("WARNING: MANAGE_EXTERNAL_STORAGE not granted.");
            }
        } else {
            boolean readOk = checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            boolean writeOk = checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            if (!readOk || !writeOk) {
                storageReady = false;
                log("WARNING: storage permissions not granted.");
            }
        }
        if (!storageReady) {
            log("Storage not ready - /sdcard/GraalEra may not be accessible.");
        }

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

        // Prepare Box64 runtime from jniLibs (nativeLibraryDir).
        File box64;
        try {
            box64 = prepareBox64FromJniLibs();
        } catch (IllegalStateException e) {
            log("Box64 runtime error: " + e.getMessage());
            runOnUiThread(() -> logText.setText(
                "Box64 runtime error:\n" + e.getMessage() + "\n\n" +
                "Ensure libbox64.so is in jniLibs/arm64-v8a/ and rebuild."));
            return;
        }

        log("Launching Era.exe through Box64...");
        log("Box64: " + box64.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(
                box64.getAbsolutePath(),
                exe.getAbsolutePath()
        );
        pb.directory(exe.getParentFile());
        pb.redirectErrorStream(true);

        // Pass through common Box64 environment hints.
        pb.environment().put("BOX64_LOG", "1");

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
