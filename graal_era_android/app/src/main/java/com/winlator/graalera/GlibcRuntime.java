package com.winlator.graalera;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Starts glibc programs (Box64 and Wine) that live inside the app's private
 * rootfs.
 *
 * Why the loader is in nativeLibraryDir:
 *
 * Android denies exec() of files in the app's own data directory when the app
 * targets API 29 or higher. SELinux blocks {@code app_data_file:file
 * execute_no_trans} (AOSP private/app_neverallows.te), which is why
 * exec'ing files/rootfs/.../ld-linux-aarch64.so.1 fails with error=13
 * (EACCES). Files in nativeLibraryDir are labelled apk_data_file and can be
 * exec'd, and mapping files from app data with PROT_EXEC is still allowed.
 *
 * So the app starts the glibc loader from nativeLibraryDir and gives it the
 * program to run:
 *
 * <pre>
 *   nativeLibraryDir/libgraalera-glibc.so
 *       --library-path &lt;rootfs lib dirs&gt;
 *       nativeLibraryDir/libbox64.so &lt;wine&gt; &lt;args&gt;
 * </pre>
 *
 * The kernel then exec()s only the loader (allowed). The loader maps Box64,
 * libc.so.6, libm.so.6 and libresolv.so.2 from app data (also allowed), so
 * libbox64.so's PT_INTERP is never consulted and does not need patching. The
 * binary is a glibc ELF (e_type ET_EXEC, GLIBC_* symbols up to 2.39); Android's
 * own linker (/system/bin/linker64) cannot load it, but the glibc loader can.
 */
final class GlibcRuntime {

    /** Rootfs ld-linux-aarch64.so.1, copied into jniLibs by CI. */
    static final String LOADER_FILE = "libgraalera-glibc.so";

    /** Committed Box64 build (glibc, x86_64 -> arm64). */
    static final String BOX64_FILE = "libbox64.so";

    private final File nativeLibDir;
    private final File rootfsDir;
    private final File loader;
    private final File box64;

    GlibcRuntime(File nativeLibDir, File rootfsDir) {
        this.nativeLibDir = nativeLibDir;
        this.rootfsDir = rootfsDir;
        this.loader = new File(nativeLibDir, LOADER_FILE);
        this.box64 = new File(nativeLibDir, BOX64_FILE);
    }

    File loader() {
        return loader;
    }

    File box64() {
        return box64;
    }

    File rootfs() {
        return rootfsDir;
    }

    File nativeLibraryDir() {
        return nativeLibDir;
    }

    boolean isComplete() {
        return loader.isFile() && box64.isFile() && rootfsDir.isDirectory();
    }

    String missingReason() {
        List<String> missing = new ArrayList<>();
        if (!loader.isFile()) missing.add(loader.getAbsolutePath());
        if (!box64.isFile()) missing.add(box64.getAbsolutePath());
        if (!rootfsDir.isDirectory()) missing.add(rootfsDir.getAbsolutePath());
        if (missing.isEmpty()) return "ok";
        return "missing " + join(missing);
    }

    /** Native (aarch64 glibc) library directories inside the rootfs. */
    List<String> libraryPaths() {
        List<String> paths = new ArrayList<>();
        if (rootfsDir == null) return paths;
        String base = rootfsDir.getAbsolutePath();
        String[] relative = {
                "usr/lib",
                "lib",
                "usr/lib/aarch64-linux-gnu",
                "lib/aarch64-linux-gnu"
        };
        for (String rel : relative) {
            File dir = new File(base, rel);
            if (dir.isDirectory() && !paths.contains(dir.getAbsolutePath())) {
                paths.add(dir.getAbsolutePath());
            }
        }
        return paths;
    }

    String libraryPath() {
        return join(libraryPaths());
    }

    /** Joins with |separator| without java.lang.String.join (API 26+, minSdk 21). */
    static String join(List<String> values) {
        StringBuilder sb = new StringBuilder();
        if (values != null) {
            for (String value : values) {
                if (sb.length() > 0) sb.append(':');
                sb.append(value);
            }
        }
        return sb.toString();
    }

    /**
     * Command for a native (aarch64 glibc) program inside the rootfs, for
     * example an X server. Started through the loader, never with exec().
     */
    List<String> nativeCommand(File program, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(loader.getAbsolutePath());
        String libs = libraryPath();
        if (!libs.isEmpty()) {
            cmd.add("--library-path");
            cmd.add(libs);
        }
        cmd.add(program.getAbsolutePath());
        if (args != null) cmd.addAll(args);
        return cmd;
    }

    /**
     * Command for Box64. |program| (the x86_64 ELF that Box64 should run) is
     * optional; pass null for Box64's own options such as --version.
     */
    List<String> box64Command(File program, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(loader.getAbsolutePath());
        String libs = libraryPath();
        if (!libs.isEmpty()) {
            cmd.add("--library-path");
            cmd.add(libs);
        }
        cmd.add(box64.getAbsolutePath());
        if (program != null) {
            cmd.add(program.getAbsolutePath());
        }
        if (args != null) {
            for (String arg : args) {
                if (arg != null) cmd.add(arg);
            }
        }
        return cmd;
    }

    /**
     * Removes variables inherited from the Android app process that would
     * change how the glibc loader resolves libraries.
     */
    static void prepareEnvironment(Map<String, String> env) {
        if (env == null) return;
        env.remove("LD_PRELOAD");
        env.remove("LD_LIBRARY_PATH");
        env.remove("LD_DEBUG");
        env.remove("LD_ASSUME_KERNEL");
        env.remove("LD_BIND_NOW");
    }

    String describe() {
        return "loader=" + loader.getAbsolutePath()
                + " box64=" + box64.getAbsolutePath()
                + " rootfs=" + (rootfsDir == null ? "null" : rootfsDir.getAbsolutePath())
                + " libs=" + libraryPath();
    }
}
