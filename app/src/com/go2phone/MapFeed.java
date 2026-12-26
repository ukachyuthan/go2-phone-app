package com.go2phone;

import android.os.SystemClock;
import com.jcraft.jsch.ChannelExec;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Iterator;

/**
 * Our own LiDAR map and pose, live. Two read-only streams over SSH, no change on the robot needed:
 *   1. go2_lidar_sidecar.py --stream (the same command as deploy/go2_live_map.py): every LiDAR cloud with OUR leg + IMU
 *      position estimate and the joint angles. Listen-only: in this mode it publishes nothing.
 *   2. the shared memory the walking policy reads (go2_gym/height_link.py): the exact 17 x 11 heights it is being fed. Asked
 *      for 8x a second, so the question-and-answer time is also the link latency.
 */
final class MapFeed {
    static final float VOX = 0.05f, CEILING = 1.7f;
    private static final long KEEP_MS = 90000;  // older points are dropped: position drift would smear them
    private static final int MAX_CELLS = 60000;
    private static final double HX = 0.1934, HY = 0.0465, LH = 0.0955, LT = 0.213, LC = 0.213, RF = 0.022;
    private static final double[] SX = {1, 1, -1, -1}, SY = {-1, 1, -1, 1};  // SDK leg order FR FL RR RL
    static final int SCAN_N = 187;

    static final class Cell { float x, y, z; int n, seen; long t; int batch; }
    /** Everything the viewer needs, replaced as a whole. */
    static final class Frame {
        float[] pos = new float[3], rot = new float[9]; float[][] legs = new float[4][9]; boolean lying; float floor, height; long t;
    }
    interface Log { void log(String s); }

    private final RobotShell ssh;
    private final Log log;
    private final HashMap<Long, Cell> cells = new HashMap<>();
    private volatile boolean closed, wantCloud = true;
    private volatile ChannelExec cloudCh, scanCh;
    volatile Frame frame;
    volatile float[] trail = new float[0];
    volatile float[] scan;       // the policy's 187 heights as it gets them, null = none
    volatile float scanKnown;
    volatile double cloudAge = Double.NaN, writeAge = Double.NaN;  // s, measured on the robot
    volatile long tScan;
    volatile float rttMs = Float.NaN;
    volatile float hz;
    volatile String state = "off", scanState = "off";
    private int batch, frames;
    private double dz, floor;
    private Boolean wasLying;
    private long tHz;
    private int nHz;

    MapFeed(RobotShell ssh, Log log) {
        this.ssh = ssh; this.log = log;
        new Thread(this::cloudLoop, "map-cloud").start();
        new Thread(this::scanLoop, "map-scan").start();
    }

    void close() { closed = true; cut(cloudCh); cut(scanCh); }
    void show(boolean on) { wantCloud = on; if (!on) cut(cloudCh); }
    private static void cut(ChannelExec c) { if (c != null) try { c.disconnect(); } catch (Exception ignored) { } }

