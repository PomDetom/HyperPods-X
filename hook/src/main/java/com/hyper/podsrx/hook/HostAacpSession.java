package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.Aacp;
import com.hyper.podsrx.protocol.AacpFramer;
import com.hyper.podsrx.protocol.AacpSessionPolicy;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.Event;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Host-owned BR/EDR L2CAP PSM 0x1001 AACP read session running inside {@code com.xiaomi.bluetooth}.
 * Drives handshake, device info, batteries, settings readback, wearing, and proximity key extraction
 * independently of the App process.
 */
final class HostAacpSession {
    private static final String TAG = "HyperPods-X";

    interface Listener {
        void onConnected(long generation, boolean audioRoute);
        void onSnapshot(long generation, String model, String name, String firmware,
            Map<Integer, int[]> controls, int[] equalizer, int wearCount, boolean audioRoute);
        void onBatteries(long generation, List<Battery> values);
        void onKeys(long generation, String address, Map<Integer, byte[]> keys);
        void onDisconnected(long generation);
        void onBondLost(long generation, String address);
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "HyperPods-host-aacp-watchdog");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<Integer> seenUnknownOpcodes = new HashSet<>();

    private BroadcastReceiver receiver;
    private Thread worker;

    // Guarded by lock.
    private boolean started;
    private boolean closed;
    private boolean enabled;
    private String address = "";
    private long generation;
    private boolean aclUp;
    private boolean a2dpUp;
    private boolean hfpUp;
    private long linkedAtMs;
    private boolean reconnectRequested;
    private BluetoothSocket activeSocket;

