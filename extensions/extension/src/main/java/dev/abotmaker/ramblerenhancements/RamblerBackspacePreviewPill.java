package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.ReplacementSpan;
import android.text.style.StrikethroughSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

/**
 * Touch-through pill above the keyboard showing the text around the cursor: a caret where the
 * deletion would start, the part that releasing would delete struck through, and how much of it
 * there is. Only created for non-sensitive fields.
 */
final class RamblerBackspacePreviewPill {
    static final int STAGED_TEXT_COLOR = 0xFF8A8F98;
    static final int STAGED_TINT_COLOR = 0x3DFF5449;
    static final int STAGED_STRIKE_COLOR = 0xFFFF453A;
    static final long ENTER_MS = 200L;
    static final long EXIT_MS = 150L;

    private static final int KEPT_CHARS = 40;
    private static final int STAGED_HEAD_CHARS = 40;
    private static final int STAGED_TAIL_CHARS = 40;
    private static final int AFTER_CHARS = 20;
    /** Room around the pill, inside the window, for its shadow and pop-in travel. */
    private static final float MARGIN_DP = 14f;

    private final View anchor;
    private final float density;
    private final int accent;
    private final FrameLayout window;
    private final LinearLayout pill;
    private final TextView text;
    private final TextView badge;
    private PopupWindow popup;

