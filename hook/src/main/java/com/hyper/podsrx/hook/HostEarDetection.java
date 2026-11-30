package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import com.hyper.podsrx.protocol.EarPlaybackAction;
import com.hyper.podsrx.protocol.EarPlaybackPolicy;
import com.hyper.podsrx.protocol.Event;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Host-owned automatic in-ear playback controller running inside {@code com.xiaomi.bluetooth}.
 * Serializes wearing reports, audio route changes, and preference updates on the main looper.
 */
final class HostEarDetection {
    private static final String TAG = "HyperPods-X";
    private static final long PAUSE_POLL_MS = 200L;
    private static final int PLAYER_STATE_UNKNOWN = -1;
    private static final Method PLAYER_IS_ACTIVE_METHOD = resolvePlaybackMethod("isActive");
    private static final Method PLAYER_STATE_METHOD = resolvePlaybackMethod("getPlayerState");

    interface Listener {
        void onEarStatusChanged(int status);
    }

    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private final boolean canInspectPlaybackConfigs;
    private final AudioAttributes attributes = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build();
    private final EarPlaybackPolicy policy = new EarPlaybackPolicy();

    private boolean hostOwned;
    private boolean earAutomation;
    private boolean connected;
    private String address = "";
    private Event.Wearing latest;
    private int lastStatus = HubBundles.EAR_STATUS_WAITING_CONNECTION;
    private volatile boolean closed;
    private boolean playbackRegistered;
    private boolean devicesRegistered;
    private boolean routeErrorReported;

