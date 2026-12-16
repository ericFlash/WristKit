package dev.wristkit.wristlive;

import android.app.NotificationManager;
import android.content.ContentProvider;
import android.content.ContentProviderClient;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import dev.wristkit.PlatformProfile;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cross-process settings & IPC provider shared between the assistant UI,
 * com.miui.notification (Super Island catalog), and com.huawei.health
 * (Watch Live Window relay & Bidirectional/Unidirectional DND sync).
 */
public final class SourceSettings extends ContentProvider {
    public static final Uri URI = Uri.parse("content://dev.wristkit.sources");

    /**
     * 配置推送广播。
     *
     * <p>ColorOS 上 {@code com.huawei.health} 的 targetSdk 是 35，受 Android 11+
     * 包可见性限制，它在 PackageManager 层根本解析不到本应用的 Provider
     * （表现为 {@code Failed to find provider info}）。Provider 这条路只能作为
     * 兜底，真正可靠的配置下发是这条广播：界面侧每次改动主动推给宿主进程，
     * 宿主在 {@code :DaemonService} 里动态注册接收器接住。
     */
    public static final String ACTION_PUSH_CONFIG = "dev.wristkit.PUSH_CONFIG";
    public static final String EXTRA_CONFIG = "config";

    public static final String LINKAGE_ENABLED_KEY = "linkage.enabled";
    /** 宿主包名：内置补丁版里本进程就是宿主，据此判断快照写在谁的目录下。 */
    public static final String HOST_PACKAGE = "com.huawei.health";
    /** 内置补丁版的跨进程配置快照（parcel 后的 Bundle），见 {@link #localConfig}。 */
    private static final String SNAPSHOT_NAME = "sources_snapshot.bin";
    static final Uri LINKAGE_URI = URI.buildUpon().appendPath("linkage").build();
    static final Uri DND_REQUEST_URI = URI.buildUpon().appendPath("dnd-request").build();

    public static final int FOCUS = 1;
    public static final int MEDIA = 2;
    public static final int CALL = 4;
    public static final int OBSERVED = 8;
    /** 系统发现：装有 Seedling SDK 标记（Provider/Intent）的流体云能力应用。 */
    public static final int SYSTEM = 16;

    public static final int DND_OFF = 0;
    public static final int DND_BIDIRECTIONAL = 1;
    public static final int DND_PHONE_TO_WATCH = 2;
    public static final int DND_WATCH_TO_PHONE = 3;

    private static final String KEY_LIVE_ENABLED = "live.enabled";
    private static final String KEY_LIVE_SYNC_ALL_FOCUS = "live.sync_all_focus";
    private static final String KEY_LIVE_SYNC_MEDIA = "live.sync_media";
    private static final String KEY_LIVE_SYNC_CALL = "live.sync_call";
    /**
     * 宽松来源模式：把「用户已勾选来源」的常驻通知也当作实况候选。
     * Android 16 之前的 ColorOS 流体云不带原生提升标记，只能靠这条路径识别。
     */

    /**
     * 实况窗模板类型。华为官方文档中 3 表示「进度可视化」模板，
     * 1 表示基础文本模板。项目的进度参数一直写死为 1，
     * 手表端是否按 1 渲染进度条需真机比对，故做成可切换。
     */
    private static final String KEY_LIVE_PROGRESS_TEMPLATE = "live.progress_template";

    /** 勿扰穿透名单：这些包名的通知在手机勿扰期间仍然推送到手表。 */
    private static final String KEY_DND_PASS_APPS = "dnd.pass_apps";

    private static final String KEY_DND_MODE = "dnd.mode";
    private static final String KEY_DND_LAST_DIR = "dnd.last_sync_dir";
    private static final String KEY_DND_LAST_TIME = "dnd.last_sync_time";
    private static final String KEY_DND_LAST_STATE = "dnd.last_sync_state";
    private static final String KEY_DND_WATCH_STATE = "dnd.last_watch_state";

    private static final String KEY_DND_CONFIRMED = "dnd.confirmed";
    private static final String KEY_DND_STATUS = "dnd.status";
    private static final String KEY_DND_REQUEST = "dnd.request";

    /** Provider 不可达日志的限流时间戳（elapsedRealtime）。 */
    private static volatile long unreachableLoggedAt;
    private int expectedWatch = -1;
    private int expectedPhone = -1;
    private long watchEchoUntil;
    private long phoneEchoUntil;
    private Map<String, Source> cachedCatalog;

    public static boolean isSupportedPhone() {
        return PlatformProfile.isSupported();
    }

    /** 当前设备的厂商家族名，用于 UI 文案。 */
    public static String phoneFamilyLabel() {
        return PlatformProfile.familyLabel();
    }

    public static boolean isLinkageEnabled(Context context) {
        return isSupportedPhone() && prefs(context).getBoolean(LINKAGE_ENABLED_KEY, false);
    }

    public static void setLinkageEnabled(Context context, boolean enabled) {
        if (enabled && !isSupportedPhone()) return;
        prefs(context).edit().putBoolean(LINKAGE_ENABLED_KEY, enabled).apply();
        publish(context);
    }

    /**
     * 通知宿主「配置变了」：本地观察者 + 广播推送。
     *
     * <p>广播是 ColorOS 上唯一真正到达宿主进程的路径，见
     * {@link #ACTION_PUSH_CONFIG} 的说明。
     */
    private static void publish(Context context) {
        try {
            context.getContentResolver().notifyChange(LINKAGE_URI, null);
        } catch (RuntimeException ignored) {
            // Provider 不可用时通知失败不影响广播。
        }
        pushConfig(context);
    }

    /**
     * 把完整配置打包后广播给 {@code com.huawei.health:DaemonService}。
     *
     * <p>宿主收到后写入进程内缓存，{@code XiaomiLiveRelay} 优先使用它，
     * 不再依赖跨进程 Provider 是否可见。
     */
    public static void pushConfig(Context context) {
        if (context == null) return;
        try {
            Bundle config = buildConfig(context);
            // 官方卡包档案随配置下发，宿主侧字段级映射即时升级，不依赖编译期写死。
            // 扫描较重（root tar 36MB 解析）不能卡 UI 线程：有缓存先随包下发，
            // 后台线程做指纹节流重扫；首次无缓存时扫完补推一次（递归深度 1）。
            try {
                String profiles = UpkProfileScanner.profiles(context);
                boolean hadCache = profiles != null && !profiles.isEmpty();
                if (hadCache) {
                    if (profiles.length() > 400_000) {
                        int cut = profiles.lastIndexOf('}');
                        profiles = cut > 0 ? profiles.substring(0, cut + 1) : null;
                    }
                    if (profiles != null) config.putString("profiles", profiles);
                }
                final android.content.Context app = context.getApplicationContext();
                new Thread(() -> {
                    try {
                        UpkProfileScanner.scanIfNeeded(app);
                        if (!hadCache) {
                            String fresh = UpkProfileScanner.profiles(app);
                            if (fresh != null && !fresh.isEmpty()) pushConfig(app);
                        }
                    } catch (Throwable ignored) {
                    }
                }, "upk-scan").start();
            } catch (Throwable profileError) {
                android.util.Log.w("SourceSettings", "profile scan skipped", profileError);
            }
            // 三个通道各管一段：快照文件覆盖内置版的跨进程读（Provider 不存在、
            // 广播看时机），广播覆盖外置版的 DaemonService，prefs 变化通知覆盖 UI。
            // 快照只在进程属于宿主包时才有意义：外置版界面跑在 dev.wristkit 里，
            // 写出来的是模块自己的 no_backup 目录，宿主进程读不到，纯属浪费 I/O。
            if (HOST_PACKAGE.equals(context.getPackageName())) {
                writeSnapshot(context, config);
            }
            Intent intent = new Intent(ACTION_PUSH_CONFIG);
            intent.putExtra(EXTRA_CONFIG, config);
            context.sendBroadcast(intent);
        } catch (RuntimeException error) {
            android.util.Log.w("SourceSettings", "pushConfig failed", error);
        }
    }

