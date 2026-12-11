package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.Aacp;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.MotionCalibration;
import com.hyper.podsrx.protocol.MotionCodec;
import com.hyper.podsrx.protocol.MotionServiceDiscovery;
import com.hyper.podsrx.protocol.Quaternion;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Host-owned dynamic head tracking, 3-axis calibration, and recenter controller running inside
 * {@code com.xiaomi.bluetooth}. Consumes RTBuddy motion packets directly from {@link HostAacpSession}
 * and drives {@link SpatialHost} without waking or depending on the App process.
 */
final class HostHeadTracking {
    private static final String TAG = "HyperPods-X";
    private static final String PREFS_NAME = "hyperpods_spatial_calibration";
    private static final long MOTION_TIMEOUT_MS = 2500L;
    private static final long DISCOVERY_IDLE_LIMIT_MS = 300_000L;
    private static final long DESCRIPTOR_TIMEOUT_MS = 2_000L;
    private static final long OWNER_TIMEOUT_MS = 1_200L;
    private static final long OWNED_DESCRIPTOR_TIMEOUT_MS = 1_800L;
    private static final long FIRST_POSE_TIMEOUT_MS = 4_000L;

    interface Listener {
        void onMotionStateChanged(boolean urgent);
    }

    private static final class PoseSample {
        final long captured;
        final float[] vector;

        PoseSample(long captured, float[] vector) {
            this.captured = captured;
            this.vector = vector;
        }
    }

