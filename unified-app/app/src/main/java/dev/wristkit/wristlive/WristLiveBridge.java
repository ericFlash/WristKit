package dev.wristkit.wristlive;

import dev.wristkit.LinkageDiagnostics;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.lang.reflect.Method;

import dev.wristkit.DiagLogger;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 手表实况窗桥：挂在华为运动健康 {@code com.huawei.health:DaemonService} 的通知监听上，
 * 把手机侧的实况活动翻译成华为实况窗。
 *
 * <p>来源侧与品牌无关：
 * <ul>
 *   <li>小米：额外 hook {@code com.miui.notification} 采集超级岛来源名单；</li>
 *   <li>ColorOS：无来源目录，靠流体云标记 {@code op_fluid_*} 或用户勾选的来源识别，
 *       详见 {@link XiaomiLiveRelay#post}（类名沿用历史命名，现同时服务两个平台）。</li>
 * </ul>
 *
 * <p>链路只有一条：把组好的实况包交给宿主内部的 {@code crt.b(StatusBarNotification)}，
 * 由宿主自己下发到手表。不要在这里放行普通通知的原生推表——那会把实况窗退化成
 * 通知推送，不是本模块要的东西。
 */
public final class WristLiveBridge extends XposedModule {
    private static final String HOST = "com.huawei.health";
    private static final String TAG = "FitWristLive";
    private String process = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private ContentObserver settingsObserver;
    private BroadcastReceiver configReceiver;
    private volatile BroadcastReceiver fluidReceiver;
    private Context appContext;
    private NotificationListenerService currentListener;
    private final Runnable replay = () -> replayNotifications();
    private XiaomiLiveRelay relay;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam params) {
        process = params.getProcessName() != null ? params.getProcessName() : "";
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam params) {
        if (!params.isFirstPackage() || Build.VERSION.SDK_INT < 33) return;
        try {
            ClassLoader loader = params.getClassLoader();
            if ("com.miui.notification".equals(params.getPackageName())
                    && "com.miui.notification".equals(process)) {
                new XiaomiCatalog(this, loader);
                return;
            }
            if (!HOST.equals(params.getPackageName())) return;
            if ((HOST + ":DaemonService").equals(process)) {
                installDaemonRelay(loader);
            }
        } catch (Throwable error) {
            LinkageDiagnostics.failure("LIVE_HOOK_FAILED", error);
            Log.w(TAG, "Host live-window interface unavailable", error);
            DiagLogger.warn("WristLiveBridge init failed in " + process, error);
        }
    }

    private void installDaemonRelay(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> listener;
        try {
            listener = Class.forName("com.huawei.bone.ui.setting.NotificationPushListener", false, loader);
        } catch (ClassNotFoundException missing) {
            // 宿主改了通知监听类名（大版本重构）。单独记码，诊断报告才能说清是
            // 「版本没适配」而不是含糊的「桥接初始化失败」。
            LinkageDiagnostics.mark("LIVE_LISTENER_MISSING");
            throw missing;
        }
        Class<?> handler;
        try {
            // 混淆名，随宿主每次发版都可能变。这是整条实况链路唯一的版本硬依赖。
            handler = Class.forName("crt", false, loader);
        } catch (ClassNotFoundException missing) {
            LinkageDiagnostics.mark("LIVE_HANDLER_MISSING");
            throw missing;
        }
        Object liveHandler = handler.getDeclaredConstructor().newInstance();
        Method forward = handler.getDeclaredMethod("b", StatusBarNotification.class);
        relay = new XiaomiLiveRelay(liveHandler, forward);

        Method connected = listener.getDeclaredMethod("onListenerConnected");
        hook(connected).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    detachListener();
                    currentListener = (NotificationListenerService) chain.getThisObject();
                    LinkageDiagnostics.mark("LIVE_LISTENER_CONNECTED");
                    settingsObserver = new ContentObserver(main) {
                        @Override public void onChange(boolean selfChange) {
                            if (currentListener == null) return;
                            main.removeCallbacks(replay);
                            main.post(replay);
                        }
                    };
                    currentListener.getContentResolver().registerContentObserver(
                            SourceSettings.LINKAGE_URI, false, settingsObserver);
                    // ColorOS 上宿主受包可见性限制（targetSdk 35 + Android 11 规则），
                    // 解析不到本模块的配置 Provider。界面侧改为广播推送配置，
                    // 这里动态注册接收器把它收进进程内缓存。
                    configReceiver = new BroadcastReceiver() {
                        @Override public void onReceive(Context context, Intent intent) {
                            if (intent == null) return;
                            Bundle config = intent.getBundleExtra(SourceSettings.EXTRA_CONFIG);
                            // 扁平 extras 用于 adb 手工下发与调试，字段名与整包一致。
                            if (config == null) config = intent.getExtras();
                            if (config == null || config.isEmpty()) return;
                            XiaomiLiveRelay.applyPushed(config);
                            LinkageDiagnostics.mark("LIVE_CONFIG_PUSHED");
                            Log.i(TAG, "Config pushed, enabled=" + config.get("enabledPackages"));
                            main.removeCallbacks(replay);
                            main.post(replay);
                        }
                    };
                    try {
                        currentListener.registerReceiver(configReceiver,
                                new IntentFilter(SourceSettings.ACTION_PUSH_CONFIG),
                                Context.RECEIVER_EXPORTED);
                    } catch (RuntimeException error) {
                        Log.w(TAG, "Could not register config receiver", error);
                    }
                    // ColorOS：SystemUI 的 Seedling 通道把流体云的真实内容（标题、倒计时、
                    // 进度）广播回来。fluidReceiver 在 installDaemonRelay 末尾用应用
                    // Context 注册，不依赖 onListenerConnected 钩子时序。
                    // 监听连上时 Application 必然就绪，这里再兜底注册一次（幂等）。
                    registerFluidReceiver();
                    // The notification listener can bind before the paired-device service.
                    main.postDelayed(replay, 7_000L);
                    return result;
                });

        // 华为健康可能只覆写带 RankingMap 的重载，也可能两个都覆写。
        // 逐个列出来并全部挂钩，避免只挂单参版本时回调根本不经过我们。
        int postedHooks = 0;
        for (Method method : listener.getDeclaredMethods()) {
            String name = method.getName();
            Class<?>[] types = method.getParameterTypes();
            boolean posted = "onNotificationPosted".equals(name)
                    && types.length >= 1 && types[0] == StatusBarNotification.class;
            boolean removed = "onNotificationRemoved".equals(name)
                    && types.length >= 1 && types[0] == StatusBarNotification.class;
            if (!posted && !removed) continue;
            Log.i(TAG, "hook " + name + "(" + types.length + " args)");
            if (posted) postedHooks++;
            hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        StatusBarNotification notification = (StatusBarNotification) chain.getArg(0);
                        if (notification == null) return chain.proceed();
                        NotificationListenerService service =
                                (NotificationListenerService) chain.getThisObject();
                        if (posted) {
                            // 实况来源被成功转成实况窗后吞掉这次回调，避免手表上
                            // 同时出现“实况卡 + 普通通知”两条。其余通知原样放行，
                            // 由宿主自己按它的规则处理，我们不介入。
                            if (relay.post(service, notification)) return null;
                        } else if (relay.remove(notification)) {
                            return null;
                        }
                        return chain.proceed();
                    });
        }
        if (postedHooks == 0) {
            LinkageDiagnostics.mark("LIVE_HOOK_MISSING");
            Log.w(TAG, "No onNotificationPosted overload found on NotificationPushListener");
        }
        for (String method : new String[]{"onListenerDisconnected", "onDestroy"}) {
            hook(listener.getDeclaredMethod(method)).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (chain.getThisObject() == currentListener) detachListener();
                        return chain.proceed();
                    });
        }
        LinkageDiagnostics.mark("LIVE_READY");
        Log.i(TAG, "Notification bridge listening for live-window sources");

        // fluidReceiver 用应用 Context 注册（不依赖 onListenerConnected 钩子时序）。
        // SystemUI 的 Seedling 通道把流体云真实内容广播回来，按 serviceId 汇合。
        registerFluidReceiver();
    }

    private void registerFluidReceiver() {
        registerFluidReceiver(0);
    }

    private void registerFluidReceiver(int attempt) {
        synchronized (this) {
            registerFluidReceiverLocked(attempt);
        }
    }

    private void registerFluidReceiverLocked(int attempt) {
        if (fluidReceiver != null) return; // 已注册
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (attempt == 0) Log.i(TAG, "Resync: currentApplication=" + app);
            if (app instanceof Context) {
                appContext = ((Context) app).getApplicationContext();
                fluidReceiver = new BroadcastReceiver() {
                    @Override public void onReceive(Context context, Intent intent) {
                        if (intent == null || relay == null) return;
                        // UI 打开界面时拉取暂存的发现列表（有序广播，结果回填给 UI）。
                        if (ObservedReceiver.ACTION_PULL.equals(intent.getAction())) {
                            flushPendingObserved(this, context);
                            return;
                        }
                        String json = intent.getStringExtra(SeedlingBridge.EXTRA_CARD);
                        if (json == null || json.isEmpty()) return;
                        try {
                            relay.applySeedling(json);
                        } catch (RuntimeException error) {
                            Log.w(TAG, "Could not apply fluid card", error);
                        }
                    }
                };
                IntentFilter fluidFilter = new IntentFilter(SeedlingBridge.ACTION_CARD);
                fluidFilter.addAction(ObservedReceiver.ACTION_PULL);
                appContext.registerReceiver(fluidReceiver,
                        fluidFilter,
                        Context.RECEIVER_EXPORTED);
                Log.i(TAG, "Resync: fluid receiver registered (attempt " + attempt + ")");
                // 接收器就绪，通知 SystemUI 侧所有探针重发当前快照。
                // 首发广播如果撞上宿主重启窗口就永久丢了（探针只在文本变化时才播），
                // 这一发补上——静止卡片也能在宿主就绪后立刻推表。
                appContext.sendBroadcast(new Intent(SeedlingBridge.ACTION_RESYNC)
                        .setPackage("com.android.systemui"));
                Log.i(TAG, "Resync: broadcast sent to SystemUI");
            } else {
                // Application 还没建好。指数退避重试，最多 10 次。
                // 不走 main.postDelayed：实测进程冷启动阶段该 Handler 的延时消息
                // 会静默丢失（主线程 Looper 正常泵但回调永不到达），换裸线程睡眠重试。
                if (attempt < 10) {
                    long delay = Math.min(300L << attempt, 10_000L);
                    if (attempt <= 3) Log.i(TAG, "Resync: app not ready, retry #" + (attempt + 1) + " in " + delay + "ms");
                    Thread retry = new Thread(() -> {
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException interrupted) {
                            return;
                        }
                        registerFluidReceiver(attempt + 1);
                    }, "wristkit-fluid-register");
                    retry.setDaemon(true);
                    retry.start();
                } else {
                    Log.w(TAG, "Resync: app never became available");
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Resync: register fluid receiver failed (attempt " + attempt + ")", error);
        }
    }

    /**
     * 把宿主侧暂存的发现列表回填给 UI（ACTION_PULL 有序广播的结果载荷）。
     *
     * <p>ColorOS 禁止宿主冷启动模块进程（Provider 与显式广播都被 oplus startup 拦），
     * 入册数据只能等用户打开模块界面时交接：UI 发本拉取，宿主在这里应答。
     * 暂存不清空——入册幂等，重复拉取无害，清了反而可能丢单。
     */
    private void flushPendingObserved(BroadcastReceiver receiver, Context context) {
        try {
            android.content.SharedPreferences pending =
                    context.getSharedPreferences("wristkit_pending", Context.MODE_PRIVATE);
            String raw = pending.getString("observed", null);
            if (raw == null || raw.isEmpty()) return;
            android.os.Bundle result = new android.os.Bundle();
            result.putString(ObservedReceiver.EXTRA_ENTRIES, raw);
            receiver.setResultExtras(result);
        } catch (RuntimeException error) {
            Log.w(TAG, "flush pending observed failed", error);
        }
    }

    private void replayNotifications() {
        NotificationListenerService service = currentListener;
        if (service == null) return;
        // 不依赖 hostLinkageEnabled：ColorOS 的包可见性会让宿主完全拿不到配置
        // Provider，若在这里提前返回，重放永远不会发生。逐条交给 relay 判定，
        // 它会依次尝试广播配置、Provider、进程内缓存。
        try {
            StatusBarNotification[] items = service.getActiveNotifications();
            if (items == null) return;
            for (StatusBarNotification notification : items) {
                try {
                    relay.post(service, notification);
                } catch (ReflectiveOperationException | RuntimeException error) {
                    Log.w(TAG, "Could not replay live window", error);
                }
            }
        } catch (RuntimeException error) {
            LinkageDiagnostics.failure("LIVE_NOTIFICATION_READ_FAILED", error);
            Log.w(TAG, "Could not read active notifications", error);
        }
    }

    private void detachListener() {
        main.removeCallbacks(replay);
        if (currentListener != null && settingsObserver != null) {
            currentListener.getContentResolver().unregisterContentObserver(settingsObserver);
        }
        if (currentListener != null && configReceiver != null) {
            try {
                currentListener.unregisterReceiver(configReceiver);
            } catch (RuntimeException ignored) {
                // 未注册成功时注销会抛 IllegalArgumentException，忽略。
            }
        }
        if (appContext != null && fluidReceiver != null) {
            try {
                appContext.unregisterReceiver(fluidReceiver);
            } catch (RuntimeException ignored) {
                // 未注册成功时注销会抛 IllegalArgumentException，忽略。
            }
        }
        currentListener = null;
        settingsObserver = null;
        configReceiver = null;
        fluidReceiver = null;
        if (relay != null) relay.finishAll();
    }
}