    HostAacpSession(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    void start() {
        synchronized (lock) {
            if (started || closed) return;
            started = true;
            receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (!ReloadLifecycle.isActive()) return;
                    handleBroadcast(intent);
                }
            };
            IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            context.registerReceiver(receiver, filter, null, main, Context.RECEIVER_EXPORTED);

            worker = new Thread(this::runLoop, "HyperPods-host-aacp");
            worker.setDaemon(true);
            worker.start();
        }
    }

    long configure(boolean nextEnabled, String nextAddress) {
        String normalized = nextAddress == null ? "" : nextAddress;
        BluetoothSocket toClose;
        long updatedGeneration;
        synchronized (lock) {
            if (closed) return generation;
            if (enabled == nextEnabled && address.equalsIgnoreCase(normalized)) return generation;
            enabled = nextEnabled;
            address = normalized;
            generation++;
            updatedGeneration = generation;
            toClose = activeSocket;
            activeSocket = null;
            reconnectRequested = true;
            refreshColdLinkLocked();
            lock.notifyAll();
        }
        closeQuietly(toClose);
        return updatedGeneration;
    }

    void requestReconnect() {
        synchronized (lock) {
            if (closed || !enabled || address.isEmpty()) return;
            refreshColdLinkLocked();
            reconnectRequested = true;
            lock.notifyAll();
        }
    }

    long generation() {
        synchronized (lock) { return generation; }
    }

    void close() {
        BluetoothSocket toClose;
        BroadcastReceiver reg;
        Thread t;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            enabled = false;
            generation++;
            toClose = activeSocket;
            activeSocket = null;
            reg = receiver;
            receiver = null;
            t = worker;
            worker = null;
            lock.notifyAll();
        }
        closeQuietly(toClose);
        if (reg != null) {
            try { context.unregisterReceiver(reg); } catch (IllegalArgumentException ignored) {}
        }
        watchdogs.shutdownNow();
        if (t != null) t.interrupt();
    }

    private void handleBroadcast(Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            BluetoothSocket toClose = null;
            synchronized (lock) {
                if (state == BluetoothAdapter.STATE_ON) {
                    refreshColdLinkLocked();
                    reconnectRequested = true;
                    lock.notifyAll();
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    aclUp = false;
                    a2dpUp = false;
                    hfpUp = false;
                    toClose = activeSocket;
                    activeSocket = null;
                    lock.notifyAll();
                }
            }
            closeQuietly(toClose);
            return;
        }

        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        if (device == null) return;
        String target;
        long gen;
        synchronized (lock) {
            target = address;
            gen = generation;
            if (target.isEmpty() || !target.equalsIgnoreCase(device.getAddress())) return;
            if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                if (bond == BluetoothDevice.BOND_NONE) {
                    BluetoothSocket toClose = activeSocket;
                    activeSocket = null;
                    aclUp = false;
                    a2dpUp = false;
                    hfpUp = false;
                    generation++;
                    lock.notifyAll();
                    closeQuietly(toClose);
                    main.post(() -> listener.onBondLost(gen, target));
                }
                return;
            }
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                aclUp = true;
                linkedAtMs = SystemClock.elapsedRealtime();
                reconnectRequested = true;
                lock.notifyAll();
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                aclUp = false;
                a2dpUp = false;
                hfpUp = false;
                BluetoothSocket toClose = activeSocket;
                activeSocket = null;
                lock.notifyAll();
                closeQuietly(toClose);
            } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                a2dpUp = state == BluetoothProfile.STATE_CONNECTED;
                if (a2dpUp) { aclUp = true; reconnectRequested = true; }
                lock.notifyAll();
            } else if (BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                hfpUp = state == BluetoothProfile.STATE_CONNECTED;
                if (hfpUp) { aclUp = true; reconnectRequested = true; }
                lock.notifyAll();
            }
        }
    }

    private void refreshColdLinkLocked() {
        if (address.isEmpty()) {
            aclUp = false;
            a2dpUp = false;
            hfpUp = false;
            return;
        }
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        try {
            BluetoothDevice device = adapter.getRemoteDevice(address);
            if (isDeviceConnected(device, false)) {
                aclUp = true;
                if (linkedAtMs == 0L) linkedAtMs = SystemClock.elapsedRealtime();
            }
            if (NativeControlHost.isSystemAudioConnected(context, address)) {
                a2dpUp = true;
                aclUp = true;
            }
        } catch (RuntimeException ignored) {}
    }

    private void runLoop() {
        int attempts = 0;
        int silentRetries = 0;
        while (true) {
            boolean currentEnabled;
            String target;
            long gen;
            boolean currentAcl;
            boolean currentAudio;
            long currentLinkedAt;

            synchronized (lock) {
                while (!closed && (!enabled || address.isEmpty())) {
                    attempts = 0;
                    silentRetries = 0;
                    try { lock.wait(); } catch (InterruptedException ignored) { return; }
                }
                if (closed) return;
                currentEnabled = enabled;
                target = address;
                gen = generation;
                currentAcl = aclUp;
                currentAudio = a2dpUp || hfpUp || NativeControlHost.isSystemAudioConnected(context, target);
                currentLinkedAt = linkedAtMs;
            }

            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            boolean btEnabled = adapter != null && adapter.isEnabled();
            BluetoothDevice device = null;
            boolean bonded = false;
            if (btEnabled && !target.isEmpty()) {
                try {
                    device = adapter.getRemoteDevice(target);
                    bonded = device.getBondState() == BluetoothDevice.BOND_BONDED;
                    if (isDeviceConnected(device, currentAcl)) currentAcl = true;
                } catch (RuntimeException ignored) {}
            }

            AudioManager audio = context.getSystemService(AudioManager.class);
            boolean inCall = audio != null && audio.getMode() != AudioManager.MODE_NORMAL;
            boolean competing = hasCompetingOutput(audio, target);

            AacpSessionPolicy.GateDecision decision = AacpSessionPolicy.INSTANCE.evaluateGate(
                new AacpSessionPolicy.GateInput(currentEnabled, !target.isEmpty(), bonded, btEnabled,
                    currentAcl, currentAudio, currentLinkedAt, SystemClock.elapsedRealtime(), competing, inCall));

            if (decision.getGate() != AacpSessionPolicy.Gate.CONNECT) {
                waitGate(gen, decision);
                continue;
            }

            synchronized (lock) { reconnectRequested = false; }
            boolean wasSilent = runSession(adapter, device, target, gen, currentAudio, silentRetries);

            boolean externalWake;
            synchronized (lock) {
                if (closed || gen != generation || !enabled) {
                    attempts = 0;
                    silentRetries = 0;
                    continue;
                }
                Long delay = AacpSessionPolicy.INSTANCE.nextRetryDelayMs(wasSilent, silentRetries, attempts);
                if (wasSilent && silentRetries < AacpSessionPolicy.SILENT_RETRIES) {
                    silentRetries++;
                } else {
                    attempts++;
                }
                if (delay == null) {
                    while (!closed && enabled && gen == generation && !reconnectRequested) {
                        try { lock.wait(); } catch (InterruptedException ignored) { return; }
                    }
                    externalWake = reconnectRequested;
                    reconnectRequested = false;
                    if (externalWake) attempts = 0;
                } else {
                    long deadline = SystemClock.elapsedRealtime() + delay;
                    while (!closed && enabled && gen == generation && !reconnectRequested) {
                        long remaining = deadline - SystemClock.elapsedRealtime();
                        if (remaining <= 0L) break;
                        try { lock.wait(remaining); } catch (InterruptedException ignored) { return; }
                    }
                    externalWake = reconnectRequested;
                    reconnectRequested = false;
                    if (externalWake) attempts = 0;
                }
            }
        }
    }

    private void waitGate(long gen, AacpSessionPolicy.GateDecision decision) {
        synchronized (lock) {
            if (closed || gen != generation) return;
            if (reconnectRequested && decision.getDelayMs() == 0L) reconnectRequested = false;
            if (decision.getDelayMs() <= 0L) {
                while (!closed && gen == generation && !reconnectRequested) {
                    try { lock.wait(); } catch (InterruptedException ignored) { return; }
                }
                reconnectRequested = false;
                return;
            }
            long deadline = SystemClock.elapsedRealtime() + decision.getDelayMs();
            while (!closed && gen == generation && !reconnectRequested) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                try { lock.wait(remaining); } catch (InterruptedException ignored) { return; }
            }
            reconnectRequested = false;
        }
    }

    private boolean runSession(BluetoothAdapter adapter, BluetoothDevice device, String target,
            long gen, boolean audioRoute, int silentRetries) {
        BluetoothSocket socket = null;
        ScheduledFuture<?> connectTimeout = null;
        ScheduledFuture<?> silentWatchdog = null;
        final AtomicBoolean receivedAny = new AtomicBoolean(false);
        final AtomicBoolean settled = new AtomicBoolean(false);
        final AtomicBoolean wasSilent = new AtomicBoolean(false);

        String model = "";
        String name = "";
        String firmware = "";
        Map<Integer, int[]> controls = new LinkedHashMap<>();
        int[] equalizer = null;
        int wearCount = -1;
        String lastCardFlags = null;

        try {
            AirCoreGuard.releaseRomSession(device);
            socket = HostClassicTransport.create(adapter, device);
            synchronized (lock) {
                if (closed || !enabled || gen != generation) {
                    closeQuietly(socket);
                    return false;
                }
                activeSocket = socket;
            }
            final BluetoothSocket connectingSocket = socket;
            connectTimeout = watchdogs.schedule(() -> {
                if (!connectingSocket.isConnected()) closeQuietly(connectingSocket);
            }, AacpSessionPolicy.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            socket.connect();
            connectTimeout.cancel(false);

            synchronized (lock) {
                if (closed || !enabled || gen != generation) return false;
            }
            DiagnosticLog.i(TAG, "Host AACP L2CAP channel connected");
            listener.onConnected(gen, audioRoute);

            OutputStream output = socket.getOutputStream();
            List<byte[]> frames = AacpSessionPolicy.INSTANCE.handshakeFrames();
            for (int i = 0; i < frames.size(); i++) {
                synchronized (lock) {
                    if (closed || !enabled || gen != generation) return false;
                }
                synchronized (socket) {
                    output.write(frames.get(i));
                    output.flush();
                }
                if (i + 1 < frames.size()) Thread.sleep(AacpSessionPolicy.HANDSHAKE_STEP_DELAY_MS);
            }

            final BluetoothSocket openedSocket = socket;
            silentWatchdog = watchdogs.schedule(() -> {
                if (AacpSessionPolicy.INSTANCE.shouldCloseSilent(receivedAny.get(), settled.get(), silentRetries)) {
                    wasSilent.set(true);
                    DiagnosticLog.w(TAG, "Host AACP handshake silent; closing socket for retry");
                    closeQuietly(openedSocket);
                }
            }, AacpSessionPolicy.SILENT_HANDSHAKE_MS, TimeUnit.MILLISECONDS);

            AacpFramer framer = new AacpFramer();
            byte[] buffer = new byte[65536];
            InputStream input = socket.getInputStream();
            while (true) {
                synchronized (lock) {
                    if (closed || !enabled || gen != generation) break;
                }
                int count = input.read(buffer);
                if (count <= 0) throw new EOFException("Host AACP L2CAP channel closed");
                receivedAny.set(true);
                byte[] chunk = Arrays.copyOf(buffer, count);
                for (byte[] packet : framer.feed(chunk)) {
                    if (packet.length >= 6 && (packet[4] & 0xff) == 0x17) continue;
                    Event event = Aacp.INSTANCE.decode(packet);
                    if (event == null) continue;
                    if (event instanceof Event.Information info) {
                        if (!settled.getAndSet(true)) silentWatchdog.cancel(false);
                        model = info.getModel();
                        name = info.getName();
                        firmware = info.getFirmware();
                        DiagnosticLog.i(TAG, "Host AACP info: model=" + model + " firmware=" + firmware);
                        listener.onSnapshot(gen, model, name, firmware, copyControls(controls),
                            equalizer == null ? null : equalizer.clone(), wearCount, audioRoute);
                    } else if (event instanceof Event.Control ctrl) {
                        if (!settled.getAndSet(true)) silentWatchdog.cancel(false);
                        List<Integer> raw = ctrl.getValue();
                        int[] values = new int[raw.size()];
                        for (int i = 0; i < raw.size(); i++) values[i] = raw.get(i);
                        controls.put(ctrl.getId(), values);
                        listener.onSnapshot(gen, model, name, firmware, copyControls(controls),
                            equalizer == null ? null : equalizer.clone(), wearCount, audioRoute);
                    } else if (event instanceof Event.Equalizer eq) {
                        equalizer = new int[] {eq.getState(), eq.getLow(), eq.getMid(), eq.getHigh()};
                        listener.onSnapshot(gen, model, name, firmware, copyControls(controls),
                            equalizer.clone(), wearCount, audioRoute);
                    } else if (event instanceof Event.Batteries bats) {
                        listener.onBatteries(gen, bats.getValues());
                    } else if (event instanceof Event.Wearing wear) {
                        wearCount = wear.getInEarCount();
                        listener.onSnapshot(gen, model, name, firmware, copyControls(controls),
                            equalizer == null ? null : equalizer.clone(), wearCount, audioRoute);
                    } else if (event instanceof Event.Keys keys) {
                        listener.onKeys(gen, target, keys.getValues());
                    } else if (event instanceof Event.AudioSource src) {
                        DiagnosticLog.i(TAG, "Host AACP audio source: " + src.getState());
                    } else if (event instanceof Event.CardStatus card) {
                        String flags = card.getFlags().toString();
                        if (!flags.equals(lastCardFlags)) {
                            lastCardFlags = flags;
                            DiagnosticLog.i(TAG, "Host AACP card status: " + flags);
                        }
                    } else if (event instanceof Event.Unknown unk) {
                        if (seenUnknownOpcodes.add(unk.getOpcode())) {
                            DiagnosticLog.i(TAG, "Host AACP unknown opcode=0x"
                                + Integer.toHexString(unk.getOpcode()) + " len=" + unk.getLength());
                        }
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException error) {
            synchronized (lock) {
                if (!closed && enabled && gen == generation) {
                    DiagnosticLog.w(TAG, "Host AACP session ended: " + error.getMessage());
                }
            }
        } finally {
            if (connectTimeout != null) connectTimeout.cancel(false);
            if (silentWatchdog != null) silentWatchdog.cancel(false);
            synchronized (lock) {
                if (activeSocket == socket) activeSocket = null;
            }
            closeQuietly(socket);
            listener.onDisconnected(gen);
        }
        return wasSilent.get();
    }

    private static Map<Integer, int[]> copyControls(Map<Integer, int[]> source) {
        Map<Integer, int[]> copy = new LinkedHashMap<>();
        for (Map.Entry<Integer, int[]> entry : source.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().clone());
        }
        return copy;
    }

    private static boolean isDeviceConnected(BluetoothDevice device, boolean fallback) {
        try {
            Method method = BluetoothDevice.class.getDeclaredMethod("isConnected");
            method.setAccessible(true);
            Object result = method.invoke(device);
            return result instanceof Boolean ? (Boolean) result : fallback;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return fallback;
        }
    }

    private static boolean hasCompetingOutput(AudioManager audio, String boundAddress) {
        if (audio == null) return true;
        try {
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (!isBluetoothOutput(device.getType())) continue;
                String addr = device.getAddress();
                if (addr == null || addr.isEmpty() || !addr.equalsIgnoreCase(boundAddress)) return true;
            }
            AudioDeviceInfo comm = audio.getCommunicationDevice();
            if (comm != null && isBluetoothOutput(comm.getType())) {
                String addr = comm.getAddress();
                if (addr == null || addr.isEmpty() || !addr.equalsIgnoreCase(boundAddress)) return true;
            }
            return false;
        } catch (RuntimeException error) {
            return true;
        }
    }

    private static boolean isBluetoothOutput(int type) {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            type == AudioDeviceInfo.TYPE_HEARING_AID;
    }

    private static void closeQuietly(BluetoothSocket socket) {
        if (socket == null) return;
        try { socket.close(); } catch (IOException | RuntimeException ignored) {}
    }
}
