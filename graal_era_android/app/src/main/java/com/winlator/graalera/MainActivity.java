package com.winlator.graalera;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * MainActivity for GraalOnline Era.
 *
 * Runtime flow:
 *   1. Show launcher overlay (pick game file or use saved path).
 *   2. Attach a full-screen SurfaceView (native game window) + scrollable log overlay.
 *   3. Mirror every log line to /storage/emulated/0/GraalEra/launch.log.
 *   4. Handle reset_runtime.txt trigger (or the launcher's "Reset Prefix /
 *      Re-extract" button) to wipe and re-extract the runtime.
 *   5. Request storage permissions.
 *   6. First-boot runtime setup:
 *        - extract rootfs (Wine + X11 libs) from assets into filesDir
 *        - dynamically discover wineboot, wine, wine64, wineserver in rootfs
 *        - initialize WINEPREFIX (wineboot) with guard against double-run
 *        - install DXVK DLLs into the prefix
 *        - start the X11 display server on DISPLAY=:0
 *   7. Launch Era.exe via libbox64.so + Wine with a clean environment
 *      (WINEPREFIX/WINEARCH/WINEDEBUG/DISPLAY/HOME/TMPDIR auto-detected),
 *      printing the full stdout, stderr and exit code of every command and
 *      flushing logsEra.txt on any non-zero exit; WINEDLLOVERRIDES fallback
 *      to WineD3D.
 *   8. libbox64.so is glibc-built, so when its PT_INTERP does not exist on the
 *      device (ProcessBuilder.start() -> error=2, No such file or directory),
 *      log ELF/library diagnostics and retry through the rootfs dynamic linker
 *      (usr/lib/ld-linux-aarch64.so.1 --library-path ...) instead.
 */
public class MainActivity extends Activity {

    private static final int REQUEST_STORAGE_PERMISSION = 1001;
    private static final int REQUEST_MANAGE_STORAGE = 1002;
    private static final int REQUEST_PICK_GAME = 1003;
    private static final int REQUEST_PICK_FOLDER = 1004;

    private static final String GAME_DIR_NAME = "GraalEra";
    private static final String GAME_EXE_NAME = "Era.exe";
    private static final String LAUNCH_LOG_NAME = "launch.log";
    private static final String SAVE_LOG_FILENAME = "logsEra.txt";
    private static final String RESET_TRIGGER_NAME = "reset_runtime.txt";

    // Assets bundled in the APK (plain .tar, produced by CI from committed .tzst).
    private static final String ROOTFS_ASSET = "rootfs.tar";
    private static final String DXVK_ASSET = "dxvk.tar";

    private static final int MAX_SEARCH_DEPTH = 5;
    private static final int MAX_TREE_DEPTH = 3;

    private static final String PREFS_NAME = "GraalEraPrefs";
    private static final String PREFS_GAME_PATH = "selected_game_path";
    private static final String PREFS_GAME_DIR = "selected_game_dir";
    private static final String PREFS_WINE_DEBUG = "wine_debug_mode";

    /** Default WINEDEBUG value used when the user has not configured one. */
    private static final String DEFAULT_WINEDEBUG = "-all";

    private SurfaceView surfaceView;
    private ScrollView logScroll;
    private TextView logText;
    private FrameLayout container;
    private final StringBuilder logBuilder = new StringBuilder();
    private final CopyOnWriteArrayList<String> crashLogBuffer = new CopyOnWriteArrayList<>();
    private boolean nativeInitialized = false;

    // Log file writer (mirrors every on-screen line to launch.log, flushed immediately).
    private PrintWriter logWriter;

    // WINEPREFIX initialization guard (prevents duplicate runs).
    private final ReentrantLock winePrefixLock = new ReentrantLock();
    private volatile boolean winePrefixDone = false;

    // Set by the launcher's "Reset Prefix / Re-extract" button; consumed by runRuntime().
    private volatile boolean resetRuntimeRequested = false;

    // Launcher UI
    private FrameLayout launcherPanel;
    private TextView gamePathText;
    private Button playButton;
    private File selectedGameFile;
    private File selectedGameDir;

    // SharedPreferences for persisting selected game path.
    private SharedPreferences prefs;

    static {
        System.loadLibrary("winlator");
        System.loadLibrary("main_hook");
        System.loadLibrary("hook_impl");
        System.loadLibrary("graalera");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Keep the screen awake during extraction and gameplay.
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        container = new FrameLayout(this);
        container.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        surfaceView = new SurfaceView(this);
        surfaceView.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        container.addView(surfaceView);

        logScroll = new ScrollView(this);
        logText = new TextView(this);
        logText.setTextSize(12);
        logText.setTextColor(0xFF00FF00);
        logText.setBackgroundColor(0x80000000);
        logText.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        logScroll.addView(logText);
        container.addView(logScroll);

        setContentView(container);

        // Initialize launch log file (overwrite fresh on each launch).
        try {
            File sdcard = Environment.getExternalStorageDirectory();
            File logFile = new File(sdcard, LAUNCH_LOG_NAME);
            logWriter = new PrintWriter(new OutputStreamWriter(
                    new FileOutputStream(logFile), "UTF-8"));
            logToFile("=== Graal Era launch log started ===");
        } catch (IOException e) {
            Log.e("MainActivity", "Failed to open launch log", e);
        }

        // Install uncaught exception handler to auto-flush crash-safe logs
        // to /storage/emulated/0/Download/logsEra.txt on any fatal crash.
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            String stackTrace = android.util.Log.getStackTraceString(throwable);
            crashLogBuffer.add("=== UNCAUGHT EXCEPTION on thread " + thread.getName() + " ===");
            crashLogBuffer.add(stackTrace);
            logToFile(stackTrace);
            saveLogsToDownload(false);
            // Let the system handle the crash after logging.
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(1);
        });

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        log("Graal Era starting...");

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

        // Basic touch-to-mouse forwarding hook (logs coordinates; forwarded to
        // the X server by the native layer when available).
        surfaceView.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_DOWN
                    || event.getAction() == MotionEvent.ACTION_MOVE) {
                forwardTouch(event.getX(), event.getY(), event.getAction());
            }
            return true;
        });

        if (surfaceView.getHolder().getSurface().isValid()) {
            log("Surface already valid, initializing native window...");
            initializeNativeWindow(surfaceView.getHolder().getSurface());
        }

        // ---------------------------------------------------------------------
        // Save Logs button (top-right corner - visible on both launcher and game screens)
        // ---------------------------------------------------------------------
        Button saveLogsBtn = new Button(this);
        saveLogsBtn.setText("Save Logs");
        saveLogsBtn.setOnClickListener(v -> saveLogsToDownload(true));
        FrameLayout.LayoutParams saveParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        saveParams.gravity = Gravity.TOP | Gravity.END;
        saveParams.setMargins(0, 8, 12, 0);
        container.addView(saveLogsBtn, saveParams);

        // ---------------------------------------------------------------------
        // Show launcher overlay instead of immediately starting the game.
        // ---------------------------------------------------------------------
        showLauncher();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (logWriter != null) {
            logToFile("=== Graal Era launch log ended ===");
            logWriter.flush();
            logWriter.close();
            logWriter = null;
        }
    }

    // ---------------------------------------------------------------------
    // Launcher overlay
    // ---------------------------------------------------------------------

    private void showLauncher() {
        runOnUiThread(() -> {
            if (launcherPanel != null) {
                return; // already showing
            }

            launcherPanel = new FrameLayout(this);
            FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            container.addView(launcherPanel, panelParams);

            // Dim background slightly
            launcherPanel.setBackgroundColor(0xCC000000);

            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setGravity(Gravity.CENTER);
            panel.setPadding(40, 40, 40, 40);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            launcherPanel.addView(panel, lp);

            // Title
            TextView title = new TextView(this);
            title.setText("GraalOnline Era Launcher");
            title.setTextSize(24);
            title.setTextColor(0xFF00FF00);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, 0, 0, 24);
            panel.addView(title);

            // Game path display
            gamePathText = new TextView(this);
            gamePathText.setTextSize(14);
            gamePathText.setTextColor(0xFFFFFFFF);
            gamePathText.setGravity(Gravity.CENTER);
            gamePathText.setPadding(0, 0, 0, 24);
            panel.addView(gamePathText);

            // Pick Game Folder button (ACTION_OPEN_DOCUMENT_TREE)
            Button pickFolderBtn = new Button(this);
            pickFolderBtn.setText("Pick Game Folder");
            pickFolderBtn.setOnClickListener(v -> pickGameFolder());
            LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            btnParams.setMargins(0, 12, 0, 0);
            panel.addView(pickFolderBtn, btnParams);

            // Pick Era.exe button (ACTION_OPEN_DOCUMENT, all types)
            Button pickExeBtn = new Button(this);
            pickExeBtn.setText("Pick Era.exe");
            pickExeBtn.setOnClickListener(v -> pickEraExe());
            panel.addView(pickExeBtn, btnParams);

            // Play button
            playButton = new Button(this);
            playButton.setText("Play");
            playButton.setEnabled(false);
            playButton.setOnClickListener(v -> startGameWithSelectedFile());
            panel.addView(playButton, btnParams);

            // Reset Prefix / Re-extract button.
            // Wipes the runtime (rootfs + wineprefix), re-extracts from assets and
            // re-initializes the prefix without reinstalling the APK. Use this whenever
            // the extracted rootfs or the Wine prefix ends up in a bad state (e.g.
            // libbox64.so failing with error=2, "No such file or directory").
            Button resetButton = new Button(this);
            resetButton.setText("Reset Prefix / Re-extract");
            resetButton.setOnClickListener(v -> resetRuntimeAndRerun());
            panel.addView(resetButton, btnParams);

            updateGamePathDisplay();
        });
    }

    private void hideLauncher() {
        runOnUiThread(() -> {
            if (launcherPanel != null) {
                container.removeView(launcherPanel);
                launcherPanel = null;
            }
        });
    }

    private void updateGamePathDisplay() {
        if (gamePathText == null) return;
        // Gate direct File reads on storage manager to avoid EACCES.
        boolean mgr = ensureStorageManager();
        String path;
        if (!mgr) {
            path = "All Files Access not granted.\nTap Play to grant storage permission.";
            gamePathText.setTextColor(0xFFFF0000);
            selectedGameFile = null;
            selectedGameDir = null;
        } else if (selectedGameFile != null && selectedGameFile.exists() && selectedGameFile.canRead()) {
            path = "Selected: " + selectedGameFile.getAbsolutePath()
                    + "\nExists: yes, Readable: yes";
            gamePathText.setTextColor(0xFF00FF00);
        } else {
            selectedGameFile = null;
            String saved = loadSavedGamePath();
            File restored = null;
            if (saved != null) {
                File f = new File(saved);
                if (f.exists() && f.canRead()) {
                    restored = f;
                }
            }
            if (restored == null) {
                // Saved exe path is stale; try the saved game dir.
                String savedDir = loadSavedGameDir();
                if (savedDir != null) {
                    File dirFile = new File(savedDir);
                    File exe = findEraExeInGameDir(dirFile);
                    if (exe != null && exe.canRead()) {
                        restored = exe;
                        saveSelectedGamePath(exe.getAbsolutePath());
                    }
                }
            }
            if (restored != null) {
                selectedGameFile = restored;
                selectedGameDir = restored.getParentFile();
                path = "Selected: " + restored.getAbsolutePath()
                        + "\nExists: yes, Readable: yes";
                gamePathText.setTextColor(0xFF00FF00);
            } else if (saved != null) {
                path = "Saved path not found: " + saved
                        + "\nPlease pick Era.exe again.";
                gamePathText.setTextColor(0xFFFF0000);
                selectedGameFile = null;
            } else {
                // Check default location
                File defaultExe = new File(
                        Environment.getExternalStorageDirectory(),
                        GAME_DIR_NAME + "/" + GAME_EXE_NAME);
                if (defaultExe.exists() && defaultExe.canRead()) {
                    selectedGameFile = defaultExe;
                    selectedGameDir = defaultExe.getParentFile();
                    path = "Selected: " + defaultExe.getAbsolutePath()
                            + "\nExists: yes, Readable: yes (default)";
                    gamePathText.setTextColor(0xFF00FF00);
                    saveSelectedGamePath(defaultExe.getAbsolutePath());
                    saveSelectedGameDir(defaultExe.getParentFile().getAbsolutePath());
                } else {
                    path = "No game file selected";
                    gamePathText.setTextColor(0xFFFF0000);
                    selectedGameFile = null;
                }
            }
        }
        gamePathText.setText(path);
        if (playButton != null) {
            playButton.setEnabled(selectedGameFile != null);
        }
    }

    /**
     * Launch a directory picker so the user can select the game folder
     * (e.g. /storage/emulated/0/GraalEra) containing Era.exe.
     */
    private void pickGameFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_PICK_FOLDER);
    }

    /**
     * Launch a file picker so the user can select Era.exe directly.
     * Uses an all-types MIME filter so .exe files are not filtered out.
     */
    private void pickEraExe() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_TITLE, GAME_EXE_NAME);
        startActivityForResult(intent, REQUEST_PICK_GAME);
    }

    private void startGameWithSelectedFile() {
        if (selectedGameFile == null || !selectedGameFile.exists()) {
            showError("Please select a valid Era.exe first.");
            return;
        }
        // Gate on storage manager so direct File reads of Era.exe don't throw EACCES.
        if (!ensureStorageManager()) {
            showError("All Files Access is required to read game files from /storage/emulated/0.\n"
                    + "Please grant it in the settings page that just opened.");
            return;
        }
        // Verify readability with a fallback to ContentResolver stream.
        boolean readable = selectedGameFile.canRead();
        if (!readable) {
            log("File.canRead()=false, trying ContentResolver stream for "
                    + selectedGameFile.getAbsolutePath());
            try {
                InputStream in = getContentResolver()
                        .openInputStream(Uri.fromFile(selectedGameFile));
                if (in != null) {
                    in.close();
                    readable = true;
                    log("ContentResolver stream OK for selected game file.");
                }
            } catch (IOException e) {
                log("ContentResolver stream failed: " + e.getMessage());
            }
        }
        if (!readable) {
            showError("Cannot read Era.exe (EACCES permission denied).\n"
                    + "Grant All Files Access and try again.");
            return;
        }
        saveSelectedGamePath(selectedGameFile.getAbsolutePath());
        if (selectedGameDir != null) {
            saveSelectedGameDir(selectedGameDir.getAbsolutePath());
        } else {
            saveSelectedGameDir(selectedGameFile.getParentFile().getAbsolutePath());
        }
        log("Selected game file: " + selectedGameFile.getAbsolutePath());
        log("Selected game dir: " + (selectedGameDir != null
                ? selectedGameDir.getAbsolutePath()
                : selectedGameFile.getParentFile().getAbsolutePath()));
        hideLauncher();
        startGameThread();
    }

    private void startGameThread() {
        new Thread(() -> {
            try {
                Thread.sleep(500);
                runRuntime();
            } catch (Throwable t) {
                Log.e("MainActivity", "runRuntime failed", t);
                showError("Error: " + t.getMessage());
            }
        }).start();
    }

    /**
     * Ensure MANAGE_EXTERNAL_STORAGE (or legacy READ/WRITE permissions) is granted
     * before accessing /storage/emulated/0 directly. On API 30+, launches the
     * system settings page if All Files Access is not yet granted.
     * @return true if storage access is available, false if the user must act first.
     */
    private boolean ensureStorageManager() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            boolean mgr = Environment.isExternalStorageManager();
            log("isExternalStorageManager()=" + mgr);
            if (!mgr) {
                log("MANAGE_EXTERNAL_STORAGE not granted. Opening All Files Access settings...");
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                // Fallback for devices that don't support the package-specific intent
                try {
                    startActivityForResult(intent, REQUEST_MANAGE_STORAGE);
                } catch (Exception e) {
                    Intent fallback = new Intent(
                            Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                    startActivityForResult(fallback, REQUEST_MANAGE_STORAGE);
                }
            }
            return mgr;
        } else {
            boolean rd = checkSelfPermission(
                    android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            boolean wr = checkSelfPermission(
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
            log("Legacy storage permissions: READ=" + rd + " WRITE=" + wr);
            if (!rd || !wr) {
                log("Requesting legacy storage permissions...");
                requestPermissions(
                        new String[]{
                                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        },
                        REQUEST_STORAGE_PERMISSION);
            }
            return rd && wr;
        }
    }

    private String loadSavedGamePath() {
        return prefs.getString(PREFS_GAME_PATH, null);
    }

    private void saveSelectedGamePath(String path) {
        prefs.edit().putString(PREFS_GAME_PATH, path).apply();
    }

    private String loadSavedGameDir() {
        return prefs.getString(PREFS_GAME_DIR, null);
    }

    private void saveSelectedGameDir(String path) {
        prefs.edit().putString(PREFS_GAME_DIR, path).apply();
    }

    /**
     * Map a DocumentsContract document id (e.g. "primary:GraalEra" or
     * "primary:GraalEra/Era.exe") to a real filesystem path under
     * /storage/emulated/0. Returns null for volumes we cannot map.
     */
    private String documentIdToRealPath(String docId) {
        if (docId == null) return null;
        int colon = docId.indexOf(':');
        if (colon < 0) return null;
        String volume = docId.substring(0, colon);
        String rest = docId.substring(colon + 1);
        if (!"primary".equals(volume)) {
            // Non-primary volumes (SD card etc.) cannot be mapped generically here.
            return null;
        }
        String base = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (rest.isEmpty()) {
            return base;
        }
        return base + File.separator + rest;
    }

    /**
     * Resolve a picked Uri to a real filesystem path when possible:
     * file:// URIs, primary-storage document ids, and the _DATA column.
     * Returns null if Android only exposes a content stream.
     */
    private String uriToRealPath(Uri uri) {
        if (uri == null) return null;

        if ("file".equals(uri.getScheme())) {
            String path = uri.getPath();
            if (path != null) return path;
        }

        // Tree or document URIs carry ids like "primary:GraalEra/Era.exe".
        String docId = null;
        try {
            if (DocumentsContract.isTreeUri(uri)) {
                docId = DocumentsContract.getTreeDocumentId(uri);
            } else if (DocumentsContract.isDocumentUri(this, uri)) {
                docId = DocumentsContract.getDocumentId(uri);
            }
        } catch (Exception e) {
            log("Document id lookup failed: " + e.getMessage());
        }
        if (docId != null) {
            String real = documentIdToRealPath(docId);
            if (real != null) return real;
        }

        // Fall back to the _DATA column when available.
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri,
                    new String[]{android.provider.MediaStore.MediaColumns.DATA},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns.DATA);
                if (idx >= 0) {
                    String data = cursor.getString(idx);
                    if (data != null && !data.isEmpty()) return data;
                }
            }
        } catch (Exception e) {
            log("ContentResolver query failed: " + e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
        return null;
    }

    /**
     * Search the picked folder (and one level deep) for Era.exe.
     */
    private File findEraExeInGameDir(File gameDir) {
        if (gameDir == null || !gameDir.exists() || !gameDir.isDirectory()) return null;
        File direct = new File(gameDir, GAME_EXE_NAME);
        if (direct.exists() && direct.isFile()) return direct;
        File[] children = gameDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    File nested = new File(child, GAME_EXE_NAME);
                    if (nested.exists() && nested.isFile()) return nested;
                }
            }
        }
        return null;
    }

    /**
     * Handle an ACTION_OPEN_DOCUMENT_TREE result: persist the permission,
     * resolve to a real path, locate Era.exe inside it, and store both the
     * game dir and the exe path.
     */
    private void handlePickedFolder(Uri uri) {
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception e) {
            log("takePersistableUriPermission failed: " + e.getMessage());
        }
        String real = uriToRealPath(uri);
        if (real == null) {
            log("Could not resolve picked folder to a real path: " + uri);
            showError("Could not resolve the picked folder to a real path.");
            return;
        }
        File folder = new File(real);
        log("Picked game folder: " + folder.getAbsolutePath());
        if (!folder.exists() || !folder.isDirectory()) {
            log("Picked folder does not exist or is not a directory: " + real);
            showError("Picked folder not found:\n" + real);
            return;
        }
        File exe = findEraExeInGameDir(folder);
        if (exe == null) {
            log(GAME_EXE_NAME + " not found in picked folder: " + real);
            showError(GAME_EXE_NAME + " not found in:\n" + real
                    + "\n\nPick the folder that contains " + GAME_EXE_NAME + ".");
            return;
        }
        selectedGameDir = exe.getParentFile();
        selectedGameFile = exe;
        saveSelectedGameDir(selectedGameDir.getAbsolutePath());
        saveSelectedGamePath(exe.getAbsolutePath());
        log("Resolved game dir: " + selectedGameDir.getAbsolutePath());
        log("Resolved Era.exe: " + exe.getAbsolutePath());
    }

    /**
     * Handle an ACTION_OPEN_DOCUMENT result for Era.exe directly: resolve
     * to a real path when possible; otherwise copy Era.exe into
     * /storage/emulated/0/GraalEra/ and use that as the game dir.
     */
    private void handlePickedExe(Uri uri) {
        String real = uriToRealPath(uri);
        if (real != null) {
            File f = new File(real);
            if (f.exists() && f.canRead()) {
                selectedGameFile = f;
                selectedGameDir = f.getParentFile();
                saveSelectedGamePath(real);
                if (selectedGameDir != null) {
                    saveSelectedGameDir(selectedGameDir.getAbsolutePath());
                }
                log("Resolved Era.exe: " + real);
                log("Resolved game dir: "
                        + (selectedGameDir != null ? selectedGameDir.getAbsolutePath() : "?"));
                return;
            }
            // File.canRead() is false — try ContentResolver stream as fallback.
            log("File.canRead()=false for " + real + "; trying ContentResolver stream...");
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in != null) {
                    in.close();
                    selectedGameFile = f;
                    selectedGameDir = f.getParentFile();
                    saveSelectedGamePath(real);
                    if (selectedGameDir != null) {
                        saveSelectedGameDir(selectedGameDir.getAbsolutePath());
                    }
                    log("ContentResolver stream OK for Era.exe: " + real);
                    log("Resolved game dir: "
                            + (selectedGameDir != null ? selectedGameDir.getAbsolutePath() : "?"));
                    return;
                }
            } catch (IOException e) {
                log("ContentResolver stream failed: " + e.getMessage());
            }
        }
        // Content-stream only: copy Era.exe into /storage/emulated/0/GraalEra/.
        String copied = copyUriToStableFile(uri, GAME_EXE_NAME);
        if (copied != null) {
            File f = new File(copied);
            selectedGameFile = f;
            selectedGameDir = f.getParentFile();
            saveSelectedGamePath(copied);
            if (selectedGameDir != null) {
                saveSelectedGameDir(selectedGameDir.getAbsolutePath());
            }
            log("Copied Era.exe to: " + copied);
            log("Resolved game dir: " + selectedGameDir.getAbsolutePath());
        } else {
            log("Failed to copy selected Era.exe: " + uri);
            showError("Could not read the selected " + GAME_EXE_NAME + ".");
            selectedGameFile = null;
            selectedGameDir = null;
        }
    }

    private String copyUriToStableFile(Uri uri, String preferredName) {
        // Gate on storage manager: writing to /storage/emulated/0/GraalEra/ needs All Files Access.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !Environment.isExternalStorageManager()) {
            log("Cannot copy file: MANAGE_EXTERNAL_STORAGE not granted.");
            return null;
        }
        try {
            File destDir = new File(Environment.getExternalStorageDirectory(), GAME_DIR_NAME);
            if (!destDir.exists()) {
                destDir.mkdirs();
            }
            File dest = new File(destDir, preferredName);
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) return null;
            try (FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            in.close();
            dest.setReadable(true, false);
            log("Copied selected game to: " + dest.getAbsolutePath());
            return dest.getAbsolutePath();
        } catch (IOException e) {
            log("Failed to copy selected game file: " + e.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------------
    // Runtime pipeline
    // ---------------------------------------------------------------------

    private void runRuntime() throws Exception {
        // Use the selected game file (from launcher) instead of hardcoded path.
        File exe = selectedGameFile;
        if (exe == null || !exe.exists()) {
            // Fall back to default location
            exe = new File(
                    Environment.getExternalStorageDirectory(),
                    GAME_DIR_NAME + "/" + GAME_EXE_NAME);
        }
        File gameDir = exe.getParentFile();

        // Reset trigger: wipe runtime files if reset_runtime.txt exists, or if the
        // launcher's "Reset Prefix / Re-extract" button set resetRuntimeRequested.
        // After wiping, fall through so the extraction + Wine prefix initialization
        // below re-creates everything cleanly (no APK reinstall needed).
        File resetTrigger = new File(gameDir, RESET_TRIGGER_NAME);
        if (resetTrigger.exists() || resetRuntimeRequested) {
            if (resetRuntimeRequested) {
                log("Reset Prefix / Re-extract requested from the launcher.");
            } else {
                log("Reset trigger detected: " + resetTrigger.getAbsolutePath());
            }
            resetRuntimeRequested = false;
            wipeRuntime();
            if (resetTrigger.exists()) {
                resetTrigger.delete();
            }
            log("Runtime wiped. Re-extracting rootfs and re-initializing the Wine prefix...");
            // Fall through: prepareRootfs()/prepareWinePrefix() below will re-extract
            // and re-create the prefix from scratch.
        }

        log("Game directory: " + gameDir.getAbsolutePath());

        if (!gameDir.exists()) {
            showError("GAME FILES MISSING\n\n"
                    + "Copy your game files to:\n" + gameDir.getAbsolutePath() + "\n\n"
                    + "Required: " + GAME_EXE_NAME + " and data files");
            return;
        }

        if (!exe.exists()) {
            showError(GAME_EXE_NAME + " not found in:\n" + gameDir.getAbsolutePath());
            return;
        }
        log("Found " + GAME_EXE_NAME + ": " + exe.getAbsolutePath());

        // Wrap entire pipeline in try/catch to log full stack trace.
        try {
            // 1) Runtime extraction (rootfs + DXVK).
            File rootfsDir = prepareRootfs();

            // 2) Prepare Box64 runtime (jniLibs).
            File box64 = prepareBox64FromJniLibs();

            // 3) Initialize WINEPREFIX and install DXVK (guarded against double-run).
            File winePrefix = prepareWinePrefix(rootfsDir, box64);

            // 4) Start the X11 display server on DISPLAY=:0.
            startXServer(rootfsDir, box64);

            // 5) Launch the game.
            launchGame(box64, rootfsDir, winePrefix, exe);
        } catch (Throwable t) {
            Log.e("MainActivity", "Runtime error", t);
            String stackTrace = android.util.Log.getStackTraceString(t);
            showError("Runtime error:\n" + t.getMessage() + "\n\n" + stackTrace);
            log("Stack trace:\n" + stackTrace);
            // Flush the full log to logsEra.txt whenever the runtime throws, so the
            // failure (e.g. libbox64.so error=2) is captured without pressing Save Logs.
            flushLogsToLogsEra();
        }
    }

    /**
     * Launcher action ("Reset Prefix / Re-extract"): wipe the runtime (rootfs +
     * wineprefix) and re-run the whole pipeline from scratch - re-extraction from
     * assets, Wine prefix initialization (wineboot), and game launch - without
     * reinstalling the APK. Consumed by runRuntime() via resetRuntimeRequested.
     */
    private void resetRuntimeAndRerun() {
        log("=== Reset Prefix / Re-extract requested ===");
        resetRuntimeRequested = true;
        hideLauncher();
        new Thread(() -> {
            try {
                Thread.sleep(300);
                runRuntime();
            } catch (Throwable t) {
                Log.e("MainActivity", "Reset/re-extract failed", t);
                String stackTrace = android.util.Log.getStackTraceString(t);
                showError("Reset / re-extract failed:\n" + t.getMessage()
                        + "\n\n" + stackTrace);
                log("Reset / re-extract failed:\n" + stackTrace);
                flushLogsToLogsEra();
            }
        }, "ResetRuntime").start();
    }

    private void wipeRuntime() {
        log("Wiping runtime files (rootfs + wineprefix)...");
        File rootfsDir = new File(getFilesDir(), "rootfs");
        File winePrefix = new File(getFilesDir(), "wineprefix");
        deleteDirectory(rootfsDir);
        deleteDirectory(winePrefix);
        winePrefixDone = false;
        log("Runtime files wiped.");
    }

    private boolean deleteDirectory(File dir) {
        if (dir == null || !dir.exists()) return true;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    deleteDirectory(f);
                } else {
                    f.delete();
                }
            }
        }
        return dir.delete();
    }

    private File prepareRootfs() throws IOException {
        File rootfsDir = new File(getFilesDir(), "rootfs");
        File wineMarker = new File(rootfsDir, "opt/wine/bin/wine");

        if (wineMarker.exists()) {
            log("rootfs already extracted: " + rootfsDir.getAbsolutePath());
            return rootfsDir;
        }

        log("Extracting rootfs (Wine + X11)...");

        // Verify asset exists and log its size.
        if (!assetExists(ROOTFS_ASSET)) {
            throw new IOException("Missing asset " + ROOTFS_ASSET
                    + "\nAvailable assets in getAssets():\n" + listAvailableAssets()
                    + "(the CI workflow converts rootfs.tzst -> rootfs.tar)");
        }

        try {
            TarExtractor.extract(getAssets(), ROOTFS_ASSET, rootfsDir, this::log);
        } catch (Throwable t) {
            String stackTrace = android.util.Log.getStackTraceString(t);
            log("Rootfs extraction failed:\n" + stackTrace);
            throw new IOException("Failed to extract " + ROOTFS_ASSET + ": " + t.getMessage(), t);
        }
        log("Rootfs extraction complete. Setting executable bits on binaries...");

        // Set executable on all binaries in bin/ and lib/ directories recursively.
        setExecutableRecursive(rootfsDir);

        // Also chmod 755 on key directories.
        chmodDirectory(new File(rootfsDir, "bin"), "755");
        chmodDirectory(new File(rootfsDir, "lib"), "755");
        chmodDirectory(new File(rootfsDir, "usr/bin"), "755");
        chmodDirectory(new File(rootfsDir, "usr/lib"), "755");
        chmodDirectory(new File(rootfsDir, "opt/wine/bin"), "755");
        chmodDirectory(new File(rootfsDir, "opt/wine64/bin"), "755");

        log("rootfs extracted to " + rootfsDir.getAbsolutePath());
        return rootfsDir;
    }

    private void setExecutableRecursive(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                setExecutableRecursive(f);
            } else {
                String name = f.getName().toLowerCase();
                String path = f.getAbsolutePath();
                if (name.endsWith(".so")
                        || path.contains("/bin/")
                        || path.contains("/lib/")
                        || name.endsWith(".bin")) {
                    f.setExecutable(true, false);
                }
            }
        }
    }

    private void chmodDirectory(File dir, String mode) {
        if (!dir.exists()) {
            return;
        }
        try {
            Process chmod = new ProcessBuilder("chmod", "-R", mode,
                    dir.getAbsolutePath()).start();
            chmod.waitFor();
            log("chmod " + mode + " " + dir.getAbsolutePath());
        } catch (IOException | InterruptedException e) {
            log("chmod " + dir.getAbsolutePath() + " failed: " + e.getMessage());
        }
    }

    private File prepareWinePrefix(File rootfsDir, File box64) throws Exception {
        // Guard against double initialization.
        if (winePrefixDone) {
            log("WINEPREFIX already initialized (skipping duplicate).");
            return new File(getFilesDir(), "wineprefix");
        }

        winePrefixLock.lock();
        try {
            if (winePrefixDone) {
                log("WINEPREFIX already initialized (skipping duplicate).");
                return new File(getFilesDir(), "wineprefix");
            }

            File winePrefix = new File(getFilesDir(), "wineprefix");
            File initializedMarker = new File(winePrefix, ".initialized");
            File driveC = new File(winePrefix, "drive_c");

            if (initializedMarker.exists() && driveC.exists()) {
                log("WINEPREFIX already exists: " + winePrefix.getAbsolutePath());
                winePrefixDone = true;
                return winePrefix;
            }

            // Dynamically discover wineboot inside rootfs (up to 5 levels deep).
            File wineboot = findWineBinary(rootfsDir, "wineboot", MAX_SEARCH_DEPTH);
            // Fallback: if wineboot is not a standalone binary, try running it via "wine wineboot".
            File wineBinForWineboot = null;
            if (wineboot == null) {
                log("wineboot not found as standalone binary; will try 'wine wineboot' instead.");
                wineBinForWineboot = findWineBinary(rootfsDir, "wine", MAX_SEARCH_DEPTH);
                if (wineBinForWineboot == null) {
                    throw new IOException("wineboot AND wine not found in rootfs: "
                            + rootfsDir.getAbsolutePath()
                            + "\nRootfs directory tree (top " + MAX_TREE_DEPTH + " levels):\n"
                            + printDirectoryTree(rootfsDir, MAX_TREE_DEPTH));
                }
            }

            if (wineboot != null) {
                log("Using wineboot: " + wineboot.getAbsolutePath());
            } else {
                log("Using 'wine wineboot' to initialize WINEPREFIX via: "
                        + wineBinForWineboot.getAbsolutePath());
            }

            if (!winePrefix.exists()) {
                winePrefix.mkdirs();
            }

            String libPath = joinPaths(collectLibrarySearchPaths(rootfsDir, new String[0]));

            // Determine WINEDLLOVERRIDES based on DXVK availability.
            String winedllOverrides = determineWineDllOverrides();

            // Clean Wine environment before running wineboot:
            // WINEPREFIX, WINEARCH, WINEDEBUG, DISPLAY=:0, HOME, TMPDIR (+ library path).
            File wineserver = detectWineserver(rootfsDir);
            Map<String, String> wineEnv = new LinkedHashMap<>(System.getenv());
            applyWineRuntimeEnvironment(wineEnv, rootfsDir, winePrefix,
                    "win64".equals(detectWineArch(rootfsDir)));
            wineEnv.put("LD_LIBRARY_PATH", libPath);
            wineEnv.put("BOX64_LD_LIBRARY_PATH", libPath);
            wineEnv.put("WINEDLLOVERRIDES", winedllOverrides);
            String[] envArr = envMapToArray(wineEnv);

            if (wineserver != null) {
                log("wineserver available at " + wineserver.getAbsolutePath()
                        + " (Wine will use it automatically).");
            }

            // Run wineboot (standalone) or "wine wineboot" (via wine itself).
            // Note: the working directory (winePrefix) is mkdirs()'d by runCommand
            // before ProcessBuilder.start() runs.
            if (wineboot != null) {
                runCommand(box64, wineboot, winePrefix, envArr);
            } else {
                runCommand(box64, wineBinForWineboot, winePrefix, envArr,
                        new String[]{"wineboot"});
            }

            // Mark initialization complete.
            try {
                if (!initializedMarker.createNewFile()) {
                    log("Could not create WINEPREFIX .initialized marker.");
                }
            } catch (IOException e) {
                log("Could not write WINEPREFIX marker: " + e.getMessage());
            }

            winePrefixDone = true;
            log("WINEPREFIX initialized at " + winePrefix.getAbsolutePath());
            return winePrefix;
        } finally {
            winePrefixLock.unlock();
        }
    }

    private String determineWineDllOverrides() {
        // Check if DXVK DLLs were installed into the prefix.
        File winePrefix = new File(getFilesDir(), "wineprefix");
        File system32 = new File(winePrefix, "drive_c/windows/system32");
        boolean dxvkPresent = new File(system32, "d3d11.dll").exists()
                || new File(system32, "dxgi.dll").exists();

        if (dxvkPresent) {
            return "d3d9,d3d11,dxgi=n,b";
        } else {
            log("DXVK DLLs not found in prefix; falling back to WineD3D.");
            return ""; // Let Wine use its built-in WineD3D
        }
    }

    private File findWineBinary(File rootfs, String name, int maxDepth) {
        List<File> found = new ArrayList<>();
        findWineBinaryRecursive(rootfs, name, 0, maxDepth, found);
        if (!found.isEmpty()) {
            for (File f : found) {
                log("Found " + name + ": " + f.getAbsolutePath());
            }
            return found.get(0);
        }
        return null;
    }

    private void findWineBinaryRecursive(File dir, String name, int depth,
                                         int maxDepth, List<File> found) {
        if (depth > maxDepth || dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                findWineBinaryRecursive(f, name, depth + 1, maxDepth, found);
            } else if (f.getName().equalsIgnoreCase(name)) {
                found.add(f);
            }
        }
    }

    private String printDirectoryTree(File root, int maxDepth) {
        StringBuilder sb = new StringBuilder();
        printDirectoryTreeRecursive(root, "", 0, maxDepth, sb);
        return sb.toString();
    }

    private void printDirectoryTreeRecursive(File dir, String indent, int depth,
                                             int maxDepth, StringBuilder sb) {
        if (depth > maxDepth || dir == null || !dir.exists() || !dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) {
            sb.append(indent).append("(unreadable)\n");
            return;
        }
        Arrays.sort(files);
        int shown = 0;
        for (File f : files) {
            if (shown++ > 50) {
                sb.append(indent).append("  ... (more entries) ...\n");
                break;
            }
            sb.append(indent).append(f.isDirectory() ? "[" : " ").append(f.getName());
            if (f.isDirectory()) sb.append("]");
            sb.append("\n");
            if (f.isDirectory() && depth < maxDepth) {
                printDirectoryTreeRecursive(f, indent + "  ", depth + 1, maxDepth, sb);
            }
        }
    }

    private void installDxvk(File rootfsDir, File winePrefix) throws IOException {
        File dxvkDir = new File(getFilesDir(), "dxvk");
        File system32 = new File(winePrefix, "drive_c/windows/system32");
        File syswow64 = new File(winePrefix, "drive_c/windows/syswow64");

        File marker = new File(dxvkDir, ".installed");
        if (marker.exists()) {
            log("DXVK already installed.");
            return;
        }

        if (!assetExists(DXVK_ASSET)) {
            log("WARNING: " + DXVK_ASSET + " not in assets; skipping DXVK install "
                    + "(falling back to WineD3D).");
            return;
        }

        log("Extracting DXVK...");
        try {
            TarExtractor.extract(getAssets(), DXVK_ASSET, dxvkDir, this::log);
        } catch (Throwable t) {
            String stackTrace = android.util.Log.getStackTraceString(t);
            log("DXVK extraction failed:\n" + stackTrace);
            throw new IOException("Failed to extract " + DXVK_ASSET + ": " + t.getMessage(), t);
        }

        // Find the DXVK DLLs (they live in the archive's x64/x32 dirs).
        File x64 = findFile(dxvkDir, "d3d11.dll", true);
        File x32 = findFile(dxvkDir, "d3d11.dll", false);
        if (x64 == null) {
            log("WARNING: DXVK DLLs not found under " + dxvkDir.getAbsolutePath());
            return;
        }

        File x64Dir = x64.getParentFile();
        File x32Dir = x32 != null ? x32.getParentFile() : x64Dir;

        copyDll(x64Dir, "d3d9.dll", system32);
        copyDll(x64Dir, "d3d10core.dll", system32);
        copyDll(x64Dir, "d3d11.dll", system32);
        copyDll(x64Dir, "dxgi.dll", system32);

        if (syswow64.exists() || x32Dir != null) {
            copyDll(x32Dir, "d3d9.dll", syswow64);
            copyDll(x32Dir, "d3d10core.dll", syswow64);
            copyDll(x32Dir, "d3d11.dll", syswow64);
            copyDll(x32Dir, "dxgi.dll", syswow64);
        }

        try {
            if (!marker.createNewFile()) {
                log("Could not create DXVK marker file.");
            }
        } catch (IOException e) {
            log("Could not write DXVK marker: " + e.getMessage());
        }
        log("DXVK installed into prefix.");
    }

    private void startXServer(File rootfsDir, File box64) {
        // The X server is provided by the Winlator native layer (libwinlator.so)
        // and/or a binary inside the rootfs. Try to locate a standalone X server
        // binary first; otherwise log that DISPLAY=:0 is set and Wine will use
        // the native X server.
        List<String> candidates = new ArrayList<>();
        candidates.add("usr/bin/Xorg");
        candidates.add("usr/bin/Xlorie");
        candidates.add("usr/bin/Xvfb");
        candidates.add("usr/bin/Xephyr");
        candidates.add("usr/local/bin/Xorg");
        candidates.add("usr/local/bin/Xlorie");

        for (String rel : candidates) {
            File xBin = new File(rootfsDir, rel);
            if (xBin.exists()) {
                log("Starting X server: " + xBin.getAbsolutePath());
                try {
                    List<String> cmd = new ArrayList<>();
                    cmd.add(absPath(box64));
                    cmd.add(xBin.getAbsolutePath());
                    cmd.add(":0");
                    // startDetached retries via the dynamic linker when the plain
                    // exec of libbox64.so fails with error=2 (missing PT_INTERP).
                    startDetached(cmd, rootfsDir, new String[]{"DISPLAY=:0"});
                    log("X server launched on DISPLAY=:0");
                    return;
                } catch (IOException e) {
                    log("Failed to start X server: " + e.getMessage());
                }
            }
        }

        log("No standalone X server binary found in rootfs; using native Winlator "
                + "X server on DISPLAY=:0.");
    }

    private void launchGame(File box64, File rootfsDir, File winePrefix, File exe)
            throws Exception {
        // Auto-detect wine / wine64 / wineserver inside the rootfs.
        File wineBin = detectWineBinary(rootfsDir);
        if (!wineBin.exists()) {
            // Fall back to a recursive search for plain "wine".
            File alt = findWineBinary(rootfsDir, "wine", MAX_SEARCH_DEPTH);
            if (alt != null) wineBin = alt;
        }
        if (!wineBin.exists()) {
            wineBin = new File(rootfsDir, "opt/wine/bin/wine");
        }
        if (!wineBin.exists()) {
            throw new IOException("Wine not found in rootfs. Searched up to "
                    + MAX_SEARCH_DEPTH + " levels deep.\n"
                    + "Rootfs directory tree (top " + MAX_TREE_DEPTH + " levels):\n"
                    + printDirectoryTree(rootfsDir, MAX_TREE_DEPTH));
        }
        File wineserver = detectWineserver(rootfsDir);
        String wineArch = detectWineArch(rootfsDir);
        boolean is64Bit = "win64".equals(wineArch);

        // The working directory (game dir) must exist before ProcessBuilder.start().
        File exeDir = ensureWorkingDir(exe.getParentFile());
        ensureWorkingDir(new File(getFilesDir(), "tmp"));

        log("Launching " + GAME_EXE_NAME + " via Box64 + Wine...");
        log("Box64: " + absPath(box64));
        log("Wine: " + wineBin.getAbsolutePath() + " (WINEARCH=" + wineArch + ")");
        log("wineserver: " + (wineserver != null ? wineserver.getAbsolutePath() : "<not found>"));
        log("WINEPREFIX: " + absPath(winePrefix));

        String libPath = joinPaths(collectLibrarySearchPaths(rootfsDir, new String[0]));

        // Determine WINEDLLOVERRIDES (DXVK if available, else WineD3D).
        String winedllOverrides = determineWineDllOverrides();

        List<String> cmd = new ArrayList<>();
        cmd.add(absPath(box64));
        cmd.add(wineBin.getAbsolutePath());
        cmd.add(exe.getAbsolutePath());

        // Clean Wine environment before launching Era.exe:
        // WINEPREFIX, WINEARCH, WINEDEBUG, DISPLAY=:0, HOME, TMPDIR.
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        applyWineRuntimeEnvironment(env, rootfsDir, winePrefix, is64Bit);
        env.put("LD_LIBRARY_PATH", libPath);
        env.put("BOX64_LD_LIBRARY_PATH", libPath);
        env.put("WINEDLLOVERRIDES", winedllOverrides);
        env.put("BOX64_NOBANNER", "0");
        env.put("BOX64_LOG", "0");
        env.put("MESA_GL_VERSION_OVERRIDE", "4.5");
        env.put("SDL_AUDIODRIVER", "openslES");
        env.put("BOX64_DYNAREC", "1");
        String[] envArr = envMapToArray(env);

        // launchAndLog prints the full stdout, stderr and exit code, retries via the
        // dynamic linker on error=2, and flushes logsEra.txt on non-zero exit.
        int exitCode = launchAndLog(cmd, exeDir, envArr, "Era.exe (DXVK)");
        if (exitCode != 0) {
            log("Era.exe exited with code " + exitCode
                    + "; retrying with WineD3D (no DLL overrides)...");
            Map<String, String> env2 = new LinkedHashMap<>(System.getenv());
            applyWineRuntimeEnvironment(env2, rootfsDir, winePrefix, is64Bit);
            env2.put("LD_LIBRARY_PATH", libPath);
            env2.put("BOX64_LD_LIBRARY_PATH", libPath);
            env2.put("WINEDLLOVERRIDES", ""); // WineD3D fallback
            env2.put("BOX64_NOBANNER", "0");
            env2.put("BOX64_LOG", "0");
            env2.put("MESA_GL_VERSION_OVERRIDE", "4.5");
            env2.put("SDL_AUDIODRIVER", "openslES");
            env2.put("BOX64_DYNAREC", "1");
            String[] envArr2 = envMapToArray(env2);

            int exitCode2 = launchAndLog(cmd, exeDir, envArr2, "Era.exe (WineD3D fallback)");
            log("Era.exe (WineD3D fallback) exited with code: " + exitCode2);
        }
    }

    private void scheduleHideLogOverlay() {
        runOnUiThread(() -> logScroll.postDelayed(() -> {
            logScroll.setVisibility(android.view.View.GONE);
        }, 15000));
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private void forwardTouch(float x, float y, int action) {
        Log.d("MainActivity", "touch x=" + x + " y=" + y + " action=" + action);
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
            showError("Native init error: " + t.getMessage());
        }
    }

    private File prepareBox64FromJniLibs() {
        String nativeLibDir = getApplicationInfo().nativeLibraryDir;
        File box64 = new File(nativeLibDir, "libbox64.so");

        log("Box64 native library dir: " + nativeLibDir);
        log("Box64 path: " + box64.getAbsolutePath());
        log("Box64 exists: " + box64.exists());
        log("Box64 executable: " + box64.canExecute());

        if (box64.exists() && !box64.canExecute()) {
            log("Box64 not executable, attempting chmod 755...");
            try {
                Process chmodProc = new ProcessBuilder("chmod", "755",
                        box64.getAbsolutePath()).start();
                int result = chmodProc.waitFor();
                log("chmod 755 result: " + result);
            } catch (IOException | InterruptedException e) {
                log("chmod failed: " + e.getMessage());
            }
            log("Box64 executable after chmod: " + box64.canExecute());
        }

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
                    "libbox64.so not found in nativeLibraryDir: " + nativeLibDir
                            + "\nEnsure libbox64.so is packaged in src/main/jniLibs/arm64-v8a/");
        }
        if (!box64.canExecute()) {
            throw new IllegalStateException(
                    "libbox64.so exists but is not executable after chmod: "
                            + box64.getAbsolutePath());
        }
        return box64;
    }

    // ---------------------------------------------------------------------
    // Command execution helpers
    // ---------------------------------------------------------------------

    /**
     * Ensures |dir| exists (mkdirs) so ProcessBuilder.start() does not fail with
     * ENOENT / error=2 when the working directory (e.g. the Wine prefix) is
     * missing. Returns |dir| unchanged (may be null).
     */
    private File ensureWorkingDir(File dir) {
        if (dir == null) return null;
        if (!dir.exists()) {
            dir.mkdirs();
            log("Created working directory: " + dir.getAbsolutePath());
        }
        return dir;
    }

    private static String absPath(File f) {
        return f == null ? "null" : f.getAbsolutePath();
    }

    private static String joinCommand(List<String> cmd) {
        StringBuilder sb = new StringBuilder();
        if (cmd != null) {
            for (int i = 0; i < cmd.size(); i++) {
                if (i > 0) sb.append(" ");
                sb.append(String.valueOf(cmd.get(i)));
            }
        }
        return sb.toString();
    }

    /**
     * Flushes the crash-safe log buffer to logsEra.txt. Called whenever any
     * command exits non-zero or throws, so failures are captured without the
     * user having to press "Save Logs".
     */
    private void flushLogsToLogsEra() {
        try {
            if (logWriter != null) {
                logWriter.flush();
            }
        } catch (Throwable ignored) {
            // best-effort diagnostics; ignore
        }
        saveLogsToDownload(false);
    }

    // ---------------------------------------------------------------------
    // ELF diagnostics (error=2 when executing libbox64.so)
    // ---------------------------------------------------------------------

    /**
     * Reads the PT_INTERP interpreter path from an ELF64 little-endian file
     * (e.g. libbox64.so). Pure-Java implementation so it works on device where
     * readelf/strings are not available. Returns null when the file is not a
     * parseable ELF or has no PT_INTERP segment.
     */
    private String readElfInterpreter(File file) {
        if (file == null || !file.exists() || file.length() < 64) return null;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] eh = new byte[64];
            raf.readFully(eh);
            if ((eh[0] & 0xFF) != 0x7F || eh[1] != 'E' || eh[2] != 'L' || eh[3] != 'F') {
                return null;
            }
            if ((eh[4] & 0xFF) != 2) return null; // ELFCLASS64 only
            if ((eh[5] & 0xFF) != 1) return null; // ELFDATA2LSB only
            ByteBuffer bb = ByteBuffer.wrap(eh).order(ByteOrder.LITTLE_ENDIAN);
            long phoff = bb.getLong(32);
            int phentsize = bb.getShort(54) & 0xFFFF;
            int phnum = bb.getShort(56) & 0xFFFF;
            for (int i = 0; i < phnum; i++) {
                byte[] ph = new byte[phentsize];
                raf.seek(phoff + (long) i * phentsize);
                raf.readFully(ph);
                ByteBuffer pb = ByteBuffer.wrap(ph).order(ByteOrder.LITTLE_ENDIAN);
                int type = pb.getInt(0);
                if (type != 3) continue; // PT_INTERP == 3
                long off = pb.getLong(8);
                long sz = pb.getLong(32);
                if (off < 0 || sz <= 0 || off + sz > file.length()) continue;
                raf.seek((int) off);
                byte[] s = new byte[(int) sz];
                raf.readFully(s);
                return new String(s, StandardCharsets.US_ASCII).trim();
            }
        } catch (Exception ignored) {
            // Best-effort diagnostics; fall through to null.
        }
        return null;
    }

    /**
     * Fallback PT_INTERP lookup via an external readelf when that tool exists on
     * the device (rare on stock Android, but harmless to try).
     */
    private String readElfInterpreterViaReadelf(File file) {
        if (file == null || !file.exists()) return null;
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/readelf", "-l", file.getAbsolutePath())
                    .redirectErrorStream(true).start();
            String out = readAll(p.getInputStream());
            p.waitFor();
            String marker = "Requesting program interpreter:";
            int idx = out.indexOf(marker);
            if (idx >= 0) {
                String rest = out.substring(idx + marker.length()).trim();
                int end = rest.indexOf(']');
                if (end > 0) return rest.substring(0, end).trim();
            }
        } catch (Exception ignored) {
            // readelf not present; pure-Java parsing above is authoritative.
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                    // already exited
                }
            }
        }
        return null;
    }

    private static String readAll(InputStream in) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append("\n");
            }
        } catch (IOException ignored) {
            // partial output is still useful
        }
        return sb.toString();
    }

    private String findElfInterpreter(File file) {
        String interp = readElfInterpreter(file);
        if (interp != null && !interp.isEmpty()) return interp;
        return readElfInterpreterViaReadelf(file);
    }

    /**
     * Locates a usable dynamic linker to launch glibc-built binaries through.
     * Checks, in order: the ELF's own PT_INTERP path (if it exists), then the
     * glibc linker shipped inside the extracted rootfs
     * (usr/lib/ld-linux-aarch64.so.1 etc.), /lib/ld-linux-aarch64.so.1, and only
     * as a last resort /system/bin/linker64 (Android's bionic linker, which cannot
     * load glibc binaries such as libbox64.so).
     */
    private File findDynamicLinker(File rootfsDir, String elfInterpreter) {
        List<File> candidates = new ArrayList<>();
        if (elfInterpreter != null && !elfInterpreter.isEmpty()) {
            candidates.add(new File(elfInterpreter));
        }
        // The rootfs glibc linker must win over /system/bin/linker64: libbox64.so
        // is glibc-linked (needs libc.so.6 / GLIBC_* symbols), which the Android
        // bionic linker cannot satisfy.
        if (rootfsDir != null) {
            candidates.add(new File(rootfsDir, "usr/lib/ld-linux-aarch64.so.1"));
            candidates.add(new File(rootfsDir, "lib/ld-linux-aarch64.so.1"));
            candidates.add(new File(rootfsDir, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"));
        }
        candidates.add(new File("/lib/ld-linux-aarch64.so.1"));
        candidates.add(new File("/system/bin/linker64"));
        candidates.add(new File("/system/lib64/ld-linux-aarch64.so.1"));
        for (File c : candidates) {
            if (c.exists()) {
                log("Dynamic linker found: " + c.getAbsolutePath());
                return c;
            }
        }
        log("No usable dynamic linker found (checked PT_INTERP, rootfs "
                + "usr/lib/ld-linux-aarch64.so.1, /lib/ld-linux-aarch64.so.1, "
                + "/system/bin/linker64).");
        return null;
    }

    /**
     * Collects the library search paths used for logging and for the dynamic
     * linker (--library-path) / LD_LIBRARY_PATH / BOX64_LD_LIBRARY_PATH: paths
     * already present in |env|, applicationInfo.nativeLibraryDir,
     * rootfs/usr/lib, rootfs/lib/aarch64-linux-gnu, rootfs/opt/wine/lib, ...
     */
    private List<String> collectLibrarySearchPaths(File rootfsDir, String[] env) {
        List<String> paths = new ArrayList<>();
        if (env != null) {
            for (String kv : env) {
                if (kv == null) continue;
                if (kv.startsWith("LD_LIBRARY_PATH=")
                        || kv.startsWith("BOX64_LD_LIBRARY_PATH=")) {
                    int eq = kv.indexOf('=');
                    for (String part : kv.substring(eq + 1).split(":")) {
                        if (!part.isEmpty() && !paths.contains(part)) {
                            paths.add(part);
                        }
                    }
                }
            }
        }
        String nativeLibDir = safeNativeLibraryDir();
        if (!"<unavailable>".equals(nativeLibDir) && !"null".equals(nativeLibDir)
                && !paths.contains(nativeLibDir)) {
            paths.add(nativeLibDir);
        }
        if (rootfsDir != null) {
            String base = rootfsDir.getAbsolutePath();
            String[] rel = {
                    "usr/lib",
                    "lib/aarch64-linux-gnu",
                    "usr/lib/aarch64-linux-gnu",
                    "lib",
                    "opt/wine/lib",
                    "opt/wine/lib/wine"
            };
            for (String r : rel) {
                String p = base + "/" + r;
                if (!paths.contains(p)) paths.add(p);
            }
        }
        return paths;
    }

    private static String joinPaths(List<String> paths) {
        StringBuilder sb = new StringBuilder();
        if (paths != null) {
            for (int i = 0; i < paths.size(); i++) {
                if (i > 0) sb.append(":");
                sb.append(String.valueOf(paths.get(i)));
            }
        }
        return sb.toString();
    }

    private String safeNativeLibraryDir() {
        try {
            String d = getApplicationInfo().nativeLibraryDir;
            return d == null ? "null" : d;
        } catch (Exception e) {
            return "<unavailable>";
        }
    }

    /**
     * Logs ELF/library diagnostics after a failed ProcessBuilder.start()
     * (e.g. error=2 / ENOENT from a missing PT_INTERP interpreter).
     */
    private void logLaunchFailureDiagnostics(File program, File guest, File cwd,
                                             String[] env, IOException cause) {
        File rootfsDir = new File(getFilesDir(), "rootfs");
        log("--- launch failure diagnostics ---");
        if (cause != null) {
            log("IOException: " + cause.getMessage());
        }
        log("program: " + absPath(program)
                + " exists=" + (program != null && program.exists())
                + " executable=" + (program != null && program.canExecute())
                + " size=" + (program != null && program.exists() ? program.length() : 0));
        log("guest/binary: " + absPath(guest)
                + " exists=" + (guest != null && guest.exists()));
        log("cwd: " + absPath(cwd) + " exists=" + (cwd != null && cwd.exists()));
        if (program != null && program.exists()) {
            String interp = findElfInterpreter(program);
            if (interp == null) {
                log("ELF interpreter (PT_INTERP) of " + program.getName()
                        + ": <unknown / not an ELF64 binary>");
            } else {
                log("ELF interpreter (PT_INTERP) of " + program.getName() + ": " + interp
                        + " exists=" + new File(interp).exists());
            }
        }
        log("/system/bin/linker64 exists=" + new File("/system/bin/linker64").exists()
                + ", /lib/ld-linux-aarch64.so.1 exists="
                + new File("/lib/ld-linux-aarch64.so.1").exists());
        if (guest != null && guest.exists()) {
            String guestInterp = findElfInterpreter(guest);
            if (guestInterp != null) {
                log("ELF interpreter (PT_INTERP) of " + guest.getName()
                        + ": " + guestInterp);
            }
        }
        List<String> libPaths = collectLibrarySearchPaths(rootfsDir, env);
        log("Library search paths (LD_LIBRARY_PATH / BOX64_LD_LIBRARY_PATH): "
                + joinPaths(libPaths));
        log("applicationInfo.nativeLibraryDir=" + safeNativeLibraryDir());
        log("rootfsDir=" + rootfsDir.getAbsolutePath() + " exists=" + rootfsDir.exists());
        log("--- end launch failure diagnostics ---");
    }

    // ---------------------------------------------------------------------
    // Process start + output capture
    // ---------------------------------------------------------------------

    /** Starts |cmd| in |cwd| with the given KEY=value |env| entries. */
    private Process startProcess(List<String> cmd, File cwd, String[] env) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) {
            pb.directory(cwd);
        }
        pb.redirectErrorStream(false);
        if (env != null) {
            for (String kv : env) {
                if (kv == null) continue;
                int idx = kv.indexOf('=');
                if (idx > 0) {
                    pb.environment().put(kv.substring(0, idx), kv.substring(idx + 1));
                }
            }
        }
        return pb.start();
    }

    /**
     * Retries a failed launch through the dynamic linker:
     *   &lt;linker&gt; --library-path &lt;libs&gt; &lt;original command...&gt;
     * This is required when libbox64.so's PT_INTERP points at a path that does
     * not exist on the device (e.g. /data/data/com.winlator/files/rootfs/lib/
     * ld-linux-aarch64.so.1), which makes execve fail with error=2 / ENOENT.
     * Returns null when no usable linker is found.
     */
    private Process startProcessViaDynamicLinker(List<String> cmd, File cwd, String[] env)
            throws IOException {
        if (cmd == null || cmd.isEmpty()) return null;
        File rootfsDir = new File(getFilesDir(), "rootfs");
        File program = null;
        try {
            program = new File(cmd.get(0));
        } catch (Exception ignored) {
            // fall through with program == null
        }
        String interp = program != null ? findElfInterpreter(program) : null;
        File linker = findDynamicLinker(rootfsDir, interp);
        if (linker == null) {
            log("Cannot retry via dynamic linker: no usable linker found.");
            return null;
        }
        List<String> libPaths = collectLibrarySearchPaths(rootfsDir, env);
        String libPath = joinPaths(libPaths);
        List<String> newCmd = new ArrayList<>();
        newCmd.add(linker.getAbsolutePath());
        newCmd.add("--library-path");
        newCmd.add(libPath);
        newCmd.addAll(cmd);
        log("Retrying via dynamic linker: " + joinCommand(newCmd));
        // Merge the library search path into the environment as well, so nested
        // loaders (Box64's own LD_LIBRARY_PATH handling) also find the glibc libs.
        List<String> merged = new ArrayList<>();
        boolean hasLd = false;
        boolean hasBox = false;
        if (env != null) {
            for (String kv : env) {
                if (kv == null) continue;
                if (kv.startsWith("LD_LIBRARY_PATH=")) hasLd = true;
                if (kv.startsWith("BOX64_LD_LIBRARY_PATH=")) hasBox = true;
                merged.add(kv);
            }
        }
        if (!hasLd) merged.add("LD_LIBRARY_PATH=" + libPath);
        if (!hasBox) merged.add("BOX64_LD_LIBRARY_PATH=" + libPath);
        return startProcess(newCmd, cwd, merged.toArray(new String[0]));
    }

    /**
     * Starts a long-running child (e.g. the X server) without waiting for it to exit.
     * On an IOException from start() (e.g. error=2 from a missing PT_INTERP
     * interpreter), logs ELF/library diagnostics and retries through the dynamic
     * linker, exactly like launchAndLog().
     */
    private Process startDetached(List<String> cmd, File cwd, String[] env) throws IOException {
        ensureWorkingDir(cwd);
        try {
            return startProcess(cmd, cwd, env);
        } catch (IOException e) {
            log("start() failed for [" + joinCommand(cmd) + "]: " + e.getMessage());
            File program = cmd.isEmpty() ? null : new File(cmd.get(0));
            File guest = cmd.size() > 1 ? new File(cmd.get(1)) : null;
            logLaunchFailureDiagnostics(program, guest, cwd, env, e);
            Process viaLinker = null;
            try {
                viaLinker = startProcessViaDynamicLinker(cmd, cwd, env);
            } catch (IOException e2) {
                log("Dynamic linker retry also failed: " + e2.getMessage());
            }
            if (viaLinker == null) {
                flushLogsToLogsEra();
                throw e;
            }
            log("Dynamic linker retry started for [" + joinCommand(cmd) + "].");
            return viaLinker;
        }
    }

    /**
     * Runs |p| to completion, printing every stdout line, every stderr line and
     * the exit code to the log. Returns the exit code.
     */
    private int executeAndLog(Process p, String label) throws Exception {
        Thread outReader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    log("STDOUT: " + line);
                }
            } catch (IOException ignored) {
                // stream closed on process exit
            }
        }, "ProcStdout");
        Thread errReader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    p.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    log("STDERR: " + line);
                }
            } catch (IOException ignored) {
                // stream closed on process exit
            }
        }, "ProcStderr");
        outReader.start();
        errReader.start();
        int code;
        try {
            code = p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        try {
            outReader.join(5000);
            errReader.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log("Command: " + label);
        log("Exit code: " + code);
        return code;
    }

    /**
     * Starts |cmd| in |cwd| with |env|, and on success prints the full stdout,
     * stderr and exit code. If start() throws (e.g. error=2), logs ELF/library
     * diagnostics and retries through the dynamic linker. Flushes the log to
     * logsEra.txt whenever the command exits non-zero or throws.
     * Returns the exit code.
     */
    private int launchAndLog(List<String> cmd, File cwd, String[] env, String label)
            throws Exception {
        ensureWorkingDir(cwd);
        Process p;
        try {
            p = startProcess(cmd, cwd, env);
        } catch (IOException e) {
            log("ProcessBuilder.start() failed for " + label + " [" + joinCommand(cmd)
                    + "]: " + e.getMessage());
            log("  error=2 (No such file or directory) usually means the ELF PT_INTERP "
                    + "interpreter is missing; collecting diagnostics and retrying via "
                    + "the dynamic linker...");
            File program = cmd.isEmpty() ? null : new File(cmd.get(0));
            File guest = cmd.size() > 1 ? new File(cmd.get(1)) : null;
            logLaunchFailureDiagnostics(program, guest, cwd, env, e);
            Process viaLinker = null;
            try {
                viaLinker = startProcessViaDynamicLinker(cmd, cwd, env);
            } catch (IOException e2) {
                log("Dynamic linker retry also failed: " + e2.getMessage());
            }
            if (viaLinker == null) {
                flushLogsToLogsEra();
                throw e;
            }
            p = viaLinker;
            log("Dynamic linker retry started successfully for " + label + ".");
        }
        int code;
        try {
            code = executeAndLog(p, label + " [" + joinCommand(cmd) + "]");
        } catch (Throwable t) {
            log(label + " threw: " + t);
            flushLogsToLogsEra();
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new RuntimeException(t);
        }
        if (code != 0) {
            log("WARNING: " + label + " exited with non-zero code " + code);
            flushLogsToLogsEra();
        }
        return code;
    }

    private void runCommand(File box64, File binary, File cwd, String[] env) throws Exception {
        runCommand(box64, binary, cwd, env, new String[0]);
    }

    /**
     * Runs [box64, binary, args...] with the given environment.
     * Ensures the working directory exists before start(), prints the full
     * stdout, stderr and exit code, and flushes the log to logsEra.txt whenever
     * the command exits non-zero or throws.
     */
    private void runCommand(File box64, File binary, File cwd, String[] env,
                            String[] extraArgs) throws Exception {
        File workDir = ensureWorkingDir(cwd);
        log("runCommand: binary=" + absPath(binary)
                + " exists=" + (binary != null && binary.exists())
                + " executable=" + (binary != null && binary.canExecute())
                + " size=" + (binary != null && binary.exists() ? binary.length() : 0));
        log("  cwd=" + absPath(cwd) + " exists=" + (cwd != null && cwd.exists()));
        log("  box64=" + absPath(box64) + " exists=" + (box64 != null && box64.exists())
                + " executable=" + (box64 != null && box64.canExecute()));

        List<String> cmd = new ArrayList<>();
        cmd.add(absPath(box64));
        cmd.add(absPath(binary));
        for (String arg : extraArgs) {
            cmd.add(arg);
        }
        launchAndLog(cmd, workDir, env,
                "box64 " + (binary != null ? binary.getName() : "<binary>"));
    }

    // ---------------------------------------------------------------------
    // Wine environment auto-detection
    // ---------------------------------------------------------------------

    /** Configurable WINEDEBUG (SharedPreferences PREFS_WINE_DEBUG, default "-all"). */
    private String getWineDebugSetting() {
        String v = null;
        try {
            SharedPreferences p = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (p != null) v = p.getString(PREFS_WINE_DEBUG, DEFAULT_WINEDEBUG);
        } catch (Throwable ignored) {
            // fall through to the default
        }
        return (v == null || v.isEmpty()) ? DEFAULT_WINEDEBUG : v;
    }

    private static boolean has32BitWineLibs(File rootfsDir) {
        if (rootfsDir == null) return false;
        return new File(rootfsDir, "opt/wine/lib/wine/i386-windows").exists()
                || new File(rootfsDir, "opt/wine/lib/wine/wow64").exists();
    }

    /**
     * Auto-detects the Wine architecture (win64 vs win32) from the binaries in
     * the rootfs: prefer wine64, otherwise wine + 32-bit libs -&gt; win32.
     */
    private String detectWineArch(File rootfsDir) {
        if (findWineBinary(rootfsDir, "wine64", MAX_SEARCH_DEPTH) != null) return "win64";
        if (findWineBinary(rootfsDir, "wine", MAX_SEARCH_DEPTH) != null
                && has32BitWineLibs(rootfsDir)) {
            return "win32";
        }
        return "win64";
    }

    /** Auto-detects the Wine command (wine64 preferred, then wine). */
    private File detectWineBinary(File rootfsDir) {
        File wine64 = findWineBinary(rootfsDir, "wine64", MAX_SEARCH_DEPTH);
        if (wine64 != null) {
            log("Detected wine64: " + wine64.getAbsolutePath());
            return wine64;
        }
        File wine = findWineBinary(rootfsDir, "wine", MAX_SEARCH_DEPTH);
        if (wine != null) {
            log("Detected wine: " + wine.getAbsolutePath());
            return wine;
        }
        File standard = new File(rootfsDir, "opt/wine/bin/wine");
        log("Wine binaries (wine64/wine) not auto-detected; assuming: "
                + standard.getAbsolutePath());
        return standard;
    }

    /** Auto-detects wineserver inside the rootfs (may be null). */
    private File detectWineserver(File rootfsDir) {
        File ws = findWineBinary(rootfsDir, "wineserver", MAX_SEARCH_DEPTH);
        if (ws == null) {
            File std = new File(rootfsDir, "opt/wine/bin/wineserver");
            if (std.exists()) ws = std;
        }
        if (ws != null) {
            log("Detected wineserver: " + ws.getAbsolutePath());
        } else {
            log("wineserver not found in rootfs (Wine will manage its own server).");
        }
        return ws;
    }

    /**
     * Sets a clean Wine runtime environment into |env|:
     *   WINEPREFIX (auto-detected from the process env, else |winePrefix|)
     *   WINEARCH   (win64, or win32 when a 32-bit Wine is detected)
     *   WINEDEBUG  ("-all" by default, configurable via SharedPreferences)
     *   DISPLAY=:0, HOME, TMPDIR
     * Call before every wineboot / Era.exe launch.
     */
    private void applyWineRuntimeEnvironment(Map<String, String> env, File rootfsDir,
                                             File winePrefix, boolean is64Bit) {
        if (env == null) return;
        // WINEPREFIX: prefer an already-set environment value, else the prefix dir.
        String prefix = System.getenv("WINEPREFIX");
        if (prefix == null || prefix.isEmpty()) {
            prefix = winePrefix != null ? winePrefix.getAbsolutePath()
                    : new File(getFilesDir(), "wineprefix").getAbsolutePath();
        }
        // The working directory (Wine prefix) must exist before start().
        ensureWorkingDir(new File(prefix));

        String arch = System.getenv("WINEARCH");
        if (arch == null || arch.isEmpty()) {
            arch = is64Bit ? "win64" : detectWineArch(rootfsDir);
        }
        String dbg = System.getenv("WINEDEBUG");
        if (dbg == null || dbg.isEmpty()) {
            dbg = getWineDebugSetting();
        }
        File tmpDir = ensureWorkingDir(new File(getFilesDir(), "tmp"));

        env.put("WINEPREFIX", prefix);
        env.put("WINEARCH", arch);
        env.put("WINEDEBUG", dbg);
        env.put("DISPLAY", ":0");
        env.put("HOME", getFilesDir().getAbsolutePath());
        if (tmpDir != null) {
            env.put("TMPDIR", tmpDir.getAbsolutePath());
        }
        log("Wine env: WINEPREFIX=" + prefix + " WINEARCH=" + arch
                + " WINEDEBUG=" + dbg + " DISPLAY=:0 HOME=" + getFilesDir().getAbsolutePath()
                + " TMPDIR=" + (tmpDir != null ? tmpDir.getAbsolutePath() : "<unset>"));
    }

    private static String[] envMapToArray(Map<String, String> map) {
        if (map == null) return new String[0];
        String[] arr = new String[map.size()];
        int i = 0;
        for (Map.Entry<String, String> e : map.entrySet()) {
            arr[i++] = e.getKey() + "=" + (e.getValue() == null ? "" : e.getValue());
        }
        return arr;
    }

    private boolean assetExists(String name) {
        try {
            getAssets().open(name).close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String listAvailableAssets() {
        StringBuilder sb = new StringBuilder();
        try {
            String[] assets = getAssets().list("");
            Arrays.sort(assets);
            for (String a : assets) {
                sb.append("    ").append(a).append("\n");
            }
        } catch (IOException e) {
            sb.append("    (could not list assets: ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
    }

    private void shareLog() {
        if (logWriter != null) {
            logWriter.flush();
        }
        // Gate on storage manager to avoid EACCES reading launch.log from /storage/emulated/0/.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !Environment.isExternalStorageManager()) {
            log("MANAGE_EXTERNAL_STORAGE not granted; cannot share launch.log.");
            showError("Grant All Files Access to share the launch log.");
            return;
        }
        File logFile = new File(Environment.getExternalStorageDirectory(), LAUNCH_LOG_NAME);
        if (!logFile.exists()) {
            log("Launch log not found: " + logFile.getAbsolutePath());
            showError("Launch log not found: " + logFile.getAbsolutePath());
            return;
        }
        Uri uri = FileProvider.getUriForFile(
                this, "com.winlator.graalera.fileprovider", logFile);
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_STREAM, uri);
        share.putExtra(Intent.EXTRA_SUBJECT, "Graal Era launch.log");
        share.putExtra(Intent.EXTRA_TEXT, "Graal Era launch log");
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(share, "Share launch.log"));
        } catch (Exception e) {
            log("Share failed: " + e.getMessage());
            showError("Share failed: " + e.getMessage());
        }
    }

    /**
     * Save the complete crash-safe log buffer to /storage/emulated/0/Download/logsEra.txt.
     * @param showToast if true, show a Toast and on-screen confirmation with path + byte size.
     * @return true if the file was written successfully.
     */
    private boolean saveLogsToDownload(boolean showToast) {
        // Build the full log content.
        StringBuilder full = new StringBuilder();
        full.append("=== Graal Era Crash-Safe Log ===\n");
        full.append("Saved: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
                .format(new Date())).append("\n");
        full.append("Total log lines: ").append(crashLogBuffer.size()).append("\n");
        full.append("----------------------------------------\n");
        for (String line : crashLogBuffer) {
            full.append(line).append("\n");
        }
        full.append("=== End of Log ===\n");

        byte[] bytes = full.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);

        File saveFile = null;
        Uri saveUri = null;

        // Primary: /storage/emulated/0/Download/logsEra.txt
        // Only attempt direct File write when MANAGE_EXTERNAL_STORAGE is granted.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                || Environment.isExternalStorageManager()) {
            try {
                File downloadsDir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS);
                if (downloadsDir != null) {
                    downloadsDir.mkdirs();
                    saveFile = new File(downloadsDir, SAVE_LOG_FILENAME);
                }
            } catch (Exception e) {
                log("Primary Downloads dir unavailable: " + e.getMessage());
            }
        } else {
            log("Skipping direct Downloads write: isExternalStorageManager()=false");
        }

        // Fallback: MediaStore.Downloads content URI (works without MANAGE_EXTERNAL_STORAGE)
        if (saveFile == null) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, SAVE_LOG_FILENAME);
                values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                values.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS);
                saveUri = getContentResolver().insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (saveUri != null) {
                    OutputStream os = getContentResolver().openOutputStream(saveUri);
                    if (os != null) {
                        os.write(bytes);
                        os.flush();
                        os.close();
                        String msg = "Logs saved to MediaStore Downloads: " + saveUri
                                + " (" + bytes.length + " bytes)";
                        log(msg);
                        if (showToast) {
                            runOnUiThread(() -> {
                                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                                log(msg);
                            });
                        }
                        return true;
                    }
                }
            } catch (Exception e) {
                log("MediaStore Downloads save failed: " + e.getMessage());
            }
        }

        // Fallback 2: app external files dir Downloads (no special permission needed)
        if (saveFile == null) {
            File appDownloads = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            if (appDownloads != null) {
                appDownloads.mkdirs();
                saveFile = new File(appDownloads, SAVE_LOG_FILENAME);
            }
        }

        if (saveFile == null) {
            String err = "Could not determine Downloads directory for " + SAVE_LOG_FILENAME;
            log(err);
            if (showToast) {
                runOnUiThread(() -> {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    showError(err);
                });
            }
            return false;
        }

        try (FileOutputStream fos = new FileOutputStream(saveFile)) {
            fos.write(bytes);
            fos.flush();
            String msg = "Logs saved to " + saveFile.getAbsolutePath()
                    + " (" + bytes.length + " bytes)";
            log(msg);
            if (showToast) {
                runOnUiThread(() -> {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    log(msg);
                });
            }
            return true;
        } catch (IOException e) {
            String err = "Failed to save " + SAVE_LOG_FILENAME + ": " + e.getMessage();
            log(err);
            if (showToast) {
                runOnUiThread(() -> {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    showError(err);
                });
            }
            return false;
        }
    }

    private void copyDll(File srcDir, String dll, File destDir) {
        if (srcDir == null || destDir == null) {
            return;
        }
        File src = new File(srcDir, dll);
        if (!src.exists()) {
            log("DXVK DLL not found: " + src.getAbsolutePath());
            return;
        }
        try {
            if (!destDir.exists()) {
                destDir.mkdirs();
            }
            File dest = new File(destDir, dll);
            java.nio.file.Files.copy(src.toPath(), dest.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            log("Installed " + dll + " -> " + dest.getAbsolutePath());
        } catch (IOException e) {
            log("Failed to install " + dll + ": " + e.getMessage());
        }
    }

    private File findFile(File root, String name, boolean firstMatch) {
        if (root == null || !root.exists()) {
            return null;
        }
        File[] files = root.listFiles();
        if (files == null) {
            return null;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                File found = findFile(f, name, firstMatch);
                if (found != null) {
                    return found;
                }
            } else if (f.getName().equalsIgnoreCase(name)) {
                return f;
            }
        }
        return null;
    }

    // Synchronized: stdout/stderr reader threads from executeAndLog() also call log().
    private synchronized void log(String message) {
        Log.d("MainActivity", message);
        logBuilder.append(message).append("\n");
        crashLogBuffer.add(message);
        final String snapshot = logBuilder.toString();
        runOnUiThread(() -> logText.setText(snapshot));
        logToFile(message);
    }

    private void logToFile(String message) {
        if (logWriter == null) return;
        logWriter.println(message);
        logWriter.flush();
    }

    private void showError(String message) {
        runOnUiThread(() -> logText.setText(message));
    }

    private native void initializeEmulator(Object surface);

    // ---------------------------------------------------------------------
    // Permission & ActivityResult handling (with launcher support)
    // ---------------------------------------------------------------------

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                log("Requesting MANAGE_EXTERNAL_STORAGE permission...");
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, REQUEST_MANAGE_STORAGE);
            } else {
                log("Storage permission already granted.");
                updateGamePathDisplay();
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                log("Storage permission already granted.");
                updateGamePathDisplay();
            } else {
                log("Requesting storage permissions...");
                requestPermissions(
                        new String[]{
                                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                                android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                        },
                        REQUEST_STORAGE_PERMISSION);
            }
        } else {
            log("Storage permission assumed granted (API < 23).");
            updateGamePathDisplay();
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
            } else {
                log("Storage permission denied. Game files on /sdcard may not be accessible.");
            }
            updateGamePathDisplay();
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
            updateGamePathDisplay();
        } else if (requestCode == REQUEST_PICK_GAME) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                log("Picked Era.exe Uri: " + uri.toString());
                handlePickedExe(uri);
            } else {
                log("Era.exe picker cancelled.");
            }
            updateGamePathDisplay();
        } else if (requestCode == REQUEST_PICK_FOLDER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                log("Picked game folder Uri: " + uri.toString());
                handlePickedFolder(uri);
            } else {
                log("Game folder picker cancelled.");
            }
            updateGamePathDisplay();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Refresh launcher display on resume (user may have picked a file).
        updateGamePathDisplay();
        // Do NOT auto-start game here - user must tap Play.
    }
}
