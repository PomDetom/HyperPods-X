package com.hyper.podsrx.hook;

import android.app.PendingIntent;
import android.os.Bundle;
import android.os.IBinder;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.BatteryLedgerKt;
import com.hyper.podsrx.protocol.Reading;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only encoder and decoder of {@link HubWire} payloads, shared by the app and the hub. Readers
 * tolerate missing keys, so a field added later reads as its default from an older peer.
 */
public final class HubBundles {
    private HubBundles() {}

    /** Absent level, which a Bundle int cannot hold as null. */
    private static final int NONE = -1;

    // Batteries

    public static Bundle readings(Map<Integer, Reading> readings) {
        Bundle out = new Bundle();
        for (Map.Entry<Integer, Reading> entry : readings.entrySet()) {
            Reading r = entry.getValue();
            Bundle one = new Bundle();
            one.putInt("level", r.getLevel() == null ? NONE : r.getLevel());
            one.putBoolean("charging", r.getCharging());
            one.putBoolean("precise", r.getPrecise());
            one.putLong("updated", r.getUpdated());
            one.putBoolean("control", r.getControl());
            out.putBundle(String.valueOf(entry.getKey()), one);
        }
        return out;
    }

    public static Map<Integer, Reading> readings(Bundle in) {
        if (in == null) return Collections.emptyMap();
        Map<Integer, Reading> out = new LinkedHashMap<>();
        for (String key : in.keySet()) {
            Bundle one = in.getBundle(key);
            Integer component = parseComponent(key);
            if (one == null || component == null) continue;
            int level = one.getInt("level", NONE);
            out.put(component, new Reading(level == NONE ? null : level, one.getBoolean("charging"),
                one.getBoolean("precise"), one.getLong("updated"), one.getBoolean("control")));
        }
        return out;
    }

    public static Bundle batteries(List<Battery> batteries) {
        int size = batteries.size();
        int[] component = new int[size], level = new int[size];
        boolean[] charging = new boolean[size], connected = new boolean[size];
        for (int i = 0; i < size; i++) {
            Battery b = batteries.get(i);
            component[i] = b.getComponent();
            level[i] = b.getLevel() == null ? NONE : b.getLevel();
            charging[i] = b.getCharging();
            connected[i] = b.getConnected();
        }
        Bundle out = new Bundle();
        out.putIntArray("component", component);
        out.putIntArray("level", level);
        out.putBooleanArray("charging", charging);
        out.putBooleanArray("connected", connected);
        return out;
    }

