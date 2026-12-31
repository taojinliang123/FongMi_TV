package com.fongmi.android.tv.ui.dialog;

import android.view.View;

import androidx.core.view.OneShotPreDrawListener;

import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogDohBinding;
import com.fongmi.android.tv.ui.adapter.DohAdapter;
import com.fongmi.android.tv.ui.custom.SpaceItemDecoration;
import com.github.catvod.bean.Doh;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class DohDialog extends BaseAlertDialog implements DohAdapter.OnClickListener {

    private DialogDohBinding binding;
    private DohAdapter adapter;
    private int index;

    public static DohDialog create() {
        return new DohDialog();
    }

    public DohDialog index(int index) {
        this.index = index;
        return this;
    }

    public void show(FragmentActivity activity) {
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = DialogDohBinding.inflate(getLayoutInflater());
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return builder().setView(getBinding().getRoot());
    }

    @Override
    protected void initView() {
        adapter = new DohAdapter(this);
        adapter.setSelect(index);
        binding.recycler.setAdapter(adapter);
        binding.recycler.setHasFixedSize(true);
        binding.recycler.addItemDecoration(new SpaceItemDecoration(1, 16));
        int selected = Math.max(0, Math.min(adapter.getSelect(), adapter.getItemCount() - 1));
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
    public void onItemClick(Doh item) {
        ((Listener) requireActivity()).setDoh(item);
        dismiss();
    }

    @Override
    public void onStart() {
        super.onStart();
        setWidth(0.4f);
    }

    public interface Listener {

        void setDoh(Doh doh);
    }
}