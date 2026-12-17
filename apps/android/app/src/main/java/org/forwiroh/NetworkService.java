package org.forwiroh;

import android.app.*;
import android.content.*;
import android.net.VpnService;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.LinkProperties;
import android.net.wifi.WifiManager;
import android.os.*;
import android.system.OsConstants;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** One endpoint owner for the UI, background socket tunnels and optional VPN. */
public final class NetworkService extends VpnService {
    static final String STOP = "org.gatez.app.STOP";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService lifecycle = Executors.newSingleThreadExecutor();
    private final ThreadPoolExecutor commands = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32));
    private final LocalBinder binder = new LocalBinder();
    private volatile RustCore core;
    private volatile boolean stopping;
    private volatile String error;
    private volatile String vpnId;
    private volatile boolean pumping;
    private volatile long lastAccessLogMs;
    private ParcelFileDescriptor tun;
    private FileOutputStream tunOutput;
    private Thread outgoing, incoming;
    private Runnable observer;
    // Screen-off survival: Doze/suspend would otherwise stall the process past
    // the QUIC idle timeout and drop every peer session while the screen is off.
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean screenReceiverRegistered;
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) { GatezLog.i("reconnect", "Layar menyala, coba sambung ulang"); reconnectAllNow(); }
        }
    };
    // Auto-reconnect state. keepConnected is persisted so a sticky restart
    // after process death can restore peer sessions (never tunnels/VPN).
    private static final String PREFS = "gatez-reconnect";
    private static final String PREF_PEERS = "keep_connected_peers";
    private static final long[] RECONNECT_BACKOFF_MS = {5_000, 15_000, 30_000, 60_000};
    private final Set<String> keepConnected = ConcurrentHashMap.newKeySet();
    private final Set<String> connectedPeers = ConcurrentHashMap.newKeySet();
    private final Set<String> intentionallyDisconnected = ConcurrentHashMap.newKeySet();
    private final Set<String> reconnectInFlight = ConcurrentHashMap.newKeySet();
    private final Map<String, Integer> reconnectAttempts = new ConcurrentHashMap<>();
    private final Map<String, Runnable> reconnectTasks = new ConcurrentHashMap<>();
    private final Runnable notifyNetwork = () -> {
        if (ready()) request(json("op", "network_change"), (data, failure) -> { });
    };
    private final ConnectivityManager.NetworkCallback networkChanges = new ConnectivityManager.NetworkCallback() {
        private void changedNetwork() { main.removeCallbacks(notifyNetwork); main.postDelayed(notifyNetwork, 250); }
        @Override public void onAvailable(Network network) { GatezLog.i("network", "Jaringan tersedia"); changedNetwork(); reconnectAllNow(); }
        @Override public void onLost(Network network) { GatezLog.w("network", "Jaringan hilang"); changedNetwork(); }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) { changedNetwork(); }
    };

    public final class LocalBinder extends Binder { NetworkService service() { return NetworkService.this; } }
    interface Result { void done(Object data, String error); }
    static JSONObject json(Object... pairs) {
        JSONObject value = new JSONObject();
        try { for (int i = 0; i < pairs.length; i += 2) value.put((String)pairs[i], pairs[i + 1]); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
        return value;
    }
    @Override public IBinder onBind(Intent intent) {
        return SERVICE_INTERFACE.equals(intent.getAction()) ? super.onBind(intent) : binder;
    }
    @Override public void onCreate() {
        super.onCreate();
        GatezLog.init(this);
        GatezLog.i("service", "Networking dimulai");
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("network", "Active networking", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, NetworkService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        startForeground(1, new Notification.Builder(this, "network").setSmallIcon(R.drawable.ic_network)
                .setContentTitle("Gatez networking active").setContentText("Paired peers and tunnels remain available")
                .setContentIntent(open).setOngoing(true).addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build());
        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(networkChanges, main);
        acquireLocks();
        try {
            IntentFilter screenFilter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(screenOn, screenFilter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(screenOn, screenFilter);
            screenReceiverRegistered = true;
        } catch (RuntimeException ignored) { /* reconnect still runs on network return */ }
        keepConnected.addAll(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getStringSet(PREF_PEERS, Collections.emptySet()));
        lifecycle.execute(() -> {
            try {
                byte[] key = Identity.load(this);
                try {
                    for (int attempt = 0; attempt < 6; attempt++) {
                        if (stopping) return;
                        try { core = new RustCore(this, new File(getNoBackupFilesDir(), "state").getPath(), key); break; }
                        catch (IllegalStateException e) {
                            // A previous service may still be releasing its endpoint after Stop.
                            if (attempt == 5 || !String.valueOf(e.getMessage()).contains("state is already in use")) throw e;
                            Thread.sleep(100L << attempt);
                        }
                    }
                }
                finally { Arrays.fill(key, (byte)0); }
                new Thread(() -> {
                    try {
                        while (!stopping) {
                            JSONObject event = core.event();
                            if (event == null) break;
                            // Event contents (peer IDs, destinations) are never logged.
                            if (event.has("error")) { error = event.optString("error"); GatezLog.e("core", error); }
                            onCoreEvent(event);
                            changed();
                        }
                    } catch (Exception e) { if (!stopping) report(e); }
                }, "forwiroh-events").start();
                // Sticky restart after process death: restore peer sessions only.
                // Tunnels and VPN are never recreated silently.
                GatezLog.i("service", "Core siap, peer tersimpan: " + keepConnected.size());
                for (String peer : keepConnected) scheduleReconnect(peer, true, true);
                changed();
            } catch (Exception e) { report(e); main.post(() -> { shutdown(); stopSelf(); }); }
        });
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            shutdown(); stopSelf();
            return START_NOT_STICKY;
        }
        // Restart after process death so peer sessions can reconnect; tunnels
        // and VPN are still never recreated silently.
        return START_STICKY;
    }
    private void acquireLocks() {
        try {
            PowerManager power = getSystemService(PowerManager.class);
            if (power != null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Gatez:networking");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (RuntimeException ignored) { wakeLock = null; }
        try {
            WifiManager wifi = getApplicationContext().getSystemService(WifiManager.class);
            if (wifi != null) {
                int mode = Build.VERSION.SDK_INT >= 29
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL;
                wifiLock = wifi.createWifiLock(mode, "Gatez:networking");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (RuntimeException ignored) { wifiLock = null; }
    }
    private void releaseLocks() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); }
        catch (RuntimeException ignored) { }
        wifiLock = null;
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (RuntimeException ignored) { }
        wakeLock = null;
    }
    private void persistKeepConnected() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putStringSet(PREF_PEERS, new HashSet<>(keepConnected)).apply();
    }
    private void onCoreEvent(JSONObject event) {
        String type = event.optString("event");
        String peer = event.optString("peer");
        // Log event kind and short peer only: never destinations or hosts.
        if ("access_request".equals(type)) {
            // Throttle: a busy SOCKS peer can open many connections a minute.
            long now = System.currentTimeMillis();
            if (now - lastAccessLogMs >= 10_000) {
                lastAccessLogMs = now;
                GatezLog.i("access", event.optString("kind", "tcp") + " dari "
                        + event.optString("name", GatezLog.peer(peer)));
            }
        } else if (!type.isEmpty() && !"peers_changed".equals(type)
                && !"tunnels_changed".equals(type) && !"resync".equals(type)
                && !"packet_dropped".equals(type)) {
            String reason = event.optString("reason");
            GatezLog.i("event", type + (peer.isEmpty() ? "" : " peer=" + GatezLog.peer(peer))
                    + (reason.isEmpty() ? "" : " reason=" + reason));
        }
        if (peer.isEmpty()) return;
        if ("connected".equals(type)) {
            connectedPeers.add(peer);
            intentionallyDisconnected.remove(peer);
            if (keepConnected.add(peer)) persistKeepConnected();
            reconnectAttempts.remove(peer);
            cancelReconnect(peer);
        } else if ("disconnected".equals(type)
                && event.has("connected") && !event.optBoolean("connected")) {
            connectedPeers.remove(peer);
            if ("requested".equals(event.optString("reason"))) {
                // Authoritative manual disconnect; also cleans up a late
                // "connected" event that raced with the disconnect request.
                intentionallyDisconnected.add(peer);
                reconnectAttempts.remove(peer);
                cancelReconnect(peer);
                if (keepConnected.remove(peer)) persistKeepConnected();
            } else if (keepConnected.contains(peer)
                    && !intentionallyDisconnected.contains(peer)) {
                scheduleReconnect(peer, false, false);
            }
        }
    }
    private void cancelReconnect(String peer) {
        Runnable task = reconnectTasks.remove(peer);
        if (task != null) main.removeCallbacks(task);
    }
    /** Screen back on / network back: retry now instead of waiting out backoff. */
    private void reconnectAllNow() {
        if (stopping) return;
        for (String peer : keepConnected) {
            if (intentionallyDisconnected.contains(peer)) continue;
            reconnectAttempts.put(peer, 0);
            scheduleReconnect(peer, true, true);
        }
    }
    private void scheduleReconnect(String peer, boolean immediate, boolean force) {
        if (stopping || intentionallyDisconnected.contains(peer)
                || !keepConnected.contains(peer)) return;
        if (!force && connectedPeers.contains(peer)) return;
        Runnable existing = reconnectTasks.get(peer);
        if (existing != null) {
            if (!immediate) return; // one pending attempt per peer is enough
            main.removeCallbacks(existing);
            reconnectTasks.remove(peer, existing);
        }
        int attempt = reconnectAttempts.getOrDefault(peer, 0);
        long delay = immediate ? 500
                : RECONNECT_BACKOFF_MS[Math.min(attempt, RECONNECT_BACKOFF_MS.length - 1)];
        Runnable task = () -> {
            reconnectTasks.remove(peer);
            if (stopping || intentionallyDisconnected.contains(peer)
                    || !keepConnected.contains(peer)) return;
            if (!force && connectedPeers.contains(peer)) return;
            if (!ready()) { scheduleReconnect(peer, false, force); return; }
            if (!reconnectInFlight.add(peer)) return; // completion reschedules on failure
            reconnectAttempts.put(peer, attempt + 1);
            // peer_services dials the peer, so it doubles as the reconnect probe.
            request(json("op", "peer_services", "peer", peer), (data, failure) -> {
                reconnectInFlight.remove(peer);
                if (failure == null) {
                    GatezLog.i("reconnect", "Berhasil tersambung peer=" + GatezLog.peer(peer));
                    if (!intentionallyDisconnected.contains(peer)) connectedPeers.add(peer);
                    reconnectAttempts.remove(peer);
                    changed();
                } else {
                    GatezLog.w("reconnect", "Gagal peer=" + GatezLog.peer(peer) + ": " + failure);
                    connectedPeers.remove(peer);
                    scheduleReconnect(peer, false, false);
                }
            });
        };
        GatezLog.i("reconnect", "Jadwal sambung ulang peer=" + GatezLog.peer(peer)
                + " dalam " + (delay / 1000) + " dtk (percobaan " + (attempt + 1) + ")");
        reconnectTasks.put(peer, task);
        main.postDelayed(task, delay);
    }
    void observe(Runnable listener) { observer = listener; }
    boolean ready() { return core != null && !stopping; }
    String takeError() { String value = error; error = null; return value; }
    boolean stopped() { return stopping; }
    String vpnId() { return vpnId; }
    private void changed() { main.post(() -> { if (observer != null) observer.run(); }); }
    private void report(Exception e) { error = e.getMessage() == null ? e.toString() : e.getMessage(); GatezLog.e("service", error); changed(); }
    void request(JSONObject command, Result result) {
        String op = command.optString("op");
        String peer = command.optString("peer");
        boolean manualDisconnect = "peer_disconnect".equals(op) || "peer_revoke".equals(op);
        boolean manualUse = "peer_services".equals(op) || "forward".equals(op)
                || "reverse_start".equals(op) || "socks_start".equals(op);
        if (!peer.isEmpty() && manualDisconnect) {
            // The user asked for this disconnect: never auto-reconnect it.
            intentionallyDisconnected.add(peer);
            connectedPeers.remove(peer);
            reconnectAttempts.remove(peer);
            cancelReconnect(peer);
            if (keepConnected.remove(peer)) persistKeepConnected();
        } else if (!peer.isEmpty() && manualUse) {
            intentionallyDisconnected.remove(peer);
        }
        if (!ready()) { result.done(null, "Networking is not ready"); return; }
        try {
            commands.execute(() -> {
                Object data = null; String failure = null;
                try { data = core.command(command); } catch (Exception e) { failure = e.getMessage(); }
                Object reply = data; String message = failure;
                main.post(() -> {
                    if (!"status".equals(op) && !"peer_pending".equals(op)
                            && !"network_change".equals(op) && !"peer_services".equals(op)) {
                        if (message == null) GatezLog.i("op", op + " berhasil"
                                + (peer.isEmpty() ? "" : " peer=" + GatezLog.peer(peer)));
                        else GatezLog.e("op", op + " gagal: " + message);
                    }
                    if (message == null && !peer.isEmpty() && manualUse
                            && !intentionallyDisconnected.contains(peer)
                            && keepConnected.add(peer)) persistKeepConnected();
                    result.done(reply, message);
                });
            });
        } catch (RejectedExecutionException e) { result.done(null, "Too many pending requests"); }
    }
    void startVpn(String peer, JSONArray routes, Result result) {
        if (!ready()) { result.done(null, "Networking is not ready"); return; }
        lifecycle.execute(() -> {
            try {
                if (stopping) throw new IllegalStateException("Networking is stopped");
                if (vpnId != null) throw new IllegalStateException("Stop the current VPN first");
                if (VpnService.prepare(this) != null) throw new IllegalStateException("VPN permission is required");
                JSONObject info = (JSONObject)core.command(json("op", "vpn_start", "peer", peer, "routes", routes));
                vpnId = info.getString("id");
                try {
                    Builder builder = new Builder().setSession("Gatez").setMtu(info.getInt("mtu"))
                            .addAddress(info.getString("local_ip"), 32)
                            .allowFamily(OsConstants.AF_INET6) // IPv6 remains on the underlying network.
                            // Keep every core socket outside VPN, including private peer endpoints.
                            .addDisallowedApplication(getPackageName());
                    JSONArray allowed = info.getJSONArray("routes");
                    for (int i = 0; i < allowed.length(); i++) {
                        String[] route = allowed.getString(i).split("/");
                        builder.addRoute(route[0], Integer.parseInt(route[1]));
                    }
                    tun = builder.establish();
                    if (tun == null) throw new IllegalStateException("VPN permission was revoked");
                    tunOutput = new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(tun.getFileDescriptor()));
                    String session = vpnId;
                    pumping = true;
                    outgoing = new Thread(() -> pumpOutgoing(session), "forwiroh-tun-read");
                    incoming = new Thread(() -> pumpIncoming(session), "forwiroh-tun-write");
                    outgoing.start(); incoming.start();
                    GatezLog.i("vpn", "VPN dimulai peer=" + GatezLog.peer(peer));
                } catch (Exception e) { stopVpnNow(); throw e; }
                main.post(() -> result.done(null, null));
                changed();
            } catch (Exception e) { main.post(() -> result.done(null, e.getMessage())); }
        });
    }
    private void pumpOutgoing(String session) {
        try {
            byte[] packet = new byte[65535];
            while (pumping) {
                int n = RustCore.readTun(tun.getFd(), packet);
                if (n < 0) throw new IOException("VPN interface closed");
                // Policy/MTU rejects drop a packet; they do not tear down the interface.
                if (n > 0 && n <= 1100 && pumping) core.send(session, packet, n);
            }
        } catch (Exception e) { if (pumping) vpnFailed(session, e); }
    }
    private void pumpIncoming(String session) {
        try {
            while (pumping) {
                byte[] packet = core.receive(session);
                if (packet == null) throw new IOException("VPN peer disconnected; reconnect to start a new session");
                if (pumping) tunOutput.write(packet);
            }
        } catch (Exception e) { if (pumping) vpnFailed(session, e); }
    }
    private void vpnFailed(String session, Exception e) {
        if (stopping) return;
        try { lifecycle.execute(() -> { if (session.equals(vpnId)) { report(e); stopVpnNow(); } }); }
        catch (RejectedExecutionException ignored) { /* shutdown already owns cleanup */ }
    }
    void stopVpn() {
        if (stopping) return;
        try { lifecycle.execute(this::stopVpnNow); }
        catch (RejectedExecutionException ignored) { /* revocation raced with service shutdown */ }
    }
    private void stopVpnNow() {
        pumping = false;
        if (vpnId != null) {
            try { core.command(json("op", "vpn_stop", "id", vpnId)); } catch (Exception e) { if (!stopping) report(e); }
        }
        join(outgoing); join(incoming);
        outgoing = null; incoming = null;
        try { if (tunOutput != null) tunOutput.close(); } catch (IOException ignored) { }
        try { if (tun != null) tun.close(); } catch (IOException ignored) { }
        tunOutput = null; tun = null; vpnId = null;
        changed();
    }
    private static void join(Thread thread) {
        if (thread == null) return;
        boolean interrupted = false;
        while (thread.isAlive()) {
            try { thread.join(); } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
    @Override public void onRevoke() { stopVpn(); }
    private void shutdown() {
        if (stopping) return;
        stopping = true;
        GatezLog.i("service", "Networking dihentikan");
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkChanges);
        main.removeCallbacks(notifyNetwork);
        for (Runnable task : reconnectTasks.values()) main.removeCallbacks(task);
        reconnectTasks.clear();
        reconnectInFlight.clear();
        reconnectAttempts.clear();
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenOn); } catch (RuntimeException ignored) { }
            screenReceiverRegistered = false;
        }
        releaseLocks();
        observer = null;
        commands.shutdownNow();
        // Wake a pairing/VPN negotiation already blocking the lifecycle executor.
        new Thread(() -> { RustCore current = core; if (current != null) current.close(); }, "forwiroh-shutdown").start();
        lifecycle.execute(() -> {
            stopVpnNow();
            if (core != null) core.close();
            core = null;
        });
        lifecycle.shutdown();
        stopForeground(STOP_FOREGROUND_REMOVE);
    }
    @Override public void onDestroy() { shutdown(); super.onDestroy(); }
}
