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
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

/**
 * MainActivity for GraalOnline Era.
 *
 * Runtime flow:
 *   1. Show launcher overlay (pick game file or use saved path).
 *   2. Attach a full-screen SurfaceView (native game window) + scrollable log overlay.
 *   3. Mirror every log line to /storage/emulated/0/GraalEra/launch.log.
 *   4. Handle reset_runtime.txt trigger to wipe and re-extract runtime.
 *   5. Request storage permissions.
 *   6. First-boot runtime setup:
 *        - extract rootfs (Wine + X11 libs) from assets into filesDir
 *        - dynamically discover wineboot, wine, wine64, wineserver in rootfs
 *        - initialize WINEPREFIX (wineboot) with guard against double-run
 *        - install DXVK DLLs into the prefix
 *        - start the X11 display server on DISPLAY=:0
 *   7. Launch Era.exe via libbox64.so + Wine, streaming stdout/stderr to
 *      both screen and launch.log, with WINEDLLOVERRIDES fallback to WineD3D.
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
     * Fallback for folders where direct File API access throws EACCES:
     * uses DocumentFile.fromTreeUri to list the folder contents.
     */
    private File findEraExeInFolderViaDocumentFile(Uri folderUri) {
        try {
            android.provider.DocumentFile folder =
                    android.provider.DocumentFile.fromTreeUri(this, folderUri);
            if (folder == null || !folder.isDirectory()) return null;
            android.provider.DocumentFile[] files = folder.listFiles();
            if (files != null) {
                for (android.provider.DocumentFile f : files) {
                    if (f.isFile() && GAME_EXE_NAME.equalsIgnoreCase(f.getName())) {
                        // Return a File pointing to the resolved real path if possible.
                        String real = uriToRealPath(f.getUri());
                        if (real != null) {
                            File file = new File(real);
                            if (file.exists() && file.isFile()) return file;
                        }
                        // Otherwise return null; caller will handle copy fallback.
                        return null;
                    }
                    if (f.isDirectory()) {
                        android.provider.DocumentFile[] children = f.listFiles();
                        if (children != null) {
                            for (android.provider.DocumentFile child : children) {
                                if (child.isFile()
                                        && GAME_EXE_NAME.equalsIgnoreCase(child.getName())) {
                                    String real = uriToRealPath(child.getUri());
                                    if (real != null) {
                                        File file = new File(real);
                                        if (file.exists() && file.isFile()) return file;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            log("DocumentFile folder scan failed: " + e.getMessage());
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
            // File API failed (likely EACCES); try DocumentFile.fromTreeUri fallback.
            exe = findEraExeInFolderViaDocumentFile(uri);
        }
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

        // Reset trigger: wipe runtime files if reset_runtime.txt exists.
        File resetTrigger = new File(gameDir, RESET_TRIGGER_NAME);
        if (resetTrigger.exists()) {
            log("Reset trigger detected: " + resetTrigger.getAbsolutePath());
            wipeRuntime();
            resetTrigger.delete();
            log("Runtime wiped. Re-extracting on next launch.");
            return;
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
        }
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

            String rootfsLib = rootfsDir.getAbsolutePath() + "/usr/lib";
            String rootfsLib64 = rootfsDir.getAbsolutePath() + "/usr/lib/aarch64-linux-gnu";

            // Determine WINEDLLOVERRIDES based on DXVK availability.
            String winedllOverrides = determineWineDllOverrides();

            // Run wineboot (standalone) or "wine wineboot" (via wine itself).
            if (wineboot != null) {
                runCommand(box64, wineboot, winePrefix,
                        new String[]{
                                "HOME=" + getFilesDir().getAbsolutePath(),
                                "WINEPREFIX=" + winePrefix.getAbsolutePath(),
                                "DISPLAY=:0",
                                "LD_LIBRARY_PATH=" + rootfsLib + ":" + rootfsLib64,
                                "WINEDLLOVERRIDES=" + winedllOverrides});
            } else {
                runCommand(box64, wineBinForWineboot, winePrefix,
                        new String[]{
                                "HOME=" + getFilesDir().getAbsolutePath(),
                                "WINEPREFIX=" + winePrefix.getAbsolutePath(),
                                "DISPLAY=:0",
                                "LD_LIBRARY_PATH=" + rootfsLib + ":" + rootfsLib64,
                                "WINEDLLOVERRIDES=" + winedllOverrides,
                                "wineboot"});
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
                    ProcessBuilder pb = new ProcessBuilder(box64.getAbsolutePath(),
                            xBin.getAbsolutePath(), ":0");
                    pb.environment().put("DISPLAY", ":0");
                    pb.redirectErrorStream(true);
                    pb.start();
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
        // Dynamically discover wine binary inside rootfs (up to 5 levels deep).
        File wineBin = findWineBinary(rootfsDir, "wine", MAX_SEARCH_DEPTH);
        if (wineBin == null) {
            // Fall back to hardcoded relative path.
            wineBin = new File(rootfsDir, "opt/wine/bin/wine");
        }
        if (!wineBin.exists()) {
            throw new IOException("Wine not found in rootfs. Searched up to "
                    + MAX_SEARCH_DEPTH + " levels deep.\n"
                    + "Rootfs directory tree (top " + MAX_TREE_DEPTH + " levels):\n"
                    + printDirectoryTree(rootfsDir, MAX_TREE_DEPTH));
        }

        File tmpDir = new File(getFilesDir(), "tmp");
        if (!tmpDir.exists()) {
            tmpDir.mkdirs();
        }

        log("Launching " + GAME_EXE_NAME + " via Box64 + Wine...");
        log("Box64: " + box64.getAbsolutePath());
        log("Wine: " + wineBin.getAbsolutePath());
        log("WINEPREFIX: " + winePrefix.getAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(
                box64.getAbsolutePath(),
                wineBin.getAbsolutePath(),
                exe.getAbsolutePath());
        pb.directory(exe.getParentFile());
        pb.redirectErrorStream(true);

        String rootfsLib = rootfsDir.getAbsolutePath() + "/usr/lib";
        String rootfsLib64 = rootfsDir.getAbsolutePath() + "/usr/lib/aarch64-linux-gnu";
        String rootfsLibBase = rootfsDir.getAbsolutePath() + "/lib";

        // Determine WINEDLLOVERRIDES (DXVK if available, else WineD3D).
        String winedllOverrides = determineWineDllOverrides();

        pb.environment().put("HOME", getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", tmpDir.getAbsolutePath());
        pb.environment().put("DISPLAY", ":0");
        pb.environment().put("WINEPREFIX", winePrefix.getAbsolutePath());
        pb.environment().put("WINEDLLOVERRIDES", winedllOverrides);
        pb.environment().put("BOX64_NOBANNER", "0");
        pb.environment().put("BOX64_LOG", "0");
        pb.environment().put("BOX64_LD_LIBRARY_PATH", rootfsLib + ":" + rootfsLib64);
        pb.environment().put("LD_LIBRARY_PATH", rootfsLib + ":" + rootfsLib64 + ":" + rootfsLibBase);
        pb.environment().put("MESA_GL_VERSION_OVERRIDE", "4.5");
        pb.environment().put("SDL_AUDIODRIVER", "openslES");
        pb.environment().put("BOX64_DYNAREC", "1");

        // Vulkan ICD: prefer the Android system Vulkan, else the bundled Turnip.
        File systemVk = new File("/system/lib64/libvulkan.so");
        File turnipIcd = new File(getFilesDir(), "graphics_driver/turnip/icd");
        if (systemVk.exists()) {
            pb.environment().put("VK_ICD_FILENAMES", systemVk.getAbsolutePath());
        } else if (turnipIcd.exists()) {
            File icd = findFile(turnipIcd, ".json", true);
            if (icd != null) {
                pb.environment().put("VK_ICD_FILENAMES", icd.getAbsolutePath());
            }
        }

        log("WINEDLLOVERRIDES=" + winedllOverrides);

        Process process = pb.start();

        // Stream stdout+stderr to both screen and launch.log.
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()));
        String line;
        int lineCount = 0;
        while ((line = reader.readLine()) != null) {
            log("GAME: " + line);
            lineCount++;
            if (lineCount == 3) {
                scheduleHideLogOverlay();
            }
        }

        int exitCode = process.waitFor();
        log("Game process exited with code: " + exitCode);

        // If DXVK was used and game failed, retry with WineD3D fallback.
        if (exitCode != 0 && !winedllOverrides.isEmpty()) {
            log("Game failed with DXVK overrides; retrying with WineD3D fallback...");
            ProcessBuilder pb2 = new ProcessBuilder(
                    box64.getAbsolutePath(),
                    wineBin.getAbsolutePath(),
                    exe.getAbsolutePath());
            pb2.directory(exe.getParentFile());
            pb2.redirectErrorStream(true);
            pb2.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb2.environment().put("TMPDIR", tmpDir.getAbsolutePath());
            pb2.environment().put("DISPLAY", ":0");
            pb2.environment().put("WINEPREFIX", winePrefix.getAbsolutePath());
            pb2.environment().put("WINEDLLOVERRIDES", ""); // WineD3D fallback
            pb2.environment().put("BOX64_NOBANNER", "0");
            pb2.environment().put("BOX64_LOG", "0");
            pb2.environment().put("BOX64_LD_LIBRARY_PATH", rootfsLib + ":" + rootfsLib64);
            pb2.environment().put("LD_LIBRARY_PATH", rootfsLib + ":" + rootfsLib64 + ":" + rootfsLibBase);
            pb2.environment().put("MESA_GL_VERSION_OVERRIDE", "4.5");
            pb2.environment().put("SDL_AUDIODRIVER", "openslES");
            pb2.environment().put("BOX64_DYNAREC", "1");

            Process process2 = pb2.start();
            BufferedReader reader2 = new BufferedReader(
                    new InputStreamReader(process2.getInputStream()));
            String line2;
            while ((line2 = reader2.readLine()) != null) {
                log("GAME (WineD3D fallback): " + line2);
            }
            int exitCode2 = process2.waitFor();
            log("Game process (WineD3D fallback) exited with code: " + exitCode2);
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

    private void runCommand(File box64, File binary, File cwd, String[] env) throws Exception {
        runCommand(box64, binary, cwd, env, new String[0]);
    }

    private void runCommand(File box64, File binary, File cwd, String[] env,
                            String[] extraArgs) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(box64.getAbsolutePath());
        cmd.add(binary.getAbsolutePath());
        for (String arg : extraArgs) {
            cmd.add(arg);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) {
            pb.directory(cwd);
        }
        pb.redirectErrorStream(true);
        for (String kv : env) {
            int idx = kv.indexOf('=');
            if (idx > 0) {
                pb.environment().put(kv.substring(0, idx), kv.substring(idx + 1));
            }
        }
        Process p = pb.start();

        // Stream output to both screen and log file.
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
        String line;
        while ((line = r.readLine()) != null) {
            log("  " + line);
        }
        int code = p.waitFor();
        log(binary.getName() + " exited with code " + code);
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

    private void log(String message) {
        Log.d("MainActivity", message);
        logBuilder.append(message).append("\n");
        crashLogBuffer.add(message);
        runOnUiThread(() -> logText.setText(logBuilder.toString()));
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
