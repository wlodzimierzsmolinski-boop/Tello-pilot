package online.bridgegames.tellopilot;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/** Wirtualny joystick, który wraca do środka po puszczeniu. Obsługuje wiele palców naraz. */
public class JoystickView extends View {

    public interface Listener {
        /** x, y w zakresie -1..1 (y dodatni = do góry). */
        void onMove(float x, float y);
    }

    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Listener listener;
    private String topLabel = "", bottomLabel = "";
    private float kx, ky;
    private int pointerId = -1;

    public JoystickView(Context c) { this(c, null); }

    public JoystickView(Context c, AttributeSet a) {
        super(c, a);
        float d = getResources().getDisplayMetrics().density;
        basePaint.setColor(0x55000000);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(2 * d);
        ringPaint.setColor(0xAAFFFFFF);
        knobPaint.setColor(0xDDFFFFFF);
        textPaint.setColor(0xCCFFFFFF);
        textPaint.setTextSize(11 * d);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    public void setListener(Listener l) { listener = l; }

    public void setLabels(String top, String bottom) {
        topLabel = top;
        bottomLabel = bottom;
        invalidate();
    }

    public void reset() {
        pointerId = -1;
        update(0, 0);
    }

    private float radius() {
        return Math.min(getWidth(), getHeight()) / 2f - textPaint.getTextSize() * 1.6f;
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f, r = radius();
        c.drawCircle(cx, cy, r, basePaint);
        c.drawCircle(cx, cy, r, ringPaint);
        c.drawLine(cx - r * 0.85f, cy, cx + r * 0.85f, cy, ringPaint);
        c.drawLine(cx, cy - r * 0.85f, cx, cy + r * 0.85f, ringPaint);
        c.drawCircle(cx + kx * r, cy - ky * r, r * 0.33f, knobPaint);
        c.drawText(topLabel, cx, cy - r - textPaint.getTextSize() * 0.5f, textPaint);
        c.drawText(bottomLabel, cx, cy + r + textPaint.getTextSize() * 1.3f, textPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (pointerId == -1) {
                    pointerId = e.getPointerId(e.getActionIndex());
                    moveTo(e.getX(e.getActionIndex()), e.getY(e.getActionIndex()));
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                int i = e.findPointerIndex(pointerId);
                if (i >= 0) moveTo(e.getX(i), e.getY(i));
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerId(e.getActionIndex()) == pointerId) reset();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                reset();
                return true;
            default:
                return true;
        }
    }

    private void moveTo(float px, float py) {
        float r = radius();
        float x = (px - getWidth() / 2f) / r;
        float y = -(py - getHeight() / 2f) / r;
        float mag = (float) Math.hypot(x, y);
        if (mag > 1f) {
            x /= mag;
            y /= mag;
        }
        update(x, y);
    }

    private void update(float x, float y) {
        kx = x;
        ky = y;
        invalidate();
        if (listener != null) listener.onMove(x, y);
    }
}
