package dev.abotmaker.ramblerenhancements;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/** Settings page for on-device Telegram TinyASR speech recognition and model management. */
final class RamblerTinyAsrPage {
    static final String KEY_DICTATION = "tinyasr_dictation";
    static final String KEY_PREVIEW = "tinyasr_preview";
    static final String KEY_STATUS = "tinyasr_status";
    static final String KEY_STORAGE = "tinyasr_storage";
    static final String KEY_PACK_VI = "tinyasr_pack_vi";
    static final String KEY_PACK_EN = "tinyasr_pack_en";
    static final String KEY_BROWSE_PACKS = "tinyasr_browse_packs";
    static final String KEY_LANGUAGE = "tinyasr_language";
    static final String KEY_USE_VOCABULARY = "tinyasr_use_vocabulary";
    static final String KEY_VOCABULARY = "tinyasr_vocabulary";
    static final String KEY_REMOVE_FILLERS = "tinyasr_remove_fillers";
    static final String KEY_FALLBACK = "tinyasr_fallback";
    static final String KEY_WAIT = "tinyasr_wait";

    private static final Map<RamblerEnhancementsActivity, RamblerTinyAsrModels.Listener>
            ACTIVE_LISTENERS = new WeakHashMap<>();

    private final RamblerEnhancementsActivity activity;

    RamblerTinyAsrPage(RamblerEnhancementsActivity activity) {
        this.activity = activity;
    }

    private static void replaceListener(
            RamblerEnhancementsActivity activity, RamblerTinyAsrModels.Listener next) {
        RamblerTinyAsrModels.Listener previous;
        synchronized (ACTIVE_LISTENERS) {
            previous = ACTIVE_LISTENERS.put(activity, next);
        }
        if (previous != null) {
            RamblerTinyAsrModels.removeListener(previous);
        }
        RamblerTinyAsrModels.addListener(next);
    }

    private static void removeListenerIfCurrent(
            RamblerEnhancementsActivity activity, RamblerTinyAsrModels.Listener listener) {
        synchronized (ACTIVE_LISTENERS) {
            if (ACTIVE_LISTENERS.get(activity) == listener) {
                ACTIVE_LISTENERS.remove(activity);
            }
        }
        RamblerTinyAsrModels.removeListener(listener);
    }

    static String hubBadge(RamblerEnhancementsActivity activity) {
        if (RamblerTinyAsrSettings.readForDictation(activity)
                || RamblerTinyAsrSettings.readForPreview(activity)) {
            return "TinyASR";
        }
        int installed = RamblerTinyAsrModels.installedPacks(activity).size();
        return installed > 0
                ? RamblerText.get(activity, R.string.rambler_ta_badge_ready)
                : RamblerText.get(activity, R.string.rambler_ta_badge_off);
    }

