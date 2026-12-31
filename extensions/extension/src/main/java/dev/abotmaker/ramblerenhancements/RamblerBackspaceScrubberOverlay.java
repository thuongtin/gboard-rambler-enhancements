package dev.abotmaker.ramblerenhancements;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * The whole Backspace row turned into a graduated scrubber, drawn on the keyboard's
 * {@link android.view.ViewGroupOverlay}.
 *
 * <p>An opaque curtain painted with the keyboard's own background hides every key of the row,
 * including both halves of a split layout. On top of it: a pill track whose ticks swell around the
 * thumb, a sweep over the marked side, a Backspace thumb and a count chip that always sits beside
 * the thumb. All geometry and shaders are prepared once so {@link #draw} allocates nothing.</p>
 */
final class RamblerBackspaceScrubberOverlay extends Drawable {
    static final long ENTER_MS = 280L;
    static final long EXIT_MS = 220L;
    static final long REDUCED_MS = 90L;
    static final long KICK_MS = 150L;
    private static final long FLASH_MS = 120L;
    private static final long EDGE_PULSE_MS = 700L;
    private static final int MAJOR_EVERY = 4;
    private static final float WAVE_RADIUS_DP = 64f;
    /** Marked units at which the sweep has fully turned to the warning tone. */
    private static final int FULL_HEAT_COUNT = 16;

    private static final int DARK_ACCENT = 0xFF9AC0FF;
    private static final int LIGHT_ACCENT = 0xFF1A73E8;
    private static final int WARNING = 0xFFFF6B5E;
    private static final int FLASH = 0xFFFF453A;
    private static final int EDGE_GLOW = 0xFFFFC9C2;
    private static final int FALLBACK_DARK_SURFACE = 0xFF1B1D21;
    private static final int FALLBACK_LIGHT_SURFACE = 0xFFECEFF4;

    private final WeakReference<ViewGroup> hostRef;
    private final RectF curtain = new RectF();
    private final RectF track = new RectF();
    private final RectF origin = new RectF();
    private final RectF frame = new RectF();
    private final RectF thumb = new RectF();
    private final RectF badge = new RectF();
    private final RectF scratch = new RectF();
    private final Path glyph = new Path();
    private final Path clip = new Path();
    private final Path chevrons = new Path();
    private final Matrix matrix = new Matrix();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shaded = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint backdrop = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final float density;
    private final float detentPx;
    private final float tickOriginX;
    private final boolean reduceMotion;
    private final boolean dark;
    private final int surfaceColor;
    private final int accent;
    private final int foreground;
    private final int glyphColor;
    private final Bitmap curtainBitmap;
    private final Shader trackShader;
    private final Shader sweepShader;
    private final Shader heatShader;
    private final Shader thumbShader;
    private final Shader edgeShader;

    private float thumbX;
    private float time;
    private float exit;
    private float kick;
    private float edgePhase;
    private boolean exiting;
    private boolean committed;
    private boolean edgeActive;
    private int stagedCount;
    private String badgeText = "";
    private ValueAnimator animator;
    private ValueAnimator kickAnimator;
    private ValueAnimator edgeAnimator;

    private RamblerBackspaceScrubberOverlay(ViewGroup host, Rect rowRect, Rect backspaceRect,
            List<Rect> rowKeys, float originX, float detentPx) {
        this.hostRef = new WeakReference<ViewGroup>(host);
        this.density = Math.max(1f, host.getResources().getDisplayMetrics().density);
        this.detentPx = detentPx;
        this.tickOriginX = originX;
        this.thumbX = originX;
        this.reduceMotion = isReduceMotion(host.getContext());
        curtain.set(rowRect);
        track.set(rowRect);
        track.inset(3f * density, 3f * density);
        origin.set(backspaceRect);

        int control = RamblerWidgetThemeHelper.resolveControlColor(host);
        boolean darkHint = control == 0
                || RamblerWidgetThemeHelper.relativeLuminance(control) >= 0.45;
        curtainBitmap = renderBackdrop(host, rowRect, rowKeys, darkHint);
        surfaceColor = curtainBitmap == null
                ? (darkHint ? FALLBACK_DARK_SURFACE : FALLBACK_LIGHT_SURFACE)
                : curtainBitmap.getPixel(curtainBitmap.getWidth() / 2,
                        curtainBitmap.getHeight() / 2);
        dark = RamblerWidgetThemeHelper.relativeLuminance(surfaceColor) < 0.35;
        accent = resolveAccent(host.getContext(), dark);
        foreground = dark ? 0xFFF2F4F8 : 0xFF181B22;
        glyphColor = dark ? 0xFF0E1116 : 0xFFFFFFFF;

        trackShader = new LinearGradient(0f, track.top, 0f, track.bottom,
                blend(surfaceColor, Color.WHITE, dark ? 0.15f : 0.95f),
                blend(surfaceColor, dark ? Color.WHITE : Color.BLACK, dark ? 0.07f : 0.03f),
                Shader.TileMode.CLAMP);
        // Unit-width gradients, stretched from the thumb to the right end of the track.
        sweepShader = new LinearGradient(0f, 0f, 1f, 0f,
                withAlpha(accent, dark ? 0.62f : 0.46f), withAlpha(accent, 0.16f),
                Shader.TileMode.CLAMP);
        heatShader = new LinearGradient(0f, 0f, 1f, 0f,
                withAlpha(WARNING, dark ? 0.66f : 0.52f), withAlpha(WARNING, 0.24f),
                Shader.TileMode.CLAMP);
        thumbShader = new LinearGradient(0f, track.top, 0f, track.bottom,
                blend(accent, Color.WHITE, 0.24f), blend(accent, Color.BLACK, 0.10f),
                Shader.TileMode.CLAMP);
        edgeShader = new RadialGradient(track.left, track.centerY(),
                Math.max(1f, Math.max(track.height() * 2f, 220f * density)),
                withAlpha(EDGE_GLOW, 0.8f), withAlpha(EDGE_GLOW, 0f), Shader.TileMode.CLAMP);
    }

    static RamblerBackspaceScrubberOverlay attach(ViewGroup host, Rect rowRect, Rect backspaceRect,
            List<Rect> rowKeys, float originX, float detentPx) {
        RamblerBackspaceScrubberOverlay overlay = new RamblerBackspaceScrubberOverlay(
                host, rowRect, backspaceRect, rowKeys, originX, detentPx);
        overlay.setBounds(0, 0, host.getWidth(), host.getHeight());
        host.getOverlay().add(overlay);
        overlay.startEnter();
        return overlay;
    }

    private void startEnter() {
        animator = linear(reduceMotion ? REDUCED_MS : ENTER_MS);
        animator.addUpdateListener(a -> {
            time = (float) a.getAnimatedValue();
            invalidateSelf();
        });
        animator.start();
    }

    void setThumbX(float x) {
        thumbX = x;
        invalidateSelf();
    }

    void setStagedCount(int count) {
        if (count == stagedCount) {
            return;
        }
        stagedCount = count;
        badgeText = count > 0 ? "\u2212" + count : "";
        startKick();
        invalidateSelf();
    }

    /** One small bounce of the thumb, in step with the detent haptic. */
    private void startKick() {
        if (reduceMotion || exiting) {
            return;
        }
        if (kickAnimator != null) {
            kickAnimator.cancel();
        }
        kickAnimator = linear(KICK_MS);
        kickAnimator.addUpdateListener(a -> {
            kick = (float) a.getAnimatedValue();
            invalidateSelf();
        });
        kickAnimator.start();
    }

    /** Shows the breathing glow while holding at the left edge keeps marking. */
    void setEdgeActive(boolean active) {
        if (active == edgeActive) {
            return;
        }
        edgeActive = active;
        if (edgeAnimator != null) {
            edgeAnimator.cancel();
            edgeAnimator = null;
        }
        edgePhase = 0.5f;
        if (active && !reduceMotion && !exiting) {
            edgeAnimator = linear(EDGE_PULSE_MS);
            edgeAnimator.setRepeatCount(ValueAnimator.INFINITE);
            edgeAnimator.addUpdateListener(a -> {
                edgePhase = (float) a.getAnimatedValue();
                invalidateSelf();
            });
            edgeAnimator.start();
        }
        invalidateSelf();
    }

    /** Folds back into the Backspace key, flashing first when text was deleted, then leaves. */
    void dismiss(boolean deleted) {
        if (exiting) {
            return;
        }
        setEdgeActive(false);
        exiting = true;
        committed = deleted;
        if (kickAnimator != null) {
            kickAnimator.cancel();
        }
        kick = 0f;
        if (animator != null) {
            animator.cancel();
        }
        if (!areAnimatorsEnabled()) {
            remove();
            return;
        }
        animator = linear(reduceMotion ? REDUCED_MS : EXIT_MS);
        animator.addUpdateListener(a -> {
            exit = (float) a.getAnimatedValue();
            invalidateSelf();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationCancel(Animator animation) {
                remove();
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                remove();
            }
        });
        animator.start();
    }

    private void remove() {
        ViewGroup host = hostRef.get();
        if (host != null) {
            host.getOverlay().remove(this);
        }
    }

    @Override
    public void draw(Canvas canvas) {
        float spread;
        float curtainAlpha;
        float fade;
        if (exiting) {
            spread = reduceMotion ? 1f : 1f - exit * exit;
            curtainAlpha = 1f - clamp01((exit - 0.4f) / 0.6f);
            fade = 1f - clamp01((exit - 0.7f) / 0.3f);
        } else {
            spread = reduceMotion ? 1f : unfurl(time);
            curtainAlpha = curtainAlpha(time);
            fade = reduceMotion ? curtainAlpha : clamp01(time * 4f);
        }
        float collapsed = 1f - spread;

        drawCurtain(canvas, collapsed, curtainAlpha);

        frame.set(
                Math.max(curtain.left, lerp(origin.left, track.left, spread)),
                lerp(Math.max(origin.top, track.top), track.top, clamp01(spread)),
                lerp(origin.right, track.right, clamp01(spread)),
                lerp(Math.min(origin.bottom, track.bottom), track.bottom, clamp01(spread)));
        if (frame.width() <= 0f || frame.height() <= 0f) {
            return;
        }
        float radius = Math.min(frame.height() / 2f, 22f * density);
        drawTrackBody(canvas, radius, fade);

        float thumbW = Math.min(Math.max(origin.width(), 44f * density),
                Math.min(96f * density, track.width() / 3f));
        float half = thumbW / 2f;
        float restX = clamp(origin.centerX(), track.left + half, track.right - half);
        float dragX = clamp(thumbX, track.left + half, track.right - half);
        float x = exiting ? lerp(dragX, restX, reduceMotion ? exit : overshoot(exit)) : dragX;
        x = clamp(x, frame.left + half, Math.max(frame.left + half, frame.right - half));

        clip.reset();
        clip.addRoundRect(frame, radius, radius, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(clip);
        drawSweep(canvas, x, fade);
        if (edgeActive) {
            drawEdgeGlow(canvas, fade);
        }
        drawTicks(canvas, x, half, fade);
        if (exiting && committed) {
            float flash = 1f - clamp01(exit * EXIT_MS / FLASH_MS);
            fill(FLASH, 0.55f * flash);
            canvas.drawRect(dragX, frame.top, frame.right, frame.bottom, paint);
        }
        canvas.restore();

        drawActivationRipple(canvas);
        drawThumb(canvas, x, half, radius, fade);
        if (edgeActive) {
            drawEdgeChevrons(canvas, fade);
        }
        if (!exiting && stagedCount > 0) {
            drawBadge(canvas, fade);
        }
    }

    /** The keyboard's own background over the whole row, so no key shows through. */
    private void drawCurtain(Canvas canvas, float collapsed, float alpha) {
        // Entering, the curtain covers the full row at once; leaving, it uncovers from the left.
        float left = exiting
                ? lerp(curtain.left, origin.left, clamp01(collapsed))
                : curtain.left;
        canvas.save();
        canvas.clipRect(left, curtain.top, curtain.right, curtain.bottom);
        if (curtainBitmap != null) {
            backdrop.setAlpha(Math.round(clamp01(alpha) * 255f));
            canvas.drawBitmap(curtainBitmap, curtain.left, curtain.top, backdrop);
        } else {
            fill(surfaceColor, alpha);
            canvas.drawRect(curtain, paint);
        }
        canvas.restore();
    }

    private void drawTrackBody(Canvas canvas, float radius, float alpha) {
        paint.setStyle(Paint.Style.FILL);
        for (int layer = 3; layer >= 1; layer--) {
            float grow = layer * 0.7f * density;
            scratch.set(frame);
            scratch.inset(-grow, -grow);
            scratch.offset(0f, 1.2f * density);
            fill(Color.BLACK, (dark ? 0.12f : 0.045f) * alpha);
            canvas.drawRoundRect(scratch, radius + grow, radius + grow, paint);
        }
        shaded.setStyle(Paint.Style.FILL);
        shaded.setShader(trackShader);
        shaded.setAlpha(Math.round(alpha * 255f));
        canvas.drawRoundRect(frame, radius, radius, shaded);
        stroke(dark ? Color.WHITE : Color.BLACK, (dark ? 0.20f : 0.12f) * alpha, density);
        canvas.drawRoundRect(frame, radius, radius, paint);
    }

    /** Gradient over the marked side, warming up as more gets marked. */
    private void drawSweep(Canvas canvas, float x, float alpha) {
        if (frame.right - x <= 0f) {
            return;
        }
        matrix.setScale(frame.right - x, 1f);
        matrix.postTranslate(x, 0f);
        float heat = clamp01(stagedCount / (float) FULL_HEAT_COUNT);
        sweepShader.setLocalMatrix(matrix);
        shaded.setShader(sweepShader);
        shaded.setAlpha(Math.round(alpha * (1f - 0.8f * heat) * 255f));
        canvas.drawRect(x, frame.top, frame.right, frame.bottom, shaded);
        if (heat > 0f) {
            heatShader.setLocalMatrix(matrix);
            shaded.setShader(heatShader);
            shaded.setAlpha(Math.round(alpha * heat * 255f));
            canvas.drawRect(x, frame.top, frame.right, frame.bottom, shaded);
        }
    }

    /** The wave is measured from the thumb's sides, where it stays visible around the thumb. */
    private void drawTicks(Canvas canvas, float x, float half, float alpha) {
        float waveRadius = WAVE_RADIUS_DP * density;
        int first = (int) Math.ceil((frame.left + 8f * density - tickOriginX) / detentPx);
        int last = (int) Math.floor((frame.right - 8f * density - tickOriginX) / detentPx);
        for (int i = first; i <= last; i++) {
            float tickX = tickOriginX + i * detentPx;
            if (edgeActive && tickX > x && tickX < x + half + 28f * density) {
                continue; // The chevrons sit here.
            }
            boolean major = i % MAJOR_EVERY == 0;
            float shown = 1f;
            if (!exiting && !reduceMotion) {
                shown = cascade(time, (track.right - tickX) / Math.max(1f, track.width()));
            }
            float wave = waveFactor(Math.max(0f, Math.abs(tickX - x) - half), waveRadius);
            float tickHalf = tickHalfHeight(frame.height(), major, wave) * (0.4f + 0.6f * shown);
            float tickAlpha = (major ? 0.62f : 0.30f) + wave * (major ? 0.38f : 0.52f);
            int color = tickX > x && stagedCount > 0
                    ? foreground
                    : blend(foreground, accent, wave * 0.75f);
            stroke(color, tickAlpha * shown * alpha, (1.3f + 1.1f * wave) * density);
            canvas.drawLine(tickX, frame.centerY() - tickHalf,
                    tickX, frame.centerY() + tickHalf, paint);
        }
    }

    private float edgeBreath() {
        return reduceMotion ? 1f : 0.5f - 0.5f * (float) Math.cos(edgePhase * 2.0 * Math.PI);
    }

    private void drawEdgeGlow(Canvas canvas, float alpha) {
        float breath = edgeBreath();
        shaded.setShader(edgeShader);
        shaded.setAlpha(Math.round(alpha * (0.45f + 0.55f * breath) * 255f));
        canvas.drawRect(frame, shaded);
    }

    private void drawEdgeChevrons(Canvas canvas, float alpha) {
        float breath = edgeBreath();
        // Just past the thumb, which is resting against the edge and would hide them.
        float size = 6f * density;
        float left = thumb.right + (10f - 3f * breath) * density;
        float cy = frame.centerY();
        chevrons.reset();
        for (int i = 0; i < 2; i++) {
            float start = left + i * 7f * density;
            chevrons.moveTo(start + size, cy - size);
            chevrons.lineTo(start, cy);
            chevrons.lineTo(start + size, cy + size);
        }
        stroke(foreground, alpha * (0.6f + 0.4f * breath), 2f * density);
        canvas.drawPath(chevrons, paint);
    }

    /** A ring bursting out of the Backspace key at the moment the scrubber takes over. */
    private void drawActivationRipple(Canvas canvas) {
        float t = time / 0.75f;
        if (exiting || reduceMotion || t >= 1f) {
            return;
        }
        float eased = 1f - (1f - t) * (1f - t);
        float reach = lerp(origin.height() * 0.3f, origin.height() * 1.6f, eased);
        canvas.save();
        canvas.clipRect(curtain);
        fill(accent, 0.20f * (1f - t));
        canvas.drawCircle(origin.centerX(), origin.centerY(), reach, paint);
        stroke(accent, 0.85f * (1f - t), 2.5f * density);
        canvas.drawCircle(origin.centerX(), origin.centerY(), reach, paint);
        canvas.restore();
    }

    private void drawThumb(Canvas canvas, float x, float half, float radius, float alpha) {
        float pop = exiting || reduceMotion ? 1f : popScale(time);
        float bounce = 1f + 0.08f * (float) Math.sin(Math.PI * clamp01(kick));
        float scale = pop * bounce;
        float inset = 2.5f * density;
        thumb.set(x - half, frame.top + inset, x + half, frame.bottom - inset);
        float corner = Math.max(0f, Math.min(thumb.height() / 2f, radius - inset));

        canvas.save();
        canvas.clipRect(curtain);
        canvas.scale(scale, scale, thumb.centerX(), thumb.centerY());
        paint.setStyle(Paint.Style.FILL);
        for (int layer = 2; layer >= 1; layer--) {
            scratch.set(thumb);
            scratch.inset(-layer * density, -layer * density);
            scratch.offset(0f, 1.5f * density);
            fill(Color.BLACK, 0.11f * alpha);
            canvas.drawRoundRect(scratch, corner + layer * density, corner + layer * density, paint);
        }
        if (kick > 0f && kick < 1f) {
            float glow = 1f - kick;
            scratch.set(thumb);
            scratch.inset(-3f * density * kick, -3f * density * kick);
            stroke(accent, 0.8f * glow * alpha, 2f * density);
            canvas.drawRoundRect(scratch, corner + 3f * density, corner + 3f * density, paint);
        }
        shaded.setShader(thumbShader);
        shaded.setAlpha(Math.round(alpha * 255f));
        canvas.drawRoundRect(thumb, corner, corner, shaded);
        stroke(Color.WHITE, 0.38f * alpha, density);
        scratch.set(thumb);
        scratch.inset(0.5f * density, 0.5f * density);
        canvas.drawRoundRect(scratch, corner, corner, paint);
        drawBackspaceGlyph(canvas, thumb.centerX(), thumb.centerY(), alpha);
        canvas.restore();
    }

    private void drawBadge(Canvas canvas, float alpha) {
        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(13f * density);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
        float width = Math.max(26f * density, paint.measureText(badgeText) + 14f * density);
        // Clear of the thumb even at the top of its activation pop and detent bounce.
        float gap = 6f * density + thumb.width() * 0.07f + (edgeActive ? 22f * density : 0f);
        layoutBadge(frame, thumb, width, 22f * density, gap, badge);
        if (!badge.isEmpty()) {
            float corner = badge.height() / 2f;
            fill(dark ? 0xFF0E1116 : Color.WHITE, alpha);
            canvas.drawRoundRect(badge, corner, corner, paint);
            stroke(blend(accent, WARNING, clamp01(stagedCount / (float) FULL_HEAT_COUNT)),
                    0.9f * alpha, density);
            canvas.drawRoundRect(badge, corner, corner, paint);
            fill(foreground, alpha);
            canvas.drawText(badgeText, badge.centerX(),
                    badge.centerY() - (paint.ascent() + paint.descent()) / 2f, paint);
        }
        paint.setTypeface(null);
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
        float k = 3f * density;
        float center = cx + 2f * density;
        glyph.moveTo(center - k, cy - k);
        glyph.lineTo(center + k, cy + k);
        glyph.moveTo(center - k, cy + k);
        glyph.lineTo(center + k, cy - k);
        stroke(glyphColor, alpha, 1.9f * density);
        canvas.drawPath(glyph, paint);
    }

    private void fill(int color, float alpha) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        paint.setAlpha(Math.round(clamp01(alpha) * Color.alpha(color)));
    }

    private void stroke(int color, float alpha, float width) {
        fill(color, alpha);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    /** Puts the chip right of the thumb, or left of it when the right side is too narrow. */
    static void layoutBadge(
            RectF track, RectF thumb, float width, float height, float gap, RectF out) {
        float edge = gap / 2f;
        float left;
        if (thumb.right + gap + width <= track.right - edge) {
            left = thumb.right + gap;
        } else if (thumb.left - gap - width >= track.left + edge) {
            left = thumb.left - gap - width;
        } else {
            out.setEmpty();
            return;
        }
        float top = track.centerY() - height / 2f;
        out.set(left, top, left + width, top + height);
    }

    /** 1 under the thumb, easing along a cosine bell to 0 at {@code radius}. */
    static float waveFactor(float distance, float radius) {
        if (distance >= radius) {
            return 0f;
        }
        return 0.5f + 0.5f * (float) Math.cos(Math.PI * distance / radius);
    }

    static float tickHalfHeight(float trackHeight, boolean major, float wave) {
        float base = trackHeight * (major ? 0.20f : 0.10f);
        return base + wave * (trackHeight * 0.38f - base);
    }

    /** Ease-out with a slight overshoot past 1. */
    static float overshoot(float t) {
        float u = clamp01(t) - 1f;
        return 1f + u * u * (2.2f * u + 1.2f);
    }

    /** How far the track has opened from the Backspace key; it starts after the pop. */
    static float unfurl(float t) {
        return overshoot((t - 0.08f) / 0.92f);
    }

    static float curtainAlpha(float t) {
        return clamp01(t / 0.4f);
    }

    static float popScale(float t) {
        return t >= 0.6f ? 1f : 1f + 0.12f * (float) Math.sin(Math.PI * clamp01(t / 0.6f));
    }

    /** Ticks appear one after another from the right ({@code 0}) to the left ({@code 1}). */
    static float cascade(float t, float distanceFraction) {
        return clamp01((t - 0.15f - 0.6f * clamp01(distanceFraction)) / 0.25f);
    }

    /**
     * Paints what sits behind the keys into an opaque bitmap the size of the row: the backgrounds
     * of the keyboard and its parents, over the colour seen between keys (some themes draw the
     * background in a sibling view).
     */
    private static Bitmap renderBackdrop(
            ViewGroup host, Rect row, List<Rect> rowKeys, boolean darkHint) {
        if (row.width() <= 0 || row.height() <= 0) {
            return null;
        }
        try {
            Bitmap bitmap = Bitmap.createBitmap(row.width(), row.height(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(sampleGapColor(host, rowKeys, darkHint));
            drawBackgrounds(canvas, host, row);
            return bitmap;
        } catch (Throwable t) {
            RamblerLog.w("Scrubber", "backdrop failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    private static void drawBackgrounds(Canvas canvas, View host, Rect row) {
        List<View> chain = new ArrayList<View>();
        List<int[]> offsets = new ArrayList<int[]>();
        View view = host;
        int x = row.left;
        int y = row.top;
        for (int depth = 0; view != null && depth < 8; depth++) {
            chain.add(view);
            offsets.add(new int[] {x, y});
            x += view.getLeft() - (view.getParent() instanceof View p ? p.getScrollX() : 0);
            y += view.getTop() - (view.getParent() instanceof View p ? p.getScrollY() : 0);
            view = view.getParent() instanceof View parent ? parent : null;
        }
        for (int i = chain.size() - 1; i >= 0; i--) {
            Drawable background = chain.get(i).getBackground();
            if (background == null) {
                continue;
            }
            int save = canvas.save();
            try {
                canvas.translate(-offsets.get(i)[0], -offsets.get(i)[1]);
                background.draw(canvas);
            } catch (Throwable ignored) {
                // A hardware bitmap can't draw here; the colour underneath stays.
            }
            canvas.restoreToCount(save);
        }
    }

    /** The most common opaque colour at the corners of the row's keys, outside their caps. */
    private static int sampleGapColor(ViewGroup host, List<Rect> rowKeys, boolean darkHint) {
        int fallback = darkHint ? FALLBACK_DARK_SURFACE : FALLBACK_LIGHT_SURFACE;
        try {
            View root = RamblerWidgetThemeHelper.findCompositeDrawRoot(host);
            int[] hostAt = new int[2];
            int[] rootAt = new int[2];
            host.getLocationInWindow(hostAt);
            root.getLocationInWindow(rootAt);
            Bitmap pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(pixel);
            List<Integer> colors = new ArrayList<Integer>();
            for (int i = 0; i < rowKeys.size() && colors.size() < 8; i++) {
                Rect key = rowKeys.get(i);
                pixel.eraseColor(Color.TRANSPARENT);
                int save = canvas.save();
                canvas.translate(-(hostAt[0] - rootAt[0] + key.left + 1),
                        -(hostAt[1] - rootAt[1] + key.top + 1));
                root.draw(canvas);
                canvas.restoreToCount(save);
                int color = pixel.getPixel(0, 0);
                if (Color.alpha(color) >= 250) {
                    colors.add(color);
                }
            }
            pixel.recycle();
            int best = fallback;
            int bestCount = 0;
            for (Integer color : colors) {
                int count = 0;
                for (Integer other : colors) {
                    if (color.intValue() == other.intValue()) {
                        count++;
                    }
                }
                if (count > bestCount) {
                    best = color;
                    bestCount = count;
                }
            }
            return best;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int resolveAccent(Context context, boolean dark) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                return context.getColor(dark
                        ? android.R.color.system_accent1_200
                        : android.R.color.system_accent1_600);
            } catch (Throwable ignored) {
                // Fall back to the static accent.
            }
        }
        return dark ? DARK_ACCENT : LIGHT_ACCENT;
    }

    static boolean areAnimatorsEnabled() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || ValueAnimator.areAnimatorsEnabled();
    }

    static boolean isReduceMotion(Context context) {
        if (!areAnimatorsEnabled()) {
            return true;
        }
        try {
            return Settings.Global.getFloat(context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) <= 0.01f;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static ValueAnimator linear(long duration) {
        ValueAnimator out = ValueAnimator.ofFloat(0f, 1f);
        out.setDuration(duration);
        out.setInterpolator(new LinearInterpolator());
        return out;
    }

    private static int blend(int from, int to, float ratio) {
        float r = clamp01(ratio);
        return Color.rgb(
                Math.round(lerp(Color.red(from), Color.red(to), r)),
                Math.round(lerp(Color.green(from), Color.green(to), r)),
                Math.round(lerp(Color.blue(from), Color.blue(to), r)));
    }

    private static int withAlpha(int color, float alpha) {
        return (color & 0x00FFFFFF) | (Math.round(clamp01(alpha) * 255f) << 24);
    }

    private static float lerp(float from, float to, float t) {
        return from + (to - from) * t;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float clamp01(float value) {
        return clamp(value, 0f, 1f);
    }

    boolean isReduceMotionForTesting() {
        return reduceMotion;
    }

    int curtainPixelForTesting(int x, int y) {
        return curtainBitmap.getPixel(x, y);
    }

    @Override
    public void setAlpha(int alpha) {
        // Alpha follows the enter and exit animations.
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
