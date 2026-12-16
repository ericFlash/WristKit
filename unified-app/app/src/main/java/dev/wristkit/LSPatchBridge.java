package dev.wristkit;

import android.app.AppComponentFactory;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileNotFoundException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * Dual-engine compatibility bridge allowing the module to run seamlessly inside
 * LSPatch (Integrated / Local non-root APK patching) as well as legacy Xposed API 82-93.
 */
public final class LSPatchBridge implements IXposedHookZygoteInit, IXposedHookLoadPackage {
    private static volatile String modulePath = "";

    @Override
    public void initZygote(StartupParam startupParam) {
        if (startupParam != null && startupParam.modulePath != null) {
            modulePath = startupParam.modulePath;
        }
    }

    /**
     * 内置补丁（NPatch / LSPatch）不需要 LSPosed 的「作用域勾选」，模块被注入宿主
     * <em>所有</em>进程。所以这里不能像早期版本那样只放行主进程——否则
     * {@code com.huawei.health:DaemonService}（通知监听、实况窗下发）与
     * {@code :PhoneService}（勿扰/闹钟联动）永远不会被挂载，内置版就只能做界面精简。
     */
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) return;
        DiagLogger.info("bridge enter pkg=" + lpparam.packageName + " proc=" + lpparam.processName);
        if (!DetailTrimModule.HOST.equals(lpparam.packageName)) return;
        String proc = lpparam.processName != null ? lpparam.processName : lpparam.packageName;
        // 隔离进程（app_zygote 派生的 webview/sandbox 等）没有 Application，跳过。
        if (isIsolatedProcess()) return;

        try {
            DiagLogger.markFramework("Legacy XposedBridge embedded" + patchFrameworkSuffix());
            // 崩溃处理器要尽早挂：宿主启动即崩时，最先崩的往往就是下面这段分发本身。
            DiagLogger.installCrashHandler();
            // 逃生开关：用户在 Android/media/<宿主>/wristkit/ 下建一个 disable 文件，
            // 模块就完全不接管宿主。内置版把宿主弄到开不了机时，这是唯一不需要
            // root、也不需要重装包的自救手段。
            if (DiagLogger.isModuleDisabled()) {
                DiagLogger.info("module disabled by escape file, skipping " + proc);
                return;
            }
            LegacyXposedAdapter adapter = new LegacyXposedAdapter(modulePath, lpparam.appInfo);
            LinkageDiagnostics.install(adapter, proc);
            EmbeddedParam param = new EmbeddedParam(lpparam, proc);

            if (DetailTrimModule.HOST.equals(proc)) {
                DetailTrimModule trimModule = new DetailTrimModule();
                trimModule.attachFramework(adapter, () -> {});
                trimModule.onModuleLoaded(new EmbeddedProcess(proc));
                trimModule.onPackageReady(param);
                DiagLogger.info("bridge trim engine dispatched for " + proc);
                Log.i(DetailTrimModule.TAG,
                        "LSPatch embedded trim engine dispatched for " + proc);
            }
            installLinkageBridges(adapter, param, proc);
            DiagLogger.info("bridge done for " + proc);
        } catch (Throwable t) {
            DiagLogger.warn("LSPatch bridge init failed", t);
            Log.e(DetailTrimModule.TAG, "LSPatch bridge init failed", t);
        }
    }

    /**
     * 按宿主进程名分发手表联动桥。进程名与 LSPosed 路径下
     * {@code UnifiedModule.onPackageReady} 的判定保持一致，只是不再依赖作用域勾选。
     */
    private static void installLinkageBridges(XposedInterface framework,
                                              XposedModuleInterface.PackageReadyParam param,
                                              String proc) {
        final String daemon = DetailTrimModule.HOST + ":DaemonService";
        final String phone = DetailTrimModule.HOST + ":PhoneService";
        if (daemon.equals(proc)) {
            try {
                dev.wristkit.wristlive.WristLiveBridge live =
                        new dev.wristkit.wristlive.WristLiveBridge();
                live.attachFramework(framework, () -> {});
                live.onModuleLoaded(new EmbeddedProcess(proc));
                live.onPackageReady(param);
                Log.i(DetailTrimModule.TAG, "LSPatch embedded live bridge dispatched for " + proc);
            } catch (Throwable error) {
                LinkageDiagnostics.failure("LIVE_HOOK_FAILED", error);
                Log.w(DetailTrimModule.TAG, "Live bridge unavailable in " + proc, error);
            }
        }
        boolean hostOrPhone = DetailTrimModule.HOST.equals(proc) || phone.equals(proc);
        if (hostOrPhone && PlatformProfile.supportsDndLinkage()) {
            try {
                dev.wristkit.wristlive.DndSyncBridge dnd =
                        new dev.wristkit.wristlive.DndSyncBridge();
                dnd.attachFramework(framework, () -> {});
                dnd.onModuleLoaded(new EmbeddedProcess(proc));
                dnd.onPackageReady(param);
                Log.i(DetailTrimModule.TAG, "LSPatch embedded dnd bridge dispatched for " + proc);
            } catch (Throwable error) {
                LinkageDiagnostics.failure("DND_HOOK_FAILED", error);
                Log.w(DetailTrimModule.TAG, "DND bridge unavailable in " + proc, error);
            }
        }
    }

    /** 与 LSPatch 的 {@code LSPApplication#isIsolated} 同判据：uid 落在 90000+ 段。 */
    private static boolean isIsolatedProcess() {
        return (android.os.Process.myUid() % 100000) >= 90000;
    }

    /**
     * 补丁框架名只用于诊断展示——判「是否内置」用的是
     * {@link DetailTrimModule#isEmbeddedPatchFramework(String)}，不依赖这里。
     * 内置模式下宿主的 APK 已被解包到框架私有目录，路径里带框架痕迹。
     */
    private static String patchFrameworkSuffix() {
        String path = null;
        try {
            // ActivityThread 是隐藏 API，编译期不可见，只能反射（同 WristLiveBridge#registerFluidReceiver）。
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app instanceof android.app.Application) {
                path = ((android.app.Application) app).getPackageResourcePath();
            }
        } catch (Throwable ignored) {
        }
        if (path == null) return "";
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("npatch")) return " (NPatch)";
        if (lower.contains("lspatch")) return " (LSPatch)";
        return "";
    }

    private static final class EmbeddedParam
            implements XposedModuleInterface.PackageReadyParam {
        private final XC_LoadPackage.LoadPackageParam source;
        private final String process;

        EmbeddedParam(XC_LoadPackage.LoadPackageParam source, String process) {
            this.source = source;
            this.process = process;
        }

        @Override public ClassLoader getClassLoader() { return source.classLoader; }
        @Override public AppComponentFactory getAppComponentFactory() { return null; }
        @Override public String getPackageName() { return source.packageName; }
        @Override public ApplicationInfo getApplicationInfo() { return source.appInfo; }
        @Override public boolean isFirstPackage() { return true; }
        @Override public ClassLoader getDefaultClassLoader() { return source.classLoader; }

        @Override
        public String toString() {
            return "EmbeddedParam{" + source.packageName + "/" + process + "}";
        }
    }

    private static final class EmbeddedProcess
            implements XposedModuleInterface.ModuleLoadedParam {
        private final String process;

        EmbeddedProcess(String process) {
            this.process = process;
        }

        @Override public boolean isSystemServer() { return false; }
        @Override public String getProcessName() { return process; }
    }

    private static final class LegacyXposedAdapter implements XposedInterface {
        private final ApplicationInfo moduleAppInfo;

        LegacyXposedAdapter(String path, ApplicationInfo fallbackInfo) {
            ApplicationInfo info = new ApplicationInfo();
            if (fallbackInfo != null) {
                info.nativeLibraryDir = fallbackInfo.nativeLibraryDir;
            }
            info.sourceDir = path != null ? path : "";
            info.publicSourceDir = info.sourceDir;
            this.moduleAppInfo = info;
        }

        @Override public String getFrameworkName() { return "LSPatchBridge"; }
        @Override public String getFrameworkVersion() { return "1.0"; }
        @Override public long getFrameworkVersionCode() { return 100L; }
        @Override public long getFrameworkProperties() { return 0L; }

        @Override
        public HookBuilder hook(Executable origin) {
            return new LegacyHookBuilder(origin);
        }

        @Override
        public HookBuilder hookClassInitializer(Class<?> origin) {
            throw new UnsupportedOperationException("hookClassInitializer unsupported");
        }

        @Override
        public boolean deoptimize(Executable method) {
            return false;
        }

        @Override
        public Invoker<?, Method> getInvoker(Method method) {
            throw new UnsupportedOperationException("getInvoker unsupported");
        }

        @Override
        public <T> CtorInvoker<T> getInvoker(Constructor<T> constructor) {
            throw new UnsupportedOperationException("getInvoker unsupported");
        }

        @Override
        public void log(int priority, String tag, String msg) {
            Log.println(priority, tag != null ? tag : DetailTrimModule.TAG, msg);
        }

        @Override
        public void log(int priority, String tag, String msg, Throwable tr) {
            Log.println(priority, tag != null ? tag : DetailTrimModule.TAG,
                    msg + "\n" + Log.getStackTraceString(tr));
        }

        @Override
        public ApplicationInfo getModuleApplicationInfo() {
            return moduleAppInfo;
        }

        @Override
        public SharedPreferences getRemotePreferences(String group) {
            throw new UnsupportedOperationException("RemotePreferences unused");
        }

        @Override
        public String[] listRemoteFiles() {
            return new String[0];
        }

        @Override
        public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
            throw new FileNotFoundException(name);
        }
    }

    private static final class LegacyHookBuilder implements XposedInterface.HookBuilder {
        private final Executable executable;
        private int priority = XC_MethodHook.PRIORITY_DEFAULT;
        private XposedInterface.ExceptionMode exceptionMode = XposedInterface.ExceptionMode.DEFAULT;
        private String id = "";

        LegacyHookBuilder(Executable executable) {
            this.executable = executable;
        }

        @Override
        public XposedInterface.HookBuilder setPriority(int priority) {
            this.priority = priority;
            return this;
        }

        @Override
        public XposedInterface.HookBuilder setExceptionMode(XposedInterface.ExceptionMode mode) {
            if (mode != null) this.exceptionMode = mode;
            return this;
        }

        @Override
        public XposedInterface.HookBuilder setId(String id) {
            if (id != null) this.id = id;
            return this;
        }

        @Override
        public XposedInterface.HookHandle intercept(XposedInterface.Hooker hooker) {
            final Holder holder = new Holder(hooker);
            final XC_MethodHook.Unhook unhook = XposedBridge.hookMethod(executable, new XC_MethodReplacement(priority) {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
                    LegacyChain chain = new LegacyChain(executable, param);
                    try {
                        return holder.current.intercept(chain);
                    } catch (Throwable t) {
                        DiagLogger.warn("Protective fallback in " + executable, t);
                        if (exceptionMode == XposedInterface.ExceptionMode.PROTECTIVE && !chain.proceeded) {
                            Log.w(DetailTrimModule.TAG, "Protective fallback in hook " + executable, t);
                            return chain.proceed();
                        }
                        throw t;
                    }
                }
            });
            return new XposedInterface.HookHandle() {
                @Override public Executable getExecutable() { return executable; }
                @Override public void unhook() { if (unhook != null) unhook.unhook(); }
                @Override public String getId() { return id; }
                @Override
                public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker next) {
                    holder.current = next;
                    return this;
                }
            };
        }

        private static final class Holder {
            volatile XposedInterface.Hooker current;
            Holder(XposedInterface.Hooker initial) { this.current = initial; }
        }
    }

    private static final class LegacyChain implements XposedInterface.Chain {
        private final Executable executable;
        private final XC_MethodHook.MethodHookParam param;
        private final Object[] safeArgs;
        boolean proceeded;

        LegacyChain(Executable executable, XC_MethodHook.MethodHookParam param) {
            this.executable = executable;
            this.param = param;
            this.safeArgs = param.args != null ? param.args : new Object[0];
        }

        @Override public Executable getExecutable() { return executable; }
        @Override public Object getThisObject() { return param.thisObject; }

        @Override
        public List<Object> getArgs() {
            return Collections.unmodifiableList(Arrays.asList(safeArgs));
        }

        @Override
        public Object getArg(int index) {
            return safeArgs[index];
        }

        @Override
        public Object proceed() throws Throwable {
            return proceedWith(param.thisObject, safeArgs);
        }

        @Override
        public Object proceed(Object[] args) throws Throwable {
            return proceedWith(param.thisObject, args);
        }

        @Override
        public Object proceedWith(Object thisObject) throws Throwable {
            return proceedWith(thisObject, safeArgs);
        }

        @Override
        public Object proceedWith(Object thisObject, Object[] args) throws Throwable {
            proceeded = true;
            try {
                return XposedBridge.invokeOriginalMethod(param.method, thisObject, args);
            } catch (InvocationTargetException ite) {
                Throwable cause = ite.getTargetException();
                throw cause != null ? cause : ite;
            }
        }
    }
}
