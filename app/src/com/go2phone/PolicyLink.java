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

    PolicyLink(String host, Listener l) {
        this.host = host;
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

    void limits(double vx, double vy, double wz) {
        queue.add(String.format(Locale.US, "{\"cmd\":\"limits\",\"vx\":%.3f,\"vy\":%.3f,\"wz\":%.3f}", vx, vy, wz));
    }

    void drive(double vx, double vy, double wz) {
        if (stopping) return;
        tDrive = SystemClock.elapsedRealtime();
        drive = String.format(Locale.US, "{\"cmd\":\"drive\",\"vx\":%.3f,\"vy\":%.3f,\"wz\":%.3f}", vx, vy, wz);
    }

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
        byte[] b = m.getBytes(StandardCharsets.UTF_8);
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
                JSONObject m = new JSONObject(new String(buf, 0, p.getLength(), StandardCharsets.UTF_8));
                if (m.optString("type").equals("status")) {
                    status = m;
                    tStatus = SystemClock.elapsedRealtime();
                    listener.onStatus(m);
                }
            } catch (Exception e) {
                if (closed) return;
                SystemClock.sleep(20);
            }
        }
    }
}
