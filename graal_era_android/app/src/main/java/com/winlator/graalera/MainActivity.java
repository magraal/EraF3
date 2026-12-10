package com.winlator.graalera;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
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
import java.util.ArrayList;
import java.util.List;

/**
 * MainActivity for GraalOnline Era.
 *
 * Runtime flow:
 *   1. Attach a full-screen SurfaceView (native game window) + scrollable log overlay.
 *   2. Request storage permissions (MANAGE_EXTERNAL_STORAGE on Android 11+,
 *      READ/WRITE_EXTERNAL_STORAGE below).
 *   3. Check /storage/emulated/0/GraalEra for Era.exe; if missing, show the
 *      exact folder path on screen.
 *   4. First-boot runtime setup:
 *        - extract rootfs (Wine + X11 libs) and DXVK from assets into filesDir
 *        - initialize WINEPREFIX (wineboot)
 *        - install DXVK DLLs into the prefix
 *        - start the X11 display server on DISPLAY=:0
 *   5. Launch Era.exe via libbox64.so + Wine (never exec'ing the Windows PE
 *      directly from /sdcard, which is mounted noexec), streaming stdout/stderr
 *      live to the log overlay and logging the exit code.
 *   6. Auto-hide the log overlay once the game is running.
 */
public class MainActivity extends Activity {

    private static final int REQUEST_STORAGE_PERMISSION = 1001;
    private static final int REQUEST_MANAGE_STORAGE = 1002;

    private static final String GAME_DIR_NAME = "GraalEra";
    private static final String GAME_EXE_NAME = "Era.exe";

    // Assets produced by the CI workflow (converted from the committed .tzst).
    private static final String ROOTFS_ASSET = "rootfs.tar.gz";
    private static final String DXVK_ASSET = "dxvk.tar.gz";

    private static final String WINE_RELATIVE = "opt/wine/bin/wine";
    private static final String WINEBOOT_RELATIVE = "opt/wine/bin/wineboot";

    private SurfaceView surfaceView;
    private ScrollView logScroll;
    private TextView logText;
    private final StringBuilder logBuilder = new StringBuilder();
    private boolean nativeInitialized = false;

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

        FrameLayout container = new FrameLayout(this);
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

