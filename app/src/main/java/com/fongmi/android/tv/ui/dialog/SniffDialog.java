package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.databinding.DialogSniffBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.ui.adapter.SniffAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;

/**
 * 嗅探地址选择：列出同页嗅探到的全部视频地址，点选切换播放（保持进度）。
 */
public final class SniffDialog extends BaseBottomSheetDialog implements SniffAdapter.OnClickListener {

    private DialogSniffBinding binding;
    private SniffAdapter adapter;
    private PlayerManager player;

    public static void show(FragmentActivity activity) {
        FragmentManager manager = activity.getSupportFragmentManager();
        if (manager.isStateSaved()) return;
        for (Fragment fragment : manager.getFragments()) if (fragment instanceof SniffDialog) return;
        new SniffDialog().show(manager, null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogSniffBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        PlaybackDialog.observe(this, this::bindPlayer);
    }

    private void bindPlayer(PlayerManager player) {
        this.player = player;
        if (player == null) return;
        adapter = new SniffAdapter(this, player.getSniffCandidates(), player.getSniffIndex());
        binding.recycler.setAdapter(adapter);
        binding.recycler.setItemAnimator(null);
        binding.recycler.addItemDecoration(new SpaceItemDecoration(8));
        binding.recycler.post(() -> binding.recycler.scrollToPosition(adapter.getSelected()));
    }

    @Override
    public void onItemClick(int position) {
        if (!PlaybackDialog.isCurrentPlayer(this, player)) return;
        player.playSniffCandidate(position);
        dismiss();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (adapter != null && adapter.getItemCount() == 0) dismiss();
    }

    @Override
    public void onDestroyView() {
        binding = null;
        adapter = null;
        player = null;
        super.onDestroyView();
    }
}
