package com.fongmi.android.tv.ui.dialog;

import android.view.View;

import androidx.core.view.OneShotPreDrawListener;

import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.databinding.DialogLiveBinding;
import com.fongmi.android.tv.impl.LiveListener;
import com.fongmi.android.tv.ui.adapter.LiveAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

public class LiveDialog extends BaseAlertDialog implements LiveAdapter.OnClickListener {

    private DialogLiveBinding binding;
    private LiveAdapter adapter;
    private boolean action;

    public static LiveDialog create() {
        return new LiveDialog();
    }

    public LiveDialog action() {
        action = true;
        return this;
    }

    public void show(FragmentActivity activity) {
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = DialogLiveBinding.inflate(getLayoutInflater());
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return builder().setView(getBinding().getRoot());
    }

    @Override
    protected void initView() {
        adapter = new LiveAdapter(this);
        adapter.setAction(action);
        binding.recycler.setAdapter(adapter);
        binding.recycler.setHasFixedSize(true);
        binding.recycler.setItemAnimator(null);
        binding.recycler.addItemDecoration(new SpaceItemDecoration(1, 16));
        int selected = Math.max(0, Math.min(LiveConfig.getHomeIndex(), adapter.getItemCount() - 1));
        binding.recycler.scrollToPosition(selected);
        if (adapter.getItemCount() > 0) {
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
        return view != null && focusItem(view);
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

    private boolean focusItem(View view) {
        if (view.requestFocus()) return true;
        View text = view.findViewById(R.id.text);
        return text != null && text.requestFocus();
    }

    @Override
    public void onItemClick(Live item) {
        ((LiveListener) requireActivity()).setLive(item);
        dismiss();
    }

    @Override
    public void onBootClick(int position, Live item) {
        item.boot(!item.isBoot()).saveSettings();
        adapter.notifyItemChanged(position);
    }

    @Override
    public void onPassClick(int position, Live item) {
        item.pass(!item.isPass()).saveSettings();
        adapter.notifyItemChanged(position);
    }

    @Override
    public boolean onBootLongClick(Live item) {
        boolean result = !item.isBoot();
        List<Live> lives = LiveConfig.get().getLives();
        lives.forEach(live -> live.boot(result));
        Live.saveSettings(lives);
        adapter.notifyItemRangeChanged(0, adapter.getItemCount());
        return true;
    }

    @Override
    public boolean onPassLongClick(Live item) {
        boolean result = !item.isPass();
        List<Live> lives = LiveConfig.get().getLives();
        lives.forEach(live -> live.pass(result));
        Live.saveSettings(lives);
        adapter.notifyItemRangeChanged(0, adapter.getItemCount());
        return true;
    }

    @Override
    public void onStart() {
        super.onStart();
        if (adapter.getItemCount() == 0) dismiss();
        else setWidth(0.4f);
    }
}
