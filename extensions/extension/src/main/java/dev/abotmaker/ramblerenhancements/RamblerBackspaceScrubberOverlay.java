package dev.abotmaker.ramblerenhancements;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

import java.lang.ref.WeakReference;

/**
 * The Backspace key's row morphed into a ruler, drawn on the keyboard's
 * {@link android.view.ViewGroupOverlay}: ticks every detent (major every fourth), a Backspace thumb
 * under the finger and a tinted span to its right.
 */
final class RamblerBackspaceScrubberOverlay extends Drawable {
    private static final int DARK_SURFACE = 0xFF2B2E36;
    private static final int LIGHT_SURFACE = 0xFFF0F3F8;
    private static final int DARK_ACCENT = 0xFF9AC0FF;
    private static final int LIGHT_ACCENT = 0xFF1A73E8;
    private static final long SHOW_MS = 170L;
    private static final long HIDE_MS = 220L;
    private static final int MAJOR_EVERY = 4;

    private final WeakReference<ViewGroup> hostRef;
    private final RectF track = new RectF();
    private final RectF origin = new RectF();
    private final RectF frame = new RectF();
    private final RectF thumb = new RectF();
    private final Path glyph = new Path();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final float detentPx;
    private final float tickOriginX;
    private final int surface;
    private final int foreground;
    private final int accent;
    private float thumbX;
    private float progress;
    private int stagedCount;
    private ValueAnimator animator;

    private RamblerBackspaceScrubberOverlay(
            ViewGroup host, Rect trackRect, Rect backspaceRect, float originX, float detentPx) {
        this.hostRef = new WeakReference<ViewGroup>(host);
        this.density = Math.max(1f, host.getResources().getDisplayMetrics().density);
        this.detentPx = detentPx;
        this.tickOriginX = originX;
        this.thumbX = originX;
        track.set(trackRect);
        track.inset(2f * density, 3f * density);
        origin.set(backspaceRect);
        int control = RamblerWidgetThemeHelper.resolveControlColor(host);
        boolean dark = control == 0
                || RamblerWidgetThemeHelper.relativeLuminance(control) >= 0.45;
        surface = dark ? DARK_SURFACE : LIGHT_SURFACE;
        foreground = control != 0 ? control : (dark ? 0xFFF2F4F8 : 0xFF181B22);
        accent = dark ? DARK_ACCENT : LIGHT_ACCENT;
    }

    static RamblerBackspaceScrubberOverlay attach(
            ViewGroup host, Rect trackRect, Rect backspaceRect, float originX, float detentPx) {
        RamblerBackspaceScrubberOverlay overlay = new RamblerBackspaceScrubberOverlay(
                host, trackRect, backspaceRect, originX, detentPx);
        overlay.setBounds(0, 0, host.getWidth(), host.getHeight());
        host.getOverlay().add(overlay);
        overlay.animate(1f, SHOW_MS, new DecelerateInterpolator(), null);
        return overlay;
    }

    void setThumbX(float x) {
        thumbX = x;
        invalidateSelf();
    }

    void setStagedCount(int count) {
        stagedCount = count;
        invalidateSelf();
    }

    /** Springs back into the Backspace key, then leaves the overlay. */
    void dismiss() {
        animate(0f, HIDE_MS, new OvershootInterpolator(1.2f), new Runnable() {
            @Override
            public void run() {
                ViewGroup host = hostRef.get();
                if (host != null) {
                    host.getOverlay().remove(RamblerBackspaceScrubberOverlay.this);
                }
            }
        });
    }

    private void animate(
            float target,
            long duration,
            android.animation.TimeInterpolator interpolator,
            final Runnable onEnd) {
        if (animator != null) {
            animator.cancel();
        }
        animator = ValueAnimator.ofFloat(progress, target);
        animator.setDuration(duration);
        animator.setInterpolator(interpolator);
        animator.addUpdateListener(a -> {
            progress = (float) a.getAnimatedValue();
            invalidateSelf();
        });
        if (onEnd != null) {
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    onEnd.run();
                }
            });
        }
        animator.start();
    }

    @Override
    public void draw(Canvas canvas) {
        float p = Math.max(0f, progress);
        frame.set(
                lerp(origin.left, track.left, p),
                lerp(origin.top, track.top, p),
                lerp(origin.right, track.right, p),
                lerp(origin.bottom, track.bottom, p));
        float radius = Math.min(frame.height() / 2f, 14f * density);
        float alpha = Math.min(1f, p);

        paint.setStyle(Paint.Style.FILL);
        setColor(surface, alpha);
        canvas.drawRoundRect(frame, radius, radius, paint);

        float thumbW = Math.min(origin.width(), frame.width());
        float half = thumbW / 2f;
        float x = Math.max(frame.left + half, Math.min(frame.right - half, thumbX));

        canvas.save();
        canvas.clipRect(frame);
        setColor(accent, 0.22f * alpha);
        canvas.drawRect(x, frame.top, frame.right, frame.bottom, paint);

        paint.setStrokeWidth(1.4f * density);
        paint.setStrokeCap(Paint.Cap.ROUND);
        int first = (int) Math.floor((frame.left - tickOriginX) / detentPx);
        int last = (int) Math.ceil((frame.right - tickOriginX) / detentPx);
        for (int i = first; i <= last; i++) {
            boolean major = i % MAJOR_EVERY == 0;
            float tickX = tickOriginX + i * detentPx;
            float tickHalf = frame.height() * (major ? 0.22f : 0.12f);
            setColor(foreground, (major ? 0.75f : 0.38f) * alpha);
            canvas.drawLine(tickX, frame.centerY() - tickHalf,
                    tickX, frame.centerY() + tickHalf, paint);
        }
        canvas.restore();

        thumb.set(x - half, frame.top + 2f * density, x + half, frame.bottom - 2f * density);
        paint.setStyle(Paint.Style.FILL);
        setColor(accent, alpha);
        canvas.drawRoundRect(thumb, radius, radius, paint);
        drawBackspaceGlyph(canvas, thumb.centerX(), thumb.centerY(), alpha);

        if (stagedCount > 0) {
            paint.setStyle(Paint.Style.FILL);
            paint.setTextSize(12f * density);
            paint.setTextAlign(Paint.Align.LEFT);
            setColor(foreground, alpha);
            canvas.drawText(String.valueOf(stagedCount),
                    frame.left + 8f * density, frame.top + 14f * density, paint);
        }
    }

    private void drawBackspaceGlyph(Canvas canvas, float cx, float cy, float alpha) {
        float w = 11f * density;
        float h = 7.5f * density;
        glyph.reset();
        glyph.moveTo(cx - w, cy);
        glyph.lineTo(cx - w / 2f, cy - h);
        glyph.lineTo(cx + w, cy - h);
        glyph.lineTo(cx + w, cy + h);
        glyph.lineTo(cx - w / 2f, cy + h);
        glyph.close();
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.8f * density);
        setColor(surface, alpha);
        canvas.drawPath(glyph, paint);
        float k = 3f * density;
        float center = cx + 2f * density;
        canvas.drawLine(center - k, cy - k, center + k, cy + k, paint);
        canvas.drawLine(center - k, cy + k, center + k, cy - k, paint);
    }

    private void setColor(int color, float alpha) {
        paint.setColor(color);
        paint.setAlpha(Math.round(Math.max(0f, Math.min(1f, alpha)) * 255f));
    }

    private static float lerp(float from, float to, float t) {
        return from + (to - from) * t;
    }

    @Override
    public void setAlpha(int alpha) {
        // Alpha follows the morph animation.
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
