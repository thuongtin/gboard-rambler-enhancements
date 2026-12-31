package dev.abotmaker.ramblerenhancements;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.abotmaker.ramblerenhancements.RamblerGeminiVocabulary.ImportSummary;
import dev.abotmaker.ramblerenhancements.RamblerGeminiVocabulary.SaveResult;
import dev.abotmaker.ramblerenhancements.RamblerGeminiVocabulary.Term;

import java.util.Collections;
import java.util.List;

/** The settings page for the terms Gemini should know, with its dialogs. */
final class RamblerGeminiVocabularyPage {
    static final String KEY_ADD = "gemini_vocabulary_add";
    static final String KEY_TERMS = "gemini_vocabulary_terms";
    static final String KEY_LANGUAGE = "gemini_vocabulary_language";

    static final int REQ_IMPORT = 4107;
    static final int REQ_EXPORT = 4108;

    private static final String EXPORT_FILE_NAME = "gemini-vocabulary.txt";
    /** More rows than this make the dialog slow. The search finds the others. */
    private static final int MAX_ROWS = 200;

    private final RamblerEnhancementsActivity activity;

    RamblerGeminiVocabularyPage(RamblerEnhancementsActivity activity) {
        this.activity = activity;
    }

    static String countText(RamblerEnhancementsActivity activity, List<Term> terms) {
        return terms.isEmpty()
                ? RamblerText.get(activity, R.string.rambler_gv_empty)
                : RamblerText.format(activity, R.string.rambler_gv_count, terms.size(),
                        RamblerGeminiVocabulary.MAX_TERMS,
                        RamblerGeminiVocabulary.enabled(terms).size());
    }

    void build(LinearLayout page) {
        List<Term> terms = RamblerGeminiVocabulary.read(activity);
        LinearLayout group = RamblerUiKit.createCardGroup(activity, false);
        activity.addGroupRow(
                group, KEY_ADD,
                text(R.string.rambler_gv_add_title),
                text(R.string.rambler_gv_add_summary),
                null, true,
                () -> showEditor(null, activity::refreshUiPreservingScroll));
        activity.addGroupRow(
                group, KEY_TERMS,
                text(R.string.rambler_gv_terms_title),
                countText(activity, terms),
                terms.isEmpty() ? null : String.valueOf(terms.size()), !terms.isEmpty(),
                this::showTerms);
        addLanguageRow(activity, group, KEY_LANGUAGE);
        activity.addGroupToParent(page, group);
        addActionBar(page, !terms.isEmpty());

        activity.addSectionNote(page, R.string.rambler_gv_note_use);
        activity.addSectionNote(page, R.string.rambler_gv_note_file);
    }

    // ---- Default language ----

    /** The same setting is shown on both Gemini pages. */
    static void addLanguageRow(
            RamblerEnhancementsActivity activity, LinearLayout group, String key) {
        String choice = RamblerGeminiTranscriptSettings.readLanguage(activity);
        activity.addGroupRow(
                group, key,
                RamblerText.get(activity, R.string.rambler_gt_language_title),
                RamblerText.format(activity, R.string.rambler_gt_language_summary,
                        RamblerGeminiLanguages.label(activity, choice)),
                null, true,
                () -> showLanguages(activity, choice));
    }

    private static void showLanguages(RamblerEnhancementsActivity activity, String current) {
        List<String> choices = RamblerGeminiLanguages.choices();
        String[] labels = new String[choices.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = RamblerGeminiLanguages.label(activity, choices.get(i));
        }
        RamblerUiKit.showM3Dialog(new AlertDialog.Builder(activity)
                .setTitle(RamblerText.get(activity, R.string.rambler_gt_language_title))
                .setSingleChoiceItems(labels, choices.indexOf(current), (dialog, which) -> {
                    RamblerGeminiTranscriptSettings.writeLanguage(activity, choices.get(which));
                    dialog.dismiss();
                    activity.refreshUiPreservingScroll();
                })
                .setNegativeButton(RamblerText.get(activity, R.string.rambler_common_cancel), null)
                .create());
    }

    // ---- Import, export, clear ----

