package com.hyper.podsrx.hook;

import android.app.Application;
import android.bluetooth.BluetoothDevice;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps the native spatial button on the same per-device renderer as the app. */
final class NativeSpatialControlAdapter {
    private final HubReader preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "HyperPods-native-spatial");
        thread.setDaemon(true);
        return thread;
    });
    private volatile Object profile;
    private int lastState = -2;
    private volatile Request pending;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private volatile boolean closed;

    private record Request(NativePanelCommand command, int mode) {}

    private NativeSpatialControlAdapter(HubReader preferences) { this.preferences = preferences; }

    static NativeSpatialControlAdapter install(XposedModule module, ClassLoader loader, HubReader preferences) throws Exception {
        NativeSpatialControlAdapter adapter = new NativeSpatialControlAdapter(preferences);
        ReloadLifecycle.add(adapter::close);
        ReloadLifecycle.rejectWhile(() -> {
            synchronized (adapter) { return adapter.pending != null; }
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
            if (!adapter.matches(device)) return chain.proceed();
            adapter.profile = chain.getThisObject();
            if (adapter.previewMode(device.getAddress()) < 0 && Looper.myLooper() != Looper.getMainLooper()) {
                preferences.pull();
                if (!adapter.matches(device)) return chain.proceed();
            }
            return adapter.state(device.getAddress());
        });
        module.hook(write).intercept(chain -> {
            BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
            if (!adapter.matches(device)) return chain.proceed();
            int value = (int) chain.getArg(2);
            Request request;
            synchronized (adapter) {
                adapter.profile = chain.getThisObject();
                if (!ReloadLifecycle.canStartOperation() || value < 0 || value > 2 ||
                        adapter.pending != null || !preferences.getBoolean("panel_spatial_available", false) ||
                        preferences.getBoolean("panel_spatial_pending", false)) {
                    adapter.postRefresh(active, callback, invoke, true);
                    return null;
                }
                request = new Request(new NativePanelCommand(preferences.state()), value);
                if (!request.command().address().equalsIgnoreCase(device.getAddress())) return null;
                adapter.pending = request;
            }
            adapter.postRefresh(active, callback, invoke, false);
            try {
                adapter.worker.execute(() -> {
                    boolean accepted = false;
                    try {
                        Application context = (Application) application.invoke(null);
                        if (context != null) {
                            accepted = request.command().send(context, preferences, device, "hyperpods_spatial", value, value == 2);
                        }
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    } catch (ReflectiveOperationException | RuntimeException error) {
                        DiagnosticLog.w("HyperPods-X", "Native spatial command unavailable", error);
                    } finally {
                        adapter.complete(request, active, callback, invoke, accepted);
                    }
                });
            } catch (RuntimeException error) {
                adapter.complete(request, active, callback, invoke, false);
                DiagnosticLog.w("HyperPods-X", "Could not schedule native spatial command", error);
            }
            return null;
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
        return adapter;
    }

    private void complete(Request request, Method active, Method callback, Method invoke, boolean accepted) {
        main.post(() -> {
            synchronized (this) {
                if (pending != request) return;
                pending = null;
            }
            refresh(active, callback, invoke, !accepted);
            preferences.changed();
        });
    }

    private synchronized void postRefresh(Method active, Method callback, Method invoke, boolean force) {
        if (active()) main.post(() -> refresh(active, callback, invoke, force));
    }

    private void refresh(Method active, Method callback, Method invoke, boolean force) {
        if (!active()) return;
        Object current = profile;
        if (current == null) return;
        try {
            BluetoothDevice device = (BluetoothDevice) active.invoke(current);
            if (!matches(device)) return;
            int state = state(device.getAddress());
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

    int previewMode(String address) {
        Request request = pending;
        return request != null && request.command().address().equalsIgnoreCase(address)
            && request.command().matches(preferences.state()) ? request.mode() : -1;
    }

    private int state(String address) {
        int preview = previewMode(address);
        if (preview >= 0) return preview;
        if (!preferences.getBoolean("panel_spatial_available", false)) return -1;
        return preferences.getInt("panel_spatial_mode",
            preferences.getBoolean("panel_spatial_enabled", false) ? 1 : 0);
    }

    private boolean active() { return !closed && ReloadLifecycle.isActive(); }

    private synchronized void close() {
        if (pending != null) throw new IllegalStateException("Native spatial request is still running");
        closed = true;
        worker.shutdownNow();
        if (listener != null) preferences.unregisterOnSharedPreferenceChangeListener(listener);
        listener = null;
        main.removeCallbacksAndMessages(null);
        profile = null;
    }
}
