package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.databinding.DialogParallelBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.setting.PlayerSetting;

// 电视版全屏控制栏的多线程选择弹窗：与引擎选择弹窗同款底部芯片样式，
// 芯片可聚焦、默认聚焦当前值，遥控器左右移动 + 确认选择，返回键关闭
public final class ParallelDialog extends BaseBottomSheetDialog {

    private DialogParallelBinding binding;
    private PlayerManager player;
    private Runnable onChanged;

    public static void show(FragmentActivity activity, Runnable onChanged) {
        FragmentManager manager = activity.getSupportFragmentManager();
        if (manager.isStateSaved()) return;
        for (Fragment fragment : manager.getFragments()) if (fragment instanceof ParallelDialog) return;
        ParallelDialog dialog = new ParallelDialog();
        dialog.onChanged = onChanged;
        dialog.show(manager, null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogParallelBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        PlaybackDialog.observe(this, this::bindPlayer);
    }

    private void bindPlayer(PlayerManager player) {
        this.player = player;
        int threads = PlayerSetting.getParallelThreads();
        binding.off.setSelected(threads == 0);
        binding.t2.setSelected(threads == 2);
        binding.t3.setSelected(threads == 3);
        binding.t4.setSelected(threads == 4);
        binding.t6.setSelected(threads == 6);
        binding.t8.setSelected(threads == 8);
        chip(threads).requestFocus();
    }

    @Override
    protected void initEvent() {
        binding.off.setOnClickListener(view -> select(0));
        binding.t2.setOnClickListener(view -> select(2));
        binding.t3.setOnClickListener(view -> select(3));
        binding.t4.setOnClickListener(view -> select(4));
        binding.t6.setOnClickListener(view -> select(6));
        binding.t8.setOnClickListener(view -> select(8));
    }

    private View chip(int threads) {
        return switch (threads) {
            case 2 -> binding.t2;
            case 3 -> binding.t3;
            case 4 -> binding.t4;
            case 6 -> binding.t6;
            case 8 -> binding.t8;
            default -> binding.off;
        };
    }

    private void select(int threads) {
        PlayerSetting.putParallelThreads(threads);
        if (PlaybackDialog.isCurrentPlayer(this, player)) player.restartForDataSourceChange();
        if (onChanged != null) onChanged.run();
        dismiss();
    }

    @Override
    public void onDestroyView() {
        binding = null;
        player = null;
        onChanged = null;
        super.onDestroyView();
    }
}
