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
import android.widget.FrameLayout;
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
    private View content;
    private int originalBottomMargin;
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
        content = NativeAirPodsDialogAdapter.find(root, context, "groupConnectSuccess");
        if (content == null || !(content.getParent() instanceof RelativeLayout dialog)) return;
        float density = context.getResources().getDisplayMetrics().density;
        footer = new LinearLayout(context);
        footer.setOrientation(LinearLayout.VERTICAL);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        status = new TextView(context);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setGravity(Gravity.CENTER);
        status.setTextSize(14);
        status.setPadding(0, 0, 0, Math.round(8 * density));
        status.setText(HookStrings.get(activity, R.string.hook_popup_failed));
        footer.addView(status);
        button = new Button(context);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(Color.WHITE);
        button.setMinHeight(Math.round(48 * density));
        button.setPadding(0, Math.round(8 * density), 0, Math.round(8 * density));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(24 * density);
        shape.setColor(0xff0067ed);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, null));
        button.setOnClickListener(view -> connect());
        footer.addView(button, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        originalBottomMargin = ((RelativeLayout.LayoutParams) content.getLayoutParams()).bottomMargin;
        dialog.post(() -> attachFooter(dialog, density));
        if (request.getBooleanExtra("native_connected", false)) update(BluetoothProfile.STATE_CONNECTED);
        else render();
        activity.registerReceiver(this, new IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED),
            null, main, Context.RECEIVER_EXPORTED);
        registered = true;
        adapter.getProfileProxy(activity.getApplicationContext(), this, BluetoothProfile.A2DP);
    }

    private void attachFooter(RelativeLayout dialog, float density) {
        if (closed) return;
        // MIUIX's custom frame ends 32dp above the card edge. Its scroll view ends another
        // 16dp higher. Anchor to the frame and reserve only the overlap in the centered group.
        View panel = dialog;
        while (panel.getParent() instanceof View parent && parent.getId() != android.R.id.custom) {
            panel = parent;
        }
        if (panel.getParent() instanceof FrameLayout frame && frame.getId() == android.R.id.custom) {
            int inset = Math.round(32 * density);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
            lp.setMargins(inset, 0, inset, 0);
            int gap = panel.getPaddingBottom();
            footer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> reserveSpace(b - t - gap));
            frame.addView(footer, lp);
        } else {
            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
            footer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> reserveSpace(b - t));
            dialog.addView(footer, lp);
        }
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
        State state = policy.getState();
        request.putExtra("native_connected", state == State.CONNECTED);
        boolean showAction = state != State.CONNECTED && bound();
        footer.setVisibility(showAction ? View.VISIBLE : View.GONE);
        if (!showAction) {
            reserveSpace(0);
            return;
        }
        status.setVisibility(state == State.FAILED ? View.VISIBLE : View.GONE);
        button.setEnabled(state != State.CONNECTING);
        button.setAlpha(button.isEnabled() ? 1f : 0.6f);
        button.setText(HookStrings.get(activity, switch (state) {
            case CONNECTING -> R.string.hook_popup_connecting;
            case FAILED -> R.string.hook_popup_retry;
            default -> R.string.hook_popup_connect;
        }));
    }

    private void reserveSpace(int height) {
        RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) content.getLayoutParams();
        int margin = originalBottomMargin + Math.max(0, height);
        if (lp.bottomMargin == margin) return;
        lp.bottomMargin = margin;
        content.setLayoutParams(lp);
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
        if (footer != null && footer.getParent() instanceof ViewGroup parent) {
            reserveSpace(0);
            parent.removeView(footer);
        }
    }
}
