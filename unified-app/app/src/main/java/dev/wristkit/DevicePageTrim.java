package dev.wristkit;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * Pure native 0ms Device tab trimming + VMall preload suppression +
 * HMS silent auth black status/nav bar elimination (cross-version & cross-OS safe).
 */
final class DevicePageTrim {
    private static final String HOME = "com.huawei.ui.homehealth.";

    private static final Map<String, String> DELEGATE_SWITCHES = new HashMap<>();
    private static final Map<String, String> LEGACY_ID_SWITCHES = new HashMap<>();
    private static final Map<String, String> ARKUI_CHILD_MARKERS = new HashMap<>();
    private static final Map<String, String> TIP_TITLES = new HashMap<>();

    static {
        // Verified O(1) delegate names on host 17.0.10.330
        DELEGATE_SWITCHES.put("tjm", "hide.device.primary_card");
        DELEGATE_SWITCHES.put("tkc", "hide.device.device_list");
        DELEGATE_SWITCHES.put("tkn", "hide.device.tips");
        DELEGATE_SWITCHES.put("tjj", "hide.device.my_watch");
        DELEGATE_SWITCHES.put("tkl", "hide.device.my_watch");
        DELEGATE_SWITCHES.put("tky", "hide.device.watch_faces");
        DELEGATE_SWITCHES.put("tke", "hide.device.functions");
        DELEGATE_SWITCHES.put("tkz", "hide.device.functions");
        DELEGATE_SWITCHES.put("tjg", "hide.device.functions");
        DELEGATE_SWITCHES.put("tkd", "hide.device.features");

        // Unobfuscated resource ID markers for ArkuiDeviceFragment delegates across versions
        ARKUI_CHILD_MARKERS.put("rl_tab_device", "hide.device.primary_card");
        ARKUI_CHILD_MARKERS.put("tab_all_device_layout", "hide.device.device_list");
        ARKUI_CHILD_MARKERS.put("tab_setting_benefit_layout", "hide.device.tips");
        ARKUI_CHILD_MARKERS.put("card_mywatch_view", "hide.device.my_watch");
        ARKUI_CHILD_MARKERS.put("card_watchface_view", "hide.device.watch_faces");
        ARKUI_CHILD_MARKERS.put("device_feature_container", "hide.device.features");
        ARKUI_CHILD_MARKERS.put("device_function_card", "hide.device.functions");

        // Legacy DeviceFragment & CardDeviceFragment view ids
        LEGACY_ID_SWITCHES.put("device_global_search_view", "hide.device.search");
        LEGACY_ID_SWITCHES.put("auto_ota_top_layout", "hide.device.auto_upgrade_prompt");
        LEGACY_ID_SWITCHES.put("nearby_permission_top_layout", "hide.device.nearby_permission_prompt");
        LEGACY_ID_SWITCHES.put("auto_switch_layout", "hide.device.auto_switch_prompt");
        LEGACY_ID_SWITCHES.put("rl_share_device", "hide.device.shared_prompt");
        LEGACY_ID_SWITCHES.put("device_card_normal", "hide.device.add_device");
        LEGACY_ID_SWITCHES.put("card_device_list", "hide.device.device_list");
        LEGACY_ID_SWITCHES.put("device_function_card", "hide.device.functions");
        LEGACY_ID_SWITCHES.put("watchface_card", "hide.device.watch_faces");
        LEGACY_ID_SWITCHES.put("optimization_card", "hide.device.recommended");
        LEGACY_ID_SWITCHES.put("recommended_layout", "hide.device.recommended");
        LEGACY_ID_SWITCHES.put("marketing_banner", "hide.device.marketing");
        LEGACY_ID_SWITCHES.put("marketing_top_column_layout", "hide.device.marketing");
        LEGACY_ID_SWITCHES.put("general_marketing_layout", "hide.device.marketing");
        LEGACY_ID_SWITCHES.put("marketing_layout", "hide.device.marketing");
        LEGACY_ID_SWITCHES.put("no_device_marketing_layout", "hide.device.marketing");
        LEGACY_ID_SWITCHES.put("device_vmall_card_layout", "hide.device.store");
        LEGACY_ID_SWITCHES.put("vmall_recommended_layout", "hide.device.store");

        TIP_TITLES.put("通用设置", "hide.device.general_settings");
        TIP_TITLES.put("手表防断连保护", "hide.device.disconnect_protection");
    }

