package com.go2phone;

import android.os.SystemClock;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * UDP :9100 link to our go2-policy service (deploy/robot/go2_policy_service.py). It is the only way this app moves the robot.
 * It has its own threads and socket: camera, map and SSH trouble cannot hold it up.
 *
 * Drive commands are never queued: only the newest is kept, and it is thrown away if it is older than 120 ms when the
 * network thread gets to it. No drive packet for 0.3 s = the service stops the robot by itself.
 */
final class PolicyLink {
    static final int PORT = 9100;
    private static final long DRIVE_MAX_AGE_MS = 120;

    interface Listener { void onStatus(JSONObject s); }
    /** The robot's short list of policies (answer to "policies"), null until it answered. */
    volatile JSONObject policies;

    // ---- travel mode: every packet both ways is signed with the robot's pairing key (Pairing in go2_policy_service.py)
    private final boolean travel;
    private volatile byte[] key;
    private volatile byte[] nonce;  // drawn by the service at every start
    private final byte[] sid = new byte[8];
    private long nOut, nIn;
    /** Home mode, but the robot only listens to a signed link. */
    volatile boolean lockedOut;

    void key(byte[] k) { key = k; }
    boolean keyed() { return key != null; }

    private static byte[] mac(byte[] key, char way, byte[] nonce, byte[] d, int len) throws Exception {
        javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256");
        m.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
        m.update((byte) way); m.update(nonce); m.update(d, 4, 16); m.update(d, 36, len - 36);
        return java.util.Arrays.copyOf(m.doFinal(), 16);
    }

    /** The bytes to send, or null: in travel mode only hello and sit may go out unsigned. */
    private byte[] seal(byte[] b) throws Exception {
        if (!travel) return b;
        byte[] k = key, n = nonce;
        if (k == null || n == null) { String s = new String(b, StandardCharsets.UTF_8); return s.contains("\"hello\"") || s.contains("\"sit\"") ? b : null; }
        byte[] d = new byte[36 + b.length];
        java.nio.ByteBuffer.wrap(d).put(new byte[]{'G', '2', 'S', '1'}).put(sid).putLong(++nOut);
        System.arraycopy(b, 0, d, 36, b.length);
        System.arraycopy(mac(k, 'p', n, d, d.length), 0, d, 20, 16);
        return d;
    }

    /** The JSON of a received packet, or null if it must not be believed. */
    private JSONObject open(byte[] d, int len) throws Exception {
        if (len >= 36 && d[0] == 'G' && d[1] == '2' && d[2] == 'S' && d[3] == '1') {
            byte[] k = key, n = nonce;
            long c = java.nio.ByteBuffer.wrap(d, 12, 8).getLong();
            if (!travel || k == null || n == null || c <= nIn) return null;
            if (!java.security.MessageDigest.isEqual(mac(k, 'r', n, d, len), java.util.Arrays.copyOfRange(d, 20, 36))) return null;
            nIn = c;
            return new JSONObject(new String(d, 36, len - 36, StandardCharsets.UTF_8));
        }
        JSONObject m = new JSONObject(new String(d, 0, len, StandardCharsets.UTF_8));
        if (m.optString("type").equals("locked")) {
            if (!travel) { lockedOut = true; return null; }
            String h = m.optString("nonce");
            if (!h.matches("[0-9a-f]{32}")) return null;
            byte[] n = hex(h);
            if (!java.util.Arrays.equals(n, nonce)) { nIn = 0; nonce = n; }
            return null;
        }
        if (travel) return null;
        lockedOut = false;
        return m;
    }

