package com.blebulb.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/**
 * 米家情景模式橙金渐变卡片容器（严格对齐截图 2 与官方 scenemode_index.html）：
 *   底色：linear-gradient(180deg, #FF8A00 0%, #F49532 35%, #F49532 100%)
 *   暗度遮罩：rgba(0, 0, 0, (100 - brightness) / 100 / 2)
 */
public class SceneCardView extends LinearLayout {

    private final Paint gradPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private int brightness = 100;

    public SceneCardView(Context context) {
        super(context);
        setWillNotDraw(false);
    }

    public SceneCardView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setWillNotDraw(false);
    }

    public SceneCardView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setWillNotDraw(false);
    }

    public void setSceneBrightness(int pct) {
        this.brightness = Math.max(1, Math.min(100, pct));
        float alpha = (100f - this.brightness) / 100f * 0.52f;
        maskPaint.setColor(Color.argb(Math.round(alpha * 255f), 0, 0, 0));
        invalidate();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        rect.set(0, 0, w, h);
        if (w > 0 && h > 0) {
            gradPaint.setShader(new LinearGradient(
                    0f, 0f, 0f, h,
                    new int[]{0xFFFF8A00, 0xFFF49532, 0xFFF49532},
                    new float[]{0f, 0.35f, 1f},
                    Shader.TileMode.CLAMP
            ));
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            float r = dp(14f);
            canvas.drawRoundRect(rect, r, r, gradPaint);
            canvas.drawRoundRect(rect, r, r, maskPaint);
        }
        super.onDraw(canvas);
    }
}
