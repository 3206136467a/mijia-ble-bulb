package com.blebulb.app.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * 米家风格矢量 Canvas 图标控件（零位图/零字体缺字，高分屏清晰锐利）。
 */
public class MiIconView extends View {

    public static final int TYPE_BACK = 1;
    public static final int TYPE_MORE = 2;
    public static final int TYPE_POWER = 3;
    public static final int TYPE_EYEDROPPER = 4;
    public static final int TYPE_CLOCK = 5;
    public static final int TYPE_SCENE = 6;
    public static final int TYPE_CHEVRON = 7;
    public static final int TYPE_CONN_SPIN = 8;
    public static final int TYPE_CONN_OK = 9;
    public static final int TYPE_CONN_ERR = 10;
    public static final int TYPE_MI_LOGO = 11;
    public static final int TYPE_CHECK = 12;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final Path path = new Path();

    private int iconType = TYPE_POWER;
    private int badgeColor = 0x00000000;
    private int fgColor = 0xFFFFFFFF;
    private float spinAngle = 0f;
    private ValueAnimator spinAnim;

    public MiIconView(Context context) {
        super(context);
        init();
    }

    public MiIconView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public MiIconView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setStrokeJoin(Paint.Join.ROUND);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setIcon(int type, int badgeBg, int fg) {
        this.iconType = type;
        this.badgeColor = badgeBg;
        this.fgColor = fg;
        if (type == TYPE_CONN_SPIN) {
            startSpin();
        } else {
            stopSpin();
        }
        invalidate();
    }

    public void setColors(int badgeBg, int fg) {
        this.badgeColor = badgeBg;
        this.fgColor = fg;
        invalidate();
    }

    private void startSpin() {
        if (spinAnim != null && spinAnim.isRunning()) return;
        spinAnim = ValueAnimator.ofFloat(0f, 360f);
        spinAnim.setDuration(1050);
        spinAnim.setRepeatCount(ValueAnimator.INFINITE);
        spinAnim.setInterpolator(new LinearInterpolator());
        spinAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                spinAngle = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        spinAnim.start();
    }