    private void addActionBar(LinearLayout page, boolean hasTerms) {
        RamblerWaveformDialogs.Palette pal = RamblerWaveformDialogs.palette(activity);
        LinearLayout bar = new LinearLayout(activity);
        bar.setTag(RamblerSettingsSearch.TAG_ACTION_BAR);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(activity.makeActionChip(
                text(R.string.rambler_dict_action_import), true, pal,
                () -> openPicker(Intent.ACTION_OPEN_DOCUMENT, "text/*", REQ_IMPORT,
                        R.string.rambler_act_toast_no_file_picker)),
                activity.actionChipParams(0, dp(8)));
        bar.addView(activity.makeActionChip(
                text(R.string.rambler_dict_action_export), hasTerms, pal,
                () -> openPicker(Intent.ACTION_CREATE_DOCUMENT, "text/plain", REQ_EXPORT,
                        R.string.rambler_act_toast_no_save_dialog)),
                activity.actionChipParams(0, dp(8)));
        bar.addView(activity.makeActionChip(
                text(R.string.rambler_prod_clear_all), hasTerms, pal,
                () -> activity.showConfirmDialog(
                        text(R.string.rambler_gv_clear_title),
                        text(R.string.rambler_gv_clear_message),
                        () -> {
                            RamblerGeminiVocabulary.write(activity, Collections.<Term>emptyList());
                            activity.refreshUiPreservingScroll();
                        })),
                activity.actionChipParams(0, 0));
        LinearLayout.LayoutParams params = wrap();
        params.bottomMargin = dp(8);
        page.addView(bar, params);
    }

    private void openPicker(String action, String type, int request, int noPickerMessage) {
        try {
            Intent intent = new Intent(action);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(type);
            if (request == REQ_EXPORT) {
                intent.putExtra(Intent.EXTRA_TITLE, EXPORT_FILE_NAME);
            }
            activity.startActivityForResult(intent, request);
        } catch (RuntimeException noPicker) {
            activity.showToast(text(noPickerMessage));
        }
    }

    /** The user picked a file. Reads or writes it on a worker thread. */
    void onFilePicked(int request, Uri uri) {
        activity.runAsync(() -> {
            if (request == REQ_EXPORT) {
                boolean ok = activity.writeTextToUri(uri, RamblerGeminiVocabulary.toText(
                        RamblerGeminiVocabulary.read(activity)));
                activity.toastOnMain(text(ok
                        ? R.string.rambler_gv_toast_exported
                        : R.string.rambler_dict_toast_export_failed));
                return;
            }
            ImportSummary summary = RamblerGeminiVocabulary.importText(
                    activity, activity.readTextFromUri(uri));
            activity.toastOnMain(summary.saved
                    ? RamblerText.format(activity, R.string.rambler_gv_toast_imported,
                            summary.added, summary.extended, summary.skipped)
                    : text(R.string.rambler_gv_err_save));
            activity.runOnUiThread(activity::refreshUiPreservingScroll);
        });
    }

    // ---- All terms ----

