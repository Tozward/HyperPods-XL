package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/** Replaces the camera-grip and bound AirPods icons used by the SystemUI Device Center card. */
final class DeviceCenterIconHook {
    private static final String TAG = "HyperPods-XL";
    private static final String COMPANION = "miui.systemui.devicecenter.devices.DeviceInfoWrapper$Companion";
    private static final String TARGET_TYPE = "camera";
    private static final String TARGET_HANDLE = "handle";
    private static final String TARGET_CAMERA = "camera";
    private static final Object ARTWORK_LOCK = new Object();
    private static volatile SharedPreferences deviceState;
    private static String cachedArtworkName;
    private static Drawable.ConstantState cachedArtwork;
    private static final java.util.Set<ClassLoader> INSTALLED =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static final java.util.Set<Class<?>> HOOKED_COMPANIONS =
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    private DeviceCenterIconHook() { }

    private static final java.util.List<io.github.libxposed.api.XposedInterface.HookHandle> CLASS_LOAD_HANDLES =
        new java.util.ArrayList<>();

    static void reset() {
        synchronized (INSTALLED) { INSTALLED.clear(); }
        synchronized (HOOKED_COMPANIONS) { HOOKED_COMPANIONS.clear(); }
        synchronized (ARTWORK_LOCK) {
            cachedArtworkName = null;
            cachedArtwork = null;
        }
        deviceState = null;
        unhookClassLoading();
    }