    static byte[] hex(String h) {
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private final String host;
    private final Listener listener;
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private volatile DatagramSocket sock;
    private volatile boolean closed;
    private volatile JSONObject status = new JSONObject();
    private volatile long tStatus = -100000;
    private volatile String drive;
    private volatile long tDrive;
    private volatile boolean stopping;
    private long tStop, tStopSent;
    private boolean fellBack;
    volatile String error = "";

    PolicyLink(String host, boolean travel, Listener l) {
        this.host = host;
        this.travel = travel;
        new java.security.SecureRandom().nextBytes(sid);
        listener = l;
        Thread tx = new Thread(this::txLoop, "policy-tx");
        tx.setPriority(Thread.MAX_PRIORITY);
        tx.start();
        new Thread(this::rxLoop, "policy-rx").start();
    }

    JSONObject status() { return status; }
    long age() { return SystemClock.elapsedRealtime() - tStatus; }
    boolean alive() { return age() < 1500; }
    /** The link is fresh enough to drive on. */
    boolean fresh() { return age() < 600; }
    String owner() { return status.optString("owner", ""); }
    String mode() { return status.isNull("mode") ? "" : status.optString("mode", ""); }
    boolean ours() { return alive() && owner().equals("ours"); }
    /** Last thing we heard was that our policy holds the robot, even if the link is gone now. */
    boolean lastOurs() { return owner().equals("ours") || owner().equals("busy"); }
    boolean stopping() { return stopping; }

    void cmd(String c) { queue.add("{\"cmd\":\"" + c + "\"}"); }

    /** Asks for another policy. The robot decides: only lying down with relaxed motors, only from its list. */
    void usePolicy(String file) { queue.add("{\"cmd\":\"use_policy\",\"file\":" + JSONObject.quote(file) + "}"); }

    void limits(double vx, double vy, double wz) {
        queue.add(String.format(Locale.US, "{\"cmd\":\"limits\",\"vx\":%.3f,\"vy\":%.3f,\"wz\":%.3f}", vx, vy, wz));
    }

    void drive(double vx, double vy, double wz) {
        if (stopping) return;
        tDrive = SystemClock.elapsedRealtime();
        drive = String.format(Locale.US, "{\"cmd\":\"drive\",\"vx\":%.3f,\"vy\":%.3f,\"wz\":%.3f}", vx, vy, wz);
    }

    /** Low body and held moves: like drive, only the newest is kept and an old one is thrown away. n = the clock at the press, so repeats start nothing twice. */
    private volatile String low, held;
    private volatile long tLow, tHeld;
    void low(boolean down, long n) { tLow = SystemClock.elapsedRealtime(); low = "{\"cmd\":\"low\",\"depth\":" + (down ? 1 : 0) + ",\"n\":" + n + "}"; }
    /** what = "\"look\",\"option\":10" and so on, or "null" = end. */
    void held(String what, long n) { tHeld = SystemClock.elapsedRealtime(); held = "{\"cmd\":\"ask\",\"what\":" + what + ",\"n\":" + n + "}"; }

    /** Finger off, or the screen is gone: one explicit zero, then silence. */
    void driveZero() {
        drive = null;
        queue.add("{\"cmd\":\"drive\",\"vx\":0,\"vy\":0,\"wz\":0}");
    }

    /**
     * STOP = the service's "sit" (stop walking, sit down under control), repeated every 100 ms until the robot reports it.
     * Not "estop": there a second packet arriving a moment later means "cut the motors now", so repeating it over a lossy
     * WiFi link could drop a robot that is still standing. "sit" is safe to repeat.
     */
    void stop() {
        synchronized (this) {
            tStop = SystemClock.elapsedRealtime();
            tStopSent = 0;
            fellBack = false;
            stopping = true;
        }
        queue.clear();
        driveZero();
    }

    private void stopTick(long now) {
        synchronized (this) {
            if (!stopping) return;
            if (tStatus > tStop + 150) {
                String m = mode();
                boolean ours = owner().equals("ours"), up = m.equals("WALK") || m.equals("STAND_UP");
                if (ours ? !up : !owner().equals("busy")) { stopping = false; return; }
                if (status.optString("msg", "").startsWith("Sit refused")) {  // no recorded sit on board: E-STOP is all there is
                    if (!fellBack) { fellBack = true; queue.add("{\"cmd\":\"estop\"}"); }
                    return;
                }
            }
            if (now - tStopSent >= 100) { tStopSent = now; queue.add("{\"cmd\":\"sit\"}"); }
        }
    }

    void close() { closed = true; DatagramSocket s = sock; if (s != null) s.close(); }

    private void txLoop() {
        InetAddress addr = null;
        long tHello = 0, tSock = 0;
        while (!closed) {
            try {
                long now = SystemClock.elapsedRealtime();
                if (addr == null || age() > 3000 && now - tSock > 3000) {  // a socket does not survive a WiFi reconnect: open a new one
                    addr = InetAddress.getByName(host);
                    DatagramSocket old = sock;
                    sock = new DatagramSocket();
                    if (old != null) old.close();
                    tSock = now;
                    if (closed) { sock.close(); return; }
                }
                if (now - tHello > 1000) { tHello = now; send(addr, "{\"cmd\":\"hello\"}"); }
                stopTick(now);
                String m = queue.poll(10, TimeUnit.MILLISECONDS);
                if (m != null) send(addr, m);
                String d = drive;
                if (d != null) {
                    drive = null;
                    if (!stopping && SystemClock.elapsedRealtime() - tDrive < DRIVE_MAX_AGE_MS) send(addr, d);
                }
                String lo = low, he = held;
                if (lo != null) { low = null; if (!stopping && SystemClock.elapsedRealtime() - tLow < DRIVE_MAX_AGE_MS) send(addr, lo); }
                if (he != null) { held = null; if (!stopping && SystemClock.elapsedRealtime() - tHeld < DRIVE_MAX_AGE_MS) send(addr, he); }
                error = "";
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                if (closed) return;
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                addr = null;
                queue.clear();  // no late Walk when WiFi comes back; a STOP keeps repeating by itself (stopTick)
                SystemClock.sleep(50);
            }
        }
    }

    private void send(InetAddress a, String m) throws Exception {
        byte[] b = seal(m.getBytes(StandardCharsets.UTF_8));
        if (b == null) return;
        sock.send(new DatagramPacket(b, b.length, a, PORT));
    }

    private void rxLoop() {
        byte[] buf = new byte[8192];
        while (!closed) {
            DatagramSocket s = sock;
            if (s == null) { SystemClock.sleep(20); continue; }
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                JSONObject m = open(buf, p.getLength());
                if (m == null) continue;
                if (m.optString("type").equals("status")) {
                    status = m;
                    tStatus = SystemClock.elapsedRealtime();
                    listener.onStatus(m);
                } else if (m.optString("type").equals("policies")) policies = m;
            } catch (Exception e) {
                if (closed) return;
                SystemClock.sleep(20);
            }
        }
    }
}
