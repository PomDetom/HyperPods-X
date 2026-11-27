package com.hyper.podsrx.hook;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.ConversationAction;
import com.hyper.podsrx.protocol.ConversationPolicy;
import com.hyper.podsrx.protocol.Event;
import java.util.List;

/**
 * Host-owned Conversation Awareness controller running inside {@code com.xiaomi.bluetooth}.
 * Consumes AACP 0x4B events directly, evaluates wearing/route/call gates, and drives
 * {@link ConversationAudioHost} in-process without the App process.
 */
final class HostConversation {
    private static final String TAG = "HyperPods-Conversation";
    private static final long CHECK_INTERVAL_MS = 250L;
    private static final long KEEPALIVE_INTERVAL_MS = 500L;

    private enum MediaPhase { IDLE, STARTING, ACTIVE, STOPPING, UNCONFIRMED }

    interface Listener {
        void onConversationChanged(HubBundles.Conversation snapshot);
    }

    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private final AudioAttributes attributes = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build();
    private final ConversationPolicy policy = new ConversationPolicy();
    private final IBinder client = new Binder();

    private volatile boolean closed;
    private boolean playbackRegistered;
    private boolean devicesRegistered;

    // Confined to main looper.
    private boolean hostOwned;
    private boolean connected;
    private String address = "";
    private Event.Wearing wear;
    private int control28Value = -1;
    private boolean control28Pending;
    private boolean blockedUntilEnd;
    private int audioSource = -1;
    private int subtype = -1;
    private int rawStatus = -1;
    private long events;
    private long starts;
    private long ends;

    private MediaPhase mediaPhase = MediaPhase.IDLE;
    private long mediaGeneration;
    private long mediaSession;
    private long nextSessionId;
    private boolean hostActive;
    private int players;
    private String mediaStatus = "";
    private HubBundles.Conversation lastSnapshot = HubBundles.Conversation.IDLE;

