/* SPDX-License-Identifier: GPL-3.0-or-later
 * Socket constructor compatibility derived from LibrePods BluetoothConnectionManager.
 * Copyright (C) 2025 LibrePods contributors; adapted for HyperPods-X, 2026.
 */
package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.ParcelUuid;
import com.hyper.podsrx.protocol.Aacp;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.UUID;

/** Opens a BR/EDR L2CAP socket to PSM 0x1001 from the Bluetooth host process (UID 1002). */
final class HostClassicTransport {
    private static final ParcelUuid AACP_UUID = new ParcelUuid(UUID.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a"));

    private HostClassicTransport() {}

    static BluetoothSocket create(BluetoothAdapter adapter, BluetoothDevice device) throws IOException {
        try {
            if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (RuntimeException ignored) {}

        Throwable last = null;
        try {
            Method createL2cap = BluetoothDevice.class.getDeclaredMethod("createL2capSocket", int.class);
            createL2cap.setAccessible(true);
            Object socket = createL2cap.invoke(device, Aacp.PSM);
            if (socket instanceof BluetoothSocket) return (BluetoothSocket) socket;
        } catch (Throwable error) {
            last = error;
        }

        Object[][] candidates = {
            {adapter, device, 3, true, true, Aacp.PSM, AACP_UUID},
            {device, 3, true, true, Aacp.PSM, AACP_UUID},
            {device, 3, 1, true, true, Aacp.PSM, AACP_UUID},
            {3, 1, true, true, device, Aacp.PSM, AACP_UUID},
            {3, true, true, device, Aacp.PSM, AACP_UUID},
        };
        Class<?>[][] signatures = {
            {BluetoothAdapter.class, BluetoothDevice.class, int.class, boolean.class, boolean.class, int.class, ParcelUuid.class},
            {BluetoothDevice.class, int.class, boolean.class, boolean.class, int.class, ParcelUuid.class},
            {BluetoothDevice.class, int.class, int.class, boolean.class, boolean.class, int.class, ParcelUuid.class},
            {int.class, int.class, boolean.class, boolean.class, BluetoothDevice.class, int.class, ParcelUuid.class},
            {int.class, boolean.class, boolean.class, BluetoothDevice.class, int.class, ParcelUuid.class},
        };
        for (int i = 0; i < candidates.length; i++) {
            try {
                Constructor<BluetoothSocket> constructor = BluetoothSocket.class.getDeclaredConstructor(signatures[i]);
                constructor.setAccessible(true);
                return constructor.newInstance(candidates[i]);
            } catch (Throwable error) {
                last = error;
            }
        }
        throw new IOException("Unable to construct BR/EDR L2CAP socket for PSM 0x1001", last);
    }
}
