package com.dnslock.monitor;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.View;

/**
 * The overlay. Draws one short line of text (optionally turned 90 degrees to run along a screen edge) and/or a small
 * coloured dot that "blips" when it appears or changes. The view measures itself AFTER rotation, so nothing is clipped.
 */
final class BlipView extends View {
    private static final float GROW = 1.5f;   // room reserved around the dot for the blip pulse

    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String text = "";
    private boolean showDot;
    private float dotR, pad, corner, stroke;
    private int rotation;      // 0, 90 or -90 (-90 = text reads from bottom to top)
    private float pulse;
    private ValueAnimator anim;
    private float nudgeX, nudgeY, shadowR, shadowDx, shadowDy;
    private int shadowPasses = 1;
    private boolean breatheOn;
    private int breatheMs;
    private float breatheAmt, breathe;
    private ValueAnimator breatheAnim;
    private int dotColorValue = Color.WHITE;
    private boolean reserve = true;   // keep the dot's space even when no dot is shown, so the text never shifts

    BlipView(Context c) {
        super(c);
        strokePaint.setStyle(Paint.Style.STROKE);
    }

    void configure(String t, float textSizePx, int textColor, Typeface tf, boolean dot, int dotColor,
                   float dotRadiusPx, int rotationDeg, float padPx, int bgColor, float cornerPx,
                   int strokeColor, float strokePx, float maxLenPx,
                   float nudgeXpx, float nudgeYpx, int shadowColor, float shadowRadiusPx,
                   float shadowDxPx, float shadowDyPx, int passes, boolean reserveDot) {
        reserve = reserveDot;
        textPaint.setTextSize(textSizePx);
        textPaint.setColor(textColor);
        if (tf != null) textPaint.setTypeface(tf);
        dotPaint.setColor(dotColor);
        dotColorValue = dotColor;
        bgPaint.setColor(bgColor);
        strokePaint.setColor(strokeColor);
        strokePaint.setStrokeWidth(strokePx);
        showDot = dot;
        dotR = dotRadiusPx;
        rotation = rotationDeg;
        pad = padPx;
        corner = cornerPx;
        stroke = strokePx;
        nudgeX = nudgeXpx;
        nudgeY = nudgeYpx;
        shadowR = shadowRadiusPx;
        shadowDx = shadowDxPx;
        shadowDy = shadowDyPx;
        shadowPasses = Math.max(1, passes);
        if (shadowR > 0f) {
            textPaint.setShadowLayer(shadowR, shadowDx, shadowDy, shadowColor);
            dotPaint.setShadowLayer(shadowR, shadowDx, shadowDy, shadowColor);
        } else {
            textPaint.clearShadowLayer();
            dotPaint.clearShadowLayer();
        }
        float dotRoom = (dot || reserve) ? dotR * 2f * GROW + dotR : 0f;
        text = fit(t == null ? "" : t, maxLenPx > 0 ? maxLenPx - dotRoom : 0f);
        requestLayout();
        invalidate();
    }

    private String fit(String t, float maxPx) {
        if (t.isEmpty() || maxPx <= 0f || textPaint.measureText(t) <= maxPx) return t;
        String ell = "\u2026";
        int n = t.length();
        while (n > 1 && textPaint.measureText(t.substring(0, n) + ell) > maxPx) n--;
        return t.substring(0, n) + ell;
    }

    private float contentW() {
        float tw = text.isEmpty() ? 0f : textPaint.measureText(text);
        boolean slot = showDot || reserve;
        float dw = slot ? dotR * 2f * GROW : 0f;
        float gap = (slot && tw > 0f) ? dotR : 0f;
        return dw + gap + tw;
    }

