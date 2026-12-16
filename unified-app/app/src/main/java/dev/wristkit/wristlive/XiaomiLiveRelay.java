package dev.wristkit.wristlive;

import dev.wristkit.LinkageDiagnostics;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Process;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.Html;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import dev.wristkit.PlatformProfile;

import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Translates Xiaomi HyperOS Super Island / Focus Notifications (miui.focus.param),
 * Android Promoted Ongoing notifications, and optional Media/Call live activities
 * into Huawei Watch FIT 5 native Live Window packets.
 */
final class XiaomiLiveRelay {
    private static final String TAG = "FitWristLive";
    private static final int MAX_ACTIVE = 16;

    private static final Pattern INLINE_FORMAT = Pattern.compile(
            "(?i)</?(?:font|span|strong|b|em|i|u|br)(?=\\s|/?>)[^>]*>");
    /**
     * 流体云 serviceId 的形状：9 位纯数字（实测 268451854 计时器、268452006 媒体）。
     *
     * <p>用它区分「ColorOS 把 serviceId 写进 tag」和普通业务 tag，避免把 {@code order-42}
     * 这种字符串 tag 误当成流体云卡片。
     */
    private static final Pattern NUMERIC_SERVICE_ID = Pattern.compile("\\d{6,}");
    /** 剩余不足这个时间就不再报结束时刻，改说「即将结束」。 */
    private static final long ENDING_SOON_MS = 60_000L;
    private static final long MAX_TIMER_MS = 7L * 24 * 60 * 60 * 1000;
    /**
     * 流体云通知被系统撤下后，卡片继续保留的宽限期。
     *
     * <p>ColorOS 用 {@code FluidCardReplaceNotificationHelper} 把通知替换成系统卡片，
     * 通知本体随即从通知栏消失。若按通知生命周期收尾，卡片只活几十毫秒。
     */
    private static final long FLUID_GRACE_MS = 15_000L;
    /**
     * 渲染文本在 serviceId 索引里找不到卡片时，等待多久改挂到「空壳卡」上。
     *
     * <p>正常情况下 A 探针的文本会早于通知 400ms 到达，随后通知建卡即被消费，
     * 这里不会触发。只有当 ColorOS 抽走 {@code op_fluid_serviceId}、通知只能按自身
     * key 建出「XX正在运行」空壳卡时才会走到回退，给 4 秒足够下一帧通知重新带上标记。
     */
    private static final long SHELL_FALLBACK_MS = 4_000L;

    /**
    /** 渲染卡的 key 前缀，用来和通知建立的卡片区分开。 */
    private static final String RENDER_PREFIX = "render:";

    /**
     * 无通知载体的渲染卡挂靠的包名。
     *
     * <p>实测 ColorOS 16：{@code serviceId 536878631 → com.coloros.sceneservice}，
     * 京东的配送卡片由「场景服务」生成并投给流体云，京东自身不发通知。所以卡片内容
     * 是京东的，但载体只能是代发方——换别的包名宿主无法解析应用信息。
     * 若将来发现同一 serviceId 由别的系统服务代发，再按 serviceId 分段映射。
     */
    private static final String RENDER_SOURCE = "com.coloros.sceneservice";

    private final Handler timerUpdates = new Handler(Looper.getMainLooper());
    private final Object handler;
    private final Method forward;
    private final Map<String, ActiveEntry> active = new LinkedHashMap<>();
    /** ColorOS 流体云 serviceId → 活动卡片 key，用来把 Seedling 内容接到通知建立的那张卡上。 */
    private final Map<String, String> fluidKeys = new LinkedHashMap<>();
    /** Seedling 数据早于通知到达时的暂存（key 为 serviceId/cardId）。 */
    private final Map<String, JSONObject> pendingFluid = new LinkedHashMap<>();
    /** 最近一张流体云卡片。渲染层探针拿不到 serviceId，靠它把文本贴到正确的卡上。 */
    private ActiveEntry lastFluidEntry;
    /** 渲染文本早于通知到达时的暂存。 */
    private String pendingViewText;
    /** 探针补采的进度条百分比（-1 = 无进度条），与 {@link #pendingViewBySid} 同生命周期。 */
    private final Map<String, Integer> pendingViewProgress = new LinkedHashMap<>();
    private int pendingViewProgressValue = -1;
    /** 按 serviceId 暂存的渲染文本（该卡片尚未有对应通知）。 */
    private final Map<String, String> pendingViewBySid = new LinkedHashMap<>();
    /** 每个 serviceId 首次进入暂存的时刻，用于超时后改挂到最近的流体卡。 */
    private final Map<String, Long> pendingViewAt = new LinkedHashMap<>();
    /** 「暂存中」日志的限流时刻，避免没有通知载体的卡片每秒刷一条。 */
    private final Map<String, Long> pendingViewLogAt = new LinkedHashMap<>();
    /** 应用侧 DSL 早于通知到达时的暂存（key 为包名）。 */
    private final Map<String, String> pendingDsl = new LinkedHashMap<>();
    /** 无通知载体的渲染卡：serviceId → 卡片 key。 */
    private final Map<String, String> renderKeys = new LinkedHashMap<>();
    /** 渲染卡收起后的收尾任务（期间若有新文本则取消）。 */
    private final Map<String, Runnable> renderFinishes = new LinkedHashMap<>();
    /** 宿主 Context，用来给渲染卡解析来源应用的 uid。 */
    private Context hostContext;
    /**
     * 每个标题最近一次变化的时间。
     *
     * <p>ColorOS 时钟的所有计时器共用同一个 {@code op_fluid_serviceId}，多张卡片会被
     * 合并成同一张表卡片。两个倒计时同时存在时文本会互相覆盖，这里用“谁还在跳”
     * 判定归属：正在倒计时的卡片优先，静止的卡片不抢。
     */
    private final Map<String, Long> viewActivity = new LinkedHashMap<>();

    /**
     * 界面广播推来的最新配置。
     *
     * <p>ColorOS 上宿主受包可见性限制拿不到配置 Provider，广播是唯一可靠的下发路径。
     * 静态保存，跨 {@link XiaomiLiveRelay} 实例共享（重放/重连后仍然有效）。
     */
    private static volatile Bundle pushed;

    /** 接收界面侧广播的配置，转成宿主的可读形式。 */
    static void applyPushed(Bundle config) {
        if (config == null) return;
        pushed = new Bundle(config);
        // upk 官方卡包档案（运行时扫描产物）：随配置推送热加载进内存映射表。
        String profiles = config.getString("profiles");
        if (profiles != null && !profiles.isEmpty()) applyDynamicProfiles(profiles);
        // 推送即落盘：界面广播是最可靠、往往是 ColorOS 上唯一可达的配置通道，
        // 却原来不进离线缓存——宿主进程一重启 pushed 丢失，若此刻模块进程
        // 又被冻结（Provider 不可达），名单查询只能回退旧缓存，新勾选的应用
        // 全部被拦（淘宝闪购 me.ele 实测漏推）。现在每次推送同步刷新全量缓存。
        Context host = currentAppContext();
        if (host != null) cacheSettings(host, "push", config);
    }

    /**
     * 动态卡包档案（serviceId → {title|body|progress 候选序}），来自 WristKit 侧
     * root 扫描 ums 官方 upk 模板的槽位绑定。查询优先级最高：模板是官方钦定的
     * 字段语义，且随模板版本更新自动重扫，不需要随版本写死。
     */
    private static final java.util.Map<String, String[]> DYNAMIC_PROFILES =
            new java.util.HashMap<>();

    /** 解析档案 JSON 并替换内存表；格式非法时保留旧表。 */
    static void applyDynamicProfiles(String json) {
        if (json == null || json.isEmpty()) return;
        try {
            JSONObject root = new JSONObject(json);
            java.util.Map<String, String[]> table = new java.util.HashMap<>();
            java.util.Iterator<String> sids = root.keys();
            while (sids.hasNext()) {
                String sid = sids.next();
                JSONObject card = root.optJSONObject(sid);
                if (card == null) continue;
                String title = card.optString("t", "");
                String body = card.optString("b", "");
                String progress = card.optString("p", "");
                if (title.isEmpty() && body.isEmpty() && progress.isEmpty()) continue;
                table.put(sid, new String[]{title, body, progress});
            }
            if (table.isEmpty()) return;
            DYNAMIC_PROFILES.clear();
            DYNAMIC_PROFILES.putAll(table);
            Log.i(TAG, "dynamic profiles loaded cards=" + table.size());
        } catch (JSONException | RuntimeException error) {
            Log.w(TAG, "dynamic profiles parse failed", error);
        }
    }

    private static final class ActiveEntry {
        /** 卡片的归属标识，通常等于通知 key；ColorOS 流体云按 op_fluid_serviceId 聚合。 */
        final String key;
        final String event;
        StatusBarNotification source;
        String lastSignature;
        long lastSentAt;
        Runnable timerUpdate;
        /** 通知本体被撤下后的收尾任务（宽限期内可被取消）。 */
        Runnable pendingFinish;
        /** ColorOS 流体云经 Seedling 通道补全的标题／正文／截止时间。 */
        String fluidTitle;
        String fluidBody;
        long fluidEndAt;
        /** 卡片自带的进度（0..100），-1 表示这张卡没有进度语义。 */
        int fluidProgress = -1;
        /** 渲染层最近一次读到的计时读数（毫秒）。 */
        long lastClockMs;
        /** 读数在增加（秒表）而不是减少（倒计时）。 */
        boolean countingUp;
        /** 正计时起点，{@link System#currentTimeMillis()} 基准。 */
        long countStart;
        /**
         * 这张卡片带「会走的读数」（计时器、秒表）。
         *
         * <p>只有这类卡片需要端侧按秒重推：ColorOS 让 ULE 引擎本地插值，
         * 全程不下发数据，而华为手表拿到的是静态文本、不会自己跳。
         * 订单、配送、航班这类事件驱动的卡片不置位，遵循平台语义只在内容变化时更新，
         * 与 ColorOS 的下发节奏保持一致，也避免无意义的频繁推送。
         */
        boolean ticker;

        ActiveEntry(String key, String event, StatusBarNotification source, String signature, long sentAt) {
            this.key = key;
            this.event = event;
            this.source = source.clone();
            this.lastSignature = signature;
            this.lastSentAt = sentAt;
        }
    }

    XiaomiLiveRelay(Object handler, Method forward) {
        this.handler = handler;
        this.forward = forward;
    }

