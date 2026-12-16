package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.graphics.drawable.InsetDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/** Replaces the camera-grip and bound AirPods icons used by the SystemUI Device Center card. */
final class DeviceCenterIconHook {
    private static final String TAG = "HyperPods-XL";
    private static final String COMPANION = "miui.systemui.devicecenter.devices.DeviceInfoWrapper$Companion";
    private static final String ITEM_VIEW_HOLDER = "miui.systemui.controlcenter.panel.main.devicecenter.devices.DeviceItemViewHolder";
    private static final String CARD_CONTROLLER = "miui.systemui.controlcenter.panel.main.devicecenter.devices.DeviceCenterCardController";
    private static final String DEVICE_CENTER_CONTROLLER = "miui.systemui.devicecenter.DeviceCenterController";
    private static final String BATTERY_INFO_CLASS = "com.miui.circulate.device.api.BatteryInfo";
    private static final int MERGE_DIFF_THRESHOLD = 5;
    private static final String TARGET_TYPE = "camera";
    private static final String TARGET_HANDLE = "handle";
    private static final String TARGET_CAMERA = "camera";
    private static final Object ARTWORK_LOCK = new Object();
    private static volatile SharedPreferences deviceState;
    private static volatile HubReader hubReader;
    private static volatile boolean hubListenerRegistered;
    private static final Map<String, Drawable.ConstantState> ARTWORK_CACHE = new HashMap<>();
    private static final Map<Object, List<?>> RAW_LISTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Object> ORIGINAL_WRAPPERS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> PART_CHARGING = Collections.synchronizedMap(new WeakHashMap<>());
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
            ARTWORK_CACHE.clear();
        }
        RAW_LISTS.clear();
        ORIGINAL_WRAPPERS.clear();
        PART_CHARGING.clear();
        deviceState = null;
        hubReader = null;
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
        hookItemBatteryCharging(module, loader);
        hookCardControllerMultiBattery(module, loader);
    }

    private static void hookCardControllerMultiBattery(XposedModule module, ClassLoader loader) {
        Class<?> cardController = findClass(loader, CARD_CONTROLLER);
        Class<?> dcController = findClass(loader, DEVICE_CENTER_CONTROLLER);
        Class<?> batteryInfoType = findClass(loader, BATTERY_INFO_CLASS);
        if (cardController == null || dcController == null || batteryInfoType == null) return;

        try {
            Method getContext = cardController.getMethod("getContext");
            Field pendingField = cardController.getDeclaredField("pendingUpdateList");
            pendingField.setAccessible(true);

            Method onListChanged = cardController.getDeclaredMethod("onDeviceListChanged", List.class);
            onListChanged.setAccessible(true);
            module.hook(onListChanged).intercept(chain -> {
                if (!ReloadLifecycle.isActive()) return chain.proceed();
                Object controller = chain.getThisObject();
                Object arg = chain.getArg(0);
                if (controller != null && arg instanceof List<?> list) {
                    RAW_LISTS.put(controller, new ArrayList<>(list));
                    Context ctx = (Context) getContext.invoke(controller);
                    List<?> expanded = expandDeviceList(ctx, list, batteryInfoType);
                    return chain.proceed(new Object[] { expanded });
                }
                return chain.proceed();
            });

            Method handleUpdateList = cardController.getDeclaredMethod("handleUpdateList", boolean.class);
            handleUpdateList.setAccessible(true);
            ensureHubRefreshListener(handleUpdateList);
            module.hook(handleUpdateList).intercept(chain -> {
                if (!ReloadLifecycle.isActive()) return chain.proceed();
                Object controller = chain.getThisObject();
                if (controller != null) {
                    List<?> raw = RAW_LISTS.get(controller);
                    if (raw == null) {
                        Object cur = pendingField.get(controller);
                        if (cur instanceof List<?> curList) {
                            raw = curList;
                            RAW_LISTS.put(controller, new ArrayList<>(curList));
                        }
                    }
                    if (raw != null) {
                        Context ctx = (Context) getContext.invoke(controller);
                        pendingField.set(controller, expandDeviceList(ctx, raw, batteryInfoType));
                    }
                }
                return chain.proceed();
            });

            for (Method method : dcController.getDeclaredMethods()) {
                if (!"deviceClick".equals(method.getName()) || method.getParameterCount() < 1) continue;
                method.setAccessible(true);
                module.hook(method).intercept(chain -> {
                    if (!ReloadLifecycle.isActive()) return chain.proceed();
                    Object wrapper = chain.getArg(0);
                    Object original = wrapper == null ? null : ORIGINAL_WRAPPERS.get(wrapper);
                    if (original != null) {
                        Object[] args = new Object[chain.getArgs().size()];
                        for (int i = 0; i < args.length; i++) args[i] = chain.getArg(i);
                        args[0] = original;
                        return chain.proceed(args);
                    }
                    return chain.proceed();
                });
                break;
            }
            DiagnosticLog.i(TAG, "Device Center multi-battery circle hook ready");
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Device Center multi-battery circle hook failed", error);
        }
    }

    private static void ensureHubRefreshListener(Method handleUpdateList) {
        if (hubListenerRegistered) return;
        hubListenerRegistered = true;
        HubReader reader = hubReader;
        if (reader == null) {
            reader = HubReader.remote();
            hubReader = reader;
        }
        Handler main = new Handler(Looper.getMainLooper());
        SharedPreferences.OnSharedPreferenceChangeListener listener = (prefs, key) -> {
            if (!ReloadLifecycle.isActive()) return;
            if (key != null && !key.startsWith("native_") && !"enabled".equals(key)
                && !"device_center_multi_battery".equals(key) && !"model".equals(key)
                && !"panel_product".equals(key)) {
                return;
            }
            main.post(() -> {
                if (!ReloadLifecycle.isActive()) return;
                List<Object> controllers;
                synchronized (RAW_LISTS) {
                    controllers = new ArrayList<>(RAW_LISTS.keySet());
                }
                for (Object controller : controllers) {
                    try {
                        handleUpdateList.invoke(controller, false);
                    } catch (Throwable ignored) { }
                }
            });
        };
        reader.registerOnSharedPreferenceChangeListener(listener);
        SharedPreferences statePrefs = deviceState;
        if (statePrefs != null) {
            statePrefs.registerOnSharedPreferenceChangeListener(listener);
        }
        ReloadLifecycle.add(() -> {
            hubListenerRegistered = false;
            if (statePrefs != null) {
                try { statePrefs.unregisterOnSharedPreferenceChangeListener(listener); } catch (Throwable ignored) {}
            }
        });
    }

    private static List<?> expandDeviceList(Context host, List<?> list, Class<?> batteryInfoType) {
        SharedPreferences prefs = deviceState;
        if (host == null || list == null || list.isEmpty() || prefs == null
            || !prefs.getBoolean("enabled", false)
            || !prefs.getBoolean("device_center_multi_battery", false)) {
            return list;
        }
        String boundAddress = prefs.getString("address", "");
        if (boundAddress == null || boundAddress.isEmpty()) return list;
        String boundName = prefs.getString("name", "");
        String baseArtwork = HeadsetModels.of(prefs.getString("model", ""),
            prefs.getInt("panel_product", -1)).artwork;

        List<Object> out = new ArrayList<>(list.size() + 2);
        for (Object wrapper : list) {
            if (wrapper == null) continue;
            Object deviceInfo = invoke(wrapper, "getDeviceInfo");
            if (deviceInfo == null || !isBoundHeadset(deviceInfo, host, boundAddress, boundName)) {
                out.add(wrapper);
                continue;
            }
            int[] values = readHeadsetBatteries(wrapper);
            int left = values[0], right = values[1], box = values[2];
            boolean leftChg = values[3] == 1, rightChg = values[4] == 1, boxChg = values[5] == 1;

            boolean hasLeft = left >= 0;
            boolean hasRight = right >= 0;
            boolean hasBox = box >= 0;
            if (!hasLeft && !hasRight && !hasBox) {
                out.add(wrapper);
                continue;
            }

            boolean mergeBuds = hasLeft && hasRight
                && Math.abs(left - right) <= MERGE_DIFF_THRESHOLD
                && leftChg == rightChg;
            List<BatteryPart> parts = new ArrayList<>(3);
            if (mergeBuds) {
                parts.add(new BatteryPart("pair", "_pair", Math.min(left, right), leftChg, 1));
            } else {
                if (hasLeft) parts.add(new BatteryPart("left", "_left", left, leftChg, 2));
                if (hasRight) parts.add(new BatteryPart("right", "_right", right, rightChg, 3));
            }
            if (hasBox) parts.add(new BatteryPart("case", "_case", box, boxChg, 4));

            for (BatteryPart part : parts) {
                Object clonedWrapper = buildPartWrapper(host, wrapper, deviceInfo, batteryInfoType, baseArtwork, part);
                if (clonedWrapper != null) {
                    ORIGINAL_WRAPPERS.put(clonedWrapper, wrapper);
                    PART_CHARGING.put(clonedWrapper, part.charging);
                    out.add(clonedWrapper);
                }
            }
        }
        return out;
    }

    private static int[] readHeadsetBatteries(Object wrapper) {
        HubReader reader = hubReader;
        if (reader == null) {
            reader = HubReader.remote();
            hubReader = reader;
        }
        int left = validLevel(reader.getInt("native_left", -1));
        int right = validLevel(reader.getInt("native_right", -1));
        int box = validLevel(reader.getInt("native_box", -1));
        int charging = reader.getInt("native_charging", 0);
        int leftChg = (charging & 1) != 0 ? 1 : 0;
        int rightChg = (charging & 2) != 0 ? 1 : 0;
        int boxChg = (charging & 4) != 0 ? 1 : 0;

        if (left < 0 && right < 0 && box < 0) {
            Object rawValues = invoke(wrapper, "getBatteryValues");
            if (rawValues instanceof Double[] arr && arr.length >= 3) {
                if (arr[0] != null) box = validLevel((int) Math.round(arr[0]));
                if (arr[1] != null) left = validLevel((int) Math.round(arr[1]));
                if (arr[2] != null) right = validLevel((int) Math.round(arr[2]));
            }
        }
        return new int[] { left, right, box, leftChg, rightChg, boxChg };
    }

    private static int validLevel(int level) {
        return level >= 0 && level <= 100 ? level : -1;
    }

    private static Object buildPartWrapper(
        Context host,
        Object origWrapper,
        Object origInfo,
        Class<?> batteryInfoType,
        String baseArtwork,
        BatteryPart part
    ) {
        try {
            Parcel parcel = Parcel.obtain();
            Object clonedInfo;
            try {
                ((Parcelable) origInfo).writeToParcel(parcel, 0);
                parcel.setDataPosition(0);
                @SuppressWarnings("unchecked")
                Parcelable.Creator<Object> creator = (Parcelable.Creator<Object>) origInfo.getClass().getField("CREATOR").get(null);
                clonedInfo = creator.createFromParcel(parcel);
            } finally {
                parcel.recycle();
            }

            Method ofMultiple = batteryInfoType.getMethod("ofMultiple", double[].class);
            Object partBattery = ofMultiple.invoke(null, new Object[] { new double[] { part.level, part.level, part.level } });

            Field infoIdField = clonedInfo.getClass().getDeclaredField("id");
            infoIdField.setAccessible(true);
            String origId = (String) infoIdField.get(clonedInfo);
            infoIdField.set(clonedInfo, (origId == null ? "" : origId) + "#hp_" + part.suffix + (part.charging ? "_c" : ""));

            Field infoBatteryField = clonedInfo.getClass().getDeclaredField("battery");
            infoBatteryField.setAccessible(true);
            infoBatteryField.set(clonedInfo, partBattery);

            Drawable partDrawable = loadPairDrawable(host, baseArtwork + part.artworkSuffix);
            if (partDrawable == null) partDrawable = loadPairDrawable(host, baseArtwork + "_pair");

            Class<?> wClass = origWrapper.getClass();
            Object deviceIcon = readDeclaredField(wClass, "deviceIcon", origWrapper);
            int state = (Integer) readDeclaredField(wClass, "state", origWrapper);
            android.graphics.drawable.Icon androidIcon = (android.graphics.drawable.Icon) readDeclaredField(wClass, "icon", origWrapper);
            Integer color = (Integer) readDeclaredField(wClass, "color", origWrapper);
            String privateData = (String) readDeclaredField(wClass, "privateData", origWrapper);
            int sourceState = part.charging ? 1000 + part.ordinal : part.ordinal;

            for (Method m : wClass.getDeclaredMethods()) {
                if ("copy".equals(m.getName()) && m.getParameterCount() == 9) {
                    return m.invoke(origWrapper, clonedInfo, deviceIcon, state,
                        partDrawable, androidIcon, color, partBattery, privateData, sourceState);
                }
            }
            return null;
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Failed to build split DeviceInfoWrapper for " + part.suffix, error);
            return null;
        }
    }

    private static Object readDeclaredField(Class<?> type, String name, Object target) throws IllegalAccessException, NoSuchFieldException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static final class BatteryPart {
        final String suffix;
        final String artworkSuffix;
        final int level;
        final boolean charging;
        final int ordinal;

        BatteryPart(String suffix, String artworkSuffix, int level, boolean charging, int ordinal) {
            this.suffix = suffix;
            this.artworkSuffix = artworkSuffix;
            this.level = level;
            this.charging = charging;
            this.ordinal = ordinal;
        }
    }

    private static void hookItemBatteryCharging(XposedModule module, ClassLoader loader) {
        Class<?> holderType = findClass(loader, ITEM_VIEW_HOLDER);
        if (holderType == null) return;
        for (Method method : holderType.getDeclaredMethods()) {
            if (!"bindDeviceInfo".equals(method.getName()) || method.getParameterCount() != 2) continue;
            method.setAccessible(true);
            module.hook(method).intercept(chain -> {
                Object result = chain.proceed();
                if (!ReloadLifecycle.isActive()) return result;
                Object holder = chain.getThisObject();
                Object wrapper = chain.getArg(0);
                if (holder != null && wrapper != null) {
                    applyItemBatteryCharging(holder, wrapper);
                }
                return result;
            });
            break;
        }
    }

    private static void applyItemBatteryCharging(Object holder, Object wrapper) {
        try {
            SharedPreferences prefs = deviceState;
            if (prefs == null || !prefs.getBoolean("enabled", false)) return;
            String boundAddress = prefs.getString("address", "");
            if (boundAddress == null || boundAddress.isEmpty()) return;
            String boundName = prefs.getString("name", "");
            Object deviceInfo = wrapper.getClass().getMethod("getDeviceInfo").invoke(wrapper);
            Object binding = holder.getClass().getMethod("getBinding").invoke(holder);
            if (binding == null) return;
            Field batteryField = binding.getClass().getField("battery");
            Object batteryObj = batteryField.get(binding);
            if (!(batteryObj instanceof View view) || view.getVisibility() != View.VISIBLE) return;
            if (!isBoundHeadset(deviceInfo, view.getContext(), boundAddress, boundName)) return;

            Boolean partCharging = PART_CHARGING.get(wrapper);
            boolean showCharging;
            if (partCharging != null) {
                showCharging = partCharging;
            } else {
                HubReader reader = hubReader;
                if (reader == null) {
                    reader = HubReader.remote();
                    hubReader = reader;
                }
                int left = reader.getInt("native_left", -1);
                int right = reader.getInt("native_right", -1);
                int charging = reader.getInt("native_charging", 0);
                boolean leftCharging = (charging & 1) != 0;
                boolean rightCharging = (charging & 2) != 0;
                showCharging = (left >= 0 && right >= 0)
                    ? (left < right ? leftCharging : (right < left ? rightCharging : (leftCharging || rightCharging)))
                    : (left >= 0 ? leftCharging : right >= 0 && rightCharging);
            }
            if (!showCharging) return;

            ImageView iconView = findBatteryIconView(view);
            if (iconView == null) return;
            Drawable current = iconView.getDrawable();
            if (current != null && !(current instanceof ChargingOverlayDrawable)) {
                iconView.setImageDrawable(new ChargingOverlayDrawable(current));
            }
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "DeviceItemViewHolder charging overlay failed", error);
        }
    }

    private static ImageView findBatteryIconView(View batteryView) {
        try {
            Method getter = batteryView.getClass().getDeclaredMethod("getMDeviceBatteryIcon");
            getter.setAccessible(true);
            Object icon = getter.invoke(batteryView);
            if (icon instanceof ImageView iv) return iv;
        } catch (Throwable ignored) { }
        int iconId = batteryView.getResources().getIdentifier("device_battery_icon", "id", "miui.systemui.plugin");
        if (iconId == 0) iconId = batteryView.getResources().getIdentifier("device_battery_icon", "id", batteryView.getContext().getPackageName());
        ImageView byId = iconId != 0 ? batteryView.findViewById(iconId) : null;
        if (byId != null) return byId;
        if (batteryView instanceof android.view.ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child instanceof ImageView iv) return iv;
            }
        }
        return null;
    }

    private static final class ChargingOverlayDrawable extends DrawableWrapper {
        private final Paint boltPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path boltPath = new Path();

        ChargingOverlayDrawable(Drawable dr) {
            super(dr);
            boltPaint.setColor(0xFF3DEA5A);
            boltPaint.setStyle(Paint.Style.FILL);
            outlinePaint.setColor(0xB3000000);
            outlinePaint.setStyle(Paint.Style.STROKE);
            outlinePaint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            super.draw(canvas);
            Rect b = getBounds();
            if (b.isEmpty()) return;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float h = b.height() * 0.92f;
            float w = h * 0.65f;
            boltPath.reset();
            boltPath.moveTo(cx + w * 0.15f, cy - h * 0.50f);
            boltPath.lineTo(cx - w * 0.45f, cy + h * 0.08f);
            boltPath.lineTo(cx - w * 0.02f, cy + h * 0.08f);
            boltPath.lineTo(cx - w * 0.15f, cy + h * 0.50f);
            boltPath.lineTo(cx + w * 0.45f, cy - h * 0.08f);
            boltPath.lineTo(cx + w * 0.02f, cy - h * 0.08f);
            boltPath.close();
            outlinePaint.setStrokeWidth(Math.max(1f, h * 0.12f));
            canvas.drawPath(boltPath, outlinePaint);
            canvas.drawPath(boltPath, boltPaint);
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
            state = ARTWORK_CACHE.get(artworkName);
            if (state == null && !ARTWORK_CACHE.containsKey(artworkName)) {
                Context module = host.createPackageContext(NativeControlWire.APP, 0);
                int id = module.getResources().getIdentifier(artworkName, "drawable", NativeControlWire.APP);
                Drawable loaded = id == 0 ? null : module.getDrawable(id);
                state = loaded == null ? null : loaded.getConstantState();
                ARTWORK_CACHE.put(artworkName, state);
            }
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
