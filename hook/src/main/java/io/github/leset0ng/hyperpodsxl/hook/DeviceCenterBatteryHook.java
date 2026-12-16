package io.github.leset0ng.hyperpodsxl.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Enhances the Fusion Device Center headset card with macOS-style multi-battery display
 * (merged or split L/R earbuds + charging case) and per-part charging indicators.
 */
final class DeviceCenterBatteryHook {
    private static final String TAG = "HyperPods-XL";
    private static final String VIEW_HOLDER_CLASS = "com.miui.circulate.world.view.ball.b0$b";
    private static final String HEADSET_INFO_CLASS = "com.miui.circulate.api.protocol.headset.HeadsetDeviceInfo";
    private static final String CONTAINER_TAG = "hyperpods_multi_battery";
    private static final int MERGE_DIFF_THRESHOLD = 5;
    private static final Object ARTWORK_LOCK = new Object();
    private static final Map<String, Drawable.ConstantState> ARTWORK_CACHE = new HashMap<>();

    private DeviceCenterBatteryHook() { }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences deviceState) throws Exception {
        Class<?> holderType = Class.forName(VIEW_HOLDER_CLASS, false, loader);
        Class<?> headsetInfoType = Class.forName(HEADSET_INFO_CLASS, false, loader);

        Field powerField = headsetInfoType.getField("power");
        Field macField = headsetInfoType.getField("mac");
        Field nameField = headsetInfoType.getField("name");

        Method bindBattery = holderType.getDeclaredMethod("k", View.class, headsetInfoType);
        bindBattery.setAccessible(true);
        module.hook(bindBattery).intercept(chain -> {
            Object result = chain.proceed();
            if (!ReloadLifecycle.isActive()) return result;
            Object viewArg = chain.getArg(0);
            Object infoArg = chain.getArg(1);
            if (viewArg instanceof View view && infoArg != null) {
                apply(view, infoArg, powerField, macField, nameField, deviceState);
            }
            return result;
        });

        for (Method method : holderType.getDeclaredMethods()) {
            if (!"p".equals(method.getName()) || method.getParameterCount() != 3) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params[0] != View.class || params[2] != Context.class) continue;
            Method getHeadsetInfo = params[1].getMethod("c");
            method.setAccessible(true);
            module.hook(method).intercept(chain -> {
                Object result = chain.proceed();
                if (!ReloadLifecycle.isActive()) return result;
                Object viewArg = chain.getArg(0);
                Object itemArg = chain.getArg(1);
                if (viewArg instanceof View view && itemArg != null) {
                    try {
                        Object info = getHeadsetInfo.invoke(itemArg);
                        if (info != null) {
                            apply(view, info, powerField, macField, nameField, deviceState);
                            applyCardIcon(chain.getThisObject(), view.getContext(), info, macField, nameField, deviceState);
                        }
                    } catch (Throwable error) {
                        DiagnosticLog.w(TAG, "DeviceCenterBatteryHook p() failed", error);
                    }
                }
                return result;
            });
            break;
        }
        DiagnosticLog.i(TAG, "Device Center multi-battery hook ready");
    }

    private static void apply(
        View root,
        Object headsetInfo,
        Field powerField,
        Field macField,
        Field nameField,
        SharedPreferences deviceState
    ) {
        if (deviceState == null || !deviceState.getBoolean("enabled", false)) return;
        if (!isTargetHeadset(headsetInfo, macField, nameField, deviceState)) return;

        Context context = root.getContext();
        String pkg = context.getPackageName();
        Resources res = context.getResources();
        int mlBatteryId = res.getIdentifier("mlBatteryView", "id", pkg);
        if (mlBatteryId == 0) return;
        View batteryView = root.findViewById(mlBatteryId);
        if (!(batteryView instanceof LinearLayout batteryLayout)) return;

        int iconId = res.getIdentifier("device_battery_icon", "id", pkg);
        int textId = res.getIdentifier("device_battery", "id", pkg);
        View origIcon = iconId != 0 ? batteryLayout.findViewById(iconId) : null;
        TextView origText = textId != 0 ? batteryLayout.findViewById(textId) : null;
        View multiContainer = batteryLayout.findViewWithTag(CONTAINER_TAG);

        List<?> power = readPower(headsetInfo, powerField);
        if (power == null || power.size() < 6) {
            restoreSingleView(origIcon, origText, multiContainer);
            return;
        }

        int box = validBattery(power.get(0));
        int left = validBattery(power.get(1));
        int right = validBattery(power.get(2));
        boolean boxCharging = isCharging(power.get(3));
        boolean leftCharging = isCharging(power.get(4));
        boolean rightCharging = isCharging(power.get(5));

        if (!deviceState.getBoolean("device_center_multi_battery", false)) {
            restoreSingleView(origIcon, origText, multiContainer);
            if (left >= 0 && right >= 0) {
                int min = Math.min(left, right);
                boolean charging = left < right ? leftCharging : (right < left ? rightCharging : (leftCharging || rightCharging));
                if (charging) invokeSetBattery(batteryLayout, min, true);
            }
            return;
        }

        if (left < 0 && right < 0 && box < 0) {
            batteryLayout.setVisibility(View.GONE);
            return;
        }

        batteryLayout.setVisibility(View.VISIBLE);
        if (origIcon != null) origIcon.setVisibility(View.GONE);
        if (origText != null) origText.setVisibility(View.GONE);

        LinearLayout container;
        if (multiContainer instanceof LinearLayout existing) {
            container = existing;
            container.removeAllViews();
            container.setVisibility(View.VISIBLE);
        } else {
            container = new LinearLayout(context);
            container.setTag(CONTAINER_TAG);
            container.setOrientation(LinearLayout.HORIZONTAL);
            container.setGravity(Gravity.CENTER_VERTICAL);
            batteryLayout.addView(container, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        float textSizePx = origText != null ? origText.getTextSize() : dp(res, 11);
        int textColor = origText != null ? origText.getCurrentTextColor() : 0xCCFFFFFF;
        Typeface typeface = origText != null ? origText.getTypeface() : null;

        int leftIconRes = res.getIdentifier("icon_headset_battery_left", "drawable", pkg);
        int rightIconRes = res.getIdentifier("icon_headset_battery_right", "drawable", pkg);
        int caseIconRes = res.getIdentifier("icon_headset_battery_case", "drawable", pkg);
        int chargeIconRes = res.getIdentifier("icon_headset_battery_charging", "drawable", pkg);

        boolean hasLeft = left >= 0;
        boolean hasRight = right >= 0;
        boolean hasBox = box >= 0;
        boolean mergeBuds = hasLeft && hasRight
            && Math.abs(left - right) <= MERGE_DIFF_THRESHOLD
            && leftCharging == rightCharging;

        if (mergeBuds) {
            addPairBatteryItem(context, res, container, leftIconRes, rightIconRes,
                Math.min(left, right), leftCharging, chargeIconRes,
                textSizePx, textColor, typeface, false);
        } else {
            if (hasLeft) {
                addSingleBatteryItem(context, res, container, leftIconRes, dp(res, 7), dp(res, 12),
                    left, leftCharging, chargeIconRes, textSizePx, textColor, typeface, false);
            }
            if (hasRight) {
                addSingleBatteryItem(context, res, container, rightIconRes, dp(res, 7), dp(res, 12),
                    right, rightCharging, chargeIconRes, textSizePx, textColor, typeface,
                    container.getChildCount() > 0);
            }
        }
        if (hasBox) {
            addSingleBatteryItem(context, res, container, caseIconRes, dp(res, 12), dp(res, 12),
                box, boxCharging, chargeIconRes, textSizePx, textColor, typeface,
                container.getChildCount() > 0);
        }
        if (container.getChildCount() > 1) {
            hideAuxStatusViews(root, res, pkg);
        }
    }

    private static void hideAuxStatusViews(View root, Resources res, String pkg) {
        for (String name : new String[] { "tvAncMode", "tvSpatialAudio", "tvSeparator1", "tvSeparator2" }) {
            int id = res.getIdentifier(name, "id", pkg);
            View v = id != 0 ? root.findViewById(id) : null;
            if (v != null) v.setVisibility(View.GONE);
        }
    }

    private static void applyCardIcon(
        Object holder,
        Context context,
        Object headsetInfo,
        Field macField,
        Field nameField,
        SharedPreferences deviceState
    ) {
        if (holder == null || context == null || deviceState == null || !deviceState.getBoolean("enabled", false)) return;
        if (!isTargetHeadset(headsetInfo, macField, nameField, deviceState)) return;
        try {
            Object itemViewObj = holder.getClass().getField("itemView").get(holder);
            if (!(itemViewObj instanceof View itemView)) return;
            Resources res = context.getResources();
            int ivId = res.getIdentifier("ivItem", "id", context.getPackageName());
            ImageView ivItem = ivId != 0 ? itemView.findViewById(ivId) : null;
            if (ivItem == null) return;
            String artworkName = HeadsetModels.of(deviceState.getString("model", ""),
                deviceState.getInt("panel_product", -1)).artwork + "_pair";
            Drawable drawable = loadArtworkDrawable(context, artworkName);
            if (drawable != null) ivItem.setImageDrawable(new InsetDrawable(drawable, 0.22f));
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "DeviceCenterBatteryHook card icon failed", error);
        }
    }

    private static Drawable loadArtworkDrawable(Context host, String artworkName) throws PackageManager.NameNotFoundException {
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
        return state == null ? null : state.newDrawable(host.getResources()).mutate();
    }

    private static void restoreSingleView(View origIcon, View origText, View multiContainer) {
        if (multiContainer != null) multiContainer.setVisibility(View.GONE);
        if (origIcon != null) origIcon.setVisibility(View.VISIBLE);
        if (origText != null) origText.setVisibility(View.VISIBLE);
    }

    private static void addPairBatteryItem(
        Context context,
        Resources res,
        LinearLayout parent,
        int leftIconRes,
        int rightIconRes,
        int level,
        boolean charging,
        int chargeIconRes,
        float textSizePx,
        int textColor,
        Typeface typeface,
        boolean addStartMargin
    ) {
        LinearLayout item = createItemRow(context, res, addStartMargin);
        if (leftIconRes != 0) {
            ImageView leftIv = new ImageView(context);
            leftIv.setImageResource(leftIconRes);
            item.addView(leftIv, new LinearLayout.LayoutParams(dp(res, 6), dp(res, 11)));
        }
        if (rightIconRes != 0) {
            ImageView rightIv = new ImageView(context);
            rightIv.setImageResource(rightIconRes);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(res, 6), dp(res, 11));
            lp.setMarginStart(dp(res, 0.5f));
            item.addView(rightIv, lp);
        }
        appendLabelAndCharge(context, res, item, level, charging, chargeIconRes, textSizePx, textColor, typeface);
        parent.addView(item);
    }

    private static void addSingleBatteryItem(
        Context context,
        Resources res,
        LinearLayout parent,
        int iconRes,
        int iconW,
        int iconH,
        int level,
        boolean charging,
        int chargeIconRes,
        float textSizePx,
        int textColor,
        Typeface typeface,
        boolean addStartMargin
    ) {
        LinearLayout item = createItemRow(context, res, addStartMargin);
        if (iconRes != 0) {
            ImageView iv = new ImageView(context);
            iv.setImageResource(iconRes);
            item.addView(iv, new LinearLayout.LayoutParams(iconW, iconH));
        }
        appendLabelAndCharge(context, res, item, level, charging, chargeIconRes, textSizePx, textColor, typeface);
        parent.addView(item);
    }

    private static LinearLayout createItemRow(Context context, Resources res, boolean addStartMargin) {
        LinearLayout item = new LinearLayout(context);
        item.setOrientation(LinearLayout.HORIZONTAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (addStartMargin) rowLp.setMarginStart(dp(res, 6));
        item.setLayoutParams(rowLp);
        return item;
    }

    private static void appendLabelAndCharge(
        Context context,
        Resources res,
        LinearLayout item,
        int level,
        boolean charging,
        int chargeIconRes,
        float textSizePx,
        int textColor,
        Typeface typeface
    ) {
        TextView tv = new TextView(context);
        tv.setText(level + "%");
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx);
        tv.setTextColor(textColor);
        if (typeface != null) tv.setTypeface(typeface);
        tv.setIncludeFontPadding(false);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tvLp.setMarginStart(dp(res, 2));
        item.addView(tv, tvLp);

        if (charging && chargeIconRes != 0) {
            ImageView chargeIv = new ImageView(context);
            chargeIv.setImageResource(chargeIconRes);
            LinearLayout.LayoutParams chargeLp = new LinearLayout.LayoutParams(dp(res, 6), dp(res, 10));
            chargeLp.setMarginStart(dp(res, 1));
            item.addView(chargeIv, chargeLp);
        }
    }

    private static void invokeSetBattery(View batteryLayout, int level, boolean charging) {
        try {
            Method setBattery = batteryLayout.getClass().getMethod("setBattery", Integer.class, boolean.class);
            setBattery.invoke(batteryLayout, level, charging);
        } catch (Throwable ignored) { }
    }

    private static boolean isTargetHeadset(
        Object headsetInfo,
        Field macField,
        Field nameField,
        SharedPreferences deviceState
    ) {
        String boundMac = deviceState.getString("address", "");
        String mac = readString(headsetInfo, macField);
        if (boundMac != null && !boundMac.isEmpty() && mac != null && !mac.isEmpty()) {
            return boundMac.equalsIgnoreCase(mac);
        }
        String name = readString(headsetInfo, nameField);
        if (name == null || name.isEmpty()) return false;
        String boundName = deviceState.getString("name", "");
        return (boundName != null && !boundName.isEmpty() && name.equalsIgnoreCase(boundName))
            || name.toLowerCase(java.util.Locale.ROOT).contains("airpods");
    }

    private static List<?> readPower(Object headsetInfo, Field powerField) {
        try {
            Object val = powerField.get(headsetInfo);
            return val instanceof List<?> list ? list : null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static String readString(Object target, Field field) {
        try {
            Object val = field.get(target);
            return val instanceof String s ? s : null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    private static int validBattery(Object val) {
        if (!(val instanceof Number n)) return -1;
        int level = n.intValue();
        return level >= 0 && level <= 100 ? level : -1;
    }

    private static boolean isCharging(Object val) {
        return val instanceof Number n && n.intValue() == 1;
    }

    private static int dp(Resources res, float value) {
        return Math.max(1, Math.round(value * res.getDisplayMetrics().density));
    }
}
