package com.blebulb.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * 米家风格 2D 斜向色温拾色板（2700K–6500K）。
 * 渐变色标严格对齐官方插件 ColorDialog ColorTemperatureRange：
 *   0.00 (6500K 右上) #EDF4FF -> 0.166 #EDF4FF -> 0.332 #FEFDD9
 *   -> 0.500 #FBD26C -> 0.666 #FFB127 -> 0.832 #FF9E42 -> 1.000 (2700K 左下) #F67F00
 */
public class ColorTempPadView extends View {

    public static final int MIN_KELVIN = 2700;
    public static final int MAX_KELVIN = 6500;

    private static final float[] STOP_POS = new float[]{
            0.00f, 0.166f, 0.332f, 0.500f, 0.666f, 0.832f, 1.00f
    };
    private static final int[] STOP_COLORS = new int[]{
            0xFFEDF4FF,
            0xFFEDF4FF,
            0xFFFEFDD9,
            0xFFFBD26C,
            0xFFFFB127,
            0xFFFF9E42,
            0xFFF67F00
    };

    public interface OnColorTempListener {
        void onColorTempChanging(int kelvin);
        void onColorTempChanged(int kelvin);
    }

    private final Paint gradPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF padRect = new RectF();

    private int kelvin = 4000;
    private float thumbU = 0.5f; // 0..1 水平位置
    private float thumbV = 0.5f; // 0..1 垂直位置
    private boolean userTouched = false;
    private boolean interactive = true;
    private OnColorTempListener listener;

    public ColorTempPadView(Context context) {
        super(context);
        init();
    }

    public ColorTempPadView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public ColorTempPadView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(Color.WHITE);
        ringPaint.setStrokeWidth(dp(2.6f));

        ringShadowPaint.setStyle(Paint.Style.STROKE);
        ringShadowPaint.setColor(0x28000000);
        ringShadowPaint.setStrokeWidth(dp(4.2f));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setListener(OnColorTempListener l) {
        this.listener = l;
    }

    public void setInteractive(boolean enabled) {
        this.interactive = enabled;
        invalidate();
    }

    public int getKelvin() {
        return kelvin;
    }

    /** 外部同步色温值（拖动中不会覆盖用户手指坐标） */
    public void setKelvin(int k) {
        int clamped = Math.max(MIN_KELVIN, Math.min(MAX_KELVIN, k));
        this.kelvin = clamped;
        float t = kelvinToWarmFraction(clamped);
        // 沿右上(6500K, t=0) -> 左下(2700K, t=1) 主对角线放置圆环指示器
        this.thumbU = 1.0f - t;
        this.thumbV = t;
        this.userTouched = false;
        invalidate();
    }

    /** 0.0 = 6500K (最冷白), 1.0 = 2700K (最暖橙) */
    public static float kelvinToWarmFraction(int k) {
        int clamped = Math.max(MIN_KELVIN, Math.min(MAX_KELVIN, k));
        return (float) (MAX_KELVIN - clamped) / (float) (MAX_KELVIN - MIN_KELVIN);
    }

    /** 按官方 7 色标插值得到色温对应 ARGB 颜色（供拾色板、我的模式圆点、环境背景共用） */
    public static int colorForKelvin(int k) {
        float t = kelvinToWarmFraction(k);
        if (t <= STOP_POS[0]) return STOP_COLORS[0];
        if (t >= STOP_POS[STOP_POS.length - 1]) return STOP_COLORS[STOP_COLORS.length - 1];
        for (int i = 0; i < STOP_POS.length - 1; i++) {
            float p0 = STOP_POS[i];
            float p1 = STOP_POS[i + 1];
            if (t >= p0 && t <= p1) {
                float local = (p1 > p0) ? (t - p0) / (p1 - p0) : 0f;
                return lerpColor(STOP_COLORS[i], STOP_COLORS[i + 1], local);
            }
        }
        return STOP_COLORS[STOP_COLORS.length - 1];
    }

    public static int lerpColor(int c0, int c1, float t) {
        float f = Math.max(0f, Math.min(1f, t));
        int a0 = (c0 >>> 24) & 0xFF, r0 = (c0 >>> 16) & 0xFF, g0 = (c0 >>> 8) & 0xFF, b0 = c0 & 0xFF;
        int a1 = (c1 >>> 24) & 0xFF, r1 = (c1 >>> 16) & 0xFF, g1 = (c1 >>> 8) & 0xFF, b1 = c1 & 0xFF;
        int a = Math.round(a0 + (a1 - a0) * f);
        int r = Math.round(r0 + (r1 - r0) * f);
        int g = Math.round(g0 + (g1 - g0) * f);
        int b = Math.round(b0 + (b1 - b0) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        padRect.set(0, 0, w, h);
        if (w > 0 && h > 0) {
            // 右上 (w, 0) 最冷白 -> 左下 (0, h) 最暖橙，与米家截图 3 一致
            gradPaint.setShader(new LinearGradient(
                    w, 0f, 0f, h,
                    STOP_COLORS, STOP_POS,
                    Shader.TileMode.CLAMP
            ));
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float radius = dp(12f);
        canvas.drawRoundRect(padRect, radius, radius, gradPaint);

        float thumbR = dp(13f);
        float margin = thumbR + dp(4f);
        float cx = margin + thumbU * Math.max(1f, w - margin * 2f);
        float cy = margin + thumbV * Math.max(1f, h - margin * 2f);

        canvas.drawCircle(cx, cy, thumbR, ringShadowPaint);
        canvas.drawCircle(cx, cy, thumbR, ringPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!interactive) return false;
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return false;

        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        }
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            float thumbR = dp(13f);
            float margin = thumbR + dp(4f);
            float spanX = Math.max(1f, w - margin * 2f);
            float spanY = Math.max(1f, h - margin * 2f);
            float u = Math.max(0f, Math.min(1f, (event.getX() - margin) / spanX));
            float v = Math.max(0f, Math.min(1f, (event.getY() - margin) / spanY));
            thumbU = u;
            thumbV = v;
            userTouched = true;

            // 沿右上(1,0)->左下(0,1) 投影得到暖色比例 t ∈ [0, 1]
            float t = Math.max(0f, Math.min(1f, ((1f - u) + v) * 0.5f));
            int newK = Math.round(MAX_KELVIN - t * (MAX_KELVIN - MIN_KELVIN));
            newK = Math.max(MIN_KELVIN, Math.min(MAX_KELVIN, newK));
            boolean changed = (newK != kelvin);
            kelvin = newK;
            invalidate();

            if (listener != null) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    listener.onColorTempChanged(kelvin);
                } else if (changed || action == MotionEvent.ACTION_DOWN) {
                    listener.onColorTempChanging(kelvin);
                }
            }
            return true;
        }
        return super.onTouchEvent(event);
    }
}