    /**
     * 进程内直读配置：内置补丁版（模块 APK 被内嵌进宿主）专用。
     *
     * <p>LSPatch / NPatch 只是把模块的 dex+assets 注入宿主，<b>不会合并模块清单</b>，
     * 所以本 Provider 在宿主里根本不存在——{@link #callHost} 恒返回 null，
     * {@link #ACTION_PUSH_CONFIG} 广播又要等 DaemonService 把接收器注册上才收得到
     * （宿主进程启动顺序不确定，安装后首次广播大概率丢失）。两者一起失效时
     * {@code XiaomiLiveRelay} 会把所有实况来源判成「无配置」整体拦掉。
     *
     * <p>内置版里界面与通知转发分别跑在宿主主进程和 {@code :DaemonService}，
     * {@code SharedPreferences} 的进程内缓存不跨进程刷新，因此配置不靠 prefs
     * 共享，而是每次推送时把整包 {@link Bundle} parcel 成快照文件，
     * 读侧按文件 mtime 判断是否需要重新读盘。LSPosed 模式下界面在模块自己的
     * 包名进程里跑，快照写在模块的 no_backup 目录，宿主进程读不到，
     * 自动退回原来的三级兜底。
     *
     * @return 与 {@link #pushConfig} 同构的配置包；非内置版或从未推送过时返回 null。
     */
    public static Bundle localConfig(Context host) {
        if (host == null) return null;
        try {
            File file = snapshotFile(host);
            if (!file.isFile()) return null;
            long modified = file.lastModified();
            long length = file.length();
            // 每条通知都会问一次，同一个 (mtime, 长度) 说明没改过，直接用上次结果。
            // 单看 mtime 不够：部分文件系统时间粒度是秒，同一秒内的连续两次推送
            // 会被误判成「没变」，新勾选的应用就永远不生效。
            Bundle cached = snapshotCache;
            if (cached != null && modified == snapshotMtime && length == snapshotLength) return cached;
            byte[] bytes = readFully(file);
            if (bytes == null || bytes.length == 0) return null;
            Parcel parcel = Parcel.obtain();
            try {
                parcel.unmarshall(bytes, 0, bytes.length);
                parcel.setDataPosition(0);
                Bundle config = parcel.readBundle(SourceSettings.class.getClassLoader());
                if (config == null) return null;
                snapshotMtime = modified;
                snapshotLength = length;
                snapshotCache = config;
                return config;
            } finally {
                parcel.recycle();
            }
        } catch (RuntimeException error) {
            android.util.Log.w("SourceSettings", "localConfig failed", error);
            return null;
        }
    }