    private void showTerms() {
        RamblerWaveformDialogs.Palette pal = RamblerWaveformDialogs.palette(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(4));
        EditText search = input(R.string.rambler_common_search, "");
        root.addView(search, wrap());

        LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(list, wrap());
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(360));
        scrollParams.topMargin = dp(8);
        root.addView(scroll, scrollParams);

        Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> fillTerms(list, search.getText().toString(), pal, () -> {
            rebuild[0].run();
            activity.refreshUiPreservingScroll();
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                rebuild[0].run();
            }
        });
        rebuild[0].run();
        RamblerUiKit.showM3Dialog(new AlertDialog.Builder(activity)
                .setTitle(text(R.string.rambler_gv_terms_title))
                .setView(root)
                .setPositiveButton(text(R.string.rambler_common_done), null)
                .create());
    }

    private void fillTerms(LinearLayout list, String query,
            RamblerWaveformDialogs.Palette pal, Runnable onChanged) {
        list.removeAllViews();
        int found = 0;
        for (Term term : RamblerGeminiVocabulary.read(activity)) {
            if (term.matches(query) && ++found <= MAX_ROWS) {
                LinearLayout.LayoutParams params = wrap();
                params.bottomMargin = dp(6);
                list.addView(termRow(term, pal, onChanged), params);
            }
        }
        if (found == 0 || found > MAX_ROWS) {
            list.addView(label(found == 0
                    ? text(R.string.rambler_gv_no_match)
                    : RamblerText.format(
                            activity, R.string.rambler_gv_more, found - MAX_ROWS),
                    13, pal.secondary), wrap());
        }
    }

    private LinearLayout termRow(
            Term term, RamblerWaveformDialogs.Palette pal, Runnable onChanged) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(9), dp(12), dp(9));
        row.setBackground(RamblerWaveformDialogs.tileBackground(activity, false));
        row.setOnClickListener(v -> showEditor(term, onChanged));

        LinearLayout texts = new LinearLayout(activity);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(label(term.text, 14, pal.primary), wrap());
        if (!term.soundsLike.isEmpty()) {
            texts.addView(label(RamblerText.format(activity, R.string.rambler_gv_sounds_like,
                    String.join(", ", term.soundsLike)), 12, pal.secondary), wrap());
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        RamblerUiKit.PillSwitchView toggle = new RamblerUiKit.PillSwitchView(activity);
        toggle.setCheckedSilent(term.enabled);
        toggle.setContentDescription(term.text);
        toggle.setOnCheckedChangeListener((view, on) -> {
            RamblerGeminiVocabulary.save(activity, term.text, term.withEnabled(on));
            onChanged.run();
        });
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(dp(52), dp(32));
        toggleParams.leftMargin = dp(10);
        row.addView(toggle, toggleParams);
        return row;
    }

    // ---- One term ----

    private void showEditor(Term existing, Runnable onChanged) {
        RamblerWaveformDialogs.Palette pal = RamblerWaveformDialogs.palette(activity);
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(12), dp(20), dp(6));

        form.addView(fieldLabel(R.string.rambler_gv_term_label, pal), wrap());
        EditText term = input(R.string.rambler_gv_term_hint, existing == null ? "" : existing.text);
        form.addView(term, wrap());
        LinearLayout.LayoutParams spaced = wrap();
        spaced.topMargin = dp(12);
        form.addView(fieldLabel(R.string.rambler_gv_spellings_label, pal), spaced);
        EditText spellings = input(R.string.rambler_gv_spellings_hint,
                existing == null ? "" : String.join(", ", existing.soundsLike));
        form.addView(spellings, wrap());
        form.addView(label(RamblerText.format(activity, R.string.rambler_gv_spellings_help,
                RamblerGeminiVocabulary.MAX_SOUNDS_LIKE), 12, pal.secondary), wrap());
        RamblerUiKit.DialogSwitchRow enabled = RamblerUiKit.createDialogSwitchRow(
                activity, text(R.string.rambler_prod_enabled_checkbox),
                existing == null || existing.enabled, null);
        LinearLayout.LayoutParams enabledParams = wrap();
        enabledParams.topMargin = dp(12);
        form.addView(enabled.view, enabledParams);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(form, wrap());
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(text(existing == null
                        ? R.string.rambler_gv_add_title
                        : R.string.rambler_gv_edit_title))
                .setView(scroll)
                .setPositiveButton(text(R.string.rambler_common_save), null)
                .setNegativeButton(text(R.string.rambler_common_cancel), null);
        if (existing != null) {
            builder.setNeutralButton(text(R.string.rambler_common_delete), (dialog, which) -> {
                RamblerGeminiVocabulary.remove(activity, existing.text);
                onChanged.run();
            });
        }
        AlertDialog dialog = builder.create();
        // Set here, so that a term that can't be saved doesn't close the dialog.
        dialog.setOnShowListener(shown -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    SaveResult result = RamblerGeminiVocabulary.save(
                            activity,
                            existing == null ? null : existing.text,
                            new Term(term.getText().toString(),
                                    Collections.singletonList(spellings.getText().toString()),
                                    enabled.isChecked()));
                    if (result == SaveResult.SAVED) {
                        dialog.dismiss();
                        onChanged.run();
                    } else {
                        term.setError(describe(result));
                        term.requestFocus();
                    }
                }));
        RamblerUiKit.showM3Dialog(dialog);
    }

    private String describe(SaveResult result) {
        switch (result) {
            case INVALID:
                return RamblerText.format(activity, R.string.rambler_gv_err_invalid,
                        RamblerGeminiVocabulary.MAX_TERM_CHARS);
            case DUPLICATE:
                return text(R.string.rambler_gv_err_duplicate);
            case FULL:
                return RamblerText.format(activity, R.string.rambler_gv_err_full,
                        RamblerGeminiVocabulary.MAX_TERMS);
            default:
                return text(R.string.rambler_gv_err_save);
        }
    }

    // ---- Views ----

    private EditText input(int hint, String value) {
        EditText field = new EditText(activity);
        field.setHint(text(hint));
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setText(value);
        return RamblerUiKit.styleInput(activity, field);
    }

    private TextView fieldLabel(int id, RamblerWaveformDialogs.Palette pal) {
        TextView view = label(text(id), 12, pal.accent);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private TextView label(String value, float size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        view.setTextColor(color);
        return view;
    }

    private String text(int id) {
        return RamblerText.get(activity, id);
    }

    private int dp(int value) {
        return RamblerUiKit.dp(activity, value);
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