    private void stopSpin() {
        if (spinAnim != null) {
            spinAnim.cancel();
            spinAnim = null;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopSpin();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float size = Math.min(w, h);

        if (badgeColor != 0) {
            fillPaint.setColor(badgeColor);
            canvas.drawCircle(cx, cy, size * 0.48f, fillPaint);
        }

        strokePaint.setColor(fgColor);
        fillPaint.setColor(fgColor);

        switch (iconType) {
            case TYPE_BACK: {
                strokePaint.setStrokeWidth(dp(1.8f));
                float r = dp(8.5f);
                canvas.drawLine(cx - r * 0.85f, cy, cx + r, cy, strokePaint);
                path.reset();
                path.moveTo(cx - r * 0.15f, cy - r * 0.78f);
                path.lineTo(cx - r * 0.92f, cy);
                path.lineTo(cx - r * 0.15f, cy + r * 0.78f);
                canvas.drawPath(path, strokePaint);
                break;
            }
            case TYPE_MORE: {
                float dotR = dp(1.75f);
                float gap = dp(6.2f);
                canvas.drawCircle(cx, cy - gap, dotR, fillPaint);
                canvas.drawCircle(cx, cy, dotR, fillPaint);
                canvas.drawCircle(cx, cy + gap, dotR, fillPaint);
                break;
            }
            case TYPE_POWER: {
                strokePaint.setStrokeWidth(dp(2.1f));
                float r = size * 0.21f;
                oval.set(cx - r, cy - r, cx + r, cy + r);
                canvas.drawArc(oval, -55f, 290f, false, strokePaint);
                canvas.drawLine(cx, cy - r * 1.15f, cx, cy - r * 0.15f, strokePaint);
                break;
            }
            case TYPE_EYEDROPPER: {
                // 45° 细长斜放的经典米家吸管/滴管图标（对齐截图 1）
                canvas.save();
                canvas.translate(cx, cy);
                canvas.rotate(42f);
                strokePaint.setStrokeWidth(dp(1.65f));
                float bodyW = size * 0.072f;
                float topY = -size * 0.27f;
                float midY = -size * 0.09f;
                float botY = size * 0.18f;
                float tipY = size * 0.27f;
                // 顶部橡胶球
                oval.set(-bodyW * 1.15f, topY, bodyW * 1.15f, midY + dp(0.6f));
                canvas.drawRoundRect(oval, bodyW * 1.15f, bodyW * 1.15f, fillPaint);
                // 横挡环
                canvas.drawLine(-bodyW * 1.75f, midY, bodyW * 1.75f, midY, strokePaint);
                // 透明管身与尖嘴
                path.reset();
                path.moveTo(-bodyW, midY);
                path.lineTo(-bodyW, botY);
                path.lineTo(-bodyW * 0.35f, tipY);
                path.lineTo(bodyW * 0.35f, tipY);
                path.lineTo(bodyW, botY);
                path.lineTo(bodyW, midY);
                canvas.drawPath(path, strokePaint);
                canvas.restore();
                break;
            }
            case TYPE_CLOCK: {
                // 实心/描边米家风格圆形时钟
                float r = size * 0.24f;
                fillPaint.setColor(fgColor);
                canvas.drawCircle(cx, cy, r, fillPaint);
                // 用底色抠出指针（清晰对比）
                int handColor = (badgeColor != 0) ? badgeColor : 0xFF161616;
                strokePaint.setColor(handColor);
                strokePaint.setStrokeWidth(dp(2.0f));
                canvas.drawLine(cx, cy, cx, cy - r * 0.56f, strokePaint);
                canvas.drawLine(cx, cy, cx + r * 0.44f, cy + r * 0.24f, strokePaint);
                break;
            }
            case TYPE_SCENE: {
                // 圆角相框/山形图标（对齐截图 1 情景模式图标）
                float r = size * 0.24f;
                fillPaint.setColor(fgColor);
                canvas.drawCircle(cx, cy, r, fillPaint);
                int cutColor = (badgeColor != 0) ? badgeColor : 0xFF161616;
                strokePaint.setColor(cutColor);
                strokePaint.setStrokeWidth(dp(1.8f));
                path.reset();
                path.moveTo(cx - r * 0.58f, cy + r * 0.34f);
                path.lineTo(cx - r * 0.16f, cy - r * 0.22f);
                path.lineTo(cx + r * 0.14f, cy + r * 0.18f);
                path.lineTo(cx + r * 0.34f, cy - r * 0.06f);
                path.lineTo(cx + r * 0.58f, cy + r * 0.34f);
                canvas.drawPath(path, strokePaint);
                break;
            }
            case TYPE_CHEVRON: {
                strokePaint.setStrokeWidth(dp(1.5f));
                float r = dp(4.5f);
                path.reset();
                path.moveTo(cx - r * 0.45f, cy - r);
                path.lineTo(cx + r * 0.55f, cy);
                path.lineTo(cx - r * 0.45f, cy + r);
                canvas.drawPath(path, strokePaint);
                break;
            }
            case TYPE_CONN_SPIN: {
                // 截图 1 顶部蓝色暗底环 + 旋转亮蓝弧
                float bgR = size * 0.46f;
                fillPaint.setColor(0xFF11263D);
                canvas.drawCircle(cx, cy, bgR, fillPaint);

                float ringR = size * 0.26f;
                oval.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
                strokePaint.setStrokeWidth(dp(2.4f));
                strokePaint.setColor(0x382483FF);
                canvas.drawCircle(cx, cy, ringR, strokePaint);

                strokePaint.setColor(0xFF2B8AFF);
                canvas.drawArc(oval, spinAngle - 90f, 250f, false, strokePaint);
                break;
            }
            case TYPE_CONN_OK: {
                float bgR = size * 0.46f;
                fillPaint.setColor(0xFF123026);
                canvas.drawCircle(cx, cy, bgR, fillPaint);

                strokePaint.setStrokeWidth(dp(2.2f));
                strokePaint.setColor(0xFF34C77B);
                float r = size * 0.20f;
                path.reset();
                path.moveTo(cx - r * 0.85f, cy + r * 0.05f);
                path.lineTo(cx - r * 0.15f, cy + r * 0.72f);
                path.lineTo(cx + r * 0.95f, cy - r * 0.62f);
                canvas.drawPath(path, strokePaint);
                break;
            }
            case TYPE_CONN_ERR: {
                float bgR = size * 0.46f;
                fillPaint.setColor(0xFF3A1D1D);
                canvas.drawCircle(cx, cy, bgR, fillPaint);

                strokePaint.setStrokeWidth(dp(2.2f));
                strokePaint.setColor(0xFFFF6B57);
                float r = size * 0.21f;
                canvas.drawLine(cx, cy - r * 0.85f, cx, cy + r * 0.25f, strokePaint);
                fillPaint.setColor(0xFFFF6B57);
                canvas.drawCircle(cx, cy + r * 0.78f, dp(1.5f), fillPaint);
                break;
            }
            case TYPE_MI_LOGO: {
                // 底部居中极简米家风盾形标识（对齐截图 1 底部标识）
                strokePaint.setStrokeWidth(dp(1.6f));
                strokePaint.setColor(fgColor);
                float r = size * 0.36f;
                // 圆角盾形外框
                path.reset();
                path.moveTo(cx - r, cy - r * 0.55f);
                path.quadTo(cx - r, cy - r * 0.85f, cx - r * 0.62f, cy - r * 0.85f);
                path.lineTo(cx + r * 0.62f, cy - r * 0.85f);
                path.quadTo(cx + r, cy - r * 0.85f, cx + r, cy - r * 0.55f);
                path.lineTo(cx + r, cy + r * 0.12f);
                path.quadTo(cx + r, cy + r * 0.78f, cx, cy + r * 0.96f);
                path.quadTo(cx - r, cy + r * 0.78f, cx - r, cy + r * 0.12f);
                path.close();
                canvas.drawPath(path, strokePaint);
                // 内部简笔 m 拱形
                path.reset();
                path.moveTo(cx - r * 0.44f, cy + r * 0.25f);
                path.lineTo(cx - r * 0.44f, cy - r * 0.26f);
                path.quadTo(cx - r * 0.44f, cy - r * 0.46f, cx - r * 0.22f, cy - r * 0.46f);
                path.lineTo(cx + r * 0.22f, cy - r * 0.46f);
                path.quadTo(cx + r * 0.44f, cy - r * 0.46f, cx + r * 0.44f, cy - r * 0.26f);
                path.lineTo(cx + r * 0.44f, cy + r * 0.25f);
                canvas.drawPath(path, strokePaint);
                canvas.drawLine(cx, cy - r * 0.44f, cx, cy + r * 0.25f, strokePaint);
                break;
            }
            case TYPE_CHECK: {
                strokePaint.setStrokeWidth(dp(2.2f));
                float r = size * 0.24f;
                path.reset();
                path.moveTo(cx - r * 0.8f, cy);
                path.lineTo(cx - r * 0.15f, cy + r * 0.65f);
                path.lineTo(cx + r * 0.85f, cy - r * 0.55f);
                canvas.drawPath(path, strokePaint);
                break;
            }
        }
    }
}
