package com.fongmi.android.tv.ui.activity;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivityDownloadBinding;
import com.fongmi.android.tv.download.DownloadManager;
import com.fongmi.android.tv.download.DownloadStorage;
import com.fongmi.android.tv.download.DownloadTask;
import com.fongmi.android.tv.setting.DownloadSetting;
import com.fongmi.android.tv.ui.adapter.DownloadAdapter;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.utils.Notify;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;
import java.util.List;

// 下载管理（仅手机版）：目录选择、下载器选择（内置 / 1DM）、任务列表（暂停/继续/删除/播本地）
public class DownloadActivity extends BaseActivity implements DownloadAdapter.OnClickListener {

    private ActivityDownloadBinding mBinding;
    private DownloadAdapter mAdapter;
    private final DownloadManager.Listener mListener = () -> App.post(this::refreshTasks);

    private final ActivityResultLauncher<Uri> mTreeLauncher = registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
        if (uri == null) return;
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Exception ignored) {
        }
        DownloadSetting.putDirUri(uri.toString());
        refreshHeads();
    });

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivityDownloadBinding.inflate(getLayoutInflater());
    }

    @Override
    public void setSupportActionBar(@Nullable Toolbar toolbar) {
        super.setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) getSupportActionBar().setDisplayHomeAsUpEnabled(true);
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        setSupportActionBar(mBinding.toolbar);
        mBinding.recycler.setLayoutManager(new LinearLayoutManager(this));
        mBinding.recycler.setAdapter(mAdapter = new DownloadAdapter(this));
        mBinding.dirRow.setOnClickListener(view -> onDir());
        mBinding.engineRow.setOnClickListener(view -> onEngine());
        refreshHeads();
        refreshTasks();
        DownloadManager.get().addListener(mListener);
    }

    @Override
    protected void onDestroy() {
        DownloadManager.get().removeListener(mListener);
        super.onDestroy();
    }

    private void refreshHeads() {
        mBinding.dirText.setText(DownloadSetting.hasCustomDir() ? DownloadStorage.displayDir() : getString(R.string.download_dir_default));
        mBinding.engineText.setText(DownloadSetting.isOneDm() ? R.string.download_engine_onedm : R.string.download_engine_builtin);
    }

    private void refreshTasks() {
        if (mBinding == null) return;
        List<DownloadTask> tasks = DownloadManager.get().tasks();
        mAdapter.setItems(tasks);
        mBinding.empty.setVisibility(tasks.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void onDir() {
        if (!DownloadSetting.hasCustomDir()) {
            mTreeLauncher.launch(null);
            return;
        }
        String[] items = {getString(R.string.download_change_dir), getString(R.string.download_reset_dir)};
        new MaterialAlertDialogBuilder(this).setItems(items, (dialog, which) -> {
            if (which == 0) mTreeLauncher.launch(null);
            else {
                DownloadSetting.putDirUri("");
                refreshHeads();
            }
        }).show();
    }

    private void onEngine() {
        String[] items = {getString(R.string.download_engine_builtin), getString(R.string.download_engine_onedm)};
        new MaterialAlertDialogBuilder(this).setTitle(R.string.download_engine).setNegativeButton(R.string.dialog_negative, null).setSingleChoiceItems(items, DownloadSetting.getEngine(), (dialog, which) -> {
            DownloadSetting.putEngine(which);
            refreshHeads();
            dialog.dismiss();
        }).show();
    }

    @Override
    public void onAction(DownloadTask task) {
        switch (task.status) {
            case DownloadTask.RUNNING, DownloadTask.WAITING -> DownloadManager.get().pause(task.id);
            case DownloadTask.PAUSED, DownloadTask.FAILED -> DownloadManager.get().resume(task.id);
            case DownloadTask.DONE -> play(task);
        }
    }

    @Override
    public void onDelete(DownloadTask task) {
        new MaterialAlertDialogBuilder(this).setTitle(task.title()).setNegativeButton(R.string.dialog_negative, null).setNeutralButton(R.string.download_delete_task, (dialog, which) -> DownloadManager.get().remove(task.id, false)).setPositiveButton(R.string.download_delete_file, (dialog, which) -> DownloadManager.get().remove(task.id, true)).show();
    }

    private void play(DownloadTask task) {
        if (task.resultUri == null || task.resultUri.isEmpty()) return;
        try {
            Uri uri = task.resultUri.startsWith("content://") ? Uri.parse(task.resultUri) : FileProvider.getUriForFile(this, getPackageName() + ".provider", new File(task.resultUri));
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "video/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(intent);
        } catch (Exception e) {
            Notify.show(e.getMessage() == null ? task.fileName : e.getMessage());
        }
    }
}
