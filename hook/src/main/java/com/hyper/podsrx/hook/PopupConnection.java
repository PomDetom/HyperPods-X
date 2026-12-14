package com.hyper.podsrx.hook;

import android.app.Activity;
import android.app.KeyguardManager;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import com.hyper.podsrx.protocol.PopupConnectionPolicy;
import com.hyper.podsrx.protocol.PopupConnectionPolicy.State;

/** A2DP observation and explicit profile selection scoped to one native battery dialog. */
final class PopupConnection extends BroadcastReceiver implements BluetoothProfile.ServiceListener {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PopupConnectionPolicy policy = new PopupConnectionPolicy();
    private final Activity activity;
    private final Intent request;
    private final SharedPreferences hub;
    private final BluetoothAdapter adapter;
    private final BluetoothDevice device;
    private BluetoothProfile a2dp;
    private BluetoothProfile profileProxy;
    private LinearLayout footer;
    private TextView status;
    private Button button;
    private boolean registered;
    private volatile boolean closed;
    private int attempt;

    PopupConnection(Activity activity, Intent request, SharedPreferences hub) {
        this.activity = activity;
        this.request = request;
        this.hub = hub;
        adapter = activity.getSystemService(BluetoothManager.class).getAdapter();
        device = adapter.getRemoteDevice(request.getStringExtra("headset_addresses"));
    }