    private final TrimConfig config;
    private final long hostVersion;
    private final Map<String, Integer> idCache = new HashMap<>();
    private final Map<Class<?>, String> dynamicDelegateSwitches = new ConcurrentHashMap<>();

    DevicePageTrim(TrimConfig config, long hostVersion) {
        this.config = config;
        this.hostVersion = hostVersion;
    }

    void install(XposedInterface framework, ClassLoader loader) {
        hookNewDeviceParent(framework, loader);
        hookArkuiDevice(framework, loader);
        hookDelegates(framework, loader);
        hookVMallSuppression(framework, loader);
        hookLegacyDeviceFragments(framework, loader);
        if (!DetailTrimModule.isEmbeddedPatchFramework(framework.getFrameworkName())) {
            hookHmsStatusBarGuard(framework, loader);
        }
        Log.i(DetailTrimModule.TAG, "Native DevicePageTrim ready (cross-version)");
    }

    private void hookNewDeviceParent(XposedInterface framework, ClassLoader loader) {
        try {
            Class<?> cls = Class.forName(HOME + "device.NewDeviceFragment", false, loader);
            Executable onCreateView = cls.getDeclaredMethod(
                    "onCreateView", LayoutInflater.class, ViewGroup.class, Bundle.class);
            framework.hook(onCreateView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        if (res instanceof View) {
                            View root = (View) res;
                            applyParentHeader(root);
                            attachParentHeaderGuard(root);
                        }
                        return res;
                    });
            try {
                Executable onResume = cls.getMethod("onResume");
                framework.hook(onResume).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object res = chain.proceed();
                            if (cls.isInstance(chain.getThisObject())) {
                                View v = getFragmentView(chain.getThisObject());
                                if (v != null) applyParentHeader(v);
                            }
                            return res;
                        });
            } catch (NoSuchMethodException ignored) {
            }
        } catch (ReflectiveOperationException e) {
            LinkageDiagnostics.failure("TRIM_HOOK_FAILED_DEVICE_PAGE", e);
            Log.w(DetailTrimModule.TAG, "NewDeviceFragment hook unavailable", e);
        }
    }

    private void attachParentHeaderGuard(View root) {
        if (root.getTag(0x7F0A9905) != null) return;
        root.setTag(0x7F0A9905, Boolean.TRUE);
        android.view.ViewTreeObserver vto = root.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnGlobalLayoutListener(() -> {
                if (config.isEnabled()) {
                    applyParentHeader(root);
                }
            });
        }
    }

    private void hookArkuiDevice(XposedInterface framework, ClassLoader loader) {
        try {
            Class<?> cls = Class.forName(HOME + "devicearkui.ArkuiDeviceFragment", false, loader);
            Executable onCreateView = cls.getDeclaredMethod(
                    "onCreateView", LayoutInflater.class, ViewGroup.class, Bundle.class);
            framework.hook(onCreateView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        if (res instanceof View) {
                            ensureOpaqueBackground((View) res);
                            applyArkuiTree((View) res);
                        }
                        return res;
                    });
            Executable onResume = cls.getMethod("onResume");
            framework.hook(onResume).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        if (cls.isInstance(chain.getThisObject())) {
                            View v = getFragmentView(chain.getThisObject());
                            if (v != null) {
                                ensureOpaqueBackground(v);
                                applyArkuiTree(v);
                            }
                        }
                        return res;
                    });
        } catch (ReflectiveOperationException e) {
            LinkageDiagnostics.failure("TRIM_HOOK_FAILED_DEVICE_ARK", e);
            Log.w(DetailTrimModule.TAG, "ArkuiDeviceFragment hook unavailable", e);
        }
    }

    private void hookDelegates(XposedInterface framework, ClassLoader loader) {
        try {
            Class<?> base = Class.forName(
                    HOME + "devicearkui.delegate.BaseViewDelegate", false, loader);
            Executable obtainView = base.getDeclaredMethod(
                    "obtainView", LayoutInflater.class, ViewGroup.class);
            framework.hook(obtainView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        if (!(res instanceof View) || !config.isEnabled()) return res;
                        View view = (View) res;
                        Object delegate = chain.getThisObject();
                        String key = resolveDelegateSwitch(delegate, view);
                        if (key != null && !key.isEmpty() && config.layout(key)) {
                            collapseView(view);
                            return res;
                        }
                        applyAddDeviceGuard(view);
                        applyTipRows(view);
                        applyLegacyIds(view);
                        return res;
                    });
        } catch (ReflectiveOperationException e) {
            Log.w(DetailTrimModule.TAG, "BaseViewDelegate hook unavailable", e);
        }
    }

    private String resolveDelegateSwitch(Object delegate, View inflatedView) {
        if (delegate != null) {
            Class<?> cls = delegate.getClass();
            if (hostVersion == DetailTrimModule.VERIFIED_HOST_VERSION) {
                String exact = DELEGATE_SWITCHES.get(cls.getName());
                if (exact != null) return exact;
            }
            String cached = dynamicDelegateSwitches.get(cls);
            if (cached != null) return cached;
            String detected = detectMarkerSwitch(inflatedView);
            if (detected != null) {
                dynamicDelegateSwitches.put(cls, detected);
                return detected;
            }
        }
        return detectMarkerSwitch(inflatedView);
    }

    private String detectMarkerSwitch(View view) {
        if (view == null) return null;
        for (Map.Entry<String, String> entry : ARKUI_CHILD_MARKERS.entrySet()) {
            if (find(view, entry.getKey()) != null) {
                return entry.getValue();
            }
        }
        return null;
    }

    private void hookVMallSuppression(XposedInterface framework, ClassLoader loader) {
        try {
            Class<?> vmall = Class.forName(HOME + "device.VMallFragment", false, loader);
            Executable onCreateView = vmall.getDeclaredMethod(
                    "onCreateView", LayoutInflater.class, ViewGroup.class, Bundle.class);
            framework.hook(onCreateView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (isStoreHidden()) {
                            View placeholder = new View(config.app());
                            placeholder.setVisibility(View.GONE);
                            return placeholder;
                        }
                        return chain.proceed();
                    });
            if (hostVersion == DetailTrimModule.VERIFIED_HOST_VERSION) {
                try {
                    Method initWeb = vmall.getDeclaredMethod("c");
                    framework.hook(initWeb).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> isStoreHidden() ? null : chain.proceed());
                } catch (NoSuchMethodException ignored) {
                }
            }
        } catch (ReflectiveOperationException e) {
            LinkageDiagnostics.failure("TRIM_HOOK_FAILED_DEVICE_MALL", e);
            Log.w(DetailTrimModule.TAG, "VMallFragment hook unavailable", e);
        }
    }

    private boolean isStoreHidden() {
        return config.layout("hide.device.store")
                || config.layout("hide.device.tab_switcher")
                || config.layout("hide.device.tab.store");
    }

    private void hookLegacyDeviceFragments(XposedInterface framework, ClassLoader loader) {
        String[] legacyFragments = {
                HOME + "device.DeviceFragment",
                HOME + "device.CardDeviceFragment"
        };
        for (String name : legacyFragments) {
            try {
                Class<?> cls = Class.forName(name, false, loader);
                Executable onCreateView = cls.getDeclaredMethod(
                        "onCreateView", LayoutInflater.class, ViewGroup.class, Bundle.class);
                framework.hook(onCreateView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object res = chain.proceed();
                            if (res instanceof View) {
                                ensureOpaqueBackground((View) res);
                                applyLegacyIds((View) res);
                            }
                            return res;
                        });
                Executable onResume = cls.getMethod("onResume");
                framework.hook(onResume).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object res = chain.proceed();
                            if (cls.isInstance(chain.getThisObject())) {
                                View v = getFragmentView(chain.getThisObject());
                                if (v != null) applyLegacyIds(v);
                            }
                            return res;
                        });
            } catch (ReflectiveOperationException ignored) {
            }
        }
    }

    private void hookHmsStatusBarGuard(XposedInterface framework, ClassLoader loader) {
        try {
            Class<?> pickerUtil = Class.forName(
                    "com.huawei.hms.support.picker.common.AccountPickerUtil", false, loader);
            for (Method m : pickerUtil.getDeclaredMethods()) {
                if ("setStatusBarColor".equals(m.getName())) {
                    framework.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> null);
                }
            }
        } catch (ReflectiveOperationException ignored) {
        }
        try {
            Class<?> windowCls = Class.forName("com.android.internal.policy.PhoneWindow", false, loader);
            Executable setStatus = windowCls.getDeclaredMethod("setStatusBarColor", int.class);
            framework.hook(setStatus).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object win = chain.getThisObject();
                        if (win instanceof android.view.Window && isSilentAuthWindow((android.view.Window) win)) {
                            Object[] args = chain.getArgs().toArray();
                            args[0] = android.graphics.Color.TRANSPARENT;
                            return chain.proceed(args);
                        }
                        return chain.proceed();
                    });
            Executable setNav = windowCls.getDeclaredMethod("setNavigationBarColor", int.class);
            framework.hook(setNav).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object win = chain.getThisObject();
                        if (win instanceof android.view.Window && isSilentAuthWindow((android.view.Window) win)) {
                            Object[] args = chain.getArgs().toArray();
                            args[0] = android.graphics.Color.TRANSPARENT;
                            return chain.proceed(args);
                        }
                        return chain.proceed();
                    });
        } catch (Throwable ignored) {
        }
    }

    private static boolean isSilentAuthWindow(android.view.Window window) {
        Context ctx = window.getContext();
        if (ctx instanceof Activity) {
            String name = ctx.getClass().getName();
            return "com.huawei.picture.security.account.AccountAgentActivity".equals(name)
                    || "com.huawei.hms.support.picker.activity.AccountPickerSignInHubActivity".equals(name);
        }
        return false;
    }

    private void applyParentHeader(View root) {
        ensureOpaqueBackground(root);
        if (!config.isEnabled()) return;
        boolean hideSwitcher = config.layout("hide.device.tab_switcher");
        boolean hideStore = hideSwitcher || config.layout("hide.device.tab.store")
                || config.layout("hide.device.store");
        boolean hideDeviceTab = !hideStore && config.layout("hide.device.tab.device");

        View switchDevice = find(root, "switch_device");
        View switchWeb = find(root, "switch_web");
        View switchLayout = find(root, "switch_device_layout");
        if (hideStore && switchWeb != null && switchWeb.isSelected() && switchDevice != null) {
            switchDevice.performClick();
        }
        if (hideDeviceTab && switchDevice != null && switchDevice.isSelected() && switchWeb != null) {
            switchWeb.performClick();
        }
        setGone(switchLayout, hideSwitcher);
        setGone(switchWeb, hideStore);
        setGone(switchDevice, hideDeviceTab);

        if (config.layout("hide.device.search")) {
            setGone(find(root, "hwappbarpattern_layout_ok_icon"), true);
            setGone(find(root, "hwappbarpattern_ok_icon"), true);
        }
        if (config.layout("hide.device.menu")) {
            setGone(find(root, "hwappbarpattern_layout_menu_icon"), true);
            setGone(find(root, "hwappbarpattern_menu_icon"), true);
        }
    }

    private void applyArkuiTree(View root) {
        if (!config.isEnabled()) return;
        View scrollContent = find(root, "device_scrollview_content");
        if (scrollContent instanceof ViewGroup) {
            ViewGroup container = (ViewGroup) scrollContent;
            for (int i = 0; i < container.getChildCount(); i++) {
                applyArkuiChild(container.getChildAt(i));
            }
            if (container.getTag(0x7F0A9906) == null) {
                container.setTag(0x7F0A9906, Boolean.TRUE);
                container.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                    @Override
                    public void onChildViewAdded(View parent, View child) {
                        if (config.isEnabled()) applyArkuiChild(child);
                    }
                    @Override
                    public void onChildViewRemoved(View parent, View child) {}
                });
            }
        }
        applyAddDeviceGuard(root);
        applyLegacyIds(root);
    }

    private void applyArkuiChild(View child) {
        if (child == null) return;
        String key = detectMarkerSwitch(child);
        if (key != null) {
            if (config.layout(key)) collapseView(child);
            if ("hide.device.primary_card".equals(key)) applyAddDeviceGuard(child);
            else if ("hide.device.tips".equals(key)) applyTipRows(child);
        }
        applyLegacyIds(child);
    }

    private void applyAddDeviceGuard(View root) {
        if (!config.layout("hide.device.add_device")) return;
        View empty = find(root, "ll_tab_device_empty");
        if (empty != null) {
            collapseView(empty);
            if (empty.getTag(0x7F0A9901) == null) {
                empty.setTag(0x7F0A9901, Boolean.TRUE);
                empty.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
                    if (config.layout("hide.device.add_device") && v.getVisibility() != View.GONE) {
                        collapseView(v);
                    }
                });
            }
        }
        View card = find(root, "device_card");
        if (card instanceof ViewGroup && find(card, "device_card_normal") != null) {
            collapseView(card);
        }
    }

    private void applyTipRows(View root) {
        if (!config.layout("hide.device.general_settings")
                && !config.layout("hide.device.disconnect_protection")) {
            return;
        }
        int titleId = resolveId("tab_title");
        if (titleId == 0) return;
        walkTips(root, titleId);
    }

    private void walkTips(View view, int titleId) {
        if (view.getId() == titleId && view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            String key = text != null ? TIP_TITLES.get(text.toString().trim()) : null;
            if (key != null && config.layout(key) && view.getParent() instanceof View) {
                collapseView((View) view.getParent());
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                walkTips(vg.getChildAt(i), titleId);
            }
        }
    }

    private void applyLegacyIds(View root) {
        if (!config.isEnabled()) return;
        for (Map.Entry<String, String> entry : LEGACY_ID_SWITCHES.entrySet()) {
            if (config.layout(entry.getValue())) {
                View v = find(root, entry.getKey());
                if (v != null) collapseView(v);
            }
        }
    }

    private void ensureOpaqueBackground(View view) {
        if (view == null || view.getBackground() != null) return;
        int night = config.app().getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        int bgColor = night == Configuration.UI_MODE_NIGHT_YES ? 0xFF000000 : 0xFFF1F3F5;
        view.setBackgroundColor(bgColor);
    }

    private View find(View root, String name) {
        int id = resolveId(name);
        return id == 0 ? null : root.findViewById(id);
    }

    private int resolveId(String name) {
        Integer cached = idCache.get(name);
        if (cached != null) return cached;
        int id = config.app().getResources().getIdentifier(name, "id", DetailTrimModule.HOST);
        idCache.put(name, id);
        return id;
    }

    private static void setGone(View view, boolean gone) {
        if (view != null && gone && view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
        }
    }

    private static void collapseView(View view) {
        if (view == null) return;
        if (view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
        }
    }

    private static View getFragmentView(Object fragment) {
        if (fragment == null) return null;
        try {
            Method m = fragment.getClass().getMethod("getView");
            Object v = m.invoke(fragment);
            return v instanceof View ? (View) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
