package com.hyper.podsrx.hook;

import android.app.Application;
import android.bluetooth.BluetoothDevice;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

/** Keeps the native spatial button on the same per-device renderer as the app. */
final class NativeSpatialControlAdapter {
    private static final Uri REPOSITORY = Uri.parse("content://com.android.bluetooth.ble.app.headsetdata.provider/airpodsRepository");
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Object profile;
    private int lastState = -2;
    private volatile int pendingTarget = -1;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private volatile boolean closed;
    private final AtomicInteger commands = new AtomicInteger();

    private NativeSpatialControlAdapter(SharedPreferences preferences) { this.preferences = preferences; }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        NativeSpatialControlAdapter adapter = new NativeSpatialControlAdapter(preferences);
        ReloadLifecycle.add(adapter::close);
        ReloadLifecycle.rejectWhile(() -> {
            synchronized (adapter) { return adapter.commands.get() != 0; }
        });
        Class<?> type = Class.forName("com.miui.headset.runtime.ProfileContext", false, loader);
        Method write = type.getDeclaredMethod("setAudioEffectState", BluetoothDevice.class, String.class, int.class);
        Method read = type.getDeclaredMethod("getAudioSpatialEffectState", BluetoothDevice.class);
        Method active = type.getMethod("getActiveDevice");
        Method callback = type.getMethod("getAudioEffectListener");
        Method invoke = callback.getReturnType().getMethod("invoke", Object.class);
        Method application = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication");
        Field singleton = type.getField("INSTANCE");
        module.hook(read).intercept(chain -> {
            BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
            boolean matched;
            boolean shouldPull = false;
            synchronized (adapter) {
                matched = adapter.matches(device);
                if (matched) {
                    adapter.profile = chain.getThisObject();
                    if (adapter.pendingTarget >= 0) return adapter.pendingTarget;
                    shouldPull = preferences instanceof HubReader && Looper.myLooper() != Looper.getMainLooper();
                }
            }
            if (!matched) return chain.proceed();
            if (shouldPull) ((HubReader) preferences).pull();
            synchronized (adapter) {
                if (adapter.matches(device)) {
                    adapter.profile = chain.getThisObject();
                    return adapter.state();
                }
            }
            return chain.proceed();
        });
        module.hook(write).intercept(chain -> {
            BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
            boolean matched;
            synchronized (adapter) {
                matched = adapter.matches(device);
                if (matched) {
                    adapter.profile = chain.getThisObject();
                    if (!ReloadLifecycle.canStartOperation()) {
                        adapter.postRefresh(active, callback, invoke, true);
                        return null;
                    }
                    adapter.commands.incrementAndGet();
                }
            }
            if (!matched) return chain.proceed();
            try {
            int value = (int) chain.getArg(2);
            if (value < 0 || value > 2 || adapter.state() < 0 || preferences.getBoolean("panel_spatial_pending", false)) {
                adapter.postRefresh(active, callback, invoke, true);
                return null;
            }
            try {
                Application context = (Application) application.invoke(null);
                if (context == null) {
                    adapter.postRefresh(active, callback, invoke, true);
                    return null;
                }
                synchronized (adapter) { adapter.pendingTarget = value; }
                Bundle request = new Bundle();
                request.putParcelable(BluetoothDevice.EXTRA_DEVICE, device);
                request.putString("extra_key", "hyperpods_spatial");
                request.putString("extra_value", value == 2 ? "02" : value == 1 ? "01" : "00");
                Bundle answer = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                if (answer != null && answer.getInt("extra_command_state", 0) == 1) {
                    if (preferences instanceof HubReader reader) reader.pull();
                    synchronized (adapter) { adapter.pendingTarget = -1; }
                    adapter.postRefresh(active, callback, invoke, false);
                } else {
                    synchronized (adapter) { adapter.pendingTarget = -1; }
                    adapter.postRefresh(active, callback, invoke, true);
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native spatial command unavailable", error);
                synchronized (adapter) { adapter.pendingTarget = -1; }
                adapter.postRefresh(active, callback, invoke, true);
            }
            return null;
            } finally {
                synchronized (adapter) { adapter.pendingTarget = -1; }
                adapter.commands.decrementAndGet();
            }
        });
        adapter.listener = (prefs, key) -> {
            if (!adapter.active()) return;
            if (key == null || key.startsWith("panel_spatial_") || "native_connected".equals(key) ||
                "panel_readback_until".equals(key) || "panel_audio_route".equals(key) ||
                "panel_model".equals(key) || "address".equals(key) || "enabled".equals(key)) {
                boolean force = "panel_spatial_pending".equals(key);
                adapter.postRefresh(active, callback, invoke, force);
            }
        };
        preferences.registerOnSharedPreferenceChangeListener(adapter.listener);
        // ProfileContext is a host-owned Kotlin singleton. An already visible card
        // will not replay its read/write calls after hot reload, so reacquire the
        // live host instance and publish the acknowledged state to its listener.
        // Post until Application initialization has finished on a cold load.
        adapter.main.post(() -> {
            if (!adapter.active()) return;
            try {
                adapter.profile = singleton.get(null);
                adapter.refresh(active, callback, invoke, true);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Existing native spatial profile unavailable", error);
            }
        });
    }

    private synchronized void postRefresh(Method active, Method callback, Method invoke, boolean force) {
        if (active()) main.post(() -> refresh(active, callback, invoke, force));
    }

    private void refresh(Method active, Method callback, Method invoke, boolean force) {
        if (!active()) return;
        Object current;
        synchronized (this) {
            if (commands.get() != 0 || pendingTarget >= 0 || preferences.getBoolean("panel_spatial_pending", false)) return;
            current = profile;
        }
        if (current == null) return;
        try {
            if (!matches((BluetoothDevice) active.invoke(current))) return;
            int state = state();
            if (!force && state == lastState) return;
            Object listener = callback.invoke(current);
            if (listener != null) {
                invoke.invoke(listener, Integer.valueOf(state));
                lastState = state;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native spatial state unavailable", error);
        }
    }

    private boolean matches(BluetoothDevice device) {
        if (!active() || device == null) return false;
        return NativeControlWire.isPresentationTarget(
            device.getAddress(),
            preferences.getString("address", ""),
            preferences.getString("panel_model", ""),
            preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false),
            preferences.getBoolean("panel_audio_route", false),
            preferences.getLong("panel_readback_until", 0),
            preferences.getLong("panel_heartbeat", -1),
            SystemClock.elapsedRealtime());
    }

    private int state() {
        if (!preferences.getBoolean("panel_spatial_available", false)) return -1;
        int pending = pendingTarget;
        if (pending >= 0 && pending <= 2) return pending;
        return preferences.getInt("panel_spatial_mode",
            preferences.getBoolean("panel_spatial_enabled", false) ? 1 : 0);
    }

    private boolean active() { return !closed && ReloadLifecycle.isActive(); }

    private synchronized void close() {
        if (commands.get() != 0) throw new IllegalStateException("Native spatial request is still running");
        closed = true;
        pendingTarget = -1;
        if (listener != null) preferences.unregisterOnSharedPreferenceChangeListener(listener);
        listener = null;
        main.removeCallbacksAndMessages(null);
        profile = null;
    }
}
