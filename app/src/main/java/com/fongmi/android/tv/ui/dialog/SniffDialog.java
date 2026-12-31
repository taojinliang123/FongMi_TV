package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.OneShotPreDrawListener;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogSniffBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.ui.adapter.SniffAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;
import com.fongmi.android.tv.utils.Util;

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
        int selected = adapter.getSelected();
        binding.recycler.scrollToPosition(selected);
        if (Util.isLeanback() && adapter.getItemCount() > 0) {
            binding.getRoot().setFocusableInTouchMode(true);
            binding.getRoot().requestFocus();
            OneShotPreDrawListener.add(binding.recycler, () -> onPreDraw(selected));
        }
    }

    private void onPreDraw(int selected) {
        if (binding == null) return;
        if (!tryFocus(selected)) retryFocus(selected, 10);
        binding.getRoot().setFocusableInTouchMode(false);
        binding.getRoot().setFocusable(false);
    }

    private boolean tryFocus(int selected) {
        View view = binding.recycler.getLayoutManager().findViewByPosition(selected);
        return view != null && view.requestFocus();
    }

    private void retryFocus(int selected, int attempts) {
        if (binding == null || attempts <= 0) return;
        binding.recycler.scrollToPosition(selected);
        binding.recycler.postDelayed(() -> {
            if (binding == null) return;
            View focused = binding.getRoot().findFocus();
            if (focused != null && focused != binding.getRoot()) return;
            if (!tryFocus(selected)) retryFocus(selected, attempts - 1);
        }, 50);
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
        restoreEntryFocus();
        binding = null;
        adapter = null;
        player = null;
        super.onDestroyView();
    }

    private void restoreEntryFocus() {
        if (!Util.isLeanback() || getActivity() == null) return;
        int[] ids = {R.id.sniff, R.id.quality, R.id.episode, R.id.flag, R.id.video};
        for (int id : ids) {
            View view = getActivity().findViewById(id);
            if (view != null && view.isShown()) {
                view.post(view::requestFocus);
                return;
            }
        }
    }
}
