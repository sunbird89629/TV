package com.fongmi.android.tv.ui.dialog;

import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.Updater;
import com.fongmi.android.tv.databinding.DialogUpdateBinding;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.text.NumberFormat;

public class UpdateDialog extends BaseBottomSheetDialog {

    public static final String TAG = "update";

    private DialogUpdateBinding binding;

    public static UpdateDialog create() {
        UpdateDialog dialog = new UpdateDialog();
        dialog.setArguments(new Bundle());
        return dialog;
    }

    public UpdateDialog title(String title) {
        requireArguments().putString("title", title);
        return this;
    }

    public UpdateDialog desc(String desc) {
        requireArguments().putString("desc", desc);
        return this;
    }

    public UpdateDialog show(FragmentActivity activity) {
        show(activity.getSupportFragmentManager(), TAG);
        return this;
    }

    @NonNull
    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogUpdateBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        if (getDialog() instanceof BottomSheetDialog sheet) {
            int height = requireActivity().getWindow().getDecorView().getHeight();
            if (height == 0) height = getResources().getDisplayMetrics().heightPixels;
            sheet.getBehavior().setMaxHeight((int) (height * 0.88f));
        }
        binding.updateTitle.setText(requireArguments().getString("title"));
        UpdateNotes.bind(binding.updateDesc, requireArguments().getString("desc", ""));
        int baseBottom = binding.getRoot().getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(binding.getRoot(), (view, insets) -> {
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            view.setPadding(view.getPaddingLeft(), view.getPaddingTop(), view.getPaddingRight(), baseBottom + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(binding.getRoot());
    }

    @Override
    protected void initEvent() {
        binding.updateCancel.setOnClickListener(Updater.get()::onCancel);
        binding.updateConfirm.setOnClickListener(Updater.get()::onConfirm);
    }

    @Override
    public void onStart() {
        super.onStart();
        Dialog dialog = getDialog();
        if (dialog instanceof BottomSheetDialog sheetDialog) {
            Window window = sheetDialog.getWindow();
            if (window != null) window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            FrameLayout sheet = sheetDialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                sheet.setBackgroundResource(R.drawable.update_sheet);
                ViewGroup.LayoutParams params = sheet.getLayoutParams();
                if (params != null) {
                    params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    sheet.setLayoutParams(params);
                }
            }
        }
        Updater.get().attach(this);
    }

    @Override
    public void onStop() {
        Updater.get().detach(this);
        super.onStop();
    }

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

    public void setState(boolean downloading, int progress, boolean ready) {
        if (binding == null) return;
        boolean paused = !downloading && !ready && Updater.get().isPaused();
        boolean verifying = downloading && (progress < 0 || progress >= 100);
        int percent = Math.max(0, Math.min(100, progress));
        boolean showStatus = downloading || paused || ready;
        binding.updateStatus.setVisibility(showStatus ? View.VISIBLE : View.GONE);
        if (showStatus) {
            if (verifying) {
                binding.updateStatusText.setText(R.string.update_verifying);
                binding.updateStatusPercent.setText("");
                binding.updateProgress.setProgressCompat(100, false);
                binding.updateProgress.setAlpha(0.45f);
            } else if (ready) {
                binding.updateStatusText.setText(R.string.update_verified);
                binding.updateStatusPercent.setText("");
                binding.updateProgress.setProgressCompat(100, false);
                binding.updateProgress.setAlpha(1f);
            } else if (paused) {
                binding.updateStatusText.setText(R.string.update_paused);
                binding.updateStatusPercent.setText(NumberFormat.getPercentInstance().format(percent / 100.0));
                binding.updateProgress.setProgressCompat(percent, false);
                binding.updateProgress.setAlpha(1f);
            } else {
                binding.updateStatusText.setText(R.string.update_downloading);
                binding.updateStatusPercent.setText(NumberFormat.getPercentInstance().format(percent / 100.0));
                binding.updateProgress.setProgressCompat(percent, false);
                binding.updateProgress.setAlpha(1f);
            }
        }
        int cancelRes = downloading ? R.string.update_background : R.string.dialog_negative;
        binding.updateCancel.setText(cancelRes);
        int confirmRes;
        if (downloading) confirmRes = verifying ? R.string.update_verifying : R.string.update_pause_percent;
        else if (paused) confirmRes = R.string.transfer_resume;
        else if (ready) confirmRes = R.string.update_install;
        else confirmRes = R.string.update_confirm;
        String confirmText = downloading && !verifying
                ? getString(R.string.update_pause_percent, percent)
                : getString(confirmRes);
        binding.updateConfirm.setText(confirmText);
        binding.updateConfirm.setContentDescription(downloading && !verifying
                ? getString(R.string.update_pause_percent, percent) : confirmText);
        binding.updateConfirm.setEnabled(!verifying);
        binding.updateConfirm.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(requireContext(),
                verifying ? R.color.update_track : R.color.update_foreground)));
        binding.updateConfirm.setTextColor(ContextCompat.getColor(requireContext(),
                verifying ? R.color.update_secondary : R.color.update_surface));
    }
}