    boolean post(Context host, StatusBarNotification notification) throws ReflectiveOperationException {
        if (host != null) hostContext = host;
        String source = notification.getPackageName();
        Notification originalNotice = notification.getNotification();
        Bundle original = originalNotice.extras;
        if (original == null
                || !Process.myUserHandle().equals(notification.getUser())
                || originalNotice.visibility == Notification.VISIBILITY_SECRET
                || (originalNotice.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            remove(notification);
            return false;
        }

        String payload = original.getString("miui.focus.param");
        boolean promoted = Build.VERSION.SDK_INT >= 36
                && (originalNotice.flags & Notification.FLAG_PROMOTED_ONGOING) != 0;
        boolean media = original.containsKey(Notification.EXTRA_MEDIA_SESSION);
        boolean call = Notification.CATEGORY_CALL.equals(originalNotice.category);
        // ColorOS 的流体云不走 AOSP 提升标记，而是在 extras 里挂 op_fluid_serviceId
        // （实测 ColorOS 16 的计时器/闹钟服务通知均带此键）。三种标记任一成立即视为实况来源：
        // 小米 miui.focus.param、Android 16 原生 promoted、ColorOS op_fluid_*。
        // 流体云卡片接管后 extras 会被抽空，此时通知 tag 仍带着 serviceId，用它兜底。
        boolean fluid = hasColorosFluidMarker(original) || taggedServiceId(notification) != null;
        boolean focusLike = payload != null || promoted || fluid;
        if (!focusLike && !media && !call) {
            remove(notification);
            return false;
        }

        boolean isFocus = focusLike;
        // 场景代发卡（京东/美团/饿了么）的通知载体是 sceneservice 的壳子，但勾选开关
        // 挂在真实业务应用名下。门控必须用真实来源包名判——否则用户关掉京东的开关
        // 也拦不住京东卡（壳子通知的 source 是 com.coloros.sceneservice）。
        String gatePkg = source;
        if (RENDER_SOURCE.equals(source)) {
            String gateSid = fluidServiceId(notification);
            if (gateSid == null) gateSid = taggedServiceId(notification);
            String real = gateSid == null ? null : renderSourceMap.get(gateSid);
            if (real != null) gatePkg = real;
        }
        Bundle observed = new Bundle();
        if (isFocus) {
            observed.putBoolean("observed", true);
            observed.putString("label", appLabel(host, gatePkg));
        }
        Bundle settings;
        try {
            settings = resolveSettings(host, gatePkg, observed);
            if (settings == null) {
                LinkageDiagnostics.mark("LIVE_PROVIDER_UNAVAILABLE");
                Log.w(TAG, "Settings provider unreachable from " + Process.myPid());
                return false;
            }
        } catch (Throwable t) {
            LinkageDiagnostics.failure("LIVE_SETTINGS_UNAVAILABLE", t);
            Log.w(TAG, "Failed to query SourceSettings", t);
            return false;
        }
        if (!settings.getBoolean("liveEnabled", false)) {
            remove(notification);
            return false;
        }
        LinkageDiagnostics.mark("LIVE_SOURCE_OBSERVED");
        if (settings.getBoolean("probe", false)) {
            Log.i(TAG, "probe reachable src=" + gatePkg + " live=" + settings.getBoolean("liveEnabled", false));
        }
        // enabled 已是生效态（全部应用模式下显式关闭=屏蔽，见 perSource），
        // 不再需要 || syncAllFocus 兜底。
        boolean pkgEnabled = settings.getBoolean("enabled", false);
        boolean syncAllFocus = settings.getBoolean("syncAllFocus", false);
        boolean syncMedia = settings.getBoolean("syncMedia", false);
        boolean syncCall = settings.getBoolean("syncCall", false);
        int categories = settings.getInt("categories", 0);

        boolean allowFocus = focusLike && pkgEnabled;
        boolean allowMedia = media && syncMedia && (pkgEnabled || (categories & SourceSettings.MEDIA) != 0);
        boolean allowCall = call && syncCall && (pkgEnabled || (categories & SourceSettings.CALL) != 0);

        if (!allowFocus && !allowMedia && !allowCall) {
            if (settings.getBoolean("probe", false)) {
                Log.i(TAG, "probe filtered src=" + gatePkg + " focus=" + focusLike
                        + " media=" + media + " call=" + call
                        + " pkg=" + pkgEnabled + " all=" + syncAllFocus);
            }
            LinkageDiagnostics.mark("LIVE_SOURCE_FILTERED");
            remove(notification);
            return false;
        }
        if (settings.getBoolean("probe", false)) {
            Log.i(TAG, "probe accepted src=" + source + " focus=" + focusLike
                    + " media=" + media + " call=" + call);
        }

        JSONObject model = parseFocusModel(payload);
        long remaining = PlatformProfile.isSystemClockPackage(source) ? timerRemaining(model) : -1;
        if (remaining == 0) {
            remove(notification);
            return true;
        }

        ParsedContent parsed = extractContent(host, source, original, model);
        // ColorOS 的流体云通知只是「索引」：正文被抽走，甚至前置服务壳子也可能不在，
        // 只剩一条 tag 里带 serviceId 的空通知。这类通知必须照样建卡——它是渲染层文本
        // 唯一的落点，跳过就等于把内容永久挡在门外。普通通知仍然按空内容丢弃。
        String earlyFluidId = fluidServiceId(notification);
        boolean fluidSource = earlyFluidId != null || taggedServiceId(notification) != null;
        if (parsed.body.isEmpty() && parsed.title.isEmpty() && !fluidSource) {
            LinkageDiagnostics.mark("LIVE_SOURCE_EMPTY");
            return false;
        }
        String title = remaining > 0 ? "时钟倒计时"
                : parsed.title.isEmpty() ? appLabel(host, source) : parsed.title;
        String body = remaining > 0 ? endAtText(System.currentTimeMillis() + remaining)
                : parsed.body.isEmpty() ? title : parsed.body;
        String capsuleTitle = remaining > 0 ? title : parsed.capsuleTitle.isEmpty() ? title : parsed.capsuleTitle;
        String capsuleBody = remaining > 0 ? body : parsed.capsuleBody.isEmpty() ? body : parsed.capsuleBody;
        int progress = remaining > 0 || isTaobaoTakeout(source, model) ? -1 : parsed.progress;

        String key = cardKey(notification);
        // ColorOS 的流体云通知只是索引，Seedling 通道可能已经先把内容送到了。
        String fluidId = earlyFluidId;
        // ColorOS 会把 op_fluid_serviceId 从 extras 里抽走，只剩通知 tag 带着
        // serviceId。这个 tag 值一样是卡片身份，也要用来建映射。
        if (fluidId == null) fluidId = taggedServiceId(notification);
        if (fluidId != null) {
            fluidKeys.put(fluidId, key);
            // 通知带 serviceId 时包名就是真实来源，顺手记下映射，
            // 供之后的渲染卡（无通知载体）解析来源包名。
            learnRenderSource(fluidId, source);
            // 文本先到、通知后到的正常场景：渲染卡已被文本广播建出来了，
            // 这条通知才是真正的载体，把渲染卡收编掉，避免手表上出现两张卡。
            String renderKey = renderKeys.remove(fluidId);
            if (renderKey != null) {
                ActiveEntry renderEntry = active.remove(renderKey);
                if (renderEntry != null) {
                    cancelPendingFinish(renderEntry);
                    Log.i(TAG, "render card superseded by notification sid=" + fluidId
                            + " -> key=" + key);
                }
            }
        }
        FluidText fluidText = fluidId == null ? null : pendingFluidText(fluidId);
        if (fluidText != null) {
            title = fluidText.title;
            body = fluidText.body;
            capsuleTitle = fluidText.title;
            capsuleBody = fluidText.body;
            progress = fluidText.progress;
        }
        // ColorOS 的时钟等应用会长期挂一条「"时钟"正在运行」的前台服务提示，它同样带着
        // op_fluid_serviceId，但没有任何实况内容——真正的正文在流体云卡片里，通知里查不到。
        // 这里换掉空壳文案：探针的渲染文本若已经先到，就直接拿它当第一帧，避免手表上
        // 先闪一句「正在运行」再被纠正；还没到就用应用名占位，紧接着由探针补全。
        if (isShellTitle(title) || isShellTitle(capsuleTitle)) {
            String staged = fluidId == null ? null : pendingViewBySid.get(fluidId);
            String[] parts = staged == null ? null : splitViewText(staged);
            if (parts != null && !parts[0].isEmpty()) {
                title = parts[0];
                capsuleTitle = parts[0];
                if (!parts[1].isEmpty()) {
                    body = parts[1];
                    capsuleBody = parts[1];
                }
                Log.i(TAG, "shell replaced by rendered text title=" + parts[0] + " clock=" + parts[1]);
            } else {
                // 包可见性受限时 appLabel 会退回包名，那种标题比空壳还难看，用通用词兜底。
                String label = appLabel(host, source);
                if (label.isEmpty() || label.contains(".")) label = "实况";
                title = label;
                capsuleTitle = label;
                body = "";
                capsuleBody = "";
                Log.i(TAG, "shell placeholder label=" + label + " sid=" + fluidId);
            }
        }
        String signature = new org.json.JSONArray()
                .put(title).put(body).put(capsuleTitle).put(capsuleBody).put(progress).toString();
        long now = SystemClock.elapsedRealtime();
        ActiveEntry entry = active.get(key);
        if (entry == null) {
            // FIT 5 Pro can display this text card but ignores the translated TIMER card.
            String mapped = fluidText == null ? null : eventForEntity(fluidText.entity);
            String event = mapped != null ? mapped
                    : remaining > 0 ? "DELIVERY"
                    : classify(source, model.optString("business"), title, body, media, call);
            evictIfFull();
            send(notification, event, title, body, capsuleTitle, capsuleBody, progress, 0);
            entry = new ActiveEntry(key, event, notification, signature, now);
            // 通知自带 timerWhen：说明这是一张会走的计时卡。
            if (remaining > 0) entry.ticker = true;
            if (fluidText != null) {
                entry.fluidTitle = fluidText.title;
                entry.fluidBody = fluidText.body;
                entry.fluidEndAt = fluidText.endAt;
            }
            active.put(key, entry);
            if (fluid) {
                lastFluidEntry = entry;
                // 应用侧 DSL 是最完整的来源，到了就先贴上去。
                String stagedDsl = pendingDsl.remove(source);
                if (stagedDsl != null) {
                    FluidDsl staged = FluidDsl.parse(stagedDsl);
                    if (staged != null) applyDslTo(entry, staged);
                }
                String stagedSid = fluidId == null ? null : pendingViewBySid.remove(fluidId);
                String staged = stagedSid != null ? stagedSid : pendingViewText;
                if (staged != null) {
                    pendingViewText = null;
                    // DSL 已经给出结构化内容时，渲染文本只用于补读数。
                    int stagedProgress = fluidId == null
                            ? pendingViewProgressValue
                            : pendingViewProgress.getOrDefault(fluidId, -1);
                    applyViewText(staged, fluidId, stagedProgress);
                }
            }
        } else {
            if (fluid) lastFluidEntry = entry;
            if (entry.fluidTitle != null) {
                // 流体云的真实内容优先于通知壳子文案（"时钟正在运行"）。
                title = entry.fluidTitle;
                body = entry.fluidBody;
                capsuleTitle = entry.fluidTitle;
                capsuleBody = entry.fluidBody;
                signature = new org.json.JSONArray()
                        .put(title).put(body).put(capsuleTitle).put(capsuleBody).put(progress).toString();
            }
            if (entry.timerUpdate != null || entry.ticker || remaining > 0 || fluid) {
                entry.source = notification.clone();
            }
            cancelPendingFinish(entry);
            // 签名相同就是同一句话，不再靠时间窗口放行——重复推同一句既不会让手表
            // 变准，又会占华为端的推送额度。
            if (signature.equals(entry.lastSignature)) {
                cancelTimerUpdate(entry);
                scheduleTicker(host, entry, remaining);
                return true;
            }
            send(notification, entry.event, title, body, capsuleTitle, capsuleBody, progress, 1);
            entry.lastSignature = signature;
            entry.lastSentAt = now;
        }
        cancelTimerUpdate(entry);
        scheduleTicker(host, entry, remaining);
        return true;
    }

    /**
     * 决定这张卡片要不要继续定时唤醒。
     *
     * <p>只有带截止时间的卡片需要，而且只为两个语义节点醒来：进入最后一分钟、归零。
     * 其余卡片完全事件驱动，与 ColorOS 自己的下发节奏一致，不做周期性重推。
     *
     * <p>以前这里对读数类按秒/5 秒插值重推，是因为卡片显示的是会走的 mm:ss；
     * 现在正文改成固定时刻（见 {@link #timerSemanticText}），重推同一句话没有意义。
     */
    private void scheduleTicker(Context host, ActiveEntry entry, long remaining) {
        if (remaining > 0) {
            entry.ticker = true;
            scheduleTimerUpdate(host, entry, remaining);
            return;
        }
        if (entry.ticker) scheduleFluidRefresh(entry);
    }

    /**
     * 应用 SystemUI 通过 Seedling 通道送来的流体云卡片内容。
     *
     * <p>通知建立卡片、Seedling 补全内容，两条链路按 {@code serviceId} 汇合；谁先到都行。
     */
    void applySeedling(String json) {
        JSONObject card;
        try {
            card = new JSONObject(json);
        } catch (JSONException | RuntimeException error) {
            return;
        }
        String serviceId = card.optString("serviceId");
        String cardId = card.optString("cardId");
        if ("view".equals(card.optString("event"))) {
            // liveEvent：测试用直通字段。带它就跳过 classify()，把指定枚举原样
            // 送进实况包，用来逐个验证手表端对 TAXI/DELIVERY/TRAIN/... 的真实行为。
            String forced = card.optString("liveEvent");
            if (!forced.isEmpty()) forcedEvents.put(card.optString("serviceId"), forced);
            applyViewText(card.optString("text"), card.optString("serviceId"),
                    card.optInt("progress", -1));
            return;
        }
        if ("data".equals(card.optString("event"))) {
            // 结构化 ui_data（PantanalUIData.getData() 解码产物）：字段级映射优先于
            // 视图文本猜测。映射后拼成同样的文本/进度进 applyViewText，复用全部
            // 建卡/匹配逻辑。
            String uiData = card.optString("uiData");
            String sid = card.optString("serviceId");
            String pkg = card.optString("pkg");
            if (!pkg.isEmpty()) {
                // 场景代发卡（京东/美团/饿了么）没有通知、没有 SDK 标记，
                // PM 扫不到、通知通路也收录不到。ui_data 的 options 带
                // dataSourcePkgName（数据源头业务应用），第一次卡片出现
                // 就是唯一发现时机——顺手入册 OBSERVED 并修正渲染卡归属。
                learnRenderSource(sid, pkg);
                markObserved(pkg, sid);
            }
            if (!uiData.isEmpty() && !sid.isEmpty()) {
                applyUiData(sid, uiData);
            }
            return;
        }
        if ("dsl".equals(card.optString("event"))) {
            // 应用侧 DSL 引擎的明文渲染树，语义最完整，优先用它。
            applyDsl(card.optString("packageName"), card.optString("dsl"));
            return;
        }
        if ("source".equals(card.optString("event"))) {
            // 应用侧探针（方案 B）：拿到的是明文结构化数据，比渲染文本完整。
            // 现阶段先取证，确认字段真实结构后再做字段级映射。
            // fields 截断：walk() 修掉反射噪声后仍可能上千字符，
            // 单条日志行控制在 ~1.2KB（结构与键名完整可见即可）。
            String fields = String.valueOf(card.optJSONObject("fields"));
            if (fields.length() > 1200) fields = fields.substring(0, 1200) + "...";
            Log.i(TAG, "SOURCE pkg=" + card.optString("packageName")
                    + " from=" + card.optString("from")
                    + " text=" + card.optString("text")
                    + " fields=" + fields);
            return;
        }
        String id = serviceId.isEmpty() ? cardId : serviceId;
        if (id.isEmpty()) return;
        if ("hide".equals(card.optString("event"))) {
            // 流体云被收起不等于场景结束；普通卡片仍以通知撤下后的宽限收尾为准。
            // 渲染卡没有载体通知，收尾只能靠这里排队（期间若卡片又出现会被取消）。
            scheduleRenderFinish(id);
            return;
        }
        FluidText text = FluidText.parse(card);
        if (text == null) {
            rememberPending(id, card);
            return;
        }
        String key = fluidKeys.get(id);
        ActiveEntry entry = key == null ? null : active.get(key);
        if (entry == null) {
            rememberPending(id, card);
            Log.i(TAG, "Fluid card cached before notification id=" + id + " title=" + text.title);
            return;
        }
        pendingFluid.remove(id);
        entry.fluidTitle = text.title;
        entry.fluidBody = text.body;
        entry.fluidEndAt = text.endAt;
        try {
            send(entry.source, entry.event, text.title, text.body,
                    text.title, text.body, text.progress, 1);
            entry.lastSignature = new org.json.JSONArray()
                    .put(text.title).put(text.body).put(text.title).put(text.body)
                    .put(text.progress).toString();
            entry.lastSentAt = SystemClock.elapsedRealtime();
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "Could not push fluid content to watch", error);
            return;
        }
        cancelTimerUpdate(entry);
        if (text.endAt > 0) {
            entry.ticker = true;
            scheduleFluidRefresh(entry);
        }
        Log.i(TAG, "Fluid content applied id=" + id + " title=" + text.title
                + " body=" + text.body + " endIn=" + (text.endAt - System.currentTimeMillis()));
    }

    /** 渲染文本里的时间片段，例如 {@code 01:26}、{@code 1:02:33}。 */
    private static final Pattern CLOCK = Pattern.compile("^\\d{1,2}:\\d{2}(:\\d{2})?$");

    /**
     * 应用侧 DSL 探针送来的明文渲染树。
     *
     * <p>DSL 是 ColorOS 卡片最完整的一份数据：{@code TextEntity.text/textSize}、
     * {@code ProgressEntity.progress/max}、步进器 {@code step.fromNumber/duration} 都在里面。
     * 它比 SystemUI 的渲染文本更早、更结构化，也不需要猜字段名。
     *
     * <p>归属靠包名判定：DSL 广播本身不带 {@code op_fluid_serviceId}，
     * 但那条通知带包名，二者可以对应起来。
     */
    private void applyDsl(String pkg, String raw) {
        if (raw == null || raw.isEmpty()) return;
        FluidDsl parsed = FluidDsl.parse(raw);
        if (parsed == null) {
            Log.i(TAG, "DSL unparsable pkg=" + pkg + " bytes=" + raw.length());
            return;
        }
        ActiveEntry entry = findByPackage(pkg);
        if (entry == null) {
            // 通知还没到，先存着；post() 建卡后会取回。
            pendingDsl.put(pkg, raw);
            Log.i(TAG, "DSL cached before notification pkg=" + pkg + " " + parsed);
            return;
        }
        pendingDsl.remove(pkg);
        applyDslTo(entry, parsed);
    }

    private void applyDslTo(ActiveEntry entry, FluidDsl parsed) {
        String title = parsed.title == null ? "" : parsed.title;
        if (title.isEmpty()) return;
        String body = parsed.body == null ? "" : parsed.body;

        boolean sameTitle = title.equals(entry.fluidTitle);
        boolean sameEnd = Math.abs(parsed.endAt - entry.fluidEndAt) < 1_500L;
        boolean sameProgress = parsed.progress == entry.fluidProgress;
        if (sameTitle && sameEnd && sameProgress && body.equals(entry.fluidBody)) return;

        entry.fluidTitle = title;
        entry.fluidBody = body;
        entry.fluidEndAt = parsed.endAt;
        entry.fluidProgress = parsed.progress;
        if (parsed.endAt > 0) entry.ticker = true;

        // 有截止时间的卡片用固定时刻表达，其余跟随语义变化。
        String shownBody = body;
        if (parsed.endAt > 0) {
            String fixedClock = endAtText(parsed.endAt);
            if (!fixedClock.isEmpty()) shownBody = fixedClock;
        }
        try {
            send(entry.source, entry.event, title, shownBody, title, shownBody,
                    parsed.progress, 1);
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "Could not push DSL content to watch", error);
            return;
        }
        entry.lastSignature = new org.json.JSONArray().put(title).put(shownBody)
                .put(parsed.progress).toString();
        entry.lastSentAt = SystemClock.elapsedRealtime();

