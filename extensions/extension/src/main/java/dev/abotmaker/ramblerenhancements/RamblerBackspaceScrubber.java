package dev.abotmaker.ramblerenhancements;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Rect;
import android.icu.text.BreakIterator;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Bidirectional Backspace Scrubber: hold (or swipe left from) Backspace, then drag left to mark
 * text for deletion and drag back right to unmark it. Nothing is deleted until the finger lifts.
 *
 * <p>Marking uses {@link InputConnection#setSelection} only, so the target app's rich text is never
 * rewritten. Stock Gboard receives the initial {@code ACTION_DOWN} (a plain tap stays untouched)
 * and exactly one synthetic {@code ACTION_CANCEL} when the scrubber takes over.</p>
 */
public final class RamblerBackspaceScrubber {
    static final String STOCK_DISPATCH_METHOD = "morpheRamblerStockDispatchTouch";
    static final long HOLD_DELAY_MS = 280L;
    static final long SWIPE_ARM_WINDOW_MS = 350L;
    static final long EDGE_SCROLL_INTERVAL_MS = 120L;
    static final int MAX_CONTEXT_CHARS = 250;
    /** How far back to look for where a run of flag letters starts. */
    private static final int MAX_PARITY_CHARS = 8192;

    private static final float SWIPE_THRESHOLD_DP = 12f;
    private static final float HOLD_SLOP_DP = 12f;
    private static final float EDGE_ZONE_DP = 16f;
    private static final float MIN_DETENT_DP = 10f;
    private static final float MAX_DETENT_DP = 18f;
    private static final float ROW_BLEED_DP = 2f;
    /** Rows wider than this (tablets) use a fixed detent so marking stays quick. */
    private static final float WIDE_ROW_DP = 480f;
    private static final float WIDE_DETENT_DP = 14f;
    private static final float BODY_MIN_HEIGHT_DP = 96f;
    private static final int PREVIEW_AFTER_CHARS = 40;

    private static final String SOFT_KEY_VIEW_CLASS =
            "com.google.android.libraries.inputmethod.widgets.SoftKeyView";
    private static final String WIDGET_KEYBOARD_CLASS =
            "com.google.android.libraries.inputmethod.companionwidget.widget.WidgetSoftKeyboardView";
    private static final String[] BACKSPACE_DESCRIPTIONS = {
            "delete", "backspace", "xóa", "xoá", "удалить", "удаление", "видалити",
            "видалення", "刪除", "删除"
    };

    private enum State { IDLE, ARMED, SCRUBBING, SWALLOW }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static State state = State.IDLE;
    private static Session session;

    private static InputConnection inputConnectionOverrideForTesting;
    private static EditorInfo editorInfoOverrideForTesting;

    private RamblerBackspaceScrubber() {
    }

    /** One gesture, from the touch on Backspace until it is committed or dropped. */
    private static final class Session {
        WeakReference<ViewGroup> host;
        View.OnAttachStateChangeListener detachGuard;
        boolean swipeMode;
        boolean wordUnit;
        int pointerId;
        float density;
        float downX;
        float downY;
        float lastX;
        MotionEvent lastEvent;
        final Rect backspace = new Rect();
        /** The whole key row, both halves of a split keyboard included. */
        final Rect track = new Rect();
        final List<Rect> rowKeys = new ArrayList<Rect>();
        boolean deleted;

        Runnable holdTimer;
        Runnable edgeTimer;

        InputConnection ic;
        String before;
        String after;
        int anchor;
        /** UTF-16 lengths reachable from the cursor, ascending, starting with 0. */
        int[] offsets;
        int[] wordOffsets;
        int staged;
        float originX;
        float detentPx;
        int lastPos;

        RamblerBackspaceScrubberOverlay overlay;
        RamblerBackspacePreviewPill pill;
    }

    /**
     * Called for every touch on a Gboard {@code SoftKeyboardView}. Returns true when the event
     * belongs to the scrubber and must not reach the stock keyboard.
     */
    public static boolean onKeyboardTouchEvent(ViewGroup keyboardView, MotionEvent event) {
        if (keyboardView == null || event == null) {
            return false;
        }
        try {
            return handle(keyboardView, event);
        } catch (Throwable t) {
            boolean consuming = state == State.SCRUBBING || state == State.SWALLOW;
            RamblerLog.w("Scrubber", "touch handling failed: " + t.getClass().getSimpleName());
            abort(consuming);
            return consuming;
        }
    }

    private static boolean handle(ViewGroup host, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            abort(false);
            arm(host, event);
            return false;
        }
        Session s = session;
        if (state == State.SWALLOW) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                state = State.IDLE;
            }
            return true;
        }
        if (s == null || s.host.get() != host) {
            return false;
        }
        if (state == State.ARMED) {
            return handleArmed(s, event, action);
        }
        if (state == State.SCRUBBING) {
            handleScrubbing(s, event, action);
            return true;
        }
        return false;
    }

    private static boolean handleArmed(Session s, MotionEvent event, int action) {
        if (action != MotionEvent.ACTION_MOVE) {
            // A lift, a cancel or a second finger: this is ordinary typing.
            abort(false);
            return false;
        }
        int index = event.findPointerIndex(s.pointerId);
        if (index < 0) {
            abort(false);
            return false;
        }
        float dx = event.getX(index) - s.downX;
        float dy = event.getY(index) - s.downY;
        s.lastX = event.getX(index);
        remember(s, event);
        if (s.swipeMode) {
            if (dx <= -SWIPE_THRESHOLD_DP * s.density && Math.abs(dx) > Math.abs(dy)) {
                if (activate(s, s.downX)) {
                    update(s, s.lastX);
                    return true;
                }
                abort(false);
            }
        } else if (Math.hypot(dx, dy) > HOLD_SLOP_DP * s.density) {
            abort(false);
        }
        return false;
    }

    private static void handleScrubbing(Session s, MotionEvent event, int action) {
        int index = event.findPointerIndex(s.pointerId);
        switch (action) {
            case MotionEvent.ACTION_MOVE:
                if (index >= 0) {
                    s.lastX = event.getX(index);
                    update(s, s.lastX);
                }
                break;
            case MotionEvent.ACTION_UP:
                if (index >= 0) {
                    update(s, event.getX(index));
                }
                commit(s);
                end(false, true);
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) == s.pointerId) {
                    commit(s);
                    end(true, true);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                restoreSelection(s);
                end(false, false);
                break;
            default:
                break;
        }
    }

    private static void arm(ViewGroup host, MotionEvent event) {
        if (!RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS) {
            return;
        }
        Context context = host.getContext();
        if (context == null
                || !RamblerEnhancementsSettings.readBackspaceScrubberEnabled(context)) {
            return;
        }
        float density = Math.max(1f, context.getResources().getDisplayMetrics().density);
        if (host.getHeight() <= BODY_MIN_HEIGHT_DP * density
                || WIDGET_KEYBOARD_CLASS.equals(host.getClass().getName())) {
            return;
        }
        List<View> keys = new ArrayList<View>();
        collectKeys(host, keys);
        Rect backspace = null;
        Rect rect = new Rect();
        int x = Math.round(event.getX());
        int y = Math.round(event.getY());
        for (View key : keys) {
            boundsIn(host, key, rect);
            if (rect.contains(x, y) && isBackspaceKey(key)) {
                backspace = new Rect(rect);
                break;
            }
        }
        if (backspace == null || !isAllowedNow(host)) {
            return;
        }

        final Session s = new Session();
        s.host = new WeakReference<ViewGroup>(host);
        s.density = density;
        s.swipeMode = RamblerEnhancementsSettings.BACKSPACE_SCRUBBER_TRIGGER_SWIPE.equals(
                RamblerEnhancementsSettings.readBackspaceScrubberTrigger(context));
        s.wordUnit = RamblerEnhancementsSettings.BACKSPACE_SCRUBBER_UNIT_WORD.equals(
                RamblerEnhancementsSettings.readBackspaceScrubberUnit(context));
        s.pointerId = event.getPointerId(0);
        s.downX = event.getX();
        s.downY = event.getY();
        s.lastX = s.downX;
        s.backspace.set(backspace);
        computeRow(host, keys, backspace, density, s.track, s.rowKeys);
        remember(s, event);
        session = s;
        state = State.ARMED;

        s.holdTimer = new Runnable() {
            @Override
            public void run() {
                if (session != s || state != State.ARMED) {
                    return;
                }
                try {
                    if (s.swipeMode || !activate(s, s.lastX)) {
                        // In swipe mode a resting finger keeps Gboard's own auto-repeat.
                        abort(false);
                    }
                } catch (Throwable t) {
                    RamblerLog.w("Scrubber", "activation failed: " + t.getClass().getSimpleName());
                    abort(state == State.SCRUBBING);
                }
            }
        };
        MAIN.postDelayed(s.holdTimer, s.swipeMode ? SWIPE_ARM_WINDOW_MS : HOLD_DELAY_MS);
    }

    /** Takes the touch over from stock Gboard, or returns false and leaves everything alone. */
    private static boolean activate(Session s, float originX) {
        ViewGroup host = s.host.get();
        if (host == null || !isAllowedNow(host)) {
            return false;
        }
        InputConnection ic = currentInputConnection(host);
        Method stock = findStockDispatch(host.getClass());
        if (ic == null || stock == null || s.lastEvent == null) {
            return false;
        }
        ic.finishComposingText();
        ExtractedText extracted = ic.getExtractedText(new ExtractedTextRequest(), 0);
        if (extracted == null || extracted.startOffset < 0 || extracted.selectionStart < 0
                || extracted.selectionStart != extracted.selectionEnd) {
            return false;
        }
        int anchor = extracted.startOffset + extracted.selectionStart;
        CharSequence before = ic.getTextBeforeCursor(MAX_CONTEXT_CHARS, 0);
        if (before == null || before.length() == 0 || before.length() > anchor) {
            return false;
        }
        String window = before.toString();
        if (anchor > window.length()) {
            window = alignRegionalIndicators(ic, window, anchor);
            if (window.isEmpty()) {
                return false;
            }
        }
        CharSequence after = ic.getTextAfterCursor(PREVIEW_AFTER_CHARS, 0);

        MotionEvent cancel = MotionEvent.obtain(s.lastEvent);
        try {
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            stock.invoke(host, cancel);
        } catch (Throwable t) {
            // Without the cancel Gboard would keep deleting alongside us.
            return false;
        } finally {
            cancel.recycle();
        }

        // Let the tracker settle on the text as it is, so the deletion is not learned as a fix.
        RamblerLearnedFixesTracker.finishTracking();

        s.ic = ic;
        s.before = window;
        s.after = after == null ? "" : after.toString();
        s.anchor = anchor;
        boolean truncated = anchor > s.before.length();
        s.wordOffsets = wordOffsets(s.before, truncated);
        s.offsets = s.wordUnit ? s.wordOffsets : characterOffsets(s.before, truncated);
        s.originX = originX;
        s.detentPx = detentFor(s.track.width(), s.density);
        state = State.SCRUBBING;

        if (host.getParent() != null) {
            host.getParent().requestDisallowInterceptTouchEvent(true);
        }
        s.detachGuard = new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                // No-op.
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                abort(true);
            }
        };
        host.addOnAttachStateChangeListener(s.detachGuard);
        s.overlay = RamblerBackspaceScrubberOverlay.attach(
                host, s.track, s.backspace, s.rowKeys, s.originX, s.detentPx);
        s.pill = RamblerBackspacePreviewPill.create(host);
        render(s);
        RamblerDictationHaptics.playScrubberDetent(host.getContext());
        return true;
    }

    private static void update(Session s, float x) {
        int pos = (int) Math.floor((s.originX - x) / s.detentPx);
        int staged = s.staged + (pos - s.lastPos);
        s.lastPos = pos;
        if (x >= s.originX - s.detentPx / 2f) {
            // Travel to the right of the origin must not count as deletion on the way back.
            staged = 0;
            s.lastPos = 0;
        }
        setStaged(s, staged);
        if (s.overlay != null) {
            s.overlay.setThumbX(x);
        }
        updateEdgeScroll(s, x);
    }

    private static void setStaged(Session s, int staged) {
        int clamped = Math.max(0, Math.min(s.offsets.length - 1, staged));
        if (clamped == s.staged) {
            return;
        }
        s.staged = clamped;
        s.ic.setSelection(s.anchor - s.offsets[clamped], s.anchor);
        render(s);
        ViewGroup host = s.host.get();
        if (host != null) {
            RamblerDictationHaptics.playScrubberDetent(host.getContext());
        }
    }

    /** Holding the finger at the left edge keeps marking, one word at a time. */
    private static void updateEdgeScroll(final Session s, float x) {
        boolean atEdge = x <= s.track.left + EDGE_ZONE_DP * s.density && x < s.originX;
        if (s.overlay != null) {
            s.overlay.setEdgeActive(atEdge);
        }
        if (!atEdge) {
            stopEdgeScroll(s);
            return;
        }
        if (s.edgeTimer != null) {
            return;
        }
        s.edgeTimer = new Runnable() {
            @Override
            public void run() {
                if (session != s || state != State.SCRUBBING) {
                    return;
                }
                try {
                    stepToNextWord(s);
                    MAIN.postDelayed(this, EDGE_SCROLL_INTERVAL_MS);
                } catch (Throwable t) {
                    RamblerLog.w("Scrubber", "edge scroll failed: " + t.getClass().getSimpleName());
                    abort(true);
                }
            }
        };
        MAIN.postDelayed(s.edgeTimer, EDGE_SCROLL_INTERVAL_MS);
    }

    private static void stepToNextWord(Session s) {
        int current = s.offsets[s.staged];
        int target = current;
        for (int offset : s.wordOffsets) {
            if (offset > current) {
                target = offset;
                break;
            }
        }
        int index = s.staged;
        while (index < s.offsets.length - 1 && s.offsets[index] < target) {
            index++;
        }
        setStaged(s, index);
    }

    private static void stopEdgeScroll(Session s) {
        if (s.edgeTimer != null) {
            MAIN.removeCallbacks(s.edgeTimer);
            s.edgeTimer = null;
        }
    }

    private static void render(Session s) {
        if (s.overlay != null) {
            s.overlay.setStagedCount(s.staged);
        }
        if (s.pill != null) {
            s.pill.update(s.before, s.offsets[s.staged], s.after, s.staged);
        }
    }

    private static void commit(Session s) {
        if (s.staged <= 0) {
            restoreSelection(s);
            return;
        }
        ViewGroup host = s.host.get();
        int length = s.offsets[s.staged];
        if (host == null || currentInputConnection(host) != s.ic || !selectionMatches(s, length)) {
            RamblerLog.w("Scrubber", "editor changed during the gesture; nothing deleted");
            restoreSelection(s);
            return;
        }
        s.ic.beginBatchEdit();
        try {
            s.deleted = s.ic.commitText("", 1);
        } finally {
            s.ic.endBatchEdit();
        }
    }

    /** True only when the selection is provably the marked text at its marked position. */
    private static boolean selectionMatches(Session s, int length) {
        String expected = s.before.substring(s.before.length() - length);
        CharSequence selected = s.ic.getSelectedText(0);
        if (selected != null && !expected.contentEquals(selected)) {
            return false;
        }
        // The same text can occur elsewhere, so the position has to match too.
        ExtractedText now = s.ic.getExtractedText(new ExtractedTextRequest(), 0);
        if (now == null
                || now.startOffset < 0
                || now.startOffset + now.selectionStart != s.anchor - length
                || now.startOffset + now.selectionEnd != s.anchor) {
            return false;
        }
        if (selected != null) {
            return true;
        }
        return now.text != null
                && now.selectionStart >= 0
                && now.selectionEnd <= now.text.length()
                && expected.contentEquals(
                        now.text.subSequence(now.selectionStart, now.selectionEnd));
    }

    private static void restoreSelection(Session s) {
        if (s.ic != null && s.staged > 0) {
            s.ic.setSelection(s.anchor, s.anchor);
        }
    }

    /** Drops any gesture without deleting, for example when the keyboard leaves the field. */
    static void cancel() {
        abort(state == State.SCRUBBING);
    }

    private static void abort(boolean swallowRest) {
        Session s = session;
        if (s != null && state == State.SCRUBBING) {
            try {
                restoreSelection(s);
            } catch (Throwable t) {
                RamblerLog.w("Scrubber", "restore failed: " + t.getClass().getSimpleName());
            }
        }
        end(swallowRest, false);
    }

    /** {@code released} is true when the finger lifted, so the preview may fade out. */
    private static void end(boolean swallowRest, boolean released) {
        Session s = session;
        session = null;
        state = swallowRest ? State.SWALLOW : State.IDLE;
        if (s == null) {
            return;
        }
        if (s.holdTimer != null) {
            MAIN.removeCallbacks(s.holdTimer);
        }
        stopEdgeScroll(s);
        if (s.lastEvent != null) {
            s.lastEvent.recycle();
            s.lastEvent = null;
        }
        ViewGroup host = s.host.get();
        if (host != null && s.detachGuard != null) {
            host.removeOnAttachStateChangeListener(s.detachGuard);
        }
        if (s.overlay != null) {
            s.overlay.dismiss(s.deleted);
        }
        if (s.pill != null) {
            if (released) {
                s.pill.fadeOut();
            } else {
                s.pill.dismiss();
            }
        }
    }

    private static void remember(Session s, MotionEvent event) {
        if (s.lastEvent != null) {
            s.lastEvent.recycle();
        }
        s.lastEvent = MotionEvent.obtain(event);
    }

    static boolean isAllowedNow(ViewGroup host) {
        EditorInfo info = currentEditorInfo(host);
        if (info == null
                || info.inputType == InputType.TYPE_NULL
                || RamblerLearnedFixesTracker.isSensitiveOrPasswordField(info)) {
            return false;
        }
        return !RamblerSpacebarTrigger.isActiveAgenticBusy()
                && !RamblerSpacebarTrigger.isHoldReleasePending()
                && !RamblerTinyAsrRuntime.isCapturing()
                && !RamblerPostDictationByok.isCustomPromptInputActive();
    }

    private static InputMethodService serviceFor(View view) {
        Context current = view.getContext();
        for (int depth = 0; depth < 12 && current instanceof ContextWrapper; depth++) {
            if (current instanceof InputMethodService service) {
                return service;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return RamblerPostDictationByok.activeImeServiceOrNull();
    }

    private static InputConnection currentInputConnection(View view) {
        if (inputConnectionOverrideForTesting != null) {
            return inputConnectionOverrideForTesting;
        }
        InputMethodService service = serviceFor(view);
        return service == null ? null : service.getCurrentInputConnection();
    }

    private static EditorInfo currentEditorInfo(View view) {
        if (editorInfoOverrideForTesting != null) {
            return editorInfoOverrideForTesting;
        }
        InputMethodService service = serviceFor(view);
        return service == null ? null : service.getCurrentInputEditorInfo();
    }

    private static Method findStockDispatch(Class<?> type) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(STOCK_DISPATCH_METHOD, MotionEvent.class);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Declared on a superclass, or not patched at all.
            }
        }
        return null;
    }

    private static boolean isSoftKey(View view) {
        for (Class<?> type = view.getClass(); type != null; type = type.getSuperclass()) {
            if (SOFT_KEY_VIEW_CLASS.equals(type.getName())) {
                return true;
            }
        }
        return false;
    }

    private static void collectKeys(ViewGroup parent, List<View> out) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (isSoftKey(child)) {
                if (child.getWidth() > 0 && child.getHeight() > 0) {
                    out.add(child);
                }
            } else if (child instanceof ViewGroup group) {
                collectKeys(group, out);
            }
        }
    }

    /** Only a positive identification counts: an unsure key keeps its stock behaviour. */
    static boolean isBackspaceKey(View key) {
        int id = key.getId();
        if (id != View.NO_ID && key.getResources() != null) {
            try {
                String name = key.getResources().getResourceEntryName(id)
                        .toLowerCase(Locale.ROOT);
                if (name.equals("key_pos_del") || name.contains("backspace")) {
                    return true;
                }
            } catch (Throwable ignored) {
                // Generated ids have no resource name.
            }
        }
        CharSequence description = key.getContentDescription();
        if (description == null) {
            return false;
        }
        String text = description.toString().trim().toLowerCase(Locale.ROOT);
        for (String candidate : BACKSPACE_DESCRIPTIONS) {
            if (candidate.equals(text)) {
                return true;
            }
        }
        return false;
    }

    private static void boundsIn(ViewGroup host, View key, Rect out) {
        out.set(0, 0, key.getWidth(), key.getHeight());
        host.offsetDescendantRectToMyCoords(key, out);
    }

    /**
     * The full width of the keyboard body at the height of the Backspace row, so the scrubber
     * hides every key there, including the far half of a split keyboard. {@code rowKeys} gets
     * the bounds of those keys.
     */
    static void computeRow(ViewGroup host, List<View> keys, Rect backspace, float density,
            Rect out, List<Rect> rowKeys) {
        out.set(backspace);
        out.left = Math.min(out.left, host.getPaddingLeft());
        out.right = Math.max(out.right, host.getWidth() - host.getPaddingRight());
        rowKeys.clear();
        for (View key : keys) {
            Rect rect = new Rect();
            boundsIn(host, key, rect);
            if (rect.centerY() >= backspace.top && rect.centerY() <= backspace.bottom) {
                rowKeys.add(rect);
                out.union(rect);
            }
        }
        int bleed = Math.round(ROW_BLEED_DP * density);
        out.top -= bleed;
        out.bottom += bleed;
        if (!out.intersect(0, 0, host.getWidth(), host.getHeight())) {
            out.set(backspace);
        }
    }

    static float detentFor(int rowWidth, float density) {
        if (rowWidth > WIDE_ROW_DP * density) {
            return WIDE_DETENT_DP * density;
        }
        return Math.max(MIN_DETENT_DP * density,
                Math.min(MAX_DETENT_DP * density, rowWidth / 20f));
    }

    /**
     * Flags are pairs of regional indicators counted from the start of their run, so a window cut
     * inside a run can pair them wrongly. Returns the part of {@code window} starting on a real
     * pair boundary, or without the whole run when the start of the run can't be read.
     */
    private static String alignRegionalIndicators(InputConnection ic, String window, int anchor) {
        boolean halved = window.charAt(0) >= '\uDDE6' && window.charAt(0) <= '\uDDFF';
        if (!halved && !isRegionalIndicator(window, 0)) {
            return window;
        }
        int limit = Math.min(anchor, MAX_PARITY_CHARS);
        for (int request = window.length(); request < limit; ) {
            request = Math.min(request * 4, limit);
            CharSequence read = ic.getTextBeforeCursor(request, 0);
            if (read == null || !read.toString().endsWith(window)) {
                break;
            }
            String longer = read.toString();
            int windowStart = longer.length() - window.length();
            int first = halved ? windowStart - 1 : windowStart;
            if (!isRegionalIndicator(longer, first)) {
                return window;
            }
            int runStart = first;
            while (isRegionalIndicator(longer, runStart - 2)) {
                runStart -= 2;
            }
            boolean startKnown = runStart == 0
                    ? longer.length() >= anchor
                    : runStart > 1 || !Character.isLowSurrogate(longer.charAt(0));
            if (startKnown) {
                int cut = runStart;
                // An odd run ends in a lone indicator, which is a boundary of its own.
                while (cut < windowStart && isRegionalIndicator(longer, cut)) {
                    cut += isRegionalIndicator(longer, cut + 2) ? 4 : 2;
                }
                return longer.substring(cut);
            }
        }
        int end = halved ? 1 : 0;
        while (isRegionalIndicator(window, end)) {
            end += 2;
        }
        return window.substring(end);
    }

    private static boolean isRegionalIndicator(String text, int index) {
        if (index < 0 || index + 1 >= text.length()) {
            return false;
        }
        int codePoint = text.codePointAt(index);
        return codePoint >= 0x1F1E6 && codePoint <= 0x1F1FF;
    }

    /**
     * Lengths that end on a grapheme cluster boundary, counted back from the end of {@code text}.
     * When the window was cut from a longer text its first cluster may be partial and is skipped.
     */
    static int[] characterOffsets(String text, boolean truncated) {
        BreakIterator iterator = BreakIterator.getCharacterInstance(Locale.ROOT);
        iterator.setText(text);
        List<Integer> offsets = new ArrayList<Integer>();
        offsets.add(0);
        iterator.last();
        for (int b = iterator.previous(); b != BreakIterator.DONE; b = iterator.previous()) {
            offsets.add(text.length() - b);
        }
        return toArray(offsets, text.length(), truncated);
    }

    /** Like {@link #characterOffsets}, one word (with its trailing spaces) per step. */
    static int[] wordOffsets(String text, boolean truncated) {
        BreakIterator iterator = BreakIterator.getWordInstance(Locale.ROOT);
        iterator.setText(text);
        List<Integer> offsets = new ArrayList<Integer>();
        offsets.add(0);
        boolean onlySpaces = true;
        int end = iterator.last();
        for (int b = iterator.previous(); b != BreakIterator.DONE; b = iterator.previous()) {
            onlySpaces = onlySpaces && isBlank(text, b, end);
            if (!onlySpaces || b == 0) {
                offsets.add(text.length() - b);
                onlySpaces = true;
            }
            end = b;
        }
        return toArray(offsets, text.length(), truncated);
    }

    private static boolean isBlank(String text, int start, int end) {
        for (int i = start; i < end; i++) {
            if (!Character.isWhitespace(text.charAt(i)) && !Character.isSpaceChar(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int[] toArray(List<Integer> offsets, int length, boolean truncated) {
        int size = offsets.size();
        if (truncated && size > 1 && offsets.get(size - 1) == length) {
            size--;
        }
        int[] out = new int[size];
        for (int i = 0; i < size; i++) {
            out[i] = offsets.get(i);
        }
        return out;
    }

    static void setOverridesForTesting(InputConnection ic, EditorInfo info) {
        inputConnectionOverrideForTesting = ic;
        editorInfoOverrideForTesting = info;
    }

    static boolean isScrubbingForTesting() {
        return state == State.SCRUBBING;
    }

    static int stagedCharsForTesting() {
        return state == State.SCRUBBING ? session.offsets[session.staged] : 0;
    }

    static RamblerBackspaceScrubberOverlay overlayForTesting() {
        return session == null ? null : session.overlay;
    }

    static RamblerBackspacePreviewPill pillForTesting() {
        return session == null ? null : session.pill;
    }

    static Rect trackForTesting() {
        return session == null ? null : new Rect(session.track);
    }

    static void resetForTesting() {
        end(false, false);
        inputConnectionOverrideForTesting = null;
        editorInfoOverrideForTesting = null;
    }
}
