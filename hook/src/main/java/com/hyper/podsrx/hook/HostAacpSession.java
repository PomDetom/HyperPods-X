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
import com.hyper.podsrx.protocol.ControlCommands;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.MotionCodec;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import kotlin.Unit;

/**
 * Host-owned BR/EDR L2CAP PSM 0x1001 AACP session running inside {@code com.xiaomi.bluetooth}.
 * Drives handshake, readback, and unified setting/EQ writes independently of the App process.
 */
final class HostAacpSession implements BluetoothProfile.ServiceListener {
    private static final String TAG = "HyperPods-X";

    interface Listener {
        void onConnected(long generation, boolean audioRoute, boolean a2dpConnected, boolean wasReadback);
        void onAudioReadyChanged(long generation, boolean a2dpConnected);
        void onSnapshot(long generation, boolean connected, String model, String name, String firmware,
            Map<Integer, int[]> controls, int[] equalizer, int[] pending, Map<Integer, Integer> pendingValues,
            int adaptiveTarget, long refreshUntil, int wearPrimary, int wearSecondary, int wearCount, boolean audioRoute);
        void onBatteries(long generation, List<Battery> values);
        void onKeys(long generation, String address, Map<Integer, byte[]> keys);
        void onWearing(long generation, String address, Event.Wearing wearing);
        void onConversation(long generation, String address, Event.Conversation conversation);
        void onAudioSource(long generation, int state);
        void onMotionPacket(long generation, byte[] packet);
        void onMotionOwner(long generation, int owner);
        void onCommandResult(HubBundles.CommandResult result);
        void onDisconnected(long generation);
        void onBondLost(long generation, String address);
    }

    private static final class QueuedCommand {
        final ControlCommands.Command command;
        final long generation;
        QueuedCommand(ControlCommands.Command command, long generation) {
            this.command = command;
            this.generation = generation;
        }
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final Object stateLock = new Object();
    private final ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "HyperPods-host-aacp-watchdog");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<Integer> seenUnknownOpcodes = new HashSet<>();
    private final AtomicLong socketSessionSeq = new AtomicLong();
    private final Set<Integer> pendingIds = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Integer> pendingValues = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<QueuedCommand> outbox = new LinkedBlockingQueue<>();

    private final ControlCommands commands = new ControlCommands(
        ControlCommands.Companion::isControlAllowed,
        new ControlCommands.Effects() {
            @Override public void accepted(ControlCommands.Command command) {
                int id = command.getId();
                pendingIds.add(id);
                if (!command.getValues().isEmpty()) {
                    pendingValues.put(id, command.getValues().get(0));
                }
                if (id == ControlCommands.ADAPTIVE && !command.getValues().isEmpty()) {
                    synchronized (stateLock) {
                        adaptiveTarget = command.getValues().get(0);
                    }
                }
            }
            @Override public void completed(ControlCommands.Command command) {
                int id = command.getId();
                pendingIds.remove(id);
                pendingValues.remove(id);
                if (id == ControlCommands.ADAPTIVE) {
                    synchronized (stateLock) {
                        adaptiveTarget = -1;
                    }
                }
            }
            @Override public void adaptiveSent() {
                pendingIds.remove(ControlCommands.ADAPTIVE);
                pendingValues.remove(ControlCommands.ADAPTIVE);
            }
            @Override public void adaptiveRevoked() {
                pendingIds.remove(ControlCommands.ADAPTIVE);
                pendingValues.remove(ControlCommands.ADAPTIVE);
                synchronized (stateLock) {
                    adaptiveTarget = -1;
                }
            }
        }
    );

    private BroadcastReceiver receiver;
    private Thread readerWorker;
    private Thread writerWorker;

    // Guarded by lock.
    private boolean started;
    private boolean closed;
    private boolean enabled;
    private String address = "";
    private long generation;
    private boolean aclUp;
    private final AacpSessionPolicy.AudioLink audioLink = new AacpSessionPolicy.AudioLink();
    private BluetoothProfile a2dpProxy;
    private BluetoothProfile a2dpService;
    private long linkedAtMs;
    private boolean reconnectRequested;
    private BluetoothSocket activeSocket;

