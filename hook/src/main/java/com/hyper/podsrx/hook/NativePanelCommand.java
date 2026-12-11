package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.ControlCommands;
import java.util.Locale;

/** Sends a panel selection through the existing provider, on a worker thread. */
record NativePanelCommand(String address, long hubStarted, long generation) {
    private static final Uri REPOSITORY = Uri.parse("content://com.android.bluetooth.ble.app.headsetdata.provider/airpodsRepository");
    private static final long READBACK_POLL_MS = 100L;

    NativePanelCommand(HubBundles.State state) {
        this(state.address, state.started, state.sessionGeneration);
    }

    boolean matches(HubBundles.State state) {
        return address.equalsIgnoreCase(state.address) && hubStarted == state.started && generation == state.sessionGeneration;
    }

    boolean send(Context context, HubReader reader, BluetoothDevice device, String key, int value, boolean requiresAacp)
            throws InterruptedException {
        Bundle request = new Bundle();
        request.putParcelable(BluetoothDevice.EXTRA_DEVICE, device);
        request.putString("extra_key", key);
        request.putString("extra_value", String.format(Locale.ROOT, "%02X", value));

        long deadline = SystemClock.elapsedRealtime() + ControlCommands.READBACK_WINDOW_MS;
        while (ReloadLifecycle.isActive()) {
            HubBundles.State state = reader.state();
            long now = SystemClock.elapsedRealtime();
            if (!matches(state) || !state.presentationAlive(now) || now >= deadline) return false;
            if (!requiresAacp || (state.controlAlive() && state.control.refreshUntil == 0)) {
                Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                reader.pull();
                if (result != null && result.getInt("extra_command_state", 0) == 1) return true;
                // A readback may begin between checking the snapshot and delivering the request.
                if (!requiresAacp || reader.state().control.refreshUntil == 0) return false;
            }
            Thread.sleep(READBACK_POLL_MS);
            reader.pull();
        }
        return false;
    }
}
