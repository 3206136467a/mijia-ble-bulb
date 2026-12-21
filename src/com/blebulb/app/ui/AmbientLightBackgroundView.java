package com.blebulb.app.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 米家风格全屏动态环境光渐变背景（对齐 main.bundle LightControl.Background 与截图 1 / 截图 3）：
 *  - 未同步/连接中：温暖奶金色（#EFE2BE 叠加柔和居中径向高光，与截图 1 一致）
 *  - 开灯状态：按色温 2700K..6500K 实时插值底色 + 中心 (w/2, 0.40*h) 白色径向高光 + 按亮度调节的暗度遮罩（与截图 3 一致）
 *  - 关灯状态：深邃暗灰渐变背景（#1E2024 -> #0C0D10），与开灯态形成鲜明对比
 */
public class AmbientLightBackgroundView extends View {

    public static final int MODE_PENDING = 0; // 连接中/未同步（截图1暖米金）
    public static final int MODE_ON = 1;      // 已开启（截图3动态色温+亮度环境光）
    public static final int MODE_OFF = 2;     // 已关闭（深色暗调）

    private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint radialPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int mode = MODE_PENDING;
    private int currentBaseColor = 0xFFEFE2BE;
    private float currentDimAlpha = 0.0f;
    private float currentGlowAlpha = 0.35f;

    private int targetBaseColor = 0xFFEFE2BE;
    private float targetDimAlpha = 0.0f;
    private float targetGlowAlpha = 0.35f;

    private ValueAnimator animator;
    private int lastW = -1, lastH = -1;

    public AmbientLightBackgroundView(Context context) {
        super(context);
    }

    public AmbientLightBackgroundView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public AmbientLightBackgroundView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    /** 更新环境光状态；animate=false 时立刻渲染（用于拖动色温/亮度时零延迟跟手） */
    public void setLightState(int newMode, int brightnessPct, int colorTempK, boolean animate) {
        this.mode = newMode;
        int br = Math.max(1, Math.min(100, brightnessPct));
        int ct = Math.max(ColorTempPadView.MIN_KELVIN, Math.min(ColorTempPadView.MAX_KELVIN, colorTempK));

        int nextColor;
        float nextDim;
        float nextGlow;
        if (newMode == MODE_PENDING) {
            nextColor = 0xFFEFE2BE;
            nextDim = 0.04f;
            nextGlow = 0.30f;
        } else if (newMode == MODE_OFF) {
            nextColor = 0xFF1A1C21;
            nextDim = 0.25f;
            nextGlow = 0.06f;
        } else {
            // 官方 LightControl.Background：6500K=#CDE6FB -> 2700K=#FFAF01（再混入轻微暖金质感）
            float warm = ColorTempPadView.kelvinToWarmFraction(ct);
            nextColor = ColorTempPadView.lerpColor(0xFFCDE6FB, 0xFFFFAF01, warm);
            // 亮度越高越通透，亮度越低暗遮罩越重（与截图 3 暖金沉稳质感一致）
            nextDim = 0.16f + (1.0f - br / 100.0f) * 0.44f;
            nextGlow = 0.52f;
        }

        if (!animate) {
            if (animator != null) animator.cancel();
            currentBaseColor = targetBaseColor = nextColor;
            currentDimAlpha = targetDimAlpha = nextDim;
            currentGlowAlpha = targetGlowAlpha = nextGlow;
            rebuildShaders();
            invalidate();
            return;
        }

        if (nextColor == targetBaseColor
                && Math.abs(nextDim - targetDimAlpha) < 0.005f
                && Math.abs(nextGlow - targetGlowAlpha) < 0.005f) {
            return;
        }

        final int startColor = currentBaseColor;
        final float startDim = currentDimAlpha;
        final float startGlow = currentGlowAlpha;
        targetBaseColor = nextColor;
        targetDimAlpha = nextDim;
        targetGlowAlpha = nextGlow;

        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(260);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float f = (Float) animation.getAnimatedValue();
                currentBaseColor = ColorTempPadView.lerpColor(startColor, targetBaseColor, f);
                currentDimAlpha = startDim + (targetDimAlpha - startDim) * f;
                currentGlowAlpha = startGlow + (targetGlowAlpha - startGlow) * f;
                rebuildShaders();
                invalidate();
            }
        });
        animator.start();
    }

    private void rebuildShaders() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (mode == MODE_OFF) {
            basePaint.setShader(new LinearGradient(
                    0f, 0f, 0f, h,
                    currentBaseColor, 0xFF0A0B0E,
                    Shader.TileMode.CLAMP
            ));
        } else {
            // 顶部微微偏暖深、中下部平滑过渡，还原米家环境光纵深层次
            int topShade = ColorTempPadView.lerpColor(currentBaseColor, 0xFF000000, 0.08f);
            basePaint.setShader(new LinearGradient(
                    0f, 0f, 0f, h,
                    topShade, currentBaseColor,
                    Shader.TileMode.CLAMP
            ));
        }

        float cx = w * 0.5f;
        float cy = h * 0.4025f;
        float rad = Math.max(w * 0.6f, h * 0.5974f);
        int glowCenter = Color.argb(Math.round(currentGlowAlpha * 255f), 255, 255, 255);
        radialPaint.setShader(new RadialGradient(
                cx, cy, rad,
                new int[]{glowCenter, 0x00FFFFFF},
                new float[]{0f, 1f},
                Shader.TileMode.CLAMP
        ));
        dimPaint.setColor(Color.argb(Math.round(Math.max(0f, Math.min(0.85f, currentDimAlpha)) * 255f), 0, 0, 0));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != lastW || h != lastH) {
            lastW = w;
            lastH = h;
            rebuildShaders();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        if (basePaint.getShader() == null) rebuildShaders();
        canvas.drawRect(0, 0, w, h, basePaint);
        canvas.drawRect(0, 0, w, h, radialPaint);
        canvas.drawRect(0, 0, w, h, dimPaint);
    }
}
