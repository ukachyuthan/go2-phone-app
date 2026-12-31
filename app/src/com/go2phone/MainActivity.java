package com.go2phone;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Go2 Remote: drives the robot with OUR walking policy only, through our go2-policy service, and shows what that service, our
 * map and our position estimate report. Nothing here sends a Unitree motion command.
 *
 *   Start (lying down, asks first) -> Stand (asks first) -> Walk -> sticks -> Sit.   STOP is always on screen.
 */
public final class MainActivity extends Activity {
    private static final int BG = 0xFF10151A, PANEL = 0xFF1B232B, TEXT = 0xFFE7EDF2, MUTED = 0xFF8FA1B0, TEAL = 0xFF5AD1C4, RED = 0xFFD63C3C, AMBER = 0xFFF0B03C;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Handler work;  // SSH one-off jobs, never the drive path
    private SharedPreferences prefs;
    private float dp;
    private android.os.PowerManager power;

    private PolicyLink link;
    private RobotShell ssh;
    private MapFeed feed;
    private String host = "", activeFile = "";
    private boolean resumed, starting;

    private FrameLayout root, stage;
    private MapView map;
    private Camera cam;
    private Stick move, turn;
    private TextView top, info, note, speedText, logText;
    private Button startB, polB, standB, walkB, sitB, cutB, stopB, camB, scanB;
    private SeekBar speed;
    private View ask, logPane;
    private int camMode = 1;  // 0 off, 1 small, 2 large
    private float vx, vy, wz;
    private String noteText = "";
    private long tNote;

    // ------------------------------------------------------------------------------------------------ log
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private boolean logDirty;

    void log(String s) {
        synchronized (lines) {
            lines.add(clock.format(new Date()) + "  " + s);
            while (lines.size() > 1500) lines.poll();
            logDirty = true;
        }
    }

    private String logAll() {
        StringBuilder b = new StringBuilder();
        synchronized (lines) { for (String l : lines) b.append(l).append('\n'); logDirty = false; }
        return b.length() > 150000 ? b.substring(b.length() - 150000) : b.toString();
    }

    private void say(String s) { log(s); ui.post(() -> { noteText = s; tNote = SystemClock.elapsedRealtime(); }); }

