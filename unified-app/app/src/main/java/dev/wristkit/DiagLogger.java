package dev.wristkit;

import android.app.Application;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * Lightweight, privacy-safe ring-buffer & persistent diagnostic logger stored at
 * {@code no_backup/huawei_trim/diagnostic.log} inside Huawei Health so both
 * non-root LSPatch embedded mode and Rooted LSPosed mode can export full diagnostics.
 */
public final class DiagLogger {
    public static final String LOG_REL_PATH = "huawei_trim/diagnostic.log";
    private static final int MAX_MEM_LINES = 250;
    private static final long MAX_FILE_BYTES = 98304L; // 96 KB cap

    private static final ArrayDeque<String> BUFFER = new ArrayDeque<>(MAX_MEM_LINES);
    private static volatile File logFile;
    private static volatile String entryFramework = "Unknown";

    private DiagLogger() {}

    public static void markFramework(String frameworkName) {
        entryFramework = frameworkName;
        record("INFO", "Entry framework: " + frameworkName);
    }

    public static String framework() {
        return entryFramework;
    }

    public static synchronized void init(Application app, long hostVersion, String hostVersionName) {
        try {
            File dir = new File(app.getNoBackupFilesDir(), "huawei_trim");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "diagnostic.log");
            if (f.isFile() && f.length() > MAX_FILE_BYTES) {
                File old = new File(dir, "diagnostic.prev.log");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            logFile = f;
            String header = "=== Session Start | host=" + hostVersionName + " (" + hostVersion + ")"
                    + " | framework=" + entryFramework
                    + " | sdk=" + Build.VERSION.SDK_INT
                    + " (" + Build.VERSION.RELEASE + ")"
                    + " | abi=" + (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown")
                    + " ===";
            appendLineLocked(formatLine("BOOT", header));
        } catch (Throwable ignored) {
        }
    }

    public static void info(String message) {
        record("INFO", message);
    }

    public static void warn(String message, Throwable t) {
        String detail = t == null ? message : (message + " -> " + t.getClass().getName() + ": " + t.getMessage());
        record("WARN", detail);
    }

    private static synchronized void record(String level, String message) {
        String line = formatLine(level, message);
        if (BUFFER.size() >= MAX_MEM_LINES) {
            BUFFER.pollFirst();
        }
        BUFFER.addLast(line);
        appendLineLocked(line);
    }

    private static void appendLineLocked(String line) {
        File f = logFile;
        if (f == null) return;
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    public static synchronized String dumpMemoryBuffer() {
        StringBuilder sb = new StringBuilder();
        for (String line : BUFFER) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String formatLine(String level, String msg) {
        String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        return ts + " [" + level + "] " + msg;
    }

    public static void logAndRecord(String message) {
        Log.i(DetailTrimModule.TAG, message);
        info(message);
    }
}