    /** 把配置快照写到宿主 no_backup 目录，供其他进程（:DaemonService）直读。 */
    private static void writeSnapshot(Context context, Bundle config) {
        File file = snapshotFile(context);
        File tmp = new File(file.getPath() + ".tmp");
        try {
            Parcel parcel = Parcel.obtain();
            byte[] bytes;
            try {
                parcel.writeBundle(config);
                bytes = parcel.marshall();
            } finally {
                parcel.recycle();
            }
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return;
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                // 某些 data 分区不认跨路径 rename，退化成「删了再改名」。
                if (file.exists() && !file.delete()) return;
                if (!tmp.renameTo(file)) tmp.delete();
            }
            snapshotMtime = Long.MIN_VALUE;
            snapshotLength = -1L;
            snapshotCache = null;
        } catch (RuntimeException | java.io.IOException error) {
            android.util.Log.w("SourceSettings", "snapshot write failed", error);
            tmp.delete();
        }
    }

    private static File snapshotFile(Context context) {
        return new File(new File(context.getNoBackupFilesDir(), "huawei_trim"), SNAPSHOT_NAME);
    }

    private static byte[] readFully(File file) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            byte[] bytes = new byte[(int) file.length()];
            int offset = 0;
            while (offset < bytes.length) {
                int read = in.read(bytes, offset, bytes.length - offset);
                if (read <= 0) break;
                offset += read;
            }
            if (offset == bytes.length) return bytes;
            byte[] exact = new byte[offset];
            System.arraycopy(bytes, 0, exact, 0, offset);
            return exact;
        } catch (java.io.IOException error) {
            return null;
        }
    }

    private static volatile long snapshotMtime = Long.MIN_VALUE;
    private static volatile long snapshotLength = -1L;
    private static volatile Bundle snapshotCache;

    /** 组装完整配置包（不含 profiles 与广播，供 pushConfig / localConfig 共用）。 */
    private static Bundle buildConfig(Context context) {
        Bundle config = new Bundle();
        config.putBoolean("liveEnabled", isLinkageEnabled(context) && isLiveEnabled(context));
        config.putBoolean("syncAllFocus", isSyncAllFocus(context));
        config.putBoolean("syncMedia", isSyncMedia(context));
        config.putBoolean("syncCall", isSyncCall(context));
        config.putBoolean("probe", prefs(context).getBoolean("live.probe", false));
        config.putInt("progressTemplate", getProgressTemplate(context));
        java.util.ArrayList<String> enabledPackages = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> categories = new java.util.ArrayList<>();
        java.util.ArrayList<String> disabledPackages = new java.util.ArrayList<>();
        for (Map.Entry<String, Source> entry : list(context).entrySet()) {
            if (!enabled(context, entry.getKey())) {
                // 显式关闭的单独收集：全部应用模式下它是「屏蔽例外」，宿主要按它拦截。
                if (isExplicitlyDisabled(context, entry.getKey())) {
                    disabledPackages.add(entry.getKey());
                }
                continue;
            }
            enabledPackages.add(entry.getKey());
            categories.add(entry.getValue().categories);
        }
        appendMissingEnabled(context, enabledPackages, categories);
        appendMissingDisabled(context, disabledPackages);
        config.putStringArrayList("enabledPackages", enabledPackages);
        config.putIntegerArrayList("categoryValues", categories);
        config.putStringArrayList("disabledPackages", disabledPackages);
        return config;
    }

    /**
     * 把「勾选了、但不在系统来源清单里」的包补进启用列表。
     *
     * <p>ColorOS 没有可枚举的流体云来源目录（{@link #list} 依赖小米的焦点通知分组），
     * 于是 {@code list()} 里没有时钟这类实际在推卡的包。只按 {@code list()} 生成
     * {@code enabledPackages}，推给宿主后会把所有源都判成「未启用」，卡片被整体过滤。
     * 这里以 SharedPreferences 里的真实勾选状态为准补齐——那正是 {@link #enabled} 读的地方。
     */
    private static void appendMissingEnabled(Context context,
                                             java.util.List<String> packages,
                                             java.util.List<Integer> categories) {
        try {
            for (Map.Entry<String, ?> entry : prefs(context).getAll().entrySet()) {
                String key = entry.getKey();
                if (!(entry.getValue() instanceof Boolean) || !((Boolean) entry.getValue())) continue;
                if (!looksLikePackage(key) || packages.contains(key)) continue;
                packages.add(key);
                categories.add(0);
            }
        } catch (RuntimeException ignored) {
            // 补齐失败不影响已收集到的启用项。
        }
    }

    /** 粗判一个偏好键是不是包名（排除 live.* / dnd.* 这类设置项）。 */
    private static boolean looksLikePackage(String key) {
        if (key == null || key.startsWith("live.") || key.startsWith("dnd.")) return false;
        int first = key.indexOf('.');
        return first > 0 && key.indexOf('.', first + 1) > 0 && key.length() < 80;
    }

    /** 与 {@link #appendMissingEnabled} 对称：把「显式关闭、但不在系统来源清单里」的包补进屏蔽列表。 */
    private static void appendMissingDisabled(Context context, java.util.List<String> packages) {
        try {
            for (Map.Entry<String, ?> entry : prefs(context).getAll().entrySet()) {
                String key = entry.getKey();
                if (!(entry.getValue() instanceof Boolean) || ((Boolean) entry.getValue())) continue;
                if (!looksLikePackage(key) || packages.contains(key)) continue;
                packages.add(key);
            }
        } catch (RuntimeException ignored) {
            // 补齐失败不影响已收集到的屏蔽项。
        }
    }

    public static boolean hostLinkageEnabled(Context context) {
        try {
            Bundle result = callHost(context, "linkage_config", null, null);
            return result != null && result.getBoolean("enabled");
        } catch (RuntimeException error) {
            return false;
        }
    }

    /**
     * 跨进程读取本 Provider。
     *
     * <p>不能直接用 {@link android.content.ContentResolver#call(Uri, String, String, Bundle)}：
     * 该方法只查询调用方进程内已缓存的 Provider 句柄，句柄不存在时直接抛
     * {@code IllegalArgumentException: Unknown authority}，不会主动拉取。
     * 被 hook 的宿主进程（如 com.huawei.health:DaemonService）在 ColorOS 上首次调用
     * 时就没有缓存句柄，表现为联动全部静默失效。这里显式获取客户端句柄。
     *
     * @return Provider 返回的 Bundle；无法获取或调用失败时返回 null，由调用方记录诊断。
     */
    public static Bundle callHost(Context context, String method, String arg, Bundle extras) {
        if (context == null || method == null) return null;
        ContentProviderClient client = null;
        // debug 提示：这里每 30 秒最多打一条「Provider 不可达」日志。
        try {
            client = context.getContentResolver().acquireContentProviderClient(URI);
            if (client == null) {
                // ColorOS 的 OplusAppStartupManager 会阻止「其它应用拉起本模块」，
                // 这里每收一条通知都会失败，日志必须限流，否则刷满 logcat。
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - unreachableLoggedAt > 30_000L) {
                    unreachableLoggedAt = now;
                    android.util.Log.w("SourceSettings",
                            "acquireContentProviderClient returned null for " + URI
                                    + " (host cannot start this app on current ROM)");
                }
                return null;
            }
            return client.call(method, arg, extras);
        } catch (RemoteException | RuntimeException error) {
            android.util.Log.w("SourceSettings", "callHost(" + method + ") failed", error);
            return null;
        } finally {
            if (client != null) {
                try {
                    client.close();
                } catch (RuntimeException ignored) {
                    // 关闭失败不影响本次结果。
                }
            }
        }
    }

    public static boolean isCalendarAlarmEnabled(Context context) {
        return prefs(context).getBoolean("calendar.alarm_enabled", false);
    }

    public static void setCalendarAlarmEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("calendar.alarm_enabled", enabled).apply();
    }

    public static boolean sendsToWatch(int mode) {
        return mode == DND_BIDIRECTIONAL || mode == DND_PHONE_TO_WATCH;
    }

    private static boolean sendsToPhone(int mode) {
        return mode == DND_BIDIRECTIONAL || mode == DND_WATCH_TO_PHONE;
    }

    public static void requestPhoneSync(Context context) {
        if (!sendsToWatch(getDndMode(context))) return;
        prefs(context).edit().putLong(KEY_DND_REQUEST, prefs(context).getLong(KEY_DND_REQUEST, 0) + 1)
                .putString(KEY_DND_STATUS, "watch_pending").apply();
        context.getContentResolver().notifyChange(DND_REQUEST_URI, null);
    }

    public static String getDndStatus(Context context) {
        return prefs(context).getString(KEY_DND_STATUS, "");
    }

    /**
     * ColorOS 流体云常见来源应用预置名单。
     *
     * <p>注意：ColorOS 的流体云由场景服务（{@code com.coloros.sceneservice}）代发，
     * 应用只提供数据。这里列的是数据来源应用，不是代发方。任何被探针捕获的新应用
     * 会自动进 OBSERVED 分组，不需要手动维护这个列表。
     */
    private static final String[] ORIGINAL_PACKAGES = {
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "me.ele",
            "com.taobao.taobao",
            "com.taobao.litetao",
            "com.jingdong.app.mall",
            "com.sdu.didi.psnger",
            "com.autonavi.minimap",
            "com.MobileTicket",
            "ctrip.android.view",
            "com.cainiao.wireless",
            "com.sf.activity",
            "com.coloros.alarmclock",
            "com.coloros.weather2"
    };
    private static final String[] ORIGINAL_LABELS = {
            "美团",
            "美团外卖",
            // me.ele 已由饿了么更名「淘宝闪购」（上海拉扎斯，2025），保持包名兼容。
            "淘宝闪购",
            "淘宝",
            "淘宝特价版",
            "京东",
            "滴滴出行",
            "高德地图",
            "铁路12306",
            "携程旅行",
            "菜鸟",
            "顺丰速运",
            "时钟",
            "天气"
    };

    /** 媒体播放类来源：卡片走 media.seedling.client（无通知载体），单独一组便于勾选。 */
    private static final String[] MEDIA_PACKAGES = {
            "tv.danmaku.bili",
            "com.ss.android.ugc.aweme",
            "com.netease.cloudmusic",
            "com.tencent.qqmusic",
            "com.kugou.android",
            "com.kuwo.player",
            "com.ximalaya.ting.android"
    };
    private static final String[] MEDIA_LABELS = {
            "哔哩哔哩",
            "抖音",
            "网易云音乐",
            "QQ音乐",
            "酷狗音乐",
            "酷我音乐",
            "喜马拉雅"
    };

    /** 预置媒体来源包名，供 {@link #list} 与媒体卡归因共用。 */
    public static String[] mediaPackages() {
        return MEDIA_PACKAGES.clone();
    }

    public static final class Source {
        public final String pkg;
        public final String title;
        public final int categories;

        public Source(String pkg, String title, int categories) {
            this.pkg = pkg;
            this.title = title;
            this.categories = categories;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("sources", Context.MODE_PRIVATE);
    }

    public static Map<String, Source> list(Context context) {
        Map<String, Source> sources = new LinkedHashMap<>();
        if (readGroup(context, FOCUS).length() == 0) {
            for (int i = 0; i < ORIGINAL_PACKAGES.length; i++) {
                merge(sources, ORIGINAL_PACKAGES[i], ORIGINAL_LABELS[i], FOCUS);
            }
        }
        if (readGroup(context, MEDIA).length() == 0) {
            for (int i = 0; i < MEDIA_PACKAGES.length; i++) {
                merge(sources, MEDIA_PACKAGES[i], MEDIA_LABELS[i], MEDIA);
            }
        }
        for (int category : new int[]{FOCUS, MEDIA, CALL, SYSTEM, OBSERVED}) {
            JSONObject group = readGroup(context, category);
            group.keys().forEachRemaining(pkg -> merge(sources, pkg, group.optString(pkg, pkg), category));
        }
        return sources;
    }

    /**
     * 系统发现：扫 PackageManager 里带 Seedling SDK 标记的应用。
     *
     * <p>ColorOS 流体云能力应用会在清单里声明 {@code *SeedlingCardWidgetProvider}
     * Provider 或 {@code com.oplus.seedling.action.SEEDLING_CARD} Intent——这是应用
     * 自己集成流体云 SDK 的痕迹，比「等卡片出现才进 OBSERVED」更早一步。实测扫到
     * 录音机、日历、文件管理、时钟、天气、抖音、支付宝、大麦、便签、钱包、音乐等
     * 一批不在预置名单里的应用。结果写进 SYSTEM 分组，UI 标签显示「系统识别」。
     *
     * <p>注意：场景服务代发的应用（京东/美团/饿了么这类无 SDK 标记、数据经
     * {@code com.coloros.sceneservice} 代发的）扫不到，仍靠 OBSERVED 或预置名单。
     */
    public static void discoverSystemSources(Context context) {
        if (context == null) return;
        // 全量扫包较重，24 小时节流一次；已有结果时不阻塞启动。
        long last = prefs(context).getLong("system.discovered_at", 0);
        if (SystemClock.elapsedRealtime() - last < 24 * 3600_000L
                && readGroup(context, SYSTEM).length() > 0) {
            return;
        }
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            Map<String, String> found = new LinkedHashMap<>();
            // 标准 Intent：SEEDLING_CARD / SEEDLING_CARD_UPDATE。
            for (String action : new String[]{
                    "com.oplus.seedling.action.SEEDLING_CARD",
                    "com.oplus.seedling.action.SEEDLING_SERVICE",
                    "oplus.intent.action.SEEDLING_CARD_UPDATE"}) {
                for (android.content.pm.ResolveInfo ri :
                        pm.queryBroadcastReceivers(new Intent(action), 0)) {
                    if (ri.activityInfo != null) markFound(pm, found, ri.activityInfo.packageName);
                }
                for (android.content.pm.ResolveInfo ri :
                        pm.queryIntentServices(new Intent(action), 0)) {
                    if (ri.serviceInfo != null) markFound(pm, found, ri.serviceInfo.packageName);
                }
            }
            // Provider 类名兜底：录音机用自定义 Action（oplus.intent.action.xxx.SEEDLING_CARD），
            // Intent 扫不到，但 Provider 名一定含 Seedling。
            for (android.content.pm.PackageInfo pi :
                    pm.getInstalledPackages(android.content.pm.PackageManager.GET_PROVIDERS)) {
                if (pi.providers == null) continue;
                for (android.content.pm.ProviderInfo provider : pi.providers) {
                    String name = provider.name != null ? provider.name : "";
                    if (name.contains("Seedling") || name.contains("seedling")) {
                        markFound(pm, found, pi.packageName);
                        break;
                    }
                }
            }
            found.remove(context.getPackageName());
            if (found.isEmpty()) return;
            JSONObject group = new JSONObject();
            for (Map.Entry<String, String> entry : found.entrySet()) {
                group.put(entry.getKey(), entry.getValue());
            }
            prefs(context).edit().putString("catalog." + SYSTEM, group.toString())
                    .putLong("system.discovered_at", SystemClock.elapsedRealtime()).apply();
            android.util.Log.i("SourceSettings", "system discovery found " + found.size()
                    + " seedling-capable apps");
        } catch (Throwable error) {
            android.util.Log.w("SourceSettings", "system discovery failed", error);
        }
    }

    private static void markFound(android.content.pm.PackageManager pm,
                                  Map<String, String> found, String pkg) {
        if (pkg == null || found.containsKey(pkg)) return;
        // 无桌面图标的是系统服务进程（pantanal.ums/metis/sceneservice 这类），
        // 不是用户可选的来源应用，过滤掉避免名单噪音。
        if (pm.getLaunchIntentForPackage(pkg) == null) return;
        CharSequence label = null;
        try {
            label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
        } catch (Throwable ignored) {
            // 卸载竞态等，用包名兜底。
        }
        found.put(pkg, label == null || label.length() == 0 ? pkg : label.toString());
    }

    public static int catalogCount(Context context) {
        return list(context).size();
    }

    public static boolean hasXiaomiCatalog(Context context) {
        return readGroup(context, FOCUS).length() > 0
                || readGroup(context, MEDIA).length() > 0
                || readGroup(context, CALL).length() > 0;
    }

    private static void merge(Map<String, Source> sources, String pkg, String title, int category) {
        Source old = sources.get(pkg);
        String label = title.equals(pkg) && old != null ? old.title : title;
        sources.put(pkg, new Source(pkg, label, category | (old == null ? 0 : old.categories)));
    }

    private static JSONObject readGroup(Context context, int category) {
        try {
            return new JSONObject(prefs(context).getString("catalog." + category, "{}"));
        } catch (JSONException ignored) {
            return new JSONObject();
        }
    }

    public static void setEnabled(Context context, String name, boolean enabled) {
        prefs(context).edit().putBoolean(name, enabled).apply();
        publish(context);
    }

    public static boolean enabled(Context context, String name) {
        return prefs(context).getBoolean(name, false);
    }

    /**
     * 手工添加一个来源应用：写进 OBSERVED 分组并直接勾选启用。
     *
     * <p>存在的理由是 ColorOS 的包可见性：宿主 {@code com.huawei.health} 的
     * targetSdk 是 35，从宿主进程里枚举不到全部已安装应用，场景代发卡若还没出现
     * 过一次，自动发现也就还没有它的痕迹。此时让用户直接指定包名是唯一出路。
     *
     * <p>与 {@link #markObservedLocal} 的区别是这里<b>不做</b>「必须已安装」和
     * 「必须有官方模板」两道准入：手工添加是用户的明确意图，拦下来只会让人以为
     * 按钮坏了。真正跑不起来的组合在实测里会表现为卡片不出现，比静默拒绝更好排查。
     */
    public static boolean addManualSource(Context context, String pkg, String label) {
        if (context == null) return false;
        String name = pkg == null ? "" : pkg.trim();
        if (!validPackage(name)) return false;
        try {
            String text = label == null ? "" : label.trim();
            if (text.isEmpty() || text.length() > 120) {
                text = appLabel(context, name);
                if (text == null || text.isEmpty() || text.equals(name)) text = name;
            }
            JSONObject group = readGroup(context, OBSERVED);
            // 满员淘汰最旧，与 markObservedLocal 同策略。
            while (group.length() >= 512 && !group.has(name)) {
                group.remove(group.keys().next());
            }
            group.put(name, text);
            prefs(context).edit()
                    .putString("catalog." + OBSERVED, group.toString())
                    // 手工添加的语义就是「我要转发它」，顺带勾上，省一次点击。
                    .putBoolean(name, true)
                    .apply();
            publish(context);
            android.util.Log.i("SourceSettings", "manual source added pkg=" + name + " label=" + text);
            return true;
        } catch (JSONException | RuntimeException error) {
            android.util.Log.w("SourceSettings", "addManualSource failed", error);
            return false;
        }
    }

    /**
     * 内置补丁版：直接消费宿主进程内暂存的场景代发发现。
     *
     * <p>宿主（{@code com.huawei.health:DaemonService}）在 {@code
     * XiaomiLiveRelay#markObserved} 里把 {@code {pkg:label}} 写进
     * {@code SharedPreferences("wristkit_pending")}。外置版的交接靠
     * {@code ACTION_PULL} 有序广播，但内置补丁版不合并模块清单，
     * {@link ObservedReceiver} 根本不存在，那份暂存就一直没人读——这正是
     * 「场景代发来源需手工添加」的根因。
     *
     * <p>内置版里界面和转发都在同一个 APK、同一个 UID 下，直接读盘即可，不需要 IPC。
     * 因此这里的修复不是「给用户一个输入框」，而是让自动发现重新闭合。
     *
     * @return 新入册的应用数（0 表示没有新发现，不代表失败）。
     */
    public static int consumePendingObserved(Context context) {
        if (context == null) return 0;
        try {
            String raw = context.getSharedPreferences("wristkit_pending", Context.MODE_PRIVATE)
                    .getString("observed", null);
            if (raw == null || raw.isEmpty()) return 0;
            JSONObject map = new JSONObject(raw);
            Map<String, Source> known = list(context);
            int added = 0;
            java.util.Iterator<String> keys = map.keys();
            while (keys.hasNext()) {
                String pkg = keys.next();
                if (known.containsKey(pkg)) continue;
                markObservedLocal(context, pkg, map.optString(pkg), null);
                if (list(context).containsKey(pkg)) added++;
            }
            if (added > 0) {
                android.util.Log.i("SourceSettings", "pending observed consumed +" + added);
            }
            return added;
        } catch (JSONException | RuntimeException error) {
            android.util.Log.w("SourceSettings", "consumePendingObserved failed", error);
            return 0;
        }
    }

    /**
     * 默认挂载的应用：首次安装/清空配置后预勾选，用户可随时关闭。
     *
     * <p>覆盖最常用的实况场景——时钟计时器、外卖配送（京东/美团/饿了么）、打车导航。
     * 预勾选只是「初始值」，之后一切以用户开关为准（关闭过就不会被重新打开）。
     */
    private static final String[] DEFAULT_ENABLED = {
            "com.coloros.alarmclock", "com.oplus.alarmclock", "com.android.deskclock",
            "com.jingdong.app.mall", "com.sankuai.meituan", "me.ele",
            "com.sdu.didi.psnger", "com.autonavi.minimap"
    };

    /** 首次运行时给常用应用挂上默认开关；已处理过则跳过（尊重用户后续改动）。 */
    public static void ensureDefaults(Context context) {
        if (context == null) return;
        try {
            android.content.SharedPreferences prefs = prefs(context);
            if (prefs.getBoolean("defaults.applied", false)) {
                migrateDiDiTypo(prefs);
                return;
            }
            android.content.SharedPreferences.Editor editor = prefs.edit();
            for (String pkg : DEFAULT_ENABLED) {
                if (!prefs.contains(pkg)) editor.putBoolean(pkg, true);
            }
            editor.putBoolean("defaults.applied", true);
            editor.apply();
            publish(context);
        } catch (RuntimeException error) {
            android.util.Log.w("SourceSettings", "ensureDefaults failed", error);
        }
    }

    /**
     * 修早期版本把滴滴包名写成 {@code com.sdu.didi.psenger}（正确是 {@code psnger}）留下的残键。
     *
     * <p>写错的键对应的包根本不存在，所以没造成误转发，但用户的滴滴默认开关因此一直是关的。
     * 把残键的值搬到正确包名上（不覆盖用户显式设过的值），再删掉残键。
     */
    private static void migrateDiDiTypo(android.content.SharedPreferences prefs) {
        final String typo = "com.sdu.didi.psenger";
        final String fixed = "com.sdu.didi.psnger";
        try {
            if (!prefs.contains(typo)) return;
            boolean value = prefs.getBoolean(typo, false);
            android.content.SharedPreferences.Editor editor = prefs.edit();
            if (value && !prefs.contains(fixed)) editor.putBoolean(fixed, true);
            editor.remove(typo).apply();
            android.util.Log.i("SourceSettings", "migrated diDi typo key, value=" + value);
        } catch (RuntimeException error) {
            android.util.Log.w("SourceSettings", "migrateDiDiTypo failed", error);
        }
    }

    /** 该来源是否被用户显式关闭（区别于「从未设置」——未设置按模式默认）。 */
    public static boolean isExplicitlyDisabled(Context context, String name) {
        android.content.SharedPreferences prefs = prefs(context);
        return prefs.contains(name) && !prefs.getBoolean(name, true);
    }

    /**
     * 生效态勾选：全部应用模式下「从未设置」默认转发、显式关闭即屏蔽；
     * 仅选中模式下仅显式开启才转发。
     */
    public static boolean effectiveEnabled(Context context, String name) {
        return isSyncAllFocus(context) ? !isExplicitlyDisabled(context, name) : enabled(context, name);
    }

    public static boolean isLiveEnabled(Context context) {
        return prefs(context).getBoolean(KEY_LIVE_ENABLED, true);
    }

    public static void setLiveEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LIVE_ENABLED, enabled).apply();
        publish(context);
    }

    public static boolean isSyncAllFocus(Context context) {
        return prefs(context).getBoolean(KEY_LIVE_SYNC_ALL_FOCUS, false);
    }

    public static void setSyncAllFocus(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LIVE_SYNC_ALL_FOCUS, enabled).apply();
        publish(context);
    }

    public static boolean isSyncMedia(Context context) {
        return prefs(context).getBoolean(KEY_LIVE_SYNC_MEDIA, false);
    }

    public static void setSyncMedia(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LIVE_SYNC_MEDIA, enabled).apply();
        publish(context);
    }

    public static boolean isSyncCall(Context context) {
        return prefs(context).getBoolean(KEY_LIVE_SYNC_CALL, false);
    }

    public static void setSyncCall(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LIVE_SYNC_CALL, enabled).apply();
        publish(context);
    }

    /**
     * 实况窗模板类型：1 = 基础文本，3 = 进度可视化（华为官方取值）。
     * 默认 1，与改动前的行为一致；改 3 用于真机比对进度条是否出现。
     */
    public static int getProgressTemplate(Context context) {
        return prefs(context).getInt(KEY_LIVE_PROGRESS_TEMPLATE, 1) == 3 ? 3 : 1;
    }

    public static void setProgressTemplate(Context context, int template) {
        prefs(context).edit().putInt(KEY_LIVE_PROGRESS_TEMPLATE, template == 3 ? 3 : 1).apply();
        publish(context);
    }

    /**
     * 勿扰穿透名单。手机处于勿扰、通知按规则本该被拦下时，
     * 名单内应用的通知仍然推送到手表，避免漏掉家人消息这类关键提醒。
     */
    public static java.util.Set<String> getDndPassApps(Context context) {
        String raw = prefs(context).getString(KEY_DND_PASS_APPS, "");
        java.util.Set<String> packages = new java.util.LinkedHashSet<>();
        if (raw == null || raw.isEmpty()) return packages;
        for (String item : raw.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) packages.add(trimmed);
        }
        return packages;
    }

    public static void setDndPassApps(Context context, java.util.Set<String> packages) {
        StringBuilder builder = new StringBuilder();
        if (packages != null) {
            for (String item : packages) {
                if (item == null || item.trim().isEmpty()) continue;
                if (builder.length() > 0) builder.append(',');
                builder.append(item.trim());
            }
        }
        prefs(context).edit().putString(KEY_DND_PASS_APPS, builder.toString()).apply();
        publish(context);
    }

    public static boolean isDndPassApp(Context context, String packageName) {
        return packageName != null && getDndPassApps(context).contains(packageName);
    }

    public static int getDndMode(Context context) {
        return isLinkageEnabled(context) ? getDndPreference(context) : DND_OFF;
    }

    public static int getDndPreference(Context context) {
        int mode = prefs(context).getInt(KEY_DND_MODE, DND_OFF);
        return sendsToPhone(mode) ? DND_WATCH_TO_PHONE : DND_OFF;
    }

    public static void setDndMode(Context context, int mode) {
        int safe = sendsToPhone(mode) ? DND_WATCH_TO_PHONE : DND_OFF;
        prefs(context).edit().putInt(KEY_DND_MODE, safe).remove(KEY_DND_STATUS).apply();
    }

    public static String getLastDndSyncDir(Context context) {
        return prefs(context).getString(KEY_DND_LAST_DIR, "");
    }

    public static long getLastDndSyncTime(Context context) {
        SharedPreferences settings = prefs(context);
        return settings.getBoolean(KEY_DND_CONFIRMED, false)
                ? settings.getLong(KEY_DND_LAST_TIME, 0L) : 0L;
    }

    public static int getLastDndSyncState(Context context) {
        return prefs(context).getInt(KEY_DND_LAST_STATE, -1);
    }

    public static int getLastWatchDndState(Context context) {
        return prefs(context).getInt(KEY_DND_WATCH_STATE, -1);
    }

    public static boolean isPhoneDndActive(Context context) {
        int zen = Settings.Global.getInt(context.getContentResolver(), "zen_mode", -1);
        if (zen >= 0) return zen != 0;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return false;
        int filter = manager.getCurrentInterruptionFilter();
        return filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
                && filter != NotificationManager.INTERRUPTION_FILTER_ALL;
    }

    public static boolean hasDndPolicyAccess(Context context) {
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            return nm != null && nm.isNotificationPolicyAccessGranted();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override public boolean onCreate() { return true; }

    /**
     * 解析调用方包名。
     *
     * <p>{@link #getCallingPackage()} 依赖调用方是否被记入 Provider 的调用栈，
     * 经 {@link ContentProviderClient#call} 进入时可能为空。此时退回按调用 UID
     * 反查包名，保证宿主白名单判定不会因 IPC 方式变化而失效。
     */
    private String resolveCaller(Context context) {
        String caller = getCallingPackage();
        if (caller != null) return caller;
        try {
            String[] packages = context.getPackageManager().getPackagesForUid(android.os.Binder.getCallingUid());
            return packages != null && packages.length > 0 ? packages[0] : null;
        } catch (RuntimeException error) {
            return null;
        }
    }

    @Override public synchronized Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        Context context = getContext();
        if (context == null || method == null) return result;
        String caller = resolveCaller(context);

        if ("com.miui.notification".equals(caller) && "catalog".equals(method) && extras != null) {
            int category = extras.getInt("category");
            if (category == FOCUS || category == MEDIA || category == CALL) {
                storeCatalog(category, extras);
            }
            return result;
        }

        if ("com.huawei.health".equals(caller)) {
            switch (method) {
                case "linkage_config":
                    result.putBoolean("enabled", isLinkageEnabled(context));
                    return result;
                case "status": {
                    if (!validPackage(arg)) return result;
                    if (cachedCatalog == null) cachedCatalog = list(context);
                    Source known = cachedCatalog.get(arg);
                    String observedSid = extras == null ? null : extras.getString("sid", null);
                    if (known == null && extras != null && extras.getBoolean("observed")
                            && hasOfficialCard(context, observedSid)) {
                        JSONObject group = readGroup(context, OBSERVED);
                        try {
                            // 满员淘汰最早入册的一条（JSONObject 用 LinkedHashMap
                            // 保插入序，keys().next() 即最旧），避免新发现被永久挡死。
                            while (group.length() >= 512) group.remove(group.keys().next());
                            group.put(arg, extras.getString("label", arg));
                            prefs(context).edit().putString("catalog." + OBSERVED, group.toString()).apply();
                            cachedCatalog = null;
                        } catch (JSONException ignored) { }
                        if (observedSid != null && !observedSid.isEmpty()) {
                            rememberPairing(context, observedSid, arg);
                        }
                    }
                    result.putBoolean("liveEnabled", isLinkageEnabled(context) && isLiveEnabled(context));
                    result.putBoolean("syncAllFocus", isSyncAllFocus(context));
                    result.putBoolean("syncMedia", isSyncMedia(context));
                    result.putBoolean("syncCall", isSyncCall(context));
                    result.putBoolean("probe", prefs(context).getBoolean("live.probe", false));
                    result.putInt("categories", known == null ? 0 : known.categories);
                    // 生效态：全部应用模式下显式关闭=屏蔽，仅选中模式下才要求显式开启。
                    result.putBoolean("enabled", effectiveEnabled(context, arg));
                    return result;
                }
                case "calendar_config":
                    result.putBoolean("enabled", isLinkageEnabled(context) && isCalendarAlarmEnabled(context));
                    return result;
                case "dnd_config":
                    result.putInt("mode", getDndMode(context));
                    result.putLong("request", prefs(context).getLong(KEY_DND_REQUEST, 0));
                    result.putStringArray("passApps", getDndPassApps(context).toArray(new String[0]));
                    return result;
                case "begin_watch_write":
                    if (sendsToWatch(getDndMode(context)) && validDndState(arg)) {
                        expectedWatch = Integer.parseInt(arg);
                        watchEchoUntil = SystemClock.elapsedRealtime() + 8_000;
                        result.putBoolean("allowed", true);
                        putDndStatus(context, "watch_pending");
                    }
                    return result;
                case "end_watch_write":
                    expectedWatch = -1;
                    return result;
                case "phone_changed":
                    if (validDndState(arg)) {
                        int observed = Integer.parseInt(arg);
                        if (expectedPhone == observed && SystemClock.elapsedRealtime() <= phoneEchoUntil) {
                            result.putBoolean("echo", true);
                        } else {
                            expectedPhone = -1;
                        }
                    }
                    return result;
                case "watch_changed":
                    if (isLinkageEnabled(context) && validDndState(arg)) {
                        int state = Integer.parseInt(arg);
                        int previous = getLastWatchDndState(context);
                        prefs(context).edit().putInt(KEY_DND_WATCH_STATE, state).apply();
                        boolean echo = expectedWatch == state && SystemClock.elapsedRealtime() <= watchEchoUntil;
                        if (echo || !sendsToPhone(getDndMode(context))) return result;
                        if (!hasDndPolicyAccess(context)) {
                            putDndStatus(context, "phone_permission");
                            return result;
                        }
                        if (previous != state || isPhoneDndActive(context) != (state == 1)) {
                            expectedPhone = state;
                            phoneEchoUntil = SystemClock.elapsedRealtime() + 3_000;
                            result.putBoolean("apply", true);
                        }
                    }
                    return result;
                case "report_watch_dnd":
                    if (validDndState(arg) && sendsToPhone(getDndMode(context))) {
                        recordDndSync(context, "watch_to_phone", Integer.parseInt(arg));
                    }
                    return result;
                case "report_phone_dnd":
                    if (validDndState(arg) && sendsToWatch(getDndMode(context))) {
                        recordDndSync(context, "phone_to_watch", Integer.parseInt(arg));
                    }
                    return result;
                case "report_phone_guard":
                    if (validDndState(arg) && sendsToWatch(getDndMode(context))) {
                        prefs(context).edit()
                                .putString(KEY_DND_LAST_DIR, "phone_guard")
                                .putBoolean(KEY_DND_CONFIRMED, true)
                                .putLong(KEY_DND_LAST_TIME, System.currentTimeMillis())
                                .putInt(KEY_DND_LAST_STATE, Integer.parseInt(arg))
                                .putString(KEY_DND_STATUS, "watch_dsoftbus_guard")
                                .apply();
                    }
                    return result;
                case "watch_apply_failed":
                    expectedPhone = -1;
                    putDndStatus(context, "phone_failed");
                    return result;
                case "dnd_status":
                    if (arg != null && sendsToWatch(getDndMode(context))) putDndStatus(context, arg);
                    return result;
                default:
                    return result;
            }
        }
        return result;
    }

    private static boolean validDndState(String value) {
        return "0".equals(value) || "1".equals(value);
    }

    private static void putDndStatus(Context context, String status) {
        prefs(context).edit().putString(KEY_DND_STATUS, status).apply();
    }

    private static void recordDndSync(Context context, String direction, int state) {
        prefs(context).edit().putString(KEY_DND_LAST_DIR, direction)
                .putBoolean(KEY_DND_CONFIRMED, true)
                .putLong(KEY_DND_LAST_TIME, System.currentTimeMillis())
                .putInt(KEY_DND_LAST_STATE, state)
                .remove(KEY_DND_STATUS)
                .apply();
    }

    private void storeCatalog(int category, Bundle extras) {
        ArrayList<String> packages = extras.getStringArrayList("packages");
        ArrayList<String> labels = extras.getStringArrayList("labels");
        if (packages == null || labels == null || packages.size() != labels.size()
                || packages.isEmpty() || packages.size() > 512) return;
        JSONObject group = new JSONObject();
        for (int i = 0; i < packages.size(); i++) {
            String pkg = packages.get(i);
            String label = labels.get(i);
            if (!validPackage(pkg) || label == null || label.length() > 120) continue;
            try {
                group.put(pkg, label);
            } catch (JSONException ignored) { }
        }
        if (group.length() > 0 && getContext() != null) {
            prefs(getContext()).edit().putString("catalog." + category, group.toString()).apply();
            cachedCatalog = null;
        }
    }

    /**
     * 进程内直接写入 OBSERVED 分组。
     *
     * <p>宿主（com.huawei.health）在 ColorOS 上拉不起本模块的 Provider 进程
     * （OplusAppStartupManager 限制），{@link #callHost} 的 {@code status} 入册
     * 路径会静默失败。宿主改发 {@link ObservedReceiver#ACTION_OBSERVED} 广播，
     * 由模块自己的接收器调本方法落盘。语义与 Provider 的 {@code status} 路径一致：
     * 已在任何分组的不重复入册，上限 512。
     */
    public static void markObservedLocal(Context context, String pkg, String label) {
        markObservedLocal(context, pkg, label, null);
    }

    /**
     * 带卡片身份的入册：顺手记录 sid→pkg 配对。upk 官方模板不含来源包名，
     * 配对只能靠运行时数据事件（ui_data options 的 dataSourcePkgName）学习——
     * 学到的配对是「应用名单 × 官方模板」两个目录的连接器，UI 用它给应用
     * 标注「官方卡 N 张」徽标。
     */
    public static void markObservedLocal(Context context, String pkg, String label, String sid) {
        if (context == null || !validPackage(pkg)) return;
        try {
            // 纵深防御：只登记真实安装的应用。正常链路的来源包名全部来自
            // 系统实际推卡；伪造广播或卸载残留的包名（如调试期假包）不进名单、
            // 不进 sid 配对表。
            if (!isInstalled(context, pkg)) {
                android.util.Log.i("SourceSettings", "observed skip (not installed) pkg=" + pkg);
                return;
            }
            // 官方模板准入：「有的添加、没有的不添加」。卡片 serviceId 必须在
            // upk 动态档案表里（=该卡有官方渲染模板、字段语义可精确映射）才
            // 入册应用名单；无模板的降级文本卡来源不入册，避免名单被污染。
            // sid 缺失（旧版宿主广播兼容）按放行处理。
            if (!hasOfficialCard(context, sid)) {
                android.util.Log.i("SourceSettings",
                        "observed skip (no official card) pkg=" + pkg + " sid=" + sid);
                return;
            }
            if (!list(context).containsKey(pkg)) {
                JSONObject group = readGroup(context, OBSERVED);
                // 满员淘汰最旧（插入序头部），新发现不被永久挡死。
                while (group.length() >= 512) group.remove(group.keys().next());
                String name = (label == null || label.isEmpty() || label.length() > 120) ? pkg : label;
                group.put(pkg, name);
                prefs(context).edit().putString("catalog." + OBSERVED, group.toString()).apply();
                android.util.Log.i("SourceSettings", "observed local pkg=" + pkg + " label=" + name);
            }
            if (sid != null && !sid.isEmpty()) rememberPairing(context, sid, pkg);
        } catch (JSONException | RuntimeException error) {
            android.util.Log.w("SourceSettings", "markObservedLocal failed", error);
        }
    }

    /** 官方卡 sid 集合缓存：档案 JSON 较大（113 卡），60 秒内不重复解析。 */
    private static volatile java.util.Set<String> officialSids = null;
    private static volatile long officialSidsAt = 0L;

    /**
     * 判断卡片是否拥有官方 upk 模板。档案由 UpkProfileScanner 扫描 ums
     * 商店生成（同进程 prefs），模板更新后 60 秒内自动跟上。
     */
    private static boolean hasOfficialCard(Context context, String sid) {
        if (sid == null || sid.isEmpty()) return true; // 无身份不拦（兼容旧宿主）
        long now = System.currentTimeMillis();
        java.util.Set<String> cached = officialSids;
        if (cached == null || now - officialSidsAt > 60_000L) {
            java.util.Set<String> sids = new java.util.HashSet<>();
            try {
                String json = context.getSharedPreferences("wristkit_upk", Context.MODE_PRIVATE)
                        .getString("profiles", null);
                if (json != null) {
                    JSONObject root = new JSONObject(json);
                    java.util.Iterator<String> keys = root.keys();
                    while (keys.hasNext()) sids.add(keys.next());
                }
            } catch (JSONException | RuntimeException ignored) {
                // 档案缺失时放行：扫描器还没跑过（首启）不该挡住来源发现。
            }
            officialSids = sids;
            officialSidsAt = now;
            return sids.contains(sid);
        }
        return cached.contains(sid);
    }

    /** sid→pkg 配对落盘（上限 256 条，超过丢最旧）。 */
    private static void rememberPairing(Context context, String sid, String pkg) {
        try {
            JSONObject pairs = new JSONObject(
                    prefs(context).getString("sid_pairs", "{}"));
            if (pkg.equals(pairs.optString(sid, ""))) return;
            while (pairs.length() >= 256) pairs.remove(pairs.keys().next());
            pairs.put(sid, pkg);
            prefs(context).edit().putString("sid_pairs", pairs.toString()).apply();
        } catch (JSONException | RuntimeException error) {
            android.util.Log.w("SourceSettings", "rememberPairing failed", error);
        }
    }

    private static boolean validPackage(String name) {
        return name != null && name.length() <= 180 && name.matches("[A-Za-z][A-Za-z0-9_.]+");
    }

    /** 读应用显示名；包可见性受限或未安装时退回包名（调用方负责再兜底）。 */
    private static String appLabel(Context context, String pkg) {
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            return label == null ? "" : label.toString();
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException error) {
            return "";
        }
    }

    /**
     * 已安装应用清单（供「手工添加来源」选择器用）。
     *
     * <p>ColorOS 的包可见性会挡掉一部分应用，所以这里用三条互补的查询凑名单：
     * 桌面图标查询、{@code QUERY_ALL_PACKAGES} 若被授予则全量，最后再并上
     * {@link #list} 已知来源。查不到的应用仍可手工输入包名。
     *
     * @return 按显示名排序的 {@code pkg → label} 列表。
     */
    public static java.util.List<String[]> installedApps(Context context) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        if (context == null) return out;
        java.util.LinkedHashMap<String, String> found = new java.util.LinkedHashMap<>();
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                if (ri.activityInfo == null || ri.activityInfo.applicationInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || found.containsKey(pkg)) continue;
                String label = appLabel(context, pkg);
                found.put(pkg, label.isEmpty() ? pkg : label);
            }
            for (android.content.pm.PackageInfo pi : pm.getInstalledPackages(0)) {
                if (pi.packageName == null || found.containsKey(pi.packageName)) continue;
                String label = appLabel(context, pi.packageName);
                // 无桌面图标且读不到名字的多是系统服务进程，不进候选名单。
                if (label.isEmpty()) continue;
                found.put(pi.packageName, label);
            }
        } catch (RuntimeException ignored) {
            // 查询受限时用已知来源兜底。
        }
        for (Source src : list(context).values()) {
            found.putIfAbsent(src.pkg, src.title);
        }
        for (Map.Entry<String, String> entry : found.entrySet()) {
            out.add(new String[]{entry.getKey(), entry.getValue()});
        }
        out.sort((a, b) -> a[1].compareToIgnoreCase(b[1]));
        return out;
    }

    /** 包名是否真实安装在系统上（防伪造来源污染名单）。 */
    private static boolean isInstalled(Context context, String pkg) {
        try {
            context.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
            return false;
        } catch (RuntimeException error) {
            return true; // pm 异常不误拦真实来源
        }
    }

    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String sort) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
