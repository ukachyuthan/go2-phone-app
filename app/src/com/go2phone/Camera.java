package com.go2phone;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Surface;
import android.view.TextureView;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The robot's camera: rtsp://robot:8551/video, H.264 over TCP (Unitree's basic camera service, as in RoboLegion), decoded by
 * the phone's own decoder. Frames go to the screen as soon as they are decoded, no player buffer. Own thread and own socket:
 * if it stalls or crashes, nothing else notices; it retries every 2 s.
 */
final class Camera extends TextureView implements TextureView.SurfaceTextureListener {
    static final int PORT = 8551;
    interface Log { void log(String s); }

    private final String host;
    private final Log log;
    private volatile Surface surface;
    private volatile boolean on, closed;
    private volatile Socket sock;
    private volatile int vw = 1280, vh = 720;
    volatile String state = "off";
    volatile float fps;
    volatile long tFrame;
    volatile int shown;

    Camera(Context c, String host, Log log) {
        super(c);
        this.host = host; this.log = log;
        setSurfaceTextureListener(this);
        Thread t = new Thread(this::loop, "camera");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        t.start();
    }

    void show(boolean v) { on = v; if (!v) drop(); }
    void close() { closed = true; drop(); }
    private void drop() { Socket s = sock; if (s != null) try { s.close(); } catch (IOException ignored) { } }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { surface = new Surface(s); fit(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { fit(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { surface = null; drop(); return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { }

    private void fit() {  // keep the picture's shape
        float w = getWidth(), h = getHeight(), k = Math.min(w / vw, h / vh);
        Matrix m = new Matrix();
        m.setScale(k * vw / w, k * vh / h, w / 2, h / 2);
        setTransform(m);
    }

    private void loop() {
        while (!closed) {
            Surface s = surface;
            if (!on || s == null) { state = "off"; fps = 0; SystemClock.sleep(150); continue; }
            String why = "ended";
            try { session(s); } catch (Throwable e) { why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); } finally { drop(); }
            fps = 0;
            if (!on || closed || surface == null) continue;
            if (!state.startsWith("lost")) log.log("camera: " + why);
            state = "lost: " + why;
            SystemClock.sleep(2000);
        }
    }

    // ---------------------------------------------------------------- a small RTSP client: one H.264 track, RTP inside the TCP link
    private int cseq;
    private String base, sess = "";
    private DataInputStream in;

    private String ask(String verb, String url, String extra) throws IOException {
        String r = verb + " " + url + " RTSP/1.0\r\nCSeq: " + (++cseq) + "\r\nUser-Agent: go2-remote\r\n" + (sess.isEmpty() ? "" : "Session: " + sess + "\r\n") + extra + "\r\n";
        sock.getOutputStream().write(r.getBytes(StandardCharsets.US_ASCII));
        String first = line();
        int len = 0;
        StringBuilder head = new StringBuilder(first).append('\n');
        for (String l; !(l = line()).isEmpty(); ) {
            head.append(l).append('\n');
            String low = l.toLowerCase();
            if (low.startsWith("content-length:")) len = Integer.parseInt(l.substring(15).trim());
            if (low.startsWith("session:")) sess = l.substring(8).trim().split(";")[0];
            if (low.startsWith("content-base:")) base = l.substring(13).trim();
        }
        if (len > 1 << 20) throw new IOException("bad RTSP answer");
        byte[] b = new byte[len];
        in.readFully(b);
        if (!first.contains(" 200")) throw new IOException(verb + ": " + first);
        return head + "\n" + new String(b, StandardCharsets.UTF_8);
    }

    private String line() throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.readUnsignedByte()) != '\n'; ) { if (c != '\r') b.append((char) c); if (b.length() > 4096) throw new IOException("not RTSP"); }
        return b.toString();
    }

    private void session(Surface surf) throws Exception {
        state = "connecting";
        cseq = 0; sess = "";
        String url = "rtsp://" + host + ":" + PORT + "/video";
        base = url;
        Socket k = new Socket();
        sock = k;
        k.setTcpNoDelay(true);
        k.connect(new InetSocketAddress(host, PORT), 4000);
        k.setSoTimeout(3000);  // a stalled stream ends here and is opened again
        in = new DataInputStream(new java.io.BufferedInputStream(k.getInputStream(), 1 << 16));
        ask("OPTIONS", url, "");
        String sdp = ask("DESCRIBE", url, "Accept: application/sdp\r\n");
        int v = sdp.indexOf("m=video");
        if (v < 0) throw new IOException("no video in the stream");
        String part = sdp.substring(v);
        int next = part.indexOf("\nm=", 1);
        if (next > 0) part = part.substring(0, next);
        if (!part.contains("H264")) throw new IOException("not H.264");
        String track = find(part, "a=control:(\\S+)");
        String turl = track == null || track.equals("*") ? base : track.startsWith("rtsp://") ? track : base + (base.endsWith("/") ? "" : "/") + track;
        String sprop = find(part, "sprop-parameter-sets=([^;\\s]+)");
        ask("SETUP", turl, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
        ask("PLAY", base, "Range: npt=0.000-\r\n");
        state = "waiting for a picture";

        MediaFormat f = MediaFormat.createVideoFormat("video/avc", vw, vh);
        if (sprop != null) {
            String[] p = sprop.split(",");
            for (int i = 0; i < Math.min(2, p.length); i++) f.setByteBuffer("csd-" + i, start(Base64.decode(p[i], Base64.DEFAULT)));
        }
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        MediaCodec d = MediaCodec.createDecoderByType("video/avc");
        try {
            d.configure(f, surf, null, 0);
            d.start();
            play(d);
        } finally {
            try { d.stop(); } catch (Exception ignored) { }
            d.release();
        }
    }

    private static ByteBuffer start(byte[] nal) {
        ByteBuffer b = ByteBuffer.allocate(nal.length + 4);
        b.put(new byte[]{0, 0, 0, 1}).put(nal).flip();
        return b;
    }

    private static String find(String s, String re) { Matcher m = Pattern.compile(re).matcher(s); return m.find() ? m.group(1) : null; }

    private byte[] au = new byte[1 << 18];
    private int auLen;
    private boolean key, synced;

    private void put(byte[] b, int off, int n, boolean begin) {
        while (auLen + n + 4 > au.length) au = java.util.Arrays.copyOf(au, au.length * 2);
        if (begin) { au[auLen++] = 0; au[auLen++] = 0; au[auLen++] = 0; au[auLen++] = 1; }
        System.arraycopy(b, off, au, auLen, n);
        auLen += n;
    }

    private void play(MediaCodec d) throws Exception {
        byte[] p = new byte[65536];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        auLen = 0; key = false; synced = false;
        long tFps = SystemClock.elapsedRealtime(), tAlive = tFps, pts = 0;
        int n = 0, lastSeq = -1;
        long ts = -1;
        while (on && !closed) {
            long now = SystemClock.elapsedRealtime();
            if (now - tAlive > 15000) {  // keep the session; its answer is skipped below
                tAlive = now;
                sock.getOutputStream().write(("GET_PARAMETER " + base + " RTSP/1.0\r\nCSeq: " + (++cseq) + "\r\nSession: " + sess + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            }
            int c = in.readUnsignedByte();
            if (c != '$') continue;  // an RTSP answer between packets
            int ch = in.readUnsignedByte(), len = in.readUnsignedShort();
            in.readFully(p, 0, len);
            if (ch != 0 || len < 13 || (p[0] & 0xC0) != 0x80) continue;
            int seq = (p[2] & 255) << 8 | p[3] & 255, off = 12 + 4 * (p[0] & 15);
            boolean marker = (p[1] & 0x80) != 0;
            long t = (p[4] & 255L) << 24 | (p[5] & 255) << 16 | (p[6] & 255) << 8 | p[7] & 255;
            if ((p[0] & 0x10) != 0) off += 4 + 4 * ((p[off + 2] & 255) << 8 | p[off + 3] & 255);
            int end = (p[0] & 0x20) != 0 ? len - (p[len - 1] & 255) : len;
            if (off >= end) continue;
            if (lastSeq >= 0 && seq != (lastSeq + 1 & 0xFFFF)) { synced = false; auLen = 0; }  // the robot skipped data: wait for a whole picture
            lastSeq = seq;
            if (ts >= 0 && t != ts && auLen > 0) feed(d, pts);  // sender without marker bits
            if (ts >= 0) pts += Math.max(1, (t - ts & 0xFFFFFFFFL) * 1000000 / 90000);
            ts = t;
            int type = p[off] & 31;
            if (type == 24) {
                for (int o = off + 1; o + 2 < end; ) { int l = (p[o] & 255) << 8 | p[o + 1] & 255; if (l == 0 || o + 2 + l > end) break; nal(p[o + 2] & 31); put(p, o + 2, l, true); o += 2 + l; }
            } else if (type == 28) {
                int fu = p[off + 1];
                boolean begin = (fu & 0x80) != 0;
                if (begin) { nal(fu & 31); p[off + 1] = (byte) (p[off] & 0xE0 | fu & 31); put(p, off + 1, end - off - 1, true); }
                else if (auLen > 0) put(p, off + 2, end - off - 2, false);
            } else if (type > 0 && type < 24) { nal(type); put(p, off, end - off, true); }
            if (marker && auLen > 0) feed(d, pts);
            for (int o; (o = d.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat m = d.getOutputFormat();
                    vw = m.getInteger("width"); vh = m.getInteger("height");
                    if (m.containsKey("crop-right")) { vw = m.getInteger("crop-right") - m.getInteger("crop-left") + 1; vh = m.getInteger("crop-bottom") - m.getInteger("crop-top") + 1; }
                    post(this::fit);
                    log.log("camera: " + vw + "x" + vh);
                } else if (o >= 0) {
                    d.releaseOutputBuffer(o, true);  // straight to the screen
                    n++; shown++; tFrame = SystemClock.elapsedRealtime(); state = "live";
                }
            }
            if (now - tFps > 1000) { fps = n * 1000f / (now - tFps); n = 0; tFps = now; }
        }
    }

    private void nal(int type) { if (type == 5) key = true; }

    /** One whole picture into the decoder. After a gap everything up to the next key picture is thrown away (no smearing). */
    private void feed(MediaCodec d, long pts) {
        if (key) synced = true;
        if (synced) {
            int i = d.dequeueInputBuffer(20000);
            if (i >= 0) {
                ByteBuffer b = d.getInputBuffer(i);
                if (b != null && b.capacity() >= auLen) { b.clear(); b.put(au, 0, auLen); d.queueInputBuffer(i, 0, auLen, pts, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0); }
                else d.queueInputBuffer(i, 0, 0, pts, 0);
            } else synced = false;  // decoder is behind: skip ahead to the next key picture instead of adding delay
        }
        auLen = 0; key = false;
    }
}