    public static List<Battery> batteries(Bundle in) {
        if (in == null) return Collections.emptyList();
        int[] component = in.getIntArray("component"), level = in.getIntArray("level");
        boolean[] charging = in.getBooleanArray("charging"), connected = in.getBooleanArray("connected");
        if (component == null || level == null || charging == null || connected == null) return Collections.emptyList();
        int size = Math.min(Math.min(component.length, level.length), Math.min(charging.length, connected.length));
        List<Battery> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++)
            out.add(new Battery(component[i], level[i] == NONE ? null : level[i], charging[i], connected[i]));
        return out;
    }

    private static Integer parseComponent(String key) {
        try { return Integer.valueOf(key); } catch (NumberFormatException e) { return null; }
    }

    // app -> hub

    /** HELLO: the app's callback binder doubles as its liveness; the intents outlive its process. */
    public static final class Hello {
        public final int version;
        public final IBinder callback;
        public final String address;
        /** Proves the popup request came from the app; FLAG_IMMUTABLE. */
        public final PendingIntent popupCredential;
        /** Where native panel commands go. */
        public final PendingIntent controlTarget;

        public Hello(int version, IBinder callback, String address, PendingIntent popupCredential, PendingIntent controlTarget) {
            this.version = version;
            this.callback = callback;
            this.address = address == null ? "" : address;
            this.popupCredential = popupCredential;
            this.controlTarget = controlTarget;
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putInt("version", version);
            out.putBinder("callback", callback);
            out.putString("address", address);
            out.putParcelable("popupCredential", popupCredential);
            out.putParcelable("controlTarget", controlTarget);
            return out;
        }

        public static Hello from(Bundle in) {
            return new Hello(in.getInt("version", 0), in.getBinder("callback"), in.getString("address"),
                in.getParcelable("popupCredential", PendingIntent.class),
                in.getParcelable("controlTarget", PendingIntent.class));
        }
    }

    /**
     * PUSH_CONTROL: what the AACP session knows, already in the shape the native panels show.
     * It replaces every {@code panel_*} preference and {@code native_connected}.
     */
    public static final class Control {
        public final boolean connected;
        public final String model, name, firmware;
        /** The control channel's battery report, including components that dropped off. */
        public final List<Battery> batteries;
        /** Raw values of the panel controls 0x0d, 0x0a, 0x1b and 0x34 that the headset reported. */
        public final Map<Integer, int[]> controls;
        public final boolean ancPending;
        /** elapsedRealtime until which a reconnect reads the settings back; 0 when none. */
        public final long refreshUntil;
        public final boolean audioRoute, spatialEnabled, spatialAvailable, spatialPending;
        /** Earbuds in ear, or -1 before the headset reports it. */
        public final int wearCount;

        public static final int[] PANEL_CONTROLS = {0x0d, 0x0a, 0x1b, 0x34};
        public static final Control DISCONNECTED = new Control(false, "", "", "", Collections.emptyList(),
            Collections.emptyMap(), false, 0, false, false, false, false, -1);

        public Control(boolean connected, String model, String name, String firmware, List<Battery> batteries,
                Map<Integer, int[]> controls, boolean ancPending, long refreshUntil, boolean audioRoute,
                boolean spatialEnabled, boolean spatialAvailable, boolean spatialPending, int wearCount) {
            this.connected = connected;
            this.model = model == null ? "" : model;
            this.name = name == null ? "" : name;
            this.firmware = firmware == null ? "" : firmware;
            this.batteries = Collections.unmodifiableList(new ArrayList<>(batteries));
            this.controls = Collections.unmodifiableMap(new LinkedHashMap<>(controls));
            this.ancPending = ancPending;
            this.refreshUntil = refreshUntil;
            this.audioRoute = audioRoute;
            this.spatialEnabled = spatialEnabled;
            this.spatialAvailable = spatialAvailable;
            this.spatialPending = spatialPending;
            this.wearCount = wearCount;
        }

        public boolean sameContent(Control other) {
            if (other == this) return true;
            if (other == null || connected != other.connected || ancPending != other.ancPending
                    || refreshUntil != other.refreshUntil || audioRoute != other.audioRoute
                    || spatialEnabled != other.spatialEnabled || spatialAvailable != other.spatialAvailable
                    || spatialPending != other.spatialPending || wearCount != other.wearCount
                    || !model.equals(other.model) || !name.equals(other.name) || !firmware.equals(other.firmware)
                    || !batteries.equals(other.batteries) || !controls.keySet().equals(other.controls.keySet())) return false;
            for (Map.Entry<Integer, int[]> entry : controls.entrySet())
                if (!Arrays.equals(entry.getValue(), other.controls.get(entry.getKey()))) return false;
            return true;
        }

        /** First value of a panel control, or [fallback] when the headset has not reported it. */
        public int control(int id, int fallback) {
            int[] values = controls.get(id);
            return values == null || values.length == 0 ? fallback : values[0];
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putBoolean("connected", connected);
            out.putString("model", model);
            out.putString("name", name);
            out.putString("firmware", firmware);
            out.putBundle("batteries", HubBundles.batteries(batteries));
            Bundle values = new Bundle();
            for (Map.Entry<Integer, int[]> entry : controls.entrySet())
                values.putIntArray(String.valueOf(entry.getKey()), entry.getValue());
            out.putBundle("controls", values);
            out.putBoolean("ancPending", ancPending);
            out.putLong("refreshUntil", refreshUntil);
            out.putBoolean("audioRoute", audioRoute);
            out.putBoolean("spatialEnabled", spatialEnabled);
            out.putBoolean("spatialAvailable", spatialAvailable);
            out.putBoolean("spatialPending", spatialPending);
            out.putInt("wearCount", wearCount);
            return out;
        }

        public static Control from(Bundle in) {
            if (in == null) return DISCONNECTED;
            Map<Integer, int[]> controls = new LinkedHashMap<>();
            Bundle values = in.getBundle("controls");
            if (values != null) for (String key : values.keySet()) {
                Integer id = parseComponent(key);
                int[] value = values.getIntArray(key);
                if (id != null && value != null) controls.put(id, value);
            }
            return new Control(in.getBoolean("connected"), in.getString("model"), in.getString("name"),
                in.getString("firmware"), HubBundles.batteries(in.getBundle("batteries")), controls,
                in.getBoolean("ancPending"), in.getLong("refreshUntil"), in.getBoolean("audioRoute"),
                in.getBoolean("spatialEnabled"), in.getBoolean("spatialAvailable"),
                in.getBoolean("spatialPending"), in.getInt("wearCount", -1));
        }
    }

    /** PUSH_KEYS: the proximity keys for [address]; never logged, never put in preferences. */
    public static final class Keys {
        public final String address;
        /** Identity resolving key, type 1. */
        public final byte[] irk;
        /** Proximity encryption key, type 4. */
        public final byte[] enc;

        public Keys(String address, byte[] irk, byte[] enc) {
            this.address = address == null ? "" : address;
            this.irk = irk;
            this.enc = enc;
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putString("address", address);
            out.putByteArray("irk", irk);
            out.putByteArray("enc", enc);
            return out;
        }

        public static Keys from(Bundle in) {
            return new Keys(in.getString("address"), in.getByteArray("irk"), in.getByteArray("enc"));
        }
    }

    /** REQUEST_POPUP, from the preview buttons. */
    public static Bundle popupRequest(boolean preview, boolean island) {
        Bundle out = new Bundle();
        out.putBoolean("preview", preview);
        out.putBoolean("island", island);
        return out;
    }

    /** SET_ALIAS, for the currently bound Bluetooth device. */
    public static final class Alias {
        public final String address, name;

        public Alias(String address, String name) {
            this.address = address;
            this.name = name;
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putString("address", address);
            out.putString("name", name);
            return out;
        }

        public static Alias from(Bundle in) {
            return new Alias(in.getString("address", ""), in.getString("name", ""));
        }
    }

    /** SET_HOST_MODE, switching the single AACP session owner to or from the host. */
    public static final class HostMode {
        public final boolean enabled;
        public final String address;

        public HostMode(boolean enabled, String address) {
            this.enabled = enabled;
            this.address = address == null ? "" : address;
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putBoolean("enabled", enabled);
            out.putString("address", address);
            return out;
        }

        public static HostMode from(Bundle in) {
            if (in == null) return new HostMode(false, "");
            return new HostMode(in.getBoolean("enabled"), in.getString("address"));
        }
    }

    /** SUBMIT_CONTROL, sent to the host's unified ControlCommands queue. */
    public static final class CommandRequest {
        public final String address;
        public final long sessionGeneration;
        public final int id;
        public final int[] values;

        public CommandRequest(String address, long sessionGeneration, int id, int[] values) {
            this.address = address == null ? "" : address;
            this.sessionGeneration = sessionGeneration;
            this.id = id;
            this.values = values == null ? new int[0] : values.clone();
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putString("address", address);
            out.putLong("sessionGeneration", sessionGeneration);
            out.putInt("id", id);
            out.putIntArray("values", values.clone());
            return out;
        }

        public static CommandRequest from(Bundle in) {
            if (in == null) return new CommandRequest("", 0L, 0, new int[0]);
            int[] values = in.getIntArray("values");
            return new CommandRequest(in.getString("address"), in.getLong("sessionGeneration"),
                in.getInt("id"), values == null ? new int[0] : values);
        }
    }

    /** Result of SUBMIT_CONTROL or asynchronous ON_COMMAND_RESULT completion. */
    public static final class CommandResult {
        public static final int ACCEPTED = 1, CONFIRMED = 2, UNCHANGED = 3, REJECTED = 4, TIMEOUT = 5, FAILED = 6;
        public static final String REASON_NONE = "",
            REASON_NOT_CONNECTED = "not_connected",
            REASON_READING_BACK = "reading_back",
            REASON_ADAPTIVE_NOT_READY = "adaptive_not_ready",
            REASON_MODE_WHILE_ADAPTIVE = "mode_while_adaptive",
            REASON_NOT_ADAPTIVE = "not_adaptive",
            REASON_NOT_ALLOWED = "not_allowed",
            REASON_OFF_MODE_DISABLED = "off_mode_disabled",
            REASON_STALE_SESSION = "stale_session",
            REASON_ADDRESS_MISMATCH = "address_mismatch",
            REASON_SEND_FAILED = "send_failed",
            REASON_TIMEOUT = "timeout";

        public final int status;
        public final int id;
        public final long token;
        public final long sessionGeneration;
        public final String reason;

        public CommandResult(int status, int id, long token, long sessionGeneration, String reason) {
            this.status = status;
            this.id = id;
            this.token = token;
            this.sessionGeneration = sessionGeneration;
            this.reason = reason == null ? "" : reason;
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putInt("status", status);
            out.putInt("id", id);
            out.putLong("token", token);
            out.putLong("sessionGeneration", sessionGeneration);
            out.putString("reason", reason);
            return out;
        }

        public static CommandResult from(Bundle in) {
            if (in == null) return new CommandResult(FAILED, 0, 0L, 0L, REASON_NONE);
            return new CommandResult(in.getInt("status", FAILED), in.getInt("id"),
                in.getLong("token"), in.getLong("sessionGeneration"), in.getString("reason"));
        }
    }

    // hub -> app and other hosts

    public static final int LID_UNKNOWN = -1, LID_CLOSED = 0, LID_OPEN = 1;
    public static final int SCAN_OFF = 0, SCAN_LIVE = 1, SCAN_IDLE = 2;
    public static final int EAR_STATUS_DISABLED = 0, EAR_STATUS_WAITING_CONNECTION = 1,
        EAR_STATUS_WAITING_WEARING = 2, EAR_STATUS_IN_CALL = 3, EAR_STATUS_WRONG_ROUTE = 4,
        EAR_STATUS_READY = 5;

    /** SET_EAR_AUTOMATION, syncing the automatic ear detection preference to the host. */
    public static Bundle earAutomationRequest(boolean enabled) {
        Bundle out = new Bundle();
        out.putBoolean("enabled", enabled);
        return out;
    }

    /** SET_SPATIAL_FIXED, requesting host-owned fixed spatial audio toggle (off vs fixed). */
    public static Bundle spatialFixedRequest(boolean enabled) {
        Bundle out = new Bundle();
        out.putBoolean("enabled", enabled);
        return out;
    }

    public static final int SPATIAL_ACTION_OFF = 0, SPATIAL_ACTION_FIXED = 1,
        SPATIAL_ACTION_HEAD_TRACKING = 2, SPATIAL_ACTION_BEGIN_CALIBRATION = 3,
        SPATIAL_ACTION_CALIBRATE_STEP = 4, SPATIAL_ACTION_CANCEL_CALIBRATION = 5,
        SPATIAL_ACTION_RECENTER = 6, SPATIAL_ACTION_SYNC_CALIBRATION = 7;

    public static final int SPATIAL_NOTICE_NONE = 0, SPATIAL_NOTICE_CALIBRATE_FIRST = 1,
        SPATIAL_NOTICE_CONNECT_AND_WEAR_BOTH = 2, SPATIAL_NOTICE_EARBUD_TIMEOUT = 3,
        SPATIAL_NOTICE_MOTION_UNAVAILABLE = 4, SPATIAL_NOTICE_CALIBRATION_SAVED = 5,
        SPATIAL_NOTICE_CALIBRATION_CANCELLED = 6, SPATIAL_NOTICE_CALIBRATION_INSUFFICIENT = 7,
        SPATIAL_NOTICE_CALIBRATION_INCONSISTENT = 8, SPATIAL_NOTICE_RECENTERED = 9,
        SPATIAL_NOTICE_TRACKING_STOPPED = 10, SPATIAL_NOTICE_KEEP_CONNECTED = 11,
        SPATIAL_NOTICE_SELECT_EARBUDS_END_CALL = 12, SPATIAL_NOTICE_SYSTEM_SPATIAL_DISABLED = 13,
        SPATIAL_NOTICE_MOTION_INTERRUPTED = 14, SPATIAL_NOTICE_ENABLE_FAILED = 15;

    /** SPATIAL_ACTION, routing spatial mode, calibration, or recenter command to the host. */
    public static Bundle spatialActionRequest(int action) {
        Bundle out = new Bundle();
        out.putInt("action", action);
        return out;
    }

    /** SPATIAL_ACTION_SYNC_CALIBRATION, migrating stored App calibration matrix to the host. */
    public static Bundle calibrationSyncRequest(String address, String model, String firmware, double[] matrix) {
        Bundle out = new Bundle();
        out.putInt("action", SPATIAL_ACTION_SYNC_CALIBRATION);
        out.putString("address", address == null ? "" : address);
        out.putString("model", model == null ? "" : model);
        out.putString("firmware", firmware == null ? "" : firmware);
        if (matrix != null) out.putDoubleArray("matrix", matrix.clone());
        return out;
    }

    /** Host-owned spatializer, calibration, and head tracking snapshot projected in {@link State}. */
    public static final class Spatial {
        public final boolean capable;
        public final boolean available;
        public final boolean enabled;
        public final boolean route;
        public final boolean compatible;
        public final boolean bridge;
        public final boolean headAvailable;
        public final int actualMode;
        public final int desiredMode;
        public final boolean nativeActive;
        public final boolean pending;
        public final String status;
        public final boolean calibrated;
        public final boolean calibrationMode;
        public final boolean calibrationPreparing;
        public final int calibrationStep;
        public final boolean collecting;
        public final boolean motionActive;
        public final boolean trackingRequested;
        public final boolean trackingStarting;
        public final boolean stopping;
        public final int noticeCode;
        public final String noticeDetail;
        public final int packets;
        public final int poses;
        public final int rate;

        public static final Spatial IDLE = new Spatial(
            false, false, false, false, false, false, false, -2, -2, false, false, "");

        public Spatial(boolean capable, boolean available, boolean enabled, boolean route,
                boolean compatible, boolean bridge, boolean headAvailable,
                int actualMode, int desiredMode, boolean nativeActive, boolean pending, String status) {
            this(capable, available, enabled, route, compatible, bridge, headAvailable,
                actualMode, desiredMode, nativeActive, pending, status,
                false, false, false, 0, false, false, false, false, false,
                SPATIAL_NOTICE_NONE, "", 0, 0, 0);
        }

        public Spatial(boolean capable, boolean available, boolean enabled, boolean route,
                boolean compatible, boolean bridge, boolean headAvailable,
                int actualMode, int desiredMode, boolean nativeActive, boolean pending, String status,
                boolean calibrated, boolean calibrationMode, boolean calibrationPreparing,
                int calibrationStep, boolean collecting, boolean motionActive,
                boolean trackingRequested, boolean trackingStarting, boolean stopping,
                int noticeCode, String noticeDetail, int packets, int poses, int rate) {
            this.capable = capable;
            this.available = available;
            this.enabled = enabled;
            this.route = route;
            this.compatible = compatible;
            this.bridge = bridge;
            this.headAvailable = headAvailable;
            this.actualMode = actualMode;
            this.desiredMode = desiredMode;
            this.nativeActive = nativeActive;
            this.pending = pending;
            this.status = status == null ? "" : status;
            this.calibrated = calibrated;
            this.calibrationMode = calibrationMode;
            this.calibrationPreparing = calibrationPreparing;
            this.calibrationStep = Math.max(0, Math.min(3, calibrationStep));
            this.collecting = collecting;
            this.motionActive = motionActive;
            this.trackingRequested = trackingRequested;
            this.trackingStarting = trackingStarting;
            this.stopping = stopping;
            this.noticeCode = Math.max(SPATIAL_NOTICE_NONE, noticeCode);
            this.noticeDetail = noticeDetail == null ? "" : noticeDetail;
            this.packets = Math.max(0, packets);
            this.poses = Math.max(0, poses);
            this.rate = Math.max(0, rate);
        }

        public boolean sameContent(Spatial other) {
            if (other == this) return true;
            return other != null && capable == other.capable && available == other.available
                && enabled == other.enabled && route == other.route && compatible == other.compatible
                && bridge == other.bridge && headAvailable == other.headAvailable
                && actualMode == other.actualMode && desiredMode == other.desiredMode
                && nativeActive == other.nativeActive && pending == other.pending
                && status.equals(other.status)
                && calibrated == other.calibrated && calibrationMode == other.calibrationMode
                && calibrationPreparing == other.calibrationPreparing
                && calibrationStep == other.calibrationStep && collecting == other.collecting
                && motionActive == other.motionActive && trackingRequested == other.trackingRequested
                && trackingStarting == other.trackingStarting && stopping == other.stopping
                && noticeCode == other.noticeCode && noticeDetail.equals(other.noticeDetail);
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putBoolean("capable", capable);
            out.putBoolean("available", available);
            out.putBoolean("enabled", enabled);
            out.putBoolean("route", route);
            out.putBoolean("compatible", compatible);
            out.putBoolean("bridge", bridge);
            out.putBoolean("headAvailable", headAvailable);
            out.putInt("actualMode", actualMode);
            out.putInt("desiredMode", desiredMode);
            out.putBoolean("nativeActive", nativeActive);
            out.putBoolean("pending", pending);
            out.putString("status", status);
            out.putBoolean("calibrated", calibrated);
            out.putBoolean("calibrationMode", calibrationMode);
            out.putBoolean("calibrationPreparing", calibrationPreparing);
            out.putInt("calibrationStep", calibrationStep);
            out.putBoolean("collecting", collecting);
            out.putBoolean("motionActive", motionActive);
            out.putBoolean("trackingRequested", trackingRequested);
            out.putBoolean("trackingStarting", trackingStarting);
            out.putBoolean("stopping", stopping);
            out.putInt("noticeCode", noticeCode);
            out.putString("noticeDetail", noticeDetail);
            out.putInt("packets", packets);
            out.putInt("poses", poses);
            out.putInt("rate", rate);
            return out;
        }

        public static Spatial from(Bundle in) {
            if (in == null) return IDLE;
            return new Spatial(
                in.getBoolean("capable"),
                in.getBoolean("available"),
                in.getBoolean("enabled"),
                in.getBoolean("route"),
                in.getBoolean("compatible"),
                in.getBoolean("bridge"),
                in.getBoolean("headAvailable"),
                in.getInt("actualMode", -2),
                in.getInt("desiredMode", -2),
                in.getBoolean("nativeActive"),
                in.getBoolean("pending"),
                in.getString("status", ""),
                in.getBoolean("calibrated"),
                in.getBoolean("calibrationMode"),
                in.getBoolean("calibrationPreparing"),
                in.getInt("calibrationStep", 0),
                in.getBoolean("collecting"),
                in.getBoolean("motionActive"),
                in.getBoolean("trackingRequested"),
                in.getBoolean("trackingStarting"),
                in.getBoolean("stopping"),
                in.getInt("noticeCode", SPATIAL_NOTICE_NONE),
                in.getString("noticeDetail", ""),
                in.getInt("packets", 0),
                in.getInt("poses", 0),
                in.getInt("rate", 0)
            );
        }
    }

    /** Host-owned conversation awareness state projected in {@link State}. */
    public static final class Conversation {
        public final boolean active;
        public final boolean ducking;
        public final int players;
        public final int audioSource;
        public final int subtype;
        public final int rawStatus;
        public final long events;
        public final long starts;
        public final long ends;
        public final String mediaPhase;
        public final String mediaStatus;

        public static final Conversation IDLE = new Conversation(
            false, false, 0, -1, -1, -1, 0L, 0L, 0L, "idle", "");

        public Conversation(boolean active, boolean ducking, int players, int audioSource,
                int subtype, int rawStatus, long events, long starts, long ends,
                String mediaPhase, String mediaStatus) {
            this.active = active;
            this.ducking = ducking;
            this.players = Math.max(0, players);
            this.audioSource = audioSource;
            this.subtype = subtype;
            this.rawStatus = rawStatus;
            this.events = Math.max(0L, events);
            this.starts = Math.max(0L, starts);
            this.ends = Math.max(0L, ends);
            this.mediaPhase = mediaPhase == null || mediaPhase.isEmpty() ? "idle" : mediaPhase;
            this.mediaStatus = mediaStatus == null ? "" : mediaStatus;
        }

        public boolean sameContent(Conversation other) {
            if (other == this) return true;
            return other != null && active == other.active && ducking == other.ducking
                && players == other.players && audioSource == other.audioSource
                && subtype == other.subtype && rawStatus == other.rawStatus
                && events == other.events && starts == other.starts && ends == other.ends
                && mediaPhase.equals(other.mediaPhase) && mediaStatus.equals(other.mediaStatus);
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putBoolean("active", active);
            out.putBoolean("ducking", ducking);
            out.putInt("players", players);
            out.putInt("audioSource", audioSource);
            out.putInt("subtype", subtype);
            out.putInt("rawStatus", rawStatus);
            out.putLong("events", events);
            out.putLong("starts", starts);
            out.putLong("ends", ends);
            out.putString("mediaPhase", mediaPhase);
            out.putString("mediaStatus", mediaStatus);
            return out;
        }

        public static Conversation from(Bundle in) {
            if (in == null) return IDLE;
            return new Conversation(
                in.getBoolean("active"),
                in.getBoolean("ducking"),
                in.getInt("players", 0),
                in.getInt("audioSource", -1),
                in.getInt("subtype", -1),
                in.getInt("rawStatus", -1),
                in.getLong("events", 0L),
                in.getLong("starts", 0L),
                in.getLong("ends", 0L),
                in.getString("mediaPhase", "idle"),
                in.getString("mediaStatus", "")
            );
        }
    }

    /**
     * The hub's one live state: ON_STATE, GET_STATE and the provider snapshot. Built once per change
     * and never mutated, so the provider's binder threads can read it without a lock.
     */
    public static final class State {
        public final String address;
        public final Map<Integer, Reading> readings;
        public final int lid;
        public final int product;
        /** Confirmed AACP model number, retained across App stops when known. */
        public final String model;
        /** The latest PUSH_CONTROL or host session snapshot; {@link Control#DISCONNECTED} when idle. */
        public final Control control;
        /** Whether the app's callback binder is alive. */
        public final boolean appAlive;
        /** Whether the Bluetooth host owns the AACP session. */
        public final boolean hostOwned;
        /** Monotonic owner/session generation bumped on handoff, close, or rebind. */
        public final long sessionGeneration;
        /** Confirmed EQ tuple [state, low, mid, high], or null when unreported. */
        public final int[] equalizer;
        /** Control IDs currently awaiting confirmation on the host queue. */
        public final int[] pending;
        /** First submitted byte per pending control ID on the host queue. */
        public final Map<Integer, Integer> pendingValues;
        /** Active adaptive strength write target (0..100), or -1 when inactive. */
        public final int adaptiveTarget;
        /** Wire values (0..3) of primary/secondary earbud wearing, or -1 when unreported. */
        public final int wearPrimary, wearSecondary;
        /** Host-evaluated ear detection status ({@code EAR_STATUS_*}). */
        public final int earDetectionStatus;
        /** Host-managed conversation awareness state. */
        public final Conversation conversation;
        /** Host-managed fixed spatial audio & Spatializer snapshot. */
        public final Spatial spatial;
        /** The hub owns the bound headset's popup in place of the ROM's. */
        public final boolean replaceSystemPopup;
        public final int scanMode;
        public final int broadcasts, trusted, candidates, matches;
        /** elapsedRealtime the hub generation started; a new value means it forgot every report. */
        public final long started;

        public State(String address, Map<Integer, Reading> readings, int lid, int product, Control control,
                boolean appAlive, boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, control == null ? "" : control.model, control,
                appAlive, replaceSystemPopup, scanMode, broadcasts, trusted, candidates, matches, started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, model, control, appAlive, false, 0L, null,
                replaceSystemPopup, scanMode, broadcasts, trusted, candidates, matches, started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean hostOwned, long sessionGeneration, int[] equalizer,
                boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, model, control, appAlive, hostOwned, sessionGeneration,
                equalizer, new int[0], replaceSystemPopup, scanMode, broadcasts, trusted, candidates, matches, started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean hostOwned, long sessionGeneration, int[] equalizer,
                int[] pending, boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, model, control, appAlive, hostOwned, sessionGeneration,
                equalizer, pending, Collections.emptyMap(), -1, replaceSystemPopup, scanMode,
                broadcasts, trusted, candidates, matches, started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean hostOwned, long sessionGeneration, int[] equalizer,
                int[] pending, Map<Integer, Integer> pendingValues, int adaptiveTarget,
                boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, model, control, appAlive, hostOwned, sessionGeneration,
                equalizer, pending, pendingValues, adaptiveTarget, -1, -1, EAR_STATUS_WAITING_CONNECTION,
                replaceSystemPopup, scanMode, broadcasts, trusted, candidates, matches, started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean hostOwned, long sessionGeneration, int[] equalizer,
                int[] pending, Map<Integer, Integer> pendingValues, int adaptiveTarget,
                int wearPrimary, int wearSecondary, int earDetectionStatus,
                boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, model, control, appAlive, hostOwned, sessionGeneration,
                equalizer, pending, pendingValues, adaptiveTarget, wearPrimary, wearSecondary, earDetectionStatus,
                Conversation.IDLE, replaceSystemPopup, scanMode, broadcasts, trusted, candidates, matches, started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean hostOwned, long sessionGeneration, int[] equalizer,
                int[] pending, Map<Integer, Integer> pendingValues, int adaptiveTarget,
                int wearPrimary, int wearSecondary, int earDetectionStatus, Conversation conversation,
                boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this(address, readings, lid, product, model, control, appAlive, hostOwned, sessionGeneration,
                equalizer, pending, pendingValues, adaptiveTarget, wearPrimary, wearSecondary, earDetectionStatus,
                conversation, Spatial.IDLE, replaceSystemPopup, scanMode, broadcasts, trusted, candidates, matches,
                started);
        }

        public State(String address, Map<Integer, Reading> readings, int lid, int product, String model,
                Control control, boolean appAlive, boolean hostOwned, long sessionGeneration, int[] equalizer,
                int[] pending, Map<Integer, Integer> pendingValues, int adaptiveTarget,
                int wearPrimary, int wearSecondary, int earDetectionStatus, Conversation conversation,
                Spatial spatial, boolean replaceSystemPopup, int scanMode,
                int broadcasts, int trusted, int candidates, int matches, long started) {
            this.address = address == null ? "" : address;
            this.readings = Collections.unmodifiableMap(new LinkedHashMap<>(readings));
            this.lid = lid;
            this.product = product;
            this.control = control == null ? Control.DISCONNECTED : control;
            this.model = model == null || model.isEmpty() ? this.control.model : model;
            this.appAlive = appAlive;
            this.hostOwned = hostOwned;
            this.sessionGeneration = sessionGeneration;
            this.equalizer = equalizer == null ? null : equalizer.clone();
            this.pending = pending == null ? new int[0] : pending.clone();
            this.pendingValues = pendingValues == null || pendingValues.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(pendingValues));
            this.adaptiveTarget = adaptiveTarget >= 0 && adaptiveTarget <= 100 ? adaptiveTarget : -1;
            this.wearPrimary = wearPrimary >= 0 && wearPrimary <= 3 ? wearPrimary : -1;
            this.wearSecondary = wearSecondary >= 0 && wearSecondary <= 3 ? wearSecondary : -1;
            this.earDetectionStatus = earDetectionStatus >= EAR_STATUS_DISABLED && earDetectionStatus <= EAR_STATUS_READY
                ? earDetectionStatus : EAR_STATUS_WAITING_CONNECTION;
            this.conversation = conversation == null ? Conversation.IDLE : conversation;
            this.spatial = spatial == null ? Spatial.IDLE : spatial;
            this.replaceSystemPopup = replaceSystemPopup;
            this.scanMode = scanMode;
            this.broadcasts = broadcasts;
            this.trusted = trusted;
            this.candidates = candidates;
            this.matches = matches;
            this.started = started;
        }

        public static final State EMPTY = new State("", Collections.emptyMap(), LID_UNKNOWN, -1, "",
            Control.DISCONNECTED, false, false, 0L, null, new int[0], Collections.emptyMap(), -1,
            -1, -1, EAR_STATUS_WAITING_CONNECTION, Conversation.IDLE, Spatial.IDLE, false, SCAN_OFF, 0, 0, 0, 0, 0);

        /** Equal but for reading refresh times, which consumers need not hear about. */
        public boolean sameContent(State other) {
            if (other == this) return true;
            return other != null && address.equals(other.address) && lid == other.lid && product == other.product
                && model.equals(other.model) && appAlive == other.appAlive && hostOwned == other.hostOwned
                && sessionGeneration == other.sessionGeneration && Arrays.equals(equalizer, other.equalizer)
                && Arrays.equals(pending, other.pending) && pendingValues.equals(other.pendingValues)
                && adaptiveTarget == other.adaptiveTarget
                && wearPrimary == other.wearPrimary && wearSecondary == other.wearSecondary
                && earDetectionStatus == other.earDetectionStatus
                && conversation.sameContent(other.conversation)
                && spatial.sameContent(other.spatial)
                && replaceSystemPopup == other.replaceSystemPopup
                && scanMode == other.scanMode && started == other.started && control.sameContent(other.control)
                && BatteryLedgerKt.content(readings).equals(BatteryLedgerKt.content(other.readings));
        }

        /** Whether native panels may consume live session state from the active owner. */
        public boolean controlAlive() {
            return (hostOwned || appAlive) && control.connected;
        }

        public Bundle toBundle() {
            Bundle out = new Bundle();
            out.putInt("version", HubWire.VERSION);
            out.putString("address", address);
            out.putBundle("readings", HubBundles.readings(readings));
            out.putInt("lid", lid);
            out.putInt("product", product);
            out.putString("model", model);
            out.putBundle("control", control.toBundle());
            out.putBoolean("appAlive", appAlive);
            out.putBoolean("hostOwned", hostOwned);
            out.putLong("sessionGeneration", sessionGeneration);
            if (equalizer != null) out.putIntArray("equalizer", equalizer.clone());
            out.putIntArray("pending", pending.clone());
            if (!pendingValues.isEmpty()) {
                Bundle pv = new Bundle();
                for (Map.Entry<Integer, Integer> entry : pendingValues.entrySet()) {
                    pv.putInt(String.valueOf(entry.getKey()), entry.getValue());
                }
                out.putBundle("pendingValues", pv);
            }
            out.putInt("adaptiveTarget", adaptiveTarget);
            out.putInt("wearPrimary", wearPrimary);
            out.putInt("wearSecondary", wearSecondary);
            out.putInt("earDetectionStatus", earDetectionStatus);
            out.putBundle("conversation", conversation.toBundle());
            out.putBundle("spatial", spatial.toBundle());
            out.putBoolean("replaceSystemPopup", replaceSystemPopup);
            out.putInt("scanMode", scanMode);
            out.putInt("broadcasts", broadcasts);
            out.putInt("trusted", trusted);
            out.putInt("candidates", candidates);
            out.putInt("matches", matches);
            out.putLong("started", started);
            return out;
        }

        public static State from(Bundle in) {
            if (in == null) return EMPTY;
            Control control = Control.from(in.getBundle("control"));
            int[] eq = in.getIntArray("equalizer");
            int[] pend = in.getIntArray("pending");
            Map<Integer, Integer> pendingValues = new LinkedHashMap<>();
            Bundle pv = in.getBundle("pendingValues");
            if (pv != null) {
                for (String key : pv.keySet()) {
                    Integer id = parseComponent(key);
                    if (id != null) pendingValues.put(id, pv.getInt(key));
                }
            }
            return new State(in.getString("address"), HubBundles.readings(in.getBundle("readings")),
                in.getInt("lid", LID_UNKNOWN), in.getInt("product", -1), in.getString("model", control.model),
                control, in.getBoolean("appAlive"), in.getBoolean("hostOwned"), in.getLong("sessionGeneration"),
                eq, pend == null ? new int[0] : pend, pendingValues, in.getInt("adaptiveTarget", -1),
                in.getInt("wearPrimary", -1), in.getInt("wearSecondary", -1),
                in.getInt("earDetectionStatus", EAR_STATUS_WAITING_CONNECTION),
                Conversation.from(in.getBundle("conversation")),
                Spatial.from(in.getBundle("spatial")),
                in.getBoolean("replaceSystemPopup"), in.getInt("scanMode", SCAN_OFF),
                in.getInt("broadcasts"), in.getInt("trusted"), in.getInt("candidates"), in.getInt("matches"),
                in.getLong("started"));
        }
    }

    public static final int LID_EVENT_OPENED = 1, LID_EVENT_CONFIRMED = 2, LID_EVENT_CLOSED = 3;
    public static final int LID_POPUP_SILENT = 0, LID_POPUP_NATIVE = 1,
        LID_POPUP_DESKTOP_CARD = 2, LID_POPUP_NOTIFICATION = 3;

    /** ON_LID. Only an explicit desktop result allows the app to add a card. */
    public static Bundle lid(int event, int popup) {
        Bundle out = new Bundle();
        out.putInt("event", event);
        out.putInt("popup", popup);
        out.putBoolean("nativeShown", popup == LID_POPUP_NATIVE);
        return out;
    }

    public static int lidPopup(Bundle in) {
        int popup = in.getInt("popup", in.getBoolean("nativeShown") ? LID_POPUP_NATIVE : LID_POPUP_SILENT);
        return popup >= LID_POPUP_SILENT && popup <= LID_POPUP_NOTIFICATION ? popup : LID_POPUP_SILENT;
    }
}
