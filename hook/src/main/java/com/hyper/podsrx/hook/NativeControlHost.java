package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.libxposed.api.XposedModule;
import java.util.Locale;
import java.lang.reflect.Method;

/** Projects the app-owned session into HyperOS's existing headset interfaces. */
final class NativeControlHost {
    private static final String AUTHORITY = "com.android.bluetooth.ble.app.headsetdata.provider";
    private static final Uri STATE = Uri.parse("content://" + AUTHORITY + "/airpodsstate");
    // This is a presentation template only. Never write it to AirpodsModel: doing
    // so would let AirCoreManager open another AACP socket and race the app.
    private static final String TEMPLATE = "1B20";
    private final Context context;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String lastTargetDiagnostic;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private final Runnable notify = this::notifyState;

    private NativeControlHost(Context context, SharedPreferences preferences) {
        this.context = context;
        this.preferences = preferences;
    }

    static void install(XposedModule module, Context context, SharedPreferences preferences) throws Exception {
        NativeControlHost host = new NativeControlHost(context, preferences);
        ReloadLifecycle.add(host::close);
        ClassLoader loader = context.getClassLoader();
        Class<?> state = Class.forName("com.android.bluetooth.ble.app.offlinefind.OfflineFindProvider", false, loader);
        Class<?> provider = Class.forName("com.android.bluetooth.ble.app.headset.miuibluetoothprovider.MiuiBluetoothContentProvider", false, loader);
        Method identity = state.getDeclaredMethod("isAppleHeadset", String.class, Context.class);
        Method stateRead = state.getDeclaredMethod("getAirPodsState", String.class, Context.class);
        Method providerCall = provider.getDeclaredMethod("call", String.class, String.class, Bundle.class);
        module.hook(identity).intercept(chain ->
            host.cardMatches((String) chain.getArg(0)) ? true : chain.proceed());
        module.hook(stateRead).intercept(chain ->
            host.cardMatches((String) chain.getArg(0)) ? host.state() : chain.proceed());
        module.hook(providerCall).intercept(chain -> {
            if ("getAirpodsState".equals(chain.getArg(0))) {
                Object original = chain.proceed();
                if (!(original instanceof Bundle result) || !host.cardMatches((String) chain.getArg(1))) return original;
                String[] values = host.state();
                result.putString("modelName", TEMPLATE);
                result.putString("connectState", "2");
                String[] keys = {"isLeftWearing", "leftBattery", "isRightWearing", "rightBattery", "boxBattery",
                    "isLeftCharging", "isRightCharging", "isBoxCharging"};
                for (int i = 0; i < keys.length; i++) result.putString(keys[i], values[i]);
                return result;
            }
            if (!"airpodsRepository".equals(chain.getArg(0))) return chain.proceed();
            Bundle request = (Bundle) chain.getArg(2);
            if (request == null) return chain.proceed();
            BluetoothDevice device;
            try { device = request.getParcelable(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class); }
            catch (RuntimeException malformed) { return chain.proceed(); }
            if (device == null || !host.cardMatches(device.getAddress())) return chain.proceed();
            // Probe through the original read path, preserving BOTH its provider
            // permission and repository package/signature policy. Never execute
            // the original native send_command for this app-owned session.
            Object authorized = chain.proceed(new Object[] {"airpodsRepository", "get_state", new Bundle(request)});
            if (!(authorized instanceof Bundle)) return authorized;
            Bundle answer = host.repository((String) chain.getArg(1), request, device.getAddress());
            return answer != null ? answer : chain.proceed();
        });
        host.register();
        DiagnosticLog.i("HyperPods-X", "Native fusion headset control bridge ready");
    }

    private void close() {
        if (listener != null) { preferences.unregisterOnSharedPreferenceChangeListener(listener); listener = null; }
        main.removeCallbacksAndMessages(null);
    }

    /** [preferences] is the hub's view; it reports every hub change with a null key. */
    private void register() {
        listener = (prefs, key) -> {
            if (key == null || key.startsWith("panel_") || key.startsWith("native_") || "address".equals(key)) scheduleNotify();
        };
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    static boolean isSystemAudioConnected(Context context, String address) {
        if (context == null || address == null || address.isEmpty()) return false;
        try {
            AudioManager audio = context.getSystemService(AudioManager.class);
            if (audio == null) return false;
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int type = device.getType();
                if ((type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                     type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER) &&
                    address.equalsIgnoreCase(device.getAddress())) {
                    return true;
                }
            }
            AudioDeviceInfo comm = audio.getCommunicationDevice();
            return comm != null && (comm.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                comm.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET) &&
                address.equalsIgnoreCase(comm.getAddress());
        } catch (RuntimeException error) {
            return false;
        }
    }

