package com.go2phone;

import android.content.Context;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.Matrix;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** 3D view of our map with the robot in it. Drag = turn, pinch = zoom, the camera follows the robot. */
final class MapView extends GLSurfaceView implements GLSurfaceView.Renderer {
    volatile MapFeed feed;
    volatile boolean showScan = true;
    private volatile float yaw = 0, pitch = 38, dist = 3.2f;  // yaw relative to behind the robot
    private float lx, ly, camYaw = Float.NaN;
    private final float[] at = {0, 0, 0};
    private boolean started;
    private int prog, aPos, aCol, uMvp, uSize, w = 1, h = 1;
    private final float[] raw = new float[4 * 60000], P = new float[16], V = new float[16], M = new float[16];
    private final FloatBuffer cloud = buf(7 * 60000), line = buf(7 * 8000);
    private int nCloud;
    private long tCloud;
    private final ScaleGestureDetector zoom;

    MapView(Context c) {
        super(c);
        setEGLContextClientVersion(2);
        setPreserveEGLContextOnPause(true);
        setRenderer(this);
        zoom = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) { dist = Math.max(1f, Math.min(15f, dist / d.getScaleFactor())); return true; }
        });
    }

    private static FloatBuffer buf(int n) { return ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); }

    @Override public boolean onTouchEvent(MotionEvent e) {
        zoom.onTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE && e.getPointerCount() == 1 && !zoom.isInProgress()) {
            yaw -= (e.getX() - lx) * 0.3f;
            pitch = Math.max(5, Math.min(89, pitch + (e.getY() - ly) * 0.25f));
        }
        lx = e.getX(); ly = e.getY();
        return true;
    }

    @Override public void onSurfaceCreated(GL10 g, EGLConfig c) {
        prog = GLES20.glCreateProgram();
        shader(GLES20.GL_VERTEX_SHADER, "uniform mat4 m;uniform float s;attribute vec3 p;attribute vec4 c;varying vec4 v;"
                + "void main(){gl_Position=m*vec4(p,1.);gl_PointSize=clamp(s/gl_Position.w,2.,60.);v=c;}");
        shader(GLES20.GL_FRAGMENT_SHADER, "precision mediump float;varying vec4 v;void main(){gl_FragColor=v;}");
        GLES20.glLinkProgram(prog);
        aPos = GLES20.glGetAttribLocation(prog, "p"); aCol = GLES20.glGetAttribLocation(prog, "c");
        uMvp = GLES20.glGetUniformLocation(prog, "m"); uSize = GLES20.glGetUniformLocation(prog, "s");
    }

    private void shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src); GLES20.glCompileShader(s); GLES20.glAttachShader(prog, s);
    }

    @Override public void onSurfaceChanged(GL10 g, int w, int h) { this.w = w; this.h = h; GLES20.glViewport(0, 0, w, h); }

    @Override public void onDrawFrame(GL10 g) {
        GLES20.glClearColor(.063f, .082f, .102f, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        MapFeed f = feed;
        MapFeed.Frame r = f == null ? null : f.frame;
        if (r == null) { nCloud = 0; started = false; return; }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - tCloud > 150) { tCloud = now; fillCloud(f); }

        float head = (float) Math.atan2(r.rot[3], r.rot[0]);
        if (Float.isNaN(camYaw)) camYaw = head;
        camYaw += 0.06f * Math.IEEEremainder(head - camYaw, 2 * Math.PI);
        for (int i = 0; i < 3; i++) { float t = i < 2 ? r.pos[i] : r.floor + 0.15f; at[i] = started ? at[i] + 0.2f * (t - at[i]) : t; }
        started = true;
        double a = camYaw + Math.toRadians(yaw), e = Math.toRadians(pitch);
        // looking a little ahead of the robot
        float cx = at[0] + 0.35f * (float) Math.cos(head), cy = at[1] + 0.35f * (float) Math.sin(head);
        Matrix.setLookAtM(V, 0, cx - dist * (float) (Math.cos(e) * Math.cos(a)), cy - dist * (float) (Math.cos(e) * Math.sin(a)),
                at[2] + dist * (float) Math.sin(e), cx, cy, at[2], 0, 0, 1);
        Matrix.perspectiveM(P, 0, 50, (float) w / h, 0.05f, 40);
        Matrix.multiplyMM(M, 0, P, 0, V, 0);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glUseProgram(prog);
        GLES20.glUniformMatrix4fv(uMvp, 1, false, M, 0);
        GLES20.glUniform1f(uSize, MapFeed.VOX * 0.95f * h * P[5] / 2);
        draw(cloud, nCloud, GLES20.GL_POINTS);

        // what the policy is being fed: squares at the heights it sees
        float[] s = f.scan;
        if (showScan && s != null && now - f.tScan < 700) {
            line.clear();
            boolean stale = !(f.cloudAge < 0.4 && f.writeAge < 0.15);  // limits of go2_gym/height_link.py
            float c = (float) Math.cos(head), n = (float) Math.sin(head);
            for (int i = 0; i < s.length; i++) {
                float x = -0.8f + 0.1f * (i % 17), y = -0.5f + 0.1f * (i / 17);
                v(line, r.pos[0] + c * x - n * y, r.pos[1] + n * x + c * y, r.pos[2] - 0.5f - s[i] + 0.015f, stale ? 1 : .35f, stale ? .3f : 1, stale ? .3f : .85f);
            }
            GLES20.glUniform1f(uSize, 0.028f * h * P[5] / 2);
            draw(line, s.length, GLES20.GL_POINTS);
        }

        line.clear();  // points and triangles only: many phones draw every line 1 pixel thin
        float[] t = f.trail;
        int k = 0;
        for (int i = Math.max(0, t.length - 3 * 1500); i < t.length; i += 3, k++) v(line, t[i], t[i + 1], t[i + 2], .95f, .75f, .2f);
        GLES20.glUniform1f(uSize, 0.03f * h * P[5] / 2);
        draw(line, k, GLES20.GL_POINTS);

        boolean old = now - r.t > 1000;  // pose no longer live: robot drawn grey
        float g1 = old ? .45f : .95f;
        line.clear();
        k = box(r, -.19f, .19f, .07f, -.05f, .06f, g1, g1, g1) + box(r, .19f, .32f, .05f, -.03f, .07f, old ? .4f : .95f, old ? .4f : .45f, old ? .4f : .25f);  // body, head
        draw(line, k, GLES20.GL_TRIANGLES);
        line.clear();
        k = 0;
        for (float[] l : r.legs) for (int j = 0; j < 6; j += 3) for (int i = 0; i <= 14; i++, k++) {
            float u = i / 14f;
            float[] q = body(r, l[j] + u * (l[j + 3] - l[j]), l[j + 1] + u * (l[j + 4] - l[j + 1]), l[j + 2] + u * (l[j + 5] - l[j + 2]));
            v(line, q[0], q[1], q[2], g1, g1, g1);
        }
        GLES20.glUniform1f(uSize, 0.035f * h * P[5] / 2);
        draw(line, k, GLES20.GL_POINTS);
    }

    private static final int[] SIDES = {0, 1, 3, 2, 4, 5, 7, 6, 0, 1, 5, 4, 2, 3, 7, 6, 0, 2, 6, 4, 1, 3, 7, 5};  // corner bits: 1 = front, 2 = left, 4 = top
    private static final float[] SHADE = {.4f, 1, .7f, .7f, .55f, .85f};

    private int box(MapFeed.Frame r, float x0, float x1, float y, float z0, float z1, float cr, float cg, float cb) {
        for (int s = 0; s < 6; s++) for (int i : new int[]{0, 1, 2, 0, 2, 3}) {
            int c = SIDES[4 * s + i];
            float[] q = body(r, (c & 1) == 0 ? x0 : x1, (c & 2) == 0 ? -y : y, (c & 4) == 0 ? z0 : z1);
            v(line, q[0], q[1], q[2], cr * SHADE[s], cg * SHADE[s], cb * SHADE[s]);
        }
        return 36;
    }

    private static float[] body(MapFeed.Frame r, float x, float y, float z) {
        float[] m = r.rot;
        return new float[]{r.pos[0] + m[0] * x + m[1] * y + m[2] * z, r.pos[1] + m[3] * x + m[4] * y + m[5] * z, r.pos[2] + m[6] * x + m[7] * y + m[8] * z};
    }

    private static void v(FloatBuffer b, float x, float y, float z, float r, float g, float bl) {
        b.put(x).put(y).put(z).put(r).put(g).put(bl).put(1);
    }

    private void fillCloud(MapFeed f) {
        nCloud = f.points(raw);
        cloud.clear();
        for (int i = 0; i < nCloud; i++) {
            float z = raw[4 * i + 3], r, g, b;  // floor grey, holes purple, then blue -> green -> yellow -> red at 1.5 m
            if (z < -0.06f) { r = .75f; g = .25f; b = .9f; }
            else if (z < 0.04f) { r = .34f; g = .37f; b = .42f; }
            else { float u = Math.min(1, z / 1.2f); r = mix(u, .15f, .1f, 1, .95f); g = mix(u, .5f, .85f, .85f, .25f); b = mix(u, 1, .45f, .15f, .15f); }
            v(cloud, raw[4 * i], raw[4 * i + 1], raw[4 * i + 2], r, g, b);
        }
    }

    private static float mix(float u, float a, float b, float c, float d) {
        return u < .35f ? a + (b - a) * u / .35f : u < .6f ? b + (c - b) * (u - .35f) / .25f : c + (d - c) * (u - .6f) / .4f;
    }

    private void draw(FloatBuffer b, int n, int mode) {
        if (n == 0) return;
        b.position(0); GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 28, b);
        b.position(3); GLES20.glVertexAttribPointer(aCol, 4, GLES20.GL_FLOAT, false, 28, b);
        GLES20.glEnableVertexAttribArray(aPos); GLES20.glEnableVertexAttribArray(aCol);
        GLES20.glDrawArrays(mode, 0, n);
    }
}