    // ------------------------------------------------------------------------------------------------ clouds + pose
    private void cloudLoop() {
        while (!closed) {
            if (!wantCloud) { state = "off"; SystemClock.sleep(200); continue; }
            String why = "ended";
            try {
                state = "starting";
                ChannelExec c = ssh.start("cd /opt/go2-policy && exec nice -n 5 python3 go2_lidar_sidecar.py --stream --seconds 7200 2>/dev/null");
                InputStream raw = c.getInputStream();
                cloudCh = c;
                c.connect(6000);
                DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(raw, 1 << 16));
                byte[] head = new byte[4 + 4 + 8 + 24 * 4 + 1];
                while (!closed && wantCloud) {
                    // resync on the magic: 'GO2L'
                    int m = 0;
                    byte[] magic = {'G', 'O', '2', 'L'};
                    while (m < 4) { byte b = in.readByte(); m = b == magic[m] ? m + 1 : b == 'G' ? 1 : 0; }
                    in.readFully(head, 4, head.length - 4);
                    ByteBuffer h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
                    int n = h.getInt(4);
                    if (n < 0 || n > 200000) throw new Exception("bad frame");
                    byte[] pts = new byte[n * 6];
                    in.readFully(pts);
                    add(h, ByteBuffer.wrap(pts).order(ByteOrder.LITTLE_ENDIAN), n);
                    state = "live";
                }
            } catch (java.io.EOFException e) {
                why = "stream ended" + (cloudCh != null && cloudCh.getExitStatus() > 0 ? " (exit " + cloudCh.getExitStatus() + ")" : "");
            } catch (Exception e) {
                why = String.valueOf(e.getMessage());
            } finally { cut(cloudCh); }
            if (closed || !wantCloud) continue;
            if (!state.startsWith("lost")) log.log("map stream: " + why);
            state = "lost: " + why;
            hz = 0;
            SystemClock.sleep(2000);
        }
    }

    private void add(ByteBuffer h, ByteBuffer p, int n) {
        double[] pos = new double[3], R = new double[9], q = new double[12];
        int o = 16;
        for (int i = 0; i < 3; i++, o += 4) pos[i] = h.getFloat(o);
        for (int i = 0; i < 9; i++, o += 4) R[i] = h.getFloat(o);
        for (int i = 0; i < 12; i++, o += 4) q[i] = h.getFloat(o);
        boolean lying = h.get(o) != 0;
        double[][] L = legs(q);
        double low = 1e9;
        for (double[] l : L) low = Math.min(low, R[6] * l[6] + R[7] * l[7] + R[8] * l[8]);
        double stand = RF - low, f = pos[2] - stand;  // body height above the lowest foot; floor in the odometry frame
        if (wasLying != null && wasLying != lying && Math.abs(f + dz - floor) > 0.04) dz = floor - f;  // the older robot-side code restarts its height here
        if (wasLying == null) floor = f + dz;
        wasLying = lying;
        if (!lying) floor += 0.05 * (f + dz - floor);
        pos[2] += dz;

        Frame fr = new Frame();
        for (int i = 0; i < 3; i++) fr.pos[i] = (float) pos[i];
        for (int i = 0; i < 9; i++) fr.rot[i] = (float) R[i];
        for (int l = 0; l < 4; l++) for (int k = 0; k < 9; k++) fr.legs[l][k] = (float) L[l][k];
        fr.lying = lying; fr.floor = (float) floor; fr.height = (float) stand; fr.t = SystemClock.elapsedRealtime();
        frame = fr;
        float[] T = trail;
        int e = T.length;
        if (e == 0 || Math.hypot(pos[0] - T[e - 3], pos[1] - T[e - 2]) > 0.04) {
            int keep = Math.min(e, 3 * 1500);
            float[] U = new float[keep + 3];
            System.arraycopy(T, e - keep, U, 0, keep);
            U[keep] = fr.pos[0]; U[keep + 1] = fr.pos[1]; U[keep + 2] = fr.floor + 0.02f;
            trail = U;
        }

        long now = fr.t;
        if (now - tHz > 1000) { hz = nHz * 1000f / (now - tHz); nHz = 0; tHz = now; }
        nHz++;
        synchronized (cells) {
            batch++;
            for (int i = 0; i < n; i++) {
                double x = p.getShort(i * 6) * 1e-3, y = p.getShort(i * 6 + 2) * 1e-3, z = p.getShort(i * 6 + 4) * 1e-3;
                if (x * x + y * y + z * z > 81 || z < -0.6 && !(x * x + y * y > 0.25) || z < -1.2) continue;
                if (Math.abs(x) < .38 && Math.abs(y) < .18 && Math.abs(z) < .12 || onLeg(L, x, y, z)) continue;
                double wx = R[0] * x + R[1] * y + R[2] * z + pos[0], wy = R[3] * x + R[4] * y + R[5] * z + pos[1], wz = R[6] * x + R[7] * y + R[8] * z + pos[2];
                if (wz - floor > CEILING) continue;
                long key = ((long) Math.floor(wx / VOX) & 0x1FFFFF) << 42 | ((long) Math.floor(wy / VOX) & 0x1FFFFF) << 21 | (long) Math.floor(wz / VOX) & 0x1FFFFF;
                Cell c = cells.get(key);
                if (c == null) {
                    if (cells.size() >= MAX_CELLS) continue;
                    cells.put(key, c = new Cell());
                }
                float a = 1f / Math.min(++c.n, 40);  // running mean, still able to follow a change
                c.x += a * (wx - c.x); c.y += a * (wy - c.y); c.z += a * (wz - c.z);
                if (c.batch != batch) { c.batch = batch; c.seen++; }
                c.t = now;
            }
            if (++frames % 15 == 0)
                for (Iterator<Cell> it = cells.values().iterator(); it.hasNext(); ) {
                    Cell c = it.next();
                    if (now - c.t > KEEP_MS || c.seen < 2 && now - c.t > 3000) it.remove();  // single returns = noise
                }
        }
    }

    /** Hip side, knee, foot of every leg in the base frame (deploy/go2_live_map.py leg_points). */
    private static double[][] legs(double[] q) {
        double[][] r = new double[4][];
        for (int i = 0; i < 4; i++) {
            double a = q[3 * i], b = q[3 * i + 1], bc = b + q[3 * i + 2], ca = Math.cos(a), sa = Math.sin(a), y = SY[i] * LH;
            double kx = -LT * Math.sin(b), kh = -LT * Math.cos(b), fx = kx - LC * Math.sin(bc), fh = kh - LC * Math.cos(bc);
            double X = SX[i] * HX, Y = SY[i] * HY;
            r[i] = new double[]{X, Y + y * ca, y * sa, X + kx, Y + y * ca - kh * sa, y * sa + kh * ca, X + fx, Y + y * ca - fh * sa, y * sa + fh * ca};
        }
        return r;
    }

    private static boolean onLeg(double[][] L, double x, double y, double z) {
        if (x * x + y * y + z * z > 0.5) return false;
        for (double[] l : L)
            for (int s = 0; s < 6; s += 3) {
                double dx = l[s + 3] - l[s], dy = l[s + 4] - l[s + 1], dz = l[s + 5] - l[s + 2], px = x - l[s], py = y - l[s + 1], pz = z - l[s + 2];
                double u = Math.max(0, Math.min(1, (px * dx + py * dy + pz * dz) / (dx * dx + dy * dy + dz * dz)));
                px -= u * dx; py -= u * dy; pz -= u * dz;
                if (px * px + py * py + pz * pz < 0.0064) return true;
            }
        return false;
    }

    /** Copies x, y, z, height above floor into out; returns the number of points. */
    int points(float[] out) {
        Frame f = frame;
        float fl = f == null ? 0 : f.floor;
        int k = 0;
        synchronized (cells) {
            for (Cell c : cells.values()) {
                if (c.seen < 2) continue;
                if (k + 4 > out.length) break;
                out[k++] = c.x; out[k++] = c.y; out[k++] = c.z; out[k++] = c.z - fl;
            }
        }
        return k / 4;
    }

    void clear() { synchronized (cells) { cells.clear(); } trail = new float[0]; }

    // ------------------------------------------------------------------------------ what the policy is being fed + latency
    // one line in = one answer out: 'GO2H', time.monotonic(), the 784-byte record (zeros = no map). Ends when the link does.
    static final String SCAN_READER = "exec nice -n 5 python3 -u -c 'import sys,time,struct\n"
            + "for l in iter(sys.stdin.buffer.readline,b\"\"):\n"
            + "  try: d=open(\"/dev/shm/go2-height-scan\",\"rb\").read(784).ljust(784,b\"\\0\")\n"
            + "  except OSError: d=bytes(784)\n"
            + "  sys.stdout.buffer.write(b\"GO2H\"+struct.pack(\"<d\",time.monotonic())+d); sys.stdout.buffer.flush()'";

    private void scanLoop() {
        while (!closed) {
            String why = "ended";
            try {
                ChannelExec c = ssh.start(SCAN_READER);
                InputStream raw = c.getInputStream();
                OutputStream ask = c.getOutputStream();
                scanCh = c;
                c.connect(6000);
                DataInputStream in = new DataInputStream(raw);
                byte[] b = new byte[4 + 8 + 784];
                while (!closed) {
                    long t0 = System.nanoTime();
                    ask.write('\n'); ask.flush();
                    in.readFully(b);
                    long t1 = System.nanoTime();
                    if (b[0] != 'G' || b[3] != 'H') throw new Exception("bad answer");
                    float ms = (t1 - t0) / 1e6f;
                    rttMs = Float.isNaN(rttMs) ? ms : rttMs + 0.3f * (ms - rttMs);
                    ByteBuffer r = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
                    double now = r.getDouble(4), tw = r.getDouble(20), tc = r.getDouble(28);
                    long s0 = r.getLong(12), s1 = r.getLong(12 + 776);
                    if (s0 == 0) { scan = null; cloudAge = writeAge = Double.NaN; }
                    else if (s0 == s1) {
                        float[] s = new float[SCAN_N];
                        for (int i = 0; i < SCAN_N; i++) s[i] = r.getFloat(12 + 28 + 4 * i);
                        scanKnown = r.getFloat(12 + 24);
                        writeAge = now - tw; cloudAge = now - tc;
                        scan = s;
                    }
                    tScan = SystemClock.elapsedRealtime();
                    scanState = "live";
                    SystemClock.sleep(125);
                }
            } catch (Exception e) {
                why = e.getMessage() == null ? "link closed" : e.getMessage();
            } finally { cut(scanCh); }
            if (closed) return;
            if (!scanState.startsWith("lost")) log.log("policy scan / latency link: " + why);
            scanState = "lost: " + why;
            scan = null; rttMs = Float.NaN; cloudAge = writeAge = Double.NaN;
            SystemClock.sleep(2000);
        }
    }
}
