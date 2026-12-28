package dev.abotmaker.ramblerenhancements;

import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.abotmaker.ramblerenhancements.RamblerWritingToolsByokClient.CallResult;

import java.util.List;

/** The settings page for Gemini transcript. */
final class RamblerGeminiTranscriptPage {
    static final String KEY_DICTATION = "gemini_transcript_dictation";
    static final String KEY_PREVIEW = "gemini_transcript_preview";
    static final String KEY_FALLBACK = "gemini_transcript_fallback";
    static final String KEY_WAIT = "gemini_transcript_wait";
    static final String KEY_STATUS = "gemini_transcript_status";
    static final String KEY_MODEL = "gemini_transcript_model";
    static final String KEY_LANGUAGE = "gemini_transcript_language";
    static final String KEY_VOCABULARY = "gemini_transcript_vocabulary";
    static final String KEY_TEST = "gemini_transcript_test";

    private final RamblerEnhancementsActivity activity;

    RamblerGeminiTranscriptPage(RamblerEnhancementsActivity activity) {
        this.activity = activity;
    }

    static String hubBadge(RamblerEnhancementsActivity activity) {
        boolean on = RamblerGeminiTranscriptSettings.readForDictation(activity)
                || RamblerGeminiTranscriptSettings.readForPreview(activity);
        return on ? "Gemini" : "Google";
    }

    void build(LinearLayout page) {
        boolean hasKey = !RamblerGeminiTranscribeClient.readKeys(activity).isEmpty();
        boolean previewOn = RamblerEnhancementsSettings.readLivePreviewEnabled(activity);

        LinearLayout use = RamblerUiKit.createCardGroup(activity, false);
        if (RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS) {
            activity.addGroupToggleRow(
                    use, KEY_DICTATION,
                    text(R.string.rambler_gt_dictation_title),
                    text(R.string.rambler_lp_badge_experimental),
                    text(R.string.rambler_gt_dictation_summary),
                    RamblerGeminiTranscriptSettings.readForDictation(activity),
                    on -> {
                        RamblerGeminiTranscriptSettings.writeForDictation(activity, on);
                        activity.refreshUiPreservingScroll();
                    });
        }
        activity.addGroupToggleRow(
                use, KEY_PREVIEW,
                text(R.string.rambler_gt_preview_title),
                null,
                text(previewOn
                        ? R.string.rambler_gt_preview_summary
                        : R.string.rambler_gt_preview_off),
                RamblerGeminiTranscriptSettings.readForPreview(activity),
                on -> {
                    RamblerGeminiTranscriptSettings.writeForPreview(activity, on);
                    activity.refreshUiPreservingScroll();
                });
        activity.addGroupToParent(page, use);

        activity.addSectionHeader(page, text(R.string.rambler_gt_sec_words));
        LinearLayout words = RamblerUiKit.createCardGroup(activity, false);
        RamblerGeminiVocabularyPage.addLanguageRow(activity, words, KEY_LANGUAGE);
        activity.addGroupRow(
                words, KEY_VOCABULARY,
                text(R.string.rambler_section_gemini_vocabulary),
                RamblerGeminiVocabularyPage.countText(
                        activity, RamblerGeminiVocabulary.read(activity)),
                null, true,
                () -> activity.openSection(
                        RamblerEnhancementsActivity.SECTION_GEMINI_VOCABULARY));
        activity.addGroupToParent(page, words);

        activity.addSectionHeader(page, text(R.string.rambler_gt_sec_service));
        LinearLayout service = RamblerUiKit.createCardGroup(activity, false);
        String last = RamblerGeminiTranscriptSettings.describeLastOutcome(activity);
        activity.addGroupRow(
                service, KEY_STATUS,
                text(hasKey ? R.string.rambler_gt_key_ready : R.string.rambler_gt_key_missing),
                hasKey
                        ? (last.isEmpty() ? text(R.string.rambler_gt_last_none) : last)
                        : text(R.string.rambler_gt_key_missing_summary),
                null, true,
                () -> RamblerWritingToolsDialogs.showByokConfigDialog(
                        activity, activity::refreshUiPreservingScroll));
        activity.addGroupRow(
                service, KEY_MODEL,
                text(R.string.rambler_gt_model_title),
                RamblerGeminiTranscriptSettings.readModel(activity),
                null, true,
                () -> activity.showTextInputDialog(
                        text(R.string.rambler_gt_model_title),
                        RamblerGeminiTranscriptSettings.DEFAULT_MODEL,
                        RamblerGeminiTranscriptSettings.readModel(activity),
                        model -> {
                            RamblerGeminiTranscriptSettings.writeModel(activity, model);
                            activity.refreshUiPreservingScroll();
                        }));
        TextView[] result = new TextView[1];
        result[0] = activity.addGroupRow(
                service, KEY_TEST,
                text(R.string.rambler_gt_test_title),
                text(R.string.rambler_gt_test_summary),
                null, hasKey,
                () -> testConnection(result[0])).summaryView;
        activity.addGroupToParent(page, service);

        activity.addSectionHeader(page, text(R.string.rambler_gt_sec_problems));
        LinearLayout problems = RamblerUiKit.createCardGroup(activity, false);
        activity.addGroupToggleRow(
                problems, KEY_FALLBACK,
                text(R.string.rambler_gt_fallback_title),
                null,
                text(R.string.rambler_gt_fallback_summary),
                RamblerGeminiTranscriptSettings.readFallback(activity),
                on -> RamblerGeminiTranscriptSettings.writeFallback(activity, on));
        LinearLayout wait = waitCard();
        activity.registerRowKey(KEY_WAIT, wait);
        problems.addView(wait, wrap());
        activity.addGroupToParent(page, problems);

        activity.addSectionNote(page, R.string.rambler_gt_note_edits);
        activity.addSectionNote(page, R.string.rambler_gt_note_privacy);
    }

