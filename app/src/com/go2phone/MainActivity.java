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
    private Button startB, standB, walkB, sitB, cutB, stopB, camB, scanB;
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
        connectScreen("");
        log("Go2 Remote 0.1 on Android " + Build.VERSION.RELEASE);
    }

    /** The robot is on WiFi; without this, Android may send our packets over mobile data when that WiFi has no internet. */
    private void stayOnWifi() {
        final ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        NetworkRequest r = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
        cm.registerNetworkCallback(r, new ConnectivityManager.NetworkCallback() {
            Network cur;
            @Override public void onAvailable(Network n) { cur = n; cm.bindProcessToNetwork(n); log("WiFi up"); }
            @Override public void onLost(Network n) {
                if (!n.equals(cur)) return;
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
        resumed = false;
        if (link != null && link.ours() && link.mode().equals("WALK")) log("app left the screen: driving stopped, the robot stands");
        ui.removeCallbacks(tick);
        if (cam != null) cam.show(false);
        if (feed != null) feed.show(false);
        if (map != null) map.onPause();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (!f) handsOff(); else full(); }
    @Override public void onBackPressed() { if (link == null) super.onBackPressed(); else leave(); }
    @Override protected void onDestroy() { disconnect(); work.getLooper().quitSafely(); super.onDestroy(); }

    private void full() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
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
        if (link == null) return;
        if (link.lastOurs()) say("STOP: stopping, then sitting down");
        else say("STOP pressed, but our policy does not have the robot: nothing to stop from here");
        link.stop();
    }

    // ------------------------------------------------------------------------------------------------ start / stand / walk / sit
    /** Starts our service if needed (that alone moves nothing), checks that the robot lies down, asks, takes over the motors. */
    private void start() {
        if (starting || link == null) return;
        if (link.alive()) { askTakeover(); return; }
        if (!ssh.installed()) { say("our service is not running, and this phone has no key to start it: Leave, then 'Set up this phone'"); return; }
        starting = true;
        say("starting our service on the robot ...");
        final PolicyLink l = link;
        work.post(() -> {
            String why = null;
            try {
                RobotShell.Result r = ssh.exec("[ -f /etc/systemd/system/go2-policy.service ] || { echo 'go2-policy is not installed on this robot'; exit 3; }; systemctl start go2-policy", 15000);
                if (!r.ok()) why = r.out;
                for (int i = 0; why == null && !l.alive() && i < 60; i++) SystemClock.sleep(250);
                if (why == null && !l.alive()) why = "it started but does not answer on UDP 9100";
            } catch (Exception e) { why = String.valueOf(e.getMessage()); }
            final String w = why;
            ui.post(() -> { starting = false; if (l != link) return; if (w != null) say("could not start our service: " + w); else askTakeover(); });
        });
    }

    private boolean lyingNow() { return link.fresh() && link.status().optBoolean("lying", false) && link.status().optInt("age_ms", 9999) < 500; }

    private void askTakeover() {
        if (link.owner().equals("ours")) return;
        if (!link.status().has("lying")) { say("no robot state yet: try again in a moment"); return; }
        if (!lyingNow()) { say("not started: the robot is not lying down (legs not folded). Lay it down first, then Start"); return; }
        ask("Robot is lying down. Start gives its motors to our policy; it stays down until you press Stand.\n\nAt least 1 m clear around it, nobody touching it?", "Clear: start", () -> {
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

    private void disconnectToStart() { disconnect(); connectScreen(""); }

    private void disconnect() {
        handsOff();
        if (feed != null) feed.close();
        if (cam != null) cam.close();
        if (link != null) { final PolicyLink l = link; ui.postDelayed(l::close, 150); log("disconnected"); }  // lets the last zero out
        if (ssh != null) { final RobotShell s = ssh; new Thread(s::close).start(); }
        link = null; feed = null; cam = null; ssh = null; move = turn = null; map = null; ask = null; logPane = null;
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

        String who = !alive ? (link.error.isEmpty() ? "our service is not answering" : "no link: " + link.error)
                : ours ? "OUR POLICY  ·  " + mode : link.owner().equals("busy") ? "taking over ..." : s.optBoolean("lying") ? "ready: lying down, press Start" : "not ours yet: lay the robot down, then Start";
        top.setText(who + (stopping ? "  ·  STOPPING" : "") + (alive && s.optBoolean("sim") ? "  ·  SIMULATION" : ""));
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
        String msg = now - tNote < 6000 ? noteText : alive ? s.optString("msg") : noteText;
        note.setText(msg);
        note.setVisibility(msg.isEmpty() ? View.GONE : View.VISIBLE);

        on(startB, !starting && !ours && !(alive && link.owner().equals("busy")));
        on(standB, ours && !stopping && (mode.equals("PASSIVE") || mode.equals("DAMPING") || mode.equals("SIT")));
        on(walkB, ours && !stopping && (mode.equals("STAND_UP") || mode.equals("WALK")));
        on(sitB, ours && (mode.equals("STAND_UP") || mode.equals("WALK")));
        on(cutB, ours && !mode.equals("DAMPING") && !mode.equals("PASSIVE"));
        boolean d = canDrive();
        move.usable(d); turn.usable(d);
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
        v.addView(text("Go2 Remote", 24, TEXT));
        v.addView(text("Our walking policy, our map. Connecting does not move the robot.", 13, MUTED));
        EditText ip = field("Robot address, e.g. 192.168.1.50", prefs.getString("host", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ip.setContentDescription("address");
        v.addView(ip, new LinearLayout.LayoutParams(-1, px(48)));
        EditText port = field("SSH port", String.valueOf(prefs.getInt("sshport", 22)), InputType.TYPE_CLASS_NUMBER);
        EditText pw = field("Robot root password: only for 'Set up this phone', never saved", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView msg = text(err, 13, AMBER);

        Runnable save = () -> {
            int p; try { p = Integer.parseInt(port.getText().toString().trim()); } catch (NumberFormatException e) { p = 22; }
            prefs.edit().putString("host", ip.getText().toString().trim()).putInt("sshport", p).apply();
        };
        Button go = button("Connect", 0xFF1F8A7F, () -> {
            save.run();
            if (prefs.getString("host", "").isEmpty()) { msg.setText("Type the robot's address first"); return; }
            ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(), 0);
            connect();
        });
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
        String h = prefs.getString("host", "");
        if (h.isEmpty()) { msg.setText("Type the robot's address first"); return; }
        msg.setText(busy);
        ((InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(), 0);
        RobotShell s = new RobotShell(getFilesDir(), prefs, h, prefs.getInt("sshport", 22));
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
        host = prefs.getString("host", "");
        activeFile = "";
        lastMsg = lastState = lastFault = lastMap = ""; wasAlive = false; noteText = ""; starting = false;
        log("connecting to " + host);
        link = new PolicyLink(host, this::onStatus);
        ssh = new RobotShell(getFilesDir(), prefs, host, prefs.getInt("sshport", 22));
        driveScreen();
        if (ssh.installed()) {
            feed = new MapFeed(ssh, this::log);
            map.feed = feed;
            final RobotShell s = ssh;
            work.post(() -> {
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
        startB = button("Start", 0xFF1F8A7F, this::start);
        standB = button("Stand", 0xFF2C6BA8, this::askStand);
        walkB = button("Walk", 0xFF2C6BA8, () -> { log("Walk"); sendLimits(); link.cmd("walk"); });
        sitB = button("Sit", 0xFF2C6BA8, () -> { log("Sit"); handsOff(); link.cmd("sit"); });
        cutB = button("Cut motors (hold)", 0xFF7A2E2E, () -> say("Cutting the motors DROPS a standing robot. Hold the button to do it"));
        cutB.setTextSize(12);
        cutB.setOnLongClickListener(v -> { cut(); return true; });
        camB = button("Camera", 0xFF33485A, () -> { camMode = (camMode + 1) % 3; layoutCam(); });
        scanB = button("Policy view", 0xFF33485A, () -> { map.showScan = !map.showScan; scanB.setAlpha(map.showScan ? 1 : .5f); });
        Button logB = button("Log", 0xFF33485A, this::toggleLog), clr = button("Clear map", 0xFF33485A, () -> { if (feed != null) feed.clear(); }), bye = button("Leave", 0xFF33485A, this::leave);
        for (Button b : new Button[]{camB, scanB, logB, clr, bye}) b.setTextSize(12);
        LinearLayout[] R = {row(startB, standB), row(walkB, sitB), row(cutB), row(camB, scanB), row(logB, clr, bye)};
        for (int i = 0; i < R.length; i++) { LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, px(i < 2 ? 44 : 34)); p.topMargin = px(7); side.addView(R[i], p); for (int j = 0; j < R[i].getChildCount(); j++) R[i].getChildAt(j).getLayoutParams().height = -1; }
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