        if (parsed.endAt > 0) {
            cancelTimerUpdate(entry);
            scheduleFluidRefresh(entry);
        }
        Log.i(TAG, "Fluid DSL applied title=" + title + " body=" + shownBody
                + " progress=" + parsed.progress + " " + parsed);
    }

    /** 按通知包名找卡片；找不到时，只有唯一一张流体云卡才敢兜底。 */
    private ActiveEntry findByPackage(String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            for (ActiveEntry entry : active.values()) {
                if (entry.source == null) continue;
                if (pkg.equals(entry.source.getPackageName())) return entry;
            }
        }
        if (lastFluidEntry != null && active.get(lastFluidEntry.key) == lastFluidEntry) {
            return lastFluidEntry;
        }
        return null;
    }

    /**
     * 应用 ColorOS 渲染出的卡片文本。
     *
     * <p>流体云的真实内容（倒计时、真实标题）只存在于 ULE 引擎渲染出的 View 里，
     * 载荷本身是加密的。SystemUI 侧探针把 TextView 文本用 {@code |} 拼成一行送过来，
     * 形如 {@code 01:26|Start Timer Test|}。这里分离时间与标题，换算成截止时间，
     * 之后复用 {@link #scheduleFluidRefresh} 做秒级刷新。
     */
    /**
     * 结构化 ui_data → 标题/正文/进度，然后进 applyViewText 复用建卡逻辑。
     *
     * <p>ui_data 是 ULE 模板的绑定数据（计时器的 lc_timer_time/timer_description、
     * 配送卡的步骤节点都在里面），字段名即语义，比视图文本猜测可靠得多。
     * 模板引用值（{@code $t(...)}/{@code $r(...)}）不是内容，跳过。
     */
    private void applyUiData(String serviceId, String json) {
        JSONObject ui;
        try {
            ui = new JSONObject(json);
        } catch (JSONException | RuntimeException error) {
            return;
        }
        // 字段档案优先（字段级对齐）：档案来自 upk 渲染模板的槽位绑定解析，
        // 是应用的官方语义。命中即按候选序精确取值，不再依赖键名关键词猜测，
        // 也不受 JSON 键序影响。未收录的应用退回 mapUiData 启发式兜底。
        String[] mapped = mapByProfile(serviceId, renderSource(serviceId), ui);
        if (mapped == null) mapped = mapUiData(ui);
        if (mapped == null) return;
        String title = mapped[0];
        String body = mapped[1];
        int progress = Integer.parseInt(mapped[2]);
        applyViewText(title + "|" + body, serviceId, progress);
    }

    /**
     * ui_data 字段映射：返回 {title, body, progress}，无可映射内容返回 null。
     *
     * <p>规则（按优先级）：
     * <ol>
     *   <li>正文优先取 {@code lc_*}（实况胶囊展示字段——卡片最想让用户看到的读数）；
     *   <li>标题取 description/title/name 类字段（lc_ 前缀优先），跳过模板引用值；
     *   <li>进度取 progress/percent 数值（≤1 视为百分比小数），或 step/total 步进对；
     *   <li>兜底：任何非模板、非纯数值字符串值。
     * </ol>
     */
    /**
     * 字段档案（字段级对齐）：应用 → {标题/正文/进度的候选字段序}。
     *
     * <p>候选序来自该应用 upk 渲染模板的槽位绑定解析（模板里
     * {@code "value":"{{capsuleTitle}}"} / {@code "percent":"{{currentProgress}}"}
     * 就是官方语义，不是猜测）。候选序按用户视角的信息层级排列：
     * 胶囊区（最浓缩）→ 卡片区 → 状态行；取第一个有实际内容的字段。
     * showX / isShowX 开关、图片 src、按钮/语音字段不进候选——模板里它们
     * 绑的是 shown/src 槽，不是文本/进度槽。
     *
     * <p>未收录的应用走 {@link #mapUiData} 启发式；之后从新应用的 upk
     * 模板解析出绑定即可补录一行，无需改映射逻辑。
     */
    private static final java.util.Map<String, String[]> FIELD_PROFILES = new java.util.HashMap<>();

    /**
     * serviceId 主档案：键是 upk 卡包 config.json 的 identifier.id（官方卡身份，
     * 比 dataSourcePkgName 更精确——同一 app 可发多种卡，且场景代发卡的归属包名
     * 未必实测过）。候选序来自设备 ums 商店对应卡包 pages 槽位绑定的实解：
     * title/percent 是官方钦定槽位，顺序按信息层级（胶囊→大卡→中卡→辅助）。
     */
    private static final java.util.Map<String, String[]> SERVICE_PROFILES = new java.util.HashMap<>();

    static {
        String[] fulfillment = new String[]{
                "capsuleTitle|cardTitle|middleCardStatus|cardStatus|fluidTitle",
                "capsuleContent|cardContent|middleCardStatusDesc|cardStatusDesc|fluidContent",
                "currentProgress|middleCardProgress|fluidProgress",
        };
        // 新版饿了么履约卡（536878973，url=com.coloros.take.out.newEleme.v3）
        SERVICE_PROFILES.put("536878973", fulfillment);
        // 淘宝闪购履约卡（536878642）——与饿了么同一模板结构，实测数据源也是 me.ele
        SERVICE_PROFILES.put("536878642", fulfillment);
        // 美团外卖订单进度（536878010）：注意字段名差异 currProgress/fluidPercent
        SERVICE_PROFILES.put("536878010", new String[]{
                "capsuleTitle|cardTitle|middleCardStatus|cardStatus",
                "capsuleCardStatus|cardContent|cardStatusDesc|middleCardStatusDesc",
                "currProgress|middleCardProgress|fluidPercent",
        });
        // 京东外卖订单进度（536878631）：唯一进度槽是 fluidPercent（官方模板如此）；
        // 文本槽只有状态与预计送达，没有独立胶囊正文
        SERVICE_PROFILES.put("536878631", new String[]{
                "capsuleTitle|cardStatus",
                "capsuleCardStatus|cardStatusDesc|projected|deliver",
                "fluidPercent",
        });
        // 拼好饭外卖进度（536879078）：胶囊左右双槽 + 大卡
        SERVICE_PROFILES.put("536879078", new String[]{
                "capsuleTextLeft|bigCardTitle",
                "capsuleTextRight|bigCardDescription|legacyText",
                "fluidPercent",
        });
        // 高德导航（536879184）：primaryInfo=导航主体（下一路口），percent 是唯一进度
        SERVICE_PROFILES.put("536879184", new String[]{
                "primaryInfo",
                "secondaryInfo|rightInfo",
                "percent",
        });

        // 淘宝闪购（新版饿了么履约卡 1.1.18，pages/index.json 实解）：
        // compact.leading={{capsuleTitle}} compact.trailing={{capsuleContent}}
        // expanded.percent={{currentProgress}} 中卡 percent={{middleCardProgress}}
        // fluid.percent={{fluidProgress}}
        FIELD_PROFILES.put("me.ele", fulfillment);
    }

    /**
     * 按字段档案精确取值；查询链：动态表（root 扫描 upk 官方模板，随推送热更新）
     * → 静态表（serviceId 主键）→ 静态表（pkg 兜底）。均未命中返回 null（调用方退启发式）。
     * 返回 {title, body, progress}，与 {@link #mapUiData} 同构。
     */
    private static String[] mapByProfile(String serviceId, String pkg, JSONObject ui) {
        String[] profile = serviceId == null ? null : DYNAMIC_PROFILES.get(serviceId);
        if (profile == null) profile = serviceId == null ? null : SERVICE_PROFILES.get(serviceId);
        if (profile == null) profile = pkg == null ? null : FIELD_PROFILES.get(pkg);
        if (profile == null) return null;
        String title = profileValue(ui, profile[0]);
        String body = profileValue(ui, profile[1]);
        if (title == null && body == null) return null;
        int progress = -1;
        for (String field : profile[2].split("\\|")) {
            String value = ui.optString(field, "").trim();
            if (value.isEmpty()) continue;
            try {
                double n = Double.parseDouble(value);
                if (n >= 0 && n <= 1.0) n *= 100;
                if (n >= 0 && n <= 100) {
                    progress = (int) Math.round(n);
                    break;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return new String[]{title == null ? "" : title,
                body == null ? "" : body, String.valueOf(progress)};
    }

    /** 按候选序取第一个有效文本：非空、非模板引用、非纯数值读数。 */
    private static String profileValue(JSONObject ui, String candidates) {
        for (String field : candidates.split("\\|")) {
            String value = ui.optString(field, "").trim();
            if (value.isEmpty()) continue;
            if (value.contains("$t(") || value.contains("$r(")) continue;
            if (value.matches("[\\d:.\\- ]+")) continue;
            return value;
        }
        return null;
    }

    private static String[] mapUiData(JSONObject ui) {
        String title = null;
        String lcTitle = null;
        String body = null;
        String lcBody = null;
        int progress = -1;
        int progressRank = -1;
        java.util.Iterator<String> keys = ui.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String value = ui.optString(key, null);
            if (value == null || value.isEmpty()) continue;
            // $t('...') / $r('...') 是模板引用，不是内容。
            if (value.contains("$t(") || value.contains("$r(") || value.contains("$raw")) continue;
            String lower = key.toLowerCase(java.util.Locale.ROOT);
            boolean lc = lower.startsWith("lc_");
            // 进度：progress/percent 数值（实测京东 progress=75.0、饿了么 currentProgress=100.0，
            // 均为 0-100 浮点）。排除布尔开关类字段——isShowFluidProgress/isShowCardProgress
            // 这类 0/1 标志也含 "progress"，不能当进度值读。
            // 同一张卡的 ui_data 可能带多个进度字段，语义可信度不同：按
            // progressRank 取最高优先级，而不是按 JSON 键序后者覆盖前者
            // （实测淘宝闪购 currentProgress=75 被后面的 fluidProgress=50 覆盖——
            // 50 只是 ColorOS 胶囊环的示意值，不是订单进度）。
            if ((lower.contains("progress") || lower.contains("percent"))
                    && !lower.startsWith("is")
                    && !lower.contains("show")) {
                try {
                    double n = Double.parseDouble(value.trim());
                    if (n >= 0 && n <= 1.0) n *= 100;
                    if (n >= 0 && n <= 100) {
                        int rank = progressRank(lower);
                        if (rank > progressRank) {
                            progressRank = rank;
                            progress = (int) Math.round(n);
                        }
                    }
                } catch (NumberFormatException ignored) {
                }
                continue;
            }
            // 纯数值/时间读数不能当标题
            boolean numeric = value.trim().matches("[\\d:.\\- ]+");
            if (numeric) {
                // lc_ 时间读数（lc_timer_time "01:28"）是正文/倒计时
                if (lc && lcBody == null && value.matches(".*\\d.*")) lcBody = value;
                else if (body == null && value.matches("\\d+:\\d+.*")) body = value;
                continue;
            }
            // 标题类字段
            if (lower.contains("title") || lower.contains("name")) {
                if (lc && lcTitle == null) lcTitle = value;
                else if (title == null) title = value;
                continue;
            }
            // status 是状态主体（"骑士正在送货"），优先做标题；desc 是状态描述
            // （"预计8分钟送达"），做正文——两者反着映射会标题/正文倒置
            // （实测淘宝闪购中卡 middleCardStatus / middleCardStatusDesc）。
            if (lower.contains("status")) {
                if (title == null) title = value;
                else if (body == null) body = value;
                continue;
            }
            if (body == null && (lower.contains("content") || lower.contains("desc")
                    || lower.contains("voice") || lower.contains("sub"))) {
                body = value;
            }
        }
        String resolvedTitle = lcTitle != null ? lcTitle : title;
        String resolvedBody = lcBody != null ? lcBody : body;
        if (resolvedTitle == null && resolvedBody == null) return null;
        if (resolvedTitle == null) resolvedTitle = "计时";
        return new String[]{resolvedTitle, resolvedBody == null ? "" : resolvedBody,
                String.valueOf(progress)};
    }

    /**
     * 进度字段语义优先级：数值越大越可信。
     *
     * <ul>
     *   <li>{@code currentProgress}（4）——真实订单/任务进度，业务数据源上报；</li>
     *   <li>{@code middleCardProgress} / {@code cardProgress}（3）——卡片形态展示进度，跟随真实值；</li>
     *   <li>其余 progress/percent 类（2）——通用兜底（京东 {@code progress} 即真实值）；</li>
     *   <li>{@code fluidProgress}（1）——ColorOS 流体云胶囊环的示意刻度，实测恒为
     *       50（胶囊只表达「进行中一半」），不反映真实进度。</li>
     * </ul>
     */
    private static int progressRank(String lower) {
        if (lower.equals("currentprogress")) return 4;
        if (lower.equals("middlecardprogress") || lower.equals("cardprogress")) return 3;
        if (lower.equals("fluidprogress")) return 1;
        return 2;
    }

    private void applyViewText(String raw, String serviceId, int progress) {
        ensureRenderMapRestored();
        String[] parts = splitViewText(raw);
        if (parts == null) return;
        String title = parts[0];
        String clock = parts[1];

        ActiveEntry entry = null;
        boolean strict = serviceId != null && !serviceId.isEmpty();
        if (strict) {
            pendingViewProgress.put(serviceId, progress);
            if (pendingViewProgress.size() > 16) pendingViewProgress.clear();
            String key = fluidKeys.get(serviceId);
            if (key == null) key = renderKeys.get(serviceId);
            if (key != null) entry = active.get(key);
            if (entry == null || active.get(entry.key) != entry) {
                // 这张卡片没有对应的通知（ColorOS 会把多个场景合并进一条通知，
                // 但 Seedling 层仍各自建卡）。挂到别的卡上会污染文字，先存着等通知。
                long nowHeld = SystemClock.elapsedRealtime();
                Long heldSince = pendingViewAt.get(serviceId);
                if (heldSince == null) {
                    heldSince = nowHeld;
                    pendingViewAt.put(serviceId, heldSince);
                }
                pendingViewBySid.put(serviceId, raw);
                if (pendingViewBySid.size() > 8) {
                    pendingViewBySid.clear();
                    pendingViewAt.clear();
                    pendingViewLogAt.clear();
                }
                // ColorOS 在流体云接管后会从通知里抽走 op_fluid_serviceId，那条通知
                // 只能按自身 key 建卡，标题是「XX正在运行」的空壳，在 serviceId 索引里
                // 永远找不到。一直等下去文本会被彻底丢掉，所以超时后改挂到最近一张
                // 仍是空壳的流体卡上，用真实内容把它纠正过来。
                ActiveEntry fallback = lastFluidEntry;
                // 只挂给「还没有任何内容」的卡。标题已经被填成应用名占位或真实内容的卡
                // 不再接受外来文本，否则没有通知载体的媒体卡片（serviceId 268452006）
                // 会把抖音标题贴到正在倒计时的时钟卡上。
                boolean adoptable = fallback != null
                        && active.get(fallback.key) == fallback
                        && (fallback.fluidTitle == null || fallback.fluidTitle.isEmpty());
                if (nowHeld - heldSince >= SHELL_FALLBACK_MS && adoptable) {
                    Log.i(TAG, "view text adopted sid=" + serviceId + " -> key=" + fallback.key
                            + " raw=" + raw);
                    pendingViewBySid.remove(serviceId);
                    pendingViewAt.remove(serviceId);
                    entry = fallback;
                } else if (!adoptable) {
                    // 没有壳子卡可以接管，也没有通知载体——直接建渲染卡。
                    // 不等定时器：「文本变了才广播」，这一次广播就是触发点。
                    boolean mediaCard = looksLikeMedia(raw);
                    if (mediaCard && !mediaLiveAllowed(serviceId)) {
                        // 媒体卡（标题|作者|当前|总长）走 media.seedling.client，没有通知。
                        // 用户在「媒体播放实况」里勾选后才转发；未勾选时保持跳过。
                        Long lastLog = pendingViewLogAt.get(serviceId);
                        if (lastLog == null || nowHeld - lastLog >= 60_000L) {
                            pendingViewLogAt.put(serviceId, nowHeld);
                            Log.i(TAG, "media card skipped sid=" + serviceId + " raw=" + raw);
                        }
                        return;
                    }
                    // 非媒体卡按应用名单门控（跳转服务卡的屏蔽开关就在这里生效）。
                    // 媒体卡不走名单——它没有业务应用包名，由上面的 mediaLiveAllowed 专管。
                    if (!mediaCard && !renderAllowed(serviceId)) {
                        Long lastLog = pendingViewLogAt.get(serviceId);
                        if (lastLog == null || nowHeld - lastLog >= 60_000L) {
                            pendingViewLogAt.put(serviceId, nowHeld);
                            Log.i(TAG, "render card filtered by app list sid=" + serviceId
                                    + " source=" + renderSource(serviceId) + " raw=" + raw);
                        }
                        return;
                    }
                    entry = adoptRenderCard(serviceId);
                    if (entry == null) return;
                    pendingViewBySid.remove(serviceId);
                    pendingViewAt.remove(serviceId);
                } else {
                    // 壳子卡可以接管但回退窗口还没到——等下一条 view 事件再判定。
                    Long lastLog = pendingViewLogAt.get(serviceId);
                    if (lastLog == null || nowHeld - lastLog >= 30_000L) {
                        pendingViewLogAt.put(serviceId, nowHeld);
                        Log.i(TAG, "view text held sid=" + serviceId + " raw=" + raw);
                    }
                    return;
                }
            }
        } else {
            pendingViewProgressValue = progress;
            entry = lastFluidEntry;
        }
        if (entry == null || active.get(entry.key) != entry) {
            pendingViewText = raw;
            Log.i(TAG, "view text staged sid=" + serviceId + " raw=" + raw);
            return;
        }
        if (strict) {
            pendingViewAt.remove(serviceId);
        }
        Log.i(TAG, "view text sid=" + serviceId + " raw=" + raw + " -> key=" + entry.key
                + " current=" + entry.fluidTitle);
        if (entry.key.startsWith(RENDER_PREFIX)) {
            applyRenderText(entry, raw, progress);
            return;
        }
        long clockMs = clock.isEmpty() ? 0L : clockMillis(clock);
        // 壳子标题不能当标题沿用，否则会把「XX正在运行」留在表上。
        String resolved = title.isEmpty()
                ? (isShellTitle(entry.fluidTitle) ? "" : entry.fluidTitle) : title;
        if (resolved.isEmpty()) {
            // 既没有标题也没有读数才丢弃；只有读数（秒表首帧、纯倒计时卡）时
            // 给一个通用标题，别因为拆不出标题把整条数据丢了。
            if (clockMs == 0L) return;
            resolved = "计时";
        }
        long now = SystemClock.elapsedRealtime();
        String current = entry.fluidTitle == null ? "" : entry.fluidTitle;
        // 空壳标题（「"时钟"正在运行」）不算有效内容，必须允许被真实文本随时覆盖，
        // 否则 6 秒的互斥保护会把纠正动作挡在门外，表上就一直停在壳子文案。
        if (!current.isEmpty() && !current.equals(resolved) && !isShellTitle(current)) {
            Long currentAt = viewActivity.get(current);
            // 正在倒计时的卡片优先，避免两张计时器卡片互相覆盖文字。
            if (currentAt != null && now - currentAt < 6_000L) {
                viewActivity.put(resolved, now);
                return;
            }
        }
        viewActivity.put(resolved, now);
        boolean sameTitle = resolved.equals(entry.fluidTitle);
        boolean sameClock = Math.abs(clockMs - entry.lastClockMs) < 500L;
        if (sameTitle && sameClock && entry.fluidTitle != null) return;

        entry.fluidTitle = resolved;
        entry.fluidBody = "";
        if (clockMs > 0) {
            // 渲染层读到了 mm:ss，说明这是一张会走的计时卡，需要端侧补节奏。
            entry.ticker = true;
            if (entry.lastClockMs > 0 && clockMs + 500 < entry.lastClockMs) {
                // 读数在减少：倒计时，可用端侧插值平滑。
                entry.countingUp = false;
                entry.fluidEndAt = System.currentTimeMillis() + clockMs;
            } else if (entry.lastClockMs > 0 && clockMs > entry.lastClockMs + 500) {
                // 读数在增加：秒表正计时。
                entry.countingUp = true;
                entry.countStart = System.currentTimeMillis() - clockMs;
                entry.fluidEndAt = 0L;
            } else if (entry.lastClockMs == 0) {
                // 首帧不知道方向，先原样显示，等下一帧判定；避免把暂停的秒表当倒计时。
                entry.countingUp = false;
                entry.fluidEndAt = 0L;
            }
            entry.lastClockMs = clockMs;
        }
        // 读数本身不是语义。卡片显示的是固定时刻（「预计 14:32 结束」），
        // 所以读数每跳一秒都算不出新正文——用签名比对兜住，而不是靠时间闸门硬压。
        String body = clockMs == 0 ? "" : timerSemanticText(entry);
        // 写回 entry：通知通路的 post() 复用同一份正文，两条链路不会各说一套。
        entry.fluidBody = body;
        String signature = new org.json.JSONArray()
                .put(resolved).put(body).put(resolved).put(body).put(progress).toString();
        if (signature.equals(entry.lastSignature)) {
            // 内容一字未变：探针这次只是看到秒数又走了几格，不推。
            return;
        }
        try {
            send(entry.source, entry.event, resolved, body, resolved, body, progress, 1);
            entry.lastSentAt = SystemClock.elapsedRealtime();
            entry.lastSignature = signature;
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "Could not push rendered fluid text", error);
            return;
        }
        pendingViewText = null;
        cancelTimerUpdate(entry);
        if (entry.ticker) scheduleFluidRefresh(entry);
        Log.i(TAG, "Fluid rendered text applied title=" + resolved + " clock=" + clock
                + (entry.countingUp ? " up" : " down"));
    }

    /**
     * 为「有渲染文本、却没有通知载体」的卡片自建一张实体卡。
     *
     * <p>ColorOS 的场景服务（京东配送、快递、外卖这类）由系统代发生成流体云卡片，
     * 应用侧不发通知，通知列表里查不到任何记录。这类卡片在渲染层有完整文案，
     * 但 relay 的建卡依据一直是通知，于是文本只能一直卡在 held。
     *
     * <p>这里用一个合成的 {@link StatusBarNotification} 当载体：包名叫代发方
     * （{@link #RENDER_SOURCE}），tag 就是 serviceId，保证同一张卡反复更新时命中同一条。
     * 手表上会显示代发方的应用名，内容则完全是卡片上的真实文案。
     */
    private ActiveEntry adoptRenderCard(String serviceId) {
        String existingKey = renderKeys.get(serviceId);
        if (existingKey != null) {
            ActiveEntry existing = active.get(existingKey);
            if (existing != null && active.get(existing.key) == existing) return existing;
            renderKeys.remove(serviceId);
        }
        StatusBarNotification carrier = renderCarrier(serviceId);
        if (carrier == null) {
            Log.w(TAG, "render card carrier unavailable sid=" + serviceId);
            return null;
        }
        if (active.size() >= MAX_ACTIVE) {
            // 和通知通路一样有上限，超了先收掉最早那张。
            String oldest = active.keySet().iterator().next();
            ActiveEntry victim = active.remove(oldest);
            if (victim != null && victim.source != null) {
                String sid = victim.source.getTag();
                if (sid != null) renderKeys.remove(sid);
            }
        }
        String key = RENDER_PREFIX + serviceId;
        // event 必须是华为 Live View Kit 合法枚举（TAXI/DELIVERY/FLIGHT/...）。
        // 用枚举外的值（如 "LIVE"）手表会直接丢弃，表现为"已下发但什么都不显示"。
        // forcedEvents（测试直通）优先于 classify()。
        String forced = forcedEvents.get(serviceId);
        String staged = pendingViewBySid.get(serviceId);
        String event = forced != null ? forced
                : staged != null
                ? classify(renderSource(serviceId), null, staged, "", false, false)
                : "DELIVERY";
        ActiveEntry created = new ActiveEntry(key, event, carrier, "", 0L);
        active.put(key, created);
        renderKeys.put(serviceId, key);
        // 刻意不写成 lastFluidEntry：那张卡是「最近一张真实流体卡」的兜底落点，
        // 渲染卡没有通知、也不该接别人的文本。
        Log.i(TAG, "render card created sid=" + serviceId + " source=" + renderSource(serviceId));
        return created;
    }

    /**
     * 渲染卡挂哪个包名。
     *
     * <p>ColorOS 的实时活动模型里有两个包名：{@code pkg} 是数据来源
     * （实测京东 {@code com.jingdong.app.mall}），{@code hostPkgName} 是代发方
     * （{@code com.coloros.sceneservice}）。华为侧按包名找应用，代发方在手表上
     * 没有实体应用，用它当载体大概率发不出去，所以这里优先用来源包名。
     *
     * <p>映射来源有三级：①通知通路学到的 serviceId→包名（流体云通知携带
     * {@code op_fluid_serviceId} 时顺手记下）；②DSL 探针带来的 packageName；
     * ③兜底用 {@link #RENDER_SOURCE}。京东等场景服务卡没有通知，走 ③ 或 ①。
     */
    private static String renderSource(String serviceId) {
        String learned = renderSourceMap.get(serviceId);
        if (learned != null) return learned;
        return RENDER_SOURCE;
    }

    /** 学到的 sid↔pkg 配对已持久化，宿主重启后从这里回放进内存表（实例入口）。 */
    private void ensureRenderMapRestored() {
        if (renderMapRestored) return;
        Context context = hostContext != null ? hostContext : currentAppContext();
        if (context != null) restoreRenderMap(context);
    }

    /** serviceId → 真实来源包名。通知通路和 DSL 探针都会往这里写。 */
    private static final java.util.Map<String, String> renderSourceMap = new LinkedHashMap<>();
    /** serviceId → 强制 event（测试直通，见 applySeedling 的 liveEvent 字段）。 */
    private static final java.util.Map<String, String> forcedEvents = new LinkedHashMap<>();
    /** markObserved 幂等账本：每包进程生命周期内只做一次完整入册尝试。 */
    private static final java.util.Set<String> observedOnce =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    static {
        // 已知映射种子（来自 LiveAlertModel 日志实证）。其余的运行时学习。
        renderSourceMap.put("536878631", "com.jingdong.app.mall");
    }

    /** sid↔pkg 配对已从宿主 prefs 回放过（进程生命周期一次）。 */
    private static volatile boolean renderMapRestored;

    private void learnRenderSource(String serviceId, String pkg) {
        if (serviceId == null || pkg == null || pkg.isEmpty()) return;
        if (RENDER_SOURCE.equals(pkg)) return;
        synchronized (renderSourceMap) {
            if (pkg.equals(renderSourceMap.get(serviceId))) return;
            renderSourceMap.put(serviceId, pkg);
        }
        // 配对持久化：serviceId 是官方卡身份、pkg 是数据归属，两者结合既是
        // 门控与档案查询的依据，也是「应用名单 × 官方模板」徽标的配对来源。
        // 内存表宿主一重启就丢，落盘后随 prefs 回放。
        try {
            Context context = hostContext != null ? hostContext : currentAppContext();
            if (context == null) return;
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences("linkage_cache", Context.MODE_PRIVATE);
            StringBuilder csv = new StringBuilder(prefs.getString("renderMap", ""));
            if (csv.length() > 0) csv.append(',');
            csv.append(serviceId).append(':').append(pkg);
            // 上限 128 条（每条约 60 字符，超限整体清空重来——配对可由数据事件重建）。
            if (csv.length() > 8000) csv.setLength(0);
            prefs.edit().putString("renderMap", csv.toString()).apply();
        } catch (RuntimeException error) {
            Log.w(TAG, "renderMap persist failed", error);
        }
    }

    /** 从宿主 prefs 回放学到的 sid→pkg 配对（进程启动后首次调用生效）。 */
    private static void restoreRenderMap(Context context) {
        if (renderMapRestored) return;
        renderMapRestored = true;
        try {
            String csv = context.getSharedPreferences("linkage_cache", Context.MODE_PRIVATE)
                    .getString("renderMap", "");
            if (csv == null || csv.isEmpty()) return;
            synchronized (renderSourceMap) {
                for (String pair : csv.split(",")) {
                    int sep = pair.indexOf(':');
                    if (sep <= 0 || sep == pair.length() - 1) continue;
                    renderSourceMap.putIfAbsent(pair.substring(0, sep), pair.substring(sep + 1));
                }
            }
        } catch (RuntimeException error) {
            Log.w(TAG, "renderMap restore failed", error);
        }
    }

    /**
     * 渲染/解码卡的转发门控——与通知通路同一套名单规则。
     *
     * <p>此前这条链（applyViewText → adoptRenderCard）完全没有名单检查：
     * 用户在列表里关掉京东，京东卡照样推到手表，看起来像「改名单必须重启运动健康」。
     * 现在按真实来源包名（renderSource）判生效态：仅选中模式勾了才转发；
     * 全部应用模式默认转发、显式关闭即屏蔽。配置读不到时不拦（fail-open），
     * 避免 Provider 暂时不可达把所有卡片误杀。
     */
    private boolean renderAllowed(String serviceId) {
        String pkg = renderSource(serviceId);
        Context context = hostContext != null ? hostContext : currentAppContext();
        if (context == null) return true;
        try {
            Bundle settings = resolveSettings(context, pkg, null);
            if (settings == null) return true;
            return settings.getBoolean("liveEnabled", false) && settings.getBoolean("enabled", false);
        } catch (RuntimeException error) {
            return true;
        }
    }

    /**
     * 场景代发卡的来源应用自动入册 OBSERVED。
     *
     * <p>京东/美团/饿了么这类走 {@code com.coloros.sceneservice} 代发的卡片
     * 没有通知、没有 SDK 标记：PM 扫描（SYSTEM 分组）和通知通路的 observed
     * 收录都发现不了。ui_data 的 {@code options.dataSourcePkgName} 是唯一
     * 可靠来源归属——卡片第一次出现就是发现时机，走
     * {@link SourceSettings#callHost} 的 {@code status} 方法 observed 路径
     * 写进 OBSERVED 分组（上限 512），与通知通路入册同一条路。
     *
     * <p>context 不能只靠 {@link #hostContext}：它要等第一条通知流过
     * {@link #post} 才赋值，宿主刚重启、卡片先到时会静默空转。
     */
    private void markObserved(String pkg) {
        markObserved(pkg, null);
    }

    private void markObserved(String pkg, String sid) {
        Context context = hostContext != null ? hostContext : currentAppContext();
        if (context == null || pkg == null || pkg.isEmpty()) return;
        if (RENDER_SOURCE.equals(pkg)) return;
        // 幂等早退：进度卡的 data 事件每秒级重复，每个包进程生命周期内
        // 只做一次完整入册尝试（callHost IPC + 广播 + PM 查名都是重复开销）。
        // 入册失败后的兜底是暂存 + UI 拉取，重试广播没有增量收益。
        if (!observedOnce.add(pkg + (sid == null ? "" : "@" + sid))) return;
        String label = appLabel(context, pkg);
        Bundle observed = new Bundle();
        observed.putBoolean("observed", true);
        observed.putString("label", label);
        if (sid != null) observed.putString("sid", sid);
        Bundle result = SourceSettings.callHost(context, "status", pkg, observed);
        // ColorOS 上宿主拉不起本模块 Provider（callHost 静默失败），广播给模块的
        // 静态接收器补一路——广播送达时系统顺带拉起模块进程，这是 Provider 做不到的。
        // 必须 setClassName 显式指定组件：Android 8+ 的静态接收器收不到隐式广播
        // （setPackage 仍算隐式，会被静默丢弃）。sid 随广播带回去做 sid↔pkg 配对。
        try {
            Intent observedIntent = new Intent(ObservedReceiver.ACTION_OBSERVED)
                    .setClassName(ObservedReceiver.MODULE_PACKAGE,
                            ObservedReceiver.class.getName())
                    .putExtra("pkg", pkg)
                    .putExtra("label", label);
            if (sid != null) observedIntent.putExtra("sid", sid);
            context.sendBroadcast(observedIntent);
        } catch (RuntimeException error) {
            Log.w(TAG, "Observed broadcast failed", error);
        }
        // 终究通道：宿主侧暂存，等用户打开模块界面时经 ACTION_PULL 有序广播拉走。
        // ColorOS 连显式广播冷启动模块进程都拦（reason: oplus startup），
        // 只有模块进程活着时才可能直接送达——暂存+拉取保证不丢。
        try {
            android.content.SharedPreferences pending =
                    context.getSharedPreferences("wristkit_pending", Context.MODE_PRIVATE);
            JSONObject map = new JSONObject(pending.getString("observed", "{}"));
            if (!map.has(pkg)) {
                map.put(pkg, label);
                pending.edit().putString("observed", map.toString()).apply();
            }
        } catch (JSONException | RuntimeException error) {
            Log.w(TAG, "Observed stash failed", error);
        }
        Log.i(TAG, "Observed pkg=" + pkg + " provider=" + (result != null ? "ok" : "unreachable"));
    }

    /** 懒取当前进程 Application（宿主重启后、尚无通知流过时的 context 兜底）。 */
    private static Context currentAppContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) return ((Context) app).getApplicationContext();
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 构造渲染卡的载体通知。来源应用解析不到 uid 时无法建包，直接放弃。 */
    private StatusBarNotification renderCarrier(String serviceId) {
        Context context = hostContext;
        if (context == null) return null;
        String pkg = renderSource(serviceId);
        try {
            android.content.pm.ApplicationInfo info =
                    context.getPackageManager().getApplicationInfo(pkg, 0);
            Notification carrier = new Notification();
            carrier.when = System.currentTimeMillis();
            // 裸 Notification（无图标）可能被宿主/手表当无效通知丢弃。
            // 用来源应用的真实图标资源，让载体尽量接近一条正常通知。
            carrier.icon = info.icon;
            try {
                // Notification.smallIcon 不是公开字段，反射写入 mSmallIcon
                // 让 getSmallIcon() 返回真实的应用图标而不是空包名回退。
                java.lang.reflect.Field smallIconField =
                        Notification.class.getDeclaredField("mSmallIcon");
                smallIconField.setAccessible(true);
                smallIconField.set(carrier,
                        android.graphics.drawable.Icon.createWithResource(pkg, info.icon));
            } catch (Throwable ignored) {
                // 反射失败不影响主流程，legacy icon 字段已设。
            }
            carrier.flags |= Notification.FLAG_ONGOING_EVENT;
            int id = Math.abs(serviceId.hashCode());
            return new StatusBarNotification(
                    pkg, pkg, id, serviceId,
                    info.uid, info.uid, 0, carrier, Process.myUserHandle(),
                    System.currentTimeMillis());
        } catch (Throwable error) {
            Log.w(TAG, "render carrier failed for " + pkg, error);
            return null;
        }
    }

    /**
     * 渲染文本是否像一张媒体卡。
     *
     * <p>媒体卡的渲染结构是 {@code 标题|作者|00:56|02:19}——带**两段**读数（当前位置
     * 与总时长）。时钟倒计时、订单配送只有一段或没有读数，不会被误判。
     */
    private static boolean looksLikeMedia(String raw) {
        if (raw == null) return false;
        int clocks = 0;
        for (String piece : raw.split("\\|")) {
            if (CLOCK.matcher(piece.trim()).matches() && ++clocks >= 2) return true;
        }
        return false;
    }

    /**
     * 媒体卡是否允许转发到手表。
     *
     * <p>媒体卡走 {@code media.seedling.client}，没有通知载体、也没有包名，
     * 无法精确归因到某个应用。两条路径任一放行即可：
     * <ul>
     *   <li>「媒体播放实况」总开关打开；</li>
     *   <li>来源列表里任意媒体应用（哔哩哔哩/抖音/音乐）被勾选。</li>
     * </ul>
     *
     * <p>配置来源优先取界面广播推来的 {@link #pushed}（ColorOS 上唯一可达路径），
     * 没有再退宿主 SharedPreferences 缓存。
     */
    private boolean mediaLiveAllowed(String serviceId) {
        Bundle config = pushed;
        if (config != null) {
            if (config.getBoolean("syncMedia", false)) return true;
            java.util.List<String> enabled = enabledList(config);
            if (enabled != null) {
                for (String pkg : SourceSettings.mediaPackages()) {
                    if (enabled.contains(pkg)) return true;
                }
                String pkg = renderSource(serviceId);
                if (!pkg.isEmpty() && enabled.contains(pkg)) return true;
            }
            return false;
        }
        Context context = hostContext;
        if (context == null) return false;
        try {
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences("linkage_cache", Context.MODE_PRIVATE);
            if (prefs.getBoolean("syncMedia", false)) return true;
            for (String pkg : SourceSettings.mediaPackages()) {
                if (prefs.getBoolean("enabled." + pkg, false)) return true;
            }
            String pkg = renderSource(serviceId);
            return !pkg.isEmpty() && prefs.getBoolean("enabled." + pkg, false);
        } catch (RuntimeException error) {
            return false;
        }
    }

    /**
     * 渲染卡的文案映射：第一段当标题，其余段拼成正文。
     *
     * <p>不能用 {@link #splitViewText} —— 那里为了抓计时器的读数会把所有非时间段
     * 拼进标题，对「预计 19:19 送达 | 商家正在备货」这种两行卡会把正文也吞进标题。
     * 渲染卡本来就拿不到读数，按段拆最接近手机上的视觉层级。
     */
    private void applyRenderText(ActiveEntry entry, String raw, int progress) {
        if (raw == null) return;
        String sid = entry.key.substring(RENDER_PREFIX.length());
        // 更新时也过名单门控：用户中途关掉应用开关，已建的卡立即收掉，
        // 而不是留在表上等自然结束。媒体卡仍只受 mediaLiveAllowed 管。
        if (!looksLikeMedia(raw) && !renderAllowed(sid)) {
            cancelRenderFinish(sid);
            finishRenderCard(sid);
            return;
        }
        // 卡片又出现了，撤销待执行的收尾。
        cancelRenderFinish(sid);
        java.util.List<String> parts = new java.util.ArrayList<>(4);
        // 媒体卡（标题|作者|当前|总长）：从两段读数换算进度百分比。
        int mediaProgress = -1;
        String lastClock = null;
        for (String piece : raw.split("\\|")) {
            String item = piece.trim();
            if (item.isEmpty()) continue;
            if (CLOCK.matcher(item).matches()) {
                if (lastClock != null) {
                    int cur = clockSeconds(lastClock);
                    int total = clockSeconds(item);
                    if (cur >= 0 && total > 0) mediaProgress = Math.min(100, cur * 100 / total);
                    lastClock = null;
                } else {
                    lastClock = item;
                }
                continue;
            }
            // 纯读数（场景卡片的剩余时间 "09:45"）不是语义，当标题会让整张卡
            // 变成一串倒计时数字；步骤条（接单/取货/送达）也不是当前状态。
            if (parts.contains(item)) continue;
            parts.add(item);
            if (parts.size() >= 2) break;
        }
        if (parts.isEmpty() && lastClock == null) return;
        String title = parts.isEmpty() ? "计时" : parts.get(0);
        // 单时钟（计时器 "01:28"）不是媒体双读数，就是正文/倒计时，保留为 body。
        String body = parts.size() > 1 ? parts.get(1) : (lastClock != null ? lastClock : "");
        if (progress < 0) progress = mediaProgress;
        if (progress < 0) progress = estimateStepProgress(raw);
        String signature = new org.json.JSONArray()
                .put(title).put(body).put(title).put(body).put(progress).toString();
        if (signature.equals(entry.lastSignature)) return;
        boolean first = entry.lastSignature.isEmpty();
        try {
            send(entry.source, entry.event, title, body, title, body, progress, first ? 0 : 1);
        } catch (ReflectiveOperationException | RuntimeException error) {
            Log.w(TAG, "render card push failed sid=" + entry.key, error);
            return;
        }
        entry.fluidTitle = title;
        entry.fluidBody = body;
        entry.lastSignature = signature;
        entry.lastSentAt = SystemClock.elapsedRealtime();
        Log.i(TAG, "render card applied title=" + title + " body=" + body
                + (progress >= 0 ? " progress=" + progress : ""));
        // 终态收窗：外卖/快递/打车这类进度卡到达 100%（已送达/已到达）就是业务
        // 终点。手机的「已送达」卡片会一直挂着（订单完成态展示，ULE 容器复用不
        // 触发 detach），等它的 hide 广播会永远等不到——手表实况窗就停在 100%
        // 不消失（实测）。展示完成态 15 秒后主动收窗；期间若真有新内容（少见的
        // 物流补充信息）会被下一条 applyRenderText 的 cancelRenderFinish 取消。
        // 媒体卡不在此列：播放到 100% 不代表用户放下了（循环播放/切歌），仍由
        // detach 的 hide 广播管收尾。
        if (progress >= 100 && !looksLikeMedia(raw)) {
            scheduleRenderFinish(sid);
        }
    }

    /**
     * 渲染卡收起后排队收尾。
     *
     * <p>ColorOS 的下拉通知栏、切后台都会让卡片短暂 detach，直接收掉会在手表上闪一下
     * 就消失。给 15 秒宽限，期间任何一帧新文本都会取消这个任务。
     */
    private void scheduleRenderFinish(String serviceId) {
        if (serviceId == null || !renderKeys.containsKey(serviceId)) return;
        cancelRenderFinish(serviceId);
        Runnable task = () -> {
            renderFinishes.remove(serviceId);
            finishRenderCard(serviceId);
        };
        renderFinishes.put(serviceId, task);
        timerUpdates.postDelayed(task, 15_000L);
    }

    private void cancelRenderFinish(String serviceId) {
        Runnable pending = renderFinishes.remove(serviceId);
        if (pending != null) timerUpdates.removeCallbacks(pending);
    }

    /** 渲染卡对应的流体卡片被收起时调用，没有载体通知可等宽限，直接收尾。 */
    private void finishRenderCard(String serviceId) {
        String key = renderKeys.remove(serviceId);
        forcedEvents.remove(serviceId);
        if (key == null) return;
        ActiveEntry entry = active.get(key);
        if (entry == null) return;
        try {
            if (entry.source != null) send(entry.source, entry.event,
                    entry.fluidTitle == null ? "" : entry.fluidTitle, "", "", "", -1, 2);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 收尾失败不影响后续卡片。
        }
        cancelTimerUpdate(entry);
        active.remove(key);
        if (lastFluidEntry == entry) lastFluidEntry = null;
        Log.i(TAG, "render card finished sid=" + serviceId);
    }

    /**
     * 是否是「应用正在运行」这类通知壳子的占位文案。
     *
     * <p>{@code "时钟"正在运行} / {@code 点击查看详情或停止应用} 是 ColorOS 给前台服务
     * 通知挂的说明，不是流体云内容。它会被 {@code op_fluid_serviceId} 一起带进来，
     * 一旦当成正文推给手表，卡片就只剩这句没有信息的空壳。
     *
     * <p>注意这类通知**不能跳过**：ColorOS 的计时器把正文交给流体云后，通知列表里往往
     * 只剩它一条，而它仍带着 serviceId，是卡片唯一的建卡依据。正确做法是换掉文案、留下卡。
     */
    private static boolean isShellTitle(String title) {
        if (title == null || title.isEmpty()) return true;
        return title.contains("正在运行") || title.contains("点击查看详情")
                || title.contains("停止应用");
    }

    /** 拆出 {@code {标题, 时间}}；没有可用内容时返回 null。 */
    private static String[] splitViewText(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        String clock = "";
        StringBuilder titleBuf = new StringBuilder();
        for (String part : raw.split("\\|")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            if (CLOCK.matcher(item).matches()) {
                if (clock.isEmpty()) clock = item;
            } else if (!titleBuf.toString().contains(item)) {
                // 把 clock 之外的段全部拼成标题，而不是只取第一段。
                // 外卖/快递这类卡片常被拆成「预计 / 12:30 / 送达」三段，
                // 只取首段会得到「预计」，把语义丢掉。
                if (titleBuf.length() > 0) titleBuf.append(' ');
                titleBuf.append(item);
            }
        }
        String title = titleBuf.toString().trim();
        if (clock.isEmpty() && title.isEmpty()) return null;
        return new String[]{title, clock};
    }

    private static long clockMillis(String clock) {
        long total = 0L;
        try {
            for (String part : clock.split(":")) total = total * 60L + Integer.parseInt(part);
        } catch (NumberFormatException error) {
            return 0L;
        }
        return total * 1000L;
    }

    /** 把 {@code mm:ss} / {@code hh:mm:ss} 换算成秒；解析失败返回 -1。 */
    private static int clockSeconds(String clock) {
        if (clock == null || clock.isEmpty()) return -1;
        int total = 0;
        try {
            for (String part : clock.split(":")) total = total * 60 + Integer.parseInt(part.trim());
        } catch (NumberFormatException error) {
            return -1;
        }
        return total;
    }

    private void rememberPending(String id, JSONObject card) {        if (pendingFluid.size() > 8) pendingFluid.clear();
        pendingFluid.put(id, card);
    }

    private FluidText pendingFluidText(String id) {
        JSONObject card = pendingFluid.get(id);
        if (card == null) return null;
        FluidText text = FluidText.parse(card);
        if (text != null) pendingFluid.remove(id);
        return text;
    }

    /**
     * 只为了「语义节点」唤醒，而不是按秒续命。
     *
     * <p>卡片显示的是固定时刻，读数每跳一秒都不构成新内容。所以这里只在两个真正
     * 改变内容的时刻醒来：进入最后一分钟、倒计时归零。一次 15 分钟的倒计时全程
     * 只推 2 次，而不是原来那种每 30 秒一次（约 30 次）或每秒一次（约 900 次）。
     */
    private void scheduleFluidRefresh(ActiveEntry entry) {
        cancelTimerUpdate(entry);
        if (entry.countingUp) {
            // 秒表显示的是起点时刻，内容固定，无需续推；启停变化由探针发现。
            return;
        }
        long remaining = entry.fluidEndAt - System.currentTimeMillis();
        if (remaining <= 0) return;
        entry.timerUpdate = () -> {
            if (active.get(entry.key) != entry) return;
            String title = entry.fluidTitle == null ? "" : entry.fluidTitle;
            String body = timerSemanticText(entry);
            if (!body.isEmpty()) {
                String signature = new org.json.JSONArray()
                        .put(title).put(body).put(title).put(body).put(-1).toString();
                if (!signature.equals(entry.lastSignature)) {
                    try {
                        send(entry.source, entry.event, title, body, title, body, -1, 1);
                        entry.lastSignature = signature;
                        entry.lastSentAt = SystemClock.elapsedRealtime();
                        Log.i(TAG, "Fluid semantic tick title=" + title + " body=" + body);
                    } catch (ReflectiveOperationException | RuntimeException error) {
                        Log.w(TAG, "Could not refresh fluid countdown", error);
                    }
                }
            }
            // 归零后不再续推，卡片收尾交给通知生命周期。
            if (entry.fluidEndAt > System.currentTimeMillis()) scheduleFluidRefresh(entry);
        };
        // 只在「进入最后一分钟」和「真正归零」两个节点醒来。
        long delay = remaining > ENDING_SOON_MS ? remaining - ENDING_SOON_MS : remaining;
        timerUpdates.postDelayed(entry.timerUpdate, delay);
    }

    /**
     * 读取流体云 serviceId，支持两个位置。
     *
     * <p>正常情况下它挂在 extras 的 {@code op_fluid_serviceId} 里。但 ColorOS 一旦把通知
     * 交给流体云卡片接管，就会把这个键抽掉——实测计时器通知在接管后 extras 里查不到任何
     * {@code op_fluid_*}，只剩 {@code tag}。好在 ColorOS 建通知时把 serviceId 同时写进了
     * {@code tag}（{@code tag=268451854}），所以 tag 是更稳的那个锚点。
     */
    private static String fluidServiceId(StatusBarNotification notification) {
        if (notification == null) return null;
        Bundle extras = notification.getNotification() == null
                ? null : notification.getNotification().extras;
        if (extras != null) {
            try {
                Object value = extras.get("op_fluid_serviceId");
                if (value != null) return String.valueOf(value);
            } catch (RuntimeException ignored) {
                // extras 解析失败继续用 tag 兜底。
            }
        }
        String tag = notification.getTag();
        return tag != null && NUMERIC_SERVICE_ID.matcher(tag).matches() ? tag : null;
    }

    /** 通知 tag 里带着的流体云 serviceId（ColorOS 用它做卡片归属，见 {@link #fluidServiceId}）。 */
    private static String taggedServiceId(StatusBarNotification notification) {
        if (notification == null) return null;
        String tag = notification.getTag();
        return tag != null && NUMERIC_SERVICE_ID.matcher(tag).matches() ? tag : null;
    }


    /**
     * 读取某个来源的联动配置，按可靠性从高到低依次尝试。
     *
     * <ol>
     *   <li>界面广播推来的配置（最新、最可靠；ColorOS 上唯一真正可达的路径）；</li>
     *   <li>跨进程 Provider（小米等无可见性限制的机型）；</li>
     *   <li>宿主进程内持久化的上次配置（离线兜底）。</li>
     * </ol>
     */
    private Bundle resolveSettings(Context host, String source, Bundle observed) {
        Bundle config = pushed;
        if (config != null) {
            LinkageDiagnostics.mark("LIVE_SETTINGS_PUSHED");
            return perSource(config, source);
        }
        // 内置补丁版：模块与宿主同包名同 UID，配置就在自己进程里，不必也不该走 IPC。
        // 这里没有 Provider（模块清单不会合并进宿主）也收不到广播（DaemonService
        // 注册接收器之前发的都丢了），读快照文件是唯一可靠的路径。
        Bundle local = SourceSettings.localConfig(host);
        if (local != null) {
            LinkageDiagnostics.mark("LIVE_SETTINGS_LOCAL");
            // 与广播路径对齐：快照里带着 upk 官方卡包档案，第一次读到就热加载。
            String localProfiles = local.getString("profiles");
            if (localProfiles != null && !localProfiles.isEmpty() && DYNAMIC_PROFILES.isEmpty()) {
                applyDynamicProfiles(localProfiles);
            }
            return perSource(local, source);
        }
        Bundle fresh = SourceSettings.callHost(host, "status", source, observed);
        if (fresh != null) {
            cacheSettings(host, source, fresh);
            return fresh;
        }
        Bundle cached = cachedSettings(host, source);
        if (cached != null) {
            LinkageDiagnostics.mark("LIVE_SETTINGS_CACHED");
            Log.i(TAG, "Using cached linkage settings for " + source);
            // 离线兜底路径同样回放卡包档案：缓存里存的是推送过的档案 JSON。
            String cachedProfiles = cached.getString("profiles");
            if (cachedProfiles != null && DYNAMIC_PROFILES.isEmpty()) {
                applyDynamicProfiles(cachedProfiles);
            }
        }
        return cached;
    }

    /** 把整包配置裁剪成单个来源视角的配置。 */
    private static Bundle perSource(Bundle config, String source) {
        Bundle out = new Bundle();
        out.putBoolean("liveEnabled", config.getBoolean("liveEnabled", false));
        out.putBoolean("syncAllFocus", config.getBoolean("syncAllFocus", false));
        out.putBoolean("syncMedia", config.getBoolean("syncMedia", false));
        out.putBoolean("syncCall", config.getBoolean("syncCall", false));
        out.putBoolean("probe", config.getBoolean("probe", false));
        out.putInt("progressTemplate", config.getInt("progressTemplate", 1));
        java.util.List<String> packages = enabledList(config);
        java.util.List<String> disabled = disabledList(config);
        java.util.List<Integer> categories = config.getIntegerArrayList("categoryValues");
        int index = packages == null ? -1 : packages.indexOf(source);
        // 生效态三态语义：
        // - 仅选中模式：勾了才转发（enabledPackages 含本包）；
        // - 全部应用模式：默认转发，但用户显式关闭过的（disabledPackages）永远屏蔽。
        // 这样「跳转服务」类卡片想不显示，直接关掉对应应用的开关即可，两种模式下都生效。
        boolean explicitOff = disabled != null && disabled.contains(source);
        boolean syncAll = config.getBoolean("syncAllFocus", false);
        out.putBoolean("enabled", syncAll ? !explicitOff : index >= 0);
        out.putInt("categories",
                index >= 0 && categories != null && index < categories.size()
                        ? categories.get(index) : 0);
        return out;
    }

    /**
     * 读取“已勾选来源”列表。
     *
     * <p>界面广播用 {@code ArrayList<String>}，adb 手工下发只能给 {@code String[]}，
     * 两种都要认，否则调试通道会静默判定成“没有勾选任何来源”。
     */
    private static java.util.List<String> enabledList(Bundle config) {
        if (config == null) return null;
        // 直接用 get() 取原始值：跨类型调用 getStringArrayList() 会触发系统的
        // "Bundle: Key ... expected ArrayList" 告警，而这条路径每条通知都会走到。
        Object raw = config.get("enabledPackages");
        if (raw instanceof String[]) return java.util.Arrays.asList((String[]) raw);
        if (raw instanceof java.util.ArrayList) {
            java.util.ArrayList<String> list = new java.util.ArrayList<>();
            for (Object item : (java.util.ArrayList<?>) raw) {
                if (item instanceof String) list.add((String) item);
            }
            return list;
        }
        return null;
    }

    /** 「显式关闭」的来源列表（全部应用模式下的屏蔽例外），与 {@link #enabledList} 同构。 */
    private static java.util.List<String> disabledList(Bundle config) {
        if (config == null) return null;
        Object raw = config.get("disabledPackages");
        if (raw instanceof String[]) return java.util.Arrays.asList((String[]) raw);
        if (raw instanceof java.util.ArrayList) {
            java.util.ArrayList<String> list = new java.util.ArrayList<>();
            for (Object item : (java.util.ArrayList<?>) raw) {
                if (item instanceof String) list.add((String) item);
            }
            return list;
        }
        return null;
    }

    /**
     * 把最近一次成功读取的联动配置留存在宿主进程自己的 SharedPreferences 里。
     *
     * <p>宿主进程是被注入的目标应用，写得进自己的目录，不需要跨应用权限。
     * 这样即使模块 App 之后被系统限制启动，实况窗仍能按上次配置工作。
     */
    /**
     * 把最近一次成功读取的联动配置留存在宿主进程自己的 SharedPreferences 里。
     *
     * <p>宿主进程是被注入的目标应用，写得进自己的目录，不需要跨应用权限。
     * 这样即使模块 App 之后被系统限制启动，实况窗仍能按上次配置工作。
     *
     * <p>名单存<b>全量</b>而非按来源分键：旧实现每个来源各写一个
     * {@code enabled.<pkg>} 键，只有 Provider 可达瞬间恰好流过的卡才会入缓存
     * ——ColorOS 上模块进程常驻被冻结（oplus startup 拦截），新卡第一次出现
     * 时 callHost 大概率失败，缓存里永远查无此包，被当「未勾选」整体过滤
     * （淘宝闪购 me.ele 实测就这么漏掉的）。全量名单一次成功全量保存，
     * 之后任何卡都能查到。
     */
    private static void cacheSettings(Context host, String source, Bundle settings) {
        try {
            java.util.List<String> enabled = enabledList(settings);
            java.util.List<String> disabled = disabledList(settings);
            host.getSharedPreferences("linkage_cache", Context.MODE_PRIVATE).edit()
                    .putBoolean("liveEnabled", settings.getBoolean("liveEnabled", false))
                    .putBoolean("syncAllFocus", settings.getBoolean("syncAllFocus", false))
                    .putBoolean("syncMedia", settings.getBoolean("syncMedia", false))
                    .putBoolean("syncCall", settings.getBoolean("syncCall", false))
                    .putBoolean("probe", settings.getBoolean("probe", false))
                    .putInt("progressTemplate", settings.getInt("progressTemplate", 1))
                    .putInt("categories", settings.getInt("categories", 0))
                    .putString("enabledPackages",
                            enabled == null ? "" : android.text.TextUtils.join(",", enabled))
                    .putString("disabledPackages",
                            disabled == null ? "" : android.text.TextUtils.join(",", disabled))
                    .putBoolean("enabled." + source, settings.getBoolean("enabled", false))
                    .putString("profiles", settings.getString("profiles"))
                    .putLong("savedAt", System.currentTimeMillis())
                    .apply();
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not persist linkage settings cache", error);
        }
    }

    /** 读取最近一次缓存的配置；从未成功读取过时返回 null。 */
    private Bundle cachedSettings(Context host, String source) {
        try {
            android.content.SharedPreferences prefs =
                    host.getSharedPreferences("linkage_cache", Context.MODE_PRIVATE);
            if (!prefs.contains("savedAt")) return null;
            Bundle settings = new Bundle();
            settings.putBoolean("liveEnabled", prefs.getBoolean("liveEnabled", false));
            settings.putBoolean("syncAllFocus", prefs.getBoolean("syncAllFocus", false));
            settings.putBoolean("syncMedia", prefs.getBoolean("syncMedia", false));
            settings.putBoolean("syncCall", prefs.getBoolean("syncCall", false));
            settings.putBoolean("probe", prefs.getBoolean("probe", false));
            settings.putInt("progressTemplate", prefs.getInt("progressTemplate", 1));
            settings.putInt("categories", prefs.getInt("categories", 0));
            String cachedProfiles = prefs.getString("profiles", null);
            if (cachedProfiles != null && !cachedProfiles.isEmpty()) {
                settings.putString("profiles", cachedProfiles);
            }
            // 全量名单回放 perSource 语义：仅选中模式看勾选列表，
            // 全部应用模式看显式关闭列表；没有全量名单的旧缓存退回单键。
            String enabledCsv = prefs.getString("enabledPackages", null);
            String disabledCsv = prefs.getString("disabledPackages", "");
            if (enabledCsv != null) {
                java.util.List<String> enabled =
                        enabledCsv.isEmpty() ? new java.util.ArrayList<>()
                                : java.util.Arrays.asList(enabledCsv.split(","));
                java.util.List<String> disabled = disabledCsv.isEmpty()
                        ? new java.util.ArrayList<>() : java.util.Arrays.asList(disabledCsv.split(","));
                boolean syncAll = settings.getBoolean("syncAllFocus", false);
                settings.putBoolean("enabled",
                        syncAll ? !disabled.contains(source) : enabled.contains(source));
            } else {
                settings.putBoolean("enabled", prefs.getBoolean("enabled." + source, false));
            }
            return settings;
        } catch (RuntimeException error) {
            return null;
        }
    }

    /**
     * 通知通路的语义刷新：与渲染通路共用同一套节点。
     *
     * <p>以前这里按固定间隔重推，只为让读数继续走；现在卡片显示的是固定时刻，
     * 重推只是重复同一句话，所以只在进入最后一分钟和归零时醒来。
     */
    private void scheduleTimerUpdate(Context host, ActiveEntry entry, long remaining) {
        entry.timerUpdate = () -> {
            if (active.get(entry.key) != entry) return;
            try {
                if (host instanceof NotificationListenerService
                        && DndSyncBridge.shouldSuppressForPhoneDnd((NotificationListenerService) host, entry.source)) {
                    finish(entry);
                } else {
                    post(host, entry.source);
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                Log.w(TAG, "Could not refresh Xiaomi countdown", error);
            }
        };
        long delay = remaining > ENDING_SOON_MS ? remaining - ENDING_SOON_MS : remaining;
        timerUpdates.postDelayed(entry.timerUpdate, delay);
    }

    private void cancelTimerUpdate(ActiveEntry entry) {
        if (entry.timerUpdate != null) {
            timerUpdates.removeCallbacks(entry.timerUpdate);
            entry.timerUpdate = null;
        }
    }

    void finishAll() {
        for (ActiveEntry entry : new java.util.ArrayList<>(active.values())) {
            try {
                finish(entry);
            } catch (ReflectiveOperationException | RuntimeException error) {
                Log.w(TAG, "Could not finish Xiaomi live window", error);
            }
        }
    }

    boolean remove(StatusBarNotification notification) throws ReflectiveOperationException {
        ActiveEntry entry = active.get(cardKey(notification));
        if (entry == null) return false;
        // ColorOS 把流体云通知本体撤下、改由系统卡片承载（日志 FluidCardReplaceNotificationHelper）。
        // 此时立即结束会让卡片只活几十毫秒，手錶根本来不及收到。给一段宽限期，
        // 期间同一来源再上报内容就取消收尾。
        if (isFluid(notification)) {
            schedulePendingFinish(entry);
            return true;
        }
        finish(entry);
        return true;
    }

    private void schedulePendingFinish(ActiveEntry entry) {
        cancelPendingFinish(entry);
        entry.pendingFinish = () -> {
            if (active.get(entry.key) != entry) return;
            try {
                finish(entry);
            } catch (ReflectiveOperationException | RuntimeException error) {
                Log.w(TAG, "Could not finish fluid card", error);
            }
        };
        timerUpdates.postDelayed(entry.pendingFinish, FLUID_GRACE_MS);
    }

    private void cancelPendingFinish(ActiveEntry entry) {
        if (entry.pendingFinish != null) {
            timerUpdates.removeCallbacks(entry.pendingFinish);
            entry.pendingFinish = null;
        }
    }

    private void finish(ActiveEntry entry) throws ReflectiveOperationException {
        cancelTimerUpdate(entry);
        cancelPendingFinish(entry);
        active.remove(entry.key);
        java.util.Iterator<Map.Entry<String, String>> it = fluidKeys.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().equals(entry.key)) it.remove();
        }
        send(entry.source, entry.event, "", "", "", "", -1, 2);
    }

    private void evictIfFull() throws ReflectiveOperationException {
        if (active.size() >= MAX_ACTIVE) {
            finish(active.values().iterator().next());
        }
    }

    /**
     * 把一条活动通知翻译成华为实况窗包，交给宿主内部的 {@code crt.b()} 下发。
     *
     * <p>字段结构严格保留上游项目验证过的形态，不要随手加字段：宿主用
     * {@code Bundle.getString()} 逐个读取（{@code crt.d -> crm.e}），多写一个
     * {@code Parcelable}（例如资源型 Icon）或换掉 {@code type} 的取值，都可能让
     * 整包在手錶端解析失败，表现为“日志显示已下发，手上什么都没有”。
     */
    private void send(
            StatusBarNotification source,
            String event,
            String title,
            String body,
            String capsuleTitle,
            String capsuleBody,
            int progress,
            int phase
    ) throws ReflectiveOperationException {
        StatusBarNotification packet = source.clone();
        Bundle extras = new Bundle();
        String displayBody = withProgress(body, progress, 120);
        // 华为官方文档：type=1 基础文本模板，type=3 进度可视化模板。
        // 手表端按 type 决定用哪套渲染布局（classes10 的 notice_progress_view 只在
        // 进度模板下才会被填充）。有进度时强制走 3，否则回退用户偏好/基础模板。
        boolean hasProgress = progress >= 0 && progress <= 100;
        int liveType = hasProgress ? 3 : progressTemplate();
        extras.putCharSequence(Notification.EXTRA_TITLE, title);
        extras.putCharSequence(Notification.EXTRA_TEXT, displayBody);
        extras.putString("notification.live.titleOverlay", title);
        extras.putString("notification.live.contentOverlay", displayBody);
        extras.putInt("notification.live.operation", phase);
        extras.putInt("notification.live.type", liveType);
        extras.putString("notification.live.event", event);

        Bundle capsule = new Bundle();
        capsule.putInt("notification.live.capsuleStatus", 1);
        capsule.putInt("notification.live.capsuleType", 1);
        capsule.putString("notification.live.capsuleTitle", clip(capsuleTitle, 24));
        capsule.putString("notification.live.capsuleContent", withProgress(capsuleBody, progress, 40));
        extras.putBundle("notification.live.capsule", capsule);

        if (hasProgress) {
            Bundle feature = new Bundle();
            // progressType=1 走条形进度（0 是旧值、手表只当文本渲染）。
            feature.putInt("notification.live.feature.progressType", 1);
            feature.putInt("notification.live.feature.progress", progress);
            feature.putInt("notification.live.feature.progressColor", 0xFF3D7EFF);
            feature.putInt("notification.live.feature.progressBgColor", 0x333D7EFF);
            // feature 文本槽位：部分表盘模板用它们替代 EXTRA_TITLE/TEXT。
            feature.putString("notification.live.feature.titleText", clip(title, 24));
            feature.putString("notification.live.feature.contentText", clip(displayBody, 60));
            extras.putBundle("notification.live.feature", feature);
        }

        // keepTime 控制实况窗驻留时长（毫秒）。给足 60s，避免手表端提前收卡。
        extras.putLong("notification.live.keepTime", 60_000L);

        packet.getNotification().extras = extras;
        try {
            forward.invoke(handler, packet);
        } catch (ReflectiveOperationException | RuntimeException error) {
            LinkageDiagnostics.failure("LIVE_SUBMIT_FAILED", error);
            throw error;
        }
        LinkageDiagnostics.mark(phase == 0 ? "LIVE_CREATED" : phase == 1 ? "LIVE_UPDATED" : "LIVE_ENDED");
        if ("NAVIGATION".equals(event)) LinkageDiagnostics.mark("LIVE_NAVIGATION_SENT");
        Log.i(TAG, "Converted live lifecycle phase=" + phase
                + " event=" + event
                + " progress=" + progress
                + " title=" + title);
    }

    /**
     * ColorOS 流体云标记：{@code op_fluid_serviceId} 等 {@code op_fluid*} 键。
     *
     * <p>ColorOS 16 的流体云由 OPPO 泛在服务驱动，不会给源通知打
     * {@code FLAG_PROMOTED_ONGOING}——实测系统计时器的通知既无 promoted 也无
     * ongoing，只在关联的常驻通知上带 {@code op_fluid_serviceId}。因此这条键是
     * ColorOS 侧唯一可靠的「存在流体云」信号。
     */
    /**
     * 卡片归属标识。
     *
     * <p>小米超级岛一条通知就是一张卡，用通知 key 即可。ColorOS 的一次流体云会话会被
     * 拆成多条通知（前台服务通知、聚合摘要、内容更新），只按 key 会出现同一张卡被反复
     * 创建与销毁。这里按 {@code op_fluid_serviceId} 聚合，一条会话稳定对应一张卡。
     */
    private static String cardKey(StatusBarNotification notification) {
        if (notification == null) return "";
        String serviceId = fluidServiceId(notification);
        if (serviceId != null) {
            return "fluid:" + notification.getPackageName() + ":" + serviceId;
        }
        return notification.getKey();
    }

    /** 是否属于 ColorOS 流体云通知。 */
    private static boolean isFluid(StatusBarNotification notification) {
        return notification != null
                && notification.getNotification() != null
                && (hasColorosFluidMarker(notification.getNotification().extras)
                    || taggedServiceId(notification) != null);
    }

    private static boolean hasColorosFluidMarker(Bundle extras) {
        if (extras == null) return false;
        try {
            if (extras.containsKey("op_fluid_serviceId")) return true;
            for (String key : extras.keySet()) {
                if (key != null && key.startsWith("op_fluid")) return true;
            }
        } catch (RuntimeException ignored) {
            // extras 解析失败按无标记处理。
        }
        return false;
    }

    /**
     * 从步骤条文本估算进度百分比。
     *
     * <p>京东/美团等配送卡的步进器（接单→取货→送达）在 ULE 里是自绘控件，
     * 不是标准 ProgressBar，{@code collectProgress} 采不到。退而求其次，
     * 从步骤标签和当前状态文案推断百分比。
     *
     * <p>已知模式：3 步配送（接单/取货/送达）+ 状态文案定位当前阶段。
     */
    private static int estimateStepProgress(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        // 只处理有 3 步配送标签的卡片（接单|取货|送达 或类似变体）。
        boolean hasStep1 = raw.contains("接单");
        boolean hasStep2 = raw.contains("取货") || raw.contains("出餐") || raw.contains("出库");
        boolean hasStep3 = raw.contains("送达") || raw.contains("收货");
        if (!hasStep1 || !hasStep2 || !hasStep3) return -1;
        // 用当前状态文案定位阶段。
        if (raw.contains("已送达") || raw.contains("已收货") || raw.contains("确认收货")) return 100;
        if (raw.contains("正在送货") || raw.contains("配送中") || raw.contains("派送中")
                || raw.contains("正在派送") || raw.contains("骑手")) return 65;
        if (raw.contains("已取") || raw.contains("已出餐") || raw.contains("已出库")
                || raw.contains("已取货") || raw.contains("拣货完成")) return 45;
        if (raw.contains("待取") || raw.contains("待配送") || raw.contains("备货中")
                || raw.contains("商家正在备货") || raw.contains("骑手正在取货")) return 25;
        if (raw.contains("已接单") || raw.contains("商家已接单") || raw.contains("等待商家")) return 10;
        // 有步骤标签但没有状态文案——给个 30% 占位让手表至少走进度模板。
        return 30;
    }

    private static String withProgress(String text, int progress, int limit) {
        if (progress < 0 || progress > 100) return clip(text, limit);
        String percent = progress + "%";
        String visibleText = clip(text, limit);
        if (visibleText.contains(percent)) return visibleText;
        return clip(text.isEmpty() ? percent : percent + " · " + text, limit);
    }

    /**
     * 读取用户配置的实况窗模板类型（1=基础文本，3=进度可视化）。
     *
     * <p>优先取界面广播推来的 {@link #pushed}（ColorOS 上唯一可达路径），
     * 其次是宿主 {@code linkage_cache}，都没配置时回退基础模板。
     */
    private int progressTemplate() {
        Bundle config = pushed;
        if (config != null) return config.getInt("progressTemplate", 1) == 3 ? 3 : 1;
        Context context = hostContext;
        if (context == null) return 1;
        try {
            android.content.SharedPreferences prefs =
                    context.getSharedPreferences("linkage_cache", Context.MODE_PRIVATE);
            return prefs.getInt("progressTemplate", 1) == 3 ? 3 : 1;
        } catch (RuntimeException error) {
            return 1;
        }
    }

    private static JSONObject parseFocusModel(String payload) {
        if (payload == null || payload.isEmpty() || payload.length() > 65_536) return new JSONObject();
        try {
            JSONObject document = new JSONObject(payload);
            Object nested = document.opt("param_v2");
            JSONObject model = nested instanceof JSONObject ? (JSONObject) nested
                    : nested instanceof String ? new JSONObject((String) nested) : document;
            for (String key : new String[]{"param_island", "business", "ticker", "aodTitle", "scene", "timerWhen", "timerType"}) {
                if (!model.has(key) && document.has(key)) model.put(key, document.get(key));
            }
            return model;
        } catch (JSONException ignored) {
            return new JSONObject();
        }
    }

    private static long timerRemaining(JSONObject model) {
        JSONObject highlight = model.optJSONObject("highlightInfo");
        JSONObject timer = highlight == null ? null : highlight.optJSONObject("timerInfo");
        if (timer == null && !"timer".equals(model.optString("scene"))) return -1;
        JSONObject timing = timer == null ? model : timer;
        if (timing.optInt("timerType") != -1) return -1;
        long end = timing.optLong("timerWhen");
        if (end <= 0) return -1;
        long remaining = end - System.currentTimeMillis();
        return remaining > MAX_TIMER_MS ? -1 : Math.max(0, remaining);
    }

    private static String timerText(long remaining) {
        long seconds = (remaining + 999) / 1000;
        long hours = seconds / 3600;
        return hours > 0
                ? String.format(Locale.ROOT, "剩余 %d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.ROOT, "剩余 %02d:%02d", seconds / 60, seconds % 60);
    }

    /**
     * 把「会走的读数」翻译成「不会变的语义」。
     *
     * <p>华为实况窗是静态渲染，没有插值字段：推一个 {@code 14:32} 过去，它不会自己往下走，
     * 几秒后就变成错的，只能不停重推纠正。而「预计 14:32 结束」描述的是一个确定的事实，
     * 渲染一次就永久成立——除非用户在手机上调了时长。
     *
     * <p>对应关系：
     * <ul>
     *   <li>倒计时 → {@code 预计 14:32 结束}，最后一分钟 → {@code 即将结束}</li>
     *   <li>秒表 → {@code 22:15 起}（正计时没有终点，用起点锚定）</li>
     *   <li>方向未判定 → 保留原始读数，不编造时刻</li>
     * </ul>
     */
    private static String timerSemanticText(ActiveEntry entry) {
        if (entry.countingUp) {
            return entry.countStart > 0 ? clockText(entry.countStart) + " 起" : "计时中";
        }
        long endAt = entry.fluidEndAt;
        if (endAt <= 0) {
            // 首帧还没判出方向（或已暂停）：给原始读数，别假装知道结束时间。
            return entry.lastClockMs > 0 ? timerText(entry.lastClockMs) : "";
        }
        return endAtText(endAt);
    }

    /** 用「固定时刻」表达一个截止时间，替代会走的读数。 */
    private static String endAtText(long endAtMillis) {
        long left = endAtMillis - System.currentTimeMillis();
        if (left <= 0) return "已结束";
        if (left <= ENDING_SOON_MS) return "即将结束";
        return "预计 " + clockText(endAtMillis) + " 结束";
    }

    /** 时刻文本；跨天时补「明天」，避免 03:15 分不清是哪天。 */
    private static String clockText(long millis) {
        Date target = new Date(millis);
        String hhmm = new SimpleDateFormat("HH:mm", Locale.ROOT).format(target);
        java.util.Calendar today = java.util.Calendar.getInstance();
        java.util.Calendar then = java.util.Calendar.getInstance();
        then.setTime(target);
        boolean sameDay = today.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR)
                && today.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR);
        if (sameDay) return hhmm;
        today.add(java.util.Calendar.DAY_OF_YEAR, 1);
        boolean tomorrow = today.get(java.util.Calendar.YEAR) == then.get(java.util.Calendar.YEAR)
                && today.get(java.util.Calendar.DAY_OF_YEAR) == then.get(java.util.Calendar.DAY_OF_YEAR);
        return tomorrow ? "明天 " + hhmm : new SimpleDateFormat("M月d日 HH:mm", Locale.ROOT).format(target);
    }

    private static final class ParsedContent {
        final String title;
        final String body;
        final String capsuleTitle;
        final String capsuleBody;
        final int progress;

        ParsedContent(String title, String body, String capsuleTitle, String capsuleBody, int progress) {
            this.title = title;
            this.body = body;
            this.capsuleTitle = capsuleTitle;
            this.capsuleBody = capsuleBody;
            this.progress = progress;
        }
    }

    private static ParsedContent extractContent(Context host, String source, Bundle original, JSONObject model) {
        String title = "";
        String body = "";
        String capsuleTitle = "";
        String capsuleBody = "";

        JSONObject baseInfo = model.optJSONObject("baseInfo");
        if (baseInfo != null) {
            title = firstNonEmpty(title, baseInfo.optString("title"), baseInfo.optString("extraTitle"));
            body = firstNonEmpty(body, baseInfo.optString("content"), baseInfo.optString("subContent"), baseInfo.optString("subTitle"));
        }

        JSONObject highlightV3 = model.optJSONObject("highlightInfoV3");
        if (highlightV3 != null) {
            title = firstNonEmpty(title, highlightV3.optString("primaryText"));
            body = firstNonEmpty(body, highlightV3.optString("secondaryText"));
        }

        JSONObject highlight = model.optJSONObject("highlightInfo");
        if (highlight != null) {
            title = firstNonEmpty(title, highlight.optString("title"));
            body = firstNonEmpty(body, highlight.optString("content"), highlight.optString("subContent"));
        }

        JSONObject chatInfo = model.optJSONObject("chatInfo");
        if (chatInfo != null) {
            title = firstNonEmpty(title, chatInfo.optString("title"));
            body = firstNonEmpty(body, chatInfo.optString("content"));
        }

        JSONObject hintInfo = model.optJSONObject("hintInfo");
        if (hintInfo != null) {
            title = firstNonEmpty(title, hintInfo.optString("title"));
            body = firstNonEmpty(body, hintInfo.optString("content"));
        }

        JSONObject island = model.optJSONObject("param_island");
        if (island != null) {
            JSONObject big = island.optJSONObject("bigIslandArea");
            if (big != null) {
                JSONObject left = big.optJSONObject("imageTextInfoLeft");
                if (left != null) {
                    JSONObject textInfo = left.optJSONObject("textInfo");
                    if (textInfo != null) {
                        capsuleTitle = firstNonEmpty(capsuleTitle, textInfo.optString("title"));
                        capsuleBody = firstNonEmpty(capsuleBody, textInfo.optString("content"));
                    }
                }
                JSONObject right = big.optJSONObject("imageTextInfoRight");
                if (right != null) {
                    JSONObject textInfo = right.optJSONObject("textInfo");
                    if (textInfo != null) {
                        capsuleBody = firstNonEmpty(capsuleBody, textInfo.optString("title"), textInfo.optString("content"));
                    }
                }
                JSONObject digit = big.optJSONObject("fixedWidthDigitInfo");
                if (digit != null) {
                    String d = clean(digit.optString("digit"));
                    String c = clean(digit.optString("content"));
                    if (!d.isEmpty()) {
                        capsuleTitle = firstNonEmpty(capsuleTitle, c.isEmpty() ? d : (d + " " + c));
                    }
                }
            }
        }

        String stdTitle = clean(original.getCharSequence(Notification.EXTRA_TITLE));
        String stdText = clean(original.getCharSequence(Notification.EXTRA_TEXT));
        String stdBig = clean(original.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String stdSub = clean(original.getCharSequence(Notification.EXTRA_SUB_TEXT));
        String ticker = clean(model.optString("ticker"));
        String aodTitle = clean(model.optString("aodTitle"));

        title = firstNonEmpty(title, stdTitle, aodTitle, appLabel(host, source));
        body = firstNonEmpty(body, stdText, stdBig, stdSub, ticker, capsuleBody);
        capsuleTitle = firstNonEmpty(capsuleTitle, ticker, title);
        capsuleBody = firstNonEmpty(capsuleBody, body);

        int progress = extractProgress(original, model);
        return new ParsedContent(title, body, capsuleTitle, capsuleBody, progress);
    }

    private static boolean isTaobaoTakeout(String source, JSONObject model) {
        // The food-order progress number drives its styled layout, which shows order stages.
        return ("com.taobao.taobao".equals(source) || "me.ele".equals(source))
                && "foodDelivery".equalsIgnoreCase(model.optString("scene"));
    }

    private static int extractProgress(Bundle original, JSONObject model) {
        JSONObject progressInfo = model.optJSONObject("progressInfo");
        if (progressInfo != null && progressInfo.has("progress")) {
            int p = progressInfo.optInt("progress", -1);
            if (p >= 0 && p <= 100) return p;
        }
        JSONObject multiProgress = model.optJSONObject("multiProgressInfo");
        if (multiProgress != null && multiProgress.has("progress")) {
            int p = multiProgress.optInt("progress", -1);
            if (p >= 0 && p <= 100) return p;
        }
        int max = original.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
        int cur = original.getInt(Notification.EXTRA_PROGRESS, -1);
        boolean indet = original.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false);
        if (!indet && max > 0 && cur >= 0) {
            return Math.max(0, Math.min(100, (int) Math.round((cur * 100.0) / max)));
        }
        return -1;
    }

    private static String classify(
            String source,
            String business,
            String title,
            String body,
            boolean media,
            boolean call
    ) {
        String value = business == null ? "" : business.toLowerCase(Locale.ROOT);
        String content = title + " " + body;

        if ("com.sdu.didi.psnger".equals(source)
                || "com.t3go.passenger".equals(source)
                || "cn.caocaokeji.user".equals(source)
                || "com.jingyao.easybike".equals(source)
                || value.contains("taxi") || value.contains("ride") || value.contains("car")) {
            return "TAXI";
        }
        if ("com.sankuai.meituan.takeoutnew".equals(source)
                || "com.sankuai.meituan".equals(source)
                || "me.ele".equals(source)
                || "com.cainiao.wireless".equals(source)
                || "com.sf.activity".equals(source)
                || value.contains("delivery") || value.contains("takeout")
                || value.contains("food") || value.contains("express") || value.contains("logistics")) {
            return "DELIVERY";
        }
        if ("com.MobileTicket".equals(source)
                || value.contains("train") || value.contains("rail")
                || content.contains("检票口") || content.contains("车次") || content.contains("高铁")) {
            return "TRAIN";
        }
        if ("com.umetrip.android.msky.app".equals(source)
                || "com.feeyo.vz.pro.app".equals(source)
                || value.contains("flight") || value.contains("plane")
                || content.contains("登机口") || content.contains("航班")) {
            return "FLIGHT";
        }
        // FIT 5 Pro 实测丢弃 NAVIGATION 卡片（2026-11-30 逐 event 隔离验证），
        // 导航类一律降级为 DELIVERY 文本卡，保证至少能显示。
        if ("com.autonavi.minimap".equals(source)
                || "com.baidu.BaiduMap".equals(source)
                || "com.tencent.map".equals(source)
                || value.contains("navi") || value.contains("map")) {
            return "DELIVERY";
        }
        if (value.contains("queue") || content.contains("排队") || content.contains("取餐") || content.contains("制作中")) {
            return "QUEUE";
        }
        // FIT 5 Pro 实测丢弃 TIMER 卡片（2026-11-30 逐 event 隔离验证），
        // 计时类一律降级为 DELIVERY 文本卡。
        if (value.contains("timer") || value.contains("countdown")
                || content.contains("倒计时") || content.contains("计时")) {
            return "DELIVERY";
        }
        if (value.contains("score") || value.contains("sport")) {
            return "SCORE";
        }
        if (value.contains("rent") || content.contains("充电宝")) {
            return "RENT";
        }
        if (content.contains("配送") || content.contains("闪购") || content.contains("外卖") || content.contains("骑手") || content.contains("快递")) {
            return "DELIVERY";
        }
        if (content.contains("打车") || content.contains("司机") || content.contains("上车点") || content.contains("网约车")) {
            return "TAXI";
        }
        // 无法归类时落到 DELIVERY：这是手表端验证过能渲染的文本卡类型。
        // 返回官方枚举里不存在的 OTHER 会被手表直接丢弃，表现为“已下发但什么都不显示”。
        return "DELIVERY";
    }

    /**
     * ColorOS 流体云卡片内容的提取器。
     *
     * <p>优先按 OPPO 官方的意图共享结构解析（《OPPO 流体云推送指南》的
     * {@code IntelligentIntent}）：{@code primary.title[].text} / {@code primary.content}
     * 是标题与正文，{@code secondaryData.progress} 是进度，{@code entityName} 是垂域类型。
     * 取不到时退回按键名候选表递归收集，兼容 UPK/OML 模板里自定义的变量名。
     */
    private static final class FluidText {
        private static final String[] TITLE_KEYS = {
                "maintitle", "primarytext", "contenttitle", "cardtitle", "bigtitle", "name"};
        private static final String[] BODY_KEYS = {
                "content", "text", "subtitle", "subcontent", "secondarytext", "desc",
                "description", "summary", "maintext", "extratext", "contenttext", "subtext"};
        private static final String[] END_KEYS = {
                "endtime", "expiretime", "endtimestamp", "timerendtime", "countdownendtime",
                "deadline", "finishtime", "targettime", "timerwhen", "enddate"};

        final String title;
        final String body;
        /** 官方垂域类型：TAXI / DELIVERY / PICKUP / MATCH / NAVIGATION / TASK。 */
        final String entity;
        final long endAt;
        final int progress;

        private FluidText(String title, String body, String entity, long endAt, int progress) {
            this.title = title;
            this.body = body;
            this.entity = entity;
            this.endAt = endAt;
            this.progress = progress;
        }

        static FluidText parse(JSONObject card) {
            Collector collector = new Collector();
            for (String field : new String[]{"widget", "extra", "data", "desc"}) {
                String raw = card.optString(field, "");
                if (raw.isEmpty()) continue;
                String trimmed = raw.trim();
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    try {
                        collector.walk(new org.json.JSONTokener(trimmed).nextValue());
                        continue;
                    } catch (Exception ignored) {
                        // 不是合法 JSON，退回逐行 key=value 解析。
                    }
                }
                collector.lines(trimmed);
            }

            String title = "";
            String body = "";
            int progress = -1;
            JSONObject primary = collector.primary;
            if (primary != null) {
                title = clean(primaryTitle(primary));
                body = clean(primary.optString("content", ""));
                if (body.isEmpty()) body = clean(primary.optString("subContent", ""));
            }
            if (title.isEmpty()) title = clean(collector.first(TITLE_KEYS));
            if (body.isEmpty()) body = clean(collector.first(BODY_KEYS));
            if (body.isEmpty() && collector.capsule != null) {
                body = clean(collector.capsule.optString("rightText",
                        collector.capsule.optString("legacyText", "")));
            }
            if (collector.secondary != null) {
                String type = collector.secondary.optString("type", "");
                int value = collector.secondary.optInt("progress", -1);
                if (value >= 0 && value <= 100
                        && (type.isEmpty() || "PROGRESS".equalsIgnoreCase(type))) {
                    progress = value;
                }
            }
            if (progress < 0) progress = collector.progress();
            if (title.isEmpty() && body.isEmpty()) return null;
            if (title.isEmpty()) title = body;
            if (body.equals(title)) body = "";
            return new FluidText(title, body,
                    collector.first(new String[]{"entityname"}),
                    collector.time(END_KEYS), progress);
        }

        /** {@code primary.title} 是数组（元素形如 {@code {"text":...,"color":...}}），不能当字符串取。 */
        private static String primaryTitle(JSONObject primary) {
            Object raw = primary.opt("title");
            if (raw instanceof org.json.JSONArray) {
                org.json.JSONArray array = (org.json.JSONArray) raw;
                for (int i = 0; i < array.length(); i++) {
                    Object item = array.opt(i);
                    if (item instanceof JSONObject) {
                        String text = ((JSONObject) item).optString("text", "");
                        if (!text.isEmpty()) return text;
                    } else if (item != null) {
                        String text = String.valueOf(item);
                        if (!text.isEmpty()) return text;
                    }
                }
            } else if (raw != null) {
                return String.valueOf(raw);
            }
            return "";
        }

        private static final class Collector {
            private final Map<String, Object> values = new LinkedHashMap<>();
            JSONObject primary;
            JSONObject capsule;
            JSONObject secondary;

            void put(String key, Object value) {
                if (key == null || value == null) return;
                values.putIfAbsent(key.toLowerCase(Locale.ROOT), value);
            }

            void walk(Object node) {
                if (node instanceof JSONObject) {
                    JSONObject object = (JSONObject) node;
                    java.util.Iterator<String> keys = object.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        Object value = object.opt(key);
                        if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                            put(key, value);
                        } else if (value instanceof JSONObject) {
                            note(key, (JSONObject) value);
                            walk(value);
                        } else if (value != null) {
                            walk(value);
                        }
                    }
                } else if (node instanceof org.json.JSONArray) {
                    org.json.JSONArray array = (org.json.JSONArray) node;
                    for (int i = 0; i < array.length(); i++) walk(array.opt(i));
                }
            }

            private void note(String key, JSONObject value) {
                switch (key.toLowerCase(Locale.ROOT)) {
                    case "primary":
                        if (primary == null) primary = value;
                        break;
                    case "capsule":
                        if (capsule == null) capsule = value;
                        break;
                    case "secondarydata":
                        if (secondary == null) secondary = value;
                        break;
                    default:
                        break;
                }
            }

            void lines(String text) {
                for (String line : text.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            }

            String first(String[] keys) {
                for (String key : keys) {
                    Object value = values.get(key);
                    if (value == null) continue;
                    String text = String.valueOf(value).trim();
                    if (!text.isEmpty() && !"null".equalsIgnoreCase(text)) return text;
                }
                return "";
            }

            long time(String[] keys) {
                for (String key : keys) {
                    Object value = values.get(key);
                    if (value == null) continue;
                    long raw;
                    try {
                        raw = Long.parseLong(String.valueOf(value).trim());
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                    if (raw > 1_000_000_000_000L) return raw;
                    if (raw > 1_000_000_000L) return raw * 1000L;
                }
                return 0L;
            }

            int progress() {
                String text = first(new String[]{"progress", "percent", "percentage"});
                if (text.isEmpty()) return -1;
                try {
                    double value = Double.parseDouble(text.replace("%", "").trim());
                    if (value > 0 && value <= 1) value *= 100;
                    int percent = (int) Math.round(value);
                    return percent >= 0 && percent <= 100 ? percent : -1;
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
    }

    /**
     * OPPO 官方垂域类型 → 华为实况窗事件枚举。
     *
     * <p>{@code entityName} 是《OPPO 流体云推送指南》定义的六种场景，比按包名猜准得多；
     * 华为的事件枚举见 Live View Kit《实况窗支持对接的场景》（TAXI / DELIVERY / FLIGHT /
     * TRAIN / QUEUE / PICK_UP / SCORE / RENT / TIMER / NAVIGATION / ...）。
     * 两者能一一对上的直接透传，{@code TASK} 无对应垂域，落到已验证能渲染的文本卡。
     * 未知类型返回 null，交给包名与内容兜底。
     */
    private static String eventForEntity(String entity) {
        if (entity == null || entity.isEmpty()) return null;
        switch (entity.toUpperCase(Locale.ROOT)) {
            case "TAXI":
                return "TAXI";
            case "DELIVERY":
                return "DELIVERY";
            case "PICKUP":
                return "PICK_UP";
            case "NAVIGATION":
                return "NAVIGATION";
            case "MATCH":
                return "SCORE";
            case "TASK":
                return "DELIVERY";
            default:
                return null;
        }
    }

    private static String firstNonEmpty(String... candidates) {        for (String c : candidates) {
            String cleaned = clean(c);
            if (!cleaned.isEmpty()) return cleaned;
        }
        return "";
    }

    private static String appLabel(Context context, String source) {
        PackageManager pm = context.getPackageManager();
        try {
            return clean(pm.getApplicationLabel(pm.getApplicationInfo(source, 0)));
        } catch (PackageManager.NameNotFoundException ignored) {
            return source;
        }
    }

    private static String clean(CharSequence text) {
        if (text == null) return "";
        String raw = text.toString();
        if (INLINE_FORMAT.matcher(raw).find()) {
            raw = Html.fromHtml(raw, Html.FROM_HTML_MODE_COMPACT).toString();
        }
        String plain = raw.replace('\n', ' ').replace('\r', ' ').replace('\ufffc', ' ').trim();
        if (plain.isEmpty() || "null".equalsIgnoreCase(plain)) return "";
        return clip(plain, 120);
    }

    private static String clip(String text, int maxLen) {
        if (text == null) return "";
        if (text.length() <= maxLen) return text;
        int end = Character.isHighSurrogate(text.charAt(maxLen - 1)) ? maxLen - 1 : maxLen;
        return text.substring(0, end);
    }
}
