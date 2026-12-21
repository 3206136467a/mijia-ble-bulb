package com.blebulb.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/**
 * 米家「我的模式」圆形快捷预设按钮（4 个色温/亮度圆点）：
 *  - 根据预设色温与亮度渲染对应色块（关灯/未连接态自动压暗，与截图 1 完全一致）
 *  - 选中态显示白色外圈与居中小编辑笔图标（再次点击或长按即可编辑该模式）
 */
public class PresetCircleView extends View {

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint editPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path editPath = new Path();

    private int brightness = 50;
    private int kelvin = 4600;
    private boolean bulbOn = false;
    private boolean selectedMode = false;

    public PresetCircleView(Context context) {
        super(context);
        init();
    }

    public PresetCircleView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public PresetCircleView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        fillPaint.setStyle(Paint.Style.FILL);
        dimPaint.setStyle(Paint.Style.FILL);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(Color.WHITE);
        ringPaint.setStrokeWidth(dp(2.2f));
        editPaint.setStyle(Paint.Style.STROKE);
        editPaint.setStrokeCap(Paint.Cap.ROUND);
        editPaint.setStrokeJoin(Paint.Join.ROUND);
        editPaint.setStrokeWidth(dp(1.7f));
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setPreset(int brightnessPct, int colorTempK) {
        this.brightness = Math.max(1, Math.min(100, brightnessPct));
        this.kelvin = Math.max(ColorTempPadView.MIN_KELVIN, Math.min(ColorTempPadView.MAX_KELVIN, colorTempK));
        invalidate();
    }

    public void setState(boolean on, boolean selected) {
        this.bulbOn = on;
        this.selectedMode = selected;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float r = Math.min(w, h) * 0.5f - dp(2.5f);

        int base = ColorTempPadView.colorForKelvin(kelvin);
        // 按亮度微调深浅（与米家 4 档 25%/50%/75%/100% 视觉阶梯一致）
        float darkFactor = (1.0f - brightness / 100.0f) * 0.28f;
        int color = ColorTempPadView.lerpColor(base, 0xFF282218, darkFactor);
        if (!bulbOn) {
            // 关灯/连接中态压暗（对齐截图 1 四个暗沉色温圆）
            color = ColorTempPadView.lerpColor(color, 0xFF1A1A1E, 0.58f);
        }

        fillPaint.setColor(color);
        canvas.drawCircle(cx, cy, r, fillPaint);

        if (selectedMode && bulbOn) {
            canvas.drawCircle(cx, cy, r - dp(1.1f), ringPaint);

            // 居中柔和半透明小圆 + 铅笔图标，提示再次点击可编辑
            dimPaint.setColor(0x45000000);
            canvas.drawCircle(cx, cy, dp(11f), dimPaint);

            editPaint.setColor(Color.WHITE);
            float s = dp(4.5f);
            editPath.reset();
            editPath.moveTo(cx - s, cy + s);
            editPath.lineTo(cx - s * 0.65f, cy + s * 0.1f);
            editPath.lineTo(cx + s * 0.55f, cy - s * 1.05f);
            editPath.lineTo(cx + s * 1.05f, cy - s * 0.55f);
            editPath.lineTo(cx - s * 0.1f, cy + s * 0.65f);
            editPath.close();
            canvas.drawPath(editPath, editPaint);
        }
    }
}
