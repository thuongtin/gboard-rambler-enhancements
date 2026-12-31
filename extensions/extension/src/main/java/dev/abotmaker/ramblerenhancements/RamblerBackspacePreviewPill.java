package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StrikethroughSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;
import android.widget.TextView;

/**
 * Touch-through pill above the keyboard showing the text around the cursor, with the part that
 * releasing would delete struck through. Only created for non-sensitive fields.
 */
final class RamblerBackspacePreviewPill {
    static final int STAGED_TEXT_COLOR = 0xFF8A8F98;
    static final int STAGED_TINT_COLOR = 0x33FF5449;
    static final int STAGED_STRIKE_COLOR = 0xFFFF5449;

    private static final int KEPT_CHARS = 40;
    private static final int STAGED_HEAD_CHARS = 40;
    private static final int STAGED_TAIL_CHARS = 40;
    private static final int AFTER_CHARS = 20;

    private final View anchor;
    private final TextView text;
    private PopupWindow popup;

    private RamblerBackspacePreviewPill(View anchor) {
        this.anchor = anchor;
        Context context = anchor.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        int control = RamblerWidgetThemeHelper.resolveControlColor(anchor);
        boolean dark = control == 0
                || RamblerWidgetThemeHelper.relativeLuminance(control) >= 0.45;
        text = new StruckTextView(context);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        text.setTextColor(control != 0 ? control : (dark ? 0xFFF2F4F8 : 0xFF181B22));
        text.setMaxLines(3);
        int h = Math.round(14f * density);
        int v = Math.round(9f * density);
        text.setPadding(h, v, h, v);
        GradientDrawable background = new GradientDrawable();
        background.setColor(dark ? 0xF22B2E36 : 0xF7FFFFFF);
        background.setCornerRadius(18f * density);
        text.setBackground(background);
    }

    /** Returns null when another Rambler surface already occupies the space above the keyboard. */
    static RamblerBackspacePreviewPill create(View anchor) {
        if (RamblerLivePreviewOverlay.isShowing() || RamblerPostDictationUndoChip.isShowing()) {
            return null;
        }
        return new RamblerBackspacePreviewPill(anchor);
    }

    void update(String before, int stagedLength, String after) {
        if (RamblerLivePreviewOverlay.isShowing() || RamblerPostDictationUndoChip.isShowing()) {
            dismiss();
            return;
        }
        text.setText(format(before, stagedLength, after));
        try {
            show();
        } catch (Throwable ignored) {
            // The preview is optional; the selection in the field still shows the range.
            popup = null;
        }
    }

    private void show() {
        float density = anchor.getResources().getDisplayMetrics().density;
        int width = Math.max(1, Math.round(anchor.getWidth() - 24f * density));
        text.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int pillWidth = text.getMeasuredWidth();
        int pillHeight = text.getMeasuredHeight();
        int[] location = new int[2];
        anchor.getLocationInWindow(location);
        int x = location[0] + (anchor.getWidth() - pillWidth) / 2;
        // Clear the suggestion strip that sits between the keys and the app.
        int y = location[1] - pillHeight - Math.round(56f * density);
        if (popup == null) {
            if (anchor.getWindowToken() == null) {
                return;
            }
            PopupWindow window = new PopupWindow(
                    text, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, false);
            window.setTouchable(false);
            window.setFocusable(false);
            window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            window.setClippingEnabled(false);
            window.setAnimationStyle(0);
            window.setWidth(pillWidth);
            window.setHeight(pillHeight);
            window.showAtLocation(anchor, Gravity.TOP | Gravity.LEFT, x, y);
            popup = window;
        } else {
            popup.update(x, y, pillWidth, pillHeight);
        }
    }

    void dismiss() {
        PopupWindow window = popup;
        popup = null;
        if (window != null) {
            try {
                window.dismiss();
            } catch (Throwable ignored) {
                // The keyboard window may already be gone.
            }
        }
    }

    CharSequence textForTesting() {
        return text.getText();
    }

    static CharSequence format(String before, int stagedLength, String after) {
        int split = before.length() - stagedLength;
        String kept = before.substring(0, split);
        String staged = before.substring(split);
        SpannableStringBuilder out = new SpannableStringBuilder();
        if (kept.length() > KEPT_CHARS) {
            int from = safeStart(kept, kept.length() - KEPT_CHARS);
            out.append('…').append(oneLine(kept.substring(from)));
        } else {
            out.append(oneLine(kept));
        }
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
            int flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
            out.setSpan(new ForegroundColorSpan(STAGED_TEXT_COLOR), start, end, flags);
            out.setSpan(new BackgroundColorSpan(STAGED_TINT_COLOR), start, end, flags);
            out.setSpan(new StrikethroughSpan(), start, end, flags);
        }
        out.append('|');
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

    /** Draws the red strike line over the gray, struck-through range. */
    private static final class StruckTextView extends TextView {
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);

        StruckTextView(Context context) {
            super(context);
            line.setColor(STAGED_STRIKE_COLOR);
            line.setStrokeWidth(1.5f * context.getResources().getDisplayMetrics().density);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            CharSequence value = getText();
            Layout layout = getLayout();
            if (layout == null || !(value instanceof Spanned spanned)) {
                return;
            }
            for (StrikethroughSpan span
                    : spanned.getSpans(0, spanned.length(), StrikethroughSpan.class)) {
                int start = spanned.getSpanStart(span);
                int end = spanned.getSpanEnd(span);
                for (int i = layout.getLineForOffset(start);
                        i <= layout.getLineForOffset(end); i++) {
                    float from = i == layout.getLineForOffset(start)
                            ? layout.getPrimaryHorizontal(start) : layout.getLineLeft(i);
                    float to = i == layout.getLineForOffset(end)
                            ? layout.getPrimaryHorizontal(end) : layout.getLineRight(i);
                    float y = getTotalPaddingTop() + layout.getLineBaseline(i)
                            - getTextSize() * 0.3f;
                    canvas.drawLine(getTotalPaddingLeft() + from, y,
                            getTotalPaddingLeft() + to, y, line);
                }
            }
        }
    }
}