    // ------------------------------------------------------------------------------------------------ life cycle
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        power = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        prefs = getSharedPreferences("go2", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        HandlerThread t = new HandlerThread("ssh-jobs");
        t.start();
        work = new Handler(t.getLooper());
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        setContentView(root);
        stayOnWifi();
        android.content.IntentFilter inst = new android.content.IntentFilter(INSTALL);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installs, inst, RECEIVER_NOT_EXPORTED); else registerReceiver(installs, inst);
        connectScreen("");
        checkUpdate(false);
        log("Go2 Remote 0.7 on Android " + Build.VERSION.RELEASE);
    }

    /** The robot is on WiFi; without this, Android may send our packets over mobile data when that WiFi has no internet. */
    private void stayOnWifi() {
        final ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        NetworkRequest r = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
        cm.registerNetworkCallback(r, new ConnectivityManager.NetworkCallback() {
            Network cur;
            @Override public void onAvailable(Network n) { home = cur = n; if (hot != null) return; cm.bindProcessToNetwork(n); log("WiFi up"); }
            @Override public void onLost(Network n) {
                if (n.equals(home)) home = null;
                if (!n.equals(cur) || hot != null) return;
                cm.bindProcessToNetwork(null);
                say("WiFi lost: driving stopped");
                ui.post(MainActivity.this::handsOff);
            }
        });
    }

    @Override protected void onResume() {
        super.onResume(); resumed = true;
        if (map != null) map.onResume();
        if (cam != null) cam.show(camMode > 0);
        if (feed != null) feed.show(true);
        ui.removeCallbacks(tick); ui.post(tick);
        full();
    }

    @Override protected void onPause() {
        handsOff();  // before anything else
        endMove();
        resumed = false;
        if (link != null && link.ours() && link.mode().equals("WALK")) log("app left the screen: driving stopped, the robot stands");
        ui.removeCallbacks(tick);
        if (cam != null) cam.show(false);
        if (feed != null) feed.show(false);
        if (map != null) map.onPause();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (!f) { handsOff(); endMove(); } else full(); }
    @Override public void onBackPressed() { if (link == null) super.onBackPressed(); else leave(); }
    @Override protected void onDestroy() { unregisterReceiver(installs); disconnect(); unjoin(); work.getLooper().quitSafely(); super.onDestroy(); }

    private void full() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    // ------------------------------------------------------------------------------------------------ updates
    private static final String UPDATES = "https://raw.githubusercontent.com/ukachyuthan/go2-phone-app/main/";
    private volatile String[] update;  // version code, name, SHA-256 of the APK
    private Button updB;

    private byte[] fetch(String file, int max) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(UPDATES + file).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(15000); c.setUseCaches(false);
        try (java.io.InputStream i = c.getInputStream()) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] b = new byte[16384];
            for (int n; (n = i.read(b)) > 0; ) { o.write(b, 0, n); if (o.size() > max) throw new Exception("the file is too large"); }
            return o.toByteArray();
        } finally { c.disconnect(); }
    }

    /** Only on the first screen: installing restarts the app, so never while connected to the robot. */
    private void showUpdate(String t) { if (updB != null && link == null) { updB.setText(t); updB.setVisibility(View.VISIBLE); } }

    private void checkUpdate(boolean asked) {
        if (hot != null || link != null || switching) return;
        if (asked) showUpdate("Looking ...");
        new Thread(() -> {
            String t;
            try {
                String[] u = new String(fetch("update.txt", 500), "UTF-8").trim().split("\\s+");
                if (u.length != 3 || !u[2].matches("[0-9a-f]{64}")) throw new Exception("unexpected answer");
                boolean newer = Integer.parseInt(u[0]) > getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
                update = newer ? u : null;
                t = newer ? "Update to " + u[1] : "Up to date";
            } catch (Exception e) { log("update check: " + e); t = "No answer: check again"; }
            final String f = t;
            if (asked || update != null) ui.post(() -> showUpdate(f));
        }).start();
    }

    /** Downloads the new version, checks it against update.txt and hands it to Android, which asks once more and accepts only our signature. Settings stay. */
    private void installUpdate() {
        final String[] u = update;
        if (u == null) { checkUpdate(true); return; }
        if (link != null || hot != null || switching) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            showUpdate("Allow installs, come back, press again");
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:" + getPackageName())));
            return;
        }
        showUpdate("Downloading ...");
        new Thread(() -> {
            try {
                byte[] apk = fetch("Go2Remote.apk", 50 << 20);
                StringBuilder h = new StringBuilder();
                for (byte b : java.security.MessageDigest.getInstance("SHA-256").digest(apk)) h.append(String.format("%02x", b));
                if (!h.toString().equals(u[2])) throw new Exception("the download is not complete yet, try again in 5 minutes");
                android.content.pm.PackageInstaller pi = getPackageManager().getPackageInstaller();
                android.content.pm.PackageInstaller.SessionParams sp = new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                sp.setAppPackageName(getPackageName());
                int id = pi.createSession(sp);
                try (android.content.pm.PackageInstaller.Session s = pi.openSession(id)) {
                    try (java.io.OutputStream o = s.openWrite("apk", 0, apk.length)) { o.write(apk); s.fsync(o); }
                    Intent i = new Intent(INSTALL).setPackage(getPackageName());
                    s.commit(android.app.PendingIntent.getBroadcast(this, id, i, android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? android.app.PendingIntent.FLAG_MUTABLE : 0)).getIntentSender());
                }
                ui.post(() -> showUpdate("Android asks: press Update"));
            } catch (Exception e) { log("update: " + e); ui.post(() -> showUpdate("Did not work: " + e.getMessage())); }
        }).start();
    }

    private static final String INSTALL = "com.go2phone.INSTALL";
    private final android.content.BroadcastReceiver installs = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -99);
            if (st == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent q = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (q != null && link == null) startActivity(q);
            } else if (st != android.content.pm.PackageInstaller.STATUS_SUCCESS) { log("update: " + i.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)); showUpdate("Not installed: press to try again"); }
        }
    };

    // ------------------------------------------------------------------------------------------------ home / travel
    private boolean travel;  // fixed while connected
    private String pairWhy = "";
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private String lastWarn = "";
    private volatile ConnectivityManager.NetworkCallback hot;  // our request for the robot's hotspot, while it is wanted
    private volatile Network home;  // the ordinary Wi-Fi, to go back to

    /**
     * Joins the robot's hotspot for this app only (the rest of the phone keeps mobile data). Android asks once per hotspot; after that it joins
     * silently. When the hotspot is lost it is asked for again until the person leaves. It never starts any driving.
     */
    private void join(String name, String pw, Runnable joined, java.util.function.Consumer<String> failed) {
        final ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        unjoin();
        android.net.wifi.WifiNetworkSpecifier.Builder b = new android.net.wifi.WifiNetworkSpecifier.Builder().setSsid(name);
        if (!pw.isEmpty()) b.setWpa2Passphrase(pw);
        // Android skips its question only for one exact access point: the address the robot told us last time (learnAp)
        final String ap = prefs.getString("hotap", "");
        if (!ap.isEmpty()) b.setBssid(android.net.MacAddress.fromString(ap));
        NetworkRequest r = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(b.build()).build();
        ConnectivityManager.NetworkCallback c = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                if (hot != this) return;
                if (!ap.isEmpty()) prefs.edit().putBoolean("hotok", true).apply();
                cm.bindProcessToNetwork(n);
                log("joined " + name);
                ui.post(() -> { if (hot == this && link == null) joined.run(); });
            }
            @Override public void onLost(Network n) { if (hot == this) { say("robot's Wi-Fi lost: driving stopped, joining again"); ui.post(MainActivity.this::handsOff); again(); } }
            @Override public void onUnavailable() {
                if (hot != this) return;
                if (link != null) { again(); return; }
                if (!ap.isEmpty()) { prefs.edit().remove("hotap").apply(); ui.post(() -> { if (hot == this) join(name, pw, joined, failed); }); return; }  // perhaps another robot or radio: ask by name
                ui.post(() -> { if (hot == this) { unjoin(); failed.accept("Did not join " + name + ". Is the robot on, its hotspot on and near, and the password right?"); } });
            }
            void again() { ui.postDelayed(() -> { if (hot == this && link != null) join(name, pw, joined, failed); }, 1000); }
        };
        hot = c;
        log("joining " + name);
        cm.requestNetwork(r, c, ap.isEmpty() || !prefs.getBoolean("hotok", false) ? 60000 : 20000);
    }

    /** The hardware address of the robot's hotspot, asked over SSH (Android tells apps only with location permission). */
    private void learnAp(RobotShell s) throws Exception {
        if (hot == null || prefs.contains("hotap")) return;
        String r = s.exec("set -- $SSH_CONNECTION; i=$(ip -o -4 addr show | grep -F \" $3/\" | head -n 1 | awk '{print $2}'); cat /sys/class/net/$i/address", 5000).out;
        if (r.matches("([0-9a-f]{2}:){5}[0-9a-f]{2}")) { prefs.edit().putString("hotap", r).apply(); log("hotspot address known: next time it joins without asking"); }
    }

    private void unjoin() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        ConnectivityManager.NetworkCallback c = hot;
        hot = null;
        if (c != null) { try { cm.unregisterNetworkCallback(c); } catch (IllegalArgumentException ignored) { } cm.bindProcessToNetwork(home); }
    }

    /** The hotspot password is kept only if the person ticks the box, encrypted with a key that cannot leave this phone. */
    private static javax.crypto.SecretKey vault() throws Exception {
        java.security.KeyStore k = java.security.KeyStore.getInstance("AndroidKeyStore");
        k.load(null);
        if (k.getKey("hotspot", null) == null) {
            javax.crypto.KeyGenerator g = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore");
            g.init(new android.security.keystore.KeyGenParameterSpec.Builder("hotspot", android.security.keystore.KeyProperties.PURPOSE_ENCRYPT | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
            g.generateKey();
        }
        return (javax.crypto.SecretKey) k.getKey("hotspot", null);
    }

    private void keepPassword(String pw) {
        try {
            if (pw == null) { prefs.edit().remove("hotpw").apply(); return; }
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.ENCRYPT_MODE, vault());
            java.util.Base64.Encoder e = java.util.Base64.getEncoder();
            prefs.edit().putString("hotpw", e.encodeToString(c.getIV()) + ":" + e.encodeToString(c.doFinal(pw.getBytes(java.nio.charset.StandardCharsets.UTF_8)))).apply();
        } catch (Exception e) { log("password not kept: " + e); }
    }

    private String keptPassword() {
        try {
            String[] s = prefs.getString("hotpw", "").split(":");
            if (s.length != 2) return "";
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(javax.crypto.Cipher.DECRYPT_MODE, vault(), new javax.crypto.spec.GCMParameterSpec(128, java.util.Base64.getDecoder().decode(s[0])));
            return new String(c.doFinal(java.util.Base64.getDecoder().decode(s[1])), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { log("kept password unreadable: " + e); return ""; }
    }

    private RobotShell shell(String h) { return new RobotShell(getFilesDir(), prefs, h, prefs.getInt("sshport", 22), robotId()); }

    private String asset(String name) throws Exception {
        try (java.io.InputStream i = getAssets().open(name)) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] b = new byte[8192];
            for (int n; (n = i.read(b)) > 0; ) o.write(b, 0, n);
            return o.toString("UTF-8");
        }
    }

    /** Copies assets/robot_wifi.sh to the robot and runs it. The script answers first and switches a few seconds later. */
    private String wifiScript(RobotShell s, String pre, String what) throws Exception {
        RobotShell.Result r = s.exec("umask 077; f=/opt/go2-policy/robot_wifi.sh; cat > $f.new <<'END_OF_SCRIPT' && mv $f.new $f || exit 3\n" + asset("robot_wifi.sh") + "\nEND_OF_SCRIPT\n" + pre + "bash $f " + what, 12000);
        if (!r.ok() || !r.out.startsWith("ok")) throw new Exception(r.out);
        return r.out;
    }

    private static String madePassword() {
        String abc = "abcdefghijkmnpqrstuvwxyz23456789"; StringBuilder b = new StringBuilder(); java.security.SecureRandom r = new java.security.SecureRandom();
        for (int i = 0; i < 20; i++) b.append(abc.charAt(r.nextInt(abc.length())));
        return b.toString();
    }

    private static boolean unreachable(Exception e, boolean tr) {
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return m.contains("timeout") || m.contains("timed out") || m.contains("unreachable") || m.contains("no route") || m.contains("failed to connect") || m.contains("connection refused");
    }

    private String lost(boolean tr) {
        return tr ? "the robot does not answer on its own Wi-Fi. Wait a minute and try again; if it stays like this it may be back on home Wi-Fi: Leave, then Home"
                : "the robot is not on home Wi-Fi" + (prefs.getBoolean("hotmade", false) ? ". If it is on its own Wi-Fi: Leave, Travel, then 'Robot back to home Wi-Fi'" : " (is it on, and the address right?)");
    }

    private boolean switching;

    /** At home: the robot opens its own hotspot, this phone joins it and connects. The robot returns to home Wi-Fi if no phone gets there within 3 minutes. */
    private void robotOut(TextView msg) {
        final String h = prefs.getString("host", "");
        if (switching) return;
        if (h.isEmpty() || !shell(h).installed()) { msg.setText("First open Home Wi-Fi, type the robot's address and press 'Set up this phone'"); return; }
        switching = true;
        msg.setText("Asking the robot to turn on its own Wi-Fi ...");
        work.post(() -> {
            RobotShell s = shell(h);
            String err = null;
            try {
                final String pw = madePassword();
                String[] a = wifiScript(s, "printf %s '" + pw + "' > /run/go2-wifi.pw\n", "travel").split("\\s+");
                if (a.length != 3 || !a[2].matches("([0-9a-f]{2}:){5}[0-9a-f]{2}")) throw new Exception("unexpected answer: " + String.join(" ", a));
                keepPassword(pw);
                boolean same = a[1].equals(prefs.getString("hotname", "")) && a[2].equals(prefs.getString("hotap", ""));
                SharedPreferences.Editor e = prefs.edit().putString("hotname", a[1]).putString("hotap", a[2]).putBoolean("hotmade", true).putString("travelhost", "192.168.12.1");
                if (!same) e.remove("hotok");
                e.apply();
                log("robot opens its Wi-Fi " + a[1]);
                ui.post(() -> msg.setText("The robot is switching to " + a[1] + ". In a moment Android asks to join it: allow it."));
                ui.postDelayed(() -> {
                    if (link != null || isDestroyed()) { switching = false; return; }
                    join(a[1], pw, () -> confirmOut(msg), t -> { switching = false; msg.setText("This phone did not get onto the robot's Wi-Fi. The robot goes back to home Wi-Fi by itself within 3 minutes; then try again."); });
                }, 15000);
            } catch (Exception e) { err = String.valueOf(e.getMessage()); }
            s.close();
            final String t = err;
            if (t != null) { log("robot Wi-Fi: " + t); ui.post(() -> { switching = false; msg.setText("Did not work: " + t + "\nThis needs the phone and the robot on home Wi-Fi."); }); }
        });
    }

    private void confirmOut(TextView msg) {
        msg.setText("On the robot's Wi-Fi. Telling the robot ...");
        work.post(() -> {
            String err = "";
            for (int i = 0; i < 5; i++) {
                RobotShell s = shell("192.168.12.1");
                try { RobotShell.Result r = s.exec("touch /run/go2-wifi.ok", 6000); s.close(); if (r.ok()) { err = null; break; } err = r.out; }
                catch (Exception e) { s.close(); err = String.valueOf(e.getMessage()); }
                android.os.SystemClock.sleep(1500);
            }
            final String t = err;
            ui.post(() -> {
                switching = false;
                if (link != null || hot == null) return;
                if (t == null) connect(); else { unjoin(); msg.setText("On its Wi-Fi, but the robot did not answer: " + t + "\nIt goes back to home Wi-Fi by itself within 3 minutes."); }
            });
        });
    }

    /** Back at home: over the hotspot, tell the robot to return to home Wi-Fi. If that is out of reach the robot opens its hotspot again. */
    private void robotHome(TextView msg) {
        if (switching) return;
        String name = prefs.getString("hotname", "");
        switching = true;
        java.util.function.Consumer<String> bad = t -> { switching = false; msg.setText(t); };
        Runnable tell = () -> work.post(() -> {
            RobotShell s = shell(address());
            String err = null;
            try { wifiScript(s, "", "home"); } catch (Exception e) { err = String.valueOf(e.getMessage()); }
            s.close();
            final String t = err;
            ui.post(() -> {
                switching = false;
                if (t != null) { bad.accept("Did not work: " + t); return; }
                unjoin();
                prefs.edit().putBoolean("travel", false).apply();
                connectScreen("The robot is going back to home Wi-Fi. Give it a minute, then press Connect. If home is out of reach it opens its own Wi-Fi again: use Travel.");
            });
        });
        if (name.isEmpty()) { tell.run(); return; }
        msg.setText("Joining " + name + " ...");
        try { join(name, keptPassword(), tell, bad); } catch (RuntimeException e) { unjoin(); bad.accept("Could not ask Android for " + name + ": " + e.getMessage()); }
    }

    private boolean travelPref() { return prefs.getBoolean("travel", false); }
    private String hostKey() { return travelPref() ? "travelhost" : "host"; }
    private String address() { return prefs.getString(hostKey(), travelPref() ? "192.168.12.1" : ""); }
    /** The address the robot was set up under: its SSH identity must be the same one in travel mode. */
    private String robotId() { String h = prefs.getString("host", ""); return h.isEmpty() ? address() : h; }

    /** Travel: lock the robot to signed packets and fetch the key. Runs on the SSH thread. */
    private void pair(PolicyLink l, RobotShell s) throws Exception {
        if (l.keyed()) return;
        try {
            RobotShell.Result r = s.exec("cd /opt/go2-policy || exit 3; grep -q pair.lock go2_policy_service.py || { echo 'its software is too old for Travel: it needs the update from the laptop'; exit 4; }; umask 077; "
                    + "[ -s pair.key ] || { head -c 32 /dev/urandom | od -An -v -tx1 | tr -d ' \\n' > pair.tmp && mv pair.tmp pair.key; }; touch pair.lock && sync && cat pair.key", 8000);
            if (!r.ok() || !r.out.matches("[0-9a-f]{64}")) throw new Exception(r.ok() ? "the robot's pairing key is damaged" : r.out);
            l.key(PolicyLink.hex(r.out));
            pairWhy = "";
            log("travel: the robot now listens only to paired phones");
        } catch (Exception e) { pairWhy = String.valueOf(e.getMessage()); throw e; }
    }

    private int rssi() {
        int r = ((android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).getConnectionInfo().getRssi();
        return r < 0 && r > -120 ? r : 0;  // 0 = unknown
    }

    /** What is wrong for a walk right now, worst first; "" = nothing. */
    private String travelWarning() {
        JSONObject s = link.status();
        int soc = link.alive() ? s.optInt("soc", 100) : 100, r = rssi();
        if (soc <= 15) return "BATTERY " + soc + "%: sit it down now and carry it";
        if (r != 0 && r <= -78) return "SIGNAL VERY WEAK: walk up to the robot";
        if (soc <= 30) return "Battery " + soc + "%: head home";
        if (r != 0 && r <= -70 || feed != null && feed.rttMs > 150) return "Signal getting weak: stay closer";
        return "";
    }

    private String line(boolean ok, String s) { return (ok ? "✓ " : "✗ ") + s + "\n"; }

    private String walkCheck() {
        JSONObject s = link.status();
        int soc = s.optInt("soc", -1), r = rssi();
        boolean rtt = feed != null && feed.rttMs < 150;
        return "Before the walk\n" + line(link.keyed(), "only paired phones can drive it") + line(soc >= 50, "battery " + (soc < 0 ? "unknown" : soc + "%") + (soc >= 50 ? "" : " (want 50% or more)"))
                + line(s.has("map") && s.isNull("map"), "LiDAR map " + (s.isNull("map") ? "ok" : s.optString("map")))
                + line(rtt && (r == 0 || r > -70), "link " + (feed == null || Float.isNaN(feed.rttMs) ? "not measured" : Math.round(feed.rttMs) + " ms") + (r == 0 ? "" : ", signal " + r + " dBm"))
                + "Policy: " + s.optString("policy", "–") + ". No stairs or curbs.\n\n";
    }

    // ------------------------------------------------------------------------------------------------ driving
    private void handsOff() { if (move != null) { move.cancel(); turn.cancel(); } }

    private final Stick.Listener sticks = new Stick.Listener() {
        public void moved() { ui.removeCallbacks(driveTick); driveTick.run(); }
        public void released() {
            if (move.held || turn.held) return;  // the other thumb is still driving
            ui.removeCallbacks(driveTick);
            vx = vy = wz = 0;
            if (link != null) link.driveZero();
        }
    };

    /** ~30 Hz, only while a thumb is on a stick. Runs on the UI thread on purpose: if the app hangs, the packets stop. */
    private final Runnable driveTick = new Runnable() {
        public void run() {
            if (link == null || !resumed || !(move.held || turn.held)) return;
            if (!power.isInteractive()) { handsOff(); return; }  // screen going off: about half a second before Android tells the app
            if (!canDrive()) { if (!link.fresh()) say("link lost: driving stopped. Lift your thumb and press again"); handsOff(); return; }
            float[] c = caps();
            vx = move.y * c[0]; vy = -move.x * c[1]; wz = -turn.x * c[2];
            link.drive(vx, vy, wz);
            ui.postDelayed(this, 33);
        }
    };

    // ------------------------------------------------------------------------------------------------ low body, look, shake, step
    /** needs (in the robot's "can" list), label, request, what to tell the person. Left / right are the ROBOT's own. */
    private static final String[][] MOVES = {
            {"look", "Look up", "\"look\",\"option\":10", ""}, {"look", "Look down", "\"look\",\"option\":-10", ""},
            {"shake", "Shake left", "\"shake\",\"option\":\"left\"", ""}, {"shake", "Shake right", "\"shake\",\"option\":\"right\"", ""},
            {"cross", "Step 1", "\"cross\",\"option\":1", "Step 1 is on: push the stick sideways"}, {"cross", "Step 2", "\"cross\",\"option\":2", "Step 2 is on: push the stick sideways"}};
    private LinearLayout moveRow;
    private Button lowB;
    private final Button[] moveB = new Button[MOVES.length];
    private int asked = -1, endLeft;  // the move being held by the app, and how often its end is still to be sent
    private long nAsk, tAsk, nLow, tLowAsk;
    private boolean lowAsk;

    /** Later than every press before, even if the phone's clock is set back. */
    private long press() { return Math.max(System.currentTimeMillis(), Math.max(nAsk, nLow) + 1); }

    private void askLow() {
        if (!canDrive()) return;
        endMove();
        lowAsk = link.status().optDouble("low_want", 0) <= 0;
        nLow = press(); tLowAsk = SystemClock.elapsedRealtime();
        log(lowAsk ? "Go low" : "Stand tall");
        link.low(lowAsk, nLow);
    }

    /** One tap starts a move, the same button (now "End") ends it. The app repeats it meanwhile: if the app or the link dies, the robot ends it by itself after 1 s. */
    private void askMove(int i) {
        if (asked == i) { endMove(); return; }
        if (!canDrive()) return;
        if (i < 4 && (move.held || turn.held)) { say("Lift your thumb off the stick first"); return; }
        asked = i; endLeft = 0; nAsk = press(); tAsk = SystemClock.elapsedRealtime();
        if (MOVES[i][3].isEmpty()) log(MOVES[i][1]); else say(MOVES[i][3]);
        link.held(MOVES[i][2], nAsk);
    }

    private void endMove() {
        if (asked < 0) return;
        log("End: " + MOVES[asked][1]);
        asked = -1; nAsk = press(); endLeft = 3;
        if (link != null) link.held("null", nAsk);
    }

    /** Every 0.1 s, on the UI thread on purpose, like driving. */
    private void moveTick(JSONObject s) {
        long now = SystemClock.elapsedRealtime();
        boolean d = canDrive();
        if (nLow > s.optLong("n_low", Long.MAX_VALUE) && now - tLowAsk < 1000 && d) link.low(lowAsk, nLow);  // until the robot has it
        if (asked >= 0 && (!resumed || !power.isInteractive() || !d)) endMove();
        else if (asked >= 0 && now - tAsk > 1000 && s.isNull("doing")) { log("the robot ended or refused: " + MOVES[asked][1]); asked = -1; }
        else if (asked >= 0) link.held(MOVES[asked][2], nAsk);
        else if (endLeft > 0) { endLeft--; link.held("null", nAsk); }
        String can = link.alive() ? String.valueOf(s.optJSONArray("can")) : "";
        boolean low = s.optDouble("low_want", 0) > 0 || s.optDouble("low", 0) > 0;
        int n = 0;
        for (int i = 0; i < MOVES.length; i++) {
            boolean has = can.contains("\"" + MOVES[i][0] + "\"");
            if (has) n++;
            show(moveB[i], has); on(moveB[i], d && !low); label(moveB[i], asked == i ? "End" : MOVES[i][1], asked == i);
        }
        boolean l = can.contains("\"low\"");
        show(lowB, l); on(lowB, d); label(lowB, s.optDouble("low_want", 0) > 0 ? "Stand tall" : "Go low", low);
        show(moveRow, l || n > 0);
    }

    private static void show(View v, boolean s) { int w = s ? View.VISIBLE : View.GONE; if (v.getVisibility() != w) v.setVisibility(w); }
    private void label(Button b, String t, boolean lit) { if (!t.contentEquals(b.getText())) b.setText(t); Object k = lit; if (!k.equals(b.getTag())) { b.setTag(k); b.setBackground(round(lit ? 0xFF1F8A7F : 0xFF2C6BA8, px(8))); } }

    private boolean canDrive() { return link != null && link.ours() && link.fresh() && link.mode().equals("WALK") && !link.stopping(); }

    /** Same scale as RoboLegion's slider: n x 0.1 m/s forward; sideways and turning scale with it. */
    private float[] caps() {
        float v = (speed.getProgress() + 1) / 10f;
        return new float[]{v, Math.min(.5f, .7f * v), Math.min(1f, 2f * v)};
    }

    private void sendLimits() {
        float[] c = caps();
        speedText.setText(String.format(Locale.US, "speed %d  ·  %.1f m/s, sideways %.2f, turn %.1f", speed.getProgress() + 1, c[0], c[1], c[2]));
        if (link != null) link.limits(c[0], c[1], c[2]);
    }

    private void stop() {
        ask(null, null, null);
        handsOff();
        asked = -1; endLeft = 0;
        if (link == null) return;
        if (link.lastOurs()) say("STOP: stopping, then sitting down");
        else say("STOP pressed, but our policy does not have the robot: nothing to stop from here");
        link.stop();
    }

    // ------------------------------------------------------------------------------------------------ start / stand / walk / sit
    /** Starts our service if needed (that alone moves nothing), checks that the robot lies down, asks, takes over the motors. */
    private void start() {
        if (starting || link == null) return;
        withService(this::askTakeover);
    }

    /** Starts our service if it is not running (that alone moves nothing), then goes on. */
    private void withService(Runnable then) {
        if (starting || link == null) return;
        if (link.alive()) { then.run(); return; }
        if (!ssh.installed()) { say("our service is not running, and this phone has no key to start it: Leave, then 'Set up this phone'"); return; }
        starting = true;
        say("starting our service on the robot ...");
        final PolicyLink l = link;
        work.post(() -> {
            String why = null;
            try {
                if (travel) pair(l, ssh);  // locked before it can be driven
                RobotShell.Result r = ssh.exec("[ -f /etc/systemd/system/go2-policy.service ] || { echo 'go2-policy is not installed on this robot'; exit 3; }; systemctl start go2-policy", 15000);
                if (!r.ok()) why = r.out;
                for (int i = 0; why == null && !l.alive() && i < 60; i++) SystemClock.sleep(250);
                if (why == null && !l.alive()) why = "it started but does not answer on UDP 9100";
            } catch (Exception e) { why = unreachable(e, travel) ? lost(travel) : String.valueOf(e.getMessage()); }
            final String w = why;
            ui.post(() -> { starting = false; if (l != link) return; if (w != null) say("could not start our service: " + w); else then.run(); });
        });
    }

    // ------------------------------------------------------------------------------------------------ which policy
    private LinearLayout polPane, polList;
    private TextView polWhy;
    private String polShown = "";
    private long polSince;

    private void togglePolicies() {
        if (polPane != null) { stage.removeView(polPane); polPane = null; return; }
        if (link.ours() && (link.mode().equals("WALK") || link.mode().equals("STAND_UP"))) { say("Sit first: the policy changes only while the robot lies down"); return; }
        withService(this::openPolicies);
    }

    private void openPolicies() {
        if (stage == null || polPane != null) return;
        ask(null, null, null);
        handsOff();
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(round(0xF51B232B, px(12)));
        v.setPadding(px(14), px(8), px(14), px(10));
        v.setClickable(true);
        LinearLayout h = new LinearLayout(this);
        TextView t = text("Walking policy", 16, TEXT); t.setTypeface(Typeface.DEFAULT_BOLD);
        h.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        h.addView(button("Close", 0xFF33485A, this::togglePolicies), new LinearLayout.LayoutParams(px(80), px(36)));
        v.addView(h);
        polWhy = text("asking the robot ...", 13, AMBER);
        v.addView(polWhy);
        polList = new LinearLayout(this);
        polList.setOrientation(LinearLayout.VERTICAL);
        ScrollView s = new ScrollView(this);
        s.addView(polList);
        v.addView(s, new LinearLayout.LayoutParams(-1, -2));
        polShown = ""; link.policies = null; polSince = SystemClock.elapsedRealtime();
        polPane = v;
        stage.addView(v, new FrameLayout.LayoutParams(px(440), -2, Gravity.CENTER));
        ui.removeCallbacks(polTick); polTick.run();
    }

    private final Runnable polTick = new Runnable() {
        public void run() {
            if (polPane == null || link == null) return;
            link.cmd("policies");
            fillPolicies();
            ui.postDelayed(this, 400);
        }
    };

    private void fillPolicies() {
        JSONObject m = link.policies;
        if (!link.alive()) { polWhy.setText("no link to the robot"); return; }
        if (m == null) { if (SystemClock.elapsedRealtime() - polSince > 3000) polWhy.setText("The robot's software is too old for this: it needs the update from the laptop"); return; }
        String why = m.optString("why");
        String msg = link.status().optString("msg");
        polWhy.setText(!why.isEmpty() ? why : msg.startsWith("policy not changed") ? msg : "Tap one to use it. The robot stays lying down. The pinned laptop app uses the same one.");
        if (m.toString().equals(polShown)) return;
        polShown = m.toString();
        polList.removeAllViews();
        JSONArray l = m.optJSONArray("list");
        for (int i = 0; l != null && i < l.length(); i++) {
            JSONObject c = l.optJSONObject(i);
            final String name = c.optString("name"), file = c.optString("file");
            boolean now = file.equals(m.optString("now"));
            Button b = button(name + (now ? "   ✓ in use" : ""), now ? 0xFF1F8A7F : 0xFF2C6BA8, () -> { log("policy asked: " + name); say("changing to " + name + " ..."); link.usePolicy(file); });
            b.setEnabled(!now && why.isEmpty()); b.setAlpha(now || why.isEmpty() ? 1 : .35f);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, px(40)); p.topMargin = px(8);
            polList.addView(b, p);
            polList.addView(text(c.optString("note"), 11.5f, MUTED));
        }
        if (l == null || l.length() == 0) polList.addView(text("There is no list on the robot yet.", 13, TEXT));
    }

    private boolean lyingNow() { return link.fresh() && link.status().optBoolean("lying", false) && link.status().optInt("age_ms", 9999) < 500; }

    private void askTakeover() {
        if (link.owner().equals("ours")) return;
        if (!link.status().has("lying")) { say("no robot state yet: try again in a moment"); return; }
        if (!lyingNow()) { say("not started: the robot is not lying down (legs not folded). Lay it down first, then Start"); return; }
        ask((travel ? walkCheck() : "") + "Robot is lying down. Start gives its motors to our policy; it stays down until you press Stand.\n\nAt least 1 m clear around it, nobody touching it?", "Clear: start", () -> {
            if (!lyingNow()) { say("not started: the robot is no longer lying down"); return; }
            say("taking over the motors");
            link.cmd("takeover");
            sendLimits();
        });
    }

    private void askStand() {
        ask("The robot will stand up now.\n\nAt least 1 m clear around it?", "Clear: stand up", () -> { if (link.ours()) { log("Stand"); link.cmd("stand"); } });
    }

    private void leave() {
        String m = link.mode();
        if (link.lastOurs() && (m.equals("WALK") || m.equals("STAND_UP") || link.owner().equals("busy") || !link.alive())) {
            if (!link.alive()) ask("The link is down and the robot may still be up under our policy. It stands still without commands.\n\nLeave anyway?", "Leave", this::disconnectToStart);
            else ask("The robot is still up. Sit it down first?", "Sit, then leave", () -> { stop(); leaveWhenDown(SystemClock.elapsedRealtime() + 12000); });
        } else disconnectToStart();
    }

    private void leaveWhenDown(long until) {
        if (link == null) return;
        if (link.ours() && (link.mode().equals("PASSIVE") || link.mode().equals("DAMPING") || link.mode().equals("SIT") && link.status().optBoolean("lying"))) { disconnectToStart(); return; }
        if (SystemClock.elapsedRealtime() > until) { say("still connected: the robot has not reported lying down"); return; }
        ui.postDelayed(() -> leaveWhenDown(until), 200);
    }

    private void disconnectToStart() { disconnect(); unjoin(); connectScreen(""); }

    private void disconnect() {
        handsOff();
        if (feed != null) feed.close();
        if (cam != null) cam.close();
        if (link != null) { final PolicyLink l = link; ui.postDelayed(l::close, 150); log("disconnected"); }  // lets the last zero out
        if (ssh != null) { final RobotShell s = ssh; new Thread(s::close).start(); }
        if (wifiLock != null) { wifiLock.release(); wifiLock = null; }
        link = null; feed = null; cam = null; ssh = null; move = turn = null; map = null; ask = null; logPane = null; polPane = null;
    }

    // ------------------------------------------------------------------------------------------------ status -> screen
    private String lastMsg = "", lastState = "", lastFault = "", lastMap = "";

    private void onStatus(JSONObject s) {  // network thread: only logs changes; the screen is redrawn by tick
        String st = s.optString("owner") + " / " + (s.isNull("mode") ? "-" : s.optString("mode")) + " / " + s.optString("policy");
        String f = s.isNull("fault") ? "" : s.optString("fault"), m = s.isNull("map") ? "" : s.optString("map"), msg = s.optString("msg");
        if (!st.equals(lastState)) { log("state: " + st); lastState = st; }
        if (!msg.equals(lastMsg)) { log("robot: " + msg); lastMsg = msg; }
        if (!f.equals(lastFault)) { log(f.isEmpty() ? "fault cleared" : "FAULT: " + f); lastFault = f; }
        if (!m.equals(lastMap)) { log(m.isEmpty() ? "policy's map ok" : "policy's map: " + m); lastMap = m; }
    }

    private boolean wasAlive;
    private final Runnable tick = new Runnable() {
        public void run() {
            if (link != null) refresh();
            ui.postDelayed(this, 100);
        }
    };

    private static String brief(String s) { return s.startsWith("lost") ? "lost, retrying (see Log)" : s; }
    private static String num(double v, String f) { return Double.isNaN(v) ? "–" : String.format(Locale.US, f, v); }

    private void refresh() {
        JSONObject s = link.status();
        boolean alive = link.alive(), ours = link.ours(), stopping = link.stopping();
        String mode = link.mode(), fault = s.isNull("fault") ? "" : s.optString("fault");
        if (alive != wasAlive) { log(alive ? "service answers" : "service link lost"); wasAlive = alive; }

        String who = !alive ? (link.error.isEmpty() ? link.lockedOut ? "robot is in Travel mode: set up this phone, then connect again" : travel && !pairWhy.isEmpty() ? "not paired: " + pairWhy : ssh != null && ssh.installed() ? "not started yet: robot lying down, then press Start" : "our service is not answering" : "no link: " + link.error)
                : ours ? "OUR POLICY  ·  " + mode : link.owner().equals("busy") ? "taking over ..." : s.optBoolean("lying") ? "ready: lying down, press Start" : "not ours yet: lay the robot down, then Start";
        top.setText((travel ? "TRAVEL  ·  " : "") + who + (stopping ? "  ·  STOPPING" : "") + (alive && s.optBoolean("sim") ? "  ·  SIMULATION" : ""));
        top.setTextColor(!alive || !fault.isEmpty() ? 0xFFFF7B7B : ours ? TEAL : TEXT);

        MapFeed.Frame fr = feed == null ? null : feed.frame;
        long now = SystemClock.elapsedRealtime();
        boolean pose = fr != null && now - fr.t < 1000;
        JSONArray c = s.optJSONArray("cmd"), k = s.optJSONArray("caps");
        StringBuilder b = new StringBuilder();
        if (!fault.isEmpty()) b.append("FAULT    ").append(fault).append('\n');
        b.append("policy   ").append(alive ? s.optString("policy", "–") : "–").append(activeFile.isEmpty() ? "" : "  (" + activeFile + ")").append('\n');
        b.append("map      ").append(!alive ? "–" : s.isNull("map") ? "ok" : s.optString("map")).append(feed == null || Double.isNaN(feed.cloudAge) ? "" : String.format(Locale.US, "  %.2f s old, %d%% seen", feed.cloudAge, Math.round(feed.scanKnown * 100))).append('\n');
        b.append("body     ").append(pose ? num(fr.height * 100, "%.0f cm") : s.has("height") && alive ? num(s.optDouble("height") * 100, "%.0f cm") : "–").append("   tilt ").append(alive && s.has("tilt_deg") ? s.optDouble("tilt_deg") + "°" : "–").append('\n');
        b.append(pose ? String.format(Locale.US, "position %.2f, %.2f m\n", fr.pos[0], fr.pos[1]) : "position –\n");
        b.append(String.format(Locale.US, "asked    %+.2f %+.2f %+.2f\n", vx, vy, wz));
        b.append("running  ").append(alive && c != null ? String.format(Locale.US, "%+.2f %+.2f %+.2f", c.optDouble(0), c.optDouble(1), c.optDouble(2)) : "–")
                .append(alive && k != null ? String.format(Locale.US, "  max %.1f", k.optDouble(0)) : "").append('\n');
        b.append("battery  ").append(alive && s.has("soc") ? s.optInt("soc") + "%" : "–").append("   motors ").append(alive && s.has("temp_max") ? s.optInt("temp_max") + "°C" : "–").append('\n');
        b.append("link     ").append(feed == null || Float.isNaN(feed.rttMs) ? "–" : Math.round(feed.rttMs) + " ms").append("   status ").append(link.age() > 99999 ? "–" : link.age() + " ms").append('\n');
        b.append("lidar    ").append(feed == null ? "no key" : feed.state.equals("live") ? Math.round(feed.hz) + " Hz" : brief(feed.state));
        if (cam != null && camMode > 0) b.append("\ncamera   ").append(cam.state.equals("live") ? Math.round(cam.fps) + " fps" : brief(cam.state));
        info.setText(b);

        if (cam != null) cam.setAlpha(now - cam.tFrame < 1000 ? 1 : .2f);  // a frozen picture must not look live
        String warn = travel ? travelWarning() : "";
        if (!warn.equals(lastWarn)) {
            if (!warn.isEmpty()) { log("warning: " + warn); root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); }
            lastWarn = warn;
        }
        String msg = !warn.isEmpty() && now - tNote >= 2500 ? warn : now - tNote < 6000 ? noteText : alive ? s.optString("msg") : noteText;
        note.setText(msg);
        note.setVisibility(msg.isEmpty() ? View.GONE : View.VISIBLE);

        polB.setText(alive ? "Policy: " + s.optString("policy", "–") : "Policy");
        if (polPane != null && ours && (mode.equals("WALK") || mode.equals("STAND_UP"))) togglePolicies();  // never over the map while it is up
        on(startB, !starting && !ours && !(alive && link.owner().equals("busy")));
        on(standB, ours && !stopping && (mode.equals("PASSIVE") || mode.equals("DAMPING") || mode.equals("SIT")));
        on(walkB, ours && !stopping && (mode.equals("STAND_UP") || mode.equals("WALK")));
        on(sitB, ours && (mode.equals("STAND_UP") || mode.equals("WALK")));
        on(cutB, ours && !mode.equals("DAMPING") && !mode.equals("PASSIVE"));
        boolean d = canDrive();
        move.usable(d); turn.usable(d);
        moveTick(s);
        if (logPane != null) { boolean dirty; synchronized (lines) { dirty = logDirty; } if (dirty) logText.setText(logAll()); }
    }

    private static void on(Button b, boolean e) { if (b.isEnabled() != e) { b.setEnabled(e); b.setAlpha(e ? 1 : .35f); } }

    // ------------------------------------------------------------------------------------------------ screens
    private int px(float v) { return Math.round(v * dp); }
    private TextView text(String s, float sp, int col) { TextView t = new TextView(this); t.setText(s); t.setTextSize(sp); t.setTextColor(col); return t; }

    private static GradientDrawable round(int col, float r) { GradientDrawable g = new GradientDrawable(); g.setColor(col); g.setCornerRadius(r); return g; }

    private Button button(String s, int col, Runnable r) {
        Button b = new Button(this);
        b.setText(s); b.setAllCaps(false); b.setTextSize(14); b.setTextColor(Color.WHITE); b.setPadding(px(4), 0, px(4), 0);
        b.setMinWidth(0); b.setMinimumWidth(0); b.setMinHeight(0); b.setMinimumHeight(0); b.setStateListAnimator(null);
        b.setBackground(round(col, px(8)));
        b.setOnClickListener(v -> r.run());
        return b;
    }

    private EditText field(String hint, String val, int type) {
        EditText e = new EditText(this);
        e.setHint(hint); e.setText(val); e.setTextColor(TEXT); e.setHintTextColor(MUTED); e.setInputType(type); e.setSingleLine(); e.setTextSize(16);
        e.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI | android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        return e;
    }

    private LinearLayout row(View... v) {
        LinearLayout l = new LinearLayout(this);
        for (int i = 0; i < v.length; i++) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, px(44), 1); if (i > 0) p.leftMargin = px(8); l.addView(v[i], p); }
        return l;
    }

    private void connectScreen(String err) {
        root.removeAllViews();
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setPadding(px(24), px(16), px(24), px(16));
        updB = button("Check for update", 0xFF33485A, this::installUpdate);
        if (update != null) updB.setText("Update to " + update[1]);
        LinearLayout head = new LinearLayout(this);
        head.addView(text("Go2 Remote", 24, TEXT), new LinearLayout.LayoutParams(0, -2, 1));
        head.addView(updB, new LinearLayout.LayoutParams(px(300), px(36)));
        v.addView(head);
        v.addView(text("Our walking policy, our map. Connecting does not move the robot.", 13, MUTED));
        final boolean tr = travelPref();
        Button hb = button("Home Wi-Fi", tr ? 0xFF33485A : 0xFF2C6BA8, () -> { }), tb = button("Travel (robot's own Wi-Fi)", tr ? 0xFF2C6BA8 : 0xFF33485A, () -> { });
        v.addView(row(hb, tb));
        v.addView(text(tr ? "Before you leave home: turn on the robot's Wi-Fi with the robot lying down. This app makes the password, keeps it encrypted on this phone, and joins by itself; Android asks once. Later, outside, just press Connect. Only paired phones can drive it until you connect in Home again. Stay within a few metres: if the link drops, it stops and stands."
                : "Phone and robot on the same Wi-Fi.", 12, MUTED));
        EditText ip = field("Robot address, e.g. 192.168.1.50", address(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText hn = field("Hotspot name, e.g. Go2_12345", prefs.getString("hotname", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText hp = field(prefs.contains("hotpw") ? "Password: remembered" : "Hotspot password", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        android.widget.CheckBox keep = new android.widget.CheckBox(this);
        keep.setText("Remember password on this phone"); keep.setTextColor(MUTED); keep.setChecked(prefs.contains("hotpw"));
        final boolean auto = tr && Build.VERSION.SDK_INT >= 29;
        ip.setContentDescription("address");
        LinearLayout byHand = new LinearLayout(this);
        byHand.setOrientation(LinearLayout.VERTICAL);
        if (auto) byHand.addView(row(hn, hp, keep));
        byHand.addView(ip, new LinearLayout.LayoutParams(-1, px(48)));
        EditText port = field("SSH port", String.valueOf(prefs.getInt("sshport", 22)), InputType.TYPE_CLASS_NUMBER);
        EditText pw = field("Robot root password: only for 'Set up this phone', never saved", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView msg = text(err, 13, AMBER);

        Runnable save = () -> {
            int p; try { p = Integer.parseInt(port.getText().toString().trim()); } catch (NumberFormatException e) { p = 22; }
            prefs.edit().putString(hostKey(), ip.getText().toString().trim()).putInt("sshport", p).apply();
        };
        hb.setOnClickListener(x -> { if (switching) return; unjoin(); save.run(); prefs.edit().putBoolean("travel", false).apply(); connectScreen(""); });
        tb.setOnClickListener(x -> { if (switching) return; save.run(); prefs.edit().putBoolean("travel", true).apply(); connectScreen(""); });
        Button go = button("Connect", 0xFF1F8A7F, () -> {
            if (switching) return;
            save.run();
            if (address().isEmpty()) { msg.setText("Type the robot's address first"); return; }
            ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(), 0);
            if (auto && byHand.getVisibility() == View.GONE) {  // the hotspot this app made
                String n = prefs.getString("hotname", "");
                if (n.isEmpty()) { msg.setText("First, at home: turn on the robot's Wi-Fi"); return; }
                msg.setText("Joining " + n + " ...");
                try { join(n, keptPassword(), this::connect, msg::setText); } catch (RuntimeException e) { unjoin(); msg.setText("Could not ask Android for " + n + ": " + e.getMessage()); }
                return;
            }
            String name = hn.getText().toString().trim();
            if (!auto || name.isEmpty()) { connect(); return; }
            String typed = hp.getText().toString(), pw1 = typed.isEmpty() ? keptPassword() : typed;
            hp.setText("");
            if (!pw1.isEmpty() && (pw1.length() < 8 || pw1.length() > 63)) { msg.setText("A Wi-Fi password has 8 to 63 characters"); return; }
            if (!keep.isChecked()) keepPassword(null); else if (!typed.isEmpty()) keepPassword(typed);
            if (!name.equals(prefs.getString("hotname", ""))) prefs.edit().putString("hotname", name).remove("hotap").remove("hotok").apply();
            msg.setText("Joining " + name + " ... Allow it if Android asks.");
            try { join(name, pw1, this::connect, msg::setText); }
            catch (RuntimeException e) { unjoin(); msg.setText("Could not ask Android for " + name + ": " + e.getMessage()); }
        });
        if (tr) {
            String made = prefs.getBoolean("hotmade", false) ? prefs.getString("hotname", "") : "";
            Button on = button("Turn on the robot's Wi-Fi", 0xFF2C6BA8, () -> { }), back = button("Robot back to home Wi-Fi", 0xFF33485A, () -> { }), other = button("Other hotspot ...", 0xFF33485A, () -> byHand.setVisibility(byHand.getVisibility() == View.GONE ? View.VISIBLE : View.GONE));
            on.setOnClickListener(x -> robotOut(msg));
            back.setOnClickListener(x -> robotHome(msg));
            if (auto) v.addView(row(on, back, other)); else byHand.setVisibility(View.VISIBLE);
            if (auto) byHand.setVisibility(View.GONE);
            if (!made.isEmpty()) go.setText("Connect to " + made);
        }
        v.addView(byHand);
        v.addView(row(go));

        LinearLayout set = new LinearLayout(this);
        set.setOrientation(LinearLayout.VERTICAL);
        set.addView(text("\nOne-time setup. It lets this phone start our service, show the map and read the robot's log. It puts a key made on this phone on the robot. Anyone holding this unlocked phone then has full access to the robot; 'Remove this phone' takes it away again.", 12, MUTED));
        set.addView(row(pw, port));
        Button in = button("Set up this phone", 0xFF33485A, () -> { }), out = button("Remove this phone", 0xFF33485A, () -> { }), forget = button("Robot was reinstalled", 0xFF33485A, () -> { });
        in.setOnClickListener(x -> {
            save.run();
            String secret = pw.getText().toString();
            pw.setText("");
            key(msg, "setting up ...", "This phone is set up.", s -> s.install(secret));
        });
        out.setOnClickListener(x -> { save.run(); key(msg, "removing ...", "This phone's key is off the robot.", RobotShell::uninstall); });
        forget.setOnClickListener(x -> { save.run(); key(msg, "", "Forgot the robot's old identity. Set up this phone again.", RobotShell::forgetHostKey); });
        set.addView(row(in, out, forget));
        v.addView(msg);
        v.addView(set);
        ScrollView sc = new ScrollView(this);
        sc.addView(v);
        root.addView(sc);
    }

    private interface Job { void run(RobotShell s) throws Exception; }

    private void key(TextView msg, String busy, String done, Job j) {
        String h = address();
        if (h.isEmpty()) { msg.setText("Type the robot's address first"); return; }
        msg.setText(busy);
        ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(), 0);
        RobotShell s = new RobotShell(getFilesDir(), prefs, h, prefs.getInt("sshport", 22), robotId());
        work.post(() -> {
            String r;
            try { j.run(s); r = done; } catch (Exception e) { r = "Did not work: " + (e.getMessage() == null ? e.toString() : e.getMessage()); }
            s.close();
            final String t = r;
            log(t);
            ui.post(() -> msg.setText(t));
        });
    }

    private void connect() {
        host = address();
        travel = travelPref(); pairWhy = ""; lastWarn = "";
        if (travel) {  // no Wi-Fi power saving: it adds delay and drops
            wifiLock = ((android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE)).createWifiLock(
                    Build.VERSION.SDK_INT >= 29 ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "go2:travel");
            wifiLock.acquire();
        }
        activeFile = "";
        lastMsg = lastState = lastFault = lastMap = ""; wasAlive = false; noteText = ""; starting = false;
        log("connecting to " + host + (travel ? " (travel)" : ""));
        link = new PolicyLink(host, travel, this::onStatus);
        ssh = new RobotShell(getFilesDir(), prefs, host, prefs.getInt("sshport", 22), robotId());
        driveScreen();
        if (ssh.installed()) {
            feed = new MapFeed(ssh, this::log);
            map.feed = feed;
            final RobotShell s = ssh;
            final PolicyLink l0 = link;
            final boolean tr = travel;
            work.post(() -> {
                try {
                    if (tr) { pair(l0, s); learnAp(s); }
                    else s.exec("rm -f /opt/go2-policy/pair.lock", 8000);  // back home: the laptop apps may drive again
                } catch (Exception e) { say(unreachable(e, tr) ? lost(tr) : (tr ? "travel mode not ready: " : "could not end travel mode: ") + e.getMessage()); }
                try {  // which network file our service loads (use_policy.sh)
                    RobotShell.Result r = s.exec("cat /opt/go2-policy/ACTIVE 2>/dev/null || echo policy.npz; systemctl is-active go2-policy go2-lidar-sidecar | tr '\\n' ' '", 8000);
                    String[] l = r.out.split("\n");
                    ui.post(() -> { if (s == ssh) activeFile = l[0].trim(); });
                    log("policy file: " + l[0].trim() + (l.length > 1 ? ", service / map process: " + l[1].trim() : ""));
                } catch (Exception e) { log("SSH: " + e.getMessage()); }
            });
        } else say("no map, no Start: this phone is not set up yet (Leave, then 'Set up this phone')");
        cam.show(camMode > 0);
        sendLimits();
    }

    private void driveScreen() {
        root.removeAllViews();
        LinearLayout all = new LinearLayout(this);
        root.addView(all);
        stage = new FrameLayout(this);
        all.addView(stage, new LinearLayout.LayoutParams(0, -1, 1));

        map = new MapView(this);
        stage.addView(map);
        cam = new Camera(this, host, this::log);
        stage.addView(cam);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setPadding(px(10), px(6), px(8), px(6));
        left.setBackground(round(0xA810151A, px(8)));
        top = text("", 15, TEXT); top.setTypeface(Typeface.DEFAULT_BOLD); top.setShadowLayer(6, 0, 0, Color.BLACK);
        info = text("", 10.5f, TEXT); info.setTypeface(Typeface.MONOSPACE); info.setShadowLayer(6, 0, 0, Color.BLACK);
        note = text("", 13, AMBER); note.setShadowLayer(6, 0, 0, Color.BLACK); note.setMaxLines(3); note.setMaxWidth(px(330));
        left.addView(top); left.addView(note); left.addView(info);
        stage.addView(left, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START));

        move = new Stick(this, "move", false, sticks);
        turn = new Stick(this, "turn", true, sticks);
        FrameLayout.LayoutParams a = new FrameLayout.LayoutParams(px(140), px(140), Gravity.BOTTOM | Gravity.START), z = new FrameLayout.LayoutParams(px(140), px(140), Gravity.BOTTOM | Gravity.END);
        a.setMargins(px(12), 0, 0, px(10)); z.setMargins(0, 0, px(12), px(10));
        stage.addView(move, a); stage.addView(turn, z);

        LinearLayout sp = new LinearLayout(this);
        sp.setOrientation(LinearLayout.VERTICAL);
        speedText = text("", 12, TEXT); speedText.setGravity(Gravity.CENTER); speedText.setShadowLayer(6, 0, 0, Color.BLACK);
        speed = new SeekBar(this);
        speed.setMax(9); speed.setProgress(1);  // starts at 2 = 0.2 m/s every time, never remembered
        speed.setContentDescription("speed");
        speed.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int p, boolean u) { sendLimits(); }
            public void onStartTrackingTouch(SeekBar b) { }
            public void onStopTrackingTouch(SeekBar b) { log("speed cap " + (speed.getProgress() + 1)); }
        });
        moveRow = new LinearLayout(this);
        moveRow.setVisibility(View.GONE);
        moveRow.setBaselineAligned(false);
        asked = -1; endLeft = 0; nLow = 0;
        lowB = button("Go low", 0xFF2C6BA8, this::askLow);
        for (int i = 0; i < MOVES.length; i++) { final int j = i; moveB[i] = button(MOVES[i][1], 0xFF2C6BA8, () -> askMove(j)); }
        for (int i = -1; i < MOVES.length; i++) {
            Button b = i < 0 ? lowB : moveB[i];
            b.setTextSize(11);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, px(40), 1); p.setMargins(px(2), 0, px(2), px(6));
            moveRow.addView(b, p);
        }
        sp.addView(moveRow);
        sp.addView(speedText); sp.addView(speed, new LinearLayout.LayoutParams(-1, px(32)));
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        sl.setMargins(px(160), 0, px(160), px(8));
        stage.addView(sp, sl);

        // ---- right column: STOP and the buttons, never covered
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setBackgroundColor(PANEL);
        side.setPadding(px(8), px(8), px(8), px(8));
        stopB = button("STOP", RED, () -> { });
        stopB.setTextSize(28); stopB.setTypeface(Typeface.DEFAULT_BOLD);
        stopB.setOnTouchListener((v, e) -> {  // on touch, not on release
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); v.setAlpha(.6f); stop(); }
            else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) v.setAlpha(1);
            return true;
        });
        side.addView(stopB, new LinearLayout.LayoutParams(-1, 0, 1));
        polB = button("Policy", 0xFF33485A, this::togglePolicies);
        polB.setTextSize(13);
        startB = button("Start", 0xFF1F8A7F, this::start);
        standB = button("Stand", 0xFF2C6BA8, this::askStand);
        walkB = button("Walk", 0xFF2C6BA8, () -> { log("Walk"); sendLimits(); link.cmd("walk"); });
        sitB = button("Sit", 0xFF2C6BA8, () -> { log("Sit"); handsOff(); endMove(); link.cmd("sit"); });
        cutB = button("Cut motors (hold)", 0xFF7A2E2E, () -> say("Cutting the motors DROPS a standing robot. Hold the button to do it"));
        cutB.setTextSize(12);
        cutB.setOnLongClickListener(v -> { cut(); return true; });
        camB = button("Camera", 0xFF33485A, () -> { camMode = (camMode + 1) % 3; layoutCam(); });
        scanB = button("Policy view", 0xFF33485A, () -> { map.showScan = !map.showScan; scanB.setAlpha(map.showScan ? 1 : .5f); });
        Button logB = button("Log", 0xFF33485A, this::toggleLog), clr = button("Clear map", 0xFF33485A, () -> { if (feed != null) feed.clear(); }), bye = button("Leave", 0xFF33485A, this::leave);
        for (Button b : new Button[]{camB, scanB, logB, clr, bye}) b.setTextSize(12);
        LinearLayout[] R = {row(polB), row(startB, standB), row(walkB, sitB), row(cutB), row(camB, scanB), row(logB, clr, bye)};
        for (int i = 0; i < R.length; i++) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, px(i == 1 || i == 2 ? 44 : 34)); p.topMargin = px(7); side.addView(R[i], p); for (int j = 0; j < R[i].getChildCount(); j++) R[i].getChildAt(j).getLayoutParams().height = -1; }
        all.addView(side, new LinearLayout.LayoutParams(px(186), -1));
        layoutCam();
        sendLimits();
    }

    private void layoutCam() {
        cam.show(camMode > 0 && resumed);
        cam.setVisibility(camMode > 0 ? View.VISIBLE : View.GONE);
        FrameLayout.LayoutParams p = camMode == 2 ? new FrameLayout.LayoutParams(-1, -1) : new FrameLayout.LayoutParams(px(214), px(120), Gravity.TOP | Gravity.END);
        if (camMode != 2) p.setMargins(0, px(8), px(8), 0);
        cam.setLayoutParams(p);
        cam.setAlpha(1);
    }

    /** The service's double E-STOP: first = stop and sit, second = motors limp at once. */
    private void cut() {
        say("CUTTING THE MOTORS");
        handsOff();
        link.cmd("estop");
        final PolicyLink l = link;
        ui.postDelayed(() -> { if (l == link && l.ours() && !l.mode().equals("DAMPING")) l.cmd("estop"); }, 250);
    }

    /** A question on the map area; STOP and the other buttons stay reachable. Null = close it. */
    private void ask(String q, String yes, Runnable r) {
        if (ask != null) { stage.removeView(ask); ask = null; }
        if (q == null || stage == null) return;
        handsOff();
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(round(0xF51B232B, px(12)));
        v.setPadding(px(18), px(14), px(18), px(14));
        v.setClickable(true);
        v.addView(text(q, 16, TEXT));
        LinearLayout b = row(button("Cancel", 0xFF33485A, () -> ask(null, null, null)), button(yes, 0xFF1F8A7F, () -> { ask(null, null, null); if (link != null) r.run(); }));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2); p.topMargin = px(14);
        v.addView(b, p);
        ask = v;
        stage.addView(v, new FrameLayout.LayoutParams(px(380), -2, Gravity.CENTER));
    }

    private void toggleLog() {
        if (logPane != null) { stage.removeView(logPane); logPane = null; return; }
        handsOff();
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setBackgroundColor(0xF210151A);
        v.setPadding(px(10), px(6), px(10), px(6));
        v.setClickable(true);
        Button share = button("Share", 0xFF1F8A7F, () -> {
            Intent i = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Go2 log").putExtra(Intent.EXTRA_TEXT, logAll());
            startActivity(Intent.createChooser(i, "Share log"));
        });
        Button robot = button("Get robot's log", 0xFF33485A, this::robotLog);
        LinearLayout h = row(share, robot, button("Close", 0xFF33485A, this::toggleLog));
        v.addView(h, new LinearLayout.LayoutParams(-1, px(38)));
        logText = text(logAll(), 10.5f, TEXT);
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextIsSelectable(true);
        ScrollView s = new ScrollView(this);
        s.addView(logText);
        v.addView(s, new LinearLayout.LayoutParams(-1, 0, 1));
        s.post(() -> s.fullScroll(View.FOCUS_DOWN));
        logPane = v;
        stage.addView(v, new FrameLayout.LayoutParams(-1, -1));
    }

    private void robotLog() {
        if (ssh == null || !ssh.installed()) { say("this phone is not set up: no access to the robot's log"); return; }
        final RobotShell s = ssh;
        work.post(() -> {
            try {
                RobotShell.Result r = s.exec("journalctl -u go2-policy -u go2-lidar-sidecar -n 200 --no-pager -o short-iso", 12000);
                log("---- robot's own log ----\n" + r.out + "\n---- end ----");
            } catch (Exception e) { log("robot's log: " + e.getMessage()); }
        });
    }
}
