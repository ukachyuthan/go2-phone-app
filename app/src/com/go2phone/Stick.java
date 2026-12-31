package com.go2phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** Touch joystick, -1..1 (right, up). Zero the moment the finger is off or the touch is taken away. */
final class Stick extends View {
    interface Listener { void moved(); void released(); }
    float x, y;
    boolean held;
    private boolean usable;
    private final Listener l;
    private final boolean flat;
    private final String label;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    Stick(Context c, String label, boolean flat, Listener l) { super(c); this.l = l; this.flat = flat; this.label = label; setContentDescription(label); }

    void usable(boolean u) { if (u != usable) { usable = u; if (!u) cancel(); invalidate(); } }
    void cancel() { if (held) { held = false; x = y = 0; invalidate(); l.released(); } }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!usable) return true;
                held = true; set(e); return true;
            case MotionEvent.ACTION_MOVE:
                if (held) set(e);
                return true;
            case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL:
                cancel(); return true;
        }
        return true;
    }

    private void set(MotionEvent e) {
        float r = getWidth() * 0.31f, dx = (e.getX() - getWidth() / 2f) / r, dy = flat ? 0 : (getHeight() / 2f - e.getY()) / r;
        float n = (float) Math.hypot(dx, dy);
        if (n > 1) { dx /= n; dy /= n; }
        x = dead(dx); y = dead(dy);
        float sx = straight(x, y), sy = straight(y, x);  // a thumb is rarely exactly straight: real drives were up to 11 deg off
        x = sx; y = sy;
        invalidate(); l.moved();
    }

    /** Within about 11 degrees of an axis counts as straight; from there it grows smoothly, and at 45 degrees nothing changes. */
    static float straight(float a, float along) {
        float m = Math.abs(a), b = 0.2f * Math.abs(along);
        return m >= Math.abs(along) ? a : m <= b ? 0 : Math.signum(a) * (m - b) / 0.8f;
    }

    private static float dead(float v) { return Math.abs(v) < 0.12f ? 0 : (v - Math.signum(v) * 0.12f) / 0.88f; }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), r = w * 0.31f;
        int a = usable ? 255 : 70;
        p.setStyle(Paint.Style.FILL); p.setColor(0x5510151A); c.drawCircle(w / 2, h / 2, w * .48f, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(w * .015f); p.setColor(0xFF5AD1C4); p.setAlpha(a);
        c.drawCircle(w / 2, h / 2, w * .47f, p);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(w / 2 + x * r, h / 2 - y * r, w * .16f, p);
        p.setColor(0xFFE7EDF2); p.setAlpha(a); p.setTextSize(w * .085f); p.setTextAlign(Paint.Align.CENTER);
        c.drawText(label, w / 2, h * .16f, p);
    }
}
