package com.hyper.podsrx.hook;

import android.app.BroadcastOptions;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.CaseThrottle;
import com.hyper.podsrx.protocol.ConnectionNoticePolicy;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.LidPresentation;
import com.hyper.podsrx.protocol.BatteryAlert;
import com.hyper.podsrx.protocol.BatteryAlerts;
import com.hyper.podsrx.protocol.BatteryLedger;
import com.hyper.podsrx.protocol.PresentationRefreshPolicy;
import com.hyper.podsrx.protocol.Proximity;
import com.hyper.podsrx.protocol.Reading;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one live state of the bound headset, kept in the persistent Bluetooth host so it outlives
 * the app. It scans, decodes and follows the lid itself and drives the popup, the island and the
 * widget; the app only adds the AACP session. The app reaches it through a versioned Binder; other
 * hosts pull a snapshot through the ROM's headset data provider and hear a dataless broadcast when
 * it changes.
 */
final class HubHost extends Binder implements ScanEngine.Listener, AdvertisementParser.Sink, LidController.Actions {
    private static final String TAG = "HyperPods-X";
    /** Changes inside this window reach consumers as one. */
    private static final long NOTIFY_WINDOW_MS = 250;
    /** Out of range, nothing refreshes the readings; past this age they are hidden. */
    private static final long STALE_READING_MS = 60_000;
    private static final String[] CONSUMERS = {"com.xiaomi.bluetooth", "com.milink.service", "com.miui.securitycenter", "com.android.settings"};
    private static final int PER_USER_RANGE = 100000;

    /** The provider hook and the relay outlive nothing but this generation; null once it retires. */
    private static volatile HubHost instance;

