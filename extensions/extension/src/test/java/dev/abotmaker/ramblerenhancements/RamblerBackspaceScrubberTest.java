package dev.abotmaker.ramblerenhancements;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StrikethroughSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.widget.FrameLayout;
import android.widget.PopupWindow;

import com.google.android.libraries.inputmethod.widgets.SoftKeyView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "en-rUS")
public class RamblerBackspaceScrubberTest {
    private static final String FAMILY = "👨‍👩‍👧‍👦";
    private static final String FLAG = "🇻🇳";
    private static final float BACKSPACE_X = 370f;
    private static final float ROW_Y = 125f;
    /** 400px wide row / 20, clamped to 10..18dp at density 1. */
    private static final float DETENT = 18f;

    private Activity activity;
    private Keyboard keyboard;
    private Editor editor;
    private EditorInfo info;
    private final List<RamblerDictationHaptics.Cue> cues = new ArrayList<>();
    private boolean savedProductivity;

    /** Stands in for the patched SoftKeyboardView, recording what stock Gboard would see. */
    static class Keyboard extends FrameLayout {
        final List<Integer> stockActions = new ArrayList<>();

        Keyboard(Context context) {
            super(context);
        }

        @SuppressWarnings("unused")
        private boolean morpheRamblerStockDispatchTouch(MotionEvent event) {
            stockActions.add(event.getActionMasked());
            return true;
        }

        /** What the patched dispatchTouchEvent wrapper does. */
        boolean touch(MotionEvent event) {
            return RamblerBackspaceScrubber.onKeyboardTouchEvent(this, event)
                    || morpheRamblerStockDispatchTouch(event);
        }
    }

    static class Editor extends BaseInputConnection {
        final Editable text = new SpannableStringBuilder();
        int finishComposingCalls;
        int commitCalls;
        int composingWrites;

        Editor(View view) {
            super(view, true);
        }

        void type(String value) {
            text.clear();
            text.append(value);
            Selection.setSelection(text, text.length());
        }

        @Override
        public Editable getEditable() {
            return text;
        }

        @Override
        public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            ExtractedText out = new ExtractedText();
            out.text = text.toString();
            out.selectionStart = Selection.getSelectionStart(text);
            out.selectionEnd = Selection.getSelectionEnd(text);
            return out;
        }

        @Override
        public boolean finishComposingText() {
            finishComposingCalls++;
            return super.finishComposingText();
        }

        @Override
        public boolean commitText(CharSequence value, int position) {
            commitCalls++;
            return super.commitText(value, position);
        }

        @Override
        public boolean setComposingText(CharSequence value, int position) {
            composingWrites++;
            return super.setComposingText(value, position);
        }

        int selectionStart() {
            return Selection.getSelectionStart(text);
        }

