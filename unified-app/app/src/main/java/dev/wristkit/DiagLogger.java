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
    /**
     * 镜像日志：{@code /sdcard/Android/media/com.huawei.health/wristkit/diagnostic.log}。
     *
     * <p>宿主的 {@code no_backup} 目录要 root 或 adb 才能读，而内置补丁版一旦启动就崩，
     * 用户连腕刻界面都进不去，「导出诊断报告」也就无从谈起。{@code Android/media/<包名>}
     * 是应用自己的外部媒体目录（NPatch 自己也把日志写在这里），无需任何权限即可写，
     * 且用手机上的文件管理器或数据线就能直接看到。
     */
    private static volatile File mirrorFile;
    private static volatile boolean bootstrapTried;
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
            mirrorFile = openMirror(app);
            String header = "=== Session Start | host=" + hostVersionName + " (" + hostVersion + ")"
                    + " | framework=" + entryFramework
                    + " | sdk=" + Build.VERSION.SDK_INT
                    + " (" + Build.VERSION.RELEASE + ")"
                    + " | abi=" + (Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown")
                    + " | pid=" + android.os.Process.myPid()
                    + " ===";
            // init 之前的记录只进了内存环形缓冲（markFramework 在模块加载时就会调用），
            // 落盘时补写回去，否则「框架识别」这类最早期的线索永远拿不到。
            StringBuilder replay = new StringBuilder();
            for (String line : BUFFER) replay.append(line).append('\n');
            appendLineLocked(formatLine("BOOT", header) + (replay.length() == 0 ? "" : "\n" + replay));
        } catch (Throwable ignored) {
        }
    }

    /**
     * 打开外部媒体镜像日志。放 {@code Android/media/<宿主包名>/wristkit/} 下，
     * 免权限、可用文件管理器直接查看——宿主启动即崩时这是唯一能拿到的现场。
     */
    private static File openMirror(Application app) {
        try {
            File root = app.getExternalMediaDirs() != null && app.getExternalMediaDirs().length > 0
                    ? app.getExternalMediaDirs()[0] : null;
            if (root == null) return null;
            File dir = new File(root, "wristkit");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File f = new File(dir, "diagnostic.log");
            if (f.isFile() && f.length() > MAX_FILE_BYTES) {
                File old = new File(dir, "diagnostic.prev.log");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            return f;
        } catch (Throwable ignored) {
            return null;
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
        bootstrapMirror();
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        File f = logFile;
        if (f != null) {
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(bytes);
            } catch (Throwable ignored) {
            }
        }
        File m = mirrorFile;
        if (m != null) {
            try (FileOutputStream out = new FileOutputStream(m, true)) {
                out.write(bytes);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 外部镜像日志的绝对路径，供诊断页直接告诉用户去哪儿找。 */
    public static String mirrorPath() {
        File m = mirrorFile;
        return m == null ? null : m.getAbsolutePath();
    }

    /**
     * 用户自助停用开关。
     *
     * <p>内置补丁版一旦让宿主开不了机，用户既进不去腕刻界面、也没有 root 可以停用模块，
     * 只能重装。所以在外部媒体目录放一个约定文件即可让模块整体不接管：
     * {@code /sdcard/Android/media/com.huawei.health/wristkit/disable}（内容随意）。
     * 用系统文件管理器新建一个空文件就行，删掉即恢复。
     */
    public static boolean isModuleDisabled() {
        bootstrapMirror();
        File m = mirrorFile;
        if (m == null) return false;
        try {
            return new File(m.getParentFile(), "disable").exists();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 在 {@code Application} 还不存在的阶段就把镜像日志打开。
     *
     * <p>模块加载（{@code LSPatchBridge#handleLoadPackage}）比 {@code Application.attach}
     * 早得多；那一小段就崩的话，等 {@link #init} 再去开文件已经来不及。包名用隐藏 API
     * {@code ActivityThread.currentPackageName()} 反射取（编译期不可见），目录与 NPatch
     * 自己的日志同级，方便用户一次找全。
     */
    private static void bootstrapMirror() {
        if (mirrorFile != null || bootstrapTried) return;
        bootstrapTried = true;
        try {
            Object pkg = Class.forName("android.app.ActivityThread")
                    .getMethod("currentPackageName").invoke(null);
            if (!(pkg instanceof String) || ((String) pkg).isEmpty()) return;
            File dir = new File(android.os.Environment.getExternalStorageDirectory(),
                    "Android/media/" + pkg + "/wristkit");
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            mirrorFile = new File(dir, "diagnostic.log");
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

    private static volatile boolean crashHandlerInstalled;

    /**
     * 把未捕获异常写进镜像日志。
     *
     * <p>内置补丁版「打开即闪退」时用户进不去腕刻界面，拿不到任何报告；NPatch 自己的崩溃拦截
     * 只镜像 tag 以 {@code NPatch} 开头的日志，宿主的异常堆栈不会落盘。这里挂一层自己的
     * handler，把堆栈原样写进 {@code Android/media/<宿主包名>/wristkit/diagnostic.log}。
     * 必须链式调用上一个 handler，不能改掉系统的崩溃处理行为。
     */
    public static synchronized void installCrashHandler() {
        if (crashHandlerInstalled) return;
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                record("CRASH", "Uncaught in " + thread.getName() + ": "
                        + Log.getStackTraceString(error));
            } catch (Throwable ignored) {
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
        record("INFO", "crash handler installed, mirror=" + mirrorPath());
    }
}
