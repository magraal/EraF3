package com.winlator.graalera;

import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Minimal streaming tar extractor used to unpack Winlator-style runtime
 * archives (rootfs, DXVK, wine components) from assets into the app's private
 * files directory. Supports UStar prefixes and GNU long-name entries.
 * Archives are stored uncompressed (.tar) in the APK so AAPT2 does not
 * decompress them during packaging.
 */
public final class TarExtractor {

    public interface ProgressListener {
        void onProgress(String message);
    }

    private static final int BLOCK = 512;

    private TarExtractor() {
    }

    public static void extract(AssetManager assets, String assetPath, File destDir,
                               ProgressListener listener) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Cannot create destination dir: " + destDir);
        }

        InputStream gz = assets.open(assetPath);
        byte[] header = new byte[BLOCK];
        int totalFiles = 0;
        long totalBytes = 0;

        try {
            while (true) {
                int read = readFully(gz, header, BLOCK);
                if (read == 0) {
                    break; // end of archive
                }
                if (read < BLOCK) {
                    throw new IOException("Truncated tar header");
                }
                if (isZeroBlock(header)) {
                    continue; // trailing zero padding
                }

                String name = readName(header);
                char type = (char) header[156];
                long size = readOctal(header, 124, 12);

                if (type == 'L') {
                    // GNU long name: data block holds the full path.
                    byte[] longName = new byte[(int) size];
                    readFully(gz, longName, (int) size);
                    name = new String(longName, "UTF-8").trim();
                    skipPadding(gz, size);
                    continue;
                }

                if (type == '5') {
                    File d = new File(destDir, name);
                    if (!d.exists()) {
                        d.mkdirs();
                    }
                    skipPadding(gz, size);
                    continue;
                }

                if (type == '0' || type == '\0') {
                    File out = new File(destDir, name);
                    File parent = out.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        long remaining = size;
                        byte[] buf = new byte[64 * 1024];
                        while (remaining > 0) {
                            int n = gz.read(buf, 0, (int) Math.min(buf.length, remaining));
                            if (n < 0) {
                                throw new IOException("Unexpected EOF while extracting " + name);
                            }
                            fos.write(buf, 0, n);
                            remaining -= n;
                        }
                    }
                    // Set executable bit for files in bin/ or lib/ directories.
                    if (name.endsWith(".so")
                            || name.contains("/bin/")
                            || name.contains("/lib/")) {
                        out.setExecutable(true, false);
                    }
                    totalFiles++;
                    totalBytes += size;
                    if (listener != null && totalFiles % 200 == 0) {
                        double mb = totalBytes / (1024.0 * 1024.0);
                        listener.onProgress("Extracting... " + totalFiles + " files, "
                                + String.format("%.1f", mb) + " MB");
                    }
                    skipPadding(gz, size);
                    continue;
                }

                // Other entry types (symlink, device, pax, ...): skip data.
                skipPadding(gz, size);
            }
        } finally {
            gz.close();
        }

        if (listener != null) {
            double mb = totalBytes / (1024.0 * 1024.0);
            listener.onProgress("Done. Extracted " + totalFiles + " files ("
                    + String.format("%.1f", mb) + " MB total).");
        }
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        return off;
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    private static String readName(byte[] h) {
        StringBuilder nameSb = new StringBuilder();
        int i = 0;
        while (i < 100 && h[i] != 0) {
            nameSb.append((char) h[i]);
            i++;
        }
        String name = nameSb.toString();

        StringBuilder prefixSb = new StringBuilder();
        int j = 345;
        while (j < 500 && h[j] != 0) {
            prefixSb.append((char) h[j]);
            j++;
        }
        if (prefixSb.length() > 0) {
            return prefixSb + "/" + name;
        }
        return name;
    }

    private static long readOctal(byte[] h, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            byte c = h[i];
            if (c == ' ' || c == 0) {
                continue;
            }
            if (c < '0' || c > '7') {
                break;
            }
            v = v * 8 + (c - '0');
        }
        return v;
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long pad = (BLOCK - (size % BLOCK)) % BLOCK;
        byte[] buf = new byte[BLOCK];
        while (pad > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, pad));
            if (n < 0) {
                return;
            }
            pad -= n;
        }
    }
}