    void build(LinearLayout page) {
        if (!RamblerTinyAsrModels.hasActiveDownloads()) {
            RamblerTinyAsrModels.cleanupStalePartials(activity);
        }
        boolean previewOn = RamblerEnhancementsSettings.readLivePreviewEnabled(activity);
        boolean nativeOk = RamblerTinyAsrNative.isAvailable();

        // Replace any previous listener for this activity before adding the new one, and bind
        // detach cleanup to a child view that actually detaches on rebuild and activity destroy.
        final RamblerTinyAsrModels.Listener listener = (packId, status) ->
                activity.runOnUiThread(activity::refreshUiPreservingScroll);
        replaceListener(activity, listener);

        // 1. Primary toggles
        LinearLayout use = RamblerUiKit.createCardGroup(activity, false);
        use.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                removeListenerIfCurrent(activity, listener);
            }
        });
        if (RamblerDynamicConfig.FEATURE_PRODUCTIVITY_TOOLS) {
            activity.addGroupToggleRow(
                    use, KEY_DICTATION,
                    text(R.string.rambler_ta_dictation_title),
                    text(R.string.rambler_lp_badge_experimental),
                    text(R.string.rambler_ta_dictation_summary),
                    RamblerTinyAsrSettings.readForDictation(activity),
                    on -> {
                        RamblerTinyAsrSettings.writeForDictation(activity, on);
                        activity.refreshUiPreservingScroll();
                    });
        }
        activity.addGroupToggleRow(
                use, KEY_PREVIEW,
                text(R.string.rambler_ta_preview_title),
                null,
                text(previewOn
                        ? R.string.rambler_ta_preview_summary
                        : R.string.rambler_gt_preview_off),
                RamblerTinyAsrSettings.readForPreview(activity),
                on -> {
                    RamblerTinyAsrSettings.writeForPreview(activity, on);
                    activity.refreshUiPreservingScroll();
                });
        activity.addGroupToParent(page, use);

        // 2. On-device models & storage
        activity.addSectionHeader(page, text(R.string.rambler_ta_sec_models));
        LinearLayout models = RamblerUiKit.createCardGroup(activity, false);

        String last = RamblerTinyAsrSettings.describeLastOutcome(activity);
        String statusTitle = nativeOk
                ? text(R.string.rambler_ta_native_ready)
                : text(R.string.rambler_ta_native_missing);
        String statusSummary = nativeOk
                ? (last.isEmpty() ? text(R.string.rambler_ta_last_none) : last)
                : text(R.string.rambler_ta_native_missing_summary);
        activity.addGroupRow(models, KEY_STATUS, statusTitle, statusSummary, null, false, null);

        List<RamblerTinyAsrModels.Pack> installed = RamblerTinyAsrModels.installedPacks(activity);
        long diskBytes = RamblerTinyAsrModels.totalDiskBytes(activity);
        String storageSummary = installed.isEmpty()
                ? text(R.string.rambler_ta_storage_empty)
                : RamblerText.format(
                        activity,
                        R.string.rambler_ta_storage_used,
                        installed.size(),
                        RamblerTinyAsrModels.formatBytes(diskBytes));
        activity.addGroupRow(
                models, KEY_STORAGE,
                text(R.string.rambler_ta_storage_title),
                storageSummary,
                installed.isEmpty() ? null : text(R.string.rambler_ta_delete_all_badge),
                !installed.isEmpty(),
                this::confirmDeleteAll);

        addQuickPackRow(models, KEY_PACK_VI, RamblerTinyAsrModels.PACK_VIETNAMESE);
        addQuickPackRow(models, KEY_PACK_EN, RamblerTinyAsrModels.PACK_ENGLISH);

        activity.addGroupRow(
                models, KEY_BROWSE_PACKS,
                text(R.string.rambler_ta_browse_title),
                text(R.string.rambler_ta_browse_summary),
                null, true,
                this::showAllPacksDialog);
        activity.addGroupToParent(page, models);

        // 3. Language & post-processing
        activity.addSectionHeader(page, text(R.string.rambler_ta_sec_language));
        LinearLayout langGroup = RamblerUiKit.createCardGroup(activity, false);
        String currentLang = RamblerTinyAsrSettings.readLanguage(activity);
        activity.addGroupRow(
                langGroup, KEY_LANGUAGE,
                text(R.string.rambler_gt_language_title),
                RamblerText.format(
                        activity,
                        R.string.rambler_ta_language_summary,
                        RamblerTinyAsrSettings.languageLabel(activity, currentLang)),
                null, true,
                this::showLanguagePicker);
        activity.addGroupToggleRow(
                langGroup, KEY_USE_VOCABULARY,
                text(R.string.rambler_ta_use_vocab_title),
                null,
                text(R.string.rambler_ta_use_vocab_summary),
                RamblerTinyAsrSettings.readUseVocabulary(activity),
                on -> {
                    RamblerTinyAsrSettings.writeUseVocabulary(activity, on);
                    activity.refreshUiPreservingScroll();
                });
        activity.addGroupRow(
                langGroup, KEY_VOCABULARY,
                text(R.string.rambler_section_gemini_vocabulary),
                RamblerGeminiVocabularyPage.countText(
                        activity, RamblerGeminiVocabulary.read(activity)),
                null, true,
                () -> activity.openSection(
                        RamblerEnhancementsActivity.SECTION_GEMINI_VOCABULARY));
        activity.addGroupToggleRow(
                langGroup, KEY_REMOVE_FILLERS,
                text(R.string.rambler_ta_fillers_title),
                null,
                text(R.string.rambler_ta_fillers_summary),
                RamblerTinyAsrSettings.readRemoveFillers(activity),
                on -> RamblerTinyAsrSettings.writeRemoveFillers(activity, on));
        activity.addGroupToParent(page, langGroup);

        // 4. Fallback & timeout
        activity.addSectionHeader(page, text(R.string.rambler_ta_sec_problems));
        LinearLayout problems = RamblerUiKit.createCardGroup(activity, false);
        activity.addGroupToggleRow(
                problems, KEY_FALLBACK,
                text(R.string.rambler_gt_fallback_title),
                null,
                text(R.string.rambler_ta_fallback_summary),
                RamblerTinyAsrSettings.readFallback(activity),
                on -> RamblerTinyAsrSettings.writeFallback(activity, on));
        LinearLayout wait = waitCard();
        activity.registerRowKey(KEY_WAIT, wait);
        problems.addView(wait, wrap());
        activity.addGroupToParent(page, problems);

        activity.addSectionNote(page, R.string.rambler_ta_note_privacy);
        activity.addSectionNote(page, R.string.rambler_ta_note_requirements);
    }

    private void addQuickPackRow(LinearLayout group, String rowKey, String packId) {
        RamblerTinyAsrModels.Pack pack = RamblerTinyAsrModels.packById(packId);
        if (pack == null) {
            return;
        }
        RamblerTinyAsrModels.PackStatus status = RamblerTinyAsrModels.statusOf(activity, packId);
        String title = packTitle(pack);
        String summary = formatPackStatus(pack, status);
        String badge = formatPackBadge(status);
        activity.addGroupRow(
                group, rowKey, title, summary, badge, true,
                () -> handlePackTap(pack, status, null));
    }

    private void handlePackTap(
            RamblerTinyAsrModels.Pack pack,
            RamblerTinyAsrModels.PackStatus status,
            Runnable onChanged) {
        if (status.state == RamblerTinyAsrModels.State.DOWNLOADING
                || status.state == RamblerTinyAsrModels.State.VERIFYING) {
            RamblerTinyAsrModels.cancelDownload(pack.id);
            activity.refreshUiPreservingScroll();
            if (onChanged != null) {
                onChanged.run();
            }
            return;
        }
        if (status.state == RamblerTinyAsrModels.State.INSTALLED) {
            RamblerUiKit.showM3Dialog(new AlertDialog.Builder(activity)
                    .setTitle(packTitle(pack))
                    .setMessage(RamblerText.format(
                            activity,
                            R.string.rambler_ta_delete_pack_message,
                            RamblerTinyAsrModels.formatBytes(status.diskBytes)))
                    .setPositiveButton(text(R.string.rambler_ta_action_delete), (d, w) -> {
                        RamblerTinyAsrModels.deletePack(activity, pack.id);
                        activity.refreshUiPreservingScroll();
                        if (onChanged != null) {
                            onChanged.run();
                        }
                    })
                    .setNegativeButton(text(R.string.rambler_common_cancel), null)
                    .create());
            return;
        }
        RamblerTinyAsrModels.startDownload(activity, pack.id);
        activity.refreshUiPreservingScroll();
        if (onChanged != null) {
            onChanged.run();
        }
    }

    private void confirmDeleteAll() {
        long bytes = RamblerTinyAsrModels.totalDiskBytes(activity);
        RamblerUiKit.showM3Dialog(new AlertDialog.Builder(activity)
                .setTitle(text(R.string.rambler_ta_delete_all_title))
                .setMessage(RamblerText.format(
                        activity,
                        R.string.rambler_ta_delete_all_message,
                        RamblerTinyAsrModels.formatBytes(bytes)))
                .setPositiveButton(text(R.string.rambler_ta_action_delete), (d, w) -> {
                    RamblerTinyAsrModels.deleteAll(activity);
                    activity.refreshUiPreservingScroll();
                })
                .setNegativeButton(text(R.string.rambler_common_cancel), null)
                .create());
    }

    private void showAllPacksDialog() {
        RamblerWaveformDialogs.Palette pal = RamblerWaveformDialogs.palette(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = RamblerUiKit.dp(activity, 16);
        root.setPadding(pad, RamblerUiKit.dp(activity, 10), pad, RamblerUiKit.dp(activity, 4));

        EditText search = new EditText(activity);
        search.setHint(text(R.string.rambler_ta_browse_search_hint));
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        RamblerUiKit.styleInput(activity, search);
        root.addView(search, wrap());

        ScrollView scroll = new ScrollView(activity);
        LinearLayout listBox = new LinearLayout(activity);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox, wrap());
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, RamblerUiKit.dp(activity, 360));
        scrollLp.topMargin = RamblerUiKit.dp(activity, 8);
        root.addView(scroll, scrollLp);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(text(R.string.rambler_ta_browse_title))
                .setView(root)
                .setPositiveButton(text(R.string.rambler_common_done), null)
                .create();

        final Runnable[] render = new Runnable[1];
        render[0] = () -> {
            listBox.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (RamblerTinyAsrModels.Pack pack : RamblerTinyAsrModels.allPacks()) {
                if (!matchesQuery(pack, q)) {
                    continue;
                }
                RamblerTinyAsrModels.PackStatus st =
                        RamblerTinyAsrModels.statusOf(activity, pack.id);
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(
                        RamblerUiKit.dp(activity, 12), RamblerUiKit.dp(activity, 9),
                        RamblerUiKit.dp(activity, 12), RamblerUiKit.dp(activity, 9));
                row.setBackground(RamblerWaveformDialogs.tileBackground(
                        activity, st.state == RamblerTinyAsrModels.State.INSTALLED));
                TextView title = new TextView(activity);
                title.setText(packTitle(pack) + "  [" + formatPackBadge(st) + "]");
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
                title.setTypeface(Typeface.DEFAULT_BOLD);
                title.setTextColor(pal.primary);
                row.addView(title, wrap());

                TextView sub = new TextView(activity);
                sub.setText(formatPackStatus(pack, st));
                sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                sub.setTextColor(pal.secondary);
                row.addView(sub, wrap());

                row.setOnClickListener(v -> handlePackTap(
                        pack, RamblerTinyAsrModels.statusOf(activity, pack.id), render[0]));
                LinearLayout.LayoutParams rowLp = wrap();
                rowLp.bottomMargin = RamblerUiKit.dp(activity, 6);
                listBox.addView(row, rowLp);
            }
        };

        final RamblerTinyAsrModels.Listener dialogListener = (packId, status) ->
                activity.runOnUiThread(() -> {
                    if (dialog.isShowing()
                            && !activity.isFinishing()
                            && !activity.isDestroyed()) {
                        render[0].run();
                    }
                });
        dialog.setOnDismissListener(d -> RamblerTinyAsrModels.removeListener(dialogListener));

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                render[0].run();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        render[0].run();
        RamblerTinyAsrModels.addListener(dialogListener);
        try {
            RamblerUiKit.showM3Dialog(dialog);
        } catch (RuntimeException err) {
            RamblerTinyAsrModels.removeListener(dialogListener);
            throw err;
        }
    }

    private void showLanguagePicker() {
        List<String> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        values.add(RamblerTinyAsrSettings.LANG_KEYBOARD);
        labels.add(RamblerTinyAsrSettings.languageLabel(
                activity, RamblerTinyAsrSettings.LANG_KEYBOARD));
        values.add(RamblerTinyAsrSettings.LANG_AUTO);
        labels.add(RamblerTinyAsrSettings.languageLabel(
                activity, RamblerTinyAsrSettings.LANG_AUTO));

        for (RamblerTinyAsrModels.Pack pack : RamblerTinyAsrModels.installedPacks(activity)) {
            for (RamblerTinyAsrModels.Language lang : pack.languages) {
                values.add(lang.code);
                labels.add(RamblerTinyAsrSettings.languageLabel(activity, lang.code));
            }
        }
        String current = RamblerTinyAsrSettings.readLanguage(activity);
        int checked = Math.max(0, values.indexOf(current));
        RamblerUiKit.showM3Dialog(new AlertDialog.Builder(activity)
                .setTitle(text(R.string.rambler_gt_language_title))
                .setSingleChoiceItems(
                        labels.toArray(new String[0]),
                        checked,
                        (dialog, which) -> {
                            String chosen = values.get(which);
                            RamblerTinyAsrSettings.writeLanguage(activity, chosen);
                            if (RamblerTinyAsrSettings.LANG_AUTO.equals(chosen)
                                    || RamblerTinyAsrSettings.LANG_KEYBOARD.equals(chosen)) {
                                RamblerTinyAsrModels.ensureLanguageDetectorAsync(activity);
                            }
                            dialog.dismiss();
                            activity.refreshUiPreservingScroll();
                        })
                .setNegativeButton(text(R.string.rambler_common_cancel), null)
                .create());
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
        summary.setText(text(R.string.rambler_ta_wait_summary));
        summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        summary.setTextColor(pal.secondary);
        LinearLayout.LayoutParams summaryParams = wrap();
        summaryParams.topMargin = RamblerUiKit.dp(activity, 3);
        summaryParams.bottomMargin = RamblerUiKit.dp(activity, 10);
        card.addView(summary, summaryParams);

        int[] seconds = RamblerTinyAsrSettings.WAIT_SECONDS;
        String[] values = new String[seconds.length];
        String[] labels = new String[seconds.length];
        for (int i = 0; i < seconds.length; i++) {
            values[i] = String.valueOf(seconds[i]);
            labels[i] = RamblerText.format(activity, R.string.rambler_gt_wait_seconds, seconds[i]);
        }
        card.addView(RamblerUiKit.createInlineChoiceChips(
                activity, values, labels, null,
                String.valueOf(RamblerTinyAsrSettings.readWaitSeconds(activity)),
                chosen -> RamblerTinyAsrSettings.writeWaitSeconds(
                        activity, Integer.parseInt(chosen))).view, wrap());
        return card;
    }

    private String packTitle(RamblerTinyAsrModels.Pack pack) {
        if (RamblerTinyAsrModels.PACK_VIETNAMESE.equals(pack.id)) {
            return text(R.string.rambler_ta_pack_vi_title);
        }
        if (RamblerTinyAsrModels.PACK_ENGLISH.equals(pack.id)) {
            return text(R.string.rambler_ta_pack_en_title);
        }
        return pack.displaySummary();
    }

    private String formatPackStatus(
            RamblerTinyAsrModels.Pack pack, RamblerTinyAsrModels.PackStatus status) {
        switch (status.state) {
            case INSTALLED:
                return RamblerText.format(
                        activity,
                        R.string.rambler_ta_pack_installed,
                        RamblerTinyAsrModels.formatBytes(status.diskBytes));
            case DOWNLOADING:
                return RamblerText.format(
                        activity,
                        R.string.rambler_ta_pack_downloading,
                        status.progressPercent(),
                        RamblerTinyAsrModels.formatBytes(status.downloadedBytes),
                        RamblerTinyAsrModels.formatBytes(status.totalBytes));
            case VERIFYING:
                return text(R.string.rambler_ta_pack_verifying);
            case FAILED:
                return RamblerText.format(
                        activity,
                        R.string.rambler_ta_pack_failed,
                        describeDownloadError(status.error));
            default:
                return RamblerText.format(
                        activity,
                        R.string.rambler_ta_pack_not_installed,
                        RamblerTinyAsrModels.formatBytes(pack.compressedBytes));
        }
    }

    private String formatPackBadge(RamblerTinyAsrModels.PackStatus status) {
        switch (status.state) {
            case INSTALLED:
                return text(R.string.rambler_ta_badge_installed);
            case DOWNLOADING:
                return status.progressPercent() + "%";
            case VERIFYING:
                return text(R.string.rambler_ta_badge_verifying);
            case FAILED:
                return text(R.string.rambler_ta_badge_retry);
            default:
                return text(R.string.rambler_ta_badge_download);
        }
    }

    private String describeDownloadError(RamblerTinyAsrModels.DownloadError error) {
        switch (error) {
            case OFFLINE:
                return text(R.string.rambler_ta_dl_err_offline);
            case CORRUPT:
                return text(R.string.rambler_ta_dl_err_corrupt);
            case LOW_SPACE:
                return text(R.string.rambler_ta_dl_err_space);
            default:
                return text(R.string.rambler_ta_dl_err_generic);
        }
    }

    private static boolean matchesQuery(RamblerTinyAsrModels.Pack pack, String query) {
        if (query.isEmpty()) {
            return true;
        }
        if (pack.id.toLowerCase(Locale.ROOT).contains(query)) {
            return true;
        }
        for (RamblerTinyAsrModels.Language lang : pack.languages) {
            if (lang.code.toLowerCase(Locale.ROOT).contains(query)
                    || lang.name.toLowerCase(Locale.ROOT).contains(query)
                    || lang.nativeName.toLowerCase(Locale.ROOT).contains(query)) {
                return true;
            }
        }
        return false;
    }

    private String text(int id) {
        return RamblerText.get(activity, id);
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