    private boolean livePresentation(String address) {
        return ReloadLifecycle.isActive() && NativeControlWire.isPresentationTarget(address,
            preferences.getString("address", ""), preferences.getString("panel_model", ""),
            preferences.getBoolean("enabled", false), preferences.getBoolean("native_connected", false),
            preferences.getBoolean("panel_audio_route", false), preferences.getLong("panel_readback_until", 0),
            preferences.getLong("panel_heartbeat", -1), SystemClock.elapsedRealtime());
    }

    private boolean cardMatches(String address) {
        if (!ReloadLifecycle.isActive()) return false;
        String bound = preferences.getString("address", "");
        String model = preferences.getString("panel_model", "");
        boolean enabled = preferences.getBoolean("enabled", false);
        boolean audio = isSystemAudioConnected(context, address);
        boolean live = livePresentation(address);
        boolean matches = live || NativeControlWire.isCardTarget(address, bound, model, enabled, audio);
        String state = "matched=" + matches + " targetPresent=" + (address != null)
            + " boundMatches=" + (address != null && address.equalsIgnoreCase(bound))
            + " model=" + model + " enabled=" + enabled + " audio=" + audio + " live=" + live
            + " connected=" + preferences.getBoolean("native_connected", false)
            + " heartbeatFresh=" + (SystemClock.elapsedRealtime() - preferences.getLong("panel_heartbeat", -1) <= 30000);
        if (!state.equals(lastTargetDiagnostic)) {
            lastTargetDiagnostic = state;
            DiagnosticLog.i("HyperPods-X", "Native fusion target: " + state);
        }
        return matches;
    }

    private String[] state() {
        int charging = preferences.getInt("native_charging", 0);
        return new String[] {
            Boolean.toString(preferences.getInt("panel_left_wearing", -1) == 1), battery("left"),
            Boolean.toString(preferences.getInt("panel_right_wearing", -1) == 1), battery("right"), battery("box"),
            Boolean.toString((charging & 1) != 0), Boolean.toString((charging & 2) != 0),
            Boolean.toString((charging & 4) != 0), TEMPLATE, "true"
        };
    }

    private String battery(String component) {
        int value = preferences.getInt("native_" + component, -1);
        return value >= 0 && value <= 100 ? Integer.toString(value) : "-";
    }