        int selectionEnd() {
            return Selection.getSelectionEnd(text);
        }
    }

    @Before
    public void setUp() {
        savedProductivity = RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS;
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = true;
        activity = Robolectric.buildActivity(Activity.class).setup().visible().get();
        RamblerEnhancementsSettings.writeBackspaceScrubberEnabled(activity, true);

        keyboard = new Keyboard(activity);
        addKey(0, 100, 50, "Shift");
        for (int i = 0; i < 7; i++) {
            addKey(55 + i * 40, 100, 35, String.valueOf("zxcvbnm".charAt(i)));
        }
        addKey(340, 100, 55, "Delete");
        FrameLayout root = new FrameLayout(activity);
        root.addView(keyboard, new FrameLayout.LayoutParams(400, 220, 80));
        activity.setContentView(root);
        idle(100);

        editor = new Editor(keyboard);
        editor.type("hello world");
        info = new EditorInfo();
        info.inputType = InputType.TYPE_CLASS_TEXT;
        RamblerBackspaceScrubber.setOverridesForTesting(editor, info);
        RamblerDictationHaptics.setObserverForTesting(cues::add);
    }

    @After
    public void tearDown() throws Exception {
        RamblerBackspaceScrubber.resetForTesting();
        RamblerDictationHaptics.setObserverForTesting(null);
        setLivePreviewPopup(null);
        RamblerEnhancementsSettings.preferencesOrNull(activity).edit().clear().commit();
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = savedProductivity;
        idle(500);
    }

    @Test
    public void graphemeClustersKeepVietnameseAndEmojiWhole() {
        String nfc = Normalizer.normalize("tiếng Việt", Normalizer.Form.NFC);
        String nfd = Normalizer.normalize(nfc, Normalizer.Form.NFD);
        assertEquals(11, RamblerBackspaceScrubber.characterOffsets(nfc, false).length);
        assertEquals(11, RamblerBackspaceScrubber.characterOffsets(nfd, false).length);
        for (Normalizer.Form form : new Normalizer.Form[]{
                Normalizer.Form.NFC, Normalizer.Form.NFD}) {
            assertEquals(4, RamblerBackspaceScrubber.characterOffsets(
                    Normalizer.normalize("hoà", form), false).length);
        }
        assertArrayEquals(new int[]{0, FAMILY.length()},
                RamblerBackspaceScrubber.characterOffsets(FAMILY, false));
        assertArrayEquals(new int[]{0, FLAG.length(), FLAG.length() + 1},
                RamblerBackspaceScrubber.characterOffsets("a" + FLAG, false));
    }

    @Test
    public void truncatedWindowNeverOffersItsPartialFirstCluster() {
        assertArrayEquals(new int[]{0, 1, 2},
                RamblerBackspaceScrubber.characterOffsets("abc", true));
    }

    @Test
    public void wordStepsTakeTrailingSpacesAlong() {
        assertArrayEquals(new int[]{0, 5, 11},
                RamblerBackspaceScrubber.wordOffsets("hello world", false));
        assertArrayEquals(new int[]{0, 6},
                RamblerBackspaceScrubber.wordOffsets("hello ", false));
    }

    @Test
    public void holdTakesOverAfterDelayWithExactlyOneCancel() {
        down();
        idle(RamblerBackspaceScrubber.HOLD_DELAY_MS - 40);
        assertFalse(RamblerBackspaceScrubber.isScrubbingForTesting());
        assertEquals(List.of(MotionEvent.ACTION_DOWN), keyboard.stockActions);
        idle(60);
        assertTrue(RamblerBackspaceScrubber.isScrubbingForTesting());
        assertEquals(1, editor.finishComposingCalls);
        assertEquals("Stock sees DOWN then one CANCEL",
                List.of(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL),
                keyboard.stockActions);
        move(BACKSPACE_X - DETENT * 2);
        up(BACKSPACE_X - DETENT * 2);
        assertEquals("Nothing else reaches stock", 2, keyboard.stockActions.size());
    }

    @Test
    public void dragLeftMarksDragRightUnmarksAndLiftDeletesOnce() {
        start();
        move(BACKSPACE_X - DETENT * 3 - 1);
        assertEquals(8, editor.selectionStart());
        assertEquals(11, editor.selectionEnd());
        assertEquals("hello world", editor.text.toString());
        move(BACKSPACE_X - DETENT - 1);
        assertEquals(10, editor.selectionStart());
        move(BACKSPACE_X - DETENT * 5 - 1);
        up(BACKSPACE_X - DETENT * 5 - 1);
        assertEquals("hello ", editor.text.toString());
        assertEquals(1, editor.commitCalls);
        assertEquals(0, editor.composingWrites);
        assertFalse(cues.isEmpty());
    }

    @Test
    public void returningToZeroDeletesNothing() {
        start();
        move(BACKSPACE_X - DETENT * 4);
        move(BACKSPACE_X);
        up(BACKSPACE_X);
        assertEquals("hello world", editor.text.toString());
        assertEquals(11, editor.selectionStart());
        assertEquals(11, editor.selectionEnd());
        assertEquals(0, editor.commitCalls);
    }

    @Test
    public void cancelAndKeyboardLeavingRestoreTheCursor() {
        start();
        move(BACKSPACE_X - DETENT * 4);
        send(MotionEvent.ACTION_CANCEL, BACKSPACE_X - DETENT * 4);
        assertEquals(11, editor.selectionStart());
        assertEquals(11, editor.selectionEnd());

        start();
        move(BACKSPACE_X - DETENT * 4);
        RamblerPostDictationByok.onImeFinishInputView();
        assertEquals(11, editor.selectionStart());
        assertTrue("the rest of the gesture is swallowed",
                send(MotionEvent.ACTION_UP, BACKSPACE_X - DETENT * 4));
        assertEquals("hello world", editor.text.toString());
    }

    @Test
    public void textChangedUnderTheGestureIsNotDeleted() {
        start();
        move(BACKSPACE_X - DETENT * 4);
        Selection.setSelection(editor.text, 0);
        up(BACKSPACE_X - DETENT * 4);
        assertEquals("hello world", editor.text.toString());
        assertEquals(0, editor.commitCalls);
    }

    @Test
    public void selectionMovedToAnIdenticalOccurrenceIsNotDeleted() {
        editor.type("one one");
        start();
        move(BACKSPACE_X - DETENT * 3 - 1);
        assertEquals(4, editor.selectionStart());
        editor.setSelection(0, 3);
        up(BACKSPACE_X - DETENT * 3 - 1);
        assertEquals("one one", editor.text.toString());
        assertEquals(0, editor.commitCalls);
    }

    /** An editor that can't answer getSelectedText, leaving only its extracted text. */
    private class NoSelectedTextEditor extends Editor {
        boolean omitExtractedText;

        NoSelectedTextEditor() {
            super(keyboard);
            type("hello world");
            RamblerBackspaceScrubber.setOverridesForTesting(this, info);
        }

        @Override
        public CharSequence getSelectedText(int flags) {
            return null;
        }

        @Override
        public ExtractedText getExtractedText(ExtractedTextRequest request, int flags) {
            ExtractedText out = super.getExtractedText(request, flags);
            if (omitExtractedText) {
                out.text = null;
            }
            return out;
        }
    }

    @Test
    public void unreadableSelectionWithChangedExtractedTextIsNotDeleted() {
        NoSelectedTextEditor other = new NoSelectedTextEditor();
        start();
        move(BACKSPACE_X - DETENT * 3 - 1);
        other.text.replace(8, 11, "XYZ");
        other.setSelection(8, 11);
        up(BACKSPACE_X - DETENT * 3 - 1);
        assertEquals("hello woXYZ", other.text.toString());
        assertEquals(0, other.commitCalls);
    }

    @Test
    public void unreadableSelectionWithoutExtractedTextIsNotDeleted() {
        NoSelectedTextEditor other = new NoSelectedTextEditor();
        start();
        move(BACKSPACE_X - DETENT * 3 - 1);
        other.omitExtractedText = true;
        up(BACKSPACE_X - DETENT * 3 - 1);
        assertEquals("hello world", other.text.toString());
        assertEquals(0, other.commitCalls);
    }

    @Test
    public void unreadableSelectionIsVerifiedFromExtractedText() {
        NoSelectedTextEditor other = new NoSelectedTextEditor();
        start();
        move(BACKSPACE_X - DETENT * 3 - 1);
        up(BACKSPACE_X - DETENT * 3 - 1);
        assertEquals("hello wo", other.text.toString());
        assertEquals(1, other.commitCalls);
    }

    @Test
    public void flagRunCutByTheContextWindowStillStepsWholeFlags() {
        String flag = "\uD83C\uDDFA\uD83C\uDDF8";
        editor.type(flag.repeat(63));
        start();
        move(BACKSPACE_X - DETENT - 1);
        up(BACKSPACE_X - DETENT - 1);
        assertEquals(flag.repeat(62), editor.text.toString());
    }

    @Test
    public void flagRunWithUnknownParityIsNeverOffered() {
        Editor capped = new Editor(keyboard) {
            @Override
            public CharSequence getTextBeforeCursor(int length, int flags) {
                return super.getTextBeforeCursor(
                        Math.min(length, RamblerBackspaceScrubber.MAX_CONTEXT_CHARS), flags);
            }
        };
        capped.type("\uD83C\uDDFA\uD83C\uDDF8".repeat(63));
        RamblerBackspaceScrubber.setOverridesForTesting(capped, info);
        assertStaysStock();
        assertEquals(0, capped.commitCalls);
    }

    @Test
    public void overshootingRightDoesNotInflateTheNextDragLeft() {
        start();
        move(298f);
        move(399f);
        move(351f);
        assertEquals(1, RamblerBackspaceScrubber.stagedCharsForTesting());
        up(351f);
        assertEquals("hello worl", editor.text.toString());
    }

    @Test
    public void edgeHoldKeepsMarkingWordByWord() {
        editor.type("one two three four five six seven eight nine ten eleven twelve");
        start();
        move(2f);
        int first = RamblerBackspaceScrubber.stagedCharsForTesting();
        idle(RamblerBackspaceScrubber.EDGE_SCROLL_INTERVAL_MS * 3 + 20);
        assertTrue(RamblerBackspaceScrubber.stagedCharsForTesting() > first + 6);
    }

    @Test
    public void wordUnitStepsWholeWords() {
        RamblerEnhancementsSettings.writeBackspaceScrubberUnit(
                activity, RamblerEnhancementsSettings.BACKSPACE_SCRUBBER_UNIT_WORD);
        start();
        move(BACKSPACE_X - DETENT - 1);
        up(BACKSPACE_X - DETENT - 1);
        assertEquals("hello ", editor.text.toString());
    }

    @Test
    public void swipeModeActivatesPastThresholdAndLeavesHoldToGboard() {
        RamblerEnhancementsSettings.writeBackspaceScrubberTrigger(
                activity, RamblerEnhancementsSettings.BACKSPACE_SCRUBBER_TRIGGER_SWIPE);
        down();
        idle(600);
        assertFalse(move(BACKSPACE_X - 40));
        assertFalse(RamblerBackspaceScrubber.isScrubbingForTesting());
        up(BACKSPACE_X - 40);

        keyboard.stockActions.clear();
        down();
        assertFalse(move(BACKSPACE_X - 8));
        assertTrue(move(BACKSPACE_X - DETENT * 2 - 1));
        assertTrue(RamblerBackspaceScrubber.isScrubbingForTesting());
        assertEquals(2, RamblerBackspaceScrubber.stagedCharsForTesting());
        assertEquals(1, count(MotionEvent.ACTION_CANCEL));
        up(BACKSPACE_X - DETENT * 2 - 1);
        assertEquals("hello wor", editor.text.toString());
    }

    @Test
    public void tapAndOtherKeysStayStock() {
        down();
        assertFalse(send(MotionEvent.ACTION_UP, BACKSPACE_X));
        idle(500);
        assertFalse(send(MotionEvent.ACTION_DOWN, 70f));
        idle(500);
        assertFalse(RamblerBackspaceScrubber.isScrubbingForTesting());
        assertEquals(0, editor.finishComposingCalls);
        assertEquals(0, count(MotionEvent.ACTION_CANCEL));
    }

    @Test
    public void offByDefaultAndWithoutProductivityTools() {
        RamblerEnhancementsSettings.preferencesOrNull(activity).edit().clear().commit();
        assertStaysStock();
        RamblerEnhancementsSettings.writeBackspaceScrubberEnabled(activity, true);
        RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS = false;
        assertStaysStock();
    }

    @Test
    public void passwordTypeNullAndSelectionAreLeftAlone() {
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        assertStaysStock();
        assertNull(RamblerBackspaceScrubber.pillForTesting());
        info.inputType = InputType.TYPE_NULL;
        assertStaysStock();
        info.inputType = InputType.TYPE_CLASS_TEXT;
        Selection.setSelection(editor.text, 0, 5);
        assertStaysStock();
    }

    @Test
    public void spacebarHoldBlocksTheScrubber() throws Exception {
        Field pending = RamblerSpacebarTrigger.class.getDeclaredField("pendingHoldRelease");
        pending.setAccessible(true);
        pending.setBoolean(null, true);
        try {
            assertStaysStock();
        } finally {
            pending.setBoolean(null, false);
        }
    }

    @Test
    public void activeDictationBlocksTheScrubber() {
        String prevManager = RamblerDynamicConfig.SPACEBAR_LP_AGENTIC_UI_MANAGER_FIELD;
        String prevGetState = RamblerDynamicConfig.SPACEBAR_LP_UI_MANAGER_GET_STATE_METHOD;
        try {
            RamblerDynamicConfig.SPACEBAR_LP_AGENTIC_UI_MANAGER_FIELD = "c";
            RamblerDynamicConfig.SPACEBAR_LP_UI_MANAGER_GET_STATE_METHOD = "h";
            DictatingAgentic agentic = new DictatingAgentic();
            RamblerSpacebarTrigger.onAgenticExtensionCreated(agentic);
            assertTrue(RamblerSpacebarTrigger.isActiveAgenticBusy());
            assertStaysStock();
        } finally {
            RamblerDynamicConfig.SPACEBAR_LP_AGENTIC_UI_MANAGER_FIELD = prevManager;
            RamblerDynamicConfig.SPACEBAR_LP_UI_MANAGER_GET_STATE_METHOD = prevGetState;
            RamblerSpacebarTrigger.resetForTesting();
        }
    }

    @SuppressWarnings("unused")
    static final class DictatingAgentic {
        final DictatingUiManager c = new DictatingUiManager();
    }

    @SuppressWarnings("unused")
    static final class DictatingUiManager {
        String h() {
            return "LISTENING";
        }
    }

    @Test
    public void unpatchedKeyboardIsNeverTakenOver() {
        FrameLayout plain = new FrameLayout(activity);
        SoftKeyView key = new SoftKeyView(activity);
        key.setContentDescription("Delete");
        plain.addView(key);
        plain.layout(0, 0, 400, 220);
        key.layout(340, 100, 395, 150);
        MotionEvent down = event(MotionEvent.ACTION_DOWN, BACKSPACE_X);
        RamblerBackspaceScrubber.onKeyboardTouchEvent(plain, down);
        idle(500);
        assertFalse(RamblerBackspaceScrubber.isScrubbingForTesting());
    }

    @Test
    public void rowSpansTheWholeBodyAndItsOwnHeight() {
        addKey(0, 50, 40, "a");
        addKey(0, 150, 400, "Space");
        layoutKeyboard();
        start();
        // 2dp of bleed above and below the 100..150 row, edge to edge.
        assertEquals(new Rect(0, 98, 400, 152), RamblerBackspaceScrubber.trackForTesting());
    }

    /** Pad Mini split layout: Backspace lives in a container that only holds the right half. */
    @Test
    public void splitKeyboardRowIncludesTheFarHalf() {
        keyboard.removeAllViews();
        FrameLayout leftHalf = new FrameLayout(activity);
        FrameLayout rightHalf = new FrameLayout(activity);
        keyboard.addView(leftHalf, new FrameLayout.LayoutParams(150, 220));
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(150, 220);
        params.leftMargin = 250;
        keyboard.addView(rightHalf, params);
        addKey(leftHalf, 5, 100, 50, "Shift");
        addKey(leftHalf, 60, 100, 35, "z");
        addKey(rightHalf, 0, 100, 35, "v");
        addKey(rightHalf, 90, 100, 55, "Delete");
        layoutKeyboard();
        start();
        assertEquals(new Rect(0, 98, 400, 152), RamblerBackspaceScrubber.trackForTesting());
    }

    @Test
    public void rowStaysInsideTheKeyboardBody() {
        keyboard.removeAllViews();
        addKey(0, 170, 50, "Shift");
        addKey(340, 170, 60, "Delete");
        layoutKeyboard();
        Rect row = new Rect();
        List<Rect> keys = new ArrayList<>();
        RamblerBackspaceScrubber.computeRow(keyboard,
                List.of(keyboard.getChildAt(0), keyboard.getChildAt(1)),
                new Rect(340, 170, 400, 220), 1f, row, keys);
        assertEquals(new Rect(0, 168, 400, 220), row);
        assertEquals(2, keys.size());
    }

    @Test
    public void wideRowsKeepAShortDetent() {
        assertEquals(DETENT, RamblerBackspaceScrubber.detentFor(400, 1f), 0.01f);
        assertEquals(14f, RamblerBackspaceScrubber.detentFor(700, 1f), 0.01f);
    }

    @Test
    public void curtainIsOpaqueAndTakesTheKeyboardBackground() {
        keyboard.setBackgroundColor(0xFF101417);
        start();
        RamblerBackspaceScrubberOverlay overlay = RamblerBackspaceScrubber.overlayForTesting();
        assertEquals(0xFF101417, overlay.curtainPixelForTesting(0, 0));
        assertEquals(0xFF101417, overlay.curtainPixelForTesting(399, 53));
        assertEquals(1f, RamblerBackspaceScrubberOverlay.curtainAlpha(1f), 0f);
    }

    @Test
    public void countBadgeNeverOverlapsTheThumb() {
        RectF track = new RectF(3f, 100f, 397f, 150f);
        RectF thumb = new RectF();
        RectF badge = new RectF();
        for (float x = track.left; x <= track.right - 55f; x += 0.5f) {
            thumb.set(x, 102f, x + 55f, 148f);
            RamblerBackspaceScrubberOverlay.layoutBadge(track, thumb, 34f, 22f, 10f, badge);
            assertFalse("badge shown at " + x, badge.isEmpty());
            assertTrue(badge.right <= thumb.left || badge.left >= thumb.right);
            assertTrue(badge.left >= track.left && badge.right <= track.right);
        }
        thumb.set(342f, 102f, 397f, 148f);
        RamblerBackspaceScrubberOverlay.layoutBadge(track, thumb, 34f, 22f, 10f, badge);
        assertTrue("left of a thumb at the right end", badge.right < thumb.left);
        thumb.set(3f, 102f, 58f, 148f);
        RamblerBackspaceScrubberOverlay.layoutBadge(track, thumb, 34f, 22f, 10f, badge);
        assertTrue("right of a thumb at the left end", badge.left > thumb.right);
    }

    @Test
    public void ticksNearTheThumbStandTaller() {
        float radius = 56f;
        float previous = Float.MAX_VALUE;
        for (float distance : new float[]{0f, 14f, 28f, 42f, 56f}) {
            float height = RamblerBackspaceScrubberOverlay.tickHalfHeight(
                    50f, false, RamblerBackspaceScrubberOverlay.waveFactor(distance, radius));
            assertTrue(height < previous);
            previous = height;
        }
        assertEquals(0f, RamblerBackspaceScrubberOverlay.waveFactor(200f, radius), 0f);
        assertTrue(RamblerBackspaceScrubberOverlay.tickHalfHeight(50f, true, 0f)
                > RamblerBackspaceScrubberOverlay.tickHalfHeight(50f, false, 0f));
    }

    @Test
    public void enterChoreographyPopsUnfurlsAndCascades() {
        assertEquals(1f, RamblerBackspaceScrubberOverlay.popScale(0f), 0.001f);
        assertEquals(1.12f, RamblerBackspaceScrubberOverlay.popScale(0.3f), 0.001f);
        assertEquals(1f, RamblerBackspaceScrubberOverlay.popScale(1f), 0f);
        assertEquals(0f, RamblerBackspaceScrubberOverlay.unfurl(0f), 0.001f);
        assertTrue("springs past", RamblerBackspaceScrubberOverlay.unfurl(0.8f) > 1f);
        assertEquals(1f, RamblerBackspaceScrubberOverlay.unfurl(1f), 0.001f);
        assertTrue(RamblerBackspaceScrubberOverlay.cascade(0.4f, 0f)
                > RamblerBackspaceScrubberOverlay.cascade(0.4f, 1f));
        assertEquals(1f, RamblerBackspaceScrubberOverlay.cascade(1f, 1f), 0.001f);
    }

    @Test
    public void overlayDrawsThroughEveryStageAndLeavesAfterTheExit() {
        editor.type("one two three four five six seven eight nine ten eleven twelve");
        start();
        RamblerBackspaceScrubberOverlay overlay = RamblerBackspaceScrubber.overlayForTesting();
        Canvas canvas = new Canvas(Bitmap.createBitmap(400, 220, Bitmap.Config.ARGB_8888));
        overlay.draw(canvas);
        idle(90);
        overlay.draw(canvas);
        move(2f);
        idle(400);
        overlay.draw(canvas);
        up(2f);
        overlay.draw(canvas);
        idle(RamblerBackspaceScrubberOverlay.EXIT_MS / 2);
        overlay.draw(canvas);
        idle(RamblerBackspaceScrubberOverlay.EXIT_MS);
        assertNull(RamblerBackspaceScrubber.overlayForTesting());
    }

    @Test
    public void reducedMotionKeepsTheCurtainAndDropsTheSpring() {
        Settings.Global.putFloat(
                activity.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        try {
            keyboard.setBackgroundColor(0xFF101417);
            start();
            RamblerBackspaceScrubberOverlay overlay =
                    RamblerBackspaceScrubber.overlayForTesting();
            assertTrue(overlay.isReduceMotionForTesting());
            assertEquals(0xFF101417, overlay.curtainPixelForTesting(0, 0));
            assertNotNull(RamblerBackspaceScrubber.pillForTesting());
        } finally {
            Settings.Global.putFloat(
                    activity.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        }
    }

    @Test
    public void previewStrikesThroughOnlyTheMarkedText() {
        start();
        RamblerBackspacePreviewPill pill = RamblerBackspaceScrubber.pillForTesting();
        assertNotNull(pill);
        assertNull("no count before anything is marked", pill.badgeForTesting());
        move(BACKSPACE_X - DETENT * 5 - 1);
        Spanned shown = (Spanned) pill.textForTesting();
        StrikethroughSpan[] spans = shown.getSpans(0, shown.length(), StrikethroughSpan.class);
        assertEquals(1, spans.length);
        assertEquals("world", shown.subSequence(
                shown.getSpanStart(spans[0]), shown.getSpanEnd(spans[0])).toString());
        assertEquals("hello |world", shown.toString());
        assertEquals(1, shown.getSpans(
                6, 7, RamblerBackspacePreviewPill.CaretSpan.class).length);
        assertEquals("\u22125", pill.badgeForTesting().toString());
        up(BACKSPACE_X - DETENT * 5 - 1);
        idle(RamblerBackspacePreviewPill.EXIT_MS + 20);
        assertFalse(pill.isShowingForTesting());
    }

    @Test
    public void previewLeavesWhenLivePreviewAppearsMidGesture() throws Exception {
        start();
        RamblerBackspacePreviewPill pill = RamblerBackspaceScrubber.pillForTesting();
        PopupWindow live = new PopupWindow(new View(activity), 10, 10);
        live.showAtLocation(keyboard, 0, 0, 0);
        setLivePreviewPopup(live);
        try {
            move(BACKSPACE_X - DETENT * 2 - 1);
            assertFalse(pill.isShowingForTesting());
        } finally {
            live.dismiss();
        }
    }

    @Test
    public void previewStaysAwayWhileLivePreviewIsShowing() throws Exception {
        PopupWindow live = new PopupWindow(new View(activity), 10, 10);
        live.showAtLocation(keyboard, 0, 0, 0);
        setLivePreviewPopup(live);
        try {
            start();
            assertNull(RamblerBackspaceScrubber.pillForTesting());
        } finally {
            live.dismiss();
        }
    }

    private static void setLivePreviewPopup(PopupWindow popup) throws Exception {
        Field field = RamblerLivePreviewOverlay.class.getDeclaredField("popup");
        field.setAccessible(true);
        field.set(null, popup);
    }

    private void assertStaysStock() {
        keyboard.stockActions.clear();
        down();
        idle(500);
        assertFalse(RamblerBackspaceScrubber.isScrubbingForTesting());
        assertEquals(List.of(MotionEvent.ACTION_DOWN), keyboard.stockActions);
        send(MotionEvent.ACTION_UP, BACKSPACE_X);
    }

    private void layoutKeyboard() {
        keyboard.measure(exactly(400), exactly(220));
        keyboard.layout(keyboard.getLeft(), keyboard.getTop(),
                keyboard.getRight(), keyboard.getBottom());
    }

    private void addKey(int left, int top, int width, String description) {
        addKey(keyboard, left, top, width, description);
    }

    private void addKey(
            FrameLayout parent, int left, int top, int width, String description) {
        SoftKeyView key = new SoftKeyView(activity);
        key.setContentDescription(description);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, 50);
        params.leftMargin = left;
        params.topMargin = top;
        parent.addView(key, params);
    }

    private static int exactly(int size) {
        return View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY);
    }

    private int count(int action) {
        return (int) keyboard.stockActions.stream().filter(a -> a == action).count();
    }

    private void start() {
        down();
        idle(RamblerBackspaceScrubber.HOLD_DELAY_MS + 20);
        assertTrue(RamblerBackspaceScrubber.isScrubbingForTesting());
    }

    private void down() {
        send(MotionEvent.ACTION_DOWN, BACKSPACE_X);
    }

    private boolean move(float x) {
        return send(MotionEvent.ACTION_MOVE, x);
    }

    private void up(float x) {
        send(MotionEvent.ACTION_UP, x);
    }

    private boolean send(int action, float x) {
        MotionEvent event = event(action, x);
        boolean consumed = RamblerBackspaceScrubber.onKeyboardTouchEvent(keyboard, event);
        if (!consumed) {
            keyboard.morpheRamblerStockDispatchTouch(event);
        }
        event.recycle();
        return consumed;
    }

    private static MotionEvent event(int action, float x) {
        long now = SystemClock.uptimeMillis();
        return MotionEvent.obtain(now, now, action, x, ROW_Y, 0);
    }

    private static void idle(long millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }
}
