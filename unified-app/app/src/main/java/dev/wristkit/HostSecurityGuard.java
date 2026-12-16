package dev.wristkit;

import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * LSPatch 内置打包（重签名）场景下的“自毁校验”修复层。
 *
 * <p>背景：华为运动健康在 {@code com.huawei.hwcommonmodel.security.SecurityChecker#b()Z}
 * 中对自身安装包做完整性与签名校验。该方法返回 {@code true} 表示“当前 App 不可信”，
 * 共有 4 处调用点，全部为同一模式：
 * <pre>
 *   if (SecurityChecker.b()) { ReleaseLogUtil.c(TAG, "App is error"); System.exit(0); }
 * </pre>
 * 调用点分别位于：
 * <ul>
 *   <li>{@code com.huawei.health.interactor.MainInteractors#a()V}（登录主交互，启动即触发）</li>
 *   <li>{@code com.huawei.ui.homehealth.device.DeviceFragment#c()V}</li>
 *   <li>{@code com.huawei.ui.homehealth.device.NewDeviceFragment#d()V}</li>
 *   <li>{@code com.huawei.ui.main.stories.userprofile.activity.PersonalCenterFragment#e()V}</li>
 * </ul>
 *
 * <p>校验逻辑（classes10.dex 反编译还原）：
 * <pre>
 *   if (!pathLooksInstalled(getPackageResourcePath())) { log("apkPath is error"); return true; }
 *   String sig = signatureOf(sourceDir);
 *   if (sig == null || !sig.startsWith("B92825C2BD") || !sig.endsWith("F4D3F00F05")) {
 *       log("wrong App: java"); return true;
 *   }
 *   ...
 * </pre>
 * LSPatch 内置模式下宿主 APK 被重打包并解压到
 * {@code /data/user/0/com.huawei.health/cache/lspatch/origin/*.apk} 运行，
 * 因此 {@code getPackageResourcePath()} 一定不是 {@code /data/app/...}，
 * 校验必然判为异常 → {@code System.exit(0)}，表现为“打开即闪退”。
 *
 * <p>修复策略（不修改宿主 dex、不落盘、零权限）：
 * <ol>
 *   <li>把 {@code SecurityChecker} 上所有「无参 + 返回 boolean + public static」的判定方法
 *       统一替换为 {@code false}（= 未发现异常），从而让 4 处自毁分支永不进入。</li>
 *   <li>作为兜底，拦截 {@code System.exit} / {@code Runtime.exit} / {@code Runtime.halt} /
 *       {@code Process.killProcess}，仅当调用栈中出现上述 4 个自毁类时才吞掉调用，
 *       其余正常退出流程（用户主动退出、系统回收）不受影响。</li>
 * </ol>
 *
 * <p>注意：本修复只解决“自毁闪退”。华为账号登录失败是另一条链路
 * （HMS Core 在独立进程中用服务器登记证书指纹校验调用方签名，重签名后必然 6003），
 * 详见 docs/技术文档.md 的「签名与登录」章节。
 */
final class HostSecurityGuard {
    private static final String CHECKER_CLASS =
            "com.huawei.hwcommonmodel.security.SecurityChecker";

    /** 触发 System.exit(0) 的自毁调用点，用于兜底拦截时做调用栈判别。 */
    private static final Set<String> TAMPER_CALLERS = new LinkedHashSet<>();

    static {
        TAMPER_CALLERS.add("com.huawei.health.interactor.MainInteractors");
        TAMPER_CALLERS.add("com.huawei.ui.homehealth.device.DeviceFragment");
        TAMPER_CALLERS.add("com.huawei.ui.homehealth.device.NewDeviceFragment");
        TAMPER_CALLERS.add(
                "com.huawei.ui.main.stories.userprofile.activity.PersonalCenterFragment");
        TAMPER_CALLERS.add(CHECKER_CLASS);
    }

    private static volatile boolean installed;

    private HostSecurityGuard() {}

    static synchronized void install(XposedInterface framework, ClassLoader loader) {
        if (installed) return;
        installed = true;
        dumpEnvironment();
        hookVerdicts(framework, loader);
        hookProcessExit(framework);
    }

    /**
     * 落盘一份「当前宿主长什么样」，用于跨版本定位自毁点。
     *
     * <p>宿主每次升级都可能换类名、换判据、换退出方式，没有这份快照就只能靠猜。
     * 只记录类名/方法名/路径/签名摘要，不含任何用户数据。
     */
    private static void dumpEnvironment() {
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app instanceof android.app.Application) {
                android.app.Application application = (android.app.Application) app;
                DiagLogger.info("宿主路径：" + application.getPackageResourcePath());
                try {
                    DiagLogger.info("宿主 sourceDir：" + application.getApplicationInfo().sourceDir);
                } catch (Throwable ignored) {
                }
                try {
                    android.content.pm.PackageInfo info = application.getPackageManager()
                            .getPackageInfo(DetailTrimModule.HOST, 0);
                    DiagLogger.info("宿主版本：" + info.versionName + " (" + info.getLongVersionCode() + ")");
                    // 只要签名摘要前 8 位，够比对是不是官方包，不构成敏感信息。
                    android.content.pm.Signature[] sigs = info.signatures;
                    if (sigs != null && sigs.length > 0) {
                        String hash = hex(sigs[0].toByteArray());
                        DiagLogger.info("宿主签名摘要：" + (hash.length() > 16 ? hash.substring(0, 16) : hash));
                    }
                } catch (Throwable error) {
                    DiagLogger.warn("宿主版本/签名读取失败", error);
                }
            }
        } catch (Throwable error) {
            DiagLogger.warn("宿主环境快照失败", error);
        }
    }

    private static String hex(byte[] data) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
            return sb.toString().toUpperCase(java.util.Locale.ROOT);
        } catch (Throwable error) {
            return "";
        }
    }

    /**
     * 将 {@code SecurityChecker} 的布尔判定方法全部替换为 false。
     * 用签名（无参 / boolean / static）而非固定方法名定位，避免混淆名跨版本漂移。
     */
    private static void hookVerdicts(XposedInterface framework, ClassLoader loader) {
        Class<?> checker;
        try {
            checker = Class.forName(CHECKER_CLASS, false, loader);
        } catch (Throwable t) {
            DiagLogger.warn("SecurityChecker 不存在，跳过自毁校验修复", t);
            return;
        }
        int forced = 0;
        int observed = 0;
        for (Method method : checker.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            Class<?> returnType = method.getReturnType();
            if (returnType != boolean.class && returnType != Boolean.class) continue;
            try {
                if (method.getParameterCount() == 0) {
                    // 10.330 上验证过的形态：无参判定，true = 当前包不可信 → 恒 false。
                    framework.hook(method)
                            .setId("healthdetails:security:verdict")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> Boolean.FALSE);
                    forced++;
                } else if (method.getParameterCount() <= 3) {
                    // 带参判定**不改返回值，只记录**。语义极性未知：`b()` 是 true=异常，
                    // 但同族里也有 `isXxxValid()` 这种 true=正常的。一律灌 false 反而可能
                    // 把宿主推向自毁分支——宁可先拿到证据，再决定改哪个。
                    framework.hook(method)
                            .setId("healthdetails:security:observe")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object verdict = chain.proceed();
                                DiagLogger.info("判定观测：" + method.getName()
                                        + " -> " + verdict);
                                return verdict;
                            });
                    observed++;
                }
            } catch (Throwable t) {
                DiagLogger.warn("判定方法挂载失败: " + method.getName(), t);
            }
        }
        DiagLogger.logAndRecord("SecurityChecker 自毁判定已接管（强制 " + forced
                + " 个 / 观测 " + observed + " 个）");
    }

    /** 兜底：仅拦截自毁路径上的进程退出调用。 */
    private static void hookProcessExit(XposedInterface framework) {
        hookExit(framework, System.class, "exit", int.class);
        hookExit(framework, Runtime.class, "exit", int.class);
        hookExit(framework, Runtime.class, "halt", int.class);
        hookExit(framework, android.os.Process.class, "killProcess", int.class);
    }

    private static void hookExit(XposedInterface framework, Class<?> owner, String name,
                                 Class<?>... params) {
        try {
            Method target = owner.getDeclaredMethod(name, params);
            framework.hook(target)
                    .setId("healthdetails:security:exit:" + owner.getSimpleName() + "." + name)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        String caller = describeCaller();
                        boolean tamper = invokedByTamperCheck();
                        // 无论吞不吞，都把「谁在退出进程」记进日志——内置版启动即崩时，
                        // 这条记录就是唯一能定位自毁点的线索。
                        DiagLogger.info("进程退出调用：" + owner.getSimpleName() + "." + name
                                + "(" + chain.getArg(0) + ") by " + caller
                                + (tamper ? " [已拦截]" : ""));
                        if (!tamper) return chain.proceed();
                        if (++interceptedExits == 1) {
                            DiagLogger.logAndRecord("已拦截自毁式退出：" + owner.getSimpleName()
                                    + "." + name + "(" + chain.getArg(0) + ") by " + caller);
                        }
                        return null;
                    });
        } catch (Throwable t) {
            DiagLogger.warn("退出拦截挂载失败: " + owner.getSimpleName() + "." + name, t);
        }
    }

    private static volatile int interceptedExits;

    /** 调用退出的第一处宿主代码帧（跳过 hook 自身与系统类）。 */
    private static String describeCaller() {
        StackTraceElement[] stack = new Throwable().getStackTrace();
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int i = 2; i < stack.length && shown < 6; i++) {
            String className = stack[i].getClassName();
            if (className.startsWith("dev.wristkit.")
                    || className.startsWith("de.robv.android.xposed.")
                    || className.startsWith("io.github.libxposed.")
                    || className.startsWith("top.nkbe.")
                    || className.startsWith("org.lsposed.")) {
                continue;
            }
            if (shown > 0) sb.append(" <- ");
            sb.append(className).append('#').append(stack[i].getMethodName());
            shown++;
        }
        return sb.length() == 0 ? "(unknown)" : sb.toString();
    }

    /** 当前调用栈是否来自自毁校验（登录主交互 / 设备页 / 我的页 / 任一安全校验类）。 */
    private static boolean invokedByTamperCheck() {
        StackTraceElement[] stack = new Throwable().getStackTrace();
        int limit = Math.min(stack.length, 24);
        for (int i = 1; i < limit; i++) {
            String className = stack[i].getClassName();
            if (TAMPER_CALLERS.contains(className)) return true;
            if (looksLikeIntegrityGuard(className)) return true;
        }
        return false;
    }

    /**
     * 版本兜底：宿主每次升级都可能把自毁逻辑换类名 / 换调用点
     * （17.0.10.330 上是 {@code MainInteractors}，17.0.11.300 上已不在这些类里）。
     * 只按「类名里带安全/校验语义」放行拦截，不扩大成「拦截一切 com.huawei.* 退出」，
     * 避免把用户主动退出也吞掉。
     */
    private static boolean looksLikeIntegrityGuard(String className) {
        if (className == null || !className.startsWith("com.huawei.")) return false;
        String lower = className.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("security") || lower.contains("seccheck")
                || lower.contains("tamper") || lower.contains("integrity")
                || lower.contains("signature") || lower.contains("sigcheck")
                || lower.contains("certcheck") || lower.contains("appcheck");
    }
}