    static void install(XposedModule module, ClassLoader loader) throws Exception {
        install(module, loader, null);
    }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences config) throws Exception {
        if (config != null) deviceState = config;
        synchronized (INSTALLED) {
            if (!INSTALLED.add(loader)) return;
        }
        TypefaceHolder.typeface = SystemUiHandleIconHook.symbolTypeface(module);
        if (TypefaceHolder.typeface == null) throw new IllegalStateException("SF Symbols font is unavailable");
        hookLoadedClass(module, loader);
        hookClassLoading(module);
        DiagnosticLog.i(TAG, "Device Center icon hook installed");
    }

    static void tryHookLoaded(XposedModule module, ClassLoader loader) {
        if (loader == null) return;
        try {
            hookLoadedClass(module, loader);
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Device Center plugin hook failed", error);
        }
    }

    private static void hookLoadedClass(XposedModule module, ClassLoader loader) throws Exception {
        Class<?> companion = findClass(loader, COMPANION);
        if (companion == null) return;
        synchronized (HOOKED_COMPANIONS) {
            if (!HOOKED_COMPANIONS.add(companion)) return;
        }
        int candidates = 0;
        for (Method method : companion.getDeclaredMethods()) {
            if (method.getName().equals("getDrawable") && method.getParameterCount() == 2
                    && Drawable.class.isAssignableFrom(method.getReturnType())) {
                candidates++;
                method.setAccessible(true);
                module.hook(method).intercept(chain -> {
                    Object result = chain.proceed();
                    if (!ReloadLifecycle.isActive()) return result;
                    Object info = chain.getArg(0);
                    Object context = chain.getArg(1);
                    if (!(context instanceof Context host)) return result;
                    Drawable replacement = resolveReplacement(module, info, host);
                    return replacement != null ? replacement : result;
                });
            } else if (method.getName().equals("create") && method.getParameterCount() == 2
                    && !"java.lang.Object".equals(method.getReturnType().getName())) {
                candidates++;
                method.setAccessible(true);
                module.hook(method).intercept(chain -> {
                    Object wrapper = chain.proceed();
                    if (!ReloadLifecycle.isActive() || wrapper == null) return wrapper;
                    Object info = chain.getArg(0);
                    Object context = chain.getArg(1);
                    if (!(context instanceof Context host)) return wrapper;
                    Drawable replacement = resolveReplacement(module, info, host);
                    if (replacement != null) {
                        setWrapperDrawable(wrapper, replacement);
                    }
                    return wrapper;
                });
            }
        }
        if (candidates == 0) {
            DiagnosticLog.w(TAG, "Device Center drawable hook target unavailable");
        } else {
            module.log(Log.INFO, TAG, "Hooked DeviceInfoWrapper$Companion (" + candidates + ") in " + loader);
        }
    }

    private static Drawable resolveReplacement(XposedModule module, Object info, Context host) {
        if (isCameraHandle(info, host)) {
            DiagnosticLog.i(TAG, "Replacing Device Center camera handle icon");
            return SystemUiHandleIconHook.caseGlyphDrawable(TypefaceHolder.typeface, host);
        }
        return resolveBoundHeadsetDrawable(module, info, host);
    }

    private static void setWrapperDrawable(Object wrapper, Drawable drawable) {
        try {
            Field field = wrapper.getClass().getDeclaredField("drawable");
            field.setAccessible(true);
            field.set(wrapper, drawable);
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Failed to update DeviceInfoWrapper.drawable", error);
        }
    }

    private static void hookClassLoading(XposedModule module) {
        try {
            hookClassLoadingMethod(module, ClassLoader.class.getDeclaredMethod("loadClass", String.class));
            hookClassLoadingMethod(module, ClassLoader.class.getDeclaredMethod("loadClass", String.class, boolean.class));
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Device Center class-loader hook unavailable", error);
        }
    }

    private static void unhookClassLoading() {
        synchronized (CLASS_LOAD_HANDLES) {
            for (io.github.libxposed.api.XposedInterface.HookHandle handle : CLASS_LOAD_HANDLES) {
                try { handle.unhook(); } catch (Throwable ignored) {}
            }
            CLASS_LOAD_HANDLES.clear();
        }
    }

    private static void hookClassLoadingMethod(XposedModule module, Method loadClass) {
        io.github.libxposed.api.XposedInterface.HookHandle handle = module.hook(loadClass).intercept(chain -> {
            Object requested = chain.getArg(0);
            boolean interesting = requested instanceof String
                && ((String) requested).contains("DeviceInfoWrapper");
            Object result = chain.proceed();
            if (interesting && result instanceof Class<?> loaded && COMPANION.equals(loaded.getName())) {
                try {
                    hookLoadedClass(module, loaded.getClassLoader());
                    unhookClassLoading();
                }
                catch (Throwable error) { DiagnosticLog.w(TAG, "Device Center delayed hook skipped", error); }
            }
            return result;
        });
        synchronized (CLASS_LOAD_HANDLES) {
            CLASS_LOAD_HANDLES.add(handle);
        }
    }

    private static boolean isCameraHandle(Object info, Context host) {
        if (info == null) return false;
        String type = invokeString(info, "getDeviceType");
        String category = invokeString(info, "getCategory");
        String title = invokeString(info, "getTitle");
        String resource = iconResource(info, host);
        boolean handle = containsHandle(type) || containsHandle(category) || containsHandle(title) || containsHandle(resource);
        boolean camera = containsCamera(type) || containsCamera(category) || containsCamera(title) || containsCamera(resource);
        return handle || (camera && containsHandle(resource));
    }

    private static boolean containsHandle(String value) {
        if (value == null) return false;
        String normalized = value.toLowerCase(Locale.ROOT);
        return normalized.contains(TARGET_HANDLE);
    }

    private static boolean containsCamera(String value) {
        if (value == null) return false;
        String normalized = value.toLowerCase(Locale.ROOT);
        return normalized.contains(TARGET_CAMERA) || normalized.contains(TARGET_TYPE);
    }

    private static Drawable resolveBoundHeadsetDrawable(XposedModule module, Object info, Context host) {
        SharedPreferences prefs = deviceState;
        if (info == null || prefs == null || !prefs.getBoolean("enabled", false)) return null;
        String boundAddress = prefs.getString("address", "");
        if (boundAddress == null || boundAddress.isEmpty()) return null;
        String boundName = prefs.getString("name", "");
        if (!isBoundHeadset(info, host, boundAddress, boundName)) return null;
        String artworkName = HeadsetModels.of(prefs.getString("model", ""),
            prefs.getInt("panel_product", -1)).artwork + "_pair";
        try {
            Drawable pair = loadPairDrawable(host, artworkName);
            if (pair == null) {
                module.log(Log.WARN, TAG, "Device Center AirPods drawable not found: " + artworkName);
            }
            return pair;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Device Center AirPods icon unavailable: " + artworkName, error);
            return null;
        }
    }

    private static boolean isBoundHeadset(Object info, Context host, String boundAddress, String boundName) {
        String mac = firstMacAddress(info);
        if (mac != null) return mac.equalsIgnoreCase(boundAddress);
        String title = invokeString(info, "getTitle");
        if (boundName != null && !boundName.isBlank() && title != null && title.trim().equals(boundName.trim())) {
            return true;
        }
        String type = invokeString(info, "getDeviceType");
        String category = invokeString(info, "getCategory");
        String resource = iconResource(info, host);
        return containsAirPods(title) || containsAirPods(type)
            || containsAirPods(category) || containsAirPods(resource);
    }

    private static String firstMacAddress(Object info) {
        for (String method : new String[] {"getMac", "getAddress", "getDeviceAddress", "getId", "getDeviceId"}) {
            String value = invokeString(info, method);
            if (isMacAddress(value)) return value;
        }
        return null;
    }

    private static boolean isMacAddress(String value) {
        if (value == null || value.length() != 17) return false;
        for (int i = 0; i < 17; i++) {
            char c = value.charAt(i);
            if (i % 3 == 2) {
                if (c != ':') return false;
            } else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsAirPods(String value) {
        return value != null && value.toLowerCase(Locale.ROOT).contains("airpods");
    }

    private static Drawable loadPairDrawable(Context host, String artworkName) throws PackageManager.NameNotFoundException {
        Drawable.ConstantState state;
        synchronized (ARTWORK_LOCK) {
            if (!artworkName.equals(cachedArtworkName)) {
                Context module = host.createPackageContext(NativeControlWire.APP, 0);
                int id = module.getResources().getIdentifier(artworkName, "drawable", NativeControlWire.APP);
                Drawable loaded = id == 0 ? null : module.getDrawable(id);
                cachedArtwork = loaded == null ? null : loaded.getConstantState();
                cachedArtworkName = artworkName;
            }
            state = cachedArtwork;
        }
        if (state == null) return null;
        Drawable pair = state.newDrawable(host.getResources());
        int width = pair.getIntrinsicWidth();
        int height = pair.getIntrinsicHeight();
        if (width > 0 && height > 0 && width != height) {
            int side = Math.max(width, height);
            int horizontal = (side - width) / 2;
            int vertical = (side - height) / 2;
            pair = new InsetDrawable(pair, horizontal, vertical, side - width - horizontal, side - height - vertical);
        }
        return new InsetDrawable(pair, 0.18f);
    }

    private static String iconResource(Object info, Context host) {
        Object icon = invoke(info, "getIcon");
        if (icon == null) return null;
        Object data = invoke(icon, "getData");
        if (data == null) return null;
        Object pkg = invoke(data, "getPkg");
        Object id = invoke(data, "getId");
        if (!(pkg instanceof String packageName) || !(id instanceof Integer resId)) return null;
        try {
            return packageName + ":" + host.getPackageManager()
                .getResourcesForApplication(packageName).getResourceEntryName(resId);
        } catch (Exception ignored) {
            return packageName + ":0x" + Integer.toHexString(resId);
        }
    }

    private static String invokeString(Object owner, String name) {
        Object value = invoke(owner, name);
        return value instanceof String ? (String) value : null;
    }

    private static Object invoke(Object owner, String name) {
        if (owner == null) return null;
        try { return owner.getClass().getMethod(name).invoke(owner); }
        catch (ReflectiveOperationException | RuntimeException ignored) { return null; }
    }

    private static Class<?> findClass(ClassLoader loader, String name) {
        try { return Class.forName(name, false, loader); }
        catch (ClassNotFoundException | LinkageError ignored) { return null; }
    }

    private static final class TypefaceHolder {
        private static android.graphics.Typeface typeface;
        private TypefaceHolder() { }
    }
}