    private RamblerBackspacePreviewPill(View anchor) {
        this.anchor = anchor;
        Context context = anchor.getContext();
        density = context.getResources().getDisplayMetrics().density;
        int control = RamblerWidgetThemeHelper.resolveControlColor(anchor);
        boolean dark = control == 0
                || RamblerWidgetThemeHelper.relativeLuminance(control) >= 0.45;
        accent = dark ? 0xFF9AC0FF : 0xFF1A73E8;
        int foreground = control != 0 ? control : (dark ? 0xFFF2F4F8 : 0xFF181B22);

        text = new StruckTextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        text.setTextColor(foreground);
        text.setMaxLines(3);

        badge = new TextView(context);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(dark ? 0xFFFFB4AD : 0xFFB3261E);
        badge.setPadding(px(8f), px(2f), px(8f), px(2f));
        GradientDrawable chip = new GradientDrawable();
        chip.setColor(STAGED_TINT_COLOR);
        chip.setCornerRadius(px(10f));
        badge.setBackground(chip);
        badge.setVisibility(View.GONE);

        pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(px(16f), px(10f), px(12f), px(10f));
        GradientDrawable background = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                dark ? new int[] {0xFF343842, 0xFF272A31} : new int[] {0xFFFFFFFF, 0xFFF4F6FA});
        background.setCornerRadius(px(22f));
        background.setStroke(Math.max(1, px(1f)), dark ? 0x33FFFFFF : 0x1F000000);
        pill.setBackground(background);
        pill.setElevation(px(6f));
        pill.addView(text, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeParams.setMarginStart(px(10f));
        pill.addView(badge, badgeParams);

        window = new FrameLayout(context);
        window.setClipChildren(false);
        window.setClipToPadding(false);
        int margin = px(MARGIN_DP);
        window.setPadding(margin, margin, margin, margin);
        window.addView(pill, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL));
    }

    /** Returns null when another Rambler surface already occupies the space above the keyboard. */
    static RamblerBackspacePreviewPill create(View anchor) {
        if (isSpaceTaken()) {
            return null;
        }
        return new RamblerBackspacePreviewPill(anchor);
    }

    private static boolean isSpaceTaken() {
        return RamblerLivePreviewOverlay.isShowing() || RamblerPostDictationUndoChip.isShowing();
    }

    /** {@code count} is the number of marked characters or words. */
    void update(String before, int stagedLength, String after, int count) {
        if (isSpaceTaken()) {
            dismiss();
            return;
        }
        text.setText(format(before, stagedLength, after, accent, density));
        badge.setText(count > 0 ? "\u2212" + count : "");
        badge.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        try {
            show();
        } catch (Throwable ignored) {
            // The preview is optional; the selection in the field still shows the range.
            popup = null;
        }
    }

    private void show() {
        int width = Math.max(1, Math.round(anchor.getWidth() - 24f * density)) + 2 * px(MARGIN_DP);
        int unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        // The badge keeps its room; the text wraps in what is left.
        badge.measure(unspecified, unspecified);
        int reserved = badge.getVisibility() == View.GONE
                ? 0 : badge.getMeasuredWidth() + px(10f);
        text.setMaxWidth(Math.max(1,
                width - 2 * px(MARGIN_DP) - pill.getPaddingLeft() - pill.getPaddingRight()
                        - reserved));
        window.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST), unspecified);
        int windowWidth = window.getMeasuredWidth();
        int windowHeight = window.getMeasuredHeight();
        int[] location = new int[2];
        anchor.getLocationInWindow(location);
        int x = location[0] + (anchor.getWidth() - windowWidth) / 2;
        // Clear the suggestion strip that sits between the keys and the app.
        int y = location[1] - windowHeight + px(MARGIN_DP) - Math.round(56f * density);
        if (popup == null) {
            if (anchor.getWindowToken() == null) {
                return;
            }
            PopupWindow created = new PopupWindow(
                    window, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, false);
            created.setTouchable(false);
            created.setFocusable(false);
            created.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            created.setClippingEnabled(false);
            created.setAnimationStyle(0);
            created.setWidth(windowWidth);
            created.setHeight(windowHeight);
            created.showAtLocation(anchor, Gravity.TOP | Gravity.LEFT, x, y);
            popup = created;
            popIn();
        } else {
            popup.update(x, y, windowWidth, windowHeight);
        }
    }

    private void popIn() {
        if (RamblerBackspaceScrubberOverlay.isReduceMotion(anchor.getContext())) {
            return;
        }
        pill.setAlpha(0f);
        pill.setScaleX(0.94f);
        pill.setScaleY(0.94f);
        pill.setTranslationY(px(12f));
        pill.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(ENTER_MS)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .start();
    }

    /** Shrinks and fades away after the finger lifts. */
    void fadeOut() {
        if (popup == null || RamblerBackspaceScrubberOverlay.isReduceMotion(anchor.getContext())) {
            dismiss();
            return;
        }
        pill.animate().cancel();
        pill.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f)
                .setDuration(EXIT_MS)
                .start();
        // Not tied to the animation, which stalls if the keyboard window goes away first.
        pill.postDelayed(this::dismiss, EXIT_MS);
    }

    /** Removes the pill at once. */
    void dismiss() {
        PopupWindow shown = popup;
        popup = null;
        if (shown != null) {
            try {
                shown.dismiss();
            } catch (Throwable ignored) {
                // The keyboard window may already be gone.
            }
        }
    }

    private int px(float dp) {
        return Math.round(dp * density);
    }

    CharSequence textForTesting() {
        return text.getText();
    }

    CharSequence badgeForTesting() {
        return badge.getVisibility() == View.VISIBLE ? badge.getText() : null;
    }

    boolean isShowingForTesting() {
        return popup != null;
    }

    static CharSequence format(
            String before, int stagedLength, String after, int accent, float density) {
        int split = before.length() - stagedLength;
        String kept = before.substring(0, split);
        String staged = before.substring(split);
        int flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
        SpannableStringBuilder out = new SpannableStringBuilder();
        if (kept.length() > KEPT_CHARS) {
            int from = safeStart(kept, kept.length() - KEPT_CHARS);
            out.append('…').append(oneLine(kept.substring(from)));
        } else {
            out.append(oneLine(kept));
        }
        out.append('|');
        out.setSpan(new CaretSpan(accent, density), out.length() - 1, out.length(), flags);
        int start = out.length();
        if (staged.length() > STAGED_HEAD_CHARS + STAGED_TAIL_CHARS) {
            out.append(oneLine(staged.substring(0, safeStart(staged, STAGED_HEAD_CHARS))));
            out.append('…');
            out.append(oneLine(staged.substring(
                    safeStart(staged, staged.length() - STAGED_TAIL_CHARS))));
        } else {
            out.append(oneLine(staged));
        }
        int end = out.length();
        if (end > start) {
            out.setSpan(new ForegroundColorSpan(STAGED_TEXT_COLOR), start, end, flags);
            out.setSpan(new StrikethroughSpan(), start, end, flags);
        }
        if (after.length() > AFTER_CHARS) {
            out.append(oneLine(after.substring(0, safeStart(after, AFTER_CHARS)))).append('…');
        } else {
            out.append(oneLine(after));
        }
        return out;
    }

    /** Never start or end an excerpt between the two halves of a surrogate pair. */
    private static int safeStart(String value, int index) {
        return index > 0 && index < value.length() && Character.isLowSurrogate(value.charAt(index))
                ? index - 1
                : index;
    }

    private static String oneLine(String value) {
        return value.replace('\n', ' ');
    }

    /** An accent bar between the kept text and the marked text. */
    static final class CaretSpan extends ReplacementSpan {
        private final int color;
        private final float density;

        CaretSpan(int color, float density) {
            this.color = color;
            this.density = density;
        }

        @Override
        public int getSize(Paint paint, CharSequence value, int start, int end,
                Paint.FontMetricsInt metrics) {
            if (metrics != null) {
                paint.getFontMetricsInt(metrics);
            }
            return Math.round(5f * density);
        }

        @Override
        public void draw(Canvas canvas, CharSequence value, int start, int end, float x,
                int top, int y, int bottom, Paint paint) {
            int previous = paint.getColor();
            paint.setColor(color);
            float left = x + 1.25f * density;
            canvas.drawRoundRect(left, y + paint.ascent(), left + 2.5f * density,
                    y + paint.descent(), 1.25f * density, 1.25f * density, paint);
            paint.setColor(previous);
        }
    }

    /** Draws a rounded red tint behind the marked range and a red line through it. */
    private static final class StruckTextView extends TextView {
        private final Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();

        StruckTextView(Context context) {
            super(context);
            tint.setColor(STAGED_TINT_COLOR);
            line.setColor(STAGED_STRIKE_COLOR);
            line.setStrokeWidth(2.2f * context.getResources().getDisplayMetrics().density);
            line.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            drawMarks(canvas, false);
            super.onDraw(canvas);
            drawMarks(canvas, true);
        }

        private void drawMarks(Canvas canvas, boolean strike) {
            CharSequence value = getText();
            Layout layout = getLayout();
            if (layout == null || !(value instanceof Spanned spanned)) {
                return;
            }
            float corner = 4f * getResources().getDisplayMetrics().density;
            for (StrikethroughSpan span
                    : spanned.getSpans(0, spanned.length(), StrikethroughSpan.class)) {
                int start = spanned.getSpanStart(span);
                int end = spanned.getSpanEnd(span);
                int firstLine = layout.getLineForOffset(start);
                int lastLine = layout.getLineForOffset(end);
                for (int i = firstLine; i <= lastLine; i++) {
                    float from = getTotalPaddingLeft() + (i == firstLine
                            ? layout.getPrimaryHorizontal(start) : layout.getLineLeft(i));
                    float to = getTotalPaddingLeft() + (i == lastLine
                            ? layout.getPrimaryHorizontal(end) : layout.getLineRight(i));
                    if (strike) {
                        float y = getTotalPaddingTop() + layout.getLineBaseline(i)
                                - getTextSize() * 0.3f;
                        canvas.drawLine(from, y, to, y, line);
                    } else {
                        box.set(Math.min(from, to), getTotalPaddingTop() + layout.getLineTop(i),
                                Math.max(from, to), getTotalPaddingTop() + layout.getLineBottom(i));
                        canvas.drawRoundRect(box, corner, corner, tint);
                    }
                }
            }
        }
    }
}
