package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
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
    private final Map<ViewGroup, Panel> panels = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ViewGroup, List<WeakReference<View>>> spatialOrders = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<View, Boolean> reorderedDetails = Collections.synchronizedMap(new WeakHashMap<>());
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

    private static final class Panel {
        final WeakReference<View> detail;
        final WeakReference<View> adaptive;
        final List<WeakReference<View>> nativeOrder = new ArrayList<>();
        String address;
        long lastRequest;
        int lastMode;
        int optimisticMode;
        long optimisticUntil;
        boolean sawPending;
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
                if (adapter.cardTarget(detail.getContext(), target)) adapter.applyCardArtwork(detail);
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
                "panel_anc_available".equals(key) || "native_connected".equals(key) ||
                "panel_readback_until".equals(key) || "panel_audio_route".equals(key) ||
                "panel_model".equals(key) || "address".equals(key) || key.startsWith("panel_spatial_")) {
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
        if (!(ancTitle.getParent() instanceof ViewGroup parent) || ancCard.getParent() != parent ||
                spatialTitle.getParent() != parent || spatialCard.getParent() != parent) {
            return;
        }
        int spatialTitleIdx = parent.indexOfChild(spatialTitle);
        int spatialCardIdx = parent.indexOfChild(spatialCard);
        int ancTitleIdx = parent.indexOfChild(ancTitle);
        int ancCardIdx = parent.indexOfChild(ancCard);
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
                int targetIndex = parent.indexOfChild(ancCard) + 1;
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
        if (cardTarget(context, detailTarget) && !preferences.getBoolean("panel_spatial_pending", false)) {
            applyThreeStateSpatial(detail, currentSpatialState(detailTarget));
        }
        String pkg = context.getPackageName();
        int cardId = detail.getResources().getIdentifier("anc_select_card", "id", pkg);
        int titleId = detail.getResources().getIdentifier("anc_card_text", "id", pkg);
        if (cardId == 0 || titleId == 0) return;
        View view = detail.findViewById(cardId);
        View title = detail.findViewById(titleId);
        if (!(view instanceof ViewGroup card) || !cardType.isInstance(card) || title == null) return;
        int mode = confirmedMode(detail);
        Panel panel = panels.get(card);
        if (mode == 0) {
            if (panel != null) {
                panel.clearOptimistic();
                panel.arrange(card, false);
                panel.lastMode = 0;
                if (panel.adaptive.get() != null) panel.adaptive.get().setVisibility(View.GONE);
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
        boolean pending = preferences.getBoolean("panel_anc_pending", false);
        int displayMode = panel.resolveDisplayMode(mode, pending, SystemClock.elapsedRealtime());
        boolean enabled = preferences.getBoolean("native_connected", false) &&
            preferences.getLong("panel_readback_until", 0) == 0;
        for (int i = 0; i < card.getChildCount(); i++) {
            View item = card.getChildAt(i);
            if (item.isEnabled() != enabled) item.setEnabled(enabled);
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
            main.post(() -> {
                if (!active() || !detail.isAttachedToWindow()) return;
                try { updateHeight.invoke(detail); }
                catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native adaptive panel height unavailable", error);
                }
            });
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
    }
}