        requestStoragePermission();
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                log("Requesting MANAGE_EXTERNAL_STORAGE permission...");
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, REQUEST_MANAGE_STORAGE);
            } else {
                log("Storage permission already granted.");
                startGameThread();
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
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
        } else {
            log("Storage permission assumed granted (API < 23).");
            startGameThread();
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
            startGameThread();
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

    @Override
    protected void onResume() {
        super.onResume();
        // Re-check the game directory on resume so the user can add Era.exe
        // to /storage/emulated/0/GraalEra and the app picks it up without
        // restarting.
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

    // ---------------------------------------------------------------------
    // Runtime pipeline
    // ---------------------------------------------------------------------

    private void runRuntime() throws Exception {
        File gameDir = getGameDir();
        log("Game directory: " + gameDir.getAbsolutePath());

        if (!gameDir.exists()) {
            showError("GAME FILES MISSING\n\n"
                    + "Copy your game files to:\n" + gameDir.getAbsolutePath() + "\n\n"
                    + "Required: " + GAME_EXE_NAME + " and data files");
            return;
        }

        File exe = new File(gameDir, GAME_EXE_NAME);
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

            // 3) Initialize WINEPREFIX and install DXVK.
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

    private File prepareRootfs() throws IOException {
        File rootfsDir = new File(getFilesDir(), "rootfs");
        File wineMarker = new File(rootfsDir, WINE_RELATIVE);

        if (wineMarker.exists()) {
            log("rootfs already extracted: " + rootfsDir.getAbsolutePath());
            return rootfsDir;
        }

        log("Extracting rootfs (Wine + X11)...");

        // Verify asset exists and log its size.
        if (!assetExists(ROOTFS_ASSET)) {
            throw new IOException("Missing asset " + ROOTFS_ASSET
                    + "\nAvailable assets in getAssets():\n" + listAvailableAssets()
                    + "(the CI workflow converts rootfs.tzst -> rootfs.tar.gz)");
        }

        try {
            TarExtractor.extract(getAssets(), ROOTFS_ASSET, rootfsDir, this::log);
        } catch (Throwable t) {
            String stackTrace = android.util.Log.getStackTraceString(t);
            log("Rootfs extraction failed:\n" + stackTrace);
            throw new IOException("Failed to extract " + ROOTFS_ASSET + ": " + t.getMessage(), t);
        }
        log("Rootfs extraction complete. Setting executable bits on binaries...");

        // Set executable on all binaries in bin/ and lib/.
        setExecutableRecursive(rootfsDir);

        // Restore chmod 755 on extracted binaries in bin/ and lib/ directories.
        chmodDirectory(new File(rootfsDir, "bin"), "755");
        chmodDirectory(new File(rootfsDir, "lib"), "755");
        chmodDirectory(new File(rootfsDir, "usr/bin"), "755");
        chmodDirectory(new File(rootfsDir, "usr/lib"), "755");

        log("rootfs extracted to " + rootfsDir.getAbsolutePath());
        return rootfsDir;
    }

    private void setExecutableRecursive(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                setExecutableRecursive(f);
            } else if (f.getName().endsWith(".so")
                    || f.getAbsolutePath().contains("/bin/")
                    || f.getAbsolutePath().contains("/lib/")) {
                f.setExecutable(true, false);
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
        File winePrefix = new File(getFilesDir(), "wineprefix");
        File driveC = new File(winePrefix, "drive_c");

        if (!driveC.exists()) {
            log("Initializing WINEPREFIX...");
            File wineboot = new File(rootfsDir, WINEBOOT_RELATIVE);
            if (!wineboot.exists()) {
                throw new IOException("wineboot not found: " + wineboot.getAbsolutePath());
            }
            if (!winePrefix.exists()) {
                winePrefix.mkdirs();
            }
            String rootfsLib = rootfsDir.getAbsolutePath() + "/usr/lib";
            String rootfsLib64 = rootfsDir.getAbsolutePath() + "/usr/lib/aarch64-linux-gnu";
            runCommand(box64, wineboot, winePrefix,
                    new String[]{"HOME=" + getFilesDir().getAbsolutePath(),
                            "WINEPREFIX=" + winePrefix.getAbsolutePath(),
                            "DISPLAY=:0",
                            "LD_LIBRARY_PATH=" + rootfsLib + ":" + rootfsLib64});
            log("WINEPREFIX initialized at " + winePrefix.getAbsolutePath());
        } else {
            log("WINEPREFIX already exists: " + winePrefix.getAbsolutePath());
        }

        installDxvk(rootfsDir, winePrefix);
        return winePrefix;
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
        File wineBin = new File(rootfsDir, WINE_RELATIVE);
        if (!wineBin.exists()) {
            throw new IOException("Wine not found: " + wineBin.getAbsolutePath());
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

        pb.environment().put("HOME", getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", tmpDir.getAbsolutePath());
        pb.environment().put("DISPLAY", ":0");
        pb.environment().put("WINEPREFIX", winePrefix.getAbsolutePath());
        pb.environment().put("WINEDLLOVERRIDES", "d3d9,d3d11,dxgi=n,b");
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

        Process process = pb.start();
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

    private File getGameDir() {
        // Always use /storage/emulated/0/GraalEra as the game directory.
        // Never fall back to the app's internal/external files dir for game files.
        File gameDir = new File(Environment.getExternalStorageDirectory(), GAME_DIR_NAME);

        if (!gameDir.exists()) {
            boolean created = gameDir.mkdirs();
            log("Created game directory: " + gameDir.getAbsolutePath()
                    + " (mkdirs=" + created + ")");
        }

        File exe = new File(gameDir, GAME_EXE_NAME);
        log("Game directory: " + gameDir.getAbsolutePath());
        log(GAME_EXE_NAME + " present: " + exe.exists()
                + " (" + exe.getAbsolutePath() + ")");

        return gameDir;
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
        ProcessBuilder pb = new ProcessBuilder(box64.getAbsolutePath(),
                binary.getAbsolutePath());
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
            java.util.Arrays.sort(assets);
            for (String a : assets) {
                sb.append("    ").append(a).append("\n");
            }
        } catch (IOException e) {
            sb.append("    (could not list assets: ").append(e.getMessage()).append(")\n");
        }
        return sb.toString();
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
        runOnUiThread(() -> logText.setText(logBuilder.toString()));
    }

    private void showError(String message) {
        runOnUiThread(() -> logText.setText(message));
    }

    private native void initializeEmulator(Object surface);
}