    private final Runnable check = this::refresh;
    private final Runnable keepalive = this::sendKeepalive;
    private final AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            refresh();
        }
    };
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            refresh();
        }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            refresh();
        }
    };

    HostConversation(Context context, Listener listener) {
        this.listener = listener;
        this.audio = context.getSystemService(AudioManager.class);
        if (audio != null) {
            try {
                audio.registerAudioPlaybackCallback(playback, main);
                playbackRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host conversation playback callback unavailable", error);
            }
            try {
                audio.registerAudioDeviceCallback(devices, main);
                devicesRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host conversation audio device callback unavailable", error);
            }
        }
    }

    void configure(boolean nextHostOwned, String nextAddress) {
        final String normalized = nextAddress == null ? "" : nextAddress;
        onMain(() -> {
            if (!nextHostOwned || !address.equalsIgnoreCase(normalized)) {
                release("reconfigured");
                connected = false;
                wear = null;
                control28Value = -1;
                control28Pending = false;
                blockedUntilEnd = false;
                audioSource = -1;
                subtype = -1;
                rawStatus = -1;
            }
            hostOwned = nextHostOwned;
            address = normalized;
            emit();
        });
    }

    void onConnected(String devAddress, boolean wasReadback) {
        onMain(() -> {
            if (!hostOwned || devAddress == null || !address.equalsIgnoreCase(devAddress)) return;
            connected = true;
            if (!wasReadback) {
                release("session_connected");
                wear = null;
                blockedUntilEnd = false;
                control28Value = -1;
                control28Pending = false;
            }
            refresh();
            emit();
        });
    }

    void onControl28Changed(int value, boolean pending) {
        onMain(() -> {
            if (!hostOwned) return;
            if (control28Value == value && control28Pending == pending) return;
            control28Value = value;
            control28Pending = pending;
            refresh();
        });
    }

    void onWearing(Event.Wearing event, String devAddress) {
        onMain(() -> {
            if (!hostOwned || !connected || devAddress == null || !address.equalsIgnoreCase(devAddress) || event == null) {
                return;
            }
            boolean removed = wear != null && event.getInEarCount() < wear.getInEarCount();
            wear = event;
            if (removed && policy.getActive()) {
                blockedUntilEnd = true;
                release("ear_removed");
            }
            refresh();
        });
    }

    void onAudioSource(int source) {
        onMain(() -> {
            if (!hostOwned) return;
            audioSource = source;
            emit();
        });
    }

    void onEvent(Event.Conversation event, String devAddress) {
        final long receivedAt = SystemClock.elapsedRealtime();
        onMain(() -> {
            if (!hostOwned || !connected || devAddress == null || !address.equalsIgnoreCase(devAddress) || event == null) {
                return;
            }
            int prevSubtype = subtype;
            int prevStatus = rawStatus;
            events++;
            subtype = event.getSubtype();
            rawStatus = event.getStatus();
            if (prevSubtype != subtype || prevStatus != rawStatus) {
                DiagnosticLog.i(TAG, "Host conversation event: subtype=" + subtype + " status=" + rawStatus);
            }
            if (subtype != 1) {
                emit();
                return;
            }
            boolean ended = rawStatus == 6 || rawStatus == 7 || rawStatus == 8 || rawStatus == 9;
            if (ended) blockedUntilEnd = false;
            long now = SystemClock.elapsedRealtime();
            boolean allowed = unavailableReason() == null && !blockedUntilEnd;
            ConversationAction action = policy.status(rawStatus, allowed, now);
            switch (action) {
                case START -> {
                    starts++;
                    acquire(receivedAt);
                }
                case RELEASE -> {
                    if (ended) ends++;
                    else blockedUntilEnd = true;
                    release(ended ? "conversation_ended" : "round_stopped");
                }
                case NONE -> Unit();
            }
            schedule();
            emit();
        });
    }

    void onDisconnected() {
        onMain(() -> {
            connected = false;
            wear = null;
            blockedUntilEnd = false;
            control28Value = -1;
            control28Pending = false;
            audioSource = -1;
            release("disconnected");
            emit();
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
        policy.cancel();
        ConversationAudioHost bridge = ConversationAudioHost.current();
        if (bridge != null && mediaSession > 0L
                && (mediaPhase == MediaPhase.STARTING || mediaPhase == MediaPhase.ACTIVE)) {
            Bundle req = new Bundle();
            req.putBinder("client", client);
            req.putLong("session", mediaSession);
            bridge.dispatchLocal(ConversationWire.STOP, req, ignored -> {});
        }
    }

    private void Unit() {}

    private void refresh() {
        if (closed || !ReloadLifecycle.isActive()) return;
        String reason = unavailableReason();
        if (policy.check(reason == null, SystemClock.elapsedRealtime()) == ConversationAction.RELEASE) {
            blockedUntilEnd = true;
            release(reason != null ? reason : "safety_timeout");
        } else {
            emit();
        }
        schedule();
    }

    private String unavailableReason() {
        if (mediaPhase == MediaPhase.STOPPING) return "stopping";
        if (mediaPhase == MediaPhase.UNCONFIRMED) return "unconfirmed_restore";
        if (!hostOwned || !connected) return "not_connected";
        if (control28Pending || control28Value != 1) return "conversation_disabled";
        if (wear == null || wear.getInEarCount() <= 0) return "not_worn";
        if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL) return "in_call";
        if (!routeMatches(address)) return "wrong_route";
        if (!audio.isMusicActive()) return "not_playing";
        return null;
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
            return false;
        }
    }

    private void acquire(long receivedAt) {
        if (mediaPhase != MediaPhase.IDLE) {
            policy.cancel();
            blockedUntilEnd = true;
            emit();
            return;
        }
        if (unavailableReason() != null) {
            blockedUntilEnd = true;
            release("unavailable");
            return;
        }
        ConversationAudioHost bridge = ConversationAudioHost.current();
        if (bridge == null) {
            blockedUntilEnd = true;
            mediaStatus = "bridge_unavailable";
            release("bridge_unavailable");
            return;
        }
        final long gen = ++mediaGeneration;
        final long sessionId = ++nextSessionId;
        mediaPhase = MediaPhase.STARTING;
        mediaSession = sessionId;
        mediaStatus = "";
        hostActive = false;
        players = 0;
        emit();

        Bundle req = new Bundle();
        req.putBinder("client", client);
        req.putLong("session", sessionId);
        req.putLong("captured", SystemClock.elapsedRealtime());
        req.putString("address", address);
        bridge.dispatchLocal(ConversationWire.START, req, reply -> onMain(() -> {
            if (gen != mediaGeneration || (mediaPhase != MediaPhase.STARTING && mediaPhase != MediaPhase.ACTIVE)) {
                return;
            }
            long replySession = reply.getLong("session", 0L);
            boolean validSession = replySession > 0L && replySession == sessionId;
            mediaStatus = trimStatus(reply.getString("status"));
            if (!validSession || !reply.getBoolean("ok")) {
                blockedUntilEnd = true;
                DiagnosticLog.w(TAG, "Host conversation start failed: " + mediaStatus);
                release("start_failed");
                return;
            }
            hostActive = reply.getBoolean("active");
            players = hostActive ? Math.max(0, reply.getInt("players", 0)) : 0;
            if (!hostActive) {
                blockedUntilEnd = true;
                release("media_ended");
                return;
            }
            if (mediaPhase == MediaPhase.STARTING) {
                long ackAt = SystemClock.elapsedRealtime();
                DiagnosticLog.i(TAG, "Host conversation ducking started (players=" + players
                    + ", ackMs=" + (ackAt - receivedAt) + ")");
            }
            mediaPhase = MediaPhase.ACTIVE;
            String reason = unavailableReason();
            if (!hostOwned || !connected || !policy.getActive() || reason != null) {
                blockedUntilEnd = true;
                release(reason != null ? reason : "state_changed");
            } else if (policy.check(true, SystemClock.elapsedRealtime()) == ConversationAction.RELEASE) {
                blockedUntilEnd = true;
                release("safety_timeout");
            } else {
                schedule();
                emit();
            }
        }));
    }

    private void sendKeepalive() {
        if (closed || !ReloadLifecycle.isActive()) return;
        if (mediaPhase != MediaPhase.ACTIVE || !policy.getActive() || mediaSession <= 0L) return;
        ConversationAudioHost bridge = ConversationAudioHost.current();
        if (bridge == null) return;
        final long gen = mediaGeneration;
        final long sessionId = mediaSession;
        Bundle req = new Bundle();
        req.putBinder("client", client);
        req.putLong("session", sessionId);
        req.putLong("captured", SystemClock.elapsedRealtime());
        bridge.dispatchLocal(ConversationWire.KEEPALIVE, req, reply -> onMain(() -> {
            if (gen != mediaGeneration || mediaPhase != MediaPhase.ACTIVE) return;
            mediaStatus = trimStatus(reply.getString("status"));
            hostActive = reply.getBoolean("active");
            players = hostActive ? Math.max(0, reply.getInt("players", 0)) : 0;
            if (!reply.getBoolean("ok") || !hostActive) {
                blockedUntilEnd = true;
                release("keepalive_ended");
                return;
            }
            schedule();
            emit();
        }));
    }

    private void release(String reason) {
        policy.cancel();
        main.removeCallbacks(check);
        main.removeCallbacks(keepalive);
        if (mediaPhase == MediaPhase.IDLE) {
            emit();
            return;
        }
        if (mediaPhase == MediaPhase.STOPPING || mediaPhase == MediaPhase.UNCONFIRMED) {
            emit();
            return;
        }
        ConversationAudioHost bridge = ConversationAudioHost.current();
        if (bridge == null) {
            markUnconfirmed("bridge_unavailable");
            return;
        }
        final long gen = ++mediaGeneration;
        final long expectedSession = mediaSession;
        mediaPhase = MediaPhase.STOPPING;
        emit();

        Bundle req = new Bundle();
        req.putBinder("client", client);
        req.putLong("session", expectedSession);
        bridge.dispatchLocal(ConversationWire.STOP, req, reply -> onMain(() -> {
            if (gen != mediaGeneration || mediaPhase != MediaPhase.STOPPING) return;
            long replySession = reply.getLong("session", 0L);
            boolean sameSession = replySession == 0L || expectedSession == 0L || replySession == expectedSession;
            mediaStatus = trimStatus(reply.getString("status"));
            boolean stopped = sameSession && reply.getBoolean("ok")
                && !reply.getBoolean("active", true) && reply.getInt("players", 0) == 0;
            if (stopped) {
                mediaPhase = MediaPhase.IDLE;
                hostActive = false;
                players = 0;
                DiagnosticLog.i(TAG, "Host conversation ducking restored (" + reason + ")");
                emit();
            } else {
                markUnconfirmed(mediaStatus);
            }
        }));
    }

    private void markUnconfirmed(String status) {
        mediaPhase = MediaPhase.UNCONFIRMED;
        blockedUntilEnd = true;
        mediaStatus = status == null ? "" : status;
        DiagnosticLog.w(TAG, "Host conversation restore unconfirmed: " + mediaStatus);
        emit();
    }

    private void schedule() {
        main.removeCallbacks(check);
        main.removeCallbacks(keepalive);
        if (!closed && policy.getActive()) {
            main.postDelayed(check, CHECK_INTERVAL_MS);
            if (mediaPhase == MediaPhase.ACTIVE) {
                main.postDelayed(keepalive, KEEPALIVE_INTERVAL_MS);
            }
        }
    }

    private void emit() {
        HubBundles.Conversation snapshot = new HubBundles.Conversation(
            policy.getActive(),
            hostActive && players > 0,
            players,
            audioSource,
            subtype,
            rawStatus,
            events,
            starts,
            ends,
            mediaPhase.name().toLowerCase(),
            mediaStatus
        );
        if (!snapshot.sameContent(lastSnapshot)) {
            lastSnapshot = snapshot;
            listener.onConversationChanged(snapshot);
        }
    }

    private static String trimStatus(String value) {
        if (value == null) return "";
        return value.length() <= 240 ? value : value.substring(0, 240);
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
