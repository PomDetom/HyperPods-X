package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.function.Predicate;

/**
 * Suppresses MIUI/HyperOS AirCoreManager from opening its own L2CAP PSM 0x1001 socket for a
 * managed headset, and best-effort releases any pre-existing ROM socket before Hub connects.
 */
final class AirCoreGuard {
    private static final String TAG = "HyperPods-X";
    private static final String HEADSET_SERVICE = "com.android.bluetooth.ble.app.headset.BluetoothHeadsetService";
    private static volatile WeakReference<Object> headsetService = new WeakReference<>(null);

    private AirCoreGuard() {}

    static void install(HyperPodsModule module, ClassLoader loader, Predicate<BluetoothDevice> shouldSuppress) throws Exception {
        Class<?> storage = Class.forName("com.xiaomi.bluetooth.modules.airlibrary.db.AirLocalStorage", false, loader);
        Method support = storage.getDeclaredMethod("isFeatureSupport", Context.class, BluetoothDevice.class, String.class);
        module.hook(support).intercept(chain -> {
            if (!ReloadLifecycle.isActive() || !"ConnectL2cap".equals(chain.getArg(2))) return chain.proceed();
            try {
                BluetoothDevice device = (BluetoothDevice) chain.getArg(1);
                if (device != null && shouldSuppress.test(device)) {
                    DiagnosticLog.i(TAG, "Kept the ROM's AACP channel off the managed headset");
                    return false;
                }
            } catch (Throwable error) {
                DiagnosticLog.w(TAG, "ROM AACP channel guard skipped", error);
            }
            return chain.proceed();
        });

        try {
            Class<?> service = Class.forName(HEADSET_SERVICE, false, loader);
            Method onCreate = service.getDeclaredMethod("onCreate");
            module.hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                if (ReloadLifecycle.isActive()) headsetService = new WeakReference<>(chain.getThisObject());
                return result;
            });
            try {
                Field instanceField = service.getDeclaredField("mBluetoothHeadsetService");
                instanceField.setAccessible(true);
                Object existing = instanceField.get(null);
                if (existing != null) headsetService = new WeakReference<>(existing);
            } catch (ReflectiveOperationException ignored) {}
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "BluetoothHeadsetService tracking unavailable", error);
        }
    }

    /** Releases any ROM AirCoreManager L2CAP channel for [device] before Hub connects. */
    static void releaseRomSession(BluetoothDevice device) {
        if (device == null) return;
        Object service = headsetService.get();
        if (service == null) return;
        try {
            Object airCore = findAirCoreManager(service);
            if (airCore == null) return;
            for (String methodName : new String[] {"k", "t"}) {
                try {
                    Method disconnect = airCore.getClass().getDeclaredMethod(methodName, BluetoothDevice.class);
                    disconnect.setAccessible(true);
                    disconnect.invoke(airCore, device);
                    DiagnosticLog.i(TAG, "Released any existing ROM AirCoreManager channel via " + methodName);
                    return;
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "ROM AirCoreManager release skipped", error);
        }
    }

    private static Object findAirCoreManager(Object service) throws IllegalAccessException {
        try {
            Method getter = service.getClass().getDeclaredMethod("m1");
            getter.setAccessible(true);
            Object candidate = getter.invoke(service);
            if (isAirCoreManager(candidate)) return candidate;
        } catch (ReflectiveOperationException ignored) {}

        for (Field field : service.getClass().getDeclaredFields()) {
            Class<?> type = field.getType();
            if (type.isPrimitive() || type.getName().startsWith("android.") || type.getName().startsWith("java.")) continue;
            field.setAccessible(true);
            Object candidate = field.get(service);
            if (isAirCoreManager(candidate)) return candidate;
        }
        return null;
    }

    private static boolean isAirCoreManager(Object candidate) {
        if (candidate == null) return false;
        try {
            candidate.getClass().getDeclaredMethod("t", BluetoothDevice.class);
            candidate.getClass().getDeclaredMethod("b");
            return true;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }
}