    private float contentH() {
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float th = text.isEmpty() ? 0f : (fm.descent - fm.ascent);
        float dh = (showDot || reserve) ? dotR * 2f * GROW : 0f;
        return Math.max(th, dh);
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        float extra = shadowR > 0f ? shadowR + Math.max(Math.abs(shadowDx), Math.abs(shadowDy)) : 0f;
        float cw = contentW() + 2f * (pad + extra);
        float ch = contentH() + 2f * (pad + extra);
        boolean vertical = rotation != 0;
        setMeasuredDimension((int) Math.ceil(vertical ? ch : cw), (int) Math.ceil(vertical ? cw : ch));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (Color.alpha(bgPaint.getColor()) > 0) {
            canvas.drawRoundRect(0f, 0f, w, h, corner, corner, bgPaint);
        }
        if (stroke > 0f && Color.alpha(strokePaint.getColor()) > 0) {
            float s = stroke / 2f;
            canvas.drawRoundRect(s, s, w - s, h - s, corner, corner, strokePaint);
        }
        float cw = contentW();
        float ch = contentH();
        canvas.save();
        canvas.translate(w / 2f + nudgeX, h / 2f + nudgeY);   // nudge: slide the drawing toward the edge, inside the view
        canvas.rotate(rotation);
        canvas.translate(-cw / 2f, -ch / 2f);
        float x = 0f;
        if (showDot || reserve) {
            if (showDot) {
                float r = Math.min(dotR * GROW, dotR * (1f + 0.5f * pulse + breatheAmt * breathe));
                dotPaint.setAlpha(Math.round(Color.alpha(dotColorValue) * (1f - 0.3f * breathe)));
                canvas.drawCircle(dotR * GROW, ch / 2f, r, dotPaint);
            }
            x = dotR * 2f * GROW + (text.isEmpty() ? 0f : dotR);
        }
        if (!text.isEmpty()) {
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float baseline = ch / 2f - (fm.ascent + fm.descent) / 2f;
            int passes = shadowR > 0f ? shadowPasses : 1;      // several passes make the shadow a stronger halo
            for (int i = 0; i < passes; i++) canvas.drawText(text, x, baseline, textPaint);
        }
        canvas.restore();
    }

    /** A short pulse of the dot, like a notification blip. */
    void blip(int count, int ms) {
        if (!showDot || count <= 0) return;
        if (anim != null) anim.cancel();
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(Math.max(80, ms) / 2L);
        anim.setRepeatMode(ValueAnimator.REVERSE);
        anim.setRepeatCount(count * 2 - 1);
        anim.addUpdateListener(a -> {
            pulse = (Float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    /** Slow, gentle swell of the dot while a warning is showing. The text does not move (the dot's slot is reserved). */
    void setBreathing(boolean on, int periodMs, float amount) {
        breatheOn = on && periodMs > 0 && amount > 0f;
        breatheMs = periodMs;
        breatheAmt = Math.min(0.4f, Math.max(0f, amount));
        if (breatheAnim != null) {
            breatheAnim.cancel();
            breatheAnim = null;
        }
        updateBreathing();
    }

    private void updateBreathing() {
        boolean run = breatheOn && showDot && getVisibility() == VISIBLE && isAttachedToWindow();
        if (run) {
            if (breatheAnim == null) {
                breatheAnim = ValueAnimator.ofFloat(0f, 1f);
                breatheAnim.setDuration(Math.max(300, breatheMs) / 2L);
                breatheAnim.setRepeatMode(ValueAnimator.REVERSE);
                breatheAnim.setRepeatCount(ValueAnimator.INFINITE);
                breatheAnim.addUpdateListener(a -> {
                    breathe = (Float) a.getAnimatedValue();
                    invalidate();
                });
                breatheAnim.start();
            }
        } else {
            if (breatheAnim != null) {
                breatheAnim.cancel();
                breatheAnim = null;
            }
            if (breathe != 0f) {
                breathe = 0f;
                invalidate();
            }
        }
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        updateBreathing();   // stops the animation while hidden: no cost when nothing is shown
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateBreathing();
    }

    @Override
    protected void onDetachedFromWindow() {
        if (breatheAnim != null) {
            breatheAnim.cancel();
            breatheAnim = null;
        }
        if (anim != null) anim.cancel();
        super.onDetachedFromWindow();
    }
}
