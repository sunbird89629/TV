package com.fongmi.android.tv.ui.dialog;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.AppCompatImageView;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.download.SeriesDownloadSelection;
import com.fongmi.android.tv.playback.vod.VodPlaybackController.SeriesDownloadSnapshot;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.download.DownloadTarget;
import com.fongmi.download.FollowEnableDialog;
import com.fongmi.download.FollowManageDialog;
import com.fongmi.download.OfflineFollowCandidate;
import com.fongmi.download.OfflineFollowStore;
import com.fongmi.download.OfflineSelectionRules;
import com.fongmi.download.OfflineSeriesDownloads;
import com.google.android.flexbox.FlexboxLayout;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textview.MaterialTextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Fixed white bottom sheet for choosing what to download from the playing video. Present on both
 * the light download page style and the dark player page: the sheet never follows the system
 * dark theme.
 */
public class DownloadEpisodeDialog extends BaseBottomSheetDialog {

    private static final String TAG = "download_episode_dialog";
    private static final int MODE_ALL = 0;
    private static final int MODE_SINGLE = 1;
    private static final int MODE_RANGE = 2;
    private static final int COLLAPSED_CHIPS = 4;
    private static final int EXPAND_THRESHOLD = 8;

    public interface OnSubmitListener {
        /**
         * Called on the main thread with the selected snapshot indices when the user confirms.
         *
         * @return {@code true} to close the sheet, {@code false} to keep it open.
         */
        boolean onSubmit(@NonNull List<Integer> indices);
    }

    private SeriesDownloadSnapshot snapshot;
    private OnSubmitListener listener;
    private String[] names = new String[0];
    private String[] labels = new String[0];
    private String[] targetIds = new String[0];
    private String groupId = "";
    private int currentIndex;
    private int mode = MODE_SINGLE;
    private int singleIndex;
    private int rangeStart;
    @Nullable
    private Integer rangeEnd;
    private boolean expanded;
    private boolean submitting;

    private View root;
    private MaterialTextView sheetSubtitle;
    private View modeSegment;
    private MaterialTextView modeAll;
    private MaterialTextView modeSingle;
    private MaterialTextView modeRange;
    private View singleGroup;
    private View singleSelector;
    private MaterialTextView singleValue;
    private MaterialTextView singleCurrentTag;
    private View rangeGroup;
    private View rangeStartRow;
    private View rangeEndRow;
    private MaterialTextView rangeStartValue;
    private MaterialTextView rangeEndValue;
    private MaterialTextView rangeHint;
    private MaterialTextView previewTitle;
    private MaterialTextView previewSummary;
    private FlexboxLayout previewChips;
    private MaterialTextView previewToggle;
    private MaterialTextView previewNote;
    private MaterialButton btnCancel;
    private MaterialButton btnConfirm;
    private MaterialButton followPill;