    private final Context context;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int appUid;
    private final int milinkUid;
    private final int soundSettingsUid;
    private final KeyVault keys;
    private final ScanEngine scan;
    private final AdvertisementParser parser = new AdvertisementParser();
    private final LidController lid = new LidController(this);
    private final WidgetDriver widget;
    private final BatteryNotifier notifier;
    private final HostPopupPresenter popupPresenter;
    private final ConnectionNoticePolicy connectionNotice = new ConnectionNoticePolicy();
    private final PresentationRefreshPolicy presentationRefresh = new PresentationRefreshPolicy();
    private final CaseThrottle caseThrottle = new CaseThrottle(CaseThrottle.REFRESH_MS);
    private final HostAacpSession hostSession;
    private final HostEarDetection earDetection;
    private final HostConversation hostConversation;
    private final HostHeadTracking hostHeadTracking;
    private final java.util.concurrent.ExecutorService spatialWorker =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "HyperPods-SpatialRefresh"));
    private final long started = SystemClock.elapsedRealtime();
    /** Hook results by process, from {@link Compatibility}. */
    private final java.util.concurrent.ConcurrentHashMap<String, Bundle> capabilities = new java.util.concurrent.ConcurrentHashMap<>();
    private BroadcastReceiver capabilityReceiver;
    private SharedPreferences.OnSharedPreferenceChangeListener configListener;
    /** The hub's own view for the adapters in this process. */
    final HubReader reader = HubReader.local(() -> this.state);
    private BroadcastReceiver receiver;

    // Guarded by this.
    private final BatteryLedger ledger = new BatteryLedger();
    private BatteryAlerts alerts;
    private HubBundles.Control control = HubBundles.Control.DISCONNECTED;
    /** Written under the lock, read anywhere. */
    private volatile String address;
    private String confirmedModel = "";
    private int product = -1;
    private boolean hostOwned;
    private boolean earAutomation;
    private long sessionGeneration;
    private int[] equalizer;
    private int[] pendingControls = new int[0];
    private Map<Integer, Integer> pendingValues = Collections.emptyMap();
    private int adaptiveTarget = -1;
    private int wearPrimary = -1;
    private int wearSecondary = -1;
    private int earDetectionStatus = HubBundles.EAR_STATUS_WAITING_CONNECTION;
    private HubBundles.Conversation conversation = HubBundles.Conversation.IDLE;
    private HubBundles.Spatial spatial = HubBundles.Spatial.IDLE;
    private boolean spatialPending;
    private boolean spatialRefreshQueued;
    private IBinder callback;
    private IBinder.DeathRecipient death;
    private PendingIntent popupCredential;
    private long controlLostAt;
    private boolean closed;

    /** Rebuilt on every change and never mutated; binder threads read it without a lock. */
    private volatile HubBundles.State state = HubBundles.State.EMPTY;
    // Main thread only.
    private HubBundles.State announced = HubBundles.State.EMPTY;
    private boolean notifyPending;

    static HubHost install(HyperPodsModule module, Context context, SharedPreferences preferences) throws Exception {
        HubHost host = new HubHost(context, preferences);
        ReloadLifecycle.add(host::close);
        host.receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (host.closed || !ReloadLifecycle.isActive() || !HubWire.CONNECT.equals(intent.getAction())) return;
                long age = SystemClock.elapsedRealtime() - intent.getLongExtra(HubWire.EXTRA_CREATED, 0);
                if (age < 0 || age > HubWire.CONNECT_MAX_AGE_MS) return;
                Bundle result = new Bundle();
                result.putBinder(HubWire.EXTRA_BINDER, host);
                setResultExtras(result);
                setResultCode(1);
            }
        };
        context.registerReceiver(host.receiver, new IntentFilter(HubWire.CONNECT), HubWire.PERMISSION, host.main, Context.RECEIVER_EXPORTED);
        host.capabilityReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (host.closed || !ReloadLifecycle.isActive() || !HubWire.CAPABILITIES.equals(intent.getAction())) return;
                // Only the scoped hosts may report; any app could send this broadcast.
                String process = intent.getStringExtra("process");
                int sender = getSentFromUid();
                boolean soundSettings = sender >= 0 && sender == host.soundSettingsUid && HubWire.SOUND_SETTINGS.equals(process);
                if (!host.mayRead(sender) && !soundSettings) return;
                Bundle results = intent.getBundleExtra("results");
                if (process != null && !process.isEmpty() && results != null) host.capabilities.put(process, results);
            }
        };
        context.registerReceiver(host.capabilityReceiver, new IntentFilter(HubWire.CAPABILITIES), null, host.main, Context.RECEIVER_EXPORTED);
        hookProvider(module, context.getClassLoader());
        try { AirCoreGuard.install(module, context.getClassLoader(), host::shouldSuppressRomAacp); Compatibility.installed("ROM AACP channel guard"); }
        catch (Exception | LinkageError error) {
            Compatibility.failed("ROM AACP channel guard", error);
            DiagnosticLog.w(TAG, "ROM AACP channel guard unavailable", error);
        }
        instance = host;
        host.configListener = (prefs, key) -> {
            if (host.closed || !ReloadLifecycle.isActive()) return;
            if (key == null || "ear_automation".equals(key)) {
                boolean next = prefs.getBoolean("ear_automation", false);
                boolean owned;
                String bound;
                synchronized (host) {
                    if (host.earAutomation == next) return;
                    host.earAutomation = next;
                    owned = host.hostOwned;
                    bound = host.address;
                }
                host.earDetection.configure(owned, next, bound);
            }
            if (key == null || "popup_enabled".equals(key)) {
                host.publish();
            }
        };
        preferences.registerOnSharedPreferenceChangeListener(host.configListener);
        host.widget.start();
        host.scan.start();
        host.hostSession.start();
        host.sessionGeneration = host.hostSession.configure(host.hostOwned, host.address);
        host.earDetection.configure(host.hostOwned, host.earAutomation, host.address);
        host.hostConversation.configure(host.hostOwned, host.address);
        host.hostHeadTracking.configure(host.hostOwned, host.address, host.confirmedModel, "", false, host.sessionGeneration);
        if (host.hostOwned) host.requestSpatialRefresh();
        host.sight();
        host.publish();
        host.announceReady();
        DiagnosticLog.i(TAG, "State hub ready");
        return host;
    }

    private HubHost(Context context, SharedPreferences preferences) throws PackageManager.NameNotFoundException {
        this.context = context;
        this.preferences = preferences;
        appUid = context.getPackageManager().getPackageUid(HubWire.APP, 0);
        int milink;
        try { milink = context.getPackageManager().getPackageUid("com.milink.service", 0); }
        catch (PackageManager.NameNotFoundException absent) { milink = -1; }
        milinkUid = milink;
        int soundSettings;
        try { soundSettings = context.getPackageManager().getPackageUid(HubWire.SOUND_SETTINGS, 0); }
        catch (PackageManager.NameNotFoundException absent) { soundSettings = -1; }
        soundSettingsUid = soundSettings;
        keys = new KeyVault(context);
        address = preferences.getString("address", "");
        if (address.isEmpty()) address = keys.address();
        earAutomation = preferences.getBoolean("ear_automation", false);
        earDetectionStatus = earAutomation ? HubBundles.EAR_STATUS_WAITING_CONNECTION : HubBundles.EAR_STATUS_DISABLED;
        if (!address.isEmpty()) {
            if (address.equalsIgnoreCase(preferences.getString("address", ""))) {
                confirmedModel = nonNull(preferences.getString("panel_model", ""));
            }
            hostOwned = preferences.getBoolean("host_managed", true);
        }
        scan = new ScanEngine(context, this);
        widget = new WidgetDriver(context);
        notifier = new BatteryNotifier(context);
        popupPresenter = new HostPopupPresenter(context);
        alerts = notifier.restore(address);
        earDetection = new HostEarDetection(context, this::onHostEarStatusChanged);
        hostConversation = new HostConversation(context, this::onHostConversationChanged);
        hostSession = new HostAacpSession(context, new HostAacpSession.Listener() {
            @Override public void onConnected(long generation, boolean audioRoute, boolean a2dpConnected, boolean wasReadback) {
                HubHost.this.onHostConnected(generation, audioRoute, a2dpConnected, wasReadback);
            }
            @Override public void onAudioReadyChanged(long generation, boolean a2dpConnected) {
                HubHost.this.onHostAudioReadyChanged(generation, a2dpConnected);
            }
            @Override public void onSnapshot(long generation, boolean connected, String model, String name,
                    String firmware, Map<Integer, int[]> controls, int[] eq, int[] pending,
                    Map<Integer, Integer> pendingValues, int adaptiveTarget, long refreshUntil,
                    int wearPrimary, int wearSecondary, int wearCount, boolean audioRoute) {
                HubHost.this.onHostSnapshot(generation, connected, model, name, firmware, controls, eq,
                    pending, pendingValues, adaptiveTarget, refreshUntil, wearPrimary, wearSecondary,
                    wearCount, audioRoute);
            }
            @Override public void onBatteries(long generation, List<Battery> values) {
                HubHost.this.onHostBatteries(generation, values);
            }
            @Override public void onKeys(long generation, String devAddress, Map<Integer, byte[]> pushedKeys) {
                HubHost.this.onHostKeys(generation, devAddress, pushedKeys);
            }
            @Override public void onWearing(long generation, String devAddress, Event.Wearing wearing) {
                HubHost.this.onHostWearing(generation, devAddress, wearing);
            }
            @Override public void onConversation(long generation, String devAddress, Event.Conversation conv) {
                HubHost.this.onHostConversation(generation, devAddress, conv);
            }
            @Override public void onAudioSource(long generation, int source) {
                HubHost.this.onHostAudioSource(generation, source);
            }
            @Override public void onMotionPacket(long generation, byte[] packet) {
                HubHost.this.onHostMotionPacket(generation, packet);
            }
            @Override public void onMotionOwner(long generation, int owner) {
                hostHeadTracking.onMotionOwner(generation, owner);
            }
            @Override public void onCommandResult(HubBundles.CommandResult result) {
                HubHost.this.onHostCommandResult(result);
            }
            @Override public void onDisconnected(long generation) {
                HubHost.this.onHostDisconnected(generation);
            }
            @Override public void onBondLost(long generation, String devAddress) {
                HubHost.this.onHostBondLost(generation, devAddress);
            }
        });
        hostHeadTracking = new HostHeadTracking(context, hostSession, this::onHostMotionStateChanged);
        attachInterface(null, HubWire.DESCRIPTOR);
    }

    /** The current generation's hub, or null. */
    static HubHost current() { return instance; }

    /** Relayed from the ROM's Apple scan path on a binder thread. */
    static void relay(ScanResult result) {
        HubHost hub = instance;
        if (hub != null) hub.main.post(() -> hub.onResult(result, HookStrings.get(hub.context, R.string.hook_system_channel)));
    }

    /** Whether advertisements can be attributed: bound, with the identity key. */
    @Override public boolean bound() {
        String bound = address;
        return !bound.isEmpty() && keys.get(bound, KeyVault.IRK) != null;
    }

    @Override public synchronized boolean controlConnected() {
        return hostOwned && control.connected;
    }

    @Override public String address() { return address; }

    synchronized boolean isHostOwned() { return hostOwned; }

    boolean submitPanelControl(String targetAddress, int id, int value) {
        synchronized (this) {
            if (closed || !hostOwned) return false;
        }
        HubBundles.CommandResult result = hostSession.submitControl(targetAddress, 0L, id, new int[] {value});
        return result.status == HubBundles.CommandResult.ACCEPTED
            || result.status == HubBundles.CommandResult.UNCHANGED;
    }

    boolean submitPanelSpatialMode(String targetAddress, int mode) {
        if (mode == 0) return applySpatialFixed(targetAddress, false, null);
        if (mode == 1) return applySpatialFixed(targetAddress, true, null);
        if (mode != 2) return false;
        synchronized (this) {
            if (closed || !hostOwned || address.isEmpty() || spatialPending) return false;
            if (targetAddress != null && !targetAddress.isEmpty() && !address.equalsIgnoreCase(targetAddress)) {
                return false;
            }
        }
        return hostHeadTracking.startTracking();
    }

    void onSpatialTrackerStopped() {
        hostHeadTracking.onTrackerStopped();
        requestSpatialRefresh();
    }

    void requestSpatialRefresh() {
        synchronized (this) {
            if (closed || spatialRefreshQueued) return;
            spatialRefreshQueued = true;
        }
        try {
            spatialWorker.execute(this::runSpatialRefresh);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            synchronized (this) { spatialRefreshQueued = false; }
        }
    }

    private void runSpatialRefresh() {
        boolean changed = false;
        boolean urgent = false;
        boolean compatibleLost = false;
        while (true) {
            String bound;
            boolean pendingNow;
            synchronized (this) {
                if (closed) { spatialRefreshQueued = false; return; }
                spatialRefreshQueued = false;
                bound = hostOwned ? address : "";
                pendingNow = spatialPending;
            }
            HubBundles.Spatial next = queryHostSpatial(bound, pendingNow);
            synchronized (this) {
                if (closed) return;
                if (hostOwned && next.bridge && !next.compatible) {
                    compatibleLost = true;
                }
                if (!spatial.sameContent(next)) {
                    boolean prevAvail = spatial.bridge && spatial.capable && spatial.route;
                    boolean nextAvail = next.bridge && next.capable && next.route;
                    if (spatial.compatible != next.compatible || prevAvail != nextAvail) {
                        urgent = true;
                    }
                    spatial = next;
                    changed = true;
                }
                if (!spatialRefreshQueued) break;
            }
        }
        if (compatibleLost) hostHeadTracking.onCompatibleLost();
        if (urgent) publishImmediate();
        else if (changed) publish();
    }

    private static HubBundles.Spatial queryHostSpatial(String bound, boolean pendingNow) {
        if (bound == null || bound.isEmpty()) return HubBundles.Spatial.IDLE;
        SpatialHost sh = SpatialHost.current();
        if (sh == null) return HubBundles.Spatial.IDLE;
        return withPending(sh.queryLocal(bound), pendingNow);
    }

    private static HubBundles.Spatial withPending(HubBundles.Spatial snapshot, boolean pendingNow) {
        HubBundles.Spatial base = snapshot == null ? HubBundles.Spatial.IDLE : snapshot;
        if (base.pending == pendingNow) return base;
        return new HubBundles.Spatial(
            base.capable, base.available, base.enabled, base.route, base.compatible,
            base.bridge, base.headAvailable, base.actualMode, base.desiredMode,
            base.nativeActive, pendingNow, base.status);
    }

    private boolean applySpatialFixed(String targetAddress, boolean enabled, Bundle errorOut) {
        String bound;
        synchronized (this) {
            if (closed || !hostOwned || address.isEmpty() || spatialPending) {
                if (errorOut != null) {
                    errorOut.putString("status", HookStrings.get(context, R.string.hook_motion_bridge_updated));
                }
                return false;
            }
            if (targetAddress != null && !targetAddress.isEmpty() && !address.equalsIgnoreCase(targetAddress)) {
                return false;
            }
            bound = address;
            spatialPending = true;
            spatial = withPending(spatial, true);
        }
        hostHeadTracking.stopIfActive(HubBundles.SPATIAL_NOTICE_NONE);
        try {
            SpatialHost sh = SpatialHost.current();
            if (sh == null) {
                throw new IllegalStateException(HookStrings.get(context, R.string.hook_motion_bridge_updated));
            }
            HubBundles.Spatial updated = sh.setFixedLocal(bound, enabled);
            synchronized (this) {
                spatialPending = false;
                spatial = withPending(updated, false);
            }
            publishImmediate();
            return true;
        } catch (Throwable error) {
            Throwable reason = error instanceof java.lang.reflect.InvocationTargetException && error.getCause() != null
                ? error.getCause() : error;
            DiagnosticLog.w(TAG, "Host spatial fixed update failed", reason);
            String msg = reason.getMessage();
            String statusText = msg != null && !msg.isEmpty() ? msg : reason.getClass().getSimpleName();
            HubBundles.Spatial refreshed = queryHostSpatial(bound, false);
            synchronized (this) {
                spatialPending = false;
                spatial = new HubBundles.Spatial(
                    refreshed.capable, refreshed.available, refreshed.enabled,
                    refreshed.route, refreshed.compatible, refreshed.bridge,
                    refreshed.headAvailable, refreshed.actualMode, refreshed.desiredMode,
                    refreshed.nativeActive, false, statusText);
            }
            publishImmediate();
            if (errorOut != null) errorOut.putString("status", statusText);
            return false;
        }
    }

    /** Other hosts pull the snapshot here; it reads one volatile reference and never blocks. */
    private static void hookProvider(HyperPodsModule module, ClassLoader loader) throws Exception {
        Class<?> provider = Class.forName(LidRelayHost.PROVIDER, false, loader);
        Method call = provider.getDeclaredMethod("call", String.class, String.class, Bundle.class);
        module.hook(call).intercept(chain -> {
            if (!ReloadLifecycle.isActive() || !HubWire.STATE_METHOD.equals(chain.getArg(0))) return chain.proceed();
            try {
                HubHost hub = instance;
                if (hub != null && hub.mayRead(Binder.getCallingUid())) return hub.state.toBundle();
            } catch (Throwable error) {
                DiagnosticLog.w(TAG, "Hub snapshot unavailable", error);
            }
            return null;
        });
    }

    private synchronized boolean shouldSuppressRomAacp(BluetoothDevice device) {
        return device != null && device.getAddress().equalsIgnoreCase(address) && hostOwned;
    }

    private boolean mayRead(int uid) {
        int app = uid % PER_USER_RANGE;
        return app == Process.SYSTEM_UID || app == Process.BLUETOOTH_UID || (milinkUid >= 0 && uid == milinkUid);
    }

    private synchronized void close() {
        if (closed) return;
        closed = true;
        if (instance == this) instance = null;
        for (BroadcastReceiver registered : new BroadcastReceiver[] {receiver, capabilityReceiver}) {
            if (registered == null) continue;
            try { context.unregisterReceiver(registered); } catch (IllegalArgumentException ignored) {}
        }
        receiver = null;
        capabilityReceiver = null;
        if (configListener != null) {
            preferences.unregisterOnSharedPreferenceChangeListener(configListener);
            configListener = null;
        }
        unlinkCallback();
        earDetection.close();
        hostConversation.close();
        hostHeadTracking.close();
        spatialWorker.shutdownNow();
        hostSession.close();
        scan.close();
        lid.close();
        widget.close();
        main.removeCallbacksAndMessages(null);
    }

    /** A running app reconnects at once instead of waiting out its backoff. */
    private void announceReady() {
        try {
            Intent ready = new Intent(HubWire.READY).setPackage(HubWire.APP).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(ready, null, shareIdentity());
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Hub ready announcement failed", error);
        }
    }

    private static Bundle shareIdentity() {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        return options.toBundle();
    }

    // Advertisements and the lid (main thread)

    @Override public void onResult(ScanResult result, String source) {
        if (closed) return;
        String bound = address;
        parser.parse(result, bound, keys.get(bound, KeyVault.IRK), keys.get(bound, KeyVault.ENC), source, this);
        publish();
    }

    @Override public void proximity(Proximity status, long capturedAt, String source) {
        scan.heard();
        synchronized (this) { product = status.getModelId(); }
        boolean[] readingsChanged = {false};
        if (!lid.observe(status.getLidOpen(), capturedAt, source, () -> {
            long now = SystemClock.elapsedRealtime();
            boolean changed;
            synchronized (this) {
                expireLedgerLocked(now);
                changed = ledger.apply(status.getBatteries(), status.getPrecise(), false, now);
            }
            readingsChanged[0] = changed;
            if (changed) publishImmediate();
            else publish();
        })) return;
        alert();
        if (readingsChanged[0]) {
            refreshActivePresentation(SystemClock.elapsedRealtime());
        }
    }

    @Override public void caseStatus(List<Battery> values, String source) {
        scan.heard();
        long now = SystemClock.elapsedRealtime();
        if (!caseThrottle.admit(values, now)) return;
        DiagnosticLog.i(TAG, "Case status " + source + ": " + describe(values));
        boolean changed;
        synchronized (this) {
            expireLedgerLocked(now);
            changed = ledger.apply(values, true, false, now);
        }
        alert();
        if (changed) {
            publishImmediate();
            refreshActivePresentation(now);
        }
    }

    /** Must be called while holding {@code synchronized (this)}. */
    private boolean expireLedgerLocked(long now) {
        // The control channel reports batteries only when they change, so its readings age only
        // once it drops, counted from that moment.
        long controlFreshAt = controlConnected() ? now : controlLostAt;
        return ledger.expire(STALE_READING_MS, controlFreshAt, now);
    }

    /** Such as "L100+ R98 C89", a plus marking a charging part. */
    private static String describe(List<Battery> values) {
        StringBuilder out = new StringBuilder();
        for (Battery value : values) {
            if (out.length() > 0) out.append(' ');
            out.append(value.getComponent() == 4 ? "L" : value.getComponent() == 2 ? "R" : value.getComponent() == 8 ? "C" : "#" + value.getComponent())
                .append(value.getLevel()).append(value.getCharging() ? "+" : "");
        }
        return out.length() == 0 ? "no levels" : out.toString();
    }

    @Override public void opened() {
        publishImmediate();
        boolean locked = context.getSystemService(KeyguardManager.class).isKeyguardLocked();
        boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
        long now = SystemClock.elapsedRealtime();
        boolean hasBattery = PresentationRefreshPolicy.hasEarbudBattery(state.readings);
        if (preferences.getBoolean("popup_enabled", true)) {
            synchronized (this) { connectionNotice.onLidOpened(now, hasBattery); }
        }
        int popup = showLidPopup(interactive, locked);
        callApp(HubWire.ON_LID, HubBundles.lid(HubBundles.LID_EVENT_OPENED, popup));
        if (preferences.getBoolean("auto_connect", true)) {
            if (interactive && !locked && appForeground()) {
                try { PopupDriver.reconnectProfiles(context, address); }
                catch (RuntimeException error) { DiagnosticLog.w(TAG, "Automatic profile reconnect failed", error); }
            } else {
                DiagnosticLog.i(TAG, "Skipped automatic profile reconnect while the phone is not in use");
            }
        }
    }

    private int showLidPopup(boolean interactive, boolean locked) {
        boolean enabled = preferences.getBoolean("popup_enabled", true);
        PopupDriver.Foreground foreground = enabled && interactive && !locked
            ? PopupDriver.foreground(context) : PopupDriver.Foreground.UNKNOWN;
        LidPresentation presentation = LidPresentation.select(enabled, interactive, locked,
            foreground.desktop());
        return switch (presentation) {
            case SILENT -> {
                synchronized (this) { presentationRefresh.onCleared(); }
                yield HubBundles.LID_POPUP_SILENT;
            }
            case NOTIFICATION -> {
                HubBundles.State current = state;
                long now = SystemClock.elapsedRealtime();
                popupPresenter.postNotification(current, headsetName(current),
                    HostPopupPresenter.REASON_LID_OPEN, popupTarget(current));
                synchronized (this) {
                    presentationRefresh.onShown(
                        PresentationRefreshPolicy.Surface.NOTIFICATION, current.readings, now);
                }
                yield HubBundles.LID_POPUP_SILENT;
            }
            case NATIVE_DIALOG, NATIVE_ISLAND -> showNativeLidPopup(foreground);
        };
    }

    private int showNativeLidPopup(PopupDriver.Foreground foreground) {
        if (foreground.desktop() && foreground.dialogOnTop()) {
            synchronized (this) { presentationRefresh.onCleared(); }
            DiagnosticLog.i(TAG, "Reused the AirPods fast-connect dialog on the desktop");
            return HubBundles.LID_POPUP_NATIVE;
        }
        try {
            PopupDriver.Request request = popupRequest(false, !foreground.desktop());
            boolean submitted = foreground.desktop() ? PopupDriver.showDialog(context, request)
                : PopupDriver.showIsland(context, request);
            if (submitted) {
                long now = SystemClock.elapsedRealtime();
                HubBundles.State current = state;
                synchronized (this) {
                    if (foreground.desktop()) {
                        presentationRefresh.onCleared();
                    } else {
                        presentationRefresh.onShown(
                            PresentationRefreshPolicy.Surface.ISLAND, current.readings, now);
                    }
                }
                return HubBundles.LID_POPUP_NATIVE;
            }
            DiagnosticLog.w(TAG, "Native headset popup rejected");
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Native headset popup unavailable", error);
        }
        if (foreground.desktop()) {
            HubBundles.State current = state;
            long now = SystemClock.elapsedRealtime();
            popupPresenter.postNotification(current, headsetName(current),
                HostPopupPresenter.REASON_LID_OPEN, popupTarget(current));
            synchronized (this) {
                presentationRefresh.onShown(
                    PresentationRefreshPolicy.Surface.NOTIFICATION, current.readings, now);
            }
        } else {
            synchronized (this) { presentationRefresh.onCleared(); }
        }
        return HubBundles.LID_POPUP_SILENT;
    }

    private boolean appForeground() {
        return preferences.getBoolean("app_foreground", false)
                && System.currentTimeMillis() - preferences.getLong("app_foreground_at", 0L) < 10_000L;
    }

    @Override public void confirmed() {
        boolean owned;
        synchronized (this) { owned = hostOwned; }
        if (owned) hostSession.requestReconnect();
        // The app reconnects its control channel if it has none.
        callApp(HubWire.ON_LID, HubBundles.lid(HubBundles.LID_EVENT_CONFIRMED, HubBundles.LID_POPUP_SILENT));
    }

    @Override public void closed(boolean changed, boolean repeat) {
        if (changed) {
            PopupDriver.close(context);
        }
        if (changed && !repeat) {
            synchronized (this) { presentationRefresh.onCleared(); }
            popupPresenter.cancelNotification();
            callApp(HubWire.ON_LID, HubBundles.lid(HubBundles.LID_EVENT_CLOSED, HubBundles.LID_POPUP_SILENT));
            publish();
        }
    }

    // Scan engine (main thread)

    @Override public void onScreen(boolean on) {
        lid.screen(on);
        if (on) {
            boolean expired;
            synchronized (this) { expired = expireLedgerLocked(SystemClock.elapsedRealtime()); }
            if (expired) DiagnosticLog.i(TAG, "Hub hid stale readings on screen on");
        }
        sight();
        publish();
    }

    @Override public void onTick() {
        long now = SystemClock.elapsedRealtime();
        boolean expired;
        synchronized (this) {
            expired = expireLedgerLocked(now);
        }
        if (expired) DiagnosticLog.i(TAG, "Hub hid readings unheard for " + STALE_READING_MS / 1000 + " s; case status heard "
            + parser.caseMessages + ", decoded " + parser.caseDecoded + "; scan " + scan.mode() + ", screen " + (scan.screenOn() ? "on" : "off")
            + ", control " + (controlConnected() ? "up" : "down"));
        publish();
        // The widget forgets the grip on a launcher restart; this repeats it slowly.
        widget.update(state);
    }

    @Override public void onModeChanged(int mode) {
        DiagnosticLog.i(TAG, "Hub live scan " + (mode == HubBundles.SCAN_LIVE ? "live" : mode == HubBundles.SCAN_IDLE ? "idle" : "off"));
        publish();
    }

    @Override public void onLinked() {}

    // Popups

    private PendingIntent popupTarget(HubBundles.State s) {
        PendingIntent target;
        synchronized (this) { target = popupCredential; }
        // A host restart forgets the app's credential; the settings page opens the same way.
        if (target == null) target = PendingIntent.getActivity(context, 0, new Intent()
            .setClassName(HubWire.APP, HubWire.APP + ".DeviceSettingsActivity").putExtra("device_address", s.address),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return target;
    }

    private PopupDriver.Request popupRequest(boolean preview, boolean island) {
        HubBundles.State s = state;
        PendingIntent target = popupTarget(s);
        Map<Integer, Reading> r = s.readings;
        int charging = (charging(r, 4) ? 1 : 0) | (charging(r, 2) ? 2 : 0) | (charging(r, 8) ? 4 : 0);
        return new PopupDriver.Request(s.address, headsetName(s), s.control.model, s.product,
            preview, island, s.controlAlive(), preferences.getBoolean("auto_connect", true),
            level(r, 4), level(r, 2), level(r, 8), charging, target);
    }

    /** The system alias, with the control channel's name as a fallback. */
    private String headsetName(HubBundles.State s) {
        String name;
        try { name = context.getSystemService(BluetoothManager.class).getAdapter().getRemoteDevice(s.address).getAlias(); }
        catch (RuntimeException unavailable) { name = null; }
        if (name == null || name.isEmpty()) name = s.control.name;
        return name == null || name.isEmpty() ? "AirPods" : name;
    }

    // Battery alerts

    /** Runs the alerts on the merged readings after a report; any thread. */
    private void alert() {
        List<BatteryAlert> fired;
        String bound;
        synchronized (this) {
            if (closed) return;
            boolean low = alerts.getLowArmed(), full = alerts.getFullArmed();
            fired = alerts.observe(ledger.getReadings(), SystemClock.elapsedRealtime());
            bound = address;
            if (low != alerts.getLowArmed() || full != alerts.getFullArmed()) notifier.save(bound, alerts.getLowArmed(), alerts.getFullArmed());
        }
        if (fired.isEmpty()) return;
        main.post(() -> {
            if (closed || !bound.equals(address)) return;
            HubBundles.State s = state;
            notifier.show(fired, headsetName(s), s.control.model, s.product, preferences.getBoolean("battery_alerts", true));
        });
    }

    /** With the screen off and no control channel nothing refreshes the readings. Main thread. */
    private void sight() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(this::sight); return; }
        boolean live = scan.screenOn() || controlConnected();
        synchronized (this) { alerts.sight(live, SystemClock.elapsedRealtime()); }
    }

    private static int level(Map<Integer, Reading> readings, int component) {
        Reading reading = readings.get(component);
        return reading == null || reading.getLevel() == null ? -1 : reading.getLevel();
    }

    private static boolean charging(Map<Integer, Reading> readings, int component) {
        Reading reading = readings.get(component);
        return reading != null && reading.getLevel() != null && reading.getCharging();
    }

    // State

    private void publish() {
        publish(false);
    }

    private void publishImmediate() {
        publish(true);
    }

    private void publish(boolean immediate) {
        HubBundles.State next;
        synchronized (this) {
            if (closed) return;
            boolean bound = !address.isEmpty();
            boolean replace = bound && preferences.getBoolean("popup_enabled", true);
            Boolean open = lid.open();
            int lidState = open == null ? HubBundles.LID_UNKNOWN : open ? HubBundles.LID_OPEN : HubBundles.LID_CLOSED;
            int model = product >= 0 ? product : preferences.getInt("panel_product", -1);
            String effectiveModel = !control.model.isEmpty() ? control.model
                : !confirmedModel.isEmpty() ? confirmedModel
                : (address.equalsIgnoreCase(preferences.getString("address", ""))
                    ? nonNull(preferences.getString("panel_model", "")) : "");
            HubBundles.Control publishedControl = control;
            HubBundles.Spatial publishedSpatial = hostOwned
                ? hostHeadTracking.merge(withPending(spatial, spatialPending))
                : HubBundles.Spatial.IDLE;
            if (hostOwned) {
                publishedControl = new HubBundles.Control(
                    control.connected, control.model, control.name, control.firmware,
                    control.batteries, control.controls, control.ancPending, control.refreshUntil,
                    control.audioRoute, publishedSpatial.compatible,
                    publishedSpatial.bridge && publishedSpatial.capable && publishedSpatial.route,
                    publishedSpatial.pending, control.wearCount);
            }
            next = new HubBundles.State(address, ledger.getReadings(), lidState, model, effectiveModel,
                publishedControl, callback != null, hostOwned, sessionGeneration, equalizer, pendingControls,
                pendingValues, adaptiveTarget, wearPrimary, wearSecondary, earDetectionStatus,
                conversation, publishedSpatial, replace, scan.mode(),
                parser.broadcasts, parser.trusted, parser.candidates, parser.matches, started);
            state = next;
        }
        Runnable dispatch = immediate ? this::notifyNow : this::scheduleNotify;
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch.run();
        else main.post(dispatch);
    }

    private final Runnable notifyTask = () -> {
        notifyPending = false;
        HubBundles.State current = state;
        if (closed || current.sameContent(announced)) return;
        announced = current;
        notifyConsumers(current);
    };

    private void scheduleNotify() {
        if (notifyPending || closed) return;
        notifyPending = true;
        main.postDelayed(notifyTask, NOTIFY_WINDOW_MS);
    }

    private void notifyNow() {
        if (closed) return;
        main.removeCallbacks(notifyTask);
        notifyPending = false;
        notifyTask.run();
    }

    private void notifyConsumers(HubBundles.State current) {
        Bundle options = shareIdentity();
        for (String consumer : CONSUMERS) {
            try {
                context.sendBroadcast(new Intent(HubWire.CHANGED).setPackage(consumer).addFlags(Intent.FLAG_RECEIVER_FOREGROUND), null, options);
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Hub change notice failed: " + consumer, error);
            }
        }
        reader.changed();
        widget.update(current);
        callApp(HubWire.ON_STATE, current.toBundle());
    }

    private void callApp(int code, Bundle payload) {
        IBinder target;
        synchronized (this) { target = callback; }
        if (target != null) send(target, code, payload);
    }

    /** Oneway, so a stuck app never holds the host's main thread. */
    private static void send(IBinder target, int code, Bundle payload) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(HubWire.CALLBACK_DESCRIPTOR);
            data.writeBundle(payload);
            target.transact(code, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Hub callback failed", error);
        } finally {
            data.recycle();
        }
    }

    // App link

    private void unlinkCallback() {
        if (callback != null && death != null) {
            try { callback.unlinkToDeath(death, 0); } catch (RuntimeException ignored) {}
        }
        callback = null;
        death = null;
    }

    private void appDied(IBinder dead) {
        synchronized (this) {
            if (closed || callback != dead) return;
            unlinkCallback();
        }
        DiagnosticLog.i(TAG, "App left the hub");
        sight();
        publish();
        scan.refresh();
    }

    /** The control channel's readings start to age from now; its live fields no longer hold. */
    private void loseControl() {
        if (control.connected) controlLostAt = SystemClock.elapsedRealtime();
        control = HubBundles.Control.DISCONNECTED;
        equalizer = null;
        pendingControls = new int[0];
        pendingValues = Collections.emptyMap();
        adaptiveTarget = -1;
        wearPrimary = -1;
        wearSecondary = -1;
        conversation = HubBundles.Conversation.IDLE;
        spatialPending = false;
    }

    private void bind(String next) {
        if (next == null || next.isEmpty() || next.equalsIgnoreCase(address)) return;
        address = next;
        hostOwned = preferences.getBoolean("host_managed", true);
        confirmedModel = "";
        equalizer = null;
        pendingControls = new int[0];
        pendingValues = Collections.emptyMap();
        adaptiveTarget = -1;
        wearPrimary = -1;
        wearSecondary = -1;
        conversation = HubBundles.Conversation.IDLE;
        spatial = HubBundles.Spatial.IDLE;
        spatialPending = false;
        keys.forgetUnless(next);
        ledger.clear();
        connectionNotice.reset();
        presentationRefresh.onCleared();
        main.post(popupPresenter::cancelNotification);
        alerts = notifier.restore(next);
        product = -1;
        sessionGeneration = hostSession.configure(hostOwned, address);
        DiagnosticLog.i(TAG, "Hub bound to a new headset");
    }

    private void onHostConnected(long generation, boolean audioRoute, boolean a2dpConnected, boolean wasReadback) {
        String bound;
        String modelNow;
        String fwNow;
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
            bound = address;
            connectionNotice.onSessionOpened(wasReadback, a2dpConnected);
            if (wasReadback && control.refreshUntil > SystemClock.elapsedRealtime()) {
                control = new HubBundles.Control(true, control.model, control.name, control.firmware,
                    control.batteries, control.controls, containsPending(pendingControls, 0x0d),
                    control.refreshUntil, audioRoute, false, false, false, control.wearCount);
            } else {
                control = new HubBundles.Control(true, confirmedModel, "", "", Collections.emptyList(),
                    Collections.emptyMap(), containsPending(pendingControls, 0x0d), 0L, audioRoute, false, false, false, -1);
                equalizer = null;
                pendingValues = Collections.emptyMap();
                adaptiveTarget = -1;
                wearPrimary = -1;
                wearSecondary = -1;
            }
            modelNow = control.model.isEmpty() ? confirmedModel : control.model;
            fwNow = control.firmware;
        }
        earDetection.onConnected(bound, wasReadback);
        hostConversation.onConnected(bound, wasReadback);
        hostHeadTracking.configure(true, bound, modelNow, fwNow, true, generation);
        requestSpatialRefresh();
        sight();
        publish();
        scan.refresh();
    }

    private void onHostSnapshot(long generation, boolean connected, String model, String name, String firmware,
            Map<Integer, int[]> controls, int[] eq, int[] pending, Map<Integer, Integer> pendingVals,
            int adaptive, long refreshUntil, int nextWearPrimary, int nextWearSecondary,
            int wearCount, boolean audioRoute) {
        int val28 = -1;
        boolean pending28;
        boolean ownedNow;
        String boundNow;
        String resolvedModel;
        String resolvedFirmware;
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
            if (model != null && !model.isEmpty()) confirmedModel = model;
            resolvedModel = !nonNull(model).isEmpty() ? model : confirmedModel;
            String resolvedName = !nonNull(name).isEmpty() ? name : control.name;
            resolvedFirmware = !nonNull(firmware).isEmpty() ? firmware : control.firmware;
            equalizer = eq == null ? null : eq.clone();
            pendingControls = pending == null ? new int[0] : pending.clone();
            pendingValues = pendingVals == null || pendingVals.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(pendingVals));
            adaptiveTarget = adaptive >= 0 && adaptive <= 100 ? adaptive : -1;
            wearPrimary = nextWearPrimary;
            wearSecondary = nextWearSecondary;
            int[] arr28 = controls == null ? null : controls.get(0x28);
            if (arr28 != null && arr28.length > 0) val28 = arr28[0];
            pending28 = containsPending(pendingControls, 0x28);
            control = new HubBundles.Control(connected, resolvedModel, resolvedName, resolvedFirmware,
                control.batteries, controls, containsPending(pendingControls, 0x0d), refreshUntil,
                audioRoute, false, false, false, wearCount);
            ownedNow = hostOwned;
            boundNow = address;
        }
        hostConversation.onControl28Changed(val28, pending28);
        hostHeadTracking.configure(ownedNow, boundNow, resolvedModel, resolvedFirmware, connected, generation);
        publish();
    }

    private void onHostWearing(long generation, String devAddress, Event.Wearing wearing) {
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration || !devAddress.equalsIgnoreCase(address)) {
                return;
            }
            wearPrimary = wearing.getPrimary().getWire();
            wearSecondary = wearing.getSecondary().getWire();
        }
        earDetection.onWearing(wearing, devAddress);
        hostConversation.onWearing(wearing, devAddress);
        publish();
    }

    private void onHostConversation(long generation, String devAddress, Event.Conversation conv) {
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration || !devAddress.equalsIgnoreCase(address)) {
                DiagnosticLog.i(HostConversation.TAG, "Conversation 0x4B ignored: subtype=" + conv.getSubtype()
                    + " status=" + conv.getStatus() + " closed=" + closed + " owned=" + hostOwned
                    + " generationMatch=" + (generation == sessionGeneration)
                    + " addressMatch=" + devAddress.equalsIgnoreCase(address));
                return;
            }
        }
        hostConversation.onEvent(conv, devAddress);
    }

    private void onHostAudioSource(long generation, int source) {
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
        }
        hostConversation.onAudioSource(source);
    }

    private void onHostMotionPacket(long generation, byte[] packet) {
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
        }
        hostHeadTracking.onMotionPacket(generation, packet);
    }

    private void onHostMotionStateChanged(boolean urgent) {
        synchronized (this) {
            if (closed || spatialPending) return;
        }
        if (urgent) publishImmediate();
        else publish();
    }

    private void onHostConversationChanged(HubBundles.Conversation snapshot) {
        synchronized (this) {
            if (closed || conversation.sameContent(snapshot)) return;
            conversation = snapshot == null ? HubBundles.Conversation.IDLE : snapshot;
        }
        publish();
    }

    private void onHostEarStatusChanged(int status) {
        synchronized (this) {
            if (closed || earDetectionStatus == status) return;
            earDetectionStatus = status;
        }
        publish();
    }

    private void onHostCommandResult(HubBundles.CommandResult result) {
        if (result == null) return;
        synchronized (this) {
            if (closed || !hostOwned || result.sessionGeneration != sessionGeneration) return;
        }
        callApp(HubWire.ON_COMMAND_RESULT, result.toBundle());
    }

    private static boolean containsPending(int[] pending, int id) {
        if (pending == null) return false;
        for (int p : pending) if (p == id) return true;
        return false;
    }

    private void onHostBatteries(long generation, List<Battery> values) {
        long now = SystemClock.elapsedRealtime();
        boolean readingsChanged;
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
            control = new HubBundles.Control(control.connected, control.model, control.name, control.firmware,
                values, control.controls, control.ancPending, control.refreshUntil, control.audioRoute,
                control.spatialEnabled, control.spatialAvailable, control.spatialPending, control.wearCount);
            expireLedgerLocked(now);
            readingsChanged = ledger.apply(values, true, true, now);
            connectionNotice.onBatteries(values);
        }
        sight();
        alert();
        if (readingsChanged) publishImmediate();
        else publish();
        maybeShowConnectionNotice(readingsChanged, now);
        scan.refresh();
    }

    private void maybeShowConnectionNotice(boolean readingsChanged, long now) {
        String bound;
        synchronized (this) {
            if (closed || !hostOwned) return;
            bound = address;
        }
        boolean sysAudio = !bound.isEmpty() && NativeControlHost.isSystemAudioConnected(context, bound);
        ConnectionNoticePolicy.Decision decision;
        synchronized (this) {
            if (closed || !hostOwned || !bound.equalsIgnoreCase(address)) return;
            if (sysAudio) connectionNotice.onAudioChanged(true);
            boolean enabled = preferences.getBoolean("connection_popup", true);
            decision = connectionNotice.evaluate(enabled, now);
        }
        if (decision == ConnectionNoticePolicy.Decision.SHOW) {
            publishImmediate();
            main.post(this::showConnectionNotice);
        } else {
            if (decision == ConnectionNoticePolicy.Decision.DISABLED
                    || decision == ConnectionNoticePolicy.Decision.COOLDOWN) {
                DiagnosticLog.i(TAG, "Host connection notice skipped: " + decision);
            }
            if (readingsChanged) {
                main.post(() -> refreshActivePresentation(now));
            }
        }
    }

    private void showConnectionNotice() {
        HubBundles.State current;
        synchronized (this) {
            if (closed || !hostOwned || address.isEmpty()) return;
            current = state;
        }
        if (current.address.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        String name = headsetName(current);
        PendingIntent target = popupTarget(current);
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        boolean locked = keyguard != null && keyguard.isKeyguardLocked();
        boolean interactive = power == null || power.isInteractive();
        if (!interactive || locked) {
            DiagnosticLog.i(TAG, "Host connection notice: notification");
            popupPresenter.postNotification(current, name, HostPopupPresenter.REASON_CONNECTED, target);
            synchronized (this) {
                presentationRefresh.onShown(
                    PresentationRefreshPolicy.Surface.NOTIFICATION, current.readings, now);
            }
            return;
        }
        PopupDriver.Foreground fg = PopupDriver.foreground(context);
        if (fg.dialogOnTop()) {
            synchronized (this) { presentationRefresh.onCleared(); }
            return;
        }
        try {
            PopupDriver.Request request = popupRequest(false, !fg.desktop());
            boolean shown = fg.desktop()
                ? PopupDriver.showDialog(context, request)
                : PopupDriver.showIsland(context, request);
            if (shown) {
                synchronized (this) {
                    if (fg.desktop()) {
                        presentationRefresh.onCleared();
                    } else {
                        presentationRefresh.onShown(
                            PresentationRefreshPolicy.Surface.ISLAND, current.readings, now);
                    }
                }
                DiagnosticLog.i(TAG, "Host connection notice: " + (fg.desktop() ? "native dialog" : "native island"));
                return;
            }
            DiagnosticLog.w(TAG, "Native connection popup rejected");
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Native connection popup unavailable", error);
        }
        DiagnosticLog.i(TAG, "Host connection notice: notification fallback");
        popupPresenter.postNotification(current, name, HostPopupPresenter.REASON_CONNECTED, target);
        synchronized (this) {
            presentationRefresh.onShown(
                PresentationRefreshPolicy.Surface.NOTIFICATION, current.readings, now);
        }
    }

    private void refreshActivePresentation(long now) {
        if (closed) return;
        HubBundles.State current = state;
        if (current.address.isEmpty()) return;
        PresentationRefreshPolicy.Action action;
        synchronized (this) {
            action = presentationRefresh.onReadings(current.readings, now);
        }
        if (action == PresentationRefreshPolicy.Action.UPDATE_NOTIFICATION) {
            popupPresenter.updateNotificationIfActive(current, headsetName(current), popupTarget(current));
            if (!popupPresenter.isActive()) {
                synchronized (this) { presentationRefresh.onCleared(); }
            }
            return;
        }
        if (action == PresentationRefreshPolicy.Action.RESHOW_ISLAND) {
            KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
            PowerManager power = context.getSystemService(PowerManager.class);
            boolean locked = keyguard != null && keyguard.isKeyguardLocked();
            boolean interactive = power == null || power.isInteractive();
            if (!interactive || locked) return;
            PopupDriver.Foreground fg = PopupDriver.foreground(context);
            if (fg.desktop() || fg.dialogOnTop()) return;
            try {
                if (PopupDriver.showIsland(context, popupRequest(false, true))) {
                    synchronized (this) { connectionNotice.onIslandRefreshed(now); }
                    DiagnosticLog.i(TAG, "Refreshed native headset island with battery readings");
                }
            } catch (Throwable error) {
                DiagnosticLog.w(TAG, "Native headset island refresh unavailable", error);
            }
        }
    }

    private void onHostKeys(long generation, String devAddress, Map<Integer, byte[]> pushedKeys) {
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration || !devAddress.equalsIgnoreCase(address)) return;
            try {
                byte[] irk = pushedKeys.get(KeyVault.IRK);
                byte[] enc = pushedKeys.get(KeyVault.ENC);
                if (irk != null) keys.put(address, KeyVault.IRK, irk);
                if (enc != null) keys.put(address, KeyVault.ENC, enc);
            } catch (Exception error) {
                DiagnosticLog.w(TAG, "Host key storage failed", error);
                return;
            }
        }
        publish();
        scan.refresh();
    }

    private void onHostDisconnected(long generation) {
        String bound;
        String modelNow;
        String fwNow;
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
            bound = address;
            modelNow = confirmedModel;
            fwNow = control.firmware;
            connectionNotice.onSessionDisconnected();
            loseControl();
        }
        earDetection.onDisconnected();
        hostConversation.onDisconnected();
        hostHeadTracking.configure(true, bound, modelNow, fwNow, false, generation);
        if (hostOwned) requestSpatialRefresh();
        sight();
        publish();
        scan.refresh();
    }

    private void onHostAudioReadyChanged(long generation, boolean a2dpConnected) {
        synchronized (this) {
            if (closed || !hostOwned || generation != sessionGeneration) return;
            connectionNotice.onAudioChanged(a2dpConnected);
        }
        maybeShowConnectionNotice(false, SystemClock.elapsedRealtime());
    }

    private void onHostBondLost(long generation, String devAddress) {
        boolean owned;
        boolean earAuto;
        String bound;
        long gen;
        synchronized (this) {
            if (closed || !devAddress.equalsIgnoreCase(address)) return;
            confirmedModel = "";
            keys.forgetUnless("");
            ledger.clear();
            connectionNotice.reset();
            presentationRefresh.onCleared();
            loseControl();
            sessionGeneration = hostSession.configure(hostOwned, address);
            owned = hostOwned;
            earAuto = earAutomation;
            bound = address;
            gen = sessionGeneration;
        }
        main.post(popupPresenter::cancelNotification);
        earDetection.configure(owned, earAuto, bound);
        hostConversation.configure(owned, bound);
        hostHeadTracking.configure(owned, bound, "", "", false, gen);
        if (owned) requestSpatialRefresh();
        DiagnosticLog.i(TAG, "Host cleared state after headset unbonded");
        sight();
        publish();
        scan.refresh();
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString(HubWire.DESCRIPTOR); return true; }
        if (Binder.getCallingUid() != appUid) throw new SecurityException("Unsupported caller");
        data.enforceInterface(HubWire.DESCRIPTOR);
        Bundle request = data.readBundle(getClass().getClassLoader());
        Bundle response = new Bundle();
        int status;
        long identity = Binder.clearCallingIdentity();
        try {
            status = execute(code, request == null ? new Bundle() : request, response);
        } catch (Throwable error) {
            status = HubWire.FAILED;
            response.putString("status", error.getClass().getSimpleName());
            DiagnosticLog.w(TAG, "Hub request " + code + " failed", error);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (reply != null) { reply.writeNoException(); reply.writeInt(status); reply.writeBundle(response); }
        return true;
    }

    private int execute(int code, Bundle request, Bundle response) throws Exception {
        synchronized (this) {
            // A retired generation guarantees nothing ran; the app reconnects to the new one.
            if (closed || !ReloadLifecycle.isActive()) { response.putBoolean("retired", true); return HubWire.FAILED; }
        }
        switch (code) {
            case HubWire.HELLO: return hello(HubBundles.Hello.from(request), response);
            case HubWire.GET_STATE:
                response.putAll(state.toBundle());
                return HubWire.OK;
            case HubWire.GET_DIAGNOSTICS:
                response.putInt("scanMode", state.scanMode);
                response.putInt("scanStarts", scan.starts());
                response.putBoolean("hostOwned", state.hostOwned);
                response.putLong("sessionGeneration", state.sessionGeneration);
                response.putBoolean("hostConnected", state.hostOwned && state.control.connected);
                Bundle reports = new Bundle();
                for (java.util.Map.Entry<String, Bundle> entry : capabilities.entrySet()) reports.putBundle(entry.getKey(), entry.getValue());
                response.putBundle("capabilities", reports);
                return HubWire.OK;
            case HubWire.REQUEST_POPUP: {
                if (state.address.isEmpty()) return HubWire.FAILED;
                PopupDriver.Request popup = popupRequest(request.getBoolean("preview"), request.getBoolean("island"));
                response.putBoolean("shown", PopupDriver.show(context, popup));
                return HubWire.OK;
            }
            case HubWire.SET_ALIAS:
                return setAlias(HubBundles.Alias.from(request), response);
            case HubWire.SET_HOST_MODE:
                return setHostMode(HubBundles.HostMode.from(request), response);
            case HubWire.REQUEST_RECONNECT: {
                boolean owned;
                synchronized (this) {
                    if (callback == null) return HubWire.DENIED;
                    owned = hostOwned;
                }
                if (!owned) return HubWire.FAILED;
                hostSession.requestReconnect();
                return HubWire.OK;
            }
            case HubWire.SUBMIT_CONTROL: {
                synchronized (this) {
                    if (callback == null) return HubWire.DENIED;
                    if (!hostOwned) return HubWire.FAILED;
                }
                HubBundles.CommandRequest cmd = HubBundles.CommandRequest.from(request);
                HubBundles.CommandResult result = hostSession.submitControl(cmd.address, cmd.sessionGeneration,
                    cmd.id, cmd.values);
                response.putAll(result.toBundle());
                return HubWire.OK;
            }
            case HubWire.SET_EAR_AUTOMATION: {
                boolean owned;
                boolean earAuto;
                String bound;
                synchronized (this) {
                    if (closed || callback == null) return HubWire.DENIED;
                    earAutomation = request.getBoolean("enabled", false);
                    owned = hostOwned;
                    earAuto = earAutomation;
                    bound = address;
                }
                earDetection.configure(owned, earAuto, bound);
                publish();
                response.putAll(state.toBundle());
                return HubWire.OK;
            }
            case HubWire.SPATIAL_ACTION: {
                synchronized (this) {
                    if (closed || callback == null) return HubWire.DENIED;
                    if (!hostOwned) return HubWire.FAILED;
                }
                int action = request.getInt("action", -1);
                Bundle error = new Bundle();
                boolean ok = true;
                switch (action) {
                    case HubBundles.SPATIAL_ACTION_OFF:
                        ok = applySpatialFixed("", false, error);
                        break;
                    case HubBundles.SPATIAL_ACTION_FIXED:
                        ok = applySpatialFixed("", true, error);
                        break;
                    case HubBundles.SPATIAL_ACTION_HEAD_TRACKING:
                        hostHeadTracking.startTracking();
                        break;
                    case HubBundles.SPATIAL_ACTION_BEGIN_CALIBRATION:
                        hostHeadTracking.beginCalibration();
                        break;
                    case HubBundles.SPATIAL_ACTION_CALIBRATE_STEP:
                        hostHeadTracking.calibrateStep();
                        break;
                    case HubBundles.SPATIAL_ACTION_CANCEL_CALIBRATION:
                        hostHeadTracking.cancelCalibration();
                        break;
                    case HubBundles.SPATIAL_ACTION_RECENTER:
                        hostHeadTracking.recenter();
                        break;
                    case HubBundles.SPATIAL_ACTION_SYNC_CALIBRATION:
                        hostHeadTracking.syncCalibration(
                            request.getString("address", ""),
                            request.getString("model", ""),
                            request.getString("firmware", ""),
                            request.getDoubleArray("matrix"));
                        break;
                    default:
                        return HubWire.FAILED;
                }
                response.putAll(state.toBundle());
                if (!ok) {
                    String err = error.getString("status", "");
                    if (!err.isEmpty()) response.putString("status", err);
                }
                return ok ? HubWire.OK : HubWire.FAILED;
            }
            default:
                return HubWire.FAILED;
        }
    }

    private int setHostMode(HubBundles.HostMode mode, Bundle response) {
        boolean owned;
        boolean earAuto;
        String bound;
        String modelNow;
        String fwNow;
        boolean connNow;
        long gen;
        synchronized (this) {
            if (closed || callback == null) return HubWire.DENIED;
            if (!mode.address.isEmpty()) bind(mode.address);
            if (mode.enabled && address.isEmpty()) return HubWire.FAILED;
            if (hostOwned != mode.enabled) {
                hostOwned = mode.enabled;
                connectionNotice.reset();
                loseControl();
                if (!hostOwned) spatial = HubBundles.Spatial.IDLE;
                sessionGeneration = hostSession.configure(hostOwned, address);
                DiagnosticLog.i(TAG, "Hub AACP ownership switched to " + (hostOwned ? "host" : "app")
                    + " (gen=" + sessionGeneration + ")");
            } else if (hostOwned) {
                sessionGeneration = hostSession.configure(true, address);
            }
            owned = hostOwned;
            earAuto = earAutomation;
            bound = address;
            modelNow = confirmedModel.isEmpty() ? control.model : confirmedModel;
            fwNow = control.firmware;
            connNow = control.connected;
            gen = sessionGeneration;
        }
        earDetection.configure(owned, earAuto, bound);
        hostConversation.configure(owned, bound);
        hostHeadTracking.configure(owned, bound, modelNow, fwNow, connNow, gen);
        sight();
        if (owned) {
            requestSpatialRefresh();
            publish();
        } else {
            publishImmediate();
        }
        scan.refresh();
        response.putAll(state.toBundle());
        return HubWire.OK;
    }

    private static String nonNull(String value) { return value == null ? "" : value; }

    private synchronized int setAlias(HubBundles.Alias alias, Bundle response) {
        if (closed || callback == null || alias.address.isEmpty() || !address.equalsIgnoreCase(alias.address)) {
            return HubWire.DENIED;
        }
        if (alias.name.isBlank() || alias.name.length() > HubWire.MAX_ALIAS_LENGTH) return HubWire.FAILED;

        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        int result;
        if (adapter == null || !adapter.isEnabled()) {
            result = BluetoothStatusCodes.ERROR_BLUETOOTH_NOT_ENABLED;
        } else {
            BluetoothDevice device = adapter.getRemoteDevice(address);
            result = device.getBondState() == BluetoothDevice.BOND_BONDED
                ? device.setAlias(alias.name) : BluetoothStatusCodes.ERROR_DEVICE_NOT_BONDED;
        }
        response.putInt(HubWire.BLUETOOTH_STATUS, result);
        return result == BluetoothStatusCodes.SUCCESS ? HubWire.OK : HubWire.FAILED;
    }

    private int hello(HubBundles.Hello hello, Bundle response) throws RemoteException {
        response.putInt("version", HubWire.VERSION);
        if (hello.version != HubWire.VERSION) {
            DiagnosticLog.w(TAG, "Hub version mismatch: app " + hello.version + ", host " + HubWire.VERSION);
            return HubWire.VERSION_MISMATCH;
        }
        if (hello.callback == null) return HubWire.FAILED;
        boolean owned;
        boolean earAuto;
        String bound;
        String modelNow;
        String fwNow;
        boolean connNow;
        long gen;
        synchronized (this) {
            unlinkCallback();
            IBinder link = hello.callback;
            IBinder.DeathRecipient recipient = () -> appDied(link);
            link.linkToDeath(recipient, 0);
            callback = link;
            death = recipient;
            popupCredential = hello.popupCredential;
            if (!hello.address.isEmpty() && !hello.address.equalsIgnoreCase(address)) bind(hello.address);
            owned = hostOwned;
            earAuto = earAutomation;
            bound = address;
            modelNow = confirmedModel.isEmpty() ? control.model : confirmedModel;
            fwNow = control.firmware;
            connNow = control.connected;
            gen = sessionGeneration;
        }
        earDetection.configure(owned, earAuto, bound);
        hostConversation.configure(owned, bound);
        hostHeadTracking.configure(owned, bound, modelNow, fwNow, connNow, gen);
        sight();
        publish();
        scan.refresh();
        response.putAll(state.toBundle());
        DiagnosticLog.i(TAG, "App joined the hub");
        return HubWire.OK;
    }
}
