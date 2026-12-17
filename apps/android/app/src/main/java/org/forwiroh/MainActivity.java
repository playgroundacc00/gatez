package org.forwiroh;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.net.Uri;
import android.net.VpnService;
import android.provider.Settings;
import android.os.*;
import android.text.InputType;
import android.util.Base64;
import android.view.*;
import android.widget.*;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import org.json.*;
import java.nio.charset.StandardCharsets;
import static org.forwiroh.NetworkService.json;

/** Native controls; all networking and identity work is performed by the service. */
public final class MainActivity extends Activity {
    private static final int VPN_PERMISSION = 100;
    private static final int SCAN_QR = 102;
    private static final int CAMERA_PERMISSION = 103;
    private NetworkService service;
    private boolean bound, refreshing;
    private static final int PRIMARY = 0, SECONDARY = 1, DANGER = 2;
    private LinearLayout peers, tunnels, pending, batterySection;
    private TextView state, failure, logView;
    private View statusDot;
    private boolean dark;
    private int colorBackground, colorCard, colorText, colorMuted, colorBorder,
            colorPrimary, colorOnPrimary, colorSecondary, colorDanger;
    private String vpnPeer, vpnRoutes;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() { refresh(); timer.postDelayed(this, 2000); }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((NetworkService.LocalBinder)binder).service();
            service.observe(MainActivity.this::refresh); refresh();
        }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; refresh(); }
    };
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) { vpnPeer = saved.getString("vpnPeer"); vpnRoutes = saved.getString("vpnRoutes"); }
        palette();
        LinearLayout root = column();
        root.setBackgroundColor(colorBackground);
        root.setPadding(dp(16), dp(16), dp(16), dp(24));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(dp(16) + insets.getSystemWindowInsetLeft(), dp(16) + insets.getSystemWindowInsetTop(),
                    dp(16) + insets.getSystemWindowInsetRight(), dp(24) + insets.getSystemWindowInsetBottom());
            return insets;
        });
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true);
        scroll.setBackgroundColor(colorBackground); scroll.addView(root); setContentView(scroll);

        LinearLayout header = card(root, 0xff013c42, 0);
        TextView appName = text(header, "Gatez");
        appName.setTextColor(Color.WHITE); appName.setTextSize(28);
        appName.setTypeface(Typeface.DEFAULT_BOLD); appName.setPadding(0, 0, 0, dp(2));
        TextView tagline = text(header, "Private connections to your devices");
        tagline.setTextColor(0xffcfe8e2); tagline.setTextSize(15); tagline.setPadding(0, 0, 0, 0);

        LinearLayout status = card(root, colorCard, colorBorder);
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        statusDot.setBackground(oval(0xffb26a00));
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(12), dp(12));
        dotParams.rightMargin = dp(10);
        statusRow.addView(statusDot, dotParams);
        state = text(statusRow, "Starting networking…");
        state.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        state.setTypeface(Typeface.DEFAULT_BOLD); state.setTextSize(17);
        state.setPadding(0, 0, 0, 0);
        status.addView(statusRow);
        failure = text(status, "");
        failure.setTextColor(colorDanger); failure.setVisibility(View.GONE);
        button(status, "Start networking", PRIMARY, this::startNetworking);
        button(status, "Stop all networking", DANGER, () -> new AlertDialog.Builder(this).setTitle("Stop networking?")
                .setMessage("All socket tunnels and VPN will close. Paired devices remain saved.")
                .setNegativeButton("Cancel", null).setPositiveButton("Stop", (d,w) -> {
                    if (service != null) service.observe(null);
                    if (bound) { unbindService(connection); bound = false; }
                    service = null; stopService(new Intent(this, NetworkService.class)); refresh();
                }).show());

        batterySection = section(root, "Battery");
        TextView batteryNote = text(batterySection, "Keeping peer connections alive while the screen is off uses more battery. Allow unrestricted battery use so Android does not suspend Gatez; Stop all networking releases the wake locks.");
        batteryNote.setTextColor(colorMuted); batteryNote.setTextSize(14);
        button(batterySection, "Allow unrestricted battery use", PRIMARY, this::requestBatteryExemption);
        updateBatterySection();

        LinearLayout pair = section(root, "Pair devices");
        button(pair, "Scan invitation QR", PRIMARY, this::scanInvitation);
        button(pair, "Paste invitation", () -> {
            EditText uri = field("forwiroh://pair?data=…", "");
            new AlertDialog.Builder(this).setTitle("Pair a device").setView(uri).setNegativeButton("Cancel", null)
                    .setPositiveButton("Review", (d,w) -> reviewPair(uri.getText().toString().trim())).show();
        });
        button(pair, "Show invitation QR", () -> request(json("op", "invite_create"), data -> showInvite((JSONObject)data)));
        button(pair, "Cancel outgoing pairing", () -> run(json("op", "pair_cancel")));
        pending = column(); pair.addView(pending);

        LinearLayout peerSection = section(root, "Peers");
        peers = column(); peerSection.addView(peers);

        LinearLayout tunnelSection = section(root, "Active tunnels");
        tunnels = column(); tunnelSection.addView(tunnels);
        button(tunnelSection, "Stop VPN", DANGER, () -> { if (service != null) service.stopVpn(); });
        TextView note = text(tunnelSection, "Socket tunnels run while the networking notification is active. VPN supports private IPv4 split routes only; configure the peer’s VPN policy and Linux TUN first. No full tunnel, IPv6 VPN or SOCKS UDP.");
        note.setTextColor(colorMuted); note.setTextSize(14);

        LinearLayout logSection = section(root, "Log aktivitas");
        TextView logNote = text(logSection, "Catatan kejadian koneksi untuk diagnosis. Log hanya tersimpan di HP ini (maksimal 500 baris) dan tidak berisi alamat tujuan, undangan pairing, atau isi policy.");
        logNote.setTextColor(colorMuted); logNote.setTextSize(14);
        logView = text(logSection, "");
        logView.setTypeface(Typeface.MONOSPACE); logView.setTextSize(12);
        logView.setTextColor(colorMuted);
        button(logSection, "Lihat log lengkap", this::showFullLog);
        button(logSection, "Salin log", () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard != null) clipboard.setPrimaryClip(
                    ClipData.newPlainText("Gatez log", GatezLog.snapshot()));
            error("");
        });
        button(logSection, "Bagikan log", () -> {
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "Log Gatez")
                    .putExtra(Intent.EXTRA_TEXT, GatezLog.snapshot());
            try { startActivity(Intent.createChooser(share, "Bagikan log Gatez")); }
            catch (RuntimeException e) { error("Tidak bisa membuka menu bagikan: " + e.getMessage()); }
        });
        button(logSection, "Hapus log", DANGER, () -> new AlertDialog.Builder(this)
                .setTitle("Hapus log?").setMessage("Semua catatan aktivitas akan dihapus dari HP ini.")
                .setNegativeButton("Batal", null)
                .setPositiveButton("Hapus", (d, w) -> { GatezLog.clear(); updateLogView(); }).show());
        GatezLog.init(this);
        updateLogView();

        LinearLayout about = section(root, "About Gatez");
        TextView version = text(about, "Android " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") · Rust " + RustCore.version());
        version.setTextColor(colorMuted); version.setTextSize(14);

        startNetworking();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 101);
    }
    private void startNetworking() {
        if (bound && service != null && service.stopped()) {
            unbindService(connection); bound = false; service = null; refreshing = false;
        }
        if (bound) return;
        Intent intent = new Intent(this, NetworkService.class);
        try { startForegroundService(intent); bound = bindService(intent, connection, 0); }
        catch (RuntimeException e) { error(e.getMessage()); }
    }
    @Override protected void onStart() { super.onStart(); timer.post(poll); }
    @Override protected void onResume() { super.onResume(); updateBatterySection(); }
    private void updateBatterySection() {
        if (batterySection == null) return;
        PowerManager power = getSystemService(PowerManager.class);
        boolean exempt = power != null && power.isIgnoringBatteryOptimizations(getPackageName());
        batterySection.setVisibility(exempt ? View.GONE : View.VISIBLE);
    }
    private void requestBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (RuntimeException fallback) {
                error("Could not open battery settings: " + fallback.getMessage());
            }
        }
    }
    @Override protected void onStop() { timer.removeCallbacks(poll); super.onStop(); }
    @Override protected void onDestroy() {
        if (service != null) service.observe(null);
        if (bound) unbindService(connection);
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putString("vpnPeer", vpnPeer); out.putString("vpnRoutes", vpnRoutes);
    }
    private interface Reply { void receive(Object data) throws Exception; }
    private void request(JSONObject command, Reply reply) {
        if (service == null) { error("Start networking first"); return; }
        error("");
        NetworkService source = service;
        source.request(command, (data, message) -> {
            if (isDestroyed() || service != source || source.stopped()) return;
            if (message != null) { error(message); return; }
            try { reply.receive(data); } catch (Exception e) { error(e.getMessage()); }
        });
    }
    private void run(JSONObject command) { request(command, data -> refresh()); }
    private void error(String message) {
        failure.setText(message == null ? "Unknown error" : message);
        failure.setVisibility(failure.getText().length() == 0 ? View.GONE : View.VISIBLE);
    }
    private void setState(String value, int dotColor) {
        state.setText(value);
        if (statusDot != null) statusDot.setBackground(oval(dotColor));
    }
    private void updateLogView() {
        if (logView == null) return;
        String tail = GatezLog.tail(30);
        logView.setText(tail.isEmpty() ? "Belum ada catatan." : tail.trim());
    }
    private void showFullLog() {
        TextView full = new TextView(this);
        full.setText(GatezLog.snapshot());
        full.setTypeface(Typeface.MONOSPACE); full.setTextSize(12);
        full.setTextColor(colorText); full.setTextIsSelectable(true);
        full.setPadding(dp(16), dp(12), dp(16), dp(12));
        ScrollView scroll = new ScrollView(this); scroll.addView(full);
        new AlertDialog.Builder(this).setTitle("Log aktivitas Gatez").setView(scroll)
                .setPositiveButton("Tutup", null).show();
    }
    private void refresh() {
        updateBatterySection();
        updateLogView();
        String serviceError = service == null ? null : service.takeError();
        if (serviceError != null) error(serviceError);
        if (service == null || !service.ready()) { setState("Networking stopped or starting…", 0xffb26a00); peers.removeAllViews(); tunnels.removeAllViews(); pending.removeAllViews(); return; }
        if (refreshing) return;
        refreshing = true;
        NetworkService source = service;
        source.request(json("op", "status"), (data, message) -> {
            refreshing = false;
            if (isDestroyed() || service != source) return;
            if (message != null) { error(message); return; }
            try {
                JSONObject status = (JSONObject)data;
                setState("Networking active" + (source.vpnId() == null ? "" : " · VPN active") + "\n" + status.getString("id"), 0xff1e9e6a);
                peers.removeAllViews();
                JSONArray list = status.getJSONArray("peers");
                if (list.length() == 0) muted(peers, "No paired devices yet. Scan your server’s invitation to begin.");
                for (int i = 0; i < list.length(); i++) peerRow(list.getJSONObject(i));
                tunnels.removeAllViews(); list = status.getJSONArray("tunnels");
                if (list.length() == 0) muted(tunnels, "No active socket tunnels");
                for (int i = 0; i < list.length(); i++) {
                    JSONObject t = list.getJSONObject(i);
                    LinearLayout row = rowCard(tunnels);
                    TextView detail = text(row, t.getString("kind") + " · " + t.getString("detail"));
                    detail.setTypeface(Typeface.DEFAULT_BOLD);
                    button(row, "Stop tunnel", DANGER, () -> run(json("op", t.optString("kind") + "_stop", "id", t.optString("id"))));
                }
            } catch (Exception e) { error(e.getMessage()); }
        });
        source.request(json("op", "peer_pending"), (data, message) -> {
            if (isDestroyed() || service != source || message != null) return;
            pending.removeAllViews();
            try {
                JSONArray requests = (JSONArray)data;
                for (int i = 0; i < requests.length(); i++) {
                    JSONObject p = requests.getJSONObject(i);
                    LinearLayout row = rowCard(pending);
                    text(row, "Pairing request: " + p.getString("name") + " (" + p.getString("device") + ")\n" + p.getString("peer"));
                    button(row, "Review request", PRIMARY, () -> new AlertDialog.Builder(this).setTitle("Trust this device?")
                            .setMessage(p.optString("name") + "\n" + p.optString("peer") + "\nVerify this identity with the other device.\n\nAccess on this device\n" + p.optString("access", "Access details unavailable."))
                            .setNegativeButton("Reject", (d,w) -> run(json("op", "peer_approve", "id", p.optString("id"), "accept", false)))
                            .setPositiveButton("Trust", (d,w) -> run(json("op", "peer_approve", "id", p.optString("id"), "accept", true))).show());
                }
            } catch (Exception e) { error(e.getMessage()); }
        });
    }
    private void peerRow(JSONObject peer) throws Exception {
        String id = peer.getString("id");
        LinearLayout row = rowCard(peers);
        TextView name = text(row, peer.getString("name"));
        name.setTypeface(Typeface.DEFAULT_BOLD); name.setTextSize(17); name.setPadding(0, 0, 0, dp(2));
        boolean connected = peer.optBoolean("connected");
        TextView status = text(row, (connected ? "● " : "○ ")
                + (connected ? peer.optString("path", "Connected") : "Disconnected"));
        status.setTextColor(connected ? (dark ? 0xff4cc38a : 0xff137547) : colorMuted);
        status.setTextSize(14); status.setPadding(0, 0, 0, 0);
        button(row, "Manage " + peer.getString("name"), () -> new AlertDialog.Builder(this)
                .setTitle(peer.optString("name")).setItems(new String[]{"TCP forward", "Reverse forward", "SOCKS5", "VPN", "Connect / services", "Rename", "Edit inbound policy", "Disconnect", "Revoke trust"}, (d, which) -> {
                    switch (which) {
                        case 0: case 1: case 2: tunnelDialog(id, which); break;
                        case 3: vpnDialog(id); break;
                        case 4: request(json("op", "peer_services", "peer", id), data -> {
                            new AlertDialog.Builder(this).setTitle("Peer services").setMessage(data.toString()).setPositiveButton("OK", null).show(); refresh();
                        }); break;
                        case 5: {
                            EditText nameField = field("Peer name", peer.optString("name"));
                            new AlertDialog.Builder(this).setTitle("Rename peer").setView(nameField).setNegativeButton("Cancel", null)
                                    .setPositiveButton("Save", (x,w) -> run(json("op", "peer_rename", "peer", id, "name", nameField.getText().toString().trim()))).show(); break;
                        }
                        case 6: policyDialog(peer); break;
                        case 7: run(json("op", "peer_disconnect", "peer", id)); break;
                        case 8: new AlertDialog.Builder(this).setTitle("Revoke trust?").setMessage(id + "\nAll sessions with this peer will close.")
                                .setNegativeButton("Cancel", null).setPositiveButton("Revoke", (x,w) -> run(json("op", "peer_revoke", "peer", id))).show(); break;
                        default: break;
                    }
                }).show());
    }
    private void tunnelDialog(String peer, int kind) {
        LinearLayout form = column();
        EditText port = field(kind == 1 ? "Peer listening port" : "Local listening port", kind == 2 ? "1080" : "2222");
        port.setInputType(InputType.TYPE_CLASS_NUMBER); form.addView(port);
        EditText destination = field(kind == 1 ? "Local numeric IP:port" : "Peer service name or IP:port", "127.0.0.1:22");
        if (kind != 2) form.addView(destination);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(kind == 0 ? "TCP forward" : kind == 1 ? "Reverse forward" : "SOCKS5")
                .setView(form).setNegativeButton("Cancel", null).setPositiveButton("Start", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                int number = Integer.parseInt(port.getText().toString());
                if (number < 1 || number > 65535) throw new IllegalArgumentException("Port must be 1–65535");
                JSONObject command = json("op", kind == 0 ? "forward" : kind == 1 ? "reverse_start" : "socks_start", "peer", peer);
                if (kind == 1) { command.put("port", number); command.put("target", destination.getText().toString().trim()); }
                else {
                    // Forward/SOCKS listeners are loopback-only: no local authentication.
                    command.put("listen", "127.0.0.1:" + number);
                    if (kind == 0) command.put("service", destination.getText().toString().trim());
                }
                request(command, data -> { dialog.dismiss(); refresh(); });
            } catch (Exception e) { port.setError(e.getMessage()); }
        })); dialog.show();
    }
    private void policyDialog(JSONObject peer) {
        EditText policy = field("Inbound policy JSON", peer.optJSONObject("policy").toString());
        policy.setSingleLine(false); policy.setMinLines(8);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Access to this Android device")
                .setMessage("Advanced: restricted=true enables grants. Saving closes existing sessions. VPN serving requires Linux.")
                .setView(policy).setNegativeButton("Cancel", null).setPositiveButton("Save", null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try { request(json("op", "peer_policy", "peer", peer.getString("id"), "policy", new JSONObject(policy.getText().toString())), data -> { dialog.dismiss(); refresh(); }); }
            catch (Exception e) { policy.setError(e.getMessage()); }
        })); dialog.show();
    }
    private void reviewPair(String uri) {
        try {
            String prefix = "forwiroh://pair?data=";
            if (uri.length() > 4096 || !uri.startsWith(prefix)) throw new IllegalArgumentException("Not a Gatez invitation");
            JSONObject invitation = new JSONObject(new String(Base64.decode(uri.substring(prefix.length()), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING), StandardCharsets.UTF_8));
            new AlertDialog.Builder(this).setTitle("Pair with " + invitation.getString("name") + "?")
                    .setMessage("New peers need explicit grants to access your services. Confirm this request on the other device.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Pair", (d,w) -> {
                        setState("Waiting for approval on the other device…", 0xffb26a00);
                        run(json("op", "pair", "uri", uri, "device", "Android"));
                    }).show();
        } catch (Exception e) { error(e.getMessage()); }
    }
    private void showInvite(JSONObject invitation) throws Exception {
        String uri = invitation.getString("uri");
        LinearLayout content = column();
        ImageView image = new ImageView(this); image.setContentDescription("Gatez pairing invitation QR");
        image.setImageBitmap(encodeQr(uri, 768));
        content.addView(image, new LinearLayout.LayoutParams(-1, dp(280)));
        text(content, "Expires in five minutes. After scanning, tap Review requests to approve the requesting identity.");
        NetworkService owner = service;
        Runnable cancel = () -> owner.request(json("op", "invite_cancel", "id", invitation.optString("id")), (data, message) -> { });
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Pair another device").setView(content)
                .setPositiveButton("Review requests", (d,w) -> refresh())
                .setNegativeButton("Cancel invitation", (d,w) -> cancel.run()).create();
        dialog.setOnCancelListener(d -> cancel.run());
        dialog.show();
    }
    private void vpnDialog(String peer) {
        EditText routes = field("Private IPv4 CIDRs, separated by commas", "192.168.1.0/24");
        new AlertDialog.Builder(this).setTitle("Start split-route VPN").setView(routes)
                .setMessage("Only these private IPv4 networks use the peer. Other traffic and DNS keep the system network. Gatez itself bypasses VPN.")
                .setNegativeButton("Cancel", null).setPositiveButton("Start", (d,w) -> {
                    vpnPeer = peer; vpnRoutes = routes.getText().toString();
                    Intent consent = VpnService.prepare(this);
                    if (consent == null) startVpn(); else startActivityForResult(consent, VPN_PERMISSION);
                }).show();
    }
    private void startVpn() {
        if (service == null || vpnPeer == null || vpnRoutes == null) { error("Select a VPN peer first"); return; }
        JSONArray routes = new JSONArray();
        for (String route : vpnRoutes.split(",")) routes.put(route.trim());
        service.startVpn(vpnPeer, routes, (data, message) -> { if (!isDestroyed()) { if (message != null) error(message); refresh(); } });
    }
    private void scanInvitation() {
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }
        launchScanner();
    }
    private void launchScanner() {
        try {
            startActivityForResult(new Intent(this, ScanActivity.class), SCAN_QR);
        } catch (RuntimeException e) {
            error("Could not open the QR scanner: " + e.getMessage()
                    + ". Use Paste invitation instead.");
        }
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != CAMERA_PERMISSION) return;
        if (results.length > 0
                && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            launchScanner();
        } else {
            error("Camera permission was denied, so QR scanning is unavailable. "
                    + "Use Paste invitation instead.");
        }
    }
    private Bitmap encodeQr(String contents, int size) throws Exception {
        BitMatrix matrix = new QRCodeWriter().encode(contents, BarcodeFormat.QR_CODE, size, size);
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
                pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
        bitmap.setPixels(pixels, 0, size, 0, 0, size, size);
        return bitmap;
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == VPN_PERMISSION) { if (result == RESULT_OK) startVpn(); else error("VPN permission was declined"); return; }
        if (request != SCAN_QR) return;
        String contents = data == null ? null : data.getStringExtra(ScanActivity.EXTRA_CONTENTS);
        if (result == RESULT_OK && contents != null && !contents.trim().isEmpty()) {
            reviewPair(contents.trim());
            return;
        }
        String scanError = data == null ? null : data.getStringExtra(ScanActivity.EXTRA_ERROR);
        error((scanError == null ? "QR scan was cancelled." : "QR scan failed: " + scanError + ".")
                + " You can use Paste invitation instead.");
    }
    private void palette() {
        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (dark) {
            colorBackground = 0xff0b1514; colorCard = 0xff152422; colorText = 0xffe6f0ee;
            colorMuted = 0xff9fb8b2; colorBorder = 0xff27403b; colorPrimary = 0xff35b5a5;
            colorOnPrimary = 0xff04211d; colorSecondary = 0xff1d332f; colorDanger = 0xffffb4ab;
        } else {
            colorBackground = 0xfff2f7f6; colorCard = 0xffffffff; colorText = 0xff12211f;
            colorMuted = 0xff52665f; colorBorder = 0xffd7e3e0; colorPrimary = 0xff15695e;
            colorOnPrimary = 0xffffffff; colorSecondary = 0xffe3efec; colorDanger = 0xffb3261e;
        }
    }
    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setCornerRadius(dp(radiusDp));
        shape.setColor(fill);
        if (stroke != 0) shape.setStroke(Math.max(1, dp(1)), stroke);
        return shape;
    }
    private GradientDrawable oval(int fill) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(fill);
        return shape;
    }
    private LinearLayout card(LinearLayout parent, int fill, int stroke) {
        LinearLayout view = column();
        view.setBackground(rounded(fill, stroke, 20));
        view.setElevation(dp(2));
        view.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(14);
        parent.addView(view, params);
        return view;
    }
    private LinearLayout section(LinearLayout parent, String title) {
        LinearLayout view = card(parent, colorCard, colorBorder);
        TextView heading = text(view, title);
        heading.setTextSize(19); heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(dark ? 0xff7fd1c0 : 0xff013c42);
        heading.setPadding(0, 0, 0, dp(6));
        return view;
    }
    private LinearLayout rowCard(LinearLayout parent) {
        LinearLayout view = column();
        view.setBackground(rounded(dark ? 0xff1a2d2a : 0xfff7faf9, colorBorder, 14));
        view.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        parent.addView(view, params);
        return view;
    }
    private int dp(int size) { return Math.round(size * getResources().getDisplayMetrics().density); }
    private LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private TextView text(LinearLayout parent, String value) {
        TextView view = new TextView(this); view.setText(value); view.setTextSize(16);
        view.setTextColor(colorText); view.setLineSpacing(0, 1.15f);
        view.setPadding(0, dp(5), 0, dp(5)); view.setTextIsSelectable(true); parent.addView(view); return view;
    }
    private TextView muted(LinearLayout parent, String value) {
        TextView view = text(parent, value); view.setTextColor(colorMuted); view.setTextSize(15); return view;
    }
    private void button(LinearLayout parent, String title, Runnable action) {
        button(parent, title, SECONDARY, action);
    }
    private void button(LinearLayout parent, String title, int style, Runnable action) {
        Button button = new Button(this); button.setText(title); button.setAllCaps(false);
        button.setTextSize(16); button.setMinHeight(dp(52));
        button.setPadding(dp(16), dp(10), dp(16), dp(10));
        int fill = style == PRIMARY ? colorPrimary : style == DANGER ? Color.TRANSPARENT : colorSecondary;
        int stroke = style == DANGER ? colorDanger : 0;
        int ripple = style == PRIMARY ? 0x40ffffff : dark ? 0x33ffffff : 0x2215695e;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                rounded(fill, stroke, 14), rounded(Color.WHITE, 0, 14)));
        button.setTextColor(style == PRIMARY ? colorOnPrimary
                : style == DANGER ? colorDanger : dark ? 0xffa8ddd2 : 0xff013c42);
        if (style == PRIMARY) button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        parent.addView(button, params);
    }
    private EditText field(String hint, String value) {
        EditText input = new EditText(this); input.setHint(hint); input.setContentDescription(hint); input.setText(value); input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTextColor(colorText); input.setHintTextColor(colorMuted);
        input.setBackground(rounded(colorCard, colorBorder, 12));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(6); params.bottomMargin = dp(6);
        input.setLayoutParams(params);
        return input;
    }
}