    // Guarded by stateLock.
    private boolean sessionConnected;
    private String sessionModel = "";
    private String sessionName = "";
    private String sessionFirmware = "";
    private final Map<Integer, int[]> lastControls = new LinkedHashMap<>();
    private int[] lastEqualizer;
    private int adaptiveTarget = -1;
    private int lastWearPrimary = -1;
    private int lastWearSecondary = -1;
    private int lastWearCount = -1;
    private boolean lastAudioRoute;
    private long controlRefreshUntil;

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
            filter.addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED);
            context.registerReceiver(receiver, filter, null, main, Context.RECEIVER_EXPORTED);
            try {
                context.getSystemService(BluetoothManager.class).getAdapter()
                    .getProfileProxy(context, this, BluetoothProfile.A2DP);
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host A2DP snapshot unavailable, waiting for profile events", error);
            }

            readerWorker = new Thread(this::runLoop, "HyperPods-host-aacp");
            readerWorker.setDaemon(true);
            readerWorker.start();

            writerWorker = new Thread(this::writeLoop, "HyperPods-host-aacp-writer");
            writerWorker.setDaemon(true);
            writerWorker.start();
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
            clearLinkLocked();
            resetCommandState();
            syncMediaLocked();
            lock.notifyAll();
        }
        closeQuietly(toClose);
        return updatedGeneration;
    }

    void requestReconnect() {
        synchronized (lock) {
            // A lid event received during a session must not bypass a later disconnect's backoff.
            if (closed || !enabled || address.isEmpty() || activeSocket != null) return;
            reconnectRequested = true;
            lock.notifyAll();
        }
    }

    HubBundles.CommandResult submitControl(String reqAddress, long expectedGeneration, int id, int[] values) {
        long gen;
        boolean isEnabled;
        boolean isClosed;
        String currentAddress;
        synchronized (lock) {
            gen = generation;
            isEnabled = enabled;
            isClosed = closed;
            currentAddress = address;
        }
        if (isClosed || !isEnabled || currentAddress.isEmpty() || reqAddress == null || !currentAddress.equalsIgnoreCase(reqAddress)) {
            return new HubBundles.CommandResult(HubBundles.CommandResult.REJECTED, id, 0L, gen,
                HubBundles.CommandResult.REASON_ADDRESS_MISMATCH);
        }
        if (expectedGeneration > 0L && expectedGeneration != gen) {
            return new HubBundles.CommandResult(HubBundles.CommandResult.REJECTED, id, 0L, gen,
                HubBundles.CommandResult.REASON_STALE_SESSION);
        }

        List<Integer> valueList = new ArrayList<>(values == null ? 0 : values.length);
        if (values != null) {
            for (int v : values) valueList.add(v);
        }

        ControlCommands.View view;
        Map<Integer, List<Integer>> controlsListMap;
        synchronized (stateLock) {
            controlsListMap = toListMap(lastControls);
            view = new ControlCommands.View(sessionConnected, controlRefreshUntil != 0L,
                controlsListMap, new HashSet<>(pendingIds), toEqList(lastEqualizer));
        }
        if (id != ControlCommands.ADAPTIVE && id != ControlCommands.CALL && id != ControlCommands.EQUALIZER
                && valueList.size() == 1 && controlsListMap.containsKey(id)) {
            valueList = ControlCommands.Companion.valuesForWrite(id, valueList.get(0), controlsListMap.get(id));
        }

        ControlCommands.Admission admission = commands.enqueue(id, valueList, view);
        if (admission instanceof ControlCommands.Admission.Accepted accepted) {
            ControlCommands.Command cmd = accepted.getCommand();
            if (!outbox.offer(new QueuedCommand(cmd, gen))) {
                commands.complete(cmd);
                emitSnapshot(gen);
                return new HubBundles.CommandResult(HubBundles.CommandResult.FAILED, id, cmd.getToken(), gen,
                    HubBundles.CommandResult.REASON_SEND_FAILED);
            }
            emitSnapshot(gen);
            return new HubBundles.CommandResult(HubBundles.CommandResult.ACCEPTED, id, cmd.getToken(), gen,
                HubBundles.CommandResult.REASON_NONE);
        }
        if (admission instanceof ControlCommands.Admission.Unchanged) {
            return new HubBundles.CommandResult(HubBundles.CommandResult.UNCHANGED, id, 0L, gen,
                HubBundles.CommandResult.REASON_NONE);
        }
        ControlCommands.Rejection rejection = ((ControlCommands.Admission.Rejected) admission).getReason();
        String reason = switch (rejection) {
            case NOT_CONNECTED -> HubBundles.CommandResult.REASON_NOT_CONNECTED;
            case READING_BACK -> HubBundles.CommandResult.REASON_READING_BACK;
            case ADAPTIVE_NOT_READY -> HubBundles.CommandResult.REASON_ADAPTIVE_NOT_READY;
            case MODE_WHILE_ADAPTIVE -> HubBundles.CommandResult.REASON_MODE_WHILE_ADAPTIVE;
            case NOT_ALLOWED -> (id == ControlCommands.MODE && !valueList.isEmpty() && valueList.get(0) == 1
                && !ControlCommands.Companion.isOffModeAllowed(controlsListMap))
                ? HubBundles.CommandResult.REASON_OFF_MODE_DISABLED
                : HubBundles.CommandResult.REASON_NOT_ALLOWED;
        };
        return new HubBundles.CommandResult(HubBundles.CommandResult.REJECTED, id, 0L, gen, reason);
    }

    long generation() {
        synchronized (lock) { return generation; }
    }

    boolean isSessionConnected() {
        synchronized (stateLock) { return sessionConnected; }
    }

    String model() {
        synchronized (stateLock) { return sessionModel; }
    }

    String firmware() {
        synchronized (stateLock) { return sessionFirmware; }
    }

    Integer controlFirstValue(int id) {
        synchronized (stateLock) {
            int[] values = lastControls.get(id);
            return values != null && values.length > 0 ? values[0] : null;
        }
    }

    boolean writeRaw(long expectedGeneration, byte[] packet) {
        if (packet == null) return false;
        BluetoothSocket socket;
        synchronized (lock) {
            if (closed || !enabled || (expectedGeneration > 0L && expectedGeneration != generation)) return false;
            socket = activeSocket;
        }
        if (socket == null) return false;
        try {
            synchronized (socket) {
                OutputStream out = socket.getOutputStream();
                out.write(packet);
                out.flush();
            }
            return true;
        } catch (IOException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Host AACP raw write failed: " + error.getMessage());
            return false;
        }
    }

    void requestReadbackRestart(long expectedGeneration) {
        BluetoothSocket toClose;
        long gen;
        synchronized (lock) {
            if (expectedGeneration > 0L && expectedGeneration != generation) return;
            toClose = activeSocket;
            gen = generation;
        }
        restartForReadback(toClose, socketSessionSeq.get(), gen, "state");
    }

    private void restartForReadback(BluetoothSocket socket, long session, long gen, String reason) {
        final long until = SystemClock.elapsedRealtime() + ControlCommands.READBACK_WINDOW_MS;
        synchronized (lock) {
            if (closed || !enabled || gen != generation || socket == null || activeSocket != socket) return;
            boolean armed = commands.prepareReadback(session, () -> {
                synchronized (stateLock) {
                    if (!sessionConnected || !audioLink.getCanOpen()) return false;
                    controlRefreshUntil = until;
                    return true;
                }
            });
            if (!armed) return;
            watchdogs.schedule(() -> expireReadbackWindow(until, gen),
                ControlCommands.READBACK_WINDOW_MS, TimeUnit.MILLISECONDS);
            reconnectRequested = true;
            lock.notifyAll();
        }
        DiagnosticLog.i(TAG, "Host AACP reopening channel for " + reason + " readback");
        emitSnapshot(gen);
        closeQuietly(socket);
    }

    void close() {
        BluetoothSocket toClose;
        BluetoothProfile proxy;
        BroadcastReceiver reg;
        Thread reader;
        Thread writer;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            enabled = false;
            generation++;
            toClose = activeSocket;
            activeSocket = null;
            proxy = a2dpProxy;
            a2dpProxy = a2dpService = null;
            reg = receiver;
            receiver = null;
            reader = readerWorker;
            writer = writerWorker;
            readerWorker = null;
            writerWorker = null;
            lock.notifyAll();
        }
        resetCommandState();
        closeQuietly(toClose);
        if (reg != null) {
            try { context.unregisterReceiver(reg); } catch (IllegalArgumentException ignored) {}
        }
        if (proxy != null) closeProfile(proxy);
        watchdogs.shutdownNow();
        if (reader != null) reader.interrupt();
        if (writer != null) writer.interrupt();
    }

    private void resetCommandState() {
        outbox.clear();
        commands.opened();
        commands.disconnected(preserve -> Unit.INSTANCE);
        pendingIds.clear();
        pendingValues.clear();
        synchronized (stateLock) {
            sessionConnected = false;
            controlRefreshUntil = 0L;
            lastControls.clear();
            lastEqualizer = null;
            adaptiveTarget = -1;
            lastWearPrimary = -1;
            lastWearSecondary = -1;
            lastWearCount = -1;
            sessionModel = "";
            sessionName = "";
            sessionFirmware = "";
        }
    }

    private void writeLoop() {
        while (true) {
            QueuedCommand item;
            try {
                item = outbox.take();
            } catch (InterruptedException interrupted) {
                return;
            }
            ControlCommands.Command cmd = item.command;
            long gen = item.generation;

            boolean staleGeneration;
            BluetoothSocket socket;
            synchronized (lock) {
                staleGeneration = closed || !enabled || gen != generation;
                socket = activeSocket;
            }
            if (staleGeneration) {
                commands.complete(cmd);
                continue;
            }

            Map<Integer, List<Integer>> snapshotControls;
            synchronized (stateLock) {
                snapshotControls = toListMap(lastControls);
            }
            ControlCommands.Send sendState = commands.beforeSend(cmd, snapshotControls);
            if (sendState == ControlCommands.Send.NOT_ADAPTIVE) {
                emitSnapshot(gen);
                listener.onCommandResult(new HubBundles.CommandResult(HubBundles.CommandResult.REJECTED,
                    cmd.getId(), cmd.getToken(), gen, HubBundles.CommandResult.REASON_NOT_ADAPTIVE));
                continue;
            }
            if (sendState != ControlCommands.Send.SEND) {
                emitSnapshot(gen);
                continue;
            }

            if (socket == null) {
                commands.complete(cmd);
                emitSnapshot(gen);
                listener.onCommandResult(new HubBundles.CommandResult(HubBundles.CommandResult.FAILED,
                    cmd.getId(), cmd.getToken(), gen, HubBundles.CommandResult.REASON_NOT_CONNECTED));
                continue;
            }

            try {
                boolean isEq = cmd.getId() == ControlCommands.EQUALIZER;
                byte[] packet = isEq
                    ? Aacp.INSTANCE.equalizer(cmd.getValues())
                    : Aacp.INSTANCE.control(cmd.getId(), cmd.getValues());
                long writtenSession = socketSessionSeq.get();
                synchronized (socket) {
                    OutputStream out = socket.getOutputStream();
                    out.write(packet);
                    out.flush();
                }
                DiagnosticLog.i(TAG, (isEq ? "Host AACP equalizer write: values="
                    : "Host AACP control write: id=0x" + Integer.toHexString(cmd.getId()) + " values=")
                    + cmd.getValues() + " token=" + cmd.getToken() + " session=" + writtenSession);

                if (!commands.sent(cmd)) {
                    emitSnapshot(gen);
                    continue;
                }

                final BluetoothSocket targetSocket = socket;
                watchdogs.schedule(() -> handleReadbackTimeout(cmd, targetSocket, writtenSession, gen),
                    ControlCommands.READBACK_AFTER_MS, TimeUnit.MILLISECONDS);
                watchdogs.schedule(() -> handleConfirmTimeout(cmd, gen),
                    ControlCommands.CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (IOException | RuntimeException error) {
                commands.complete(cmd);
                emitSnapshot(gen);
                DiagnosticLog.w(TAG, "Host AACP control write failed: " + error.getMessage());
                listener.onCommandResult(new HubBundles.CommandResult(HubBundles.CommandResult.FAILED,
                    cmd.getId(), cmd.getToken(), gen, HubBundles.CommandResult.REASON_SEND_FAILED));
            }
        }
    }

    private void handleReadbackTimeout(ControlCommands.Command cmd, BluetoothSocket targetSocket,
            long writtenSession, long gen) {
        if (!commands.claimReadback(cmd)) return;
        try {
            restartForReadback(targetSocket, writtenSession, gen, "setting (token=" + cmd.getToken() + ")");
        } finally {
            watchdogs.schedule(commands::releaseReadback, 1_000L, TimeUnit.MILLISECONDS);
        }
    }

    private void expireReadbackWindow(long until, long gen) {
        boolean cleared = false;
        synchronized (stateLock) {
            if (controlRefreshUntil == until) {
                controlRefreshUntil = 0L;
                lastControls.clear();
                lastEqualizer = null;
                cleared = true;
            }
        }
        if (cleared) emitSnapshot(gen);
    }

    private void handleConfirmTimeout(ControlCommands.Command cmd, long gen) {
        if (!commands.complete(cmd)) return;
        synchronized (lock) {
            if (closed || !enabled || gen != generation) return;
        }
        DiagnosticLog.w(TAG, "Host AACP control timeout: id=0x" + Integer.toHexString(cmd.getId())
            + " values=" + cmd.getValues() + " token=" + cmd.getToken());
        emitSnapshot(gen);
        listener.onCommandResult(new HubBundles.CommandResult(HubBundles.CommandResult.TIMEOUT,
            cmd.getId(), cmd.getToken(), gen, HubBundles.CommandResult.REASON_TIMEOUT));
    }

    @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
        synchronized (lock) {
            if (!closed) {
                a2dpProxy = a2dpService = proxy;
                syncMediaLocked();
                return;
            }
        }
        closeProfile(proxy);
    }

    @Override public void onServiceDisconnected(int profile) {
        synchronized (lock) {
            a2dpService = null;
            if (!closed) updateAudioLocked(false, audioLink.getSco());
        }
    }

    private void closeProfile(BluetoothProfile proxy) {
        try {
            context.getSystemService(BluetoothManager.class).getAdapter()
                .closeProfileProxy(BluetoothProfile.A2DP, proxy);
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Host A2DP proxy cleanup failed", error);
        }
    }

    // Cold start can miss the original broadcast. A generic output or HFP link is not A2DP.
    private void syncMediaLocked() {
        if (!enabled || address.isEmpty() || a2dpService == null) return;
        try {
            BluetoothAdapter adapter = context.getSystemService(BluetoothManager.class).getAdapter();
            BluetoothDevice device = adapter.getRemoteDevice(address);
            boolean media = a2dpService.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED;
            updateAudioLocked(media, audioLink.getSco());
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Host A2DP snapshot unavailable", error);
        }
    }

    private void clearLinkLocked() {
        aclUp = false;
        linkedAtMs = 0L;
        audioLink.reset();
    }

    private void updateAudioLocked(boolean media, boolean sco) {
        boolean previousMedia = audioLink.getA2dp();
        if (previousMedia == media && audioLink.getSco() == sco) return;
        long gen = generation;
        boolean lost = audioLink.update(media, sco, SystemClock.uptimeMillis());
        if (audioLink.getHasAudio()) aclUp = true;
        if (audioLink.getCanOpen() && activeSocket == null) reconnectRequested = true;
        lock.notifyAll();
        if (!enabled) return;
        DiagnosticLog.i(TAG, "Host AACP audio: a2dp=" + media + ", sco=" + sco);
        if (previousMedia != media) main.post(() -> listener.onAudioReadyChanged(gen, media));
        BluetoothSocket socket = activeSocket;
        if (lost) {
            main.postDelayed(() -> releaseAfterAudioLoss(gen, socket), AacpSessionPolicy.AUDIO_LOSS_GRACE_MS);
        }
        synchronized (stateLock) {
            if (sessionConnected && lastAudioRoute != audioLink.getHasAudio()) {
                lastAudioRoute = audioLink.getHasAudio();
                main.post(() -> emitSnapshot(gen));
            }
        }
    }

    private void releaseAfterAudioLoss(long gen, BluetoothSocket socket) {
        synchronized (lock) {
            if (closed || gen != generation || (activeSocket != null && activeSocket != socket)
                    || !audioLink.shouldRelease(SystemClock.uptimeMillis())) return;
            discardReadbackLocked();
            if (activeSocket == null) return;
            activeSocket = null;
        }
        DiagnosticLog.i(TAG, "Host AACP releasing channel after audio loss");
        closeQuietly(socket);
    }

    // The reader can be between sockets when the headset switches to another device.
    private void discardReadbackLocked() {
        synchronized (stateLock) {
            if (controlRefreshUntil == 0L) return;
        }
        resetCommandState();
        if (activeSocket == null) {
            long gen = generation;
            main.post(() -> listener.onDisconnected(gen));
        }
    }

    private void handleBroadcast(Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        synchronized (lock) {
            if (closed) return;
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    syncMediaLocked();
                    reconnectRequested = true;
                    lock.notifyAll();
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    disconnectLinkLocked();
                }
                return;
            }

            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            String target = address;
            long gen = generation;
            if (device == null || target.isEmpty() || !target.equalsIgnoreCase(device.getAddress())) return;
            if ((BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action))
                    && intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
                        == BluetoothDevice.TRANSPORT_LE) return;
            if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                if (bond == BluetoothDevice.BOND_NONE) {
                    generation++;
                    disconnectLinkLocked();
                    resetCommandState();
                    main.post(() -> listener.onBondLost(gen, target));
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                aclUp = true;
                linkedAtMs = SystemClock.elapsedRealtime();
                if (activeSocket == null) reconnectRequested = true;
                lock.notifyAll();
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                disconnectLinkLocked();
            } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                updateAudioLocked(state == BluetoothProfile.STATE_CONNECTED, audioLink.getSco());
            } else if (BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothHeadset.STATE_AUDIO_DISCONNECTED);
                updateAudioLocked(audioLink.getA2dp(), state == BluetoothHeadset.STATE_AUDIO_CONNECTED);
            } else if (BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                    && intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_DISCONNECTED) {
                updateAudioLocked(audioLink.getA2dp(), false);
            }
        }
    }

    private void disconnectLinkLocked() {
        long gen = generation;
        if (enabled && audioLink.getA2dp()) main.post(() -> listener.onAudioReadyChanged(gen, false));
        clearLinkLocked();
        discardReadbackLocked();
        BluetoothSocket socket = activeSocket;
        activeSocket = null;
        lock.notifyAll();
        closeQuietly(socket);
    }

    private AacpSessionPolicy.GateDecision confirmTransport(BluetoothDevice device) {
        BluetoothProfile profile;
        synchronized (lock) { profile = a2dpService; }
        boolean media = false;
        boolean classic = false;
        try {
            media = profile != null && profile.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED;
            classic = device.isConnected(BluetoothDevice.TRANSPORT_BREDR);
        } catch (RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "Host AACP transport check unavailable", error);
        }
        return AacpSessionPolicy.INSTANCE.confirmTransport(classic, media);
    }

    private void runLoop() {
        int attempts = 0;
        int silentRetries = 0;
        long reopenAtMs = 0L;
        while (true) {
            boolean currentEnabled;
            String target;
            long gen;
            boolean currentAcl;
            boolean mediaReady;
            long currentLinkedAt;

            synchronized (lock) {
                while (!closed && (!enabled || address.isEmpty())) {
                    attempts = 0;
                    silentRetries = 0;
                    try { lock.wait(); } catch (InterruptedException ignored) { return; }
                }
                if (closed) return;
                currentEnabled = enabled;
                reconnectRequested = false;
                target = address;
                gen = generation;
                currentAcl = aclUp;
                mediaReady = audioLink.getCanOpen();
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
                } catch (RuntimeException ignored) {}
            }

            AudioManager audio = context.getSystemService(AudioManager.class);
            boolean inCall = audio != null && audio.getMode() != AudioManager.MODE_NORMAL;
            boolean competing = hasCompetingOutput(audio, target);

            AacpSessionPolicy.GateDecision decision = AacpSessionPolicy.INSTANCE.evaluateGate(
                new AacpSessionPolicy.GateInput(currentEnabled, !target.isEmpty(), bonded, btEnabled,
                    currentAcl, mediaReady, currentLinkedAt, SystemClock.elapsedRealtime(), competing, inCall,
                    reopenAtMs));

            if (decision.getGate() == AacpSessionPolicy.Gate.CONNECT) decision = confirmTransport(device);
            if (decision.getGate() != AacpSessionPolicy.Gate.CONNECT) {
                waitGate(gen, decision);
                continue;
            }

            synchronized (lock) {
                if (closed || gen != generation || !audioLink.getCanOpen()) continue;
                reconnectRequested = false;
            }
            boolean wasSilent = runSession(adapter, device, target, gen, silentRetries);
            // Even a pending readback or a wake arriving during teardown must pass this deadline.
            reopenAtMs = SystemClock.elapsedRealtime() + AacpSessionPolicy.REOPEN_SETTLE_MS;

            boolean immediateReadback;
            synchronized (stateLock) {
                immediateReadback = controlRefreshUntil > SystemClock.elapsedRealtime();
            }

            boolean externalWake;
            synchronized (lock) {
                if (closed || gen != generation || !enabled || !audioLink.getCanOpen()) {
                    attempts = 0;
                    silentRetries = 0;
                    continue;
                }
                if (immediateReadback) {
                    reconnectRequested = false;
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
            long gen, int silentRetries) {
        BluetoothSocket socket = null;
        ScheduledFuture<?> connectTimeout = null;
        ScheduledFuture<?> silentWatchdog = null;
        final AtomicBoolean receivedAny = new AtomicBoolean(false);
        final AtomicBoolean settled = new AtomicBoolean(false);
        final AtomicBoolean wasSilent = new AtomicBoolean(false);
        String lastCardFlags = null;

        try {
            AirCoreGuard.releaseRomSession(device);
            socket = HostClassicTransport.create(adapter, device);
            synchronized (lock) {
                if (closed || !enabled || gen != generation || !audioLink.getCanOpen()) return false;
                activeSocket = socket;
            }
            final BluetoothSocket connectingSocket = socket;
            connectTimeout = watchdogs.schedule(() -> {
                if (!connectingSocket.isConnected()) closeQuietly(connectingSocket);
            }, AacpSessionPolicy.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            socket.connect();
            connectTimeout.cancel(false);

            synchronized (lock) {
                if (closed || !enabled || gen != generation || activeSocket != socket
                        || !audioLink.getCanOpen()) return false;
            }
            long socketSession = socketSessionSeq.incrementAndGet();
            boolean wasReadback = commands.opened();
            synchronized (stateLock) {
                sessionConnected = true;
                lastAudioRoute = true;
                if (!wasReadback || controlRefreshUntil <= SystemClock.elapsedRealtime()) {
                    lastControls.clear();
                    lastEqualizer = null;
                    controlRefreshUntil = 0L;
                }
            }
            DiagnosticLog.i(TAG, "Host AACP L2CAP channel connected (session=" + socketSession
                + (wasReadback ? ", readback" : "") + ")");
            listener.onConnected(gen, true, true, wasReadback);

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
                    if (packet.length >= 6 && (packet[4] & 0xff) == 0x17) {
                        listener.onMotionPacket(gen, packet);
                        continue;
                    }
                    Event event = Aacp.INSTANCE.decode(packet);
                    if (event == null) continue;
                    if (event instanceof Event.Information info) {
                        if (!settled.getAndSet(true)) silentWatchdog.cancel(false);
                        synchronized (stateLock) {
                            sessionModel = info.getModel();
                            sessionName = info.getName();
                            sessionFirmware = info.getFirmware();
                        }
                        DiagnosticLog.i(TAG, "Host AACP info: model=" + info.getModel() + " firmware=" + info.getFirmware());
                        emitSnapshot(gen);
                    } else if (event instanceof Event.Control ctrl) {
                        if (!settled.getAndSet(true)) silentWatchdog.cancel(false);
                        List<Integer> raw = ctrl.getValue();
                        int[] values = new int[raw.size()];
                        for (int i = 0; i < raw.size(); i++) values[i] = raw.get(i);
                        int[] previous;
                        synchronized (stateLock) {
                            previous = lastControls.put(ctrl.getId(), values);
                            if (commands.endsReadback(ctrl.getId(), socketSession)) {
                                controlRefreshUntil = 0L;
                            }
                        }
                        if (ctrl.getId() == 0x0d && values.length > 0 && !Arrays.equals(previous, values)) {
                            DiagnosticLog.i(HostConversation.TAG, "Listening mode 0x0D value=" + values[0]
                                + " socketSession=" + socketSession);
                        }
                        if (ctrl.getId() == MotionCodec.OWNERSHIP_CONTROL && values.length > 0) {
                            listener.onMotionOwner(gen, values[0]);
                        }
                        ControlCommands.Report report = commands.onControl(ctrl.getId(), raw);
                        if (report.getExpected() != null && report.getMatched()) {
                            ControlCommands.Command matchedCmd = report.getExpected();
                            DiagnosticLog.i(TAG, "Host AACP control confirmed: id=0x"
                                + Integer.toHexString(ctrl.getId()) + " values=" + raw
                                + " token=" + matchedCmd.getToken() + " session=" + socketSession);
                            emitSnapshot(gen);
                            listener.onCommandResult(new HubBundles.CommandResult(HubBundles.CommandResult.CONFIRMED,
                                ctrl.getId(), matchedCmd.getToken(), gen, HubBundles.CommandResult.REASON_NONE));
                        } else {
                            emitSnapshot(gen);
                        }
                    } else if (event instanceof Event.Equalizer eq) {
                        if (!settled.getAndSet(true)) silentWatchdog.cancel(false);
                        int[] eqValues = new int[] {eq.getState(), eq.getLow(), eq.getMid(), eq.getHigh()};
                        List<Integer> eqList = Arrays.asList(eq.getState(), eq.getLow(), eq.getMid(), eq.getHigh());
                        synchronized (stateLock) {
                            lastEqualizer = eqValues;
                        }
                        ControlCommands.Report report = commands.onEqualizer(eqList);
                        if (report.getExpected() != null && report.getMatched()) {
                            ControlCommands.Command matchedCmd = report.getExpected();
                            DiagnosticLog.i(TAG, "Host AACP equalizer confirmed: values=" + eqList
                                + " token=" + matchedCmd.getToken() + " session=" + socketSession);
                            emitSnapshot(gen);
                            listener.onCommandResult(new HubBundles.CommandResult(HubBundles.CommandResult.CONFIRMED,
                                ControlCommands.EQUALIZER, matchedCmd.getToken(), gen, HubBundles.CommandResult.REASON_NONE));
                        } else {
                            emitSnapshot(gen);
                        }
                    } else if (event instanceof Event.Batteries bats) {
                        listener.onBatteries(gen, bats.getValues());
                    } else if (event instanceof Event.Wearing wear) {
                        synchronized (stateLock) {
                            lastWearPrimary = wear.getPrimary().getWire();
                            lastWearSecondary = wear.getSecondary().getWire();
                            lastWearCount = wear.getInEarCount();
                        }
                        listener.onWearing(gen, target, wear);
                        emitSnapshot(gen);
                    } else if (event instanceof Event.Keys keys) {
                        listener.onKeys(gen, target, keys.getValues());
                    } else if (event instanceof Event.Conversation conv) {
                        listener.onConversation(gen, target, conv);
                    } else if (event instanceof Event.AudioSource src) {
                        DiagnosticLog.i(TAG, "Host AACP audio source: " + src.getState());
                        listener.onAudioSource(gen, src.getState());
                    } else if (event instanceof Event.CardStatus card) {
                        String flags = card.getFlags().toString();
                        if (!flags.equals(lastCardFlags)) {
                            lastCardFlags = flags;
                            DiagnosticLog.i(TAG, "Host AACP card status: " + flags);
                        }
                    } else if (event instanceof Event.Unknown unk) {
                        if (unk.getOpcode() == 0x4b) {
                            DiagnosticLog.w(HostConversation.TAG, "Unsupported 0x4B frame length=" + unk.getLength()
                                + " socketSession=" + socketSession);
                        } else if (seenUnknownOpcodes.add(unk.getOpcode())) {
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
                if (socket != null && activeSocket == socket) {
                    activeSocket = null;
                    reconnectRequested = false;
                }
            }
            closeQuietly(socket);
            final AtomicBoolean preserved = new AtomicBoolean(false);
            commands.disconnected(preserve -> {
                synchronized (stateLock) {
                    sessionConnected = false;
                    adaptiveTarget = -1;
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                    pendingValues.remove(ControlCommands.ADAPTIVE);
                    boolean activeReadback = preserve && controlRefreshUntil > SystemClock.elapsedRealtime();
                    preserved.set(activeReadback);
                    if (!activeReadback) {
                        controlRefreshUntil = 0L;
                        lastControls.clear();
                        lastEqualizer = null;
                        lastWearPrimary = -1;
                        lastWearSecondary = -1;
                        lastWearCount = -1;
                        pendingIds.clear();
                        pendingValues.clear();
                    }
                }
                return Unit.INSTANCE;
            });
            if (preserved.get()) {
                emitSnapshot(gen);
            } else {
                listener.onDisconnected(gen);
            }
        }
        return wasSilent.get();
    }

    private void emitSnapshot(long gen) {
        boolean conn;
        String model;
        String name;
        String firmware;
        Map<Integer, int[]> controlsCopy;
        int[] eqCopy;
        int[] pendingCopy;
        Map<Integer, Integer> pendingValuesCopy;
        int adaptiveCopy;
        long refreshUntil;
        int wearPrimary;
        int wearSecondary;
        int wear;
        boolean audioRoute;
        synchronized (stateLock) {
            conn = sessionConnected;
            model = sessionModel;
            name = sessionName;
            firmware = sessionFirmware;
            controlsCopy = copyControls(lastControls);
            eqCopy = lastEqualizer == null ? null : lastEqualizer.clone();
            pendingCopy = toPendingArray();
            pendingValuesCopy = new LinkedHashMap<>(pendingValues);
            adaptiveCopy = adaptiveTarget;
            refreshUntil = controlRefreshUntil;
            wearPrimary = lastWearPrimary;
            wearSecondary = lastWearSecondary;
            wear = lastWearCount;
            audioRoute = lastAudioRoute;
        }
        listener.onSnapshot(gen, conn, model, name, firmware, controlsCopy, eqCopy,
            pendingCopy, pendingValuesCopy, adaptiveCopy, refreshUntil, wearPrimary, wearSecondary, wear, audioRoute);
    }

    private int[] toPendingArray() {
        List<Integer> list = new ArrayList<>(pendingIds);
        Collections.sort(list);
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    private static Map<Integer, int[]> copyControls(Map<Integer, int[]> source) {
        Map<Integer, int[]> copy = new LinkedHashMap<>();
        for (Map.Entry<Integer, int[]> entry : source.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().clone());
        }
        return copy;
    }

    private static Map<Integer, List<Integer>> toListMap(Map<Integer, int[]> source) {
        Map<Integer, List<Integer>> out = new LinkedHashMap<>();
        for (Map.Entry<Integer, int[]> entry : source.entrySet()) {
            int[] arr = entry.getValue();
            List<Integer> list = new ArrayList<>(arr.length);
            for (int v : arr) list.add(v);
            out.put(entry.getKey(), list);
        }
        return out;
    }

    private static List<Integer> toEqList(int[] eq) {
        if (eq == null) return null;
        List<Integer> out = new ArrayList<>(eq.length);
        for (int v : eq) out.add(v);
        return out;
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
