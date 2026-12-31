package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.OneShotPreDrawListener;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Parse;
import com.fongmi.android.tv.utils.Util;
import com.fongmi.android.tv.databinding.DialogParseBinding;
import com.fongmi.android.tv.ui.adapter.ParseAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;

public class ParseDialog extends BaseBottomSheetDialog implements ParseAdapter.OnClickListener {

    private DialogParseBinding binding;
    private ParseAdapter adapter;

    public static ParseDialog create() {
        return new ParseDialog();
    }

    public void show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof ParseDialog) return;
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogParseBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        adapter = new ParseAdapter(this);
        binding.recycler.setAdapter(adapter);
        binding.recycler.setHasFixedSize(true);
        binding.recycler.setItemAnimator(null);
        binding.recycler.addItemDecoration(new SpaceItemDecoration(8));
        int selected = adapter.getPosition();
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
    public void onItemClick(Parse item) {
        ((Listener) requireActivity()).onParse(item);
        dismiss();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (adapter.getItemCount() == 0) dismiss();
    }

    public interface Listener {

        void onParse(Parse item);
    }
}