    public static void show(@NonNull FragmentActivity activity, @NonNull SeriesDownloadSnapshot snapshot,
                            int currentIndex, @NonNull OnSubmitListener listener) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        FragmentManager manager = activity.getSupportFragmentManager();
        if (manager.findFragmentByTag(TAG) != null) return;
        if (snapshot.episodes().isEmpty()) return;
        DownloadEpisodeDialog dialog = new DownloadEpisodeDialog();
        dialog.snapshot = snapshot;
        dialog.listener = listener;
        dialog.prepareData(currentIndex);
        dialog.show(manager, TAG);
    }

    private void prepareData(int current) {
        int count = snapshot.episodes().size();
        names = SeriesDownloadSelection.episodeNames(snapshot);
        labels = OfflineSelectionRules.labels(Arrays.asList(names));
        targetIds = new String[count];
        for (int i = 0; i < count; i++) {
            DownloadTarget target = SeriesDownloadSelection.targetAt(snapshot, i);
            targetIds[i] = target == null ? "" : target.getId();
            if (groupId.isEmpty() && target != null && target.getGroupId() != null) {
                groupId = target.getGroupId();
            }
        }
        currentIndex = Math.max(0, Math.min(current, count - 1));
        singleIndex = currentIndex;
        rangeStart = currentIndex;
        rangeEnd = currentIndex;
        mode = MODE_SINGLE;
    }

    @NonNull
    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        root = inflater.inflate(R.layout.dialog_download_episodes, container, false);
        return () -> root;
    }

    @Override
    public void onStart() {
        super.onStart();
        Dialog dialog = getDialog();
        if (dialog instanceof BottomSheetDialog sheetDialog) {
            Window window = sheetDialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }
            FrameLayout sheet = sheetDialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                sheet.setBackgroundResource(R.drawable.dlg_bg_sheet);
                ViewGroup.LayoutParams params = sheet.getLayoutParams();
                if (params != null) {
                    params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    sheet.setLayoutParams(params);
                }
            }
        }
    }

    @Override
    protected void initView() {
        sheetSubtitle = root.findViewById(R.id.sheet_subtitle);
        modeSegment = root.findViewById(R.id.mode_segment);
        modeAll = root.findViewById(R.id.mode_all);
        modeSingle = root.findViewById(R.id.mode_single);
        modeRange = root.findViewById(R.id.mode_range);
        singleGroup = root.findViewById(R.id.single_group);
        singleSelector = root.findViewById(R.id.single_selector);
        singleValue = root.findViewById(R.id.single_value);
        singleCurrentTag = root.findViewById(R.id.single_current_tag);
        rangeGroup = root.findViewById(R.id.range_group);
        rangeStartRow = root.findViewById(R.id.range_start);
        rangeEndRow = root.findViewById(R.id.range_end);
        rangeStartValue = root.findViewById(R.id.range_start_value);
        rangeEndValue = root.findViewById(R.id.range_end_value);
        rangeHint = root.findViewById(R.id.range_hint);
        previewTitle = root.findViewById(R.id.preview_title);
        previewSummary = root.findViewById(R.id.preview_summary);
        previewChips = root.findViewById(R.id.preview_chips);
        previewToggle = root.findViewById(R.id.preview_toggle);
        previewNote = root.findViewById(R.id.preview_note);
        btnCancel = root.findViewById(R.id.btn_cancel);
        btnConfirm = root.findViewById(R.id.btn_confirm);
        followPill = root.findViewById(R.id.follow_pill);

        String title = snapshot.title() == null ? "" : snapshot.title();
        String line = snapshot.lineLabel() == null || snapshot.lineLabel().isEmpty()
                ? getString(R.string.offline_download_default_line) : snapshot.lineLabel();
        String quality = snapshot.qualityLabel() == null || snapshot.qualityLabel().isEmpty()
                ? getString(R.string.offline_download_default_quality) : snapshot.qualityLabel();
        sheetSubtitle.setText(getString(R.string.offline_episode_subtitle, title, line, quality, names.length));

        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            view.setPadding(view.getPaddingLeft(), view.getPaddingTop(), view.getPaddingRight(), ResUtil.dp2px(16) + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
        updateFollowPill();
    }

    private void updateFollowPill() {
        if (followPill == null || root == null) return;
        OfflineFollowCandidate candidate = SeriesDownloadSelection.followCandidate(snapshot);
        if (candidate == null || candidate.episodes().size() < 2) {
            followPill.setVisibility(View.GONE);
            return;
        }
        String groupId = candidate.groupId();
        boolean following = false;
        try {
            following = groupId != null
                    && new OfflineFollowStore(requireContext().getApplicationContext()).find(groupId) != null;
        } catch (RuntimeException ignored) {
            // Treat as not following.
        }
        int black = ContextCompat.getColor(requireContext(), R.color.dlg_black);
        int white = ContextCompat.getColor(requireContext(), R.color.dlg_white);
        int track = ContextCompat.getColor(requireContext(), R.color.dlg_track);
        followPill.setVisibility(View.VISIBLE);
        followPill.setText(following ? R.string.offline_following_pill : R.string.offline_follow_pill);
        followPill.setBackgroundTintList(ColorStateList.valueOf(following ? black : track));
        followPill.setTextColor(following ? white : black);
        followPill.setIconTint(ColorStateList.valueOf(following ? white : black));
    }

    private void openFollowFromSheet() {
        if (!isAdded()) return;
        OfflineFollowCandidate candidate = SeriesDownloadSelection.followCandidate(snapshot);
        if (candidate == null || candidate.episodes().size() < 2) return;
        String groupId = candidate.groupId();
        if (groupId == null) return;
        boolean following = false;
        try {
            following = new OfflineFollowStore(requireContext().getApplicationContext()).find(groupId) != null;
        } catch (RuntimeException ignored) {
            // Treat as not following.
        }
        FragmentActivity activity = getActivity();
        dismissAllowingStateLoss();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (following) FollowManageDialog.show(activity, groupId, null);
        else FollowEnableDialog.show(activity, candidate, null);
    }

    @Override
    protected void initEvent() {
        followPill.setOnClickListener(view -> openFollowFromSheet());
        modeAll.setOnClickListener(v -> setMode(MODE_ALL));
        modeSingle.setOnClickListener(v -> setMode(MODE_SINGLE));
        modeRange.setOnClickListener(v -> setMode(MODE_RANGE));
        singleSelector.setOnClickListener(v -> openPicker(R.string.offline_episode_select_label,
                singleIndex, index -> {
                    singleIndex = index;
                    render();
                }));
        rangeStartRow.setOnClickListener(v -> openPicker(R.string.offline_episode_from,
                rangeStart, index -> {
                    rangeStart = index;
                    if (rangeEnd != null && rangeEnd < rangeStart) rangeEnd = null;
                    render();
                }));
        rangeEndRow.setOnClickListener(v -> openPicker(R.string.offline_episode_to,
                rangeEnd == null ? -1 : rangeEnd, index -> {
                    rangeEnd = index;
                    render();
                }));
        previewToggle.setOnClickListener(v -> {
            expanded = !expanded;
            render();
        });
        btnCancel.setOnClickListener(v -> dismissAllowingStateLoss());
        btnConfirm.setOnClickListener(v -> confirm());
        render();
    }

    private void setMode(int newMode) {
        if (mode == newMode) return;
        mode = newMode;
        expanded = false;
        render();
    }

    private void openPicker(int titleRes, int checked, IntConsumer onPick) {
        if (!isAdded()) return;
        String[] items = OfflineSelectionRules.labels(Arrays.asList(names));
        ContextThemeWrapper themed = new ContextThemeWrapper(requireContext(), R.style.Theme_FongMi_DownloadPicker);
        new MaterialAlertDialogBuilder(themed)
                .setTitle(titleRes)
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    dialog.dismiss();
                    onPick.accept(which);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void render() {
        if (root == null) return;
        int count = names.length;
        boolean singleOnly = count == 1;
        if (singleOnly) mode = MODE_SINGLE;
        modeSegment.setVisibility(singleOnly ? View.GONE : View.VISIBLE);
        styleTab(modeAll, mode == MODE_ALL);
        styleTab(modeSingle, mode == MODE_SINGLE);
        styleTab(modeRange, mode == MODE_RANGE);

        singleGroup.setVisibility(mode == MODE_SINGLE && !singleOnly ? View.VISIBLE : View.GONE);
        rangeGroup.setVisibility(mode == MODE_RANGE && !singleOnly ? View.VISIBLE : View.GONE);
        previewNote.setVisibility(mode == MODE_RANGE && !singleOnly ? View.VISIBLE : View.GONE);

        if (mode == MODE_SINGLE) {
            singleValue.setText(labelAt(singleIndex));
            singleCurrentTag.setVisibility(singleIndex == currentIndex ? View.VISIBLE : View.GONE);
        } else if (mode == MODE_RANGE) {
            rangeStartValue.setText(labelAt(rangeStart));
            if (rangeEnd == null) {
                rangeEndValue.setText(R.string.offline_episode_choose);
                rangeEndValue.setTextColor(requireContext().getColor(R.color.dlg_secondary));
            } else {
                rangeEndValue.setText(labelAt(rangeEnd));
                rangeEndValue.setTextColor(requireContext().getColor(R.color.dlg_black));
            }
            Integer hint = rangeHintRes();
            if (hint == null) {
                rangeHint.setVisibility(View.GONE);
            } else {
                rangeHint.setText(hint);
                rangeHint.setVisibility(View.VISIBLE);
            }
        }

        List<Integer> chosen = selectedIndices();
        OfflineSeriesDownloads.SelectionSummary summary = inspect(chosen);
        boolean valid = isValidSelection();
        int total = summary == null ? chosen.size() : summary.total();
        int added = summary == null ? chosen.size() : summary.added();
        int existing = summary == null ? 0 : summary.existing();

        previewTitle.setText(switch (mode) {
            case MODE_ALL -> R.string.offline_episode_preview_all;
            case MODE_RANGE -> R.string.offline_episode_preview_range;
            default -> R.string.offline_episode_preview_single;
        });
        if (total <= 0) {
            previewSummary.setText("");
        } else if (mode == MODE_SINGLE && added == 0) {
            previewSummary.setText(getString(R.string.offline_episode_summary_single_queued, existing));
        } else {
            previewSummary.setText(getString(R.string.offline_episode_summary_counts, total, added, existing));
        }

        renderChips(chosen);
        previewToggle.setVisibility(total > EXPAND_THRESHOLD ? View.VISIBLE : View.GONE);
        previewToggle.setText(expanded
                ? getString(R.string.offline_episode_collapse)
                : getString(R.string.offline_episode_expand, total));

        boolean enabled = !submitting && valid && total > 0;
        btnConfirm.setEnabled(enabled);
        btnConfirm.setAlpha(enabled ? 1f : 0.4f);
        btnConfirm.setText(total > 0 ? getString(R.string.offline_episode_download_n, total)
                : getString(R.string.offline_download));
        btnCancel.setEnabled(!submitting);
        btnCancel.setAlpha(submitting ? 0.4f : 1f);
    }

    private void styleTab(TextView tab, boolean selected) {
        tab.setBackgroundResource(selected ? R.drawable.dlg_bg_pill_dark : 0);
        tab.setTextColor(requireContext().getColor(selected ? R.color.dlg_white : R.color.dlg_black));
    }

    @Nullable
    private Integer rangeHintRes() {
        if (mode != MODE_RANGE) return null;
        if (rangeEnd == null) return R.string.offline_episode_hint_start_moved;
        if (OfflineSelectionRules.endBeforeStart(rangeStart, rangeEnd)) {
            return R.string.offline_episode_hint_end_before_start;
        }
        return null;
    }

    private boolean isValidSelection() {
        if (mode != MODE_RANGE) return true;
        if (rangeEnd == null || OfflineSelectionRules.endBeforeStart(rangeStart, rangeEnd)) return false;
        return OfflineSelectionRules.range(names.length, rangeStart, rangeEnd).length > 0;
    }

    private String labelAt(int index) {
        if (index < 0 || index >= labels.length) return "";
        return labels[index];
    }

    private List<Integer> selectedIndices() {
        int count = names.length;
        int[] raw;
        if (mode == MODE_ALL) {
            raw = new int[count];
            for (int i = 0; i < count; i++) raw[i] = i;
        } else if (mode == MODE_SINGLE) {
            raw = new int[]{singleIndex};
        } else {
            if (rangeEnd == null || OfflineSelectionRules.endBeforeStart(rangeStart, rangeEnd)) {
                return Collections.emptyList();
            }
            raw = OfflineSelectionRules.range(count, rangeStart, rangeEnd);
        }
        List<Integer> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int index : raw) {
            if (index < 0 || index >= targetIds.length) continue;
            String id = targetIds[index];
            if (id == null || id.isEmpty() || !seen.add(id)) continue;
            result.add(index);
        }
        return result;
    }

    @Nullable
    private OfflineSeriesDownloads.SelectionSummary inspect(List<Integer> chosen) {
        if (!isAdded() || chosen.isEmpty()) {
            return new OfflineSeriesDownloads.SelectionSummary(Collections.emptyList(), 0, 0, 0, 0);
        }
        List<String> ids = new ArrayList<>(chosen.size());
        for (int index : chosen) ids.add(targetIds[index]);
        try {
            return OfflineSeriesDownloads.inspect(requireContext().getApplicationContext(), groupId, ids);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void renderChips(List<Integer> chosen) {
        previewChips.removeAllViews();
        int total = chosen.size();
        if (total <= 0) return;
        boolean collapsed = total > EXPAND_THRESHOLD && !expanded;
        int show = collapsed ? Math.min(COLLAPSED_CHIPS, total) : total;
        for (int i = 0; i < show; i++) {
            addChip(labelAt(chosen.get(i)), false);
        }
        if (collapsed) {
            addChip(getString(R.string.offline_episode_more_chips, total - show), true);
        }
    }

    private void addChip(CharSequence text, boolean muted) {
        TextView chip = new TextView(requireContext());
        chip.setText(text);
        chip.setTextSize(12);
        chip.setTextColor(requireContext().getColor(muted ? R.color.dlg_secondary : R.color.dlg_black));
        chip.setBackgroundResource(R.drawable.dlg_bg_chip);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMaxWidth(ResUtil.dp2px(180));
        int h = ResUtil.dp2px(10);
        int v = ResUtil.dp2px(5);
        chip.setPadding(h, v, h, v);
        FlexboxLayout.LayoutParams params = new FlexboxLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, ResUtil.dp2px(8), ResUtil.dp2px(8));
        previewChips.addView(chip, params);
    }

    private void confirm() {
        if (submitting || listener == null) return;
        List<Integer> chosen = selectedIndices();
        if (chosen.isEmpty() || !isValidSelection()) return;
        submitting = true;
        render();
        boolean close;
        try {
            close = listener.onSubmit(new ArrayList<>(chosen));
        } catch (RuntimeException error) {
            close = false;
            if (isAdded()) {
                Toast.makeText(requireContext(), R.string.offline_series_download_failed, Toast.LENGTH_SHORT).show();
            }
        } finally {
            submitting = false;
        }
        if (!isAdded()) return;
        if (close) dismissAllowingStateLoss();
        else render();
    }
}