    void attach(View root) {
        if (!bound() || device.getBondState() != BluetoothDevice.BOND_BONDED) return;
        Context context = root.getContext();
        View battery = NativeAirPodsDialogAdapter.find(root, context, "textViewHeadsetBattery");
        if (battery == null || !(battery.getParent() instanceof RelativeLayout group)) return;
        float density = context.getResources().getDisplayMetrics().density;
        footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        status = new TextView(context);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(14);
        footer.addView(status);
        button = new Button(context);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(Color.WHITE);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(24 * density);
        shape.setColor(0xff0067ed);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, null));
        button.setOnClickListener(view -> connect());
        footer.addView(button, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            Math.round(48 * density)));
        RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(Math.round(264 * density),
            ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.addRule(RelativeLayout.BELOW, battery.getId());
        lp.addRule(RelativeLayout.CENTER_HORIZONTAL);
        lp.topMargin = Math.round(12 * density);
        group.addView(footer, lp);
        if (request.getBooleanExtra("native_connected", false)) update(BluetoothProfile.STATE_CONNECTED);
        else render();
        activity.registerReceiver(this, new IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
            null, main, Context.RECEIVER_EXPORTED);
        registered = true;
        adapter.getProfileProxy(activity.getApplicationContext(), this, BluetoothProfile.A2DP);
    }

    private boolean bound() {
        return !closed && ReloadLifecycle.isActive() && device.getAddress().equalsIgnoreCase(hub.getString("address", ""));
    }

    static boolean mediaOutputPresent(Context context, String address) {
        try {
            AudioManager audio = context.getSystemService(AudioManager.class);
            for (AudioDeviceInfo output : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (output.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                        && address.equalsIgnoreCase(output.getAddress())) return true;
            }
        } catch (RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Initial headset media route unavailable", error);
        }
        return false;
    }

    private int currentProfile() {
        if (a2dp != null) {
            try { return a2dp.getConnectionState(device); }
            catch (RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Headset A2DP status unavailable", error);
            }
        }
        return mediaOutputPresent(activity, device.getAddress())
            ? BluetoothProfile.STATE_CONNECTED : BluetoothProfile.STATE_DISCONNECTED;
    }

    @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
        if (closed) {
            adapter.closeProfileProxy(profile, proxy);
            return;
        }
        profileProxy = a2dp = proxy;
        int current = currentProfile();
        // A delayed initial snapshot may still predate the user's connection request.
        if (current != BluetoothProfile.STATE_DISCONNECTED || policy.getState() != State.CONNECTING) update(current);
    }

    @Override public void onServiceDisconnected(int profile) {
        a2dp = null;
        if (!closed) update(BluetoothProfile.STATE_DISCONNECTED);
    }

    @Override public void onReceive(Context context, Intent intent) {
        if (!BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(intent.getAction())
                || !device.equals(intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class))) return;
        update(intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED));
    }

    private void connect() {
        if (!bound() || activity.isFinishing() || activity.isDestroyed()
                || activity.getSystemService(KeyguardManager.class).isKeyguardLocked()) return;
        try {
            if (hub instanceof HubReader reader) reader.pull();
            if (!bound()) {
                render();
                return;
            }
            int current = currentProfile();
            if (current == BluetoothProfile.STATE_CONNECTED) {
                update(current);
                return;
            }
            if (!policy.begin(SystemClock.elapsedRealtime())) return;
            startWaiting();
            if (current == BluetoothProfile.STATE_CONNECTING) return;
            int sequence = ++attempt;
            new Thread(() -> {
                try {
                    if (bound() && PopupDriver.connectPairedDevice(activity, device)) return;
                } catch (RuntimeException | LinkageError error) {
                    DiagnosticLog.w("HyperPods-X", "Manual headset connection unavailable", error);
                }
                main.post(() -> {
                    if (!closed && attempt == sequence && policy.getState() == State.CONNECTING)
                        update(currentProfile());
                });
            }, "HyperPods-popup-connect").start();
        } catch (RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Could not request headset audio", error);
            update(BluetoothProfile.STATE_DISCONNECTED);
        }
    }

    private void update(int profileState) {
        if (closed || profileState == BluetoothProfile.STATE_DISCONNECTING) return;
        State before = policy.getState();
        policy.onProfile(profileState == BluetoothProfile.STATE_CONNECTED,
            profileState == BluetoothProfile.STATE_CONNECTING, SystemClock.elapsedRealtime());
        if (before == policy.getState()) return;
        if (policy.getState() == State.CONNECTING) startWaiting();
        else finishWaiting();
    }

    private void startWaiting() {
        NativeAirPodsDialogAdapter.resetDismiss(activity, true);
        main.postDelayed(timeout, PopupConnectionPolicy.TIMEOUT_MS);
        render();
    }

    private final Runnable timeout = this::checkTimeout;

    private void checkTimeout() {
        if (currentProfile() == BluetoothProfile.STATE_CONNECTED) {
            update(BluetoothProfile.STATE_CONNECTED);
            return;
        }
        policy.expire(SystemClock.elapsedRealtime());
        finishWaiting();
    }

    private void finishWaiting() {
        main.removeCallbacks(timeout);
        NativeAirPodsDialogAdapter.resetDismiss(activity, false);
        render();
    }

    void render() {
        if (footer == null || closed) return;
        footer.setVisibility(bound() ? View.VISIBLE : View.GONE);
        State state = policy.getState();
        request.putExtra("native_connected", state == State.CONNECTED);
        boolean showStatus = state == State.FAILED || state == State.CONNECTED;
        status.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        if (showStatus) status.setText(HookStrings.get(activity,
            state == State.CONNECTED ? R.string.hook_connected : R.string.hook_popup_failed));
        button.setVisibility(state == State.CONNECTED ? View.GONE : View.VISIBLE);
        button.setEnabled(state != State.CONNECTING);
        button.setAlpha(button.isEnabled() ? 1f : 0.6f);
        button.setText(HookStrings.get(activity, switch (state) {
            case CONNECTING -> R.string.hook_popup_connecting;
            case FAILED -> R.string.hook_popup_retry;
            default -> R.string.hook_popup_connect;
        }));
    }

    void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacksAndMessages(null);
        try {
            if (registered) activity.unregisterReceiver(this);
            if (profileProxy != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, profileProxy);
        } catch (RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Headset popup cleanup unavailable", error);
        }
        if (footer != null && footer.getParent() instanceof ViewGroup parent) parent.removeView(footer);
    }
}