    private void testConnection(TextView result) {
        result.setText(text(R.string.rambler_gt_testing));
        String model = RamblerGeminiTranscriptSettings.readModel(activity);
        Thread thread = new Thread(() -> {
            List<String> keys = RamblerGeminiTranscribeClient.readKeys(activity);
            CallResult answer = RamblerGeminiTranscribeClient.testConnection(keys, model);
            String message = answer.success
                    ? RamblerText.format(activity, R.string.rambler_gt_test_ok, answer.elapsedMs)
                    : RamblerGeminiTranscript.Problem.of(answer).describe(activity);
            activity.runOnUiThread(() -> result.setText(message));
        }, "rambler-gemini-transcript-test");
        thread.setDaemon(true);
        thread.start();
    }

    private LinearLayout waitCard() {
        RamblerWaveformDialogs.Palette pal = RamblerWaveformDialogs.palette(activity);
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        int side = RamblerUiKit.dp(activity, 16);
        card.setPadding(side, RamblerUiKit.dp(activity, 13), side, RamblerUiKit.dp(activity, 14));

        TextView title = new TextView(activity);
        title.setText(text(R.string.rambler_gt_wait_title));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(pal.primary);
        card.addView(title, wrap());

        TextView summary = new TextView(activity);
        summary.setText(text(R.string.rambler_gt_wait_summary));
        summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        summary.setTextColor(pal.secondary);
        LinearLayout.LayoutParams summaryParams = wrap();
        summaryParams.topMargin = RamblerUiKit.dp(activity, 3);
        summaryParams.bottomMargin = RamblerUiKit.dp(activity, 10);
        card.addView(summary, summaryParams);

        int[] seconds = RamblerGeminiTranscriptSettings.WAIT_SECONDS;
        String[] values = new String[seconds.length];
        String[] labels = new String[seconds.length];
        for (int i = 0; i < seconds.length; i++) {
            values[i] = String.valueOf(seconds[i]);
            labels[i] = RamblerText.format(activity, R.string.rambler_gt_wait_seconds, seconds[i]);
        }
        card.addView(RamblerUiKit.createInlineChoiceChips(
                activity, values, labels, null,
                String.valueOf(RamblerGeminiTranscriptSettings.readWaitSeconds(activity)),
                chosen -> RamblerGeminiTranscriptSettings.writeWaitSeconds(
                        activity, Integer.parseInt(chosen))).view, wrap());
        return card;
    }

    private String text(int id) {
        return RamblerText.get(activity, id);
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