    private final Runnable check = this::checkPlayback;
    private final AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            checkPlayback(configs);
        }
    };
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            checkPlayback();
        }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            checkPlayback();
        }
    };

    HostEarDetection(Context context, Listener listener) {
        this.listener = listener;
        this.audio = context.getSystemService(AudioManager.class);
        this.canInspectPlaybackConfigs = audio != null
            && PLAYER_IS_ACTIVE_METHOD != null
            && PLAYER_STATE_METHOD != null
            && context.checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING") == PackageManager.PERMISSION_GRANTED;
        if (audio != null) {
            try {
                audio.registerAudioPlaybackCallback(playback, main);
                playbackRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host ear playback callback unavailable", error);
            }
            try {
                audio.registerAudioDeviceCallback(devices, main);
                devicesRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host ear audio device callback unavailable", error);
            }
        }
    }

    void configure(boolean nextHostOwned, boolean nextEarAutomation, String nextAddress) {
        final String normalized = nextAddress == null ? "" : nextAddress;
        onMain(() -> {
            boolean addressChanged = !address.equalsIgnoreCase(normalized);
            boolean resetPolicy = !nextHostOwned || !nextEarAutomation || addressChanged;
            boolean clearSession = !nextHostOwned || addressChanged;
            if (resetPolicy) {
                policy.reset();
                main.removeCallbacks(check);
            }
            if (clearSession) {
                latest = null;
                connected = false;
            }
            hostOwned = nextHostOwned;
            earAutomation = nextEarAutomation;
            address = normalized;
            checkPlayback();
        });
    }

    void onConnected(String devAddress, boolean wasReadback) {
        onMain(() -> {
            if (!hostOwned || devAddress == null || !address.equalsIgnoreCase(devAddress)) return;
            connected = true;
            if (!wasReadback) {
                policy.reset();
                latest = null;
                main.removeCallbacks(check);
            }
            checkPlayback();
        });
    }

    void onWearing(Event.Wearing event, String devAddress) {
        onMain(() -> {
            if (!hostOwned || !connected || devAddress == null || !address.equalsIgnoreCase(devAddress) || event == null) {
                return;
            }
            if (!event.equals(latest)) {
                DiagnosticLog.i(TAG, "Host ear wearing: primary=" + event.getPrimary().name()
                    + " secondary=" + event.getSecondary().name());
            }
            latest = event;
            boolean eligible = evaluateEligible();
            boolean playing = isMediaPlaying(null);
            boolean hadPause = policy.getOwnsPause();
            EarPlaybackAction action = policy.wearing(event.getInEarCount(), playing, eligible, SystemClock.elapsedRealtime());
            if (hadPause && !policy.getOwnsPause() && action != EarPlaybackAction.PLAY) {
                DiagnosticLog.i(TAG, "Host ear pause ownership cleared (eligible=" + eligible + ", playing=" + playing + ")");
            }
            dispatch(action);
            scheduleCheck();
        });
    }

    void onDisconnected() {
        onMain(() -> {
            policy.reset();
            latest = null;
            connected = false;
            main.removeCallbacks(check);
            evaluateEligible();
        });
    }

    void close() {
        closed = true;
        main.removeCallbacksAndMessages(null);
        if (audio != null) {
            if (playbackRegistered) {
                try { audio.unregisterAudioPlaybackCallback(playback); } catch (RuntimeException ignored) {}
                playbackRegistered = false;
            }
            if (devicesRegistered) {
                try { audio.unregisterAudioDeviceCallback(devices); } catch (RuntimeException ignored) {}
                devicesRegistered = false;
            }
        }
        policy.reset();
    }

    private void checkPlayback() {
        checkPlayback(null);
    }

    private void checkPlayback(List<AudioPlaybackConfiguration> configs) {
        if (closed || !ReloadLifecycle.isActive()) return;
        boolean eligible = evaluateEligible();
        if (!hostOwned || !connected || latest == null) return;
        boolean playing = isMediaPlaying(configs);
        long now = SystemClock.elapsedRealtime();
        boolean hadPause = policy.getOwnsPause();
        EarPlaybackAction action = policy.getInEarCount() == null
            ? policy.wearing(latest.getInEarCount(), playing, eligible, now)
            : policy.playback(playing, eligible, now);
        if (hadPause && !policy.getOwnsPause() && action != EarPlaybackAction.PLAY) {
            DiagnosticLog.i(TAG, "Host ear pause ownership cleared (eligible=" + eligible + ", playing=" + playing + ")");
        }
        dispatch(action);
        scheduleCheck();
    }

    private boolean isMediaPlaying(List<AudioPlaybackConfiguration> configs) {
        if (audio == null) return false;
        boolean musicActive = audio.isMusicActive();
        if (!musicActive) return false;
        if (!canInspectPlaybackConfigs) return true;
        try {
            List<AudioPlaybackConfiguration> list = configs != null ? configs : audio.getActivePlaybackConfigurations();
            if (list == null) return musicActive;
            for (AudioPlaybackConfiguration config : list) {
                if (config == null) continue;
                Object stateObj = PLAYER_STATE_METHOD.invoke(config);
                if (!(stateObj instanceof Integer) || (Integer) stateObj == PLAYER_STATE_UNKNOWN) {
                    return musicActive;
                }
                AudioAttributes attr = config.getAudioAttributes();
                if (attr == null || attr.getVolumeControlStream() != AudioManager.STREAM_MUSIC) continue;
                Object activeObj = PLAYER_IS_ACTIVE_METHOD.invoke(config);
                if (Boolean.TRUE.equals(activeObj)) return true;
            }
            return false;
        } catch (Exception | LinkageError ignored) {
            return musicActive;
        }
    }

    private static Method resolvePlaybackMethod(String name) {
        try {
            return AudioPlaybackConfiguration.class.getMethod(name);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null;
        }
    }

    private boolean evaluateEligible() {
        boolean normalMode = audio != null && audio.getMode() == AudioManager.MODE_NORMAL;
        boolean routed = hostOwned && earAutomation && connected && !address.isEmpty()
            && latest != null && normalMode && routeMatches(address);
        int status;
        if (!earAutomation) status = HubBundles.EAR_STATUS_DISABLED;
        else if (!hostOwned || !connected || address.isEmpty()) status = HubBundles.EAR_STATUS_WAITING_CONNECTION;
        else if (latest == null) status = HubBundles.EAR_STATUS_WAITING_WEARING;
        else if (!normalMode) status = HubBundles.EAR_STATUS_IN_CALL;
        else if (!routed) status = HubBundles.EAR_STATUS_WRONG_ROUTE;
        else status = HubBundles.EAR_STATUS_READY;
        if (status != lastStatus) {
            lastStatus = status;
            listener.onEarStatusChanged(status);
        }
        return routed;
    }

    private boolean routeMatches(String target) {
        if (audio == null || target == null || target.isEmpty()) return false;
        try {
            for (AudioDeviceInfo info : audio.getAudioDevicesForAttributes(attributes)) {
                int type = info.getType();
                if ((type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                        && target.equalsIgnoreCase(info.getAddress())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException error) {
            if (!routeErrorReported) {
                routeErrorReported = true;
                DiagnosticLog.w(TAG, "Host ear audio route check failed: " + error.getClass().getSimpleName());
            }
            return false;
        }
    }

    private void dispatch(EarPlaybackAction action) {
        if (action == EarPlaybackAction.NONE || audio == null) return;
        int key = action == EarPlaybackAction.PAUSE ? KeyEvent.KEYCODE_MEDIA_PAUSE : KeyEvent.KEYCODE_MEDIA_PLAY;
        try {
            long time = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(time, time, KeyEvent.ACTION_DOWN, key, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(time, time, KeyEvent.ACTION_UP, key, 0));
            DiagnosticLog.i(TAG, action == EarPlaybackAction.PAUSE
                ? "Host ear detection dispatched MEDIA_PAUSE"
                : "Host ear detection dispatched MEDIA_PLAY");
        } catch (RuntimeException error) {
            policy.reset();
            DiagnosticLog.w(TAG, "Host ear detection media key failed: " + error.getClass().getSimpleName());
        }
    }

    private void scheduleCheck() {
        main.removeCallbacks(check);
        if (!closed && hostOwned && earAutomation && policy.getOwnsPause()) {
            main.postDelayed(check, PAUSE_POLL_MS);
        }
    }

    private void onMain(Runnable task) {
        if (closed) return;
        if (Looper.myLooper() == main.getLooper()) {
            task.run();
        } else {
            main.post(() -> {
                if (!closed && ReloadLifecycle.isActive()) task.run();
            });
        }
    }
}
