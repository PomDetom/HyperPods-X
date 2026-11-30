package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Extends the existing native selector with acknowledged adaptive control. */
final class NativeControlPanelAdapter {
    private static volatile NativeControlPanelAdapter installedAdapter;
    private static final Uri REPOSITORY = Uri.parse("content://com.android.bluetooth.ble.app.headsetdata.provider/airpodsRepository");
    private final SharedPreferences preferences;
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
    private static final long OPTIMISTIC_MS = 3000L;
    private static final long OPTIMISTIC_TIMEOUT_CHECK_MS = 3050L;
    private static final long ADAPTIVE_THROTTLE_MS = 100L;
    private static final long ADAPTIVE_OPTIMISTIC_MS = 1500L;
    private final Method updateState;
    private final Field headsetIcon;
    private String cardArtworkName;
    private Drawable.ConstantState cardArtwork;
    private final Field ancSection;
    private final Field sectionOwner;
    private final Field currentNativeMode;
    private final Method hapticFeedback;
    private final Class<?> cardType;
    private final Class<?> itemType;
    private final Field spatialTwoSection;
    private final Field spatialThreeSection;
    private final Field threeSpatialCard;
    private final Method detailUpdateTwoSpatial;
    private final Method detailUpdateThreeSpatial;
    private final Method twoSpatialSetVisible;
    private final Method detailSetAudioEffectVisible;
    private final Method detailApplyHeight;
    private final Method animStateAddFloat;
    private final Object viewPropertyHeight;
    private final Map<ViewGroup, Panel> panels = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ViewGroup, List<WeakReference<View>>> spatialOrders = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<View, Boolean> reorderedDetails = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<View, CompactState> compactDetails = Collections.synchronizedMap(new WeakHashMap<>());
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable synchronize = this::synchronizePanels;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private String lastTargetDiagnostic;
    private volatile boolean closed;
    private final AtomicInteger pendingCommands = new AtomicInteger();
    private final ExecutorService commands = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "HyperPods-native-controls");
        thread.setDaemon(true);
        return thread;
    });

    private static final class CompactState {
        boolean volumeSaved;
        boolean volumeApplied;
        int origVolumeMinHeight;
        int origVolPadL, origVolPadT, origVolPadR, origVolPadB;
        int origSeekbarTitleVisibility = View.VISIBLE;
        WeakReference<TextView> volumeHeader = new WeakReference<>(null);

        boolean spatialSaved;
        boolean spatialApplied;
        int origSpatialHeight = ViewGroup.LayoutParams.WRAP_CONTENT;
        int origSpatPadL, origSpatPadT, origSpatPadR, origSpatPadB;
        final List<int[]> origSpatialChildPaddings = new ArrayList<>();

        boolean quickSaved;
        boolean quickApplied;
        int origAudioRingVis = View.GONE;
        int origMiAudioRingVis = View.GONE;
        int origMoreSettingsVis = View.VISIBLE;
        boolean findViaMiRing;
        WeakReference<LinearLayout> quickRow = new WeakReference<>(null);
        WeakReference<LinearLayout> findTile = new WeakReference<>(null);
        WeakReference<LinearLayout> convTile = new WeakReference<>(null);
        WeakReference<LinearLayout> persTile = new WeakReference<>(null);
        WeakReference<LinearLayout> settingsTile = new WeakReference<>(null);
        WeakReference<NativeQuickActionIconView> findIcon = new WeakReference<>(null);
        WeakReference<NativeQuickActionIconView> convIcon = new WeakReference<>(null);
        WeakReference<NativeQuickActionIconView> persIcon = new WeakReference<>(null);
        WeakReference<NativeQuickActionIconView> settingsIcon = new WeakReference<>(null);
        WeakReference<TextView> findLabel = new WeakReference<>(null);
        WeakReference<TextView> convLabel = new WeakReference<>(null);
        WeakReference<TextView> persLabel = new WeakReference<>(null);
        WeakReference<TextView> settingsLabel = new WeakReference<>(null);
        int convOptimistic;
        long convOptimisticUntil;
        boolean convSawPending;
        int persOptimistic;
        long persOptimisticUntil;
        boolean persSawPending;
        long lastQuickRequest;

        boolean chromeSaved;
        boolean chromeApplied;
        int origPanelWidth = ViewGroup.LayoutParams.WRAP_CONTENT;
        int origPanelPadL, origPanelPadT, origPanelPadR, origPanelPadB;
        int origHeaderPadL, origHeaderPadT, origHeaderPadR, origHeaderPadB;
        int origIconWidth = ViewGroup.LayoutParams.WRAP_CONTENT;
        int origIconHeight = ViewGroup.LayoutParams.WRAP_CONTENT;

        int resolveQuickToggle(boolean conversation, int confirmed, boolean pending, long now) {
            int optimistic = conversation ? convOptimistic : persOptimistic;
            long until = conversation ? convOptimisticUntil : persOptimisticUntil;
            boolean sawPending = conversation ? convSawPending : persSawPending;
            if (confirmed != 1 && confirmed != 2) {
                clearQuickOptimistic(conversation);
                return 0;
            }
            if (optimistic == 0) return confirmed;
            if (confirmed == optimistic) {
                clearQuickOptimistic(conversation);
                return confirmed;
            }
            if (pending) {
                sawPending = true;
                if (conversation) convSawPending = true; else persSawPending = true;
            }
            if (now >= until || (sawPending && !pending)) {
                clearQuickOptimistic(conversation);
                return confirmed;
            }
            return optimistic;
        }

        void startQuickOptimistic(boolean conversation, int value, boolean pending) {
            long until = SystemClock.elapsedRealtime() + OPTIMISTIC_MS;
            if (conversation) {
                convOptimistic = value;
                convOptimisticUntil = until;
                convSawPending = pending;
            } else {
                persOptimistic = value;
                persOptimisticUntil = until;
                persSawPending = pending;
            }
        }

        void clearQuickOptimistic(boolean conversation) {
            if (conversation) {
                convOptimistic = 0;
                convOptimisticUntil = 0;
                convSawPending = false;
            } else {
                persOptimistic = 0;
                persOptimisticUntil = 0;
                persSawPending = false;
            }
        }
    }

    private static final class Panel {
        final WeakReference<View> detail;
        final WeakReference<View> adaptive;
        final List<WeakReference<View>> nativeOrder = new ArrayList<>();
        WeakReference<LinearLayout> ancGroup = new WeakReference<>(null);
        WeakReference<View> sliderContainer = new WeakReference<>(null);
        WeakReference<NativeAdaptiveSliderView> slider = new WeakReference<>(null);
        WeakReference<View> sliderLabels = new WeakReference<>(null);
        Drawable originalAncBackground;
        boolean ancFused;
        String address;
        long lastRequest;
        int lastMode;
        int optimisticMode;
        long optimisticUntil;
        boolean sawPending;
        int optimisticAdaptive = -1;
        long optimisticAdaptiveUntil;
        int lastSubmittedAdaptive = -1;
        int queuedAdaptive = -1;
        long lastAdaptiveSentAt;
        boolean adaptiveDispatchScheduled;
        Runnable adaptiveDispatchRunnable;
        Panel(View detail, View adaptive, String address, ViewGroup card) {
            this.detail = new WeakReference<>(detail);
            this.adaptive = new WeakReference<>(adaptive);
            this.address = address;
            for (int i = 0; i < card.getChildCount(); i++) nativeOrder.add(new WeakReference<>(card.getChildAt(i)));
        }

        void startOptimistic(int mode, boolean pending) {
            optimisticMode = mode;
            optimisticUntil = SystemClock.elapsedRealtime() + OPTIMISTIC_MS;
            sawPending = pending;
        }

        void clearOptimistic() {
            optimisticMode = 0;
            optimisticUntil = 0;
            sawPending = false;
        }

        void startAdaptiveOptimistic(int value) {
            optimisticAdaptive = value;
            optimisticAdaptiveUntil = SystemClock.elapsedRealtime() + ADAPTIVE_OPTIMISTIC_MS;
        }

        void clearAdaptiveOptimistic() {
            optimisticAdaptive = -1;
            optimisticAdaptiveUntil = 0;
        }

        int resolveAdaptiveDisplay(int reported, long now) {
            if (reported < 0 || reported > 100) {
                clearAdaptiveOptimistic();
                lastSubmittedAdaptive = -1;
                return -1;
            }
            if (optimisticAdaptive < 0) {
                lastSubmittedAdaptive = -1;
                return reported;
            }
            if (reported == optimisticAdaptive || now >= optimisticAdaptiveUntil) {
                clearAdaptiveOptimistic();
                lastSubmittedAdaptive = -1;
                return reported;
            }
            return optimisticAdaptive;
        }

        int resolveDisplayMode(int confirmed, boolean pending, long now) {
            if (confirmed < 1 || confirmed > 4) {
                clearOptimistic();
                return 0;
            }
            if (optimisticMode == 0) return confirmed;
            if (confirmed == optimisticMode) {
                clearOptimistic();
                return confirmed;
            }
            if (pending) sawPending = true;
            if (now >= optimisticUntil || (sawPending && !pending)) {
                clearOptimistic();
                return confirmed;
            }
            return optimisticMode;
        }

        void arrange(ViewGroup card, boolean boundDevice) {
            arrangeChildren(card, nativeOrder, boundDevice ? new int[] {2, 0, 3, 1} : new int[] {0, 1, 2, 3});
        }
    }

    private static void arrangeChildren(ViewGroup card, List<WeakReference<View>> nativeOrder, int[] order) {
        if (nativeOrder.size() != order.length || card.getChildCount() != order.length) return;
        List<View> items = new ArrayList<>(order.length);
        for (WeakReference<View> reference : nativeOrder) {
            View item = reference.get();
            if (item == null || item.getParent() != card) return;
            items.add(item);
        }
        // The native selection API indexes its private item list, not the
        // child hierarchy. Keep that list and all original listeners intact.
        for (int position = 0; position < order.length; position++) {
            View item = items.get(order[position]);
            if (card.getChildAt(position) == item) continue;
            card.removeView(item);
            card.addView(item, position);
        }
    }

    private NativeControlPanelAdapter(ClassLoader loader, SharedPreferences preferences) throws Exception {
        this.preferences = preferences;
        detailType = Class.forName("com.miui.circulateplus.world.headset.HeadSetsDetail", false, loader);
        cardType = Class.forName("com.miui.circulate.world.headset.ui.HeadsetSelectCardView", false, loader);
        nativeItems = onlyField(cardType, List.class, false);
        itemType = Class.forName("com.miui.circulate.world.headset.ui.HeadsetSelectItemView", false, loader);
        deviceInfo = detailType.getMethod("getHeadsetDeviceInfo");
        address = deviceInfo.getReturnType().getField("mac");
        modeVisible = detailType.getMethod("setModeVisible", boolean.class);
        updateHeight = detailType.getMethod("W");
        addItem = cardType.getMethod("a", int.class, int.class);
        selectItem = cardType.getMethod("b", int.class);
        Class<?> sectionType = Class.forName("com.miui.circulateplus.world.headset.r", false, loader);
        ancSection = onlyField(detailType, sectionType, false);
        sectionOwner = onlyField(sectionType, detailType, false);
        currentNativeMode = resolveModeField(sectionType);
        updateMode = sectionType.getDeclaredMethod("M", int.class);
        updateMode.setAccessible(true);
        artwork = detailType.getDeclaredMethod("C", deviceInfo.getReturnType());
        artwork.setAccessible(true);
        Method haptic = null;
        try {
            Class<?> hapticHelper = Class.forName("com.miui.circulate.world.utils.y", false, loader);
            haptic = hapticHelper.getDeclaredMethod("a", View.class);
            haptic.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native MIUIX haptic helper unavailable", error);
        }
        hapticFeedback = haptic;
        // a0() sets the card image from a single generic AirPods drawable on every state update.
        // Without it the card keeps that drawable; the controls do not depend on it.
        Method state = null;
        Field icon = null;
        try {
            state = detailType.getDeclaredMethod("a0");
            icon = onlyField(detailType, ImageView.class, false);
        } catch (ReflectiveOperationException error) {
            DiagnosticLog.w("HyperPods-X", "Native headset card artwork unavailable", error);
        }
        updateState = icon == null ? null : state;
        headsetIcon = icon;
        Field twoSection = null, threeSection = null, threeCard = null;
        Method updateTwo = null, updateThree = null, twoVisible = null, detailAudioVis = null;
        try {
            Class<?> twoType = Class.forName("com.miui.circulateplus.world.headset.x", false, loader);
            Class<?> threeType = Class.forName("com.miui.circulateplus.world.headset.h1", false, loader);
            twoSection = onlyField(detailType, twoType, false);
            threeSection = onlyField(detailType, threeType, false);
            threeCard = onlyField(threeType, cardType, false);
            updateTwo = detailType.getDeclaredMethod("U", int.class);
            updateTwo.setAccessible(true);
            updateThree = detailType.getDeclaredMethod("X", int.class);
            updateThree.setAccessible(true);
            twoVisible = twoType.getMethod("l", boolean.class);
            detailAudioVis = detailType.getMethod("setAudioEffectVisible", boolean.class);
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native 3-state spatial panel adapter unavailable", error);
        }
        spatialTwoSection = twoSection;
        spatialThreeSection = threeSection;
        threeSpatialCard = threeCard;
        detailUpdateTwoSpatial = updateTwo;
        detailUpdateThreeSpatial = updateThree;
        twoSpatialSetVisible = twoVisible;
        detailSetAudioEffectVisible = detailAudioVis;

        Method applyHeight = null, addFloat = null;
        Object heightProp = null;
        try {
            Class<?> animStateType = Class.forName("miuix.animation.controller.AnimState", false, loader);
            Class<?> viewPropertyType = Class.forName("miuix.animation.property.ViewProperty", false, loader);
            applyHeight = detailType.getDeclaredMethod("V", float.class, animStateType, String.class);
            applyHeight.setAccessible(true);
            addFloat = animStateType.getMethod("add", viewPropertyType, float.class, long[].class);
            heightProp = viewPropertyType.getField("HEIGHT").get(null);
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native portrait height hook unavailable", error);
        }
        detailApplyHeight = applyHeight;
        animStateAddFloat = addFloat;
        viewPropertyHeight = heightProp;
    }

    private static Field resolveModeField(Class<?> sectionType) {
        List<Field> fields = new ArrayList<>();
        for (Field field : sectionType.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (field.getType() == int.class && !Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers)) {
                fields.add(field);
            }
        }
        Field selected = fields.size() == 1 ? fields.get(0) : null;
        if (selected == null) {
            for (Field field : fields) {
                if ("b".equals(field.getName())) {
                    selected = field;
                    break;
                }
            }
        }
        if (selected == null) {
            DiagnosticLog.w("HyperPods-X", "Native headset section mode field ambiguous; count=" + fields.size());
            return null;
        }
        selected.setAccessible(true);
        return selected;
    }

    private static Field onlyField(Class<?> owner, Class<?> type, boolean mutable) throws ReflectiveOperationException {
        List<Field> fields = new ArrayList<>();
        for (Field field : owner.getDeclaredFields())
            if (field.getType() == type && (!mutable || !Modifier.isFinal(field.getModifiers()))) fields.add(field);
        if (fields.size() != 1) throw new NoSuchFieldException(owner.getName() + ": ambiguous " + type.getName());
        Field result = fields.get(0);
        result.setAccessible(true);
        return result;
    }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        NativeControlPanelAdapter adapter = new NativeControlPanelAdapter(loader, preferences);
        ReloadLifecycle.add(adapter::close);
        ReloadLifecycle.rejectWhile(() -> adapter.pendingCommands.get() != 0);
        module.hook(adapter.artwork).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            try {
                Object info = chain.getArg(0);
                String target = info == null ? null : (String) adapter.address.get(info);
                View detail = (View) chain.getThisObject();
                if (adapter.cardTarget(detail.getContext(), target)) {
                    int icon = detail.getResources().getIdentifier("circulate_airpods_headset_icon", "drawable",
                        detail.getContext().getPackageName());
                    if (icon != 0) return icon;
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native AirPods artwork unavailable", error);
            }
            return chain.proceed();
        });
        if (adapter.updateState != null) module.hook(adapter.updateState).intercept(chain -> {
            Object result = chain.proceed();
            if (!adapter.active()) return result;
            try {
                View detail = (View) chain.getThisObject();
                Object info = adapter.deviceInfo.invoke(detail);
                String target = info == null ? null : (String) adapter.address.get(info);
                if (adapter.cardTarget(detail.getContext(), target)) {
                    adapter.applyCardArtwork(detail);
                    adapter.enforceHiddenNativeControls(detail);
                    adapter.refresh(detail);
                } else if (adapter.compactDetails.containsKey(detail)) {
                    adapter.refresh(detail);
                }
            } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native headset card artwork unavailable", error);
            }
            return result;
        });
        module.hook(adapter.selectItem).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            Panel panel = adapter.panels.get(chain.getThisObject());
            if (panel != null) {
                try {
                    View detail = panel.detail.get();
                    int confirmed = detail == null ? 0 : adapter.confirmedMode(detail);
                    if (confirmed >= 1 && confirmed <= 4) {
                        int displayMode = panel.resolveDisplayMode(confirmed,
                            adapter.preferences.getBoolean("panel_anc_pending", false), SystemClock.elapsedRealtime());
                        if (panel.lastMode == displayMode) return null;
                        return chain.proceed(new Object[] {index(displayMode)});
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native headset selection unavailable", error);
                }
            }
            return chain.proceed();
        });
        module.hook(adapter.updateMode).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            try {
                View detail = (View) adapter.sectionOwner.get(chain.getThisObject());
                int confirmed = adapter.confirmedMode(detail);
                if (confirmed != 0) {
                    Panel panel = adapter.panelForDetail(detail);
                    if (panel != null && chain.getArg(0) instanceof Integer rawMode) {
                        int requested = aacpFromNative(rawMode);
                        if (requested >= 1 && requested <= 4 && requested != confirmed) {
                            panel.startOptimistic(requested, adapter.preferences.getBoolean("panel_anc_pending", false));
                            adapter.scheduleOptimisticCheck();
                        }
                    }
                    // Both provider updates and optimistic click callbacks enter here.
                    // Native unknown-mode handling hides and rebuilds the section for
                    // adaptive; update its state in place instead.
                    adapter.refresh(detail);
                    return null;
                }
            }
            catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native adaptive panel adapter unavailable", error);
            }
            return chain.proceed();
        });
        if (adapter.detailUpdateTwoSpatial != null) module.hook(adapter.detailUpdateTwoSpatial).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            try {
                View detail = (View) chain.getThisObject();
                Object info = adapter.deviceInfo.invoke(detail);
                String target = info == null ? null : (String) adapter.address.get(info);
                if (adapter.cardTarget(detail.getContext(), target) && chain.getArg(0) instanceof Integer status) {
                    adapter.applyThreeStateSpatial(detail, status);
                    return null;
                }
                adapter.arrangeSpatialSectionOrder(detail, false);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native 3-state spatial switch unavailable", error);
            }
            return chain.proceed();
        });
        if (adapter.detailApplyHeight != null && adapter.animStateAddFloat != null && adapter.viewPropertyHeight != null) {
            module.hook(adapter.detailApplyHeight).intercept(chain -> {
                if (!adapter.active() || !"port".equals(chain.getArg(2))) return chain.proceed();
                try {
                    View detail = (View) chain.getThisObject();
                    Object info = adapter.deviceInfo.invoke(detail);
                    String target = info == null ? null : (String) adapter.address.get(info);
                    if (adapter.cardTarget(detail.getContext(), target)) {
                        float measured = adapter.measureCompactPanelHeight(detail);
                        if (measured > 0f) {
                            Object animState = chain.getArg(1);
                            if (animState != null) {
                                adapter.animStateAddFloat.invoke(animState, adapter.viewPropertyHeight, measured, new long[0]);
                            }
                            return chain.proceed(new Object[] {measured, animState, chain.getArg(2)});
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native portrait height override unavailable", error);
                }
                return chain.proceed();
            });
        }
        adapter.listen();
        installedAdapter = adapter;
        // Package lifecycle callbacks are not replayed by libxposed after reload.
        // Reattach to an already visible headset detail after the old item is removed.
        adapter.main.post(adapter::refreshOpenWindows);
        DiagnosticLog.i("HyperPods-X", "Native adaptive headset panel adapter ready");
    }

    private void listen() {
        listener = (prefs, key) -> {
            if (!active()) return;
            if (key == null || "panel_anc".equals(key) || "panel_anc_pending".equals(key) ||
                "panel_anc_available".equals(key) || "panel_adaptive".equals(key) ||
                "panel_adaptive_available".equals(key) || "panel_adaptive_pending".equals(key) ||
                "panel_conversation".equals(key) || "panel_conversation_available".equals(key) ||
                "panel_conversation_pending".equals(key) || "panel_personalized".equals(key) ||
                "panel_personalized_available".equals(key) || "panel_personalized_pending".equals(key) ||
                "native_connected".equals(key) || "panel_readback_until".equals(key) ||
                "panel_audio_route".equals(key) || "panel_model".equals(key) ||
                "address".equals(key) || key.startsWith("panel_spatial_")) {
                scheduleSynchronize();
            }
        };
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    private final Runnable optimisticCheck = this::synchronizePanels;

    private synchronized void scheduleSynchronize() {
        if (!active()) return;
        main.removeCallbacks(synchronize);
        main.postDelayed(synchronize, 50);
    }

    private synchronized void scheduleOptimisticCheck() {
        if (!active()) return;
        main.removeCallbacks(optimisticCheck);
        main.postDelayed(optimisticCheck, OPTIMISTIC_TIMEOUT_CHECK_MS);
    }

    private Panel panelForDetail(View detail) {
        if (detail == null) return null;
        int cardId = detail.getResources().getIdentifier("anc_select_card", "id", detail.getContext().getPackageName());
        View view = cardId == 0 ? null : detail.findViewById(cardId);
        return view instanceof ViewGroup card ? panels.get(card) : null;
    }

    private void synchronizePanels() {
        if (!active()) return;
        List<View> details = new ArrayList<>();
        synchronized (panels) {
            for (Panel panel : panels.values()) {
                View detail = panel.detail.get();
                if (detail != null && detail.isAttachedToWindow() && !details.contains(detail)) details.add(detail);
            }
        }
        for (View detail : details) {
            try {
                refresh(detail);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native headset acknowledgment refresh unavailable", error);
            }
        }
    }

    private boolean cardTarget(Context context, String target) {
        if (!active()) return false;
        String bound = preferences.getString("address", "");
        String model = preferences.getString("panel_model", "");
        boolean enabled = preferences.getBoolean("enabled", false);
        return freshTarget(target) || NativeControlWire.isCardTarget(target, bound, model, enabled,
            NativeControlHost.isSystemAudioConnected(context, target));
    }

    private boolean fresh(String target) {
        return freshTarget(target) && preferences.getBoolean("panel_anc_available", false);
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
            DiagnosticLog.i("HyperPods-X", "Native panel target: " + state);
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
        int horizontal = (side - width) / 2, vertical = Math.round((side - height) * 0.36f);
        return new InsetDrawable(pair, horizontal, vertical, side - width - horizontal, vertical);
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
        if (!fresh(target)) return 0;
        int mode = preferences.getInt("panel_anc", 0);
        return mode >= 1 && mode <= 4 ? mode : 0;
    }

    private int currentSpatialState(String target) {
        if (!freshTarget(target) || !preferences.getBoolean("panel_spatial_available", false)) return -1;
        return preferences.getInt("panel_spatial_mode",
            preferences.getBoolean("panel_spatial_enabled", false) ? 1 : 0);
    }

    private void arrangeSpatialSectionOrder(View detail, boolean spatialAboveAnc) {
        String pkg = detail.getContext().getPackageName();
        int ancTitleId = detail.getResources().getIdentifier("anc_card_text", "id", pkg);
        int ancCardId = detail.getResources().getIdentifier("anc_select_card", "id", pkg);
        int spatialTitleId = detail.getResources().getIdentifier("mi_audio_effect_card_text", "id", pkg);
        int spatialCardId = detail.getResources().getIdentifier("mi_audio_effect_select_card", "id", pkg);
        if (ancTitleId == 0 || ancCardId == 0 || spatialTitleId == 0 || spatialCardId == 0) return;
        View ancTitle = detail.findViewById(ancTitleId);
        View ancCard = detail.findViewById(ancCardId);
        View spatialTitle = detail.findViewById(spatialTitleId);
        View spatialCard = detail.findViewById(spatialCardId);
        if (ancTitle == null || ancCard == null || spatialTitle == null || spatialCard == null) return;
        if (!(ancTitle.getParent() instanceof ViewGroup parent) ||
                spatialTitle.getParent() != parent || spatialCard.getParent() != parent) {
            return;
        }
        View ancAnchor = ancCard.getParent() == parent
            ? ancCard
            : (ancCard.getParent() instanceof View wrapper && wrapper.getParent() == parent ? wrapper : null);
        if (ancAnchor == null) return;
        int spatialTitleIdx = parent.indexOfChild(spatialTitle);
        int spatialCardIdx = parent.indexOfChild(spatialCard);
        int ancTitleIdx = parent.indexOfChild(ancTitle);
        int ancCardIdx = parent.indexOfChild(ancAnchor);
        if (spatialAboveAnc) {
            if (spatialTitleIdx > ancTitleIdx || spatialCardIdx != spatialTitleIdx + 1) {
                ViewGroup.LayoutParams titleLp = spatialTitle.getLayoutParams();
                ViewGroup.LayoutParams cardLp = spatialCard.getLayoutParams();
                parent.removeView(spatialTitle);
                parent.removeView(spatialCard);
                int targetIndex = parent.indexOfChild(ancTitle);
                if (targetIndex < 0) targetIndex = 0;
                parent.addView(spatialTitle, targetIndex, titleLp);
                parent.addView(spatialCard, targetIndex + 1, cardLp);
            }
            reorderedDetails.put(detail, Boolean.TRUE);
        } else {
            if (spatialTitleIdx < ancCardIdx || spatialCardIdx != spatialTitleIdx + 1) {
                ViewGroup.LayoutParams titleLp = spatialTitle.getLayoutParams();
                ViewGroup.LayoutParams cardLp = spatialCard.getLayoutParams();
                parent.removeView(spatialTitle);
                parent.removeView(spatialCard);
                int targetIndex = parent.indexOfChild(ancAnchor) + 1;
                if (targetIndex <= 0) targetIndex = parent.getChildCount();
                parent.addView(spatialTitle, targetIndex, titleLp);
                parent.addView(spatialCard, targetIndex + 1, cardLp);
            }
            reorderedDetails.remove(detail);
        }
    }

    private void applyThreeStateSpatial(View detail, int status) throws ReflectiveOperationException {
        if (detailUpdateThreeSpatial == null || spatialTwoSection == null || spatialThreeSection == null ||
                twoSpatialSetVisible == null || detailSetAudioEffectVisible == null || threeSpatialCard == null) {
            return;
        }
        arrangeSpatialSectionOrder(detail, true);
        Object two = spatialTwoSection.get(detail);
        if (two != null) twoSpatialSetVisible.invoke(two, false);
        detailSetAudioEffectVisible.invoke(detail, false);
        Object three = spatialThreeSection.get(detail);
        if (three != null && threeSpatialCard.get(three) instanceof ViewGroup card) {
            List<WeakReference<View>> order = spatialOrders.get(card);
            if (order == null && card.getChildCount() == 3) {
                order = new ArrayList<>(3);
                for (int i = 0; i < 3; i++) order.add(new WeakReference<>(card.getChildAt(i)));
                spatialOrders.put(card, order);
            }
            if (order != null) arrangeChildren(card, order, new int[] {2, 0, 1});
        }
        detailUpdateThreeSpatial.invoke(detail, status);
    }

    private void refresh(View detail) throws ReflectiveOperationException {
        if (!active()) return;
        Context context = detail.getContext();
        Object info = deviceInfo.invoke(detail);
        String detailTarget = info == null ? null : (String) address.get(info);
        boolean isTarget = cardTarget(context, detailTarget);
        if (isTarget && !preferences.getBoolean("panel_spatial_pending", false)) {
            applyThreeStateSpatial(detail, currentSpatialState(detailTarget));
        }
        String pkg = context.getPackageName();
        int cardId = detail.getResources().getIdentifier("anc_select_card", "id", pkg);
        int titleId = detail.getResources().getIdentifier("anc_card_text", "id", pkg);
        if (cardId == 0 || titleId == 0) return;
        View view = detail.findViewById(cardId);
        View title = detail.findViewById(titleId);
        if (!(view instanceof ViewGroup card) || !cardType.isInstance(card) || title == null) return;
        boolean chromeChanged = applyCompactPanelChrome(detail, isTarget);
        boolean volumeChanged = applyCompactVolume(detail, title, isTarget);
        boolean quickChanged = applyQuickActionRow(detail, title, isTarget);
        int mode = confirmedMode(detail);
        Panel panel = panels.get(card);
        if (mode == 0) {
            boolean spatialChanged = !isTarget && matchSpatialHeightToAnc(detail, card, false);
            if (panel != null) {
                panel.clearOptimistic();
                panel.clearAdaptiveOptimistic();
                panel.lastSubmittedAdaptive = -1;
                panel.queuedAdaptive = -1;
                cancelAdaptiveDispatch(panel);
                View sliderContainer = panel.sliderContainer.get();
                boolean sliderHidden = sliderContainer != null && sliderContainer.getVisibility() != View.GONE;
                unwrapAncFusedGroup(panel, card);
                panel.arrange(card, false);
                panel.lastMode = 0;
                if (panel.adaptive.get() != null) panel.adaptive.get().setVisibility(View.GONE);
                if (sliderContainer != null) sliderContainer.setVisibility(View.GONE);
                if (sliderHidden || chromeChanged || volumeChanged || quickChanged || spatialChanged) scheduleUpdateHeight(detail);
            } else if (chromeChanged || volumeChanged || quickChanged || spatialChanged) {
                scheduleUpdateHeight(detail);
            }
            return;
        }
        boolean layoutChanged = panel == null || card.getVisibility() != View.VISIBLE || title.getVisibility() != View.VISIBLE;
        String target = preferences.getString("address", "");
        if (panel == null) {
            if (card.getChildCount() != 3) return;
            for (int i = 0; i < 3; i++) if (!itemType.isInstance(card.getChildAt(i))) return;
            int iconId = detail.getResources().getIdentifier("headset_adaptive_selector", "drawable", pkg);
            if (iconId == 0) iconId = detail.getResources().getIdentifier("headset_noise_cancel_selector", "drawable", pkg);
            int textId = detail.getResources().getIdentifier("circulate_headset_control_anc_noise_cancel", "string", pkg);
            int toolsTextId = detail.getResources().getIdentifier("tools_text", "id", pkg);
            if (iconId == 0 || textId == 0 || toolsTextId == 0) return;
            // Add through the native API so its internal item list and index3 agree.
            // Keep the native backing-list indexes; only the visual child order changes.
            View adaptive = (View) addItem.invoke(card, iconId, textId);
            View labelView = adaptive.findViewById(toolsTextId);
            if (!(labelView instanceof TextView label)) {
                ((List<?>) nativeItems.get(card)).remove(adaptive);
                card.removeView(adaptive);
                return;
            }
            label.setText(HookStrings.get(context, R.string.hook_adaptive));
            label.setContentDescription(HookStrings.get(context, R.string.hook_adaptive));
            panel = new Panel(detail, adaptive, target, card);
            panels.put(card, panel);
            Panel endpoint = panel;
            adaptive.setOnClickListener(clicked -> requestAdaptive(endpoint, clicked));
        }
        View adaptive = panel.adaptive.get();
        if (adaptive == null || card.getChildCount() != 4 || adaptive.getParent() != card) return;
        panel.address = target;
        adaptive.setVisibility(View.VISIBLE);
        panel.arrange(card, true);
        boolean spatialChanged = matchSpatialHeightToAnc(detail, card, isTarget);
        boolean pending = preferences.getBoolean("panel_anc_pending", false);
        long now = SystemClock.elapsedRealtime();
        int displayMode = panel.resolveDisplayMode(mode, pending, now);
        boolean enabled = preferences.getBoolean("native_connected", false) &&
            preferences.getLong("panel_readback_until", 0) == 0;
        for (int i = 0; i < card.getChildCount(); i++) {
            View item = card.getChildAt(i);
            if (item.isEnabled() != enabled) item.setEnabled(enabled);
        }
        boolean adaptiveAvailable = preferences.getBoolean("panel_adaptive_available", false);
        int reportedAdaptive = preferences.getInt("panel_adaptive", -1);
        boolean showSlider = adaptiveAvailable && reportedAdaptive >= 0 && reportedAdaptive <= 100;
        boolean sliderEnabled = enabled && !pending && mode == 4 && displayMode == 4 && adaptiveAvailable;
        boolean sliderVisibilityChanged = false;
        if (showSlider) {
            ensureAncFusedGroup(panel, detail, card, title);
        } else {
            unwrapAncFusedGroup(panel, card);
        }
        View sliderContainer = panel.sliderContainer.get();
        NativeAdaptiveSliderView slider = panel.slider.get();
        View sliderLabels = panel.sliderLabels.get();
        if (sliderContainer != null && slider != null) {
            int nextVisibility = showSlider ? View.VISIBLE : View.GONE;
            sliderVisibilityChanged = sliderContainer.getVisibility() != nextVisibility;
            sliderContainer.setVisibility(nextVisibility);
            slider.setEnabled(sliderEnabled);
            if (sliderLabels != null) sliderLabels.setAlpha(sliderEnabled ? 1f : 0.45f);
            if (!showSlider || !sliderEnabled) {
                panel.clearAdaptiveOptimistic();
                panel.lastSubmittedAdaptive = -1;
                panel.queuedAdaptive = -1;
                cancelAdaptiveDispatch(panel);
            }
            if (showSlider && !slider.isDragging()) {
                int displayAdaptive = sliderEnabled
                    ? panel.resolveAdaptiveDisplay(reportedAdaptive, now)
                    : reportedAdaptive;
                if (displayAdaptive >= 0 && displayAdaptive <= 100) {
                    slider.setValue(displayAdaptive);
                }
            }
        }
        Object section = ancSection.get(detail);
        if (section != null && currentNativeMode != null) currentNativeMode.setInt(section, switch (displayMode) { case 1 -> 2; case 2 -> 0; case 3 -> 1; default -> -1; });
        if (panel.lastMode != displayMode) {
            selectItem.invoke(card, index(displayMode));
            panel.lastMode = displayMode;
        }
        if (layoutChanged) {
            card.setVisibility(View.VISIBLE);
            title.setVisibility(View.VISIBLE);
            modeVisible.invoke(detail, true);
        }
        if (layoutChanged || sliderVisibilityChanged || chromeChanged || volumeChanged || quickChanged || spatialChanged) {
            scheduleUpdateHeight(detail);
        }
    }

    private void scheduleUpdateHeight(View detail) {
        main.post(() -> {
            if (!active() || !detail.isAttachedToWindow()) return;
            try { updateHeight.invoke(detail); }
            catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native adaptive panel height unavailable", error);
            }
        });
    }

    private float measureCompactPanelHeight(View detail) {
        String pkg = detail.getContext().getPackageName();
        int panelId = detail.getResources().getIdentifier("headsets_control", "id", pkg);
        if (panelId == 0 || !(detail.findViewById(panelId) instanceof ViewGroup panel)) return -1f;
        if (panel.getChildCount() == 0 || !(panel.getChildAt(0) instanceof ViewGroup scroll)) return -1f;
        if (scroll.getChildCount() == 0) return -1f;
        View content = scroll.getChildAt(0);
        float density = detail.getResources().getDisplayMetrics().density;
        ViewGroup.LayoutParams lp = panel.getLayoutParams();
        int panelWidth = lp != null && lp.width > 0 ? lp.width : panel.getWidth();
        if (panelWidth <= 0) panelWidth = Math.round(300f * density);
        int contentWidth = panelWidth - panel.getPaddingLeft() - panel.getPaddingRight();
        if (contentWidth <= 0) return -1f;
        content.measure(
            View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        float measured = content.getMeasuredHeight() + panel.getPaddingTop() + panel.getPaddingBottom();
        int maxId = detail.getResources().getIdentifier("circulate_headset_detail_scrollview_max_height_port", "dimen", pkg);
        if (maxId != 0) {
            float maxHeight = detail.getResources().getDimension(maxId);
            if (maxHeight > 0f) measured = Math.min(measured, maxHeight);
        }
        return measured;
    }

    private static GradientDrawable createFusedCardBackground(float density) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(0x14FFFFFF);
        bg.setCornerRadius(24f * density);
        return bg;
    }

    private static void clearMiBlur(View view) {
        try {
            Method setBlur = view.getClass().getMethod("setMiBackgroundBlurMode", int.class);
            setBlur.invoke(view, 0);
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    private boolean applyCompactPanelChrome(View detail, boolean compact) {
        String pkg = detail.getContext().getPackageName();
        int panelId = detail.getResources().getIdentifier("headsets_control", "id", pkg);
        int nameId = detail.getResources().getIdentifier("headset_device_name", "id", pkg);
        int iconId = detail.getResources().getIdentifier("device_item", "id", pkg);
        View panel = panelId == 0 ? null : detail.findViewById(panelId);
        View nameView = nameId == 0 ? null : detail.findViewById(nameId);
        View header = nameView != null && nameView.getParent() instanceof View parent ? parent : null;
        View icon = iconId == 0 ? null : detail.findViewById(iconId);
        CompactState state = compactDetails.get(detail);
        if (compact) {
            if (state == null) {
                state = new CompactState();
                compactDetails.put(detail, state);
            }
            if (!state.chromeSaved) {
                if (panel != null) {
                    ViewGroup.LayoutParams lp = panel.getLayoutParams();
                    state.origPanelWidth = lp != null ? lp.width : ViewGroup.LayoutParams.WRAP_CONTENT;
                    state.origPanelPadL = panel.getPaddingLeft();
                    state.origPanelPadT = panel.getPaddingTop();
                    state.origPanelPadR = panel.getPaddingRight();
                    state.origPanelPadB = panel.getPaddingBottom();
                }
                if (header != null) {
                    state.origHeaderPadL = header.getPaddingLeft();
                    state.origHeaderPadT = header.getPaddingTop();
                    state.origHeaderPadR = header.getPaddingRight();
                    state.origHeaderPadB = header.getPaddingBottom();
                }
                if (icon != null) {
                    ViewGroup.LayoutParams lp = icon.getLayoutParams();
                    state.origIconWidth = lp != null ? lp.width : ViewGroup.LayoutParams.WRAP_CONTENT;
                    state.origIconHeight = lp != null ? lp.height : ViewGroup.LayoutParams.WRAP_CONTENT;
                }
                state.chromeSaved = true;
            }
            float density = detail.getResources().getDisplayMetrics().density;
            boolean changed = false;
            if (panel != null) {
                int targetWidth = Math.round(300f * density);
                ViewGroup.LayoutParams lp = panel.getLayoutParams();
                if (lp != null && lp.width != targetWidth) {
                    lp.width = targetWidth;
                    panel.setLayoutParams(lp);
                    changed = true;
                }
                int padH = Math.round(14f * density);
                int padT = Math.round(6f * density);
                int padB = Math.round(16f * density);
                if (panel.getPaddingLeft() != padH || panel.getPaddingTop() != padT ||
                        panel.getPaddingRight() != padH || panel.getPaddingBottom() != padB) {
                    panel.setPadding(padH, padT, padH, padB);
                    changed = true;
                }
            }
            if (header != null) {
                int headerTop = Math.round(18f * density);
                if (header.getPaddingTop() != headerTop) {
                    header.setPadding(state.origHeaderPadL, headerTop, state.origHeaderPadR, state.origHeaderPadB);
                    changed = true;
                }
            }
            if (icon != null) {
                int iconHeight = Math.round(144f * density);
                ViewGroup.LayoutParams lp = icon.getLayoutParams();
                if (lp != null && (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != iconHeight)) {
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    lp.height = iconHeight;
                    icon.setLayoutParams(lp);
                    changed = true;
                }
            }
            state.chromeApplied = true;
            return changed;
        }
        if (state == null || !state.chromeSaved || !state.chromeApplied) return false;
        if (panel != null) {
            ViewGroup.LayoutParams lp = panel.getLayoutParams();
            if (lp != null) {
                lp.width = state.origPanelWidth;
                panel.setLayoutParams(lp);
            }
            panel.setPadding(state.origPanelPadL, state.origPanelPadT, state.origPanelPadR, state.origPanelPadB);
        }
        if (header != null) {
            header.setPadding(state.origHeaderPadL, state.origHeaderPadT, state.origHeaderPadR, state.origHeaderPadB);
        }
        if (icon != null) {
            ViewGroup.LayoutParams lp = icon.getLayoutParams();
            if (lp != null) {
                lp.width = state.origIconWidth;
                lp.height = state.origIconHeight;
                icon.setLayoutParams(lp);
            }
        }
        state.chromeApplied = false;
        return true;
    }

    private boolean applyCompactVolume(View detail, View ancTitleView, boolean compact) {
        String pkg = detail.getContext().getPackageName();
        int volumeBarId = detail.getResources().getIdentifier("volume_bar", "id", pkg);
        int seekbarTitleId = detail.getResources().getIdentifier("seekbar_title_container", "id", pkg);
        int volumeTitleId = detail.getResources().getIdentifier("volume_title", "id", pkg);
        int sliderId = detail.getResources().getIdentifier("volume_row_sliderr", "id", pkg);
        int iconId = detail.getResources().getIdentifier("volume_icon_container", "id", pkg);
        if (volumeBarId == 0) return false;
        View volumeBar = detail.findViewById(volumeBarId);
        if (volumeBar == null) return false;
        View seekbarTitle = seekbarTitleId == 0 ? null : detail.findViewById(seekbarTitleId);
        TextView volumeTitle = volumeTitleId != 0 && detail.findViewById(volumeTitleId) instanceof TextView tv ? tv : null;
        View volumeSlider = sliderId == 0 ? null : detail.findViewById(sliderId);
        View volumeIcon = iconId == 0 ? null : detail.findViewById(iconId);
        CompactState state = compactDetails.get(detail);
        if (compact) {
            if (state == null) {
                state = new CompactState();
                compactDetails.put(detail, state);
            }
            if (!state.volumeSaved) {
                state.origVolumeMinHeight = volumeBar.getMinimumHeight();
                state.origVolPadL = volumeBar.getPaddingLeft();
                state.origVolPadT = volumeBar.getPaddingTop();
                state.origVolPadR = volumeBar.getPaddingRight();
                state.origVolPadB = volumeBar.getPaddingBottom();
                if (seekbarTitle != null) state.origSeekbarTitleVisibility = seekbarTitle.getVisibility();
                state.volumeSaved = true;
            }
            Context context = detail.getContext();
            float density = context.getResources().getDisplayMetrics().density;
            TextView ancTitle = ancTitleView instanceof TextView tv ? tv : null;
            TextView header = state.volumeHeader.get();
            if (header == null) {
                header = new TextView(context);
                header.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                if (ancTitle != null) {
                    header.setTextSize(TypedValue.COMPLEX_UNIT_PX, ancTitle.getTextSize());
                    header.setTextColor(ancTitle.getTextColors());
                    header.setTypeface(ancTitle.getTypeface());
                } else {
                    header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                    header.setTextColor(0x80FFFFFF);
                    header.setTypeface(Typeface.create("mipro-regular", Typeface.NORMAL));
                }
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                int marginStart = ancTitle != null && ancTitle.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp
                    ? mlp.getMarginStart() : Math.round(10f * density);
                lp.setMarginStart(marginStart);
                lp.topMargin = Math.round(8f * density);
                lp.bottomMargin = Math.round(6f * density);
                header.setLayoutParams(lp);
                state.volumeHeader = new WeakReference<>(header);
            }
            if (volumeTitle != null && !TextUtils.isEmpty(volumeTitle.getText())) {
                header.setText(volumeTitle.getText());
            }
            int headerVisibility = volumeBar.getVisibility();
            boolean changed = header.getVisibility() != headerVisibility;
            header.setVisibility(headerVisibility);
            if (volumeBar.getParent() instanceof ViewGroup parent) {
                int volumeIndex = parent.indexOfChild(volumeBar);
                if (header.getParent() != parent) {
                    if (header.getParent() instanceof ViewGroup oldParent) oldParent.removeView(header);
                    parent.addView(header, Math.max(0, volumeIndex));
                    changed = true;
                } else if (parent.indexOfChild(header) != volumeIndex - 1) {
                    ViewGroup.LayoutParams lp = header.getLayoutParams();
                    parent.removeView(header);
                    int nextVolumeIndex = parent.indexOfChild(volumeBar);
                    parent.addView(header, Math.max(0, nextVolumeIndex), lp);
                    changed = true;
                }
            }
            if (seekbarTitle != null && seekbarTitle.getVisibility() != View.GONE) {
                seekbarTitle.setVisibility(View.GONE);
                changed = true;
            }
            setRelativeBelowAnchor(volumeSlider, false, 0);
            setRelativeBelowAnchor(volumeIcon, false, 0);
            int padH = Math.round(14f * density);
            int padV = Math.round(10f * density);
            if (volumeBar.getMinimumHeight() != 0 || volumeBar.getPaddingTop() != padV ||
                    volumeBar.getPaddingBottom() != padV || volumeBar.getPaddingLeft() != padH ||
                    volumeBar.getPaddingRight() != padH) {
                volumeBar.setMinimumHeight(0);
                volumeBar.setPadding(padH, padV, padH, padV);
                changed = true;
            }
            state.volumeApplied = true;
            return changed;
        }
        if (state == null || !state.volumeSaved || !state.volumeApplied) return false;
        TextView header = state.volumeHeader.get();
        if (header != null && header.getParent() instanceof ViewGroup parent) {
            parent.removeView(header);
        }
        state.volumeHeader.clear();
        if (seekbarTitle != null) {
            seekbarTitle.setVisibility(state.origSeekbarTitleVisibility);
            setRelativeBelowAnchor(volumeSlider, true, seekbarTitle.getId());
            setRelativeBelowAnchor(volumeIcon, true, seekbarTitle.getId());
        }
        volumeBar.setMinimumHeight(state.origVolumeMinHeight);
        volumeBar.setPadding(state.origVolPadL, state.origVolPadT, state.origVolPadR, state.origVolPadB);
        state.volumeApplied = false;
        return true;
    }

    private void enforceHiddenNativeControls(View detail) {
        CompactState state = compactDetails.get(detail);
        if (state == null || !state.quickApplied) return;
        String pkg = detail.getContext().getPackageName();
        int audioRingId = detail.getResources().getIdentifier("audio_ring_card", "id", pkg);
        int miAudioRingId = detail.getResources().getIdentifier("mi_audio_ring_card", "id", pkg);
        int moreSettingsId = detail.getResources().getIdentifier("headset_more_settings", "id", pkg);
        View audioRing = audioRingId == 0 ? null : detail.findViewById(audioRingId);
        View miAudioRing = miAudioRingId == 0 ? null : detail.findViewById(miAudioRingId);
        View moreSettings = moreSettingsId == 0 ? null : detail.findViewById(moreSettingsId);
        if (miAudioRing != null && miAudioRing.getVisibility() == View.VISIBLE) {
            state.origMiAudioRingVis = View.VISIBLE;
            state.findViaMiRing = true;
            miAudioRing.setVisibility(View.GONE);
        }
        if (audioRing != null && audioRing.getVisibility() == View.VISIBLE) {
            state.origAudioRingVis = View.VISIBLE;
            audioRing.setVisibility(View.GONE);
        }
        if (moreSettings != null && moreSettings.getVisibility() == View.VISIBLE) {
            state.origMoreSettingsVis = View.VISIBLE;
            moreSettings.setVisibility(View.GONE);
        }
    }

    private boolean applyQuickActionRow(View detail, View ancTitleView, boolean compact) {
        String pkg = detail.getContext().getPackageName();
        int audioRingId = detail.getResources().getIdentifier("audio_ring_card", "id", pkg);
        int miAudioRingId = detail.getResources().getIdentifier("mi_audio_ring_card", "id", pkg);
        int moreSettingsId = detail.getResources().getIdentifier("headset_more_settings", "id", pkg);
        int volumeBarId = detail.getResources().getIdentifier("volume_bar", "id", pkg);
        View audioRing = audioRingId == 0 ? null : detail.findViewById(audioRingId);
        View miAudioRing = miAudioRingId == 0 ? null : detail.findViewById(miAudioRingId);
        View moreSettings = moreSettingsId == 0 ? null : detail.findViewById(moreSettingsId);
        View volumeBar = volumeBarId == 0 ? null : detail.findViewById(volumeBarId);
        CompactState state = compactDetails.get(detail);
        if (compact) {
            if (state == null) {
                state = new CompactState();
                compactDetails.put(detail, state);
            }
            if (!state.quickSaved) {
                state.origAudioRingVis = audioRing != null ? audioRing.getVisibility() : View.GONE;
                state.origMiAudioRingVis = miAudioRing != null ? miAudioRing.getVisibility() : View.GONE;
                state.origMoreSettingsVis = moreSettings != null ? moreSettings.getVisibility() : View.VISIBLE;
                state.findViaMiRing = miAudioRing != null && miAudioRing.getVisibility() == View.VISIBLE;
                state.quickSaved = true;
            }
            boolean changed = false;
            if (miAudioRing != null && miAudioRing.getVisibility() != View.GONE) {
                if (miAudioRing.getVisibility() == View.VISIBLE) {
                    state.origMiAudioRingVis = View.VISIBLE;
                    state.findViaMiRing = true;
                }
                miAudioRing.setVisibility(View.GONE);
                changed = true;
            }
            if (audioRing != null && audioRing.getVisibility() != View.GONE) {
                if (audioRing.getVisibility() == View.VISIBLE) {
                    state.origAudioRingVis = View.VISIBLE;
                }
                audioRing.setVisibility(View.GONE);
                changed = true;
            }
            if (moreSettings != null && moreSettings.getVisibility() != View.GONE) {
                if (moreSettings.getVisibility() == View.VISIBLE) {
                    state.origMoreSettingsVis = View.VISIBLE;
                }
                moreSettings.setVisibility(View.GONE);
                changed = true;
            }

            Context context = detail.getContext();
            float density = context.getResources().getDisplayMetrics().density;
            LinearLayout row = state.quickRow.get();
            if (row == null) {
                row = createQuickActionRow(detail, state, context, density);
                changed = true;
            }

            View anchor = state.volumeHeader.get();
            if (anchor == null || anchor.getParent() == null) anchor = volumeBar;
            if (anchor == null && ancTitleView != null) anchor = ancTitleView;
            if (anchor != null && anchor.getParent() instanceof ViewGroup parent) {
                int anchorIndex = parent.indexOfChild(anchor);
                if (row.getParent() != parent) {
                    if (row.getParent() instanceof ViewGroup oldParent) oldParent.removeView(row);
                    parent.addView(row, Math.max(0, anchorIndex));
                    changed = true;
                } else if (parent.indexOfChild(row) != anchorIndex - 1) {
                    ViewGroup.LayoutParams lp = row.getLayoutParams();
                    parent.removeView(row);
                    int nextAnchorIndex = parent.indexOfChild(anchor);
                    parent.addView(row, Math.max(0, nextAnchorIndex), lp);
                    changed = true;
                }
            }

            updateQuickActionTiles(detail, state, audioRing, miAudioRing);
            state.quickApplied = true;
            return changed;
        }
        if (state == null || !state.quickSaved || !state.quickApplied) return false;
        LinearLayout row = state.quickRow.get();
        if (row != null && row.getParent() instanceof ViewGroup parent) {
            parent.removeView(row);
        }
        state.quickRow.clear();
        state.findTile.clear();
        state.convTile.clear();
        state.persTile.clear();
        state.settingsTile.clear();
        state.findIcon.clear();
        state.convIcon.clear();
        state.persIcon.clear();
        state.settingsIcon.clear();
        state.findLabel.clear();
        state.convLabel.clear();
        state.persLabel.clear();
        state.settingsLabel.clear();
        state.clearQuickOptimistic(true);
        state.clearQuickOptimistic(false);
        if (audioRing != null) audioRing.setVisibility(state.origAudioRingVis);
        if (miAudioRing != null) miAudioRing.setVisibility(state.origMiAudioRingVis);
        if (moreSettings != null) moreSettings.setVisibility(state.origMoreSettingsVis);
        state.quickApplied = false;
        return true;
    }

    private LinearLayout createQuickActionRow(View detail, CompactState state, Context context, float density) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Math.round(4f * density);
        rowLp.bottomMargin = Math.round(6f * density);
        row.setLayoutParams(rowLp);

        int gap = Math.round(8f * density);
        Typeface typeface = Typeface.create("mipro-medium", Typeface.NORMAL);
        LinearLayout find = createQuickTile(context, density, gap, false,
            NativeQuickActionIconView.Kind.FIND, R.string.hook_quick_find, typeface);
        LinearLayout conv = createQuickTile(context, density, gap, false,
            NativeQuickActionIconView.Kind.CONVERSATION, R.string.hook_quick_conversation, typeface);
        LinearLayout pers = createQuickTile(context, density, gap, false,
            NativeQuickActionIconView.Kind.PERSONALIZED, R.string.hook_quick_personalized, typeface);
        LinearLayout settings = createQuickTile(context, density, gap, true,
            NativeQuickActionIconView.Kind.SETTINGS, R.string.hook_quick_settings, typeface);

        row.addView(find);
        row.addView(conv);
        row.addView(pers);
        row.addView(settings);

        find.setOnClickListener(clicked -> {
            performHaptic(clicked);
            triggerNativeRingCard(detail, state);
        });
        conv.setOnClickListener(clicked -> {
            performHaptic(clicked);
            requestQuickToggle(detail, state, true);
        });
        pers.setOnClickListener(clicked -> {
            performHaptic(clicked);
            requestQuickToggle(detail, state, false);
        });
        settings.setOnClickListener(clicked -> {
            performHaptic(clicked);
            triggerSettings(detail);
        });

        state.quickRow = new WeakReference<>(row);
        state.findTile = new WeakReference<>(find);
        state.convTile = new WeakReference<>(conv);
        state.persTile = new WeakReference<>(pers);
        state.settingsTile = new WeakReference<>(settings);
        state.findIcon = new WeakReference<>((NativeQuickActionIconView) find.getChildAt(0));
        state.convIcon = new WeakReference<>((NativeQuickActionIconView) conv.getChildAt(0));
        state.persIcon = new WeakReference<>((NativeQuickActionIconView) pers.getChildAt(0));
        state.settingsIcon = new WeakReference<>((NativeQuickActionIconView) settings.getChildAt(0));
        state.findLabel = new WeakReference<>((TextView) find.getChildAt(1));
        state.convLabel = new WeakReference<>((TextView) conv.getChildAt(1));
        state.persLabel = new WeakReference<>((TextView) pers.getChildAt(1));
        state.settingsLabel = new WeakReference<>((TextView) settings.getChildAt(1));
        return row;
    }

    private static LinearLayout createQuickTile(Context context, float density, int gap, boolean last,
            NativeQuickActionIconView.Kind iconKind, int labelRes, Typeface typeface) {
        LinearLayout tile = new LinearLayout(context);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setClickable(true);
        tile.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Math.round(64f * density), 1f);
        if (!last) lp.setMarginEnd(gap);
        tile.setLayoutParams(lp);
        int padH = Math.round(4f * density);
        tile.setPadding(padH, 0, padH, 0);
        tile.setBackground(createQuickTileBackground(density, false));

        NativeQuickActionIconView icon = new NativeQuickActionIconView(context, iconKind);
        int iconSize = Math.round(22f * density);
        tile.addView(icon, new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView label = new TextView(context);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = Math.round(5f * density);
        label.setLayoutParams(labelLp);
        label.setGravity(Gravity.CENTER);
        label.setText(HookStrings.get(context, labelRes));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTypeface(typeface);
        label.setTextColor(0xCCFFFFFF);
        tile.addView(label);

        return tile;
    }

    private static GradientDrawable createQuickTileBackground(float density, boolean active) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(active ? 0xEBFFFFFF : 0x14FFFFFF);
        bg.setCornerRadius(18f * density);
        return bg;
    }

    private void updateQuickActionTiles(View detail, CompactState state, View audioRing, View miAudioRing) {
        float density = detail.getResources().getDisplayMetrics().density;
        long now = SystemClock.elapsedRealtime();
        boolean connected = preferences.getBoolean("native_connected", false)
            && preferences.getLong("panel_readback_until", 0) == 0;

        boolean findAvailable = findClickableTarget(miAudioRing) != null || findClickableTarget(audioRing) != null;
        applyTileVisual(state.findTile.get(), state.findIcon.get(), state.findLabel.get(), density, findAvailable, false);

        boolean convAvailable = preferences.getBoolean("panel_conversation_available", false);
        boolean convPending = preferences.getBoolean("panel_conversation_pending", false);
        int convConfirmed = preferences.getInt("panel_conversation", 0);
        int convDisplay = convAvailable
            ? state.resolveQuickToggle(true, convConfirmed, convPending, now) : 0;
        if (!convAvailable) state.clearQuickOptimistic(true);
        applyTileVisual(state.convTile.get(), state.convIcon.get(), state.convLabel.get(), density,
            connected && convAvailable && !convPending, convDisplay == 1);

        boolean persAvailable = preferences.getBoolean("panel_personalized_available", false);
        boolean persPending = preferences.getBoolean("panel_personalized_pending", false);
        int persConfirmed = preferences.getInt("panel_personalized", 0);
        int persDisplay = persAvailable
            ? state.resolveQuickToggle(false, persConfirmed, persPending, now) : 0;
        if (!persAvailable) state.clearQuickOptimistic(false);
        applyTileVisual(state.persTile.get(), state.persIcon.get(), state.persLabel.get(), density,
            connected && persAvailable && !persPending, persDisplay == 1);

        String bound = preferences.getString("address", "");
        boolean settingsAvailable = !TextUtils.isEmpty(bound);
        applyTileVisual(state.settingsTile.get(), state.settingsIcon.get(), state.settingsLabel.get(),
            density, settingsAvailable, false);
    }

    private static void applyTileVisual(LinearLayout tile, NativeQuickActionIconView icon, TextView label,
            float density, boolean enabled, boolean active) {
        if (tile == null) return;
        tile.setEnabled(enabled);
        tile.setAlpha(enabled ? 1f : 0.4f);
        tile.setBackground(createQuickTileBackground(density, active));
        int tint = active ? 0xFF0D84FF : 0xCCFFFFFF;
        if (icon != null) icon.setIconColor(tint);
        if (label != null) label.setTextColor(tint);
    }

    private void triggerNativeRingCard(View detail, CompactState state) {
        String pkg = detail.getContext().getPackageName();
        int audioRingId = detail.getResources().getIdentifier("audio_ring_card", "id", pkg);
        int miAudioRingId = detail.getResources().getIdentifier("mi_audio_ring_card", "id", pkg);
        View audioRing = audioRingId == 0 ? null : detail.findViewById(audioRingId);
        View miAudioRing = miAudioRingId == 0 ? null : detail.findViewById(miAudioRingId);
        View first = state.findViaMiRing ? miAudioRing : audioRing;
        View second = state.findViaMiRing ? audioRing : miAudioRing;
        View target = findClickableTarget(first);
        if (target == null) target = findClickableTarget(second);
        if (target != null) target.performClick();
    }

    private static View findClickableTarget(View root) {
        if (root == null) return null;
        if (root.hasOnClickListeners() || root.isClickable()) return root;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findClickableTarget(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private void triggerSettings(View detail) {
        String pkg = detail.getContext().getPackageName();
        int moreSettingsId = detail.getResources().getIdentifier("headset_more_settings", "id", pkg);
        View moreSettings = moreSettingsId == 0 ? null : detail.findViewById(moreSettingsId);
        if (moreSettings != null && (moreSettings.hasOnClickListeners() || moreSettings.isClickable())) {
            moreSettings.performClick();
            return;
        }
        String address = preferences.getString("address", "");
        if (TextUtils.isEmpty(address)) return;
        Context app = detail.getContext().getApplicationContext();
        app.startActivity(new Intent()
            .setClassName(NativeControlWire.APP, NativeControlWire.APP + ".DeviceSettingsActivity")
            .putExtra("device_address", address)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void requestQuickToggle(View detail, CompactState state, boolean conversation) {
        if (!active()) return;
        try {
            Object info = deviceInfo.invoke(detail);
            String detailTarget = info == null ? null : (String) address.get(info);
            long now = SystemClock.elapsedRealtime();
            String availableKey = conversation ? "panel_conversation_available" : "panel_personalized_available";
            String pendingKey = conversation ? "panel_conversation_pending" : "panel_personalized_pending";
            String valueKey = conversation ? "panel_conversation" : "panel_personalized";
            String commandKey = conversation ? "hyperpods_conversation" : "hyperpods_personalized";
            if (!freshTarget(detailTarget) || !preferences.getBoolean("native_connected", false) ||
                preferences.getLong("panel_readback_until", 0) != 0 ||
                !preferences.getBoolean(availableKey, false) ||
                preferences.getBoolean(pendingKey, false) ||
                now - state.lastQuickRequest < 300) {
                return;
            }
            int confirmed = preferences.getInt(valueKey, 0);
            if (confirmed != 1 && confirmed != 2) return;
            int nextValue = confirmed == 1 ? 2 : 1;
            state.lastQuickRequest = now;
            state.startQuickOptimistic(conversation, nextValue, false);
            refresh(detail);
            scheduleOptimisticCheck();

            String target = preferences.getString("address", "");
            Context context = detail.getContext().getApplicationContext();
            pendingCommands.incrementAndGet();
            try {
                commands.execute(() -> {
                    boolean accepted = false;
                    try {
                        if (!freshTarget(target) || preferences.getBoolean(pendingKey, false)) return;
                        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                        if (manager == null || manager.getAdapter() == null) return;
                        Bundle request = new Bundle();
                        request.putString("extra_key", commandKey);
                        request.putString("extra_value", nextValue == 1 ? "01" : "02");
                        request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                        Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                        accepted = result != null && result.getInt("extra_command_state", 0) == 1;
                        if (!accepted) DiagnosticLog.w("HyperPods-X", "Native quick toggle request was not accepted: " + commandKey);
                    } catch (RuntimeException error) {
                        DiagnosticLog.w("HyperPods-X", "Native quick toggle request unavailable", error);
                    } finally {
                        pendingCommands.decrementAndGet();
                        if (!accepted && active()) {
                            main.post(() -> {
                                state.clearQuickOptimistic(conversation);
                                synchronizePanels();
                            });
                        }
                    }
                });
            } catch (RuntimeException error) {
                pendingCommands.decrementAndGet();
                state.clearQuickOptimistic(conversation);
                synchronizePanels();
                throw error;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native quick toggle control unavailable", error);
        }
    }

    private static void setRelativeBelowAnchor(View view, boolean below, int anchorId) {
        if (view == null || !(view.getLayoutParams() instanceof RelativeLayout.LayoutParams lp)) return;
        if (below && anchorId != 0) {
            lp.removeRule(RelativeLayout.ALIGN_PARENT_TOP);
            lp.addRule(RelativeLayout.BELOW, anchorId);
        } else {
            lp.removeRule(RelativeLayout.BELOW);
            lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
        }
        view.setLayoutParams(lp);
    }

    private boolean matchSpatialHeightToAnc(View detail, ViewGroup ancCard, boolean compact) {
        String pkg = detail.getContext().getPackageName();
        int spatialCardId = detail.getResources().getIdentifier("mi_audio_effect_select_card", "id", pkg);
        if (spatialCardId == 0) return false;
        View spatialView = detail.findViewById(spatialCardId);
        if (!(spatialView instanceof ViewGroup spatialCard)) return false;
        CompactState state = compactDetails.get(detail);
        if (compact) {
            if (state == null) {
                state = new CompactState();
                compactDetails.put(detail, state);
            }
            if (!state.spatialSaved) {
                ViewGroup.LayoutParams lp = spatialCard.getLayoutParams();
                state.origSpatialHeight = lp != null ? lp.height : ViewGroup.LayoutParams.WRAP_CONTENT;
                state.origSpatPadL = spatialCard.getPaddingLeft();
                state.origSpatPadT = spatialCard.getPaddingTop();
                state.origSpatPadR = spatialCard.getPaddingRight();
                state.origSpatPadB = spatialCard.getPaddingBottom();
                state.origSpatialChildPaddings.clear();
                for (int i = 0; i < spatialCard.getChildCount(); i++) {
                    View child = spatialCard.getChildAt(i);
                    state.origSpatialChildPaddings.add(new int[] {
                        child.getPaddingLeft(), child.getPaddingTop(), child.getPaddingRight(), child.getPaddingBottom()
                    });
                }
                state.spatialSaved = true;
            }
            boolean changed = false;
            if (spatialCard.getPaddingLeft() != ancCard.getPaddingLeft() ||
                    spatialCard.getPaddingTop() != ancCard.getPaddingTop() ||
                    spatialCard.getPaddingRight() != ancCard.getPaddingRight() ||
                    spatialCard.getPaddingBottom() != ancCard.getPaddingBottom()) {
                spatialCard.setPadding(ancCard.getPaddingLeft(), ancCard.getPaddingTop(),
                    ancCard.getPaddingRight(), ancCard.getPaddingBottom());
                changed = true;
            }
            if (ancCard.getChildCount() > 0) {
                View ancChild = ancCard.getChildAt(0);
                int top = ancChild.getPaddingTop();
                int bottom = ancChild.getPaddingBottom();
                for (int i = 0; i < spatialCard.getChildCount(); i++) {
                    View child = spatialCard.getChildAt(i);
                    if (child.getPaddingTop() != top || child.getPaddingBottom() != bottom) {
                        child.setPadding(child.getPaddingLeft(), top, child.getPaddingRight(), bottom);
                        changed = true;
                    }
                }
            }
            state.spatialApplied = true;
            ancCard.post(() -> {
                if (!active() || !detail.isAttachedToWindow()) return;
                int ancHeight = ancCard.getHeight();
                ViewGroup.LayoutParams lp = spatialCard.getLayoutParams();
                if (ancHeight > 0 && lp != null && lp.height != ancHeight) {
                    lp.height = ancHeight;
                    spatialCard.setLayoutParams(lp);
                    spatialCard.requestLayout();
                    scheduleUpdateHeight(detail);
                }
            });
            return changed;
        }
        if (state == null || !state.spatialSaved || !state.spatialApplied) return false;
        ViewGroup.LayoutParams lp = spatialCard.getLayoutParams();
        if (lp != null) {
            lp.height = state.origSpatialHeight;
            spatialCard.setLayoutParams(lp);
        }
        spatialCard.setPadding(state.origSpatPadL, state.origSpatPadT, state.origSpatPadR, state.origSpatPadB);
        int count = Math.min(spatialCard.getChildCount(), state.origSpatialChildPaddings.size());
        for (int i = 0; i < count; i++) {
            int[] pads = state.origSpatialChildPaddings.get(i);
            spatialCard.getChildAt(i).setPadding(pads[0], pads[1], pads[2], pads[3]);
        }
        state.spatialApplied = false;
        return true;
    }

    private void ensureAncFusedGroup(Panel panel, View detail, ViewGroup card, View ancTitleView) {
        Context context = detail.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        LinearLayout container = panel.sliderContainer.get() instanceof LinearLayout ll ? ll : null;
        if (container == null) {
            container = new LinearLayout(context);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setVisibility(View.GONE);
            LinearLayout.LayoutParams containerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            container.setLayoutParams(containerLp);
            int padH = Math.round(12f * density);
            container.setPadding(padH, Math.round(4f * density), padH, Math.round(10f * density));

            NativeAdaptiveSliderView sliderView = new NativeAdaptiveSliderView(context);
            LinearLayout.LayoutParams sliderLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(28f * density));
            container.addView(sliderView, sliderLp);

            LinearLayout labels = new LinearLayout(context);
            labels.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams labelsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            labelsLp.topMargin = Math.round(4f * density);
            int horizontalPadding = Math.round(2f * density);
            labels.setPadding(horizontalPadding, 0, horizontalPadding, 0);

            TextView ancTitle = ancTitleView instanceof TextView tv ? tv : null;
            Typeface labelTypeface = ancTitle != null && ancTitle.getTypeface() != null
                ? ancTitle.getTypeface()
                : Typeface.create("mipro-regular", Typeface.NORMAL);
            ColorStateList labelColors = ancTitle != null && ancTitle.getTextColors() != null
                ? ancTitle.getTextColors()
                : ColorStateList.valueOf(0x99FFFFFF);
            labels.addView(createAnchorLabel(context, R.string.hook_adaptive_more_noise, Gravity.START, labelColors, labelTypeface));
            labels.addView(createAnchorLabel(context, R.string.hook_adaptive_default, Gravity.CENTER_HORIZONTAL, labelColors, labelTypeface));
            labels.addView(createAnchorLabel(context, R.string.hook_adaptive_less_noise, Gravity.END, labelColors, labelTypeface));
            container.addView(labels, labelsLp);

            sliderView.setOnAnchorHapticListener(() -> performHaptic(sliderView));
            sliderView.setOnSliderChangeListener((value, released) -> onAdaptiveSliderChanged(panel, sliderView, value, released));
            panel.sliderContainer = new WeakReference<>(container);
            panel.slider = new WeakReference<>(sliderView);
            panel.sliderLabels = new WeakReference<>(labels);
        }

        LinearLayout group = panel.ancGroup.get();
        if (group == null) {
            group = new LinearLayout(context);
            group.setOrientation(LinearLayout.VERTICAL);
            group.setBackground(createFusedCardBackground(density));
            panel.ancGroup = new WeakReference<>(group);
        }

        if (card.getParent() == group) {
            if (container.getParent() != group) {
                if (container.getParent() instanceof ViewGroup oldParent) oldParent.removeView(container);
                group.addView(container);
            }
            return;
        }
        if (!(card.getParent() instanceof ViewGroup parent)) return;
        if (!panel.ancFused) {
            panel.originalAncBackground = card.getBackground();
        }
        int cardIdx = parent.indexOfChild(card);
        ViewGroup.LayoutParams outerLp = card.getLayoutParams();
        parent.removeView(card);
        if (container.getParent() instanceof ViewGroup oldParent) oldParent.removeView(container);
        if (group.getParent() instanceof ViewGroup oldGroupParent) oldGroupParent.removeView(group);

        card.setBackground(null);
        card.setClipToOutline(false);
        clearMiBlur(card);
        container.setBackground(null);

        group.addView(card, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        group.addView(container, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(group, Math.max(0, cardIdx), outerLp);
        panel.ancFused = true;
    }

    private static void unwrapAncFusedGroup(Panel panel, ViewGroup card) {
        View sliderContainer = panel.sliderContainer.get();
        if (sliderContainer != null && sliderContainer.getParent() instanceof ViewGroup sliderParent) {
            sliderParent.removeView(sliderContainer);
        }
        LinearLayout group = panel.ancGroup.get();
        if (group != null && card.getParent() == group && group.getParent() instanceof ViewGroup parent) {
            int idx = parent.indexOfChild(group);
            ViewGroup.LayoutParams outerLp = group.getLayoutParams();
            group.removeView(card);
            parent.removeView(group);
            parent.addView(card, Math.max(0, idx), outerLp);
        } else if (group != null && group.getParent() instanceof ViewGroup parent) {
            parent.removeView(group);
        }
        if (panel.ancFused) {
            card.setBackground(panel.originalAncBackground);
            panel.originalAncBackground = null;
            panel.ancFused = false;
        }
    }

    private static TextView createAnchorLabel(Context context, int stringRes, int gravity,
            ColorStateList colors, Typeface typeface) {
        TextView label = new TextView(context);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        label.setLayoutParams(lp);
        label.setGravity(gravity);
        label.setText(HookStrings.get(context, stringRes));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTextColor(colors);
        label.setTypeface(typeface);
        return label;
    }

    private void cancelAdaptiveDispatch(Panel panel) {
        if (panel.adaptiveDispatchRunnable != null) {
            main.removeCallbacks(panel.adaptiveDispatchRunnable);
        }
        panel.adaptiveDispatchScheduled = false;
    }

    private void onAdaptiveSliderChanged(Panel panel, NativeAdaptiveSliderView slider, int value, boolean released) {
        if (!active()) return;
        View detail = panel.detail.get();
        if (detail == null) return;
        panel.startAdaptiveOptimistic(value);
        panel.queuedAdaptive = value;
        long now = SystemClock.elapsedRealtime();
        if (released) {
            cancelAdaptiveDispatch(panel);
            if (value != panel.lastSubmittedAdaptive) {
                flushAdaptive(panel, slider);
            }
            return;
        }
        long elapsed = now - panel.lastAdaptiveSentAt;
        if (elapsed >= ADAPTIVE_THROTTLE_MS) {
            cancelAdaptiveDispatch(panel);
            flushAdaptive(panel, slider);
        } else if (!panel.adaptiveDispatchScheduled) {
            panel.adaptiveDispatchScheduled = true;
            if (panel.adaptiveDispatchRunnable == null) {
                panel.adaptiveDispatchRunnable = () -> {
                    panel.adaptiveDispatchScheduled = false;
                    if (!active()) return;
                    flushAdaptive(panel, slider);
                };
            }
            main.postDelayed(panel.adaptiveDispatchRunnable, ADAPTIVE_THROTTLE_MS - elapsed);
        }
    }

    private void flushAdaptive(Panel panel, NativeAdaptiveSliderView slider) {
        if (!active()) return;
        int value = panel.queuedAdaptive;
        if (value < 0 || value > 100 || value == panel.lastSubmittedAdaptive) return;
        try {
            View detail = panel.detail.get();
            if (detail == null || confirmedMode(detail) != 4 || !fresh(panel.address) ||
                !preferences.getBoolean("panel_adaptive_available", false) ||
                preferences.getBoolean("panel_anc_pending", false)) {
                return;
            }
            panel.lastSubmittedAdaptive = value;
            panel.lastAdaptiveSentAt = SystemClock.elapsedRealtime();
            String target = panel.address;
            Context context = slider.getContext().getApplicationContext();
            pendingCommands.incrementAndGet();
            try {
                commands.execute(() -> {
                    boolean accepted = false;
                    try {
                        if (!fresh(target) || preferences.getInt("panel_anc", 0) != 4 ||
                            !preferences.getBoolean("panel_adaptive_available", false) ||
                            preferences.getBoolean("panel_anc_pending", false)) {
                            return;
                        }
                        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                        if (manager == null || manager.getAdapter() == null) return;
                        Bundle request = new Bundle();
                        request.putString("extra_key", "hyperpods_adaptive");
                        request.putString("extra_value", Integer.toString(value));
                        request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                        Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                        accepted = result != null && result.getInt("extra_command_state", 0) == 1;
                        if (!accepted) DiagnosticLog.w("HyperPods-X", "Native adaptive strength request was not accepted");
                    } catch (RuntimeException error) {
                        DiagnosticLog.w("HyperPods-X", "Native adaptive strength request unavailable", error);
                    } finally {
                        pendingCommands.decrementAndGet();
                        if (!accepted && active()) {
                            main.post(() -> {
                                panel.lastSubmittedAdaptive = -1;
                                panel.clearAdaptiveOptimistic();
                                synchronizePanels();
                            });
                        }
                    }
                });
            } catch (RuntimeException error) {
                pendingCommands.decrementAndGet();
                panel.lastSubmittedAdaptive = -1;
                panel.clearAdaptiveOptimistic();
                synchronizePanels();
                throw error;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native adaptive strength control unavailable", error);
        }
    }

    private void performHaptic(View clicked) {
        if (hapticFeedback != null) {
            try {
                hapticFeedback.invoke(null, clicked);
                return;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        clicked.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
    }

    private void requestAdaptive(Panel panel, View clicked) {
        if (!active()) return;
        try {
            View detail = panel.detail.get();
            long now = SystemClock.elapsedRealtime();
            if (detail == null || confirmedMode(detail) == 0 || !fresh(panel.address) ||
                preferences.getInt("panel_anc", 0) == 4 || preferences.getBoolean("panel_anc_pending", false) ||
                now - panel.lastRequest < 300) return;
            panel.lastRequest = now;
            performHaptic(clicked);
            panel.startOptimistic(4, false);
            refresh(detail);
            scheduleOptimisticCheck();
            String target = panel.address;
            Context context = clicked.getContext().getApplicationContext();
            pendingCommands.incrementAndGet();
            try { commands.execute(() -> {
                boolean accepted = false;
                try {
                    if (!fresh(target) || preferences.getBoolean("panel_anc_pending", false)) return;
                    BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                    if (manager == null || manager.getAdapter() == null) return;
                    Bundle request = new Bundle();
                    request.putString("extra_key", "air_anc");
                    request.putString("extra_value", "04");
                    request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                    Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                    accepted = result != null && result.getInt("extra_command_state", 0) == 1;
                    if (!accepted) DiagnosticLog.w("HyperPods-X", "Native adaptive request was not accepted");
                } catch (RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native adaptive request unavailable", error);
                } finally {
                    pendingCommands.decrementAndGet();
                    if (!accepted && active()) {
                        main.post(() -> {
                            panel.clearOptimistic();
                            synchronizePanels();
                        });
                    }
                }
            }); } catch (RuntimeException error) {
                pendingCommands.decrementAndGet();
                panel.clearOptimistic();
                synchronizePanels();
                throw error;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native adaptive control unavailable", error);
        }
    }

    private static int index(int mode) {
        return switch (mode) { case 1 -> 2; case 2 -> 1; case 3 -> 0; default -> 3; };
    }

    private static int aacpFromNative(int nativeMode) {
        return switch (nativeMode) { case 0 -> 2; case 1 -> 3; case 2 -> 1; case 3 -> 4; default -> 0; };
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
            DiagnosticLog.w("HyperPods-X", "Existing headset panel refresh unavailable; reopen the card", error);
        }
    }

    private void refreshTree(View view) throws ReflectiveOperationException {
        if (!active()) return;
        if (detailType.isInstance(view)) {
            refresh(view);
            Object info = deviceInfo.invoke(view);
            boolean bound = info != null && cardTarget(view.getContext(), (String) address.get(info));
            boolean applied = false;
            if (bound) {
                try { applied = applyCardArtwork(view); }
                catch (PackageManager.NameNotFoundException error) {
                    DiagnosticLog.w("HyperPods-X", "Native headset card artwork unavailable", error);
                }
            }
            if (bound && !applied) {
                int id = view.getResources().getIdentifier("device_item", "id", view.getContext().getPackageName());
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
            DiagnosticLog.w("HyperPods-X", "Existing headset panel refresh unavailable", error);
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
                cancelAdaptiveDispatch(panel);
                NativeAdaptiveSliderView sliderView = panel.slider.get();
                if (sliderView != null) {
                    sliderView.setOnSliderChangeListener(null);
                    sliderView.setOnAnchorHapticListener(null);
                }
                unwrapAncFusedGroup(panel, card);
                panel.ancGroup.clear();
                panel.sliderContainer.clear();
                panel.slider.clear();
                panel.sliderLabels.clear();
                View adaptive = panel.adaptive.get();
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
        synchronized (spatialOrders) {
            for (Map.Entry<ViewGroup, List<WeakReference<View>>> entry : spatialOrders.entrySet()) {
                arrangeChildren(entry.getKey(), entry.getValue(), new int[] {0, 1, 2});
            }
            spatialOrders.clear();
        }
        List<View> reordered;
        synchronized (reorderedDetails) {
            reordered = new ArrayList<>(reorderedDetails.keySet());
        }
        for (View detail : reordered) {
            arrangeSpatialSectionOrder(detail, false);
        }
        reorderedDetails.clear();
        List<View> compacted;
        synchronized (compactDetails) {
            compacted = new ArrayList<>(compactDetails.keySet());
        }
        for (View detail : compacted) {
            applyCompactPanelChrome(detail, false);
            applyCompactVolume(detail, null, false);
            applyQuickActionRow(detail, null, false);
            int cardId = detail.getResources().getIdentifier("anc_select_card", "id", detail.getContext().getPackageName());
            View ancView = cardId == 0 ? null : detail.findViewById(cardId);
            if (ancView instanceof ViewGroup ancCard) {
                matchSpatialHeightToAnc(detail, ancCard, false);
            }
        }
        compactDetails.clear();
    }
}
