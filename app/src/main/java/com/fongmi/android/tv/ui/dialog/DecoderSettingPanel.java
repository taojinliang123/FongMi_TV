package com.fongmi.android.tv.ui.dialog;

import android.view.View;

import androidx.media3.common.C;
import com.fongmi.android.tv.player.DecodeMode;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogDecoderModeBinding;
import com.fongmi.android.tv.databinding.ViewDecoderModeRowBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.google.android.material.button.MaterialButton;

import java.util.List;

final class DecoderSettingPanel {

    private final DialogDecoderModeBinding binding;
    private final PlayerManager player;
    private int trackType = C.TRACK_TYPE_VIDEO;

    DecoderSettingPanel(DialogDecoderModeBinding binding, PlayerManager player) {
        this.binding = binding;
        this.player = player;
    }

    void bind() {
        binding.auto.title.setText(R.string.decoder_mode_auto);
        binding.auto.summary.setText(R.string.decoder_mode_auto_detail);
        binding.hardware.title.setText(R.string.decoder_mode_hardware);
        binding.hardware.summary.setText(R.string.decoder_mode_hardware_detail);
        binding.software.title.setText(R.string.decoder_mode_software);
        binding.software.summary.setText(R.string.decoder_mode_software_detail);
        binding.ffmpeg.title.setText(R.string.decoder_mode_ffmpeg);
        binding.ffmpeg.summary.setText(R.string.decoder_mode_ffmpeg_detail);
        binding.tabGroup.setVisibility(View.VISIBLE);
        trackType = C.TRACK_TYPE_VIDEO;
        SettingPanelViews.bindTabs(binding.tabGroup, getTabs(), index -> {
            trackType = index == 0 ? C.TRACK_TYPE_VIDEO : C.TRACK_TYPE_AUDIO;
            showModes();
        });
        PlaybackDialogFocus.selectFirstTab(binding.getRoot(), binding.tabGroup, binding.tabVideo);
        showModes();
    }

    void release() {
        binding.tabGroup.clearOnButtonCheckedListeners();
        binding.auto.getRoot().setOnClickListener(null);
        binding.hardware.getRoot().setOnClickListener(null);
        binding.software.getRoot().setOnClickListener(null);
        binding.ffmpeg.getRoot().setOnClickListener(null);
    }

    private MaterialButton[] getTabs() {
        return new MaterialButton[]{binding.tabVideo, binding.tabAudio};
    }

    private void showModes() {
        List<DecodeMode> modes = player.getSupportedDecoderModes(trackType);
        DecodeMode selected = player.getDecoderMode(trackType);
        binding.unavailable.setVisibility(modes.isEmpty() ? View.VISIBLE : View.GONE);
        bindMode(binding.auto, DecodeMode.AUTO, modes, selected);
        bindMode(binding.hardware, DecodeMode.HARDWARE, modes, selected);
        bindMode(binding.software, DecodeMode.SOFTWARE, modes, selected);
        bindMode(binding.ffmpeg, DecodeMode.FFMPEG, modes, selected);
    }

    private void bindMode(ViewDecoderModeRowBinding row, DecodeMode mode, List<DecodeMode> modes, DecodeMode selected) {
        row.getRoot().setVisibility(modes.contains(mode) ? View.VISIBLE : View.GONE);
        row.getRoot().setSelected(mode == selected);
        row.getRoot().setContentDescription(row.title.getText() + ", " + row.summary.getText());
        row.getRoot().setOnClickListener(view -> selectMode(mode));
    }

    private void selectMode(DecodeMode mode) {
        if (player.isReleased() || mode == player.getDecoderMode(trackType)) return;
        player.setDecoderMode(trackType, mode);
        showModes();
    }
}
