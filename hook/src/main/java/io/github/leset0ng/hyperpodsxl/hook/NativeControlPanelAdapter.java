package io.github.leset0ng.hyperpodsxl.hook;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Extends the existing native selector with acknowledged adaptive control. */
final class NativeControlPanelAdapter {
    private static final float DISABLED_ALPHA = 0.3f;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final String GLYPH_CONVERSATION = new String(Character.toChars(0x101148)); // person.wave.2.fill
    private static final String GLYPH_SPATIAL = new String(Character.toChars(0x101028)); // person.spatialaudio.fill
    /** getIdentifier walks the host's resource tables; the same names are looked up on every refresh. */
    private final Map<String, Integer> resourceIds = new HashMap<>();

    private int resourceId(View view, String name, String type) {
        String pkg = view.getContext().getPackageName();
        String key = pkg + '|' + type + '|' + name;
        Integer cached = resourceIds.get(key);
        if (cached != null) return cached;
        int id = view.getResources().getIdentifier(name, type, pkg);
        resourceIds.put(key, id);
        return id;
    }
    private static volatile NativeControlPanelAdapter installedAdapter;
    private static final Uri REPOSITORY = Uri.parse("content://com.android.bluetooth.ble.app.headsetdata.provider/airpodsRepository");
    private final SharedPreferences preferences;
    private final Typeface symbolTypeface;
    private final Method deviceInfo;
    private final Field address;
    private final Method modeVisible;
    private final Method updateHeight;
    private final Method addItem;
    private final Method selectItem;
    private final Method updateMode;
    private final Method artwork;
    private final Field nativeItems;
    private final Class<?> detailType;
    private final Method updateState;
    private final Field headsetIcon;
    private final Method synergySetState;
    private final Object synergyDisableState;
    private final Method clearMaterial;
    private String cardArtworkName;
    private Drawable.ConstantState cardArtwork;
    private final Field ancSection;
    private final Field sectionOwner;
    private final Field currentNativeMode;
    private final Class<?> cardType;
    private final Class<?> itemType;
    private final Set<View> details = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Set<View> styledVolumeDetails = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Map<ViewGroup, Panel> panels = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<View, Object> synergyStates = Collections.synchronizedMap(new WeakHashMap<>());
    private final ThreadLocal<Boolean> replayingSynergy = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable synchronize = this::synchronizePanels;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private PanelSpatialRequest spatialRequest;
    private String lastTargetDiagnostic;
    private volatile long lastWakeRequestedAt;
    private volatile boolean closed;
    private final AtomicInteger pendingCommands = new AtomicInteger();
    private final ExecutorService commands = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "HyperPods-native-controls");
        thread.setDaemon(true);
        return thread;
    });

    private static final class Panel {
        final WeakReference<View> detail;
        final WeakReference<ViewGroup> card;
        final WeakReference<View> adaptive;
        final List<WeakReference<View>> nativeOrder = new ArrayList<>();
        final View.OnClickListener[] originalListeners = new View.OnClickListener[4];
        WeakReference<AdaptiveExpandedView> expandedView;
        WeakReference<PanelToggleRow> conversationRow;
        WeakReference<PanelToggleRow> spatialRow;
        boolean hidNativeSpatial;
        String address;
        long lastRequest;
        long lastAdaptiveRequest;
        long lastConversationRequest;
        long lastSpatialRequest;
        int lastMode;
        int optimisticMode;
        long optimisticUntil;
        int optimisticAdaptive = -1;
        long optimisticAdaptiveUntil;
        int optimisticConversation;
        long optimisticConversationUntil;
        CharSequence originalTitleText;
        Runnable restoreTitleTask;
        Panel(View detail, View adaptive, String address, ViewGroup card) {
            this.detail = new WeakReference<>(detail);
            this.card = new WeakReference<>(card);
            this.adaptive = new WeakReference<>(adaptive);
            this.address = address;
            for (int i = 0; i < card.getChildCount(); i++) nativeOrder.add(new WeakReference<>(card.getChildAt(i)));
        }

        void arrange(ViewGroup card, boolean boundDevice) {
            if (nativeOrder.size() != 4 || card.getChildCount() < 4) return;
            List<View> items = new ArrayList<>();
            for (WeakReference<View> reference : nativeOrder) {
                View item = reference.get();
                if (item == null || item.getParent() != card) return;
                items.add(item);
            }
            // The native selection API indexes its private item list, not the
            // child hierarchy. Keep that list and all original listeners intact.
            int[] order = boundDevice ? new int[] {2, 0, 3, 1} : new int[] {0, 1, 2, 3};
            for (int position = 0; position < order.length; position++) {
                View item = items.get(order[position]);
                if (card.getChildAt(position) == item) continue;
                card.removeView(item);
                card.addView(item, position);
            }
        }
    }

    private NativeControlPanelAdapter(ClassLoader loader, SharedPreferences preferences, Typeface symbolTypeface) throws Exception {
        this.preferences = preferences;
        this.symbolTypeface = symbolTypeface;
        detailType = Class.forName("com.miui.circulateplus.world.headset.HeadSetsDetail", false, loader);
        cardType = Class.forName("com.miui.circulate.world.headset.ui.HeadsetSelectCardView", false, loader);
        nativeItems = onlyField(cardType, List.class);
        itemType = Class.forName("com.miui.circulate.world.headset.ui.HeadsetSelectItemView", false, loader);
        deviceInfo = detailType.getMethod("getHeadsetDeviceInfo");
        address = deviceInfo.getReturnType().getField("mac");
        modeVisible = detailType.getMethod("setModeVisible", boolean.class);
        updateHeight = detailType.getMethod("W");
        addItem = cardType.getMethod("a", int.class, int.class);
        selectItem = cardType.getMethod("b", int.class);
        Class<?> sectionType = Class.forName("com.miui.circulateplus.world.headset.r", false, loader);
        ancSection = onlyField(detailType, sectionType);
        sectionOwner = onlyField(sectionType, detailType);
        // M(int) writes the mode to b. MiLink 18.2.5 also stores the headset type in a mutable int.
        currentNativeMode = sectionType.getDeclaredField("b");
        if (currentNativeMode.getType() != int.class ||
            (currentNativeMode.getModifiers() & (Modifier.STATIC | Modifier.FINAL)) != 0) {
            throw new NoSuchFieldException(sectionType.getName() + ": current ANC mode");
        }
        currentNativeMode.setAccessible(true);
        updateMode = sectionType.getDeclaredMethod("M", int.class);
        updateMode.setAccessible(true);
        artwork = detailType.getDeclaredMethod("C", deviceInfo.getReturnType());
        artwork.setAccessible(true);
        // a0() sets the card image from a single generic AirPods drawable on every state update.
        // Without it the card keeps that drawable; the controls do not depend on it.
        Method state = null;
        Field icon = null;
        try {
            state = detailType.getDeclaredMethod("a0");
            icon = onlyField(detailType, ImageView.class);
        } catch (ReflectiveOperationException error) {
            DiagnosticLog.w("HyperPods-XL", "Native headset card artwork unavailable", error);
        }
        updateState = state;
        headsetIcon = icon;
        Method setState = null;
        Object disable = null;
        try {
            Class<?> synergy = Class.forName("com.miui.circulate.world.sticker.ui.SynergyView", false, loader);
            Method resolved = synergy.getMethod("setState", findSynergyStateType(synergy));
            @SuppressWarnings({"unchecked", "rawtypes"})
            Class<? extends Enum> enumType = (Class<? extends Enum>) resolved.getParameterTypes()[0];
            disable = Enum.valueOf(enumType, "DISABLE");
            setState = resolved;
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native SynergyView state hook unavailable", error);
        }
        synergySetState = setState;
        synergyDisableState = disable;
        Method clearMat = null;
        try {
            clearMat = Class.forName("com.milink.util.MaterialUtils", false, loader).getMethod("k", View.class);
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
        clearMaterial = clearMat;
    }

    private static Class<?> findSynergyStateType(Class<?> synergy) throws NoSuchMethodException {
        for (Method candidate : synergy.getMethods()) {
            if ("setState".equals(candidate.getName()) && candidate.getParameterCount() == 1 && candidate.getParameterTypes()[0].isEnum()) {
                return candidate.getParameterTypes()[0];
            }
        }
        throw new NoSuchMethodException(synergy.getName() + ".setState(Enum)");
    }

    private static Field onlyField(Class<?> owner, Class<?> type) throws ReflectiveOperationException {
        List<Field> fields = new ArrayList<>();
        for (Field field : owner.getDeclaredFields())
            if (field.getType() == type) fields.add(field);
        if (fields.size() != 1) throw new NoSuchFieldException(owner.getName() + ": ambiguous " + type.getName());
        Field result = fields.get(0);
        result.setAccessible(true);
        return result;
    }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        NativeControlPanelAdapter adapter = new NativeControlPanelAdapter(
            loader, preferences, SystemUiHandleIconHook.symbolTypeface(module));
        ReloadLifecycle.add(adapter::close);
        ReloadLifecycle.rejectWhile(() -> adapter.pendingCommands.get() != 0);
        module.hook(adapter.artwork).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            try {
                Object info = chain.getArg(0);
                String target = info == null ? null : (String) adapter.address.get(info);
                if (adapter.artworkTarget(target)) {
                    View detail = (View) chain.getThisObject();
                    int icon = adapter.resourceId(detail, "circulate_airpods_headset_icon", "drawable");
                    if (icon != 0) return icon;
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native AirPods artwork unavailable", error);
            }
            return chain.proceed();
        });
        if (adapter.updateState != null) module.hook(adapter.updateState).intercept(chain -> {
            Object result = chain.proceed();
            if (!adapter.active()) return result;
            View detail = (View) chain.getThisObject();
            try {
                adapter.refresh(detail);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native headset controls refresh unavailable", error);
            }
            try {
                Object info = adapter.deviceInfo.invoke(detail);
                String target = info == null ? null : (String) adapter.address.get(info);
                if (adapter.artworkTarget(target)) adapter.applyCardArtwork(detail);
            } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native headset card artwork unavailable", error);
            }
            return result;
        });
        Method attached = adapter.detailType.getDeclaredMethod("onAttachedToWindow");
        module.hook(attached).intercept(chain -> {
            Object result = chain.proceed();
            if (!adapter.active()) return result;
            try {
                adapter.refresh((View) chain.getThisObject());
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native headset controls attachment unavailable", error);
            }
            return result;
        });
        module.hook(adapter.selectItem).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            if (chain.getThisObject() instanceof View card) {
                View owner = adapter.enclosingDetail(card);
                if (owner != null && adapter.isDisconnectedDetail(owner) && !adapter.isSmartRoutingStandbyDetail(owner)) {
                    return null;
                }
            }
            Panel panel = adapter.panels.get(chain.getThisObject());
            if (panel != null) {
                try {
                    View detail = panel.detail.get();
                    int confirmed = detail == null ? 0 : adapter.confirmedMode(detail);
                    int mode = adapter.effectiveMode(panel, confirmed);
                    if (mode >= 1 && mode <= 4) {
                        if (panel.lastMode == mode) return null;
                        return chain.proceed(new Object[] {index(mode)});
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-XL", "Native headset selection unavailable", error);
                }
            }
            return chain.proceed();
        });
        module.hook(adapter.updateMode).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            View detail = null;
            try {
                detail = (View) adapter.sectionOwner.get(chain.getThisObject());
                if (adapter.refresh(detail)) {
                    // Both provider updates and optimistic click callbacks enter here.
                    // Native unknown-mode handling hides and rebuilds the section for
                    // adaptive; update its state in place instead.
                    return null;
                }
            }
            catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native adaptive panel adapter unavailable", error);
            }
            Object result = chain.proceed();
            if (detail != null) {
                try { adapter.applyControlAvailability(detail); }
                catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-XL", "Native disconnected controls update unavailable", error);
                }
            }
            return result;
        });
        if (adapter.synergySetState != null && adapter.synergyDisableState != null) {
            module.hook(adapter.synergySetState).intercept(chain -> {
                if (!adapter.active() || Boolean.TRUE.equals(adapter.replayingSynergy.get())) return chain.proceed();
                Object requested = chain.getArg(0);
                View view = (View) chain.getThisObject();
                if (requested != null && requested != adapter.synergyDisableState) adapter.synergyStates.put(view, requested);
                View detail = adapter.enclosingDetail(view);
                if (detail != null) {
                    try {
                        if (adapter.isDisconnectedDetail(detail)) {
                            view.setEnabled(false);
                            view.setClickable(false);
                            return chain.proceed(new Object[] {adapter.synergyDisableState});
                        }
                        if (adapter.isBoundConnectedDetail(detail)) {
                            view.setEnabled(true);
                            view.setClickable(true);
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}
                }
                return chain.proceed();
            });
        }
        try {
            Method dispatchKey = adapter.detailType.getMethod("dispatchKeyEvent", KeyEvent.class);
            module.hook(dispatchKey).intercept(chain -> {
                if (adapter.active() && chain.getArg(0) instanceof KeyEvent event &&
                    (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN)) {
                    try {
                        if (adapter.isDisconnectedDetail((View) chain.getThisObject())) return false;
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native volume key guard unavailable", error);
        }
        adapter.listen();
        installedAdapter = adapter;
        // Package lifecycle callbacks are not replayed by libxposed after reload.
        // Reattach to an already visible headset detail after the old item is removed.
        adapter.main.post(adapter::refreshOpenWindows);
        DiagnosticLog.i("HyperPods-XL", "Native adaptive headset panel adapter ready");
    }

    private void listen() {
        listener = (prefs, key) -> {
            if (!active()) return;
            if (key == null || "panel_anc".equals(key) || "panel_anc_pending".equals(key) ||
                "panel_anc_available".equals(key) || "panel_adaptive".equals(key) ||
                "panel_adaptive_available".equals(key) || "panel_conversation".equals(key) ||
                "panel_conversation_available".equals(key) || "panel_conversation_pending".equals(key) ||
                "panel_spatial_enabled".equals(key) || "panel_spatial_mode".equals(key) ||
                "panel_spatial_available".equals(key) || "panel_spatial_pending".equals(key) ||
                "panel_spatial_calibrated".equals(key) ||
                "native_connected".equals(key) || "panel_readback_until".equals(key) ||
                "panel_audio_route".equals(key) || "panel_model".equals(key) ||
                "address".equals(key) || "enabled".equals(key) ||
                "smart_routing_awake".equals(key)) {
                scheduleSynchronize();
            }
        };
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    private synchronized void scheduleSynchronize() {
        if (!active()) return;
        main.removeCallbacks(synchronize);
        main.postDelayed(synchronize, 50);
    }

    private void synchronizePanels() {
        if (!active()) return;
        reconcileSpatial();
        List<View> attached = new ArrayList<>();
        synchronized (details) {
            for (View detail : details) if (detail.isAttachedToWindow()) attached.add(detail);
        }
        for (View detail : attached) {
            try {
                refresh(detail);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native headset acknowledgment refresh unavailable", error);
            }
        }
    }

    private boolean fresh(String target) {
        return freshTarget(target) && preferences.getBoolean("panel_anc_available", false);
    }

    private boolean artworkTarget(String target) {
        return freshTarget(target) || (active() && NativeDeviceCenterAdapter.isBatteryTarget(preferences, target));
    }

    private boolean freshTarget(String target) {
        if (!active()) return false;
        boolean matches = NativeControlWire.isPresentationTarget(target, preferences.getString("address", ""),
            preferences.getString("panel_model", ""), preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false), preferences.getBoolean("panel_audio_route", false),
            preferences.getLong("panel_readback_until", 0), preferences.getLong("panel_heartbeat", -1),
            SystemClock.elapsedRealtime());
        String state = "matched=" + matches + " targetPresent=" + (target != null)
            + " boundMatches=" + (target != null && target.equalsIgnoreCase(preferences.getString("address", "")))
            + " model=" + preferences.getString("panel_model", "")
            + " enabled=" + preferences.getBoolean("enabled", false)
            + " connected=" + preferences.getBoolean("native_connected", false)
            + " heartbeatFresh=" + (SystemClock.elapsedRealtime() - preferences.getLong("panel_heartbeat", -1) <= 30000);
        if (!state.equals(lastTargetDiagnostic)) {
            lastTargetDiagnostic = state;
            DiagnosticLog.i("HyperPods-XL", "Native panel target: " + state);
        }
        return matches;
    }

    /**
     * The bound headset's own pair artwork, decoded once per product and shared across card updates.
     * The card sizes its image by height. The ROM's AirPods icon is a 560 px square whose earbuds span
     * 298 px across, so the edge-to-edge pair is centered in a square with the same proportion.
     */
    private Drawable cardArtwork(Context host) throws PackageManager.NameNotFoundException {
        String name = HeadsetModels.of(preferences.getString("panel_model", ""),
            preferences.getInt("panel_product", -1)).artwork + "_pair";
        if (!name.equals(cardArtworkName)) {
            Context module = host.createPackageContext(NativeControlWire.APP, 0);
            int id = module.getResources().getIdentifier(name, "drawable", NativeControlWire.APP);
            Drawable drawable = id == 0 ? null : module.getDrawable(id);
            cardArtwork = drawable == null ? null : drawable.getConstantState();
            cardArtworkName = name;
        }
        if (cardArtwork == null) return null;
        Drawable pair = cardArtwork.newDrawable(host.getResources());
        int width = pair.getIntrinsicWidth(), height = pair.getIntrinsicHeight();
        if (width <= 0 || height <= 0) return pair;
        int side = Math.max(Math.round(width * 560f / 298f), height);
        int horizontal = (side - width) / 2, vertical = (side - height) / 2;
        return new InsetDrawable(pair, horizontal, vertical, side - width - horizontal, side - height - vertical);
    }

    /** Returns false when the module artwork is unavailable and the card keeps the ROM's image. */
    private boolean applyCardArtwork(View detail) throws ReflectiveOperationException, PackageManager.NameNotFoundException {
        if (headsetIcon == null) return false;
        Drawable drawable = cardArtwork(detail.getContext());
        if (drawable == null || !(headsetIcon.get(detail) instanceof ImageView icon)) return false;
        icon.setImageDrawable(drawable);
        return true;
    }

    private int confirmedMode(View detail) throws ReflectiveOperationException {
        Object info = deviceInfo.invoke(detail);
        String target = info == null ? null : (String) address.get(info);
        boolean live = fresh(target);
        boolean standby = isSmartRoutingStandbyDetail(detail);
        boolean smartLive = freshTarget(target) && preferences.getBoolean("smart_routing_awake", false);
        if (!live && !standby && !smartLive) return 0;
        int mode = preferences.getInt("panel_anc", 0);
        if (mode >= 1 && mode <= 4) return mode;
        return (standby || smartLive) ? 2 : 0;
    }

    private int effectiveMode(Panel panel, int confirmed) {
        if (panel == null || panel.optimisticMode == 0) return confirmed;
        long now = SystemClock.elapsedRealtime();
        if (confirmed == panel.optimisticMode || now > panel.optimisticUntil) {
            panel.optimisticMode = 0;
            return confirmed;
        }
        return panel.optimisticMode;
    }

    private int effectiveAdaptive(Panel panel, int confirmed) {
        if (panel == null || panel.optimisticAdaptive < 0) return confirmed;
        long now = SystemClock.elapsedRealtime();
        if (confirmed == panel.optimisticAdaptive || now > panel.optimisticAdaptiveUntil) {
            panel.optimisticAdaptive = -1;
            return confirmed;
        }
        return panel.optimisticAdaptive;
    }

    private int effectiveConversation(Panel panel, int confirmed) {
        if (panel == null || panel.optimisticConversation == 0) return confirmed;
        long now = SystemClock.elapsedRealtime();
        if (confirmed == panel.optimisticConversation || now > panel.optimisticConversationUntil) {
            panel.optimisticConversation = 0;
            return confirmed;
        }
        return panel.optimisticConversation;
    }

    private int confirmedSpatialMode() {
        return preferences.getInt("panel_spatial_mode",
            preferences.getBoolean("panel_spatial_enabled", false) ? SpatialWire.MODE_FIXED : SpatialWire.MODE_OFF);
    }

    private boolean spatialReady() {
        return preferences.getBoolean("native_connected", false) &&
            preferences.getLong("panel_readback_until", 0) == 0 &&
            preferences.getBoolean("panel_audio_route", false) &&
            preferences.getBoolean("panel_spatial_available", false);
    }

    private void reconcileSpatial() {
        if (spatialRequest != null && !spatialRequest.waiting(preferences.getString("address", ""),
                spatialReady(), confirmedSpatialMode(), preferences.getBoolean("panel_spatial_pending", false),
                SystemClock.elapsedRealtime())) {
            spatialRequest = null;
        }
    }

    private void endSpatial(PanelSpatialRequest request) {
        if (spatialRequest != request) return; // Stale callback from another request or headset.
        spatialRequest = null;
        synchronizePanels();
    }

    private boolean refresh(View detail) throws ReflectiveOperationException {
        if (!active()) return false;
        // Track the card before the first AACP report. The hub may become ready
        // after attachment without another native mode callback.
        details.add(detail);
        Context context = detail.getContext();
        String pkg = context.getPackageName();
        maybeRequestStealthWake(detail);
        int cardId = resourceId(detail, "anc_select_card", "id");
        int titleId = resourceId(detail, "anc_card_text", "id");
        if (cardId == 0 || titleId == 0) return false;
        View view = detail.findViewById(cardId);
        View title = detail.findViewById(titleId);
        if (!(view instanceof ViewGroup card) || !cardType.isInstance(card) || title == null) return false;
        int mode = confirmedMode(detail);
        boolean volumeStyled = styleNowPlayingVolumeBar(detail);
        Panel panel = panels.get(card);
        if (mode == 0) {
            if (panel != null) {
                setExpandedVisible(card, panel, false);
                setNativeItemsVisible(panel, true);
                panel.arrange(card, false);
                panel.lastMode = 0;
                boolean changed = hideToggleRow(panel.conversationRow);
                changed |= hideToggleRow(panel.spatialRow);
                restoreNativeSpatialVisibility(detail, panel);
                if (changed || volumeStyled) {
                    scheduleUpdateHeight(detail);
                }
            } else if (volumeStyled) {
                scheduleUpdateHeight(detail);
            }
            if (panel != null && panel.adaptive.get() != null) panel.adaptive.get().setVisibility(View.GONE);
            applyControlAvailability(detail);
            return false;
        }
        boolean layoutChanged = panel == null || card.getVisibility() != View.VISIBLE || title.getVisibility() != View.VISIBLE || volumeStyled;
        String target = preferences.getString("address", "");
        if (panel == null) {
            if (card.getChildCount() != 3) return false;
            for (int i = 0; i < 3; i++) if (!itemType.isInstance(card.getChildAt(i))) return false;
            int iconId = resourceId(detail, "headset_noise_cancel_selector", "drawable");
            int textId = resourceId(detail, "circulate_headset_control_anc_noise_cancel", "string");
            int toolsTextId = resourceId(detail, "tools_text", "id");
            if (iconId == 0 || textId == 0 || toolsTextId == 0) return false;
            // Add through the native API so its internal item list and index3 agree.
            // Keep the native backing-list indexes; only the visual child order changes.
            View adaptive = (View) addItem.invoke(card, iconId, textId);
            View labelView = adaptive.findViewById(toolsTextId);
            if (!(labelView instanceof TextView label)) {
                ((List<?>) nativeItems.get(card)).remove(adaptive);
                card.removeView(adaptive);
                return false;
            }
            label.setText(HookStrings.get(context, R.string.hook_adaptive));
            label.setContentDescription(HookStrings.get(context, R.string.hook_adaptive));
            panel = new Panel(detail, adaptive, target, card);
            panels.put(card, panel);
            Panel endpoint = panel;
            for (int i = 0; i < panel.nativeOrder.size(); i++) {
                View item = panel.nativeOrder.get(i).get();
                if (item == null) continue;
                if (i < panel.originalListeners.length && item != adaptive) {
                    panel.originalListeners[i] = readOnClickListener(item);
                }
                int itemMode = modeForNativeIndex(i);
                item.setOnClickListener(clicked -> requestMode(endpoint, clicked, itemMode));
            }
            applyAdaptiveIcon(adaptive);
        }
        View adaptive = panel.adaptive.get();
        if (adaptive == null || panel.nativeOrder.size() != 4 || adaptive.getParent() != card) return false;
        panel.address = target;
        int previousMode = panel.lastMode;
        int displayMode = effectiveMode(panel, mode);
        boolean expanded = displayMode == 4;
        AdaptiveExpandedView existingSlider = panel.expandedView == null ? null : panel.expandedView.get();
        boolean animatingSlotChange = previousMode != 0 && previousMode != displayMode && displayMode != 0;
        if (!expanded && !animatingSlotChange && (existingSlider == null || !existingSlider.isAnimatingTransition())) {
            setExpandedVisible(card, panel, false);
            setNativeItemsVisible(panel, true);
            adaptive.setVisibility(View.VISIBLE);
        }
        panel.arrange(card, true);
        Object section = ancSection.get(detail);
        if (section != null) currentNativeMode.setInt(section, switch (displayMode) { case 1 -> 2; case 2 -> 0; case 3 -> 1; default -> -1; });
        if (panel.lastMode != displayMode) {
            selectItem.invoke(card, index(displayMode));
            panel.lastMode = displayMode;
        }
        boolean standby = isSmartRoutingStandbyDetail(detail);
        boolean smartAwake = preferences.getBoolean("smart_routing_awake", false);
        boolean enabled = standby || smartAwake || (preferences.getBoolean("native_connected", false) &&
            preferences.getLong("panel_readback_until", 0) == 0 && !preferences.getBoolean("panel_anc_pending", false));
        if (standby) {
            applyControlAvailability(detail, true, false);
            applySelectCardAvailability(detail, "anc_select_card", pkg, !expanded, !expanded, false);
        } else {
            applyControlAvailability(detail, false, enabled && !expanded);
        }
        if (expanded) {
            setNativeItemsVisible(panel, false);
            AdaptiveExpandedView slider = ensureExpandedView(card, panel);
            int rawStrength = preferences.getInt("panel_adaptive", -1);
            boolean strengthReported = (preferences.getBoolean("panel_adaptive_available", false) || standby) &&
                rawStrength >= 0 && rawStrength <= 100;
            int strength = effectiveAdaptive(panel, strengthReported ? rawStrength : -1);
            slider.updateState(strength, enabled, enabled, standby);
            setExpandedVisible(card, panel, true);
            if (previousMode == 0) {
                slider.snapExpanded(true);
            } else if (previousMode != 4) {
                slider.animateToExpanded(visualSlotIndex(previousMode));
            }
        } else if (previousMode == 4 && existingSlider != null) {
            setNativeItemsVisible(panel, false);
            setExpandedVisible(card, panel, true);
            Panel endpointPanel = panel;
            existingSlider.animateToCollapsed(visualSlotIndex(displayMode), () -> {
                if (endpointPanel.lastMode == 4) return;
                setExpandedVisible(card, endpointPanel, false);
                setNativeItemsVisible(endpointPanel, true);
                View adp = endpointPanel.adaptive.get();
                if (adp != null) adp.setVisibility(View.VISIBLE);
            });
        } else if (previousMode != 0 && previousMode != displayMode && displayMode != 0) {
            setNativeItemsVisible(panel, false);
            AdaptiveExpandedView slider = ensureExpandedView(card, panel);
            slider.updateState(-1, enabled, false, standby);
            setExpandedVisible(card, panel, true);
            Panel endpointPanel = panel;
            slider.animateSlotSwitch(visualSlotIndex(previousMode), visualSlotIndex(displayMode), () -> {
                if (endpointPanel.lastMode == 4) return;
                setExpandedVisible(card, endpointPanel, false);
                setNativeItemsVisible(endpointPanel, true);
                View adp = endpointPanel.adaptive.get();
                if (adp != null) adp.setVisibility(View.VISIBLE);
            });
        }
        if (syncConversationRow(detail, card, title, panel, standby, smartAwake)) {
            layoutChanged = true;
        }
        if (syncSpatialRow(detail, card, title, panel)) {
            layoutChanged = true;
        }
        if (layoutChanged) {
            card.setVisibility(View.VISIBLE);
            title.setVisibility(View.VISIBLE);
            modeVisible.invoke(detail, true);
            scheduleUpdateHeight(detail);
        }
        return true;
    }

    private void scheduleUpdateHeight(View detail) {
        main.post(() -> {
            if (!active() || !detail.isAttachedToWindow()) return;
            try { updateHeight.invoke(detail); }
            catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native adaptive panel height unavailable", error);
            }
        });
    }

    private boolean hideToggleRow(WeakReference<PanelToggleRow> ref) {
        PanelToggleRow row = ref == null ? null : ref.get();
        if (row == null || row.getVisibility() == View.GONE) return false;
        row.setVisibility(View.GONE);
        return true;
    }

    private void restoreNativeSpatialVisibility(View detail, Panel panel) {
        if (detail == null || panel == null || !panel.hidNativeSpatial) return;
        int id = resourceId(detail, "audio_effect_view", "id");
        View nativeSpatial = id == 0 ? null : detail.findViewById(id);
        if (nativeSpatial != null && nativeSpatial.getVisibility() == View.GONE) {
            nativeSpatial.setVisibility(View.VISIBLE);
        }
        panel.hidNativeSpatial = false;
    }

    private boolean syncConversationRow(View detail, ViewGroup card, View title, Panel panel,
            boolean standby, boolean smartAwake) {
        int confirmed = preferences.getInt("panel_conversation", 0);
        boolean reported = preferences.getBoolean("panel_conversation_available", false) ||
            (standby && (confirmed == 1 || confirmed == 2));
        if (!reported || (confirmed != 1 && confirmed != 2)) {
            return hideToggleRow(panel.conversationRow);
        }
        PanelToggleRow row = ensureToggleRow(panel.conversationRow, card, card, title,
            GLYPH_CONVERSATION, R.string.hook_conversation_awareness, false,
            (clicked, checked) -> requestConversation(panel, clicked, checked ? 2 : 1));
        if (row == null) return false;
        panel.conversationRow = new WeakReference<>(row);
        boolean visibilityChanged = row.getVisibility() != View.VISIBLE;
        if (visibilityChanged) row.setVisibility(View.VISIBLE);
        int displayState = effectiveConversation(panel, confirmed);
        boolean pending = !standby && !smartAwake && preferences.getBoolean("panel_conversation_pending", false);
        boolean enabled = standby || smartAwake || (preferences.getBoolean("native_connected", false) &&
            preferences.getLong("panel_readback_until", 0) == 0 && !pending);
        row.updateState(displayState == 1, enabled, pending || panel.optimisticConversation != 0);
        return visibilityChanged;
    }

    private boolean syncSpatialRow(View detail, ViewGroup card, View title, Panel panel) {
        reconcileSpatial();
        if (!preferences.getBoolean("panel_spatial_available", false)) {
            restoreNativeSpatialVisibility(detail, panel);
            return hideToggleRow(panel.spatialRow);
        }
        PanelToggleRow conv = panel.conversationRow == null ? null : panel.conversationRow.get();
        View anchor = (conv != null && conv.getParent() == card.getParent()) ? conv : card;
        PanelToggleRow row = ensureToggleRow(panel.spatialRow, card, anchor, title,
            GLYPH_SPATIAL, R.string.hook_spatial_audio, true, null);
        if (row == null) return false;
        panel.spatialRow = new WeakReference<>(row);
        int nativeId = resourceId(detail, "audio_effect_view", "id");
        View nativeSpatial = nativeId == 0 ? null : detail.findViewById(nativeId);
        if (nativeSpatial != null && nativeSpatial.getVisibility() != View.GONE) {
            nativeSpatial.setVisibility(View.GONE);
            panel.hidNativeSpatial = true;
        }
        boolean visibilityChanged = row.getVisibility() != View.VISIBLE;
        if (visibilityChanged) row.setVisibility(View.VISIBLE);
        int rawMode = confirmedSpatialMode();
        boolean known = rawMode >= SpatialWire.MODE_OFF && rawMode <= SpatialWire.MODE_HEAD_TRACKING;
        boolean enabled = known && spatialReady();
        boolean waiting = enabled && (preferences.getBoolean("panel_spatial_pending", false) ||
            (spatialRequest != null && spatialRequest.address.equalsIgnoreCase(panel.address)));
        row.updateMenuState(known ? rawMode : SpatialWire.MODE_OFF,
            preferences.getBoolean("panel_spatial_calibrated", false), enabled, waiting,
            mode -> requestSpatial(panel, row, mode));
        return visibilityChanged;
    }

    private PanelToggleRow ensureToggleRow(WeakReference<PanelToggleRow> ref, ViewGroup card, View anchor,
            View title, String symbolGlyph, int labelRes, boolean menuMode, ToggleClickHandler onClick) {
        PanelToggleRow existing = ref == null ? null : ref.get();
        if (existing != null && existing.getParent() != null) return existing;
        if (!(card.getParent() instanceof LinearLayout parent) || parent.getOrientation() != LinearLayout.VERTICAL) {
            return null;
        }
        PanelToggleRow row = new PanelToggleRow(card.getContext(), card, title, symbolGlyph, labelRes, menuMode, onClick);
        float density = card.getResources().getDisplayMetrics().density;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.round(52f * density));
        lp.topMargin = Math.round(10f * density);
        if (card.getLayoutParams() instanceof ViewGroup.MarginLayoutParams cardLp) {
            lp.leftMargin = cardLp.leftMargin;
            lp.rightMargin = cardLp.rightMargin;
        }
        row.setLayoutParams(lp);
        int index = parent.indexOfChild(anchor);
        parent.addView(row, index >= 0 ? index + 1 : parent.getChildCount());
        return row;
    }

    private void requestConversation(Panel panel, View source, int targetState) {
        if (!active() || (targetState != 1 && targetState != 2)) return;
        try {
            View detail = panel.detail.get();
            long now = SystemClock.elapsedRealtime();
            boolean standby = isSmartRoutingStandbyDetail(detail);
            boolean smartAwake = preferences.getBoolean("smart_routing_awake", false);
            if (detail == null || (!standby && !(smartAwake && freshTarget(panel.address)) && (confirmedMode(detail) == 0 || !fresh(panel.address))) ||
                now - panel.lastConversationRequest < 250) return;
            if (!standby && !smartAwake && preferences.getBoolean("panel_conversation_pending", false)) return;
            if (panel.optimisticConversation == 0 && preferences.getInt("panel_conversation", 0) == targetState &&
                !preferences.getBoolean("panel_conversation_pending", false)) return;
            panel.lastConversationRequest = now;
            panel.optimisticConversation = targetState;
            panel.optimisticConversationUntil = now + 8_000L;
            main.postDelayed(synchronize, 8_200L);
            PanelToggleRow row = panel.conversationRow == null ? null : panel.conversationRow.get();
            if (row != null) row.updateState(targetState == 1, true, true);
            dispatchPanelCommand(panel.address, source, "hyperpods_conversation", targetState == 1 ? "01" : "02",
                standby, () -> {
                    panel.optimisticConversation = 0;
                    synchronizePanels();
                });
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native conversation awareness toggle unavailable", error);
        }
    }

    private void requestSpatial(Panel panel, PanelToggleRow row, int targetMode) {
        if (!active() || targetMode < SpatialWire.MODE_OFF || targetMode > SpatialWire.MODE_HEAD_TRACKING) return;
        long now = SystemClock.elapsedRealtime();
        PanelSpatialRequest request = new PanelSpatialRequest(panel.address, targetMode, now);
        try {
            reconcileSpatial();
            if (spatialRequest != null || panel.detail.get() == null || !fresh(panel.address) ||
                    !spatialReady() || now - panel.lastSpatialRequest < 250) return;
            boolean calibrated = preferences.getBoolean("panel_spatial_calibrated", false);
            if (targetMode == SpatialWire.MODE_HEAD_TRACKING && !calibrated) return;
            if (preferences.getBoolean("panel_spatial_pending", false)) return;
            int current = confirmedSpatialMode();
            if (current < SpatialWire.MODE_OFF || current > SpatialWire.MODE_HEAD_TRACKING || current == targetMode) return;
            panel.lastSpatialRequest = now;
            spatialRequest = request;
            row.updateMenuState(current, calibrated, false, true, null);
            // The ordinary refresh is debounced and may be removed by unrelated hub notifications.
            main.postDelayed(() -> endSpatial(request), PanelSpatialRequest.TIMEOUT_MS);
            String wireValue = String.format(Locale.ROOT, "%02X", targetMode);
            dispatchPanelCommand(request.address, row, "hyperpods_spatial", wireValue,
                false, () -> endSpatial(request));
        } catch (RuntimeException error) {
            endSpatial(request);
            DiagnosticLog.w("HyperPods-XL", "Native spatial audio mode change unavailable", error);
        }
    }

    private void dispatchPanelCommand(String target, View source, String key, String wireValue,
            boolean standby, Runnable onRejected) {
        Context context = source.getContext().getApplicationContext();
        pendingCommands.incrementAndGet();
        try { commands.execute(() -> {
            boolean spatial = "hyperpods_spatial".equals(key);
            boolean reject = spatial;
            try {
                if (spatial) {
                    if (!fresh(target) || !spatialReady()) return;
                } else if (!fresh(target) && !standby && !preferences.getBoolean("smart_routing_awake", false)) return;
                BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                if (manager == null || manager.getAdapter() == null) return;
                Bundle request = new Bundle();
                request.putString("extra_key", key);
                request.putString("extra_value", wireValue);
                request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                reject = result == null || result.getInt("extra_command_state", 0) != 1;
                if (reject) {
                    DiagnosticLog.w("HyperPods-XL", "Native " + key + " " + wireValue + " was not accepted");
                }
            } catch (RuntimeException error) {
                DiagnosticLog.w("HyperPods-XL", "Native " + key + " command unavailable", error);
            } finally {
                if (reject) main.post(onRejected);
                pendingCommands.decrementAndGet();
            }
        }); } catch (RuntimeException error) {
            pendingCommands.decrementAndGet();
            throw error;
        }
    }

    private void applyAdaptiveIcon(View adaptive) {
        try {
            Context host = adaptive.getContext();
            String pkg = host.getPackageName();
            int iconId = resourceId(adaptive, "tools_icon", "id");
            int selected = resourceId(adaptive, "headset_control_select_item_text_selected", "color");
            int unselected = resourceId(adaptive, "headset_control_select_item_text_unselected", "color");
            if (iconId == 0 || selected == 0 || unselected == 0 ||
                !(adaptive.findViewById(iconId) instanceof ImageView icon)) return;
            Context module = host.createPackageContext(NativeControlWire.APP, 0);
            int drawableId = module.getResources().getIdentifier("listening_adaptive", "drawable", NativeControlWire.APP);
            if (drawableId == 0) return;
            Drawable drawable = module.getDrawable(drawableId).mutate();
            drawable.setTintList(new ColorStateList(
                new int[][] {new int[] {android.R.attr.state_selected}, new int[0]},
                new int[] {host.getColor(selected), host.getColor(unselected)}));
            icon.setDuplicateParentStateEnabled(true);
            icon.setImageDrawable(drawable);
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native adaptive icon unavailable", error);
        }
    }

    private void maybeRequestStealthWake(View detail) {
        try {
            if (!isSmartRoutingStandbyDetail(detail)) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastWakeRequestedAt < 8_000L) return;
            lastWakeRequestedAt = now;
            String target = detailAddress(detail);
            Context appContext = detail.getContext().getApplicationContext();
            commands.execute(() -> {
                try {
                    appContext.getContentResolver().call(
                        Uri.parse(HubWire.PROVIDER_URI), HubWire.WAKE_CONTROL_METHOD, target, null);
                } catch (RuntimeException error) {
                    DiagnosticLog.w("HyperPods-XL", "Native panel stealth wake skipped", error);
                }
            });
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    private void requestMode(Panel panel, View clicked, int targetMode) {
        if (!active() || targetMode < 1 || targetMode > 4) return;
        try {
            View detail = panel.detail.get();
            long now = SystemClock.elapsedRealtime();
            boolean standby = isSmartRoutingStandbyDetail(detail);
            boolean smartAwake = preferences.getBoolean("smart_routing_awake", false);
            if (detail == null || (!standby && !(smartAwake && freshTarget(panel.address)) && (confirmedMode(detail) == 0 || !fresh(panel.address))) ||
                now - panel.lastRequest < 250) return;
            if (!standby && !smartAwake && preferences.getBoolean("panel_anc_pending", false)) return;
            if ((targetMode == 2 || targetMode == 4) && isSingleEarAncBlocked()) {
                int currentMode = panel.lastMode > 0 ? panel.lastMode : effectiveMode(panel, confirmedMode(detail));
                bounceModeAndWarn(panel, detail, clicked, currentMode, targetMode, standby);
                return;
            }
            if (panel.optimisticMode == 0 && preferences.getInt("panel_anc", 0) == targetMode &&
                !preferences.getBoolean("panel_anc_pending", false)) return;
            restoreTitleNotice(panel, detail);
            panel.lastRequest = now;
            panel.optimisticMode = targetMode;
            panel.optimisticUntil = now + 8_000L;
            refresh(detail);
            main.postDelayed(synchronize, 8_200L);
            clicked.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            String target = panel.address;
            String wireValue = new String(new char[]{HEX[(targetMode >> 4) & 0xf], HEX[targetMode & 0xf]});
            Context context = clicked.getContext().getApplicationContext();
            pendingCommands.incrementAndGet();
            try { commands.execute(() -> {
                try {
                    if (!fresh(target) && !standby && !preferences.getBoolean("smart_routing_awake", false)) return;
                    BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                    if (manager == null || manager.getAdapter() == null) return;
                    Bundle request = new Bundle();
                    request.putString("extra_key", "air_anc");
                    request.putString("extra_value", wireValue);
                    request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                    Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                    if (result == null || result.getInt("extra_command_state", 0) != 1)
                        DiagnosticLog.w("HyperPods-XL", "Native ANC request " + wireValue + " was not accepted");
                } catch (RuntimeException error) {
                    DiagnosticLog.w("HyperPods-XL", "Native ANC request unavailable", error);
                } finally {
                    pendingCommands.decrementAndGet();
                }
            }); } catch (RuntimeException error) {
                pendingCommands.decrementAndGet();
                throw error;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native listening control unavailable", error);
        }
    }

    private boolean isSingleEarAncBlocked() {
        return preferences.getInt("panel_one_bud_anc", 0) == 2 &&
            preferences.getInt("panel_wear_count", -1) == 1;
    }

    private void restoreTitleNotice(Panel panel, View detail) {
        if (panel.restoreTitleTask != null) {
            main.removeCallbacks(panel.restoreTitleTask);
            panel.restoreTitleTask = null;
        }
        if (panel.originalTitleText == null || detail == null) return;
        int titleId = resourceId(detail, "anc_card_text", "id");
        View title = titleId == 0 ? null : detail.findViewById(titleId);
        if (title instanceof TextView tv) {
            tv.setText(panel.originalTitleText);
        }
        panel.originalTitleText = null;
    }

    private void bounceModeAndWarn(Panel panel, View detail, View clicked, int previousMode, int targetMode, boolean standby) {
        clicked.performHapticFeedback(HapticFeedbackConstants.REJECT);
        ViewGroup card = panel.card.get();
        if (card != null && previousMode != 0 && previousMode != targetMode) {
            if (previousMode == 4) {
                AdaptiveExpandedView slider = panel.expandedView == null ? null : panel.expandedView.get();
                if (slider != null && slider.getParent() == card) {
                    float nudge = 10f * slider.getResources().getDisplayMetrics().density;
                    slider.animate().cancel();
                    slider.animate().translationX(nudge).setDuration(90L)
                        .withEndAction(() -> slider.animate().translationX(0f).setDuration(180L).start())
                        .start();
                }
            } else {
                setNativeItemsVisible(panel, false);
                AdaptiveExpandedView slider = ensureExpandedView(card, panel);
                slider.updateState(-1, true, false, standby);
                setExpandedVisible(card, panel, true);
                slider.animateSlotBounce(visualSlotIndex(previousMode), visualSlotIndex(targetMode), () -> {
                    if (panel.lastMode == 4) return;
                    setExpandedVisible(card, panel, false);
                    setNativeItemsVisible(panel, true);
                    View adp = panel.adaptive.get();
                    if (adp != null) adp.setVisibility(View.VISIBLE);
                });
            }
        }
        int titleId = resourceId(detail, "anc_card_text", "id");
        View title = titleId == 0 ? null : detail.findViewById(titleId);
        if (title instanceof TextView tv) {
            if (panel.originalTitleText == null) {
                panel.originalTitleText = tv.getText();
            }
            if (panel.restoreTitleTask != null) {
                main.removeCallbacks(panel.restoreTitleTask);
            }
            int msgRes = targetMode == 4 ? R.string.hook_place_both_airpods_adaptive : R.string.hook_place_both_airpods_anc;
            tv.setMaxLines(2);
            tv.setText(HookStrings.get(detail.getContext(), msgRes));
            panel.restoreTitleTask = () -> {
                panel.restoreTitleTask = null;
                if (panel.originalTitleText != null && detail.isAttachedToWindow()) {
                    tv.setText(panel.originalTitleText);
                }
                panel.originalTitleText = null;
            };
            main.postDelayed(panel.restoreTitleTask, 2_500L);
        }
    }

    private void requestAdaptive(Panel panel, View source, int targetStrength) {
        if (!active()) return;
        int clamped = Math.max(0, Math.min(100, targetStrength));
        try {
            View detail = panel.detail.get();
            long now = SystemClock.elapsedRealtime();
            boolean standby = isSmartRoutingStandbyDetail(detail);
            boolean smartAwake = preferences.getBoolean("smart_routing_awake", false);
            if (detail == null || (!standby && !(smartAwake && freshTarget(panel.address)) && (confirmedMode(detail) == 0 || !fresh(panel.address))) ||
                now - panel.lastAdaptiveRequest < 200) return;
            if (!standby && !smartAwake && preferences.getBoolean("panel_anc_pending", false)) return;
            if (panel.optimisticAdaptive < 0 && preferences.getInt("panel_adaptive", -1) == clamped &&
                !preferences.getBoolean("panel_anc_pending", false)) return;
            panel.lastAdaptiveRequest = now;
            panel.optimisticAdaptive = clamped;
            panel.optimisticAdaptiveUntil = now + 8_000L;
            main.postDelayed(synchronize, 8_200L);
            String target = panel.address;
            String wireValue = String.format(Locale.ROOT, "%02X", clamped);
            Context context = source.getContext().getApplicationContext();
            pendingCommands.incrementAndGet();
            try { commands.execute(() -> {
                try {
                    if (!fresh(target) && !standby && !preferences.getBoolean("smart_routing_awake", false)) return;
                    BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                    if (manager == null || manager.getAdapter() == null) return;
                    Bundle request = new Bundle();
                    request.putString("extra_key", "hyperpods_adaptive");
                    request.putString("extra_value", wireValue);
                    request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                    Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                    if (result == null || result.getInt("extra_command_state", 0) != 1)
                        DiagnosticLog.w("HyperPods-XL", "Native adaptive strength " + wireValue + " was not accepted");
                } catch (RuntimeException error) {
                    DiagnosticLog.w("HyperPods-XL", "Native adaptive strength unavailable", error);
                } finally {
                    pendingCommands.decrementAndGet();
                }
            }); } catch (RuntimeException error) {
                pendingCommands.decrementAndGet();
                throw error;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native adaptive slider unavailable", error);
        }
    }

    private AdaptiveExpandedView ensureExpandedView(ViewGroup card, Panel panel) {
        AdaptiveExpandedView existing = panel.expandedView == null ? null : panel.expandedView.get();
        if (existing != null && existing.getParent() == card) return existing;
        AdaptiveExpandedView view = new AdaptiveExpandedView(card.getContext(), panel);
        int height = measureNativeItemHeight(card, panel);
        view.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));
        view.setVisibility(View.GONE);
        card.addView(view);
        panel.expandedView = new WeakReference<>(view);
        return view;
    }

    private static int measureNativeItemHeight(ViewGroup card, Panel panel) {
        for (WeakReference<View> reference : panel.nativeOrder) {
            View item = reference.get();
            if (item == null) continue;
            if (item.getHeight() > 0) return item.getHeight();
            item.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            if (item.getMeasuredHeight() > 0) return item.getMeasuredHeight();
        }
        return Math.round(56f * card.getResources().getDisplayMetrics().density);
    }

    private void setExpandedVisible(ViewGroup card, Panel panel, boolean visible) {
        AdaptiveExpandedView view = panel.expandedView == null ? null : panel.expandedView.get();
        if (view == null) return;
        int target = visible ? View.VISIBLE : View.GONE;
        if (view.getVisibility() != target) {
            view.setVisibility(target);
            card.requestLayout();
        }
    }

    private static void setNativeItemsVisible(Panel panel, boolean visible) {
        int target = visible ? View.VISIBLE : View.GONE;
        for (WeakReference<View> reference : panel.nativeOrder) {
            View item = reference.get();
            if (item == null) continue;
            if (item.getVisibility() != target) item.setVisibility(target);
            if (visible) {
                if (item.getAlpha() != 1.0f) item.setAlpha(1.0f);
                if (!item.isClickable()) item.setClickable(true);
            }
        }
    }

    private static int modeForNativeIndex(int nativeIndex) {
        return switch (nativeIndex) { case 0 -> 3; case 1 -> 2; case 2 -> 1; default -> 4; };
    }

    private static int index(int mode) {
        return switch (mode) { case 1 -> 2; case 2 -> 1; case 3 -> 0; default -> 3; };
    }

    private static int visualSlotIndex(int mode) {
        // Bound AirPods visual order is [Off(1), Transparency(3), Adaptive(4), ANC(2)].
        return switch (mode) { case 1 -> 0; case 3 -> 1; case 4 -> 2; default -> 3; };
    }

    private boolean active() { return !closed && ReloadLifecycle.isActive(); }

    private void refreshOpenWindows() {
        if (!active()) return;
        try {
            Class<?> manager = Class.forName("android.view.WindowManagerGlobal");
            Object instance = manager.getMethod("getInstance").invoke(null);
            Field views = manager.getDeclaredField("mViews");
            views.setAccessible(true);
            for (Object root : new ArrayList<>((List<?>) views.get(instance))) {
                if (root instanceof View view) refreshTree(view);
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Existing headset panel refresh unavailable; reopen the card", error);
        }
    }

    private void refreshTree(View view) throws ReflectiveOperationException {
        if (!active()) return;
        if (detailType.isInstance(view)) {
            refresh(view);
            Object info = deviceInfo.invoke(view);
            boolean bound = info != null && artworkTarget((String) address.get(info));
            boolean applied = false;
            if (bound) {
                try { applied = applyCardArtwork(view); }
                catch (PackageManager.NameNotFoundException error) {
                    DiagnosticLog.w("HyperPods-XL", "Native headset card artwork unavailable", error);
                }
            }
            if (bound && !applied) {
                int id = resourceId(view, "device_item", "id");
                View icon = id == 0 ? null : view.findViewById(id);
                int drawable = (int) artwork.invoke(view, info);
                if (drawable != 0 && icon instanceof ImageView image) image.setImageResource(drawable);
            }
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) refreshTree(group.getChildAt(i));
        }
    }

    static void refreshExisting(View root) {
        NativeControlPanelAdapter adapter = installedAdapter;
        if (adapter == null || !adapter.active()) return;
        try { adapter.refreshTree(root); }
        catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Existing headset panel refresh unavailable", error);
        }
    }

    static void refreshExistingWindows() {
        NativeControlPanelAdapter adapter = installedAdapter;
        if (adapter != null) adapter.refreshOpenWindows();
    }

    private synchronized void close() {
        if (pendingCommands.get() != 0) throw new IllegalStateException("Native control request is still running");
        closed = true;
        if (installedAdapter == this) installedAdapter = null;
        if (listener != null) preferences.unregisterOnSharedPreferenceChangeListener(listener);
        listener = null;
        main.removeCallbacksAndMessages(null);
        commands.shutdownNow();
        try {
            if (!commands.awaitTermination(1000, TimeUnit.MILLISECONDS))
                throw new IllegalStateException("Native control worker did not stop");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted stopping native control worker", error);
        }
        synchronized (panels) {
            for (Map.Entry<ViewGroup, Panel> entry : panels.entrySet()) {
                ViewGroup card = entry.getKey();
                Panel panel = entry.getValue();
                AdaptiveExpandedView expanded = panel.expandedView == null ? null : panel.expandedView.get();
                if (expanded != null && expanded.getParent() == card) card.removeView(expanded);
                removeToggleRow(panel.conversationRow);
                removeToggleRow(panel.spatialRow);
                restoreNativeSpatialVisibility(panel.detail.get(), panel);
                setNativeItemsVisible(panel, true);
                View adaptive = panel.adaptive.get();
                for (int i = 0; i < panel.nativeOrder.size(); i++) {
                    View item = panel.nativeOrder.get(i).get();
                    if (item == null || item == adaptive) continue;
                    View.OnClickListener orig = i < panel.originalListeners.length ? panel.originalListeners[i] : null;
                    item.setOnClickListener(orig);
                }
                if (adaptive == null) continue;
                adaptive.setOnClickListener(null);
                panel.arrange(card, false);
                try {
                    // Removing only the child leaves index 3 in the host's private list,
                    // causing duplicate items and stale selection on the next generation.
                    ((List<?>) nativeItems.get(card)).remove(adaptive);
                    if (adaptive.getParent() == card) card.removeView(adaptive);
                } catch (IllegalAccessException error) {
                    throw new IllegalStateException("Could not remove old adaptive item", error);
                }
            }
            panels.clear();
        }
        synergyStates.clear();
        details.clear();
    }

    private static View.OnClickListener readOnClickListener(View view) {
        try {
            java.lang.reflect.Method getInfo = View.class.getDeclaredMethod("getListenerInfo");
            getInfo.setAccessible(true);
            Object info = getInfo.invoke(view);
            if (info == null) return null;
            Field field = info.getClass().getDeclaredField("mOnClickListener");
            field.setAccessible(true);
            return (View.OnClickListener) field.get(info);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private View enclosingDetail(View view) {
        ViewParent parent = view == null ? null : view.getParent();
        for (int depth = 0; parent != null && depth < 8; depth++, parent = parent.getParent()) {
            if (detailType.isInstance(parent)) return (View) parent;
        }
        return null;
    }

    private String detailAddress(View detail) throws ReflectiveOperationException {
        Object info = detail == null ? null : deviceInfo.invoke(detail);
        return info == null ? null : (String) address.get(info);
    }

    private boolean isDisconnectedDetail(View detail) throws ReflectiveOperationException {
        if (!active()) return false;
        return NativeControlWire.isDisconnectedPresentationTarget(detailAddress(detail),
            preferences.getString("address", ""), preferences.getString("panel_model", ""),
            preferences.getBoolean("enabled", false), preferences.getBoolean("native_connected", false),
            preferences.getBoolean("panel_audio_route", false), preferences.getLong("panel_readback_until", 0),
            preferences.getLong("panel_heartbeat", -1), SystemClock.elapsedRealtime());
    }

    private boolean isSmartRoutingStandbyDetail(View detail) throws ReflectiveOperationException {
        if (!active() || detail == null) return false;
        return NativeControlWire.isSmartRoutingStandbyTarget(detailAddress(detail),
            preferences.getString("address", ""), preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false),
            preferences.getBoolean("smart_routing_awake", false));
    }

    private boolean isBoundConnectedDetail(View detail) throws ReflectiveOperationException {
        if (!active()) return false;
        String target = detailAddress(detail);
        String bound = preferences.getString("address", "");
        return target != null && bound != null && !bound.isEmpty() && target.equalsIgnoreCase(bound) &&
            preferences.getBoolean("enabled", false) && preferences.getBoolean("native_connected", false);
    }

    private void applyControlAvailability(View detail) throws ReflectiveOperationException {
        if (isSmartRoutingStandbyDetail(detail)) {
            applyControlAvailability(detail, true, false);
            applySelectCardAvailability(detail, "anc_select_card", detail.getContext().getPackageName(), true, true, false);
        } else if (isDisconnectedDetail(detail)) {
            applyControlAvailability(detail, true, false);
        } else if (isBoundConnectedDetail(detail)) {
            applyControlAvailability(detail, false, true);
        }
    }

    private void applyControlAvailability(View detail, boolean disconnected, boolean ancEnabled) {
        Context context = detail.getContext();
        String pkg = context.getPackageName();
        applySelectCardAvailability(detail, "anc_select_card", pkg, !disconnected && ancEnabled, !disconnected, disconnected);
        applySelectCardAvailability(detail, "mi_audio_effect_select_card", pkg, !disconnected, !disconnected, disconnected);
        applySynergyAvailability(detail, "audio_effect_view", pkg, disconnected);
        applySynergyAvailability(detail, "mi_audio_ringing_view", pkg, disconnected);
        applyVolumeAvailability(detail, pkg, disconnected);
    }

    private void applySelectCardAvailability(View detail, String idName, String pkg, boolean enabled, boolean clickable, boolean disconnected) {
        int cardId = resourceId(detail, idName, "id");
        if (cardId == 0 || !(detail.findViewById(cardId) instanceof ViewGroup card)) return;
        float alpha = disconnected ? DISABLED_ALPHA : 1.0f;
        Panel panel = "anc_select_card".equals(idName) ? panels.get(card) : null;
        AdaptiveExpandedView expanded = panel != null && panel.expandedView != null ? panel.expandedView.get() : null;
        boolean expandedVisible = expanded != null && expanded.getVisibility() == View.VISIBLE;
        for (int i = 0; i < card.getChildCount(); i++) {
            View item = card.getChildAt(i);
            if (item instanceof AdaptiveExpandedView) continue;
            if (disconnected && item.isSelected()) item.setSelected(false);
            if (item.isEnabled() != enabled) item.setEnabled(enabled);
            if (item.isClickable() != clickable) item.setClickable(clickable);
            if (!expandedVisible) setItemAlpha(item, alpha);
        }
    }

    private void setItemAlpha(View item, float alpha) {
        int iconId = resourceId(item, "tools_icon", "id");
        int textId = resourceId(item, "tools_text", "id");
        View icon = iconId == 0 ? null : item.findViewById(iconId);
        View text = textId == 0 ? null : item.findViewById(textId);
        if (icon != null || text != null) {
            if (icon != null && icon.getAlpha() != alpha) icon.setAlpha(alpha);
            if (text != null && text.getAlpha() != alpha) text.setAlpha(alpha);
            if (item.getAlpha() != 1.0f) item.setAlpha(1.0f);
        } else if (item.getAlpha() != alpha) {
            item.setAlpha(alpha);
        }
    }

    private void applySynergyAvailability(View detail, String idName, String pkg, boolean disconnected) {
        int id = resourceId(detail, idName, "id");
        View synergy = id == 0 ? null : detail.findViewById(id);
        if (synergy == null) return;
        synergy.setEnabled(!disconnected);
        synergy.setClickable(!disconnected);
        if (synergySetState == null || synergyDisableState == null) return;
        Object targetState = disconnected ? synergyDisableState : synergyStates.get(synergy);
        if (targetState == null) return;
        replayingSynergy.set(Boolean.TRUE);
        try { synergySetState.invoke(synergy, targetState); }
        catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-XL", "Native SynergyView availability update unavailable", error);
        } finally {
            replayingSynergy.set(Boolean.FALSE);
        }
    }

    private void applyVolumeAvailability(View detail, String pkg, boolean disconnected) {
        int sliderId = resourceId(detail, "volume_row_sliderr", "id");
        View slider = sliderId == 0 ? null : detail.findViewById(sliderId);
        float alpha = disconnected ? DISABLED_ALPHA : 1.0f;
        if (slider != null) {
            slider.setEnabled(!disconnected);
            slider.setClickable(!disconnected);
            if (slider.getAlpha() != alpha) slider.setAlpha(alpha);
        }
        for (String name : new String[] {"volume_icon", "volume_title"}) {
            int viewId = resourceId(detail, name, "id");
            View part = viewId == 0 ? null : detail.findViewById(viewId);
            if (part != null && part.getAlpha() != alpha) part.setAlpha(alpha);
        }
    }

    private boolean styleNowPlayingVolumeBar(View detail) {
        if (styledVolumeDetails.contains(detail)) return false;
        try {
            Object info = deviceInfo.invoke(detail);
            String target = info == null ? null : (String) address.get(info);
            if (!artworkTarget(target)) return false;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
        int barId = resourceId(detail, "volume_bar", "id");
        if (barId == 0) barId = resourceId(detail, "miplay_volume", "id");
        int sliderId = resourceId(detail, "volume_row_sliderr", "id");
        if (barId == 0 || sliderId == 0) return false;
        View volumeBar = detail.findViewById(barId);
        View sliderView = detail.findViewById(sliderId);
        if (volumeBar == null || !(sliderView instanceof SeekBar seekBar)) return false;

        if (clearMaterial != null) {
            try { clearMaterial.invoke(null, volumeBar); }
            catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        volumeBar.setBackground(null);
        volumeBar.setPadding(0, 0, 0, 0);
        volumeBar.setMinimumHeight(0);

        int barHeight = dp(detail, 28);
        int topMargin = dp(detail, 2);
        int bottomMargin = dp(detail, 4);
        if (volumeBar.getLayoutParams() instanceof ViewGroup.MarginLayoutParams lp) {
            lp.height = barHeight;
            lp.topMargin = topMargin;
            lp.bottomMargin = bottomMargin;
            volumeBar.setLayoutParams(lp);
        }

        int titleId = resourceId(detail, "volume_title", "id");
        View titleView = titleId == 0 ? null : detail.findViewById(titleId);
        if (titleView != null) {
            if (titleView.getParent() instanceof View titleContainer && titleContainer != volumeBar) {
                titleContainer.setVisibility(View.GONE);
            } else {
                titleView.setVisibility(View.GONE);
            }
        }

        seekBar.setPaddingRelative(0, 0, 0, 0);
        seekBar.setMinimumHeight(barHeight);
        if (seekBar.getLayoutParams() instanceof RelativeLayout.LayoutParams slp) {
            slp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            slp.height = barHeight;
            slp.removeRule(RelativeLayout.BELOW);
            slp.addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE);
            seekBar.setLayoutParams(slp);
        }

        float radius = barHeight / 2f;
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(radius);
        bg.setColor(0x1AFFFFFF);

        GradientDrawable fill = new GradientDrawable();
        fill.setShape(GradientDrawable.RECTANGLE);
        fill.setCornerRadius(radius);
        fill.setColor(0xEBFFFFFF);

        ClipDrawable clip = new ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL);
        LayerDrawable layer = new LayerDrawable(new Drawable[] {bg, clip});
        layer.setId(0, android.R.id.background);
        layer.setId(1, android.R.id.progress);

        int progress = seekBar.getProgress();
        seekBar.setProgressDrawable(layer);
        seekBar.setProgress(0);
        seekBar.setProgress(progress);

        int iconSize = dp(detail, 18);
        int iconContainerId = resourceId(detail, "volume_icon_container", "id");
        View iconContainer = iconContainerId == 0 ? null : detail.findViewById(iconContainerId);
        if (iconContainer != null && iconContainer.getLayoutParams() instanceof RelativeLayout.LayoutParams icp) {
            icp.width = iconSize;
            icp.height = iconSize;
            icp.removeRule(RelativeLayout.BELOW);
            icp.addRule(RelativeLayout.CENTER_VERTICAL, RelativeLayout.TRUE);
            icp.setMarginStart(dp(detail, 8));
            iconContainer.setLayoutParams(icp);
            iconContainer.setTranslationZ(dp(detail, 1));
        }

        int iconId = resourceId(detail, "volume_icon", "id");
        View iconView = iconId == 0 ? null : detail.findViewById(iconId);
        if (iconView != null && iconView.getLayoutParams() instanceof FrameLayout.LayoutParams ip) {
            ip.width = iconSize;
            ip.height = iconSize;
            ip.gravity = Gravity.CENTER;
            iconView.setLayoutParams(ip);
        }

        styledVolumeDetails.add(detail);
        return true;
    }

    private static int dp(View view, int dp) {
        return Math.round(TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, dp, view.getResources().getDisplayMetrics()));
    }

    private final class AdaptiveExpandedView extends View {
        private static final int ZONE_NONE = 0;
        private static final int ZONE_TRANSPARENCY = 1;
        private static final int ZONE_SLIDER = 2;
        private static final int ZONE_ANC = 3;

        private final Panel panel;
        private final Paint slotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fallbackThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF slotRect = new RectF();
        private final RectF thumbRect = new RectF();
        private final DecelerateInterpolator interpolator = new DecelerateInterpolator();
        private final int touchSlop;
        private final float density;

        private Drawable transparencyIcon;
        private Drawable offIcon;
        private Drawable ancIcon;
        private Drawable adaptiveIcon;
        private Drawable selectedThumbBg;
        private String transparencyLabel = "";
        private String offLabel = "";
        private String ancLabel = "";
        private String adaptiveLabel = "";
        private float cachedIconCenterY = -1f;
        private float cachedTextCenterY = -1f;
        private int selectedColor = Color.BLACK;
        private int unselectedColor = 0x99FFFFFF;
        private int iconSizePx;

        private int strength = -1;
        private boolean modeEnabled = true;
        private boolean sliderEnabled = false;
        private boolean dimmed = false;

        private final PathInterpolator transitionInterpolator = new PathInterpolator(0.22f, 1f, 0.36f, 1f);
        private ValueAnimator transitionAnimator;
        private float transitionProgress = 1f;
        private int transitionSlotIndex = 2;
        private float thumbSlotPos = 2f;
        private boolean slotSwitching = false;
        private boolean collapsing = false;

        private float animStartFraction = 0.5f;
        private float animTargetFraction = 0.5f;
        private float currentFraction = 0.5f;
        private long animStartTime = 0L;
        private boolean animating = false;

        private int pressedZone = ZONE_NONE;
        private float downX;
        private boolean dragging = false;
        private float dragFraction = 0.5f;
        private int lastDetentHaptic = -1;

        AdaptiveExpandedView(Context context, Panel panel) {
            super(context);
            this.panel = panel;
            this.density = context.getResources().getDisplayMetrics().density;
            this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            this.iconSizePx = Math.round(22f * density);
            resolveHostResources(context);
            setClickable(true);
        }

        private void resolveHostResources(Context host) {
            int selId = resourceId(this, "headset_control_select_item_text_selected", "color");
            int unselId = resourceId(this, "headset_control_select_item_text_unselected", "color");
            if (selId != 0) selectedColor = host.getColor(selId);
            if (unselId != 0) unselectedColor = host.getColor(unselId);
            fallbackThumbPaint.setColor(Color.WHITE);

            int bgId = resourceId(this, "headset_control_select_item_bg_selected", "drawable");
            if (bgId != 0) {
                Drawable bg = host.getDrawable(bgId);
                if (bg != null) selectedThumbBg = bg.mutate();
            }
            labelPaint.setTextAlign(Paint.Align.CENTER);
            labelPaint.setTextSize(10f * host.getResources().getDisplayMetrics().scaledDensity);
            int toolsIconId = resourceId(this, "tools_icon", "id");
            int toolsTextId = resourceId(this, "tools_text", "id");
            if (toolsIconId != 0 && panel.nativeOrder.size() >= 4) {
                transparencyIcon = cloneIcon(panel.nativeOrder.get(0).get(), toolsIconId);
                ancIcon = cloneIcon(panel.nativeOrder.get(1).get(), toolsIconId);
                offIcon = cloneIcon(panel.nativeOrder.get(2).get(), toolsIconId);
                View transItem = panel.nativeOrder.get(0).get();
                if (transItem != null) {
                    View icon = transItem.findViewById(toolsIconId);
                    if (icon != null && icon.getHeight() > 0) {
                        iconSizePx = icon.getWidth() > 0 ? icon.getWidth() : iconSizePx;
                        cachedIconCenterY = icon.getTop() + icon.getHeight() * 0.5f;
                    }
                    if (toolsTextId != 0 && transItem.findViewById(toolsTextId) instanceof TextView tv) {
                        labelPaint.setTextSize(tv.getTextSize());
                        labelPaint.setTypeface(tv.getTypeface());
                        if (tv.getHeight() > 0) {
                            cachedTextCenterY = tv.getTop() + tv.getHeight() * 0.5f;
                        }
                    }
                }
                if (toolsTextId != 0) {
                    transparencyLabel = readLabel(panel.nativeOrder.get(0).get(), toolsTextId);
                    ancLabel = readLabel(panel.nativeOrder.get(1).get(), toolsTextId);
                    offLabel = readLabel(panel.nativeOrder.get(2).get(), toolsTextId);
                    adaptiveLabel = readLabel(panel.nativeOrder.get(3).get(), toolsTextId);
                }
                View adaptiveItem = panel.nativeOrder.get(3).get();
                if (adaptiveItem != null) {
                    View icon = adaptiveItem.findViewById(toolsIconId);
                    if (icon != null && icon.getWidth() > 0) iconSizePx = icon.getWidth();
                    if (selectedThumbBg == null && adaptiveItem.getBackground() != null && adaptiveItem.getBackground().getConstantState() != null) {
                        selectedThumbBg = adaptiveItem.getBackground().getConstantState().newDrawable(host.getResources()).mutate();
                        selectedThumbBg.setState(new int[] {android.R.attr.state_selected, android.R.attr.state_enabled});
                    }
                }
            }
            try {
                Context module = host.createPackageContext(NativeControlWire.APP, 0);
                int drawableId = module.getResources().getIdentifier("listening_adaptive", "drawable", NativeControlWire.APP);
                if (drawableId != 0) adaptiveIcon = module.getDrawable(drawableId).mutate();
            } catch (PackageManager.NameNotFoundException ignored) {}
        }

        private static String readLabel(View item, int toolsTextId) {
            if (item == null) return "";
            View v = item.findViewById(toolsTextId);
            return v instanceof TextView tv && tv.getText() != null ? tv.getText().toString() : "";
        }

        private static Drawable cloneIcon(View item, int toolsIconId) {
            if (item == null) return null;
            View v = item.findViewById(toolsIconId);
            if (!(v instanceof ImageView iv) || iv.getDrawable() == null) return null;
            Drawable.ConstantState state = iv.getDrawable().getConstantState();
            return state != null ? state.newDrawable(item.getResources()).mutate() : iv.getDrawable().mutate();
        }

        void updateState(int nextStrength, boolean modeEnabled, boolean sliderEnabled, boolean dimmed) {
            boolean changed = this.strength != nextStrength || this.modeEnabled != modeEnabled ||
                this.sliderEnabled != sliderEnabled || this.dimmed != dimmed;
            if (nextStrength >= 0 && nextStrength != this.strength && !dragging) {
                float target = nextStrength / 100f;
                if (this.strength < 0) {
                    currentFraction = target;
                    animTargetFraction = target;
                    animating = false;
                } else {
                    animStartFraction = currentFraction;
                    animTargetFraction = target;
                    animStartTime = SystemClock.uptimeMillis();
                    animating = true;
                }
            }
            this.strength = nextStrength;
            this.modeEnabled = modeEnabled;
            this.sliderEnabled = sliderEnabled;
            this.dimmed = dimmed;
            if (changed || animating) invalidate();
        }

        private float unitWidth() { return getWidth() / 5f; }
        private boolean isRtl() { return getLayoutDirection() == LAYOUT_DIRECTION_RTL; }
        private float toLogicalX(float x) { return isRtl() ? getWidth() - x : x; }
        private float toPhysicalX(float logicalX) { return isRtl() ? getWidth() - logicalX : logicalX; }

        private float fractionAt(float rawX) {
            float unit = unitWidth();
            float logical = toLogicalX(rawX);
            float centerStart = unit * 1.5f;
            float span = unit * 2f;
            if (span <= 1f) return 0.5f;
            return Math.max(0f, Math.min(1f, (logical - centerStart) / span));
        }

        @Override
        protected void onDetachedFromWindow() {
            cancelTransition();
            super.onDetachedFromWindow();
        }

        private void cancelTransition() {
            if (transitionAnimator != null) {
                transitionAnimator.cancel();
                transitionAnimator = null;
            }
            collapsing = false;
            slotSwitching = false;
        }

        boolean isCollapsing() {
            return collapsing;
        }

        boolean isAnimatingTransition() {
            return collapsing || slotSwitching;
        }

        void snapExpanded(boolean expanded) {
            cancelTransition();
            transitionProgress = expanded ? 1f : 0f;
            invalidate();
        }

        void animateSlotBounce(int fromSlot, int toSlot, Runnable onFinished) {
            cancelTransition();
            transitionProgress = 0f;
            slotSwitching = true;
            transitionSlotIndex = fromSlot;
            thumbSlotPos = (float) fromSlot;
            invalidate();
            Runnable start = () -> {
                float peak = fromSlot + (toSlot - fromSlot) * 0.65f;
                transitionAnimator = ValueAnimator.ofFloat((float) fromSlot, peak, (float) fromSlot);
                transitionAnimator.setDuration(300L);
                transitionAnimator.setInterpolator(transitionInterpolator);
                transitionAnimator.addUpdateListener(anim -> {
                    thumbSlotPos = (float) anim.getAnimatedValue();
                    invalidate();
                });
                transitionAnimator.addListener(new AnimatorListenerAdapter() {
                    private boolean cancelled = false;

                    @Override
                    public void onAnimationCancel(Animator animation) {
                        cancelled = true;
                        slotSwitching = false;
                    }

                    @Override
                    public void onAnimationEnd(Animator animation) {
                        transitionAnimator = null;
                        slotSwitching = false;
                        thumbSlotPos = fromSlot;
                        if (!cancelled && onFinished != null) onFinished.run();
                    }
                });
                transitionAnimator.start();
            };
            if (getWidth() <= 0) {
                post(() -> {
                    if (isAttachedToWindow() && getVisibility() == View.VISIBLE && slotSwitching && transitionAnimator == null) {
                        start.run();
                    }
                });
            } else {
                start.run();
            }
        }

        void animateSlotSwitch(int fromSlot, int toSlot, Runnable onFinished) {
            float startSlot = slotSwitching ? thumbSlotPos : (float) fromSlot;
            cancelTransition();
            transitionProgress = 0f;
            slotSwitching = true;
            transitionSlotIndex = toSlot;
            thumbSlotPos = startSlot;
            invalidate();
            if (getWidth() <= 0) {
                post(() -> {
                    if (isAttachedToWindow() && getVisibility() == View.VISIBLE && slotSwitching && transitionAnimator == null) {
                        startSlotAnimator(thumbSlotPos, toSlot, onFinished);
                    }
                });
            } else {
                startSlotAnimator(startSlot, toSlot, onFinished);
            }
        }

        private void startSlotAnimator(float startSlot, int toSlot, Runnable onFinished) {
            transitionAnimator = ValueAnimator.ofFloat(startSlot, (float) toSlot);
            transitionAnimator.setDuration(220L);
            transitionAnimator.setInterpolator(transitionInterpolator);
            transitionAnimator.addUpdateListener(anim -> {
                thumbSlotPos = (float) anim.getAnimatedValue();
                invalidate();
            });
            transitionAnimator.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled = false;

                @Override
                public void onAnimationCancel(Animator animation) {
                    cancelled = true;
                    slotSwitching = false;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    transitionAnimator = null;
                    slotSwitching = false;
                    thumbSlotPos = toSlot;
                    if (!cancelled && onFinished != null) onFinished.run();
                }
            });
            transitionAnimator.start();
        }

        void animateToExpanded(int fromSlot) {
            if (!collapsing && !slotSwitching && transitionAnimator != null && transitionAnimator.isRunning()) return;
            float startProgress = collapsing ? transitionProgress : 0f;
            float startSlot = slotSwitching ? thumbSlotPos : (float) fromSlot;
            cancelTransition();
            transitionSlotIndex = Math.round(startSlot);
            thumbSlotPos = startSlot;
            transitionProgress = startProgress;
            invalidate();
            if (getWidth() <= 0) {
                post(() -> {
                    if (isAttachedToWindow() && getVisibility() == View.VISIBLE && transitionAnimator == null && !collapsing) {
                        startExpandAnimator(transitionSlotIndex, transitionProgress);
                    }
                });
            } else {
                startExpandAnimator(transitionSlotIndex, startProgress);
            }
        }

        private void startExpandAnimator(int fromSlot, float startProgress) {
            transitionSlotIndex = fromSlot;
            transitionAnimator = ValueAnimator.ofFloat(startProgress, 1f);
            transitionAnimator.setDuration(Math.max(140L, Math.round(320f * (1f - startProgress))));
            transitionAnimator.setInterpolator(transitionInterpolator);
            transitionAnimator.addUpdateListener(anim -> {
                transitionProgress = (float) anim.getAnimatedValue();
                invalidate();
            });
            transitionAnimator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    transitionAnimator = null;
                    transitionProgress = 1f;
                    invalidate();
                }
            });
            transitionAnimator.start();
        }

        void animateToCollapsed(int toSlot, Runnable onFinished) {
            if (collapsing && transitionSlotIndex == toSlot && transitionAnimator != null && transitionAnimator.isRunning()) {
                return;
            }
            float startProgress = transitionAnimator != null && transitionAnimator.isRunning() ? transitionProgress : 1f;
            cancelTransition();
            collapsing = true;
            transitionSlotIndex = toSlot;
            transitionAnimator = ValueAnimator.ofFloat(startProgress, 0f);
            transitionAnimator.setDuration(Math.max(120L, Math.round(260f * startProgress)));
            transitionAnimator.setInterpolator(transitionInterpolator);
            transitionAnimator.addUpdateListener(anim -> {
                transitionProgress = (float) anim.getAnimatedValue();
                invalidate();
            });
            transitionAnimator.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled = false;

                @Override
                public void onAnimationCancel(Animator animation) {
                    cancelled = true;
                    collapsing = false;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    transitionAnimator = null;
                    collapsing = false;
                    if (!cancelled && onFinished != null) onFinished.run();
                }
            });
            transitionAnimator.start();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            if (animating) {
                long elapsed = SystemClock.uptimeMillis() - animStartTime;
                float t = Math.min(1f, elapsed / 180f);
                float eased = interpolator.getInterpolation(t);
                currentFraction = animStartFraction + (animTargetFraction - animStartFraction) * eased;
                if (t >= 1f) {
                    currentFraction = animTargetFraction;
                    animating = false;
                } else {
                    postInvalidateOnAnimation();
                }
            }

            float p = transitionProgress;
            float unit = w / 5f;
            float quad = w / 4f;
            float pad = 0f;
            float contentAlpha = dimmed ? DISABLED_ALPHA : 1f;
            int unselBaseAlpha = Color.alpha(unselectedColor);
            float iconCenterY = cachedIconCenterY > 0f ? cachedIconCenterY : h * 0.36f;
            float textCenterY = cachedTextCenterY > 0f ? cachedTextCenterY : h * 0.77f;

            // Off icon + label (4-slot position 0 -> fades out as slider expands)
            float offFade = Math.max(0f, Math.min(1f, 1f - p * 2.2f));
            if (offFade > 0.01f && offIcon != null) {
                int offAlpha = Math.round(unselBaseAlpha * contentAlpha * offFade);
                int offColor = (unselectedColor & 0x00FFFFFF) | (offAlpha << 24);
                int offSize = Math.round(iconSizePx * (0.78f + 0.22f * offFade));
                float offX = toPhysicalX(quad * 0.5f);
                drawCenteredIcon(canvas, offIcon, offX, iconCenterY, offSize, offColor);
                drawCenteredLabel(canvas, offLabel, offX, textCenterY, offColor);
            }

            // Left: Transparency icon + label (lerp from 4-slot index 1 to 1:3:1 left)
            float transLogicalX = quad * 1.5f + (unit * 0.5f - quad * 1.5f) * p;
            float transX = toPhysicalX(transLogicalX);
            int unselAlpha = Math.round(unselBaseAlpha * contentAlpha);
            int unselWithAlpha = (unselectedColor & 0x00FFFFFF) | (unselAlpha << 24);
            drawCenteredIcon(canvas, transparencyIcon, transX, iconCenterY, iconSizePx, unselWithAlpha);
            drawCenteredLabel(canvas, transparencyLabel, transX, textCenterY, unselWithAlpha);

            // Adaptive unselected icon + label (4-slot position 2 during normal mode slotSwitching)
            if (slotSwitching && p <= 0.01f) {
                float adpX = toPhysicalX(quad * 2.5f);
                drawCenteredIcon(canvas, adaptiveIcon, adpX, iconCenterY, iconSizePx, unselWithAlpha);
                drawCenteredLabel(canvas, adaptiveLabel, adpX, textCenterY, unselWithAlpha);
            }

            // Right: ANC icon + label (lerp from 4-slot index 3 to 1:3:1 right)
            float ancLogicalX = quad * 3.5f + (unit * 4.5f - quad * 3.5f) * p;
            float ancX = toPhysicalX(ancLogicalX);
            drawCenteredIcon(canvas, ancIcon, ancX, iconCenterY, iconSizePx, unselWithAlpha);
            drawCenteredLabel(canvas, ancLabel, ancX, textCenterY, unselWithAlpha);

            // Middle 3x: Adaptive slider slot (expands from adaptive slot [2*quad, 3*quad] to [unit, 4*unit])
            if (p > 0.01f) {
                float slotLogStart = quad * 2f + (unit - quad * 2f) * p;
                float slotLogEnd = quad * 3f + (unit * 4f - quad * 3f) * p;
                float pStart = toPhysicalX(slotLogStart);
                float pEnd = toPhysicalX(slotLogEnd);
                float slotLeft = Math.min(pStart, pEnd) + pad;
                float slotRight = Math.max(pStart, pEnd) - pad;
                float slotTop = pad;
                float slotBottom = h - pad;
                float radius = (slotBottom - slotTop) * 0.5f;
                slotRect.set(slotLeft, slotTop, slotRight, slotBottom);
                slotPaint.setColor((unselectedColor & 0x00FFFFFF) | (Math.round(28 * contentAlpha * p) << 24));
                canvas.drawRoundRect(slotRect, radius, radius, slotPaint);

                float dotFade = Math.max(0f, Math.min(1f, (p - 0.35f) / 0.65f));
                if (dotFade > 0.01f) {
                    dotPaint.setColor((unselectedColor & 0x00FFFFFF) | (Math.round(90 * contentAlpha * dotFade) << 24));
                    float dotRadius = 2.5f * density;
                    for (float detent : new float[] {0f, 0.5f, 1f}) {
                        float dotX = toPhysicalX(unit * (1.5f + 2f * detent));
                        canvas.drawCircle(dotX, h * 0.5f, dotRadius, dotPaint);
                    }
                }
            }

            // Thumb (always visible in adaptive mode or during slot switching)
            {
                float displayFrac = dragging ? dragFraction : (strength >= 0 ? currentFraction : 0.5f);
                float slotFloat = slotSwitching ? thumbSlotPos : (float) transitionSlotIndex;
                float startLogicalX = quad * (slotFloat + 0.5f);
                float endLogicalX = unit * (1.5f + 2f * displayFrac);
                float thumbCenterX = toPhysicalX(startLogicalX + (endLogicalX - startLogicalX) * p);
                float quadHalfW = Math.max(1f, quad * 0.5f);
                float unitHalfW = Math.max(1f, unit * 0.5f);
                float thumbHalfW = quadHalfW + (unitHalfW - quadHalfW) * p;
                float thumbHalfH = Math.max(1f, h * 0.5f);
                float tLeft = thumbCenterX - thumbHalfW;
                float tTop = h * 0.5f - thumbHalfH;
                float tRight = thumbCenterX + thumbHalfW;
                float tBottom = h * 0.5f + thumbHalfH;

                if (selectedThumbBg != null) {
                    selectedThumbBg.setBounds(Math.round(tLeft), Math.round(tTop), Math.round(tRight), Math.round(tBottom));
                    selectedThumbBg.setAlpha(Math.round(255 * contentAlpha));
                    selectedThumbBg.draw(canvas);
                } else {
                    thumbRect.set(tLeft, tTop, tRight, tBottom);
                    fallbackThumbPaint.setAlpha(Math.round(240 * contentAlpha));
                    canvas.drawRoundRect(thumbRect, thumbHalfH, thumbHalfH, fallbackThumbPaint);
                }

                int selAlpha = Math.round(Color.alpha(selectedColor) * contentAlpha);
                int selWithAlpha = (selectedColor & 0x00FFFFFF) | (selAlpha << 24);
                if (slotSwitching && p <= 0.01f) {
                    canvas.save();
                    canvas.clipRect(tLeft, tTop, tRight, tBottom);
                    drawCenteredIcon(canvas, offIcon, toPhysicalX(quad * 0.5f), iconCenterY, iconSizePx, selWithAlpha);
                    drawCenteredLabel(canvas, offLabel, toPhysicalX(quad * 0.5f), textCenterY, selWithAlpha);
                    drawCenteredIcon(canvas, transparencyIcon, toPhysicalX(quad * 1.5f), iconCenterY, iconSizePx, selWithAlpha);
                    drawCenteredLabel(canvas, transparencyLabel, toPhysicalX(quad * 1.5f), textCenterY, selWithAlpha);
                    drawCenteredIcon(canvas, adaptiveIcon, toPhysicalX(quad * 2.5f), iconCenterY, iconSizePx, selWithAlpha);
                    drawCenteredLabel(canvas, adaptiveLabel, toPhysicalX(quad * 2.5f), textCenterY, selWithAlpha);
                    drawCenteredIcon(canvas, ancIcon, toPhysicalX(quad * 3.5f), iconCenterY, iconSizePx, selWithAlpha);
                    drawCenteredLabel(canvas, ancLabel, toPhysicalX(quad * 3.5f), textCenterY, selWithAlpha);
                    canvas.restore();
                } else {
                    Drawable thumbIcon = adaptiveIcon;
                    String thumbLabel = adaptiveLabel;
                    if (p < 0.35f && transitionSlotIndex != 2) {
                        thumbIcon = switch (transitionSlotIndex) {
                            case 0 -> offIcon;
                            case 1 -> transparencyIcon;
                            case 3 -> ancIcon;
                            default -> adaptiveIcon;
                        };
                        thumbLabel = switch (transitionSlotIndex) {
                            case 0 -> offLabel;
                            case 1 -> transparencyLabel;
                            case 3 -> ancLabel;
                            default -> adaptiveLabel;
                        };
                    }
                    drawCenteredIcon(canvas, thumbIcon, thumbCenterX, iconCenterY, iconSizePx, selWithAlpha);
                    drawCenteredLabel(canvas, thumbLabel, thumbCenterX, textCenterY, selWithAlpha);
                }
            }
        }

        private void drawCenteredLabel(Canvas canvas, String text, float cx, float cy, int color) {
            if (text == null || text.isEmpty()) return;
            labelPaint.setColor(color);
            Paint.FontMetrics fm = labelPaint.getFontMetrics();
            float baseline = cy - (fm.ascent + fm.descent) * 0.5f;
            canvas.drawText(text, cx, baseline, labelPaint);
        }

        private static void drawCenteredIcon(Canvas canvas, Drawable drawable, float cx, float cy, int size, int tintColor) {
            if (drawable == null) return;
            int half = size / 2;
            drawable.setBounds(Math.round(cx - half), Math.round(cy - half), Math.round(cx + half), Math.round(cy + half));
            drawable.setTint(tintColor);
            drawable.draw(canvas);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX();
            float logical = toLogicalX(x);
            if (slotSwitching) {
                if (event.getActionMasked() == MotionEvent.ACTION_UP && modeEnabled && getWidth() > 0) {
                    int slot = Math.max(0, Math.min(3, (int) (logical / (getWidth() / 4f))));
                    int targetMode = switch (slot) { case 0 -> 1; case 1 -> 3; case 2 -> 4; default -> 2; };
                    requestMode(panel, this, targetMode);
                }
                return true;
            }
            float unit = unitWidth();

            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    if (logical < unit) {
                        if (!modeEnabled) return false;
                        pressedZone = ZONE_TRANSPARENCY;
                        return true;
                    }
                    if (logical > unit * 4f) {
                        if (!modeEnabled) return false;
                        pressedZone = ZONE_ANC;
                        return true;
                    }
                    if (!sliderEnabled) return false;
                    pressedZone = ZONE_SLIDER;
                    downX = x;
                    dragging = false;
                    dragFraction = fractionAt(x);
                    lastDetentHaptic = detentAt(Math.round(dragFraction * 100f));
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (pressedZone != ZONE_SLIDER) return pressedZone != ZONE_NONE;
                    if (!dragging && Math.abs(x - downX) > touchSlop) {
                        dragging = true;
                    }
                    dragFraction = fractionAt(x);
                    int val = Math.round(dragFraction * 100f);
                    int detent = detentAt(val);
                    if (detent >= 0 && detent != lastDetentHaptic) {
                        lastDetentHaptic = detent;
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    } else if (detent < 0) {
                        lastDetentHaptic = -1;
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP -> {
                    int zone = pressedZone;
                    boolean wasDragging = dragging;
                    pressedZone = ZONE_NONE;
                    dragging = false;
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(false);

                    if (zone == ZONE_TRANSPARENCY && logical < unit && modeEnabled) {
                        requestMode(panel, this, 3);
                    } else if (zone == ZONE_ANC && logical > unit * 4f && modeEnabled) {
                        requestMode(panel, this, 2);
                    } else if (zone == ZONE_SLIDER && sliderEnabled) {
                        float frac = wasDragging ? dragFraction : fractionAt(x);
                        int target = Math.max(0, Math.min(100, Math.round(frac * 100f)));
                        animStartFraction = frac;
                        animTargetFraction = target / 100f;
                        currentFraction = animTargetFraction;
                        animating = false;
                        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                        requestAdaptive(panel, this, target);
                    }
                    invalidate();
                    return zone != ZONE_NONE;
                }
                case MotionEvent.ACTION_CANCEL -> {
                    pressedZone = ZONE_NONE;
                    dragging = false;
                    ViewParent parent = getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
                    invalidate();
                    return true;
                }
            }
            return super.onTouchEvent(event);
        }

        private static int detentAt(int value) {
            if (value <= 3) return 0;
            if (value >= 97) return 100;
            if (Math.abs(value - 50) <= 3) return 50;
            return -1;
        }
    }

    private static void removeToggleRow(WeakReference<PanelToggleRow> ref) {
        PanelToggleRow row = ref == null ? null : ref.get();
        if (row == null) return;
        row.dismissMenu();
        if (row.getParent() instanceof ViewGroup rowParent) {
            rowParent.removeView(row);
        }
    }

    private interface ToggleClickHandler {
        void onToggle(View clicked, boolean currentlyChecked);
    }

    private interface ModeSelectHandler {
        void onSelect(int mode);
    }

    /** Keep the confirmed value in place while the hub switches modes.
     * Only the menu affordance animates, including for a switch initiated outside the panel. */
    private static final class ModeIndicator extends View implements ValueAnimator.AnimatorUpdateListener {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private ValueAnimator pulse;
        private boolean pending;
        private boolean visible;

        ModeIndicator(Context context) {
            super(context);
            paint.setStrokeCap(Paint.Cap.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void update(boolean pending, int tint) {
            if (this.pending == pending && paint.getColor() == tint) return;
            this.pending = pending;
            paint.setColor(tint);
            syncAnimation();
            invalidate();
        }

        @Override public void onVisibilityAggregated(boolean isVisible) {
            super.onVisibilityAggregated(isVisible);
            visible = isVisible;
            syncAnimation();
        }

        @Override protected void onDetachedFromWindow() {
            visible = false;
            syncAnimation();
            super.onDetachedFromWindow();
        }

        private void syncAnimation() {
            if (visible && pending && ValueAnimator.areAnimatorsEnabled()) {
                if (pulse != null) return;
                pulse = ValueAnimator.ofFloat(0f, 1f);
                pulse.setDuration(1000L);
                // A lost hub event must not keep drawing indefinitely.
                pulse.setRepeatCount((int) (PanelSpatialRequest.TIMEOUT_MS / 1000L) - 1);
                pulse.setInterpolator(null);
                pulse.addUpdateListener(this);
                pulse.start();
            } else if (pulse != null) {
                pulse.cancel();
                pulse = null;
            }
        }

        @Override public void onAnimationUpdate(ValueAnimator animator) { invalidate(); }

        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() * .5f, y = getHeight() * .5f;
            float u = Math.min(getWidth(), getHeight()) / 18f;
            if (!pending) {
                paint.setStrokeWidth(1.65f * u);
                for (int sign = -1; sign <= 1; sign += 2) {
                    float base = y + sign * 2f * u, tip = y + sign * 5f * u;
                    canvas.drawLine(x - 3.25f * u, base, x, tip, paint);
                    canvas.drawLine(x, tip, x + 3.25f * u, base, paint);
                }
                return;
            }
            int alpha = paint.getAlpha();
            int direction = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -1 : 1;
            for (int i = 0; i < 3; i++) {
                float phase = pulse == null || !pulse.isRunning() ? 0f : pulse.getAnimatedFraction() - i * .18f;
                float weight = .5f + .5f * (float) Math.cos(phase * 2 * Math.PI);
                paint.setAlpha(Math.round(alpha * (.38f + .62f * weight)));
                canvas.drawCircle(x + direction * (i - 1) * 5.5f * u, y, (1.4f + .55f * weight) * u, paint);
            }
            paint.setAlpha(alpha);
        }
    }

    private final class PanelToggleRow extends LinearLayout {
        private final TextView iconView;
        private final TextView labelView;
        private final CompoundButton switchView;
        private final Spinner modeSpinner;
        private final ModeIndicator modeIndicator;
        private final ArrayAdapter<String> spinnerAdapter;
        private int accentColor = 0xFF3482FF;
        private int mutedColor = 0x99808080;
        private int titleColor = Color.WHITE;
        private int menuTint = 0x99808080;
        private boolean checked;
        private int currentMode = -1;
        private boolean calibrated;
        private boolean updatingSpinner;
        private String openedFor;
        private ModeSelectHandler modeHandler;

        PanelToggleRow(Context context, ViewGroup card, View title, String symbolGlyph, int labelRes,
                boolean menuMode, ToggleClickHandler onClick) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            int padH = Math.round(16f * density);
            setPadding(padH, 0, padH, 0);
            setClickable(true);
            setFocusable(true);
            resolveStyle(context, card, title);
            menuTint = mutedColor;

            iconView = createSymbolView(context, symbolGlyph, 17f);
            LayoutParams iconLp = new LayoutParams(Math.round(22f * density), Math.round(22f * density));
            iconLp.setMarginEnd(Math.round(10f * density));
            addView(iconView, iconLp);

            labelView = new TextView(context);
            labelView.setText(HookStrings.get(context, labelRes));
            labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            labelView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            labelView.setSingleLine(true);
            labelView.setEllipsize(TextUtils.TruncateAt.END);
            labelView.setTextColor(titleColor);
            LayoutParams labelLp = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            labelLp.setMarginEnd(Math.round(12f * density));
            addView(labelView, labelLp);

            if (menuMode) {
                switchView = null;
                setContentDescription(labelView.getText());
                setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
                iconView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                labelView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
                if (title instanceof TextView tv) labelView.setTypeface(tv.getTypeface());
                modeSpinner = createMiuixSpinner(context);
                // Retain the host's MIUIX popup, but use a single trailing indicator
                // even on hosts whose fallback spinner normally draws a Material arrow.
                modeSpinner.setBackgroundColor(Color.TRANSPARENT);
                modeSpinner.setPadding(0, 0, 0, 0);
                modeSpinner.setMinimumWidth(0);
                modeSpinner.setFocusable(false);
                modeSpinner.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                int dropdownLayout = resourceId(this, "miuix_appcompat_simple_spinner_dropdown_item", "layout");
                if (dropdownLayout == 0) dropdownLayout = android.R.layout.simple_spinner_dropdown_item;
                String[] labels = {
                    modeLabel(context, SpatialWire.MODE_OFF),
                    modeLabel(context, SpatialWire.MODE_FIXED),
                    modeLabel(context, SpatialWire.MODE_HEAD_TRACKING),
                };
                spinnerAdapter = new ArrayAdapter<>(modeSpinner.getContext(),
                        android.R.layout.simple_spinner_item, android.R.id.text1, labels) {
                    @Override
                    public boolean areAllItemsEnabled() { return false; }

                    @Override
                    public boolean isEnabled(int position) {
                        return position != SpatialWire.MODE_HEAD_TRACKING || calibrated;
                    }

                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        TextView value = convertView instanceof TextView tv ? tv : new TextView(parent.getContext());
                        value.setText(getItem(position));
                        value.setTextColor(menuTint);
                        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                        value.setSingleLine(true);
                        value.setMaxWidth(dp(value, 122));
                        value.setEllipsize(TextUtils.TruncateAt.END);
                        value.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                        return value;
                    }
                };
                spinnerAdapter.setDropDownViewResource(dropdownLayout);
                updatingSpinner = true;
                modeSpinner.setAdapter(spinnerAdapter);
                modeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                        if (updatingSpinner || modeHandler == null || position == currentMode) return;
                        // Spinner commits locally before dispatching this callback.
                        // Undo that selection even when a freshness or debounce guard rejects it.
                        selectConfirmedMode();
                        if (!PanelToggleRow.this.isEnabled() || !isShown()) return;
                        if (openedFor != null && !openedFor.equalsIgnoreCase(preferences.getString("address", ""))) return;
                        modeHandler.onSelect(position);
                    }

                    @Override
                    public void onNothingSelected(AdapterView<?> parent) {}
                });
                modeSpinner.post(() -> updatingSpinner = false);
                addView(modeSpinner, new LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                modeIndicator = new ModeIndicator(context);
                LayoutParams indicatorLp = new LayoutParams(dp(this, 18), dp(this, 18));
                indicatorLp.setMarginStart(dp(this, 5));
                addView(modeIndicator, indicatorLp);

                setOnClickListener(clicked -> {
                    if (!isEnabled() || !isAttachedToWindow()) return;
                    openedFor = preferences.getString("address", "");
                    modeSpinner.performClick();
                });
            } else {
                modeIndicator = null;
                modeSpinner = null;
                spinnerAdapter = null;
                switchView = createSystemSwitch(context);
                switchView.setClickable(false);
                switchView.setFocusable(false);
                addView(switchView, new LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                setOnClickListener(clicked -> {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                    if (onClick != null) onClick.onToggle(clicked, checked);
                });
            }
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            return true;
        }

        private TextView createSymbolView(Context context, String glyph, float sizeSp) {
            TextView view = new TextView(context);
            if (symbolTypeface != null) {
                view.setTypeface(symbolTypeface);
                view.setText(glyph);
            }
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
            view.setGravity(Gravity.CENTER);
            view.setIncludeFontPadding(false);
            return view;
        }

        private CompoundButton createSystemSwitch(Context context) {
            try {
                Class<?> slidingButton = Class.forName(
                    "miuix.slidingwidget.widget.SlidingButton", false, context.getClassLoader());
                Object instance = slidingButton.getConstructor(Context.class).newInstance(context);
                if (instance instanceof CompoundButton button) return button;
            } catch (Throwable ignored) {
            }
            return new android.widget.Switch(context);
        }

        private Spinner createMiuixSpinner(Context context) {
            try {
                int themeId = resourceId(this, "Theme.DayNight", "style");
                Context themed = themeId != 0
                    ? new android.view.ContextThemeWrapper(context, themeId)
                    : context;
                int defStyleAttr = resourceId(this, "miuixAppcompatSpinnerStyle", "attr");
                if (defStyleAttr == 0) defStyleAttr = android.R.attr.spinnerStyle;
                Class<?> spinnerClass = Class.forName(
                    "miuix.appcompat.widget.Spinner", false, context.getClassLoader());
                Object instance = spinnerClass.getConstructor(
                    Context.class, android.util.AttributeSet.class, int.class, int.class)
                    .newInstance(themed, null, defStyleAttr, Spinner.MODE_DROPDOWN);
                if (instance instanceof Spinner spinner) return spinner;
            } catch (Throwable error) {
                DiagnosticLog.w("HyperPods-XL", "Miuix spinner unavailable", error);
            }
            return new Spinner(context, Spinner.MODE_DROPDOWN);
        }

        private void resolveStyle(Context context, ViewGroup card, View title) {
            boolean night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            titleColor = night ? Color.WHITE : 0xFF1A1A1A;
            mutedColor = night ? 0x99FFFFFF : 0x80000000;
            if (title instanceof TextView tv) {
                titleColor = tv.getCurrentTextColor();
            }
            int selId = resourceId(this, "headset_control_select_item_text_selected", "color");
            int unselId = resourceId(this, "headset_control_select_item_text_unselected", "color");
            if (unselId != 0) mutedColor = context.getColor(unselId);
            if (selId != 0) {
                int candidate = context.getColor(selId);
                if (isChromatic(candidate)) accentColor = candidate;
            }
            int cornerId = resourceId(this, "miplay_detail_header_radius", "dimen");
            float radius = cornerId != 0
                ? context.getResources().getDimension(cornerId)
                : 20f * context.getResources().getDisplayMetrics().density;
            Drawable cardBg = card != null ? card.getBackground() : null;
            Drawable cloned = cardBg != null && cardBg.getConstantState() != null
                ? cardBg.getConstantState().newDrawable(context.getResources()).mutate()
                : null;
            if (cloned instanceof GradientDrawable gd) {
                gd.setCornerRadius(radius);
                setBackground(gd);
            } else {
                int bgId = resourceId(this, "circulate_headset_detail_featurecard_background", "color");
                if (bgId == 0) bgId = resourceId(this, "solid_panel_item_dark_color", "color");
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(radius);
                bg.setColor(bgId != 0 ? context.getColor(bgId) : (night ? 0x0AFFFFFF : 0x0F000000));
                setBackground(bg);
            }
        }

        private static boolean isChromatic(int color) {
            int r = Color.red(color), g = Color.green(color), b = Color.blue(color);
            return Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) > 24;
        }

        void updateState(boolean on, boolean enabled, boolean pending) {
            this.checked = on;
            setEnabled(enabled);
            setClickable(enabled);
            float targetAlpha = (enabled || pending) ? 1.0f : DISABLED_ALPHA;
            if (getAlpha() != targetAlpha) setAlpha(targetAlpha);
            iconView.setTextColor(on ? accentColor : mutedColor);
            if (switchView != null && switchView.isChecked() != on) {
                switchView.setChecked(on);
            }
        }

        void updateMenuState(int mode, boolean calibrated, boolean enabled, boolean pending,
                ModeSelectHandler handler) {
            // A transition to head tracking can briefly publish Fixed.
            // Keep the last settled choice until the operation finishes.
            if (!pending || currentMode < 0) currentMode = mode;
            this.calibrated = calibrated;
            if (handler != null) this.modeHandler = handler;
            setEnabled(enabled && !pending);
            setClickable(enabled && !pending);
            modeSpinner.setEnabled(enabled && !pending);
            String confirmed = spinnerAdapter.getItem(currentMode);
            String description = confirmed;
            if (pending) {
                if (spatialRequest != null && spatialRequest.target != currentMode) {
                    description += " → " + spinnerAdapter.getItem(spatialRequest.target);
                }
                description += "…";
            }
            if (!TextUtils.equals(getStateDescription(), description)) setStateDescription(description);
            modeIndicator.update(pending, pending ? accentColor : mutedColor);
            float targetAlpha = (enabled || pending) ? 1.0f : DISABLED_ALPHA;
            if (getAlpha() != targetAlpha) setAlpha(targetAlpha);
            boolean active = currentMode != SpatialWire.MODE_OFF;
            int tint = active ? accentColor : mutedColor;
            iconView.setTextColor(tint);
            if (menuTint != tint) {
                menuTint = tint;
                if (spinnerAdapter != null) spinnerAdapter.notifyDataSetChanged();
            }
            selectConfirmedMode();
        }

        private void selectConfirmedMode() {
            if (modeSpinner.getSelectedItemPosition() != currentMode) {
                updatingSpinner = true;
                modeSpinner.setSelection(currentMode, false);
                modeSpinner.post(() -> updatingSpinner = false);
            }
        }

        private String modeLabel(Context context, int mode) {
            return switch (mode) {
                case SpatialWire.MODE_FIXED -> HookStrings.get(context, R.string.hook_spatial_fixed);
                case SpatialWire.MODE_HEAD_TRACKING -> HookStrings.get(context, R.string.hook_spatial_head_tracked);
                default -> HookStrings.get(context, R.string.hook_spatial_off);
            };
        }

        void dismissMenu() {}
    }
}
