package top.niunaijun.blackbox.gms;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * Material-3 wavy horizontal progress indicator for Google Auth UI.
 */
public final class WavyProgressIndicator extends View {
    private final int color;
    private final float density;
    private boolean motion = true;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wave = new Path();

    public WavyProgressIndicator(Context context, int color) {
        super(context);
        this.color = color;
        this.density = getResources().getDisplayMetrics().density;
        setContentDescription("Loading");
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
    }

    @Override
    public void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float stroke = density * 3.0f;
        float right = getWidth() - stroke;
        float centerY = getHeight() / 2.0f;
        if (right <= stroke) {
            return;
        }
        boolean animate = motion;
        double phase = animate ? ((SystemClock.uptimeMillis() % 1600L) / 1600.0d) : 0.0d;
        float splitX = ((right - stroke) * ((float) ((Math.sin(phase * 2.0d * Math.PI) * 0.13d) + 0.58d))) + stroke;

        paint.setStrokeWidth(stroke);
        paint.setColor((color & 0x00FFFFFF) | 0x22000000);
        canvas.drawLine((density * 8.0f) + splitX, centerY, right, centerY, paint);

        paint.setColor(color);
        wave.reset();
        float amp = Math.min(density * 3.5f, getHeight() * 0.22f);
        float x = stroke;
        while (x <= splitX) {
            float y = (((float) Math.sin(((((x - stroke) / (density * 28.0f)) * Math.PI) * 2.0d) - ((phase * Math.PI) * 4.0d))) * amp) + centerY;
            if (x == stroke) {
                wave.moveTo(x, y);
            } else {
                wave.lineTo(x, y);
            }
            x += density;
        }
        canvas.drawPath(wave, paint);

        paint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(right, centerY, stroke / 2.0f, paint);
        paint.setStyle(Paint.Style.STROKE);

        if (animate && isShown() && getWindowVisibility() == VISIBLE) {
            postInvalidateOnAnimation();
        }
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.ProgressBar");
    }

    @Override
    public void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(
                View.resolveSize(Math.round(density * 180.0f), widthMeasureSpec),
                View.resolveSize(Math.round(density * 20.0f), heightMeasureSpec));
    }

    @Override
    public void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {
            invalidate();
        }
    }

    @Override
    public void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            motion = Settings.Global.getFloat(
                    getContext().getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f) != 0.0f;
            invalidate();
        }
    }
}
