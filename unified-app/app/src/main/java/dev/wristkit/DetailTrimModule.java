package dev.wristkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

import java.util.concurrent.atomic.AtomicBoolean;

import dev.wristkit.ui.InAppMiuixHost;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public final class DetailTrimModule extends XposedModule {
    static final String HOST = "com.huawei.health";
    static final String TAG = "HealthDetailTrim";
    static final long VERIFIED_HOST_VERSION = 1700010330L;
    private static final AtomicBoolean PROCESS_INSTALLED = new AtomicBoolean(false);

    private String process;
    private boolean embeddedNoticeAccepted;
    private Activity noticeActivity;
    private AlertDialog embeddedNotice;
    private boolean launchStatusShown;
    private String startupStatus = "failed";

    /**
     * 当前是否运行在「补丁重签名宿主」里（LSPatch / NPatch / 其他基于 XposedBridge 的内嵌框架）。
     *
     * <p>判据刻意做成「不是 LSPosed 就算内置」而不是「等于某个名字」：补丁框架的
     * {@code getFrameworkName()} 各不相同——腕刻自己的旧版适配层返回 {@code "LSPatchBridge"}，
     * 而 NPatch 的 {@code EmbeddedXposedService} 返回 {@code "NPatch"}。按名字白名单写死会
     * 在换框架时静默跳过整块重签名修复层（宿主签名自校验 → 打开即闪退、HMS Core 登录 → 6003、
     * 默认来源未预勾选 → 实况窗静默不出现），而且症状完全不像"框架名不匹配"。
     *
     * <p>LSPosed 走 libxposed API、宿主保持官方签名，这些补丁一个都不需要，也一个都不该装。
     */
    static boolean isEmbeddedPatchFramework(String frameworkName) {
        return frameworkName == null || !frameworkName.startsWith("LSPosed");
    }

    boolean isEmbeddedPatch() {
        return isEmbeddedPatchFramework(getFrameworkName());
    }

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        process = param.getProcessName();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!HOST.equals(param.getPackageName()) || !HOST.equals(process) || !param.isFirstPackage()) return;
        try {
            hook(Application.class.getDeclaredMethod("attach", Context.class))
                    .setId("healthdetails:application")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (PROCESS_INSTALLED.compareAndSet(false, true)) {
                            Application app = (Application) chain.getThisObject();
                            long version = -1L;
                            String versionName = "unknown";
                            try {
                                PackageInfo info = app.getPackageManager().getPackageInfo(HOST, 0);
                                if (info != null) {
                                    version = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                                            ? info.getLongVersionCode()
                                            : info.versionCode;
                                    if (info.versionName != null) versionName = info.versionName;
                                }
                            } catch (Throwable ignored) {
                            }
                            try {
                                install(app, version, versionName);
                            } catch (Throwable error) {
                                Log.e(TAG, "Assistant startup failed", error);
                                recordStartupStatus(app, "failed");
                                app.registerActivityLifecycleCallbacks(
                                        new Application.ActivityLifecycleCallbacks() {
                                    @Override public void onActivityResumed(Activity activity) {
                                        if (isHealthMain(activity)) showLaunchStatus(activity,
                                                isEmbeddedPatch());
                                    }
                                    @Override public void onActivityCreated(Activity activity, Bundle state) {}
                                    @Override public void onActivityStarted(Activity activity) {}
                                    @Override public void onActivityPaused(Activity activity) {}
                                    @Override public void onActivityStopped(Activity activity) {}
                                    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
                                    @Override public void onActivityDestroyed(Activity activity) {
                                        dismissNoticeFor(activity);
                                    }
                                });
                            }
                        }
                        return result;
                    });
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Application hook unavailable", error);
        }
    }

    private void install(Application app, long hostVersion, String hostVersionName) {
        long t0 = android.os.SystemClock.elapsedRealtime();
        boolean embedded = isEmbeddedPatch();
        LinkageDiagnostics.start(app, HOST);
        LinkageDiagnostics.mark(hostVersion == VERIFIED_HOST_VERSION ? "TRIM_EXACT" : "TRIM_COMPAT");
        DiagLogger.init(app, hostVersion, hostVersionName);
        // 宿主启动即崩时用户进不到腕刻界面，必须让堆栈自己落盘（Android/media 镜像日志）。
        DiagLogger.installCrashHandler();
        try {
            InAppMiuixHost.setModuleApkPath(getModuleApplicationInfo().sourceDir);
        } catch (RuntimeException error) {
            Log.w(TAG, "Module logo path unavailable", error);
        }
        ClassLoader loader = app.getClassLoader();
        // 内置（LSPatch / NPatch 重签名）场景专属修复层，必须在任何精简逻辑之前完成接管：
        // 宿主 SecurityChecker 会因 APK 路径含 cache/lspatch 判定被篡改，在登录主交互阶段
        // 直接 System.exit(0)，表现为打开即闪退。LSPosed + 官方原版签名场景完全不介入。
        if (embedded) {
            safeInstall("HostSecurityGuard", () -> HostSecurityGuard.install(this, loader));
            safeInstall("HmsLiteLoginGuard",
                    () -> HmsLiteLoginGuard.install(this, app, loader, hostVersion));
            // 内置补丁版没有独立的腕刻首页：MainActivity.onCreate 里那套
            // 「首次运行预勾选默认来源 + 广播下发配置」永远不会执行。缺少预勾选时
            // enabledPackages 为空，XiaomiLiveRelay.perSource 会把每一张卡都判成
            // 「未勾选」直接拦掉，表现为实况窗静默不出现（联动总开关打开也没用）。
            // ensureDefaults 幂等（defaults.applied 标记），重复调用无副作用。
            safeInstall("SourceDefaults", () -> {
                dev.wristkit.wristlive.SourceSettings.ensureDefaults(app);
                dev.wristkit.wristlive.SourceSettings.pushConfig(app);
            });
        }
        int ready = 0;
        TrimConfig trimConfig = new TrimConfig(app);
        if (safeInstall("TrimConfig", trimConfig::start)) ready++;

        DetailSettings settings = new DetailSettings(app);
        if (safeInstall("DetailSettings", settings::start)) ready++;
        if (safeInstall("NativeDetailRules", () -> NativeDetailRules.install(this))) ready++;
        if (safeInstall("HomeCardFilter", () -> new HomeCardFilter(trimConfig, settings, hostVersion).install(this, loader))) ready++;
        if (safeInstall("SportPageTrim", () -> new SportPageTrim(trimConfig, hostVersion).install(this, loader))) ready++;
        if (safeInstall("DevicePageTrim", () -> new DevicePageTrim(trimConfig, hostVersion).install(this, loader))) ready++;
        if (safeInstall("MinePageTrim", () -> new MinePageTrim(trimConfig, hostVersion).install(this, loader))) ready++;
        if (safeInstall("ArkMarketingFilter", () -> new ArkMarketingFilter(settings).install(this, loader))) ready++;
        if (safeInstall("WeightPageTrim", () -> WeightPageTrim.install(this, loader, settings))) ready++;

        recordStartupStatus(app, ready == 0 ? "failed" : ready < 9 ? "partial"
                : trimConfig.isEnabled() ? "ready" : "paused");
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(Activity activity) {
                try {
                    NativeDetailRules.Page page = NativeDetailRules.pageFor(activity.getClass().getName());
                    if (page != null) NativeDetailRules.attach(activity, page, settings);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onActivityResumed(Activity activity) {
                try {
                    String name = activity.getClass().getName();
                    if ("com.huawei.health.MainActivity".equals(name)) {
                        if (showLaunchStatus(activity, embedded)) return;
                        if (activity.getIntent() != null
                                && "dev.wristkit.DETAIL_SETTINGS".equals(activity.getIntent().getAction())) {
                            activity.getIntent().setAction(android.content.Intent.ACTION_MAIN);
                            activity.getWindow().getDecorView().post(() -> InAppMiuixHost.show(activity));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            @Override public void onActivityPaused(Activity activity) {}

            @Override
            public void onActivityCreated(Activity activity, Bundle state) {
                if (!embedded) {
                    makeSilentAuthActivityTransparent(activity);
                }
            }

            @Override
            public void onActivityStopped(Activity activity) {
                NativeDetailRules.detach(activity);
            }

            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

            @Override
            public void onActivityDestroyed(Activity activity) {
                dismissNoticeFor(activity);
                NativeDetailRules.remove(activity);
            }
        });
        long costMs = android.os.SystemClock.elapsedRealtime() - t0;
        DiagLogger.logAndRecord("Native health trim ready on host " + hostVersionName
                + " (" + hostVersion + ") in " + costMs + "ms");
    }

    private static boolean isHealthMain(Activity activity) {
        return "com.huawei.health.MainActivity".equals(activity.getClass().getName());
    }

    private void recordStartupStatus(Application app, String status) {
        startupStatus = status;
        LinkageDiagnostics.mark("TRIM_STATUS_" + status.toUpperCase(java.util.Locale.ROOT));
        try {
            java.io.File dir = new java.io.File(app.getNoBackupFilesDir(), "huawei_trim");
            if (dir.isDirectory() || dir.mkdirs()) {
                java.nio.file.Files.write(new java.io.File(dir, "hook_status").toPath(),
                        (android.os.Process.myPid() + " " + status + "\n")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (java.io.IOException | RuntimeException error) {
            LinkageDiagnostics.failure("TRIM_STATUS_WRITE_FAILED", error);
            Log.w(TAG, "Could not record hook status", error);
        }
    }

    private String startupMessage() {
        switch (startupStatus) {
            case "ready": return "模块已挂载，精简规则已加载";
            case "paused": return "模块已挂载，精简总开关已关闭";
            case "partial": return "模块已挂载，但部分精简功能初始化失败";
            default: return "模块挂载后初始化失败，请检查诊断日志";
        }
    }

    private boolean showLaunchStatus(Activity activity, boolean embedded) {
        if (embedded) return showEmbeddedNotice(activity);
        if (!launchStatusShown && !activity.isFinishing() && !activity.isDestroyed()) {
            launchStatusShown = true;
            android.widget.Toast.makeText(activity, "腕刻：" + startupMessage(),
                    android.widget.Toast.LENGTH_LONG).show();
        }
        return false;
    }

    private void dismissNoticeFor(Activity activity) {
        if (noticeActivity == activity && embeddedNotice != null) embeddedNotice.dismiss();
    }

    private static boolean safeInstall(String moduleName, Runnable installer) {
        long s0 = android.os.SystemClock.elapsedRealtime();
        try {
            installer.run();
            LinkageDiagnostics.mark("TRIM_COMPONENT_READY_" + moduleName);
            DiagLogger.info("Submodule ready: " + moduleName + " ("
                    + (android.os.SystemClock.elapsedRealtime() - s0) + "ms)");
            return true;
        } catch (Throwable t) {
            LinkageDiagnostics.failure("TRIM_COMPONENT_FAILED_" + moduleName, t);
            DiagLogger.warn("Submodule skipped: " + moduleName, t);
            Log.w(TAG, moduleName + " install skipped on this host/OS", t);
            return false;
        }
    }

    private boolean showEmbeddedNotice(Activity activity) {
        if (embeddedNoticeAccepted || activity.isFinishing() || activity.isDestroyed()) return false;
        if (embeddedNotice != null) return true;
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("腕刻内置版 · 使用须知")
                .setMessage("挂载状态：" + startupMessage() + "\n\n功能：按开关精简广告、推广卡片、商城入口与角标；"
                        + "可在设置里开启手机与手表联动，把手机上正在进行的实况（计时器、外卖、导航等）推到手表。\n\n"
                        + "设置：进入华为运动健康的「我的」，长按底部「关于」打开助手设置。\n\n"
                        + "联动前提：需要在系统设置里给华为运动健康开启通知使用权。\n\n"
                        + "局限：内置版拿不到系统界面的流体云渲染通道，实况窗正文取自通知自带文案，"
                        + "进度取自通知自身的进度条；倒计时与卡片模板可能不如官方版完整。"
                        + "重签名后，账号登录、切换账号或 HMS 服务可能受系统兼容性影响。遇到闪退可改用官方版。\n\n"
                        + "本项目为独立第三方项目，仅供个人学习交流。")
                .setCancelable(false)
                .setPositiveButton("跳过（5s）", (value, which) -> embeddedNoticeAccepted = true)
                .create();
        dialog.show();
        embeddedNotice = dialog;
        noticeActivity = activity;
        android.widget.Button skip = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        skip.setEnabled(false);
        CountDownTimer timer = new CountDownTimer(5_000L, 1_000L) {
            @Override public void onTick(long remaining) {
                skip.setText("跳过（" + ((remaining + 999L) / 1_000L) + "s）");
            }

            @Override public void onFinish() {
                skip.setText("跳过");
                skip.setEnabled(true);
            }
        };
        dialog.setOnDismissListener(value -> {
            timer.cancel();
            embeddedNotice = null;
            noticeActivity = null;
        });
        timer.start();
        return true;
    }

    @SuppressWarnings("deprecation")
    private static void makeSilentAuthActivityTransparent(Activity activity) {
        String name = activity.getClass().getName();
        if (!"com.huawei.picture.security.account.AccountAgentActivity".equals(name)
                && !"com.huawei.hms.support.picker.activity.AccountPickerSignInHubActivity".equals(name)) {
            return;
        }
        try {
            Window window = activity.getWindow();
            if (window != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    window.setDecorFitsSystemWindows(false);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    window.setStatusBarContrastEnforced(false);
                    window.setNavigationBarContrastEnforced(false);
                }
                window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                window.setStatusBarColor(Color.TRANSPARENT);
                window.setNavigationBarColor(Color.TRANSPARENT);
                window.setWindowAnimations(0);
                window.setDimAmount(0f);
            }
            activity.overridePendingTransition(0, 0);
        } catch (Throwable ignored) {
        }
    }
}
