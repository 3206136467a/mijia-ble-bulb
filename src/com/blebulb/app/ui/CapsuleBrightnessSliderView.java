package com.blebulb.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * 米家风格无滑块胶囊亮度进度条（对齐截图 1 与 main.bundle SliderWithoutBlock）：
 *  - 圆角全胶囊深灰轨道（#272727），高度约 48dp
 *  - 左侧起填充暖金色（#FFBC39），内嵌左暗灯泡与右亮灯泡矢量图标
 *  - 支持点击和拖动，拖动期间自动拦截父 ScrollView 滑动
 */
public class CapsuleBrightnessSliderView extends View {

    public interface OnSliderListener {
        void onStartTracking();
        void onProgressChanged(int percent, boolean fromUser);
        void onStopTracking(int percent);
    }

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackRect = new RectF();
    private final RectF fillRect = new RectF();
    private final Path clipPath = new Path();

    private int progress = 0; // 0..100（0 表示未同步/关灯态空轨道）
    private boolean activeOn = false;
    private boolean dragging = false;
    private OnSliderListener listener;

    public CapsuleBrightnessSliderView(Context context) {
        super(context);
        init();
    }

    public CapsuleBrightnessSliderView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public CapsuleBrightnessSliderView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        trackPaint.setStyle(Paint.Style.FILL);
        trackPaint.setColor(0xFF272727);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(0xFFFFBC39);

        iconPaint.setStyle(Paint.Style.FILL);
        iconStrokePaint.setStyle(Paint.Style.STROKE);
        iconStrokePaint.setStrokeCap(Paint.Cap.ROUND);
        iconStrokePaint.setStrokeWidth(dp(1.4f));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setListener(OnSliderListener l) {
        this.listener = l;
    }

    public int getProgress() {
        return progress;
    }

    public boolean isDragging() {
        return dragging;
    }

    public void setActiveOn(boolean on) {
        this.activeOn = on;
        rebuildFillShader();
        invalidate();
    }

    public void setProgress(int pct) {
        int clamped = Math.max(0, Math.min(100, pct));
        if (this.progress != clamped) {
            this.progress = clamped;
            invalidate();
        }
    }

    private void rebuildFillShader() {
        int w = getWidth();
        if (w <= 0) return;
        if (activeOn) {
            fillPaint.setShader(new LinearGradient(
                    0f, 0f, w, 0f,
                    0xFFF5A926, 0xFFFFC54B,
                    Shader.TileMode.CLAMP
            ));
        } else {
            fillPaint.setShader(null);
            fillPaint.setColor(0xFF474238);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        trackRect.set(0, 0, w, h);
        clipPath.reset();
        float r = h * 0.5f;
        clipPath.addRoundRect(trackRect, r, r, Path.Direction.CW);
        rebuildFillShader();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float r = h * 0.5f;
        canvas.save();
        canvas.clipPath(clipPath);

        // 1) 深灰胶囊轨道底色
        canvas.drawRoundRect(trackRect, r, r, trackPaint);

        // 2) 暖金色填充条（开灯或拖动时显示）
        float fillRight = 0f;
        if (progress > 0 && (activeOn || dragging)) {
            float minFill = Math.min(h, w);
            fillRight = minFill + (w - minFill) * ((progress - 1f) / 99f);
            if (progress <= 1) fillRight = minFill * 0.85f;
            fillRect.set(0, 0, fillRight, h);
            canvas.drawRoundRect(fillRect, r, r, fillPaint);
        }

        // 3) 左侧暗灯泡图标 + 右侧亮灯泡（带光芒）图标
        float cy = h * 0.5f;
        float leftCx = dp(24f);
        float rightCx = w - dp(24f);

        int leftColor = (fillRight > leftCx + dp(4f) && (activeOn || dragging))
                ? 0xFFFFFFFF : (activeOn ? 0xFFD8D8D8 : 0xFFAFAFAF);
        int rightColor = (fillRight > rightCx - dp(4f) && (activeOn || dragging))
                ? 0xFFFFFFFF : (activeOn ? 0xFFD8D8D8 : 0xFFB8B8B8);

        drawBulbIcon(canvas, leftCx, cy, dp(5.5f), false, leftColor);
        drawBulbIcon(canvas, rightCx, cy, dp(5.5f), true, rightColor);

        canvas.restore();
    }

    private void drawBulbIcon(Canvas canvas, float cx, float cy, float bulbR, boolean withRays, int color) {
        iconPaint.setColor(color);
        iconStrokePaint.setColor(color);

        // 灯泡球体（略向上偏移以留出灯座空间）
        float bulbCy = cy - dp(1.5f);
        canvas.drawCircle(cx, bulbCy, bulbR, iconPaint);

        // 灯座颈部 + 底部横杠
        float neckW = bulbR * 0.85f;
        canvas.drawRoundRect(
                cx - neckW * 0.5f, bulbCy + bulbR * 0.55f,
                cx + neckW * 0.5f, bulbCy + bulbR * 1.25f,
                dp(1.2f), dp(1.2f), iconPaint
        );
        canvas.drawLine(
                cx - neckW * 0.35f, bulbCy + bulbR * 1.55f,
                cx + neckW * 0.35f, bulbCy + bulbR * 1.55f,
                iconStrokePaint
        );

        if (withRays) {
            float inner = bulbR + dp(2.4f);
            float outer = bulbR + dp(4.5f);
            double[] angles = new double[]{-90, -135, -45, 0, 180, -165, -15};
            for (int i = 0; i < 5; i++) {
                double rad = Math.toRadians(angles[i]);
                float sx = cx + (float) (Math.cos(rad) * inner);
                float sy = bulbCy + (float) (Math.sin(rad) * inner);
                float ex = cx + (float) (Math.cos(rad) * outer);
                float ey = bulbCy + (float) (Math.sin(rad) * outer);
                canvas.drawLine(sx, sy, ex, ey, iconStrokePaint);
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int w = getWidth();
        if (w <= 0) return false;
        int action = event.getActionMasked();
        float pad = dp(12f);
        float span = Math.max(1f, w - pad * 2f);
        float ratio = Math.max(0f, Math.min(1f, (event.getX() - pad) / span));
        int pct = Math.max(1, Math.min(100, Math.round(1 + ratio * 99f)));

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                dragging = true;
                progress = pct;
                invalidate();
                if (listener != null) {
                    listener.onStartTracking();
                    listener.onProgressChanged(pct, true);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (pct != progress) {
                    progress = pct;
                    invalidate();
                    if (listener != null) listener.onProgressChanged(pct, true);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                progress = pct;
                invalidate();
                if (listener != null) listener.onStopTracking(pct);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }
}