    private Bundle repository(String action, Bundle request, String targetAddress) {
        String key = request.getString("extra_key", "");
        Bundle result = new Bundle(request);
        if ("check_feature_support".equals(action)) {
            // In particular ConnectL2cap remains disabled for this app-owned device.
            result.putBoolean("extra_feature_support", "NoiseControl".equals(key) &&
                livePresentation(targetAddress) && preferences.getBoolean("panel_anc_available", false));
            return result;
        }
        if ("get_state".equals(action)) {
            String value = read(key);
            if (value == null) return null;
            result.putString("extra_value", value);
            return result;
        }
        if ("send_command".equals(action) && "air_anc".equals(key)) {
            int value;
            try { value = Integer.parseInt(request.getString("extra_value", ""), 16); }
            catch (NumberFormatException error) { value = 0; }
            boolean accepted = value >= 1 && value <= 4 && preferences.getBoolean("panel_anc_available", false) &&
                !preferences.getBoolean("panel_anc_pending", false) && send("anc", value);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        if ("send_command".equals(action) && "hyperpods_spatial".equals(key)) {
            String value = request.getString("extra_value", "");
            int mode = "02".equals(value) ? 2 : "01".equals(value) ? 1 : "00".equals(value) ? 0 : -1;
            boolean accepted = mode >= 0 &&
                preferences.getBoolean("panel_spatial_available", false) &&
                !preferences.getBoolean("panel_spatial_pending", false) && send("spatial", mode);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        if ("send_command".equals(action) && "hyperpods_adaptive".equals(key)) {
            int value;
            try { value = Integer.parseInt(request.getString("extra_value", "")); }
            catch (NumberFormatException error) { value = -1; }
            boolean accepted = value >= 0 && value <= 100 &&
                preferences.getInt("panel_anc", 0) == 4 &&
                preferences.getBoolean("panel_adaptive_available", false) &&
                !preferences.getBoolean("panel_anc_pending", false) &&
                send("adaptive", value);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        if ("send_command".equals(action) && "hyperpods_conversation".equals(key)) {
            int value = parseToggleValue(request.getString("extra_value", ""));
            boolean accepted = value != 0 &&
                preferences.getBoolean("panel_conversation_available", false) &&
                !preferences.getBoolean("panel_conversation_pending", false) &&
                send("conversation", value);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        if ("send_command".equals(action) && "hyperpods_personalized".equals(key)) {
            int value = parseToggleValue(request.getString("extra_value", ""));
            boolean accepted = value != 0 &&
                preferences.getBoolean("panel_personalized_available", false) &&
                !preferences.getBoolean("panel_personalized_pending", false) &&
                send("personalized", value);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        // Never persist a client-side guess of an acknowledged headset setting.
        if ("set_state".equals(action)) return result;
        // A command that this bridge cannot handle must never fall through to
        // the native repository and create a competing headset connection.
        if ("send_command".equals(action)) {
            result.putInt("extra_command_state", 0);
            return result;
        }
        return null;
    }

    private String read(String key) {
        if ("type".equals(key)) return TEMPLATE;
        if ("hyperpods_spatial".equals(key)) {
            int mode = preferences.getInt("panel_spatial_mode",
                preferences.getBoolean("panel_spatial_enabled", false) ? 1 : 0);
            return mode == 2 ? "02" : mode == 1 ? "01" : "00";
        }
        if ("air_anc".equals(key)) {
            int value = preferences.getInt("panel_anc", 0);
            return value >= 1 && value <= 4 ? String.format(Locale.ROOT, "%02X", value) : "";
        }
        if ("hyperpods_adaptive".equals(key)) {
            int value = preferences.getInt("panel_adaptive", -1);
            return value >= 0 && value <= 100 ? Integer.toString(value) : "";
        }
        if ("air_wear_state_format".equals(key)) {
            int count = preferences.getInt("panel_wear_count", -1);
            return count == 2 ? "02" : count == 1 ? "01" : count == 0 ? "00" : "";
        }
        String preference = switch (key) {
            case "air_ear_detection" -> "panel_ear_detection";
            case "air_one_bud_anc_mode" -> "panel_one_bud_anc";
            case "air_off_option_listening_mode" -> "panel_off_mode";
            case "hyperpods_conversation" -> "panel_conversation";
            case "hyperpods_personalized" -> "panel_personalized";
            default -> null;
        };
        if (preference != null) {
            int value = preferences.getInt(preference, 0);
            return value == 1 || value == 2 ? String.format(Locale.ROOT, "%02X", value) : "";
        }
        return null;
    }

    private boolean send(String command, int value) {
        HubHost hub = HubHost.current();
        String registeredAddress = preferences.getString("address", "");
        if (hub == null || !hub.isHostOwned() || !livePresentation(registeredAddress)) {
            return false;
        }
        // Fixed spatial rendering uses the system audio route during a bounded AACP readback.
        boolean fixedSpatial = "spatial".equals(command) && value < 2;
        if (!fixedSpatial && !preferences.getBoolean("native_connected", false)) return false;
        if ("anc".equals(command)) {
            if (preferences.getLong("panel_readback_until", 0) != 0) return false;
            boolean accepted = hub.submitPanelControl(registeredAddress, 0x0d, value);
            if (accepted) DiagnosticLog.i("HyperPods-X", "Submitted native panel anc request to host: " + value);
            return accepted;
        }
        if ("adaptive".equals(command)) {
            if (preferences.getLong("panel_readback_until", 0) != 0) return false;
            boolean accepted = hub.submitPanelControl(registeredAddress, 0x2e, value);
            if (accepted) DiagnosticLog.i("HyperPods-X", "Submitted native panel adaptive request to host: " + value);
            return accepted;
        }
        if ("conversation".equals(command)) {
            if (preferences.getLong("panel_readback_until", 0) != 0) return false;
            boolean accepted = hub.submitPanelControl(registeredAddress, 0x28, value);
            if (accepted) DiagnosticLog.i("HyperPods-X", "Submitted native panel conversation request to host: " + value);
            return accepted;
        }
        if ("personalized".equals(command)) {
            if (preferences.getLong("panel_readback_until", 0) != 0) return false;
            boolean accepted = hub.submitPanelControl(registeredAddress, 0x26, value);
            if (accepted) DiagnosticLog.i("HyperPods-X", "Submitted native panel personalized request to host: " + value);
            return accepted;
        }
        if ("spatial".equals(command)) {
            boolean accepted = hub.submitPanelSpatialMode(registeredAddress, value);
            if (accepted) DiagnosticLog.i("HyperPods-X", "Submitted native panel spatial request to host: " + value);
            return accepted;
        }
        return false;
    }

    private static int parseToggleValue(String value) {
        if ("01".equals(value) || "1".equals(value)) return 1;
        if ("02".equals(value) || "2".equals(value)) return 2;
        return 0;
    }

    private void scheduleNotify() {
        if (!ReloadLifecycle.isActive()) return;
        main.removeCallbacks(notify);
        main.postDelayed(notify, 100);
    }

    private void notifyState() {
        if (!ReloadLifecycle.isActive()) return;
        try {
            context.getContentResolver().notifyChange(STATE, null, false);
            String address = preferences.getString("address", "");
            if (!cardMatches(address)) return;
            for (String key : new String[] {"air_anc", "air_wear_state_format"}) {
                String value = read(key);
                if (value == null || value.isEmpty()) continue;
                // The platform repository observer consumes the first parameter as
                // its state key, so it must precede the address parameter.
                Uri uri = new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath("airpodsRepository")
                    .appendQueryParameter(key, value).appendQueryParameter("address", address).build();
                context.getContentResolver().notifyChange(uri, null, false);
            }
        } catch (RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native headset state notification failed", error);
        }
    }
}
