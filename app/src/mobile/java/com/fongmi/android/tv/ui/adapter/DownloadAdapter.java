package com.fongmi.android.tv.ui.adapter;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.AdapterDownloadBinding;
import com.fongmi.android.tv.download.DownloadService;
import com.fongmi.android.tv.download.DownloadTask;

import java.util.ArrayList;
import java.util.List;

public class DownloadAdapter extends RecyclerView.Adapter<DownloadAdapter.ViewHolder> {

    public interface OnClickListener {
        void onAction(DownloadTask task);

        void onDelete(DownloadTask task);
    }

    private final OnClickListener listener;
    private final List<DownloadTask> items = new ArrayList<>();

    public DownloadAdapter(OnClickListener listener) {
        this.listener = listener;
    }

    public void setItems(List<DownloadTask> tasks) {
        items.clear();
        items.addAll(tasks);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(AdapterDownloadBinding.inflate(LayoutInflater.from(parent.getContext()), parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        DownloadTask task = items.get(position);
        holder.binding.title.setText(task.title());
        holder.binding.status.setText(statusText(holder, task));
        int percent = task.percent();
        holder.binding.progress.setIndeterminate(task.status == DownloadTask.RUNNING && percent < 0);
        holder.binding.progress.setProgress(Math.max(0, percent));
        holder.binding.action.setText(actionText(holder, task));
        holder.binding.action.setOnClickListener(view -> listener.onAction(task));
        holder.binding.delete.setOnClickListener(view -> listener.onDelete(task));
    }

    private String statusText(ViewHolder holder, DownloadTask task) {
        String state = holder.binding.getRoot().getContext().getString(switch (task.status) {
            case DownloadTask.RUNNING -> R.string.download_running;
            case DownloadTask.PAUSED -> R.string.download_paused;
            case DownloadTask.DONE -> R.string.download_done;
            case DownloadTask.FAILED -> R.string.download_failed;
            default -> R.string.download_waiting;
        });
        StringBuilder builder = new StringBuilder(state);
        if (task.status == DownloadTask.FAILED && task.error != null && !task.error.isEmpty()) builder.append("：").append(task.error);
        if (task.isHls() && task.totalSegs > 0) builder.append(" · ").append(task.doneSegs).append("/").append(task.totalSegs);
        else if (task.totalBytes > 0) builder.append(" · ").append(DownloadService.formatSize(task.doneBytes)).append("/").append(DownloadService.formatSize(task.totalBytes));
        else if (task.doneBytes > 0) builder.append(" · ").append(DownloadService.formatSize(task.doneBytes));
        if (task.status == DownloadTask.RUNNING && task.speed > 0) builder.append(" · ").append(DownloadService.formatSize(task.speed)).append("/s");
        int percent = task.percent();
        if (task.status == DownloadTask.RUNNING && percent >= 0) builder.append(" · ").append(percent).append("%");
        return builder.toString();
    }

    private int actionText(ViewHolder holder, DownloadTask task) {
        return switch (task.status) {
            case DownloadTask.RUNNING, DownloadTask.WAITING -> R.string.download_pause;
            case DownloadTask.PAUSED -> R.string.download_resume;
            case DownloadTask.FAILED -> R.string.download_retry;
            case DownloadTask.DONE -> R.string.download_play;
            default -> R.string.download_resume;
        };
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        final AdapterDownloadBinding binding;

        ViewHolder(AdapterDownloadBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