    private final Context context;
    private final HostAacpSession session;
    private final Listener listener;
    private final AudioManager audio;
    private final SharedPreferences calibrationPrefs;
    private final ExecutorService motionWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "HyperPods-HostMotion");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService poseWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "HyperPods-HostPose");
        t.setDaemon(true);
        return t;
    });
    private final AtomicReference<PoseSample> pendingPose = new AtomicReference<>();
    private final Object lock = new Object();

    private boolean closed;
    private boolean hostOwned;
    private String boundAddress = "";
    private String boundModel = "";
    private String boundFirmware = "";
    private boolean connected;
    private long sessionGeneration;

    private boolean active;
    private boolean forwarding;
    private boolean stopping;
    private boolean trackingRequested;
    private boolean trackingStarting;
    private boolean calibrationMode;
    private boolean calibrationPreparing;
    private boolean collecting;
    private int calibrationStep;
    private int noticeCode = HubBundles.SPATIAL_NOTICE_NONE;
    private String noticeDetail = "";

    private long operation;
    private long activeGeneration;
    private int requestSequence = 1024;
    private int profileService = 16;
    private MotionServiceDiscovery discovery = new MotionServiceDiscovery();
    private boolean ownerConfirmed;
    private boolean acceptingPoses;
    private boolean ownershipTouched;
    private Integer ownershipBefore;

    private MotionCalibration calibration = new MotionCalibration();
    private List<Double> matrix;
    private Quaternion neutral;
    private Quaternion latest;
    private long latestAt;
    private long poseSeq = -1L;
    private long startedAt;
    private long rateAt;
    private int rateCount;
    private int packets;
    private int poses;
    private int rate;
    private boolean poseDrainScheduled;

    HostHeadTracking(Context context, HostAacpSession session, Listener listener) {
        this.context = context;
        this.session = session;
        this.listener = listener;
        this.audio = context.getSystemService(AudioManager.class);
        this.calibrationPrefs = context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    void configure(boolean hostOwned, String address, String model, String firmware,
            boolean connected, long generation) {
        boolean shouldStop = false;
        boolean changed = false;
        synchronized (lock) {
            if (closed) return;
            String nextAddr = address == null ? "" : address;
            String nextModel = model == null ? "" : model;
            String nextFw = firmware == null ? "" : firmware;
            boolean addrChanged = !boundAddress.equalsIgnoreCase(nextAddr);
            boolean wasActive = active || forwarding || trackingRequested || calibrationMode;
            this.hostOwned = hostOwned;
            this.boundAddress = nextAddr;
            this.boundModel = nextModel;
            this.boundFirmware = nextFw;
            this.connected = connected;
            this.sessionGeneration = generation;
            if (!calibrationMode) {
                changed |= reloadCalibrationLocked();
            }
            if (wasActive && (!hostOwned || !connected || addrChanged)) {
                shouldStop = true;
            }
        }
        if (shouldStop) {
            stopMotion(hostOwned ? HubBundles.SPATIAL_NOTICE_TRACKING_STOPPED : HubBundles.SPATIAL_NOTICE_NONE, "");
        } else if (changed) {
            listener.onMotionStateChanged(true);
        }
    }

    void syncCalibration(String address, String model, String firmware, double[] incoming) {
        if (incoming == null || incoming.length != 9) return;
        for (double v : incoming) {
            if (!Double.isFinite(v)) return;
        }
        String addr = address == null ? "" : address;
        String mod = model == null ? "" : model;
        String fw = firmware == null ? "" : firmware;
        if (addr.isEmpty() || mod.isEmpty() || fw.isEmpty()) return;
        boolean changed = false;
        synchronized (lock) {
            if (closed) return;
            List<Double> existing = readStoredMatrix(addr, mod, fw);
            if (existing != null) return;
            saveStoredMatrix(addr, mod, fw, incoming);
            if (addr.equalsIgnoreCase(boundAddress) && mod.equals(boundModel) && fw.equals(boundFirmware)) {
                List<Double> next = toList(incoming);
                boolean wasCal = matrix != null;
                matrix = next;
                calibrationStep = 3;
                changed = !wasCal;
            }
        }
        if (changed) {
            DiagnosticLog.i(TAG, "Synced App spatial calibration to host for " + mod);
            listener.onMotionStateChanged(true);
        }
    }

    boolean startTracking() {
        long opGen;
        String addr;
        synchronized (lock) {
            if (closed || !hostOwned) return false;
            if (trackingRequested || forwarding) return true;
            if (stopping || calibrationMode) return false;
            reloadCalibrationLocked();
            if (matrix == null) {
                setNoticeLocked(HubBundles.SPATIAL_NOTICE_CALIBRATE_FIRST, "");
                listener.onMotionStateChanged(true);
                return false;
            }
            if (!connected || !session.isSessionConnected()) {
                setNoticeLocked(HubBundles.SPATIAL_NOTICE_CONNECT_AND_WEAR_BOTH, "");
                listener.onMotionStateChanged(true);
                return false;
            }
            trackingRequested = true;
            trackingStarting = true;
            setNoticeLocked(HubBundles.SPATIAL_NOTICE_NONE, "");
            opGen = ++operation;
            addr = boundAddress;
            beginMotionLocked();
        }
        listener.onMotionStateChanged(true);
        motionWorker.execute(() -> runMotionWorkflow(opGen, addr, true));
        return true;
    }

    void beginCalibration() {
        long opGen;
        String addr;
        synchronized (lock) {
            if (closed || !hostOwned) return;
            if (stopping || trackingRequested || forwarding || calibrationMode) return;
            if (!connected || !session.isSessionConnected()) {
                setNoticeLocked(HubBundles.SPATIAL_NOTICE_CONNECT_AND_WEAR_BOTH, "");
                listener.onMotionStateChanged(true);
                return;
            }
            calibration = new MotionCalibration();
            calibrationMode = true;
            calibrationPreparing = true;
            calibrationStep = 0;
            collecting = false;
            setNoticeLocked(HubBundles.SPATIAL_NOTICE_NONE, "");
            opGen = ++operation;
            addr = boundAddress;
            beginMotionLocked();
        }
        listener.onMotionStateChanged(true);
        motionWorker.execute(() -> runMotionWorkflow(opGen, addr, false));
    }

    void calibrateStep() {
        boolean finishSaved = false;
        boolean changed = false;
        synchronized (lock) {
            if (closed || !calibrationMode || calibrationPreparing || forwarding) return;
            if (!active || latest == null || SystemClock.elapsedRealtime() - latestAt > 250L) {
                setNoticeLocked(HubBundles.SPATIAL_NOTICE_KEEP_CONNECTED, "");
                listener.onMotionStateChanged(true);
                return;
            }
            setNoticeLocked(HubBundles.SPATIAL_NOTICE_NONE, "");
            if (!collecting) {
                calibration.begin(latest);
                collecting = true;
                changed = true;
            } else {
                if (!calibration.finish()) {
                    collecting = false;
                    setNoticeLocked(HubBundles.SPATIAL_NOTICE_CALIBRATION_INSUFFICIENT, "");
                    changed = true;
                } else {
                    List<Double> replacement = calibration.matrix();
                    if (replacement != null) {
                        matrix = replacement;
                        saveStoredMatrix(boundAddress, boundModel, boundFirmware, toArray(replacement));
                        collecting = false;
                        calibrationStep = calibration.getProgress();
                        finishSaved = true;
                    } else if (calibration.getProgress() == 3) {
                        calibration = new MotionCalibration();
                        collecting = false;
                        calibrationStep = 0;
                        setNoticeLocked(HubBundles.SPATIAL_NOTICE_CALIBRATION_INCONSISTENT, "");
                        changed = true;
                    } else {
                        collecting = false;
                        calibrationStep = calibration.getProgress();
                        changed = true;
                    }
                }
            }
        }
        if (finishSaved) {
            stopMotion(HubBundles.SPATIAL_NOTICE_CALIBRATION_SAVED, "");
        } else if (changed) {
            listener.onMotionStateChanged(true);
        }
    }

    void cancelCalibration() {
        synchronized (lock) {
            if (!calibrationMode) return;
        }
        stopMotion(HubBundles.SPATIAL_NOTICE_CALIBRATION_CANCELLED, "");
        synchronized (lock) {
            calibration = new MotionCalibration();
            reloadCalibrationLocked();
        }
        listener.onMotionStateChanged(true);
    }

    void recenter() {
        synchronized (lock) {
            if (!forwarding || latest == null || SystemClock.elapsedRealtime() - latestAt > 250L) return;
            neutral = latest;
            setNoticeLocked(HubBundles.SPATIAL_NOTICE_RECENTERED, "");
        }
        listener.onMotionStateChanged(true);
    }

    void stopIfActive(int reasonNotice) {
        boolean hadWork;
        synchronized (lock) {
            hadWork = active || forwarding || trackingRequested || calibrationMode;
        }
        if (hadWork) {
            stopMotion(reasonNotice, "");
        }
    }

    void onCompatibleLost() {
        synchronized (lock) {
            if (!trackingRequested && !forwarding) return;
        }
        stopMotion(HubBundles.SPATIAL_NOTICE_SYSTEM_SPATIAL_DISABLED, "");
    }

    void onTrackerStopped() {
        synchronized (lock) {
            if (!forwarding && !trackingRequested) return;
        }
        stopMotion(HubBundles.SPATIAL_NOTICE_TRACKING_STOPPED, "");
    }

    void onMotionPacket(long generation, byte[] packet) {
        if (packet == null) return;
        long packetOperation;
        int query;
        int currentService;
        boolean expectPose;
        synchronized (lock) {
            if (generation != activeGeneration || !isOpValid(operation)) return;
            packets++;
            packetOperation = operation;
            query = discovery.getQuery();
            currentService = profileService;
            expectPose = acceptingPoses;
        }
        List<MotionCodec.SensorService> descriptors = MotionCodec.INSTANCE.services(packet);
        Event.Motion motion = expectPose ? MotionCodec.INSTANCE.decode(packet, currentService) : null;
        if (descriptors.isEmpty() && motion == null) return;

        long now = SystemClock.elapsedRealtime();
        PoseSample toForward = null;
        synchronized (lock) {
            if (!isOpValid(packetOperation)) return;
            if (!descriptors.isEmpty()) {
                discovery.record(query, descriptors);
                if (discovery.hasReply()) lock.notifyAll();
            }
            if (motion == null || !acceptingPoses || currentService != profileService) return;
            Quaternion q = motion.getOrientation();
            poses++;
            rateCount++;
            latest = q;
            latestAt = now;
            if (neutral == null) neutral = q;
            if (calibrationMode && collecting) {
                calibration.sample(q);
            }
            if (forwarding) {
                List<Double> raw = neutral.inverse().times(q).rotationVector();
                List<Double> cal = matrix;
                List<Double> v = cal != null ? MotionCalibration.Companion.apply(cal, raw) : raw;
                float[] vec = new float[] {
                    v.get(0).floatValue(), v.get(1).floatValue(), v.get(2).floatValue()
                };
                toForward = new PoseSample(now, vec);
            }
            long elapsed = Math.max(1L, now - rateAt);
            rate = (int) (rateCount * 1000L / elapsed);
            lock.notifyAll();
        }
        if (toForward != null) {
            enqueuePose(toForward);
        }
    }

    void onMotionOwner(long generation, int owner) {
        synchronized (lock) {
            if (generation != activeGeneration || !isOpValid(operation)) return;
            ownerConfirmed = owner == 1;
            if (ownerConfirmed) lock.notifyAll();
        }
    }

    HubBundles.Spatial merge(HubBundles.Spatial base) {
        HubBundles.Spatial s = base == null ? HubBundles.Spatial.IDLE : base;
        synchronized (lock) {
            boolean cal = matrix != null;
            int step = cal && !calibrationMode ? 3 : calibrationStep;
            return new HubBundles.Spatial(
                s.capable, s.available, s.enabled, s.route, s.compatible, s.bridge,
                s.headAvailable, s.actualMode, s.desiredMode,
                s.nativeActive || forwarding, s.pending, s.status,
                cal, calibrationMode, calibrationPreparing, step, collecting,
                active, trackingRequested, trackingStarting, stopping,
                noticeCode, noticeDetail, packets, poses, rate);
        }
    }

    void close() {
        long gen;
        int svc;
        boolean wasActive;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            wasActive = active;
            active = false;
            forwarding = false;
            trackingRequested = false;
            trackingStarting = false;
            calibrationMode = false;
            calibrationPreparing = false;
            collecting = false;
            stopping = false;
            operation++;
            gen = activeGeneration;
            svc = profileService;
            lock.notifyAll();
        }
        pendingPose.set(null);
        if (wasActive && session.isSessionConnected()) {
            session.writeRaw(gen, MotionCodec.INSTANCE.subscription(svc, 0, nextSeq()));
        }
        SpatialHost sh = SpatialHost.current();
        if (sh != null) sh.stopTrackingLocal();
        motionWorker.shutdownNow();
        poseWorker.shutdownNow();
    }

    private void beginMotionLocked() {
        active = true;
        forwarding = false;
        stopping = false;
        activeGeneration = sessionGeneration;
        neutral = null;
        latest = null;
        latestAt = 0L;
        poses = 0;
        packets = 0;
        rate = 0;
        startedAt = SystemClock.elapsedRealtime();
        rateAt = startedAt;
        rateCount = 0;
        discovery = new MotionServiceDiscovery();
        ownerConfirmed = false;
        acceptingPoses = false;
        profileService = 16;
        ownershipTouched = false;
        ownershipBefore = null;
    }

    private void runMotionWorkflow(long opGen, String addr, boolean startTracker) {
        SpatialHost sh = SpatialHost.current();
        if (sh == null || !sh.isRouteMatched(addr) || audio == null || audio.getMode() != AudioManager.MODE_NORMAL) {
            stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_SELECT_EARBUDS_END_CALL, "");
            return;
        }
        long aacpGen = sessionGenerationOf(opGen);
        if (aacpGen < 0L) return;

        for (byte[] frame : MotionCodec.INSTANCE.rtBuddySetup()) {
            if (!isOpValid(opGen)) return;
            session.writeRaw(aacpGen, frame);
            if (!waitOp(opGen, 150L)) return;
        }
        if (!waitOp(opGen, 800L)) return;

        if (!discoverServices(opGen, aacpGen, DESCRIPTOR_TIMEOUT_MS, true)) return;

        Integer before = session.controlFirstValue(MotionCodec.OWNERSHIP_CONTROL);
        synchronized (lock) {
            if (!isOpValid(opGen)) return;
            ownershipBefore = before;
            ownerConfirmed = false;
        }
        if (before == null || before != 1) {
            boolean sent = session.writeRaw(aacpGen,
                Aacp.INSTANCE.control(MotionCodec.OWNERSHIP_CONTROL, Collections.singletonList(1)));
            synchronized (lock) {
                ownershipTouched = sent;
            }
            if (!discoverOwnedServices(opGen, aacpGen)) return;
        }

        List<Integer> candidates;
        synchronized (lock) {
            if (!isOpValid(opGen)) return;
            candidates = discovery.candidates();
        }

        for (int candidate : candidates) {
            synchronized (lock) {
                if (!isOpValid(opGen)) return;
                profileService = candidate;
                acceptingPoses = true;
            }
            if (!session.writeRaw(aacpGen, MotionCodec.INSTANCE.subscription(candidate, 20000, nextSeq()))) {
                stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_MOTION_UNAVAILABLE, "");
                return;
            }
            if (!waitOp(opGen, FIRST_POSE_TIMEOUT_MS, () -> latest != null)) return;
            synchronized (lock) {
                if (!isOpValid(opGen)) return;
                if (latest != null) break;
                acceptingPoses = false;
            }
            session.writeRaw(aacpGen, MotionCodec.INSTANCE.subscription(candidate, 0, nextSeq()));
        }

        long streamReadyMs;
        synchronized (lock) {
            if (!isOpValid(opGen)) return;
            streamReadyMs = latest == null ? -1L : SystemClock.elapsedRealtime() - startedAt;
        }
        if (streamReadyMs < 0L) {
            stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_MOTION_UNAVAILABLE, "");
            return;
        }
        DiagnosticLog.i(TAG, "Host motion stream ready after " + streamReadyMs + " ms");

        if (!startTracker) {
            synchronized (lock) {
                if (!isOpValid(opGen)) return;
                calibrationPreparing = false;
            }
            listener.onMotionStateChanged(true);
        } else {
            try {
                // Ensure Fixed/Compatible prerequisite is active before starting virtual HID tracker.
                sh.setFixedLocal(addr, true);
                synchronized (lock) {
                    if (!isOpValid(opGen) || latest == null) return;
                    neutral = latest;
                    poseSeq = -1L;
                }
                sh.startTrackingLocal(addr);
                synchronized (lock) {
                    if (!isOpValid(opGen)) {
                        // Cancelled mid-start: cleanup handled by stopMotion.
                        return;
                    }
                    forwarding = true;
                    trackingStarting = false;
                }
                listener.onMotionStateChanged(true);
            } catch (Throwable error) {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                String msg = cause.getMessage();
                stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_ENABLE_FAILED, msg == null ? "" : msg);
                return;
            }
        }

        while (isOpValidSync(opGen)) {
            if (!waitOp(opGen, 1000L)) return;
            long now = SystemClock.elapsedRealtime();
            boolean streamDead;
            boolean idleExpired;
            synchronized (lock) {
                streamDead = now - latestAt > MOTION_TIMEOUT_MS;
                idleExpired = !forwarding && (now - startedAt > DISCOVERY_IDLE_LIMIT_MS);
            }
            if (streamDead) {
                stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_MOTION_INTERRUPTED, "");
                return;
            }
            if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL) {
                stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_SELECT_EARBUDS_END_CALL, "");
                return;
            }
            if (idleExpired) {
                stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_TRACKING_STOPPED, "");
                return;
            }
        }
    }

    private boolean discoverServices(long opGen, long aacpGen, long timeoutMs, boolean required) {
        synchronized (lock) {
            if (!isOpValid(opGen)) return false;
            discovery.beginQuery();
        }
        boolean sent = session.writeRaw(aacpGen, MotionCodec.INSTANCE.descriptorRequest(nextSeq()));
        if (!sent && required) {
            stopIfStillOp(opGen, HubBundles.SPATIAL_NOTICE_ENABLE_FAILED, "");
            return false;
        }
        return waitOp(opGen, timeoutMs, discovery::hasReply);
    }

    private boolean discoverOwnedServices(long opGen, long aacpGen) {
        long fallbackAt = SystemClock.elapsedRealtime() + OWNER_TIMEOUT_MS;
        if (!waitOp(opGen, OWNER_TIMEOUT_MS, () -> ownerConfirmed)) return false;
        long earlyReplyWindow = fallbackAt - SystemClock.elapsedRealtime();
        if (earlyReplyWindow > 0L) {
            if (!discoverServices(opGen, aacpGen, earlyReplyWindow, false)) return false;
            synchronized (lock) {
                if (discovery.hasReply()) return isOpValid(opGen);
            }
        }
        // Some firmware reports ownership before the motion descriptor becomes available.
        return discoverServices(opGen, aacpGen, OWNED_DESCRIPTOR_TIMEOUT_MS, false);
    }

    private void enqueuePose(PoseSample sample) {
        pendingPose.set(sample);
        synchronized (lock) {
            if (closed || poseDrainScheduled) return;
            poseDrainScheduled = true;
        }
        try {
            poseWorker.execute(this::drainPoses);
        } catch (RuntimeException ignored) {
            synchronized (lock) { poseDrainScheduled = false; }
        }
    }

    private void drainPoses() {
        while (true) {
            PoseSample sample = pendingPose.getAndSet(null);
            if (sample == null) {
                synchronized (lock) {
                    if (pendingPose.get() == null) {
                        poseDrainScheduled = false;
                        return;
                    }
                }
                continue;
            }
            String addr;
            long seq;
            boolean canForward;
            synchronized (lock) {
                canForward = !closed && forwarding;
                addr = boundAddress;
                seq = ++poseSeq;
            }
            if (!canForward) continue;
            SpatialHost sh = SpatialHost.current();
            if (sh == null || !sh.submitPoseLocal(addr, sample.captured, seq, sample.vector)) {
                stopMotion(HubBundles.SPATIAL_NOTICE_TRACKING_STOPPED, "");
                return;
            }
        }
    }

    private void stopIfStillOp(long opGen, int notice, String detail) {
        synchronized (lock) {
            if (closed || opGen != operation) return;
        }
        stopMotion(notice, detail);
    }

    private void stopMotion(int reasonNotice, String detail) {
        final boolean wasActive;
        final int svc;
        final long gen;
        synchronized (lock) {
            if (closed || stopping) return;
            wasActive = active;
            svc = profileService;
            gen = activeGeneration;
            operation++;
            active = false;
            acceptingPoses = false;
            forwarding = false;
            trackingRequested = false;
            trackingStarting = false;
            calibrationMode = false;
            calibrationPreparing = false;
            collecting = false;
            stopping = true;
            rate = 0;
            setNoticeLocked(reasonNotice, detail);
            lock.notifyAll();
        }
        pendingPose.set(null);
        listener.onMotionStateChanged(true);

        motionWorker.execute(() -> {
            boolean restore;
            Integer prevOwner;
            synchronized (lock) {
                // The worker may have sent the ownership request just as cancellation began.
                restore = ownershipTouched;
                prevOwner = ownershipBefore;
                ownershipTouched = false;
                ownershipBefore = null;
            }
            try {
                if (wasActive && session.isSessionConnected()) {
                    session.writeRaw(gen, MotionCodec.INSTANCE.subscription(svc, 0, nextSeq()));
                }
                SpatialHost sh = SpatialHost.current();
                if (sh != null) sh.stopTrackingLocal();
                if (restore && session.isSessionConnected()) {
                    if (prevOwner != null && prevOwner == 0) {
                        session.writeRaw(gen, Aacp.INSTANCE.control(MotionCodec.OWNERSHIP_CONTROL, Collections.singletonList(0)));
                    } else {
                        session.requestReadbackRestart(gen);
                    }
                }
            } finally {
                synchronized (lock) {
                    stopping = false;
                    lock.notifyAll();
                }
                listener.onMotionStateChanged(true);
            }
        });
    }

    private int nextSeq() {
        synchronized (lock) {
            return ++requestSequence;
        }
    }

    private long sessionGenerationOf(long opGen) {
        synchronized (lock) {
            if (!isOpValid(opGen)) return -1L;
            return activeGeneration;
        }
    }

    private boolean isOpValidSync(long opGen) {
        synchronized (lock) { return isOpValid(opGen); }
    }

    private boolean isOpValid(long opGen) {
        return !closed && hostOwned && connected && active && opGen == operation;
    }

    private boolean waitOp(long opGen, long durationMs) {
        return waitOp(opGen, durationMs, () -> false);
    }

    private boolean waitOp(long opGen, long durationMs, BooleanSupplier ready) {
        long deadline = SystemClock.elapsedRealtime() + durationMs;
        synchronized (lock) {
            while (isOpValid(opGen)) {
                if (ready.getAsBoolean()) return true;
                long rem = deadline - SystemClock.elapsedRealtime();
                if (rem <= 0L) return true;
                try { lock.wait(rem); } catch (InterruptedException ignored) { return false; }
            }
            return false;
        }
    }

    private void setNoticeLocked(int code, String detail) {
        this.noticeCode = Math.max(HubBundles.SPATIAL_NOTICE_NONE, code);
        this.noticeDetail = detail == null ? "" : detail;
    }

    private boolean reloadCalibrationLocked() {
        List<Double> next = readStoredMatrix(boundAddress, boundModel, boundFirmware);
        boolean wasCal = matrix != null;
        boolean nowCal = next != null;
        matrix = next;
        calibrationStep = nowCal ? 3 : 0;
        return wasCal != nowCal;
    }

    private List<Double> readStoredMatrix(String addr, String mod, String fw) {
        if (addr.isEmpty() || mod.isEmpty() || fw.isEmpty()) return null;
        if (!addr.equalsIgnoreCase(calibrationPrefs.getString("address", ""))
                || !mod.equals(calibrationPrefs.getString("model", ""))
                || !fw.equals(calibrationPrefs.getString("firmware", ""))) {
            return null;
        }
        String raw = calibrationPrefs.getString("matrix", null);
        if (raw == null || raw.isEmpty()) return null;
        String[] parts = raw.split(",");
        if (parts.length != 9) return null;
        List<Double> parsed = new ArrayList<>(9);
        for (String p : parts) {
            try {
                double v = Double.parseDouble(p);
                if (!Double.isFinite(v)) return null;
                parsed.add(v);
            } catch (NumberFormatException error) {
                return null;
            }
        }
        return parsed;
    }

    private void saveStoredMatrix(String addr, String mod, String fw, double[] values) {
        if (addr.isEmpty() || mod.isEmpty() || fw.isEmpty() || values == null || values.length != 9) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.ROOT, "%.9f", values[i]));
        }
        calibrationPrefs.edit()
            .putString("address", addr)
            .putString("model", mod)
            .putString("firmware", fw)
            .putString("matrix", sb.toString())
            .apply();
    }

    private static List<Double> toList(double[] arr) {
        List<Double> out = new ArrayList<>(arr.length);
        for (double v : arr) out.add(v);
        return out;
    }

    private static double[] toArray(List<Double> list) {
        double[] out = new double[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }
}
