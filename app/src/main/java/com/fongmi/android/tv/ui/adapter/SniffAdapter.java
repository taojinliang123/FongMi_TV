package com.fongmi.android.tv.ui.adapter;

import android.net.Uri;
import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.databinding.AdapterSniffBinding;
import com.fongmi.android.tv.impl.ParseCandidate;

import java.util.List;

public class SniffAdapter extends RecyclerView.Adapter<SniffAdapter.ViewHolder> {

    private final OnClickListener listener;
    private final List<ParseCandidate> mItems;
    private final int selected;

    public SniffAdapter(OnClickListener listener, List<ParseCandidate> items, int selected) {
        this.listener = listener;
        this.mItems = items;
        this.selected = selected;
    }

    public interface OnClickListener {

        void onItemClick(int position);
    }

    public int getSelected() {
        return Math.clamp(selected, 0, Math.max(0, mItems.size() - 1));
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterSniffBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        ParseCandidate item = mItems.get(position);
        holder.binding.text.setText(label(item));
        holder.binding.text.setSelected(position == selected);
        holder.binding.text.setOnClickListener(view -> listener.onItemClick(position));
    }

    private static String label(ParseCandidate candidate) {
        Uri uri = Uri.parse(candidate.url());
        String host = uri.getHost();
        String path = uri.getPath();
        String text = (host == null ? "" : host) + (path == null ? "" : path);
        return text.isEmpty() ? candidate.url() : text;
    }

    static class ViewHolder extends RecyclerView.ViewHolder {

        private final AdapterSniffBinding binding;

        ViewHolder(@NonNull AdapterSniffBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
