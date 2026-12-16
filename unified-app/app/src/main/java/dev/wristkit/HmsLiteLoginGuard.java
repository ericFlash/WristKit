package dev.wristkit;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;

/**
 * LSPatch 重签名场景下的华为账号登录修复层（强制切换至宿主内置的 HMS Lite / OAuth2 网页登录）。
 *
 * <p>背景：重签名后的 {@code com.huawei.health} 走 HMS Core（{@code com.huawei.hwid}）AIDL 登录时，
 * HMS Core 会在独立进程中校验调用方 APK 的证书指纹并向服务器比对，必然返回 {@code 6003}。
 *
 * <p>宿主内置了一套面向无 HMS Core 设备的官方回退登录链路（HMS Lite SDK / {@code ThirdPartyLoginManager}），
 * 通过 WebView OAuth2（{@code oauth2/v3/authorize} + {@code hms://redirect_url}）直接向华为运动健康后端
 * 换取 AccessToken（{@code /commonAbility/userAccessToken/obtain}），完全不经过 {@code com.huawei.hwid} 进程。
 *
 * <p>总开关为 {@code health.compact.a.CommonUtil#ab(Context)}（反编译日志名 {@code isHmsLiteEnable}）：
 * <ul>
 *   <li>非 EMUI 设备上，只要 {@code SharedPreferences("hmslite").getBoolean("use-status", false)} 为 {@code true}，
 *       该方法即原生返回 {@code true}；</li>
 *   <li>对于已验证宿主版本（{@code 1700010330}），同步 hook {@code CommonUtil#ab(Context)} 恒返回 {@code true}，
 *       确保 EMUI 等环境也稳定走 HMS Lite 链路。</li>
 * </ul>
 *
 * <p>本修复仅在检测到 LSPatch / NPatch 重打包宿主时生效；LSPosed + 官方原版 APK 场景完全不介入，
 * 保留原有 HMS Core 无感登录能力。
 */
final class HmsLiteLoginGuard {
    private static final String COMMON_UTIL_CLASS = "health.compact.a.CommonUtil";
    private static final String IS_HMS_LITE_METHOD_1700010330 = "ab";
    private static final String HMS_LITE_PREFS = "hmslite";
    private static final String HMS_LITE_KEY = "use-status";

    private static volatile boolean installed;

    private HmsLiteLoginGuard() {}

    static synchronized void install(XposedInterface framework, Application app,
                                     ClassLoader loader, long hostVersion) {
        if (installed) return;
        installed = true;

        if (!isPatchedHost(app)) {
            Log.i(DetailTrimModule.TAG, "official host detected, skipping HmsLiteLoginGuard");
            return;
        }

        boolean spEnabled = enableHmsLitePreference(app);
        boolean hooked = hookIsHmsLiteEnable(framework, loader, hostVersion);
        DiagLogger.logAndRecord("HMS Lite 登录回退已启用（sp=" + spEnabled + ", hook=" + hooked + "）");
    }

    private static boolean isPatchedHost(Application app) {
        String resourcePath = null;
        String sourceDir = null;
        try {
            resourcePath = app.getPackageResourcePath();
        } catch (Throwable ignored) {
        }
        try {
            if (app.getApplicationInfo() != null) {
                sourceDir = app.getApplicationInfo().sourceDir;
            }
        } catch (Throwable ignored) {
        }
        return containsPatchMarker(resourcePath) || containsPatchMarker(sourceDir);
    }

    private static boolean containsPatchMarker(String path) {
        if (path == null) return false;
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("lspatch") || lower.contains("npatch");
    }

    private static boolean enableHmsLitePreference(Application app) {
        try {
            SharedPreferences sp = app.getSharedPreferences(HMS_LITE_PREFS, Context.MODE_PRIVATE);
            if (!sp.getBoolean(HMS_LITE_KEY, false)) {
                sp.edit().putBoolean(HMS_LITE_KEY, true).apply();
            }
            Log.i(DetailTrimModule.TAG, "hmslite use-status preference enabled");
            return true;
        } catch (Throwable t) {
            DiagLogger.warn("写入 hmslite 偏好失败", t);
            return false;
        }
    }

    private static boolean hookIsHmsLiteEnable(XposedInterface framework, ClassLoader loader,
                                               long hostVersion) {
        // 不再按版本号提前放弃：11.300 上 CommonUtil 的方法名/签名可能没变，只是版本号不同，
        // 提前 return 会把唯一能救登录的 hook 白扔掉。改为「尽力挂、挂不上再记录」。
        if (hostVersion != DetailTrimModule.VERIFIED_HOST_VERSION) {
            DiagLogger.logAndRecord("宿主版本 " + hostVersion
                    + " 非已验证版本，尝试兼容挂载 HMS Lite 开关");
        }
        try {
            Class<?> commonUtil = Class.forName(COMMON_UTIL_CLASS, false, loader);
            Method target = null;
            try {
                target = commonUtil.getDeclaredMethod(IS_HMS_LITE_METHOD_1700010330, Context.class);
            } catch (NoSuchMethodException notFound) {
                // 方法名混淆不稳定：退化为「任意静态 boolean 且首参 Context 的方法」。
                for (Method candidate : commonUtil.getDeclaredMethods()) {
                    if (!Modifier.isStatic(candidate.getModifiers())) continue;
                    if (candidate.getReturnType() != boolean.class
                            && candidate.getReturnType() != Boolean.class) continue;
                    Class<?>[] params = candidate.getParameterTypes();
                    if (params.length == 1 && params[0] == Context.class) {
                        target = candidate;
                        break;
                    }
                }
            }
            if (target == null) {
                DiagLogger.warn("CommonUtil 未找到 HMS Lite 开关方法，跳过 hook", null);
                return false;
            }
            framework.hook(target)
                    .setId("healthdetails:login:hmslite")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> Boolean.TRUE);
            Log.i(DetailTrimModule.TAG, "hmslite switch hooked: CommonUtil." + target.getName());
            return true;
        } catch (Throwable t) {
            DiagLogger.warn("CommonUtil 开关挂载失败", t);
            return false;
        }
    }
}
