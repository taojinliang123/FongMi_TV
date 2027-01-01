package com.fongmi.android.tv.ui.fragment;

import android.content.Intent;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.documentfile.provider.DocumentFile;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.BuildConfig;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.Updater;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Live;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.databinding.FragmentSettingBinding;
import com.fongmi.android.tv.db.BackupManager;
import com.fongmi.android.tv.event.ConfigEvent;
import com.fongmi.android.tv.event.RefreshEvent;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.impl.ConfigListener;
import com.fongmi.android.tv.impl.LiveListener;
import com.fongmi.android.tv.impl.SiteListener;
import com.fongmi.android.tv.localpack.LocalPackageDownloader;
import com.fongmi.android.tv.server.LogSession;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.activity.DownloadActivity;
import com.fongmi.android.tv.ui.activity.HomeActivity;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.dialog.ConfigDialog;
import com.fongmi.android.tv.ui.dialog.DeviceConnectDialog;
import com.fongmi.android.tv.ui.dialog.HistoryDialog;
import com.fongmi.android.tv.ui.dialog.LiveDialog;
import com.fongmi.android.tv.ui.dialog.RestoreDialog;
import com.fongmi.android.tv.ui.dialog.SiteDialog;
import com.fongmi.android.tv.ui.dialog.ThemeDialog;
import com.fongmi.android.tv.utils.FileUtil;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.PermissionUtil;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.bean.Doh;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Prefers;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import androidx.appcompat.app.AlertDialog;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.List;

public class SettingFragment extends BaseFragment implements ConfigListener, SiteListener, LiveListener, ThemeDialog.Listener {

    private FragmentSettingBinding mBinding;
    private String[] size;
    private LocalPackageDownloader localPack;
    private AlertDialog localPackDialog;

    private final ActivityResultLauncher<Uri> localPackLauncher = registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), uri -> {
        if (uri == null) return;
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            requireContext().getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Exception ignored) {
        }
        Prefers.put("local_pack_dir", uri.toString());
        setLocalPackText();
        showLocalPackMenu();
    });

    public static SettingFragment newInstance() {
        return new SettingFragment();
    }

    private String getThemeText() {
        int color = Setting.getThemeColor();
        if (color == -1) return getString(R.string.setting_off);
        return getString(color == 0 ? R.string.setting_auto : R.string.setting_custom);
    }

    private int getDohIndex() {
        return Math.max(0, VodConfig.get().getDoh().indexOf(Doh.objectFrom(Setting.getDoh())));
    }

    private String[] getDohList() {
        List<String> list = new ArrayList<>();
        for (Doh item : VodConfig.get().getDoh()) list.add(item.getName());
        return list.toArray(new String[0]);
    }

    private HomeActivity getRoot() {
        return (HomeActivity) requireActivity();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return mBinding = FragmentSettingBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        if (!EventBus.getDefault().isRegistered(this)) EventBus.getDefault().register(this);
        mBinding.vodUrl.setText(VodConfig.getDesc());
        mBinding.liveUrl.setText(LiveConfig.getDesc());
        mBinding.wallUrl.setText(WallConfig.getDesc());
        mBinding.versionText.setText(BuildConfig.VERSION_NAME);
        setOtherText();
        setCacheText();
        setLocalPackText();
    }

    private void setOtherText() {
        mBinding.themeColorText.setText(getThemeText());
        mBinding.dohText.setText(getDohList()[getDohIndex()]);
        mBinding.incognitoText.setText(Setting.getSwitch(Setting.isIncognito()));
        mBinding.debugText.setText(Setting.getSwitch(LogSession.get().isRunning()));
        mBinding.sizeText.setText((size = ResUtil.getStringArray(R.array.select_size))[PlayerSetting.getSize()]);
    }

    private void setCacheText() {
        FileUtil.getCacheSize(new Callback() {
            @Override
            public void success(String result) {
                mBinding.cacheText.setText(result);
            }
        });
    }

    @Override
    protected void initEvent() {
        mBinding.vod.setOnClickListener(this::onVod);
        mBinding.doh.setOnClickListener(this::setDoh);
        mBinding.live.setOnClickListener(this::onLive);
        mBinding.wall.setOnClickListener(this::onWall);
        mBinding.size.setOnClickListener(this::setSize);
        mBinding.cache.setOnClickListener(this::onCache);
        mBinding.debug.setOnClickListener(this::onDebug);
        mBinding.backup.setOnClickListener(this::onBackup);
        mBinding.player.setOnClickListener(this::onPlayer);
        mBinding.module.setVisibility(android.view.View.GONE); // 模块管理入口隐藏
        mBinding.download.setOnClickListener(this::onDownload);
        mBinding.localPack.setOnClickListener(this::onLocalPack);
        mBinding.danmaku.setOnClickListener(this::onDanmaku);
        mBinding.restore.setOnClickListener(this::onRestore);
        mBinding.version.setOnClickListener(this::onVersion);
        mBinding.vod.setOnLongClickListener(this::onVodEdit);
        mBinding.vodHome.setOnClickListener(this::onVodHome);
        mBinding.live.setOnLongClickListener(this::onLiveEdit);
        mBinding.liveHome.setOnClickListener(this::onLiveHome);
        mBinding.wall.setOnLongClickListener(this::onWallEdit);
        mBinding.incognito.setOnClickListener(this::setIncognito);
        mBinding.vodHistory.setOnClickListener(this::onVodHistory);
        mBinding.themeColor.setOnClickListener(this::onThemeColor);
        mBinding.liveHistory.setOnClickListener(this::onLiveHistory);
        mBinding.wallDefault.setOnClickListener(this::setWallDefault);
        mBinding.wallRefresh.setOnClickListener(this::setWallRefresh);
        mBinding.wallRefresh.setOnLongClickListener(this::onWallHistory);
        mBinding.settingToolbar.setOnMenuItemClickListener(this::onMenuItemClick);
    }

    private boolean onMenuItemClick(MenuItem item) {
        if (item.getItemId() != R.id.deviceConnect) return false;
        DeviceConnectDialog.show(requireActivity());
        return true;
    }

    @Override
    public void setConfig(Config config) {
        if (config.getUrl().startsWith("file")) PermissionUtil.requestFile(this, allGranted -> load(config));
        else load(config);
    }

    private void load(Config config) {
        switch (config.getType()) {
            case 0:
                VodConfig.load(config, getCallback());
                break;
            case 1:
                LiveConfig.load(config, getCallback());
                break;
            case 2:
                Setting.putWall(0);
                WallConfig.load(config, getCallback());
                break;
        }
    }

    private Callback getCallback() {
        return new Callback() {
            @Override
            public void start() {
                Notify.progress(requireActivity());
            }

            @Override
            public void success() {
                Notify.dismiss();
                setCacheText();
            }

            @Override
            public void error(String msg) {
                Notify.dismiss();
                Notify.show(msg);
            }
        };
    }

    @Override
    public void setSite(Site item) {
        VodConfig.get().setHome(item);
    }

    @Override
    public void setLive(Live item) {
        LiveConfig.get().setHome(item);
    }

    @Override
    public void setTheme(int color) {
        Setting.putThemeColor(color);
        RefreshEvent.theme();
    }

    private void onVod(View view) {
        ConfigDialog.create().vod().show(this);
    }

    private void onLive(View view) {
        ConfigDialog.create().live().show(this);
    }

    private void onWall(View view) {
        ConfigDialog.create().wall().show(this);
    }

    private boolean onVodEdit(View view) {
        ConfigDialog.create().vod().edit().show(this);
        return true;
    }

    private boolean onLiveEdit(View view) {
        ConfigDialog.create().live().edit().show(this);
        return true;
    }

    private boolean onWallEdit(View view) {
        ConfigDialog.create().wall().edit().show(this);
        return true;
    }

    private void onVodHome(View view) {
        SiteDialog.create().search().change().show(this);
    }

    private void onLiveHome(View view) {
        LiveDialog.show(this);
    }

    private void onVodHistory(View view) {
        HistoryDialog.create().vod().show(this);
    }

    private void onLiveHistory(View view) {
        HistoryDialog.create().live().show(this);
    }

    private void onPlayer(View view) {
        getRoot().change(2);
    }

    private void onModule(View view) {
        getRoot().change(6);
    }

    private void onDownload(View view) {
        startActivity(new Intent(getContext(), DownloadActivity.class));
    }

    private void setLocalPackText() {
        String dir = Prefers.getString("local_pack_dir", "");
        if (dir.isEmpty()) {
            mBinding.localPackText.setText(R.string.local_pack_pick);
            return;
        }
        try {
            DocumentFile tree = DocumentFile.fromTreeUri(requireContext(), Uri.parse(dir));
            String name = tree == null ? null : tree.getName();
            mBinding.localPackText.setText((name == null || name.isEmpty() ? dir : name) + " · " + getString(R.string.local_pack_start));
        } catch (Exception e) {
            mBinding.localPackText.setText(dir);
        }
    }

    private void onLocalPack(View view) {
        showLocalPackMenu();
    }

    // 二级菜单：输配置地址、选择路径、开始下载。只下输入地址，空地址不下。
    private void showLocalPackMenu() {
        if (!isAdded()) return;
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout layout = new LinearLayout(requireContext());
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad / 2, pad, 0);
        EditText input = new EditText(requireContext());
        input.setHint(R.string.local_pack_url_hint);
        input.setText(Prefers.getString("local_pack_url", ""));
        input.setSingleLine(false);
        layout.addView(input);
        TextView path = new TextView(requireContext());
        String dir = Prefers.getString("local_pack_dir", "");
        path.setText(dir.isEmpty() ? getString(R.string.local_pack_no_dir) : getString(R.string.local_pack_ready, localPackDirName(Uri.parse(dir))));
        path.setPadding(0, pad / 2, 0, 0);
        layout.addView(path);
        Switch absolute = new Switch(requireContext());
        absolute.setText(R.string.local_pack_absolute);
        absolute.setChecked(Prefers.getBoolean("local_pack_absolute", false));
        absolute.setPadding(0, pad / 2, 0, 0);
        layout.addView(absolute);
        Switch multithread = new Switch(requireContext());
        multithread.setText(R.string.local_pack_multithread);
        multithread.setChecked(Prefers.getBoolean("local_pack_multithread", true));
        multithread.setPadding(0, pad / 2, 0, 0);
        layout.addView(multithread);
        EditText threadCount = new EditText(requireContext());
        threadCount.setHint(R.string.local_pack_threads_hint);
        threadCount.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        threadCount.setText(String.valueOf(Prefers.getInt("local_pack_threads", 4)));
        threadCount.setEnabled(multithread.isChecked());
        multithread.setOnCheckedChangeListener((button, checked) -> threadCount.setEnabled(checked));
        layout.addView(threadCount);
        AlertDialog menu = new MaterialAlertDialogBuilder(requireActivity()).setTitle(R.string.setting_local_pack).setView(layout)
                .setPositiveButton(R.string.local_pack_start, null)
                .setNeutralButton(dir.isEmpty() ? R.string.local_pack_pick : R.string.local_pack_change_dir, (dialog, which) -> {
                    Prefers.put("local_pack_url", input.getText().toString().trim());
                    Prefers.put("local_pack_absolute", absolute.isChecked());
                    saveLocalPackThreads(multithread, threadCount);
                    localPackLauncher.launch(null);
                })
                .setNegativeButton(R.string.dialog_negative, null).create();
        menu.setOnShowListener(d -> menu.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String address = input.getText().toString().trim();
            if (address.isEmpty()) {
                Notify.show(R.string.local_pack_no_url);
                return;
            }
            Prefers.put("local_pack_url", address);
            Prefers.put("local_pack_absolute", absolute.isChecked());
            saveLocalPackThreads(multithread, threadCount);
            menu.dismiss();
            String saved = Prefers.getString("local_pack_dir", "");
            if (saved.isEmpty()) localPackLauncher.launch(null);
            else startLocalPack(Uri.parse(saved));
        }));
        menu.show();
    }

    private String localPackDirName(Uri uri) {
        try {
            DocumentFile tree = DocumentFile.fromTreeUri(requireContext(), uri);
            String name = tree == null ? null : tree.getName();
            if (name != null && !name.isEmpty()) return name;
        } catch (Exception ignored) {
        }
        return uri.toString();
    }

    private void saveLocalPackThreads(Switch multithread, EditText threadCount) {
        int threads = 4;
        try {
            threads = Integer.parseInt(threadCount.getText().toString().trim());
        } catch (Exception ignored) {
        }
        Prefers.put("local_pack_multithread", multithread.isChecked());
        Prefers.put("local_pack_threads", Math.max(1, Math.min(16, threads)));
    }

    private int localPackThreads() {
        if (!Prefers.getBoolean("local_pack_multithread", true)) return 1;
        return Math.max(1, Math.min(16, Prefers.getInt("local_pack_threads", 4)));
    }

    private void startLocalPack(Uri uri) {
        showLocalPackProgress();
        localPack = LocalPackageDownloader.start(uri, Prefers.getString("local_pack_url", ""), Prefers.getBoolean("local_pack_absolute", false), localPackThreads(), localPackListener());
    }

    private void showLocalPackProgress() {
        localPackDialog = new MaterialAlertDialogBuilder(requireActivity()).setTitle(R.string.setting_local_pack).setMessage(getString(R.string.local_pack_downloading, 0, 0)).setCancelable(false).setNegativeButton(R.string.dialog_negative, (dialog, which) -> {
            if (localPack != null) localPack.cancel();
        }).show();
    }

    private LocalPackageDownloader.Listener localPackListener() {
        return new LocalPackageDownloader.Listener() {
            @Override
            public void onProgress(int done, int total, String current) {
                App.post(() -> {
                    if (localPackDialog != null && localPackDialog.isShowing()) localPackDialog.setMessage(getString(R.string.local_pack_downloading, done, total) + "\n" + current);
                });
            }

            @Override
            public void onDone(List<String> success, List<String> failed, List<String> warnings, boolean cancelled, int retryable) {
                App.post(() -> {
                    if (localPackDialog != null) localPackDialog.dismiss();
                    if (!isAdded()) return;
                    StringBuilder message = new StringBuilder();
                    message.append(getString(R.string.local_pack_success_list)).append("\n");
                    for (String item : success) message.append(item).append("\n");
                    if (!failed.isEmpty()) {
                        message.append("\n").append(getString(R.string.local_pack_failed_list)).append("\n");
                        for (String item : failed) message.append(item).append("\n");
                    }
                    if (!warnings.isEmpty()) {
                        message.append("\n").append(getString(R.string.local_pack_warning_list)).append("\n");
                        for (String item : warnings) message.append(item).append("\n");
                    }
                    MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(requireActivity())
                            .setTitle(getString(cancelled ? R.string.local_pack_cancelled : R.string.local_pack_done, success.size(), failed.size()))
                            .setMessage(message.toString().trim())
                            .setPositiveButton(R.string.dialog_positive, (dialog, which) -> {
                                // 有失败项时旧包未替换，点确定放弃临时包
                                if (localPack != null) localPack.discard();
                            });
                    if (!cancelled && retryable > 0) {
                        builder.setNeutralButton(R.string.local_pack_retry_failed, (dialog, which) -> {
                            showLocalPackProgress();
                            if (localPack == null || !localPack.retryFailed(localPackListener())) {
                                if (localPackDialog != null) localPackDialog.dismiss();
                            }
                        });
                    }
                    builder.show();
                });
            }
        };
    }

    private void onDanmaku(View view) {
        getRoot().change(3);
    }

    private void onThemeColor(View view) {
        ThemeDialog.show(this);
    }

    private void onVersion(View view) {
        Updater.get().start(requireActivity(), true);
    }

    private void setWallDefault(View view) {
        Setting.putWall(Setting.getWall() == 4 ? 1 : Setting.getWall() + 1);
        Setting.putWallType(0);
        ConfigEvent.wall();
    }

    private void setWallRefresh(View view) {
        Setting.putWall(0);
        WallConfig.get().load(getCallback());
    }

    private boolean onWallHistory(View view) {
        HistoryDialog.create().wall().show(this);
        return true;
    }

    private void setIncognito(View view) {
        Setting.putIncognito(!Setting.isIncognito());
        mBinding.incognitoText.setText(Setting.getSwitch(Setting.isIncognito()));
    }

    private void setSize(View view) {
        new MaterialAlertDialogBuilder(requireActivity()).setTitle(R.string.setting_size).setNegativeButton(R.string.dialog_negative, null).setSingleChoiceItems(size, PlayerSetting.getSize(), (dialog, which) -> {
            mBinding.sizeText.setText(size[which]);
            PlayerSetting.putSize(which);
            RefreshEvent.size();
            dialog.dismiss();
        }).show();
    }

    private void setDoh(View view) {
        new MaterialAlertDialogBuilder(requireActivity()).setTitle(R.string.setting_doh).setNegativeButton(R.string.dialog_negative, null).setSingleChoiceItems(getDohList(), getDohIndex(), (dialog, which) -> {
            setDoh(VodConfig.get().getDoh().get(which));
            dialog.dismiss();
        }).show();
    }

    private void setDoh(Doh doh) {
        OkHttp.dns().setDoh(doh);
        Setting.putDoh(doh.toString());
        mBinding.dohText.setText(doh.getName());
    }

    private void onCache(View view) {
        FileUtil.clearCache(new Callback() {
            @Override
            public void success() {
                setCacheText();
            }
        });
    }

    private void onDebug(View view) {
        if (LogSession.get().isRunning()) {
            LogSession.get().stop();
            mBinding.debugText.setText(Setting.getSwitch(false));
            return;
        }
        if (!Server.get().start()) {
            Notify.show(R.string.server_start_failed);
            return;
        }
        LogSession.get().start();
        mBinding.debugText.setText(Setting.getSwitch(LogSession.get().isRunning()));
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(Server.get().getAddress("/logs.html"))));
        } catch (Exception e) {
            Notify.show(R.string.server_start_failed);
        }
    }

    private void onBackup(View view) {
        PermissionUtil.requestFile(this, allGranted -> BackupManager.backup(new Callback() {
            @Override
            public void success() {
                Notify.show(R.string.backup_success);
            }

            @Override
            public void error() {
                Notify.show(R.string.backup_fail);
            }
        }));
    }

    private void onRestore(View view) {
        PermissionUtil.requestFile(this, allGranted -> RestoreDialog.create().show(requireActivity(), new Callback() {
            @Override
            public void success() {
                Notify.show(R.string.restore_success);
                setOtherText();
                initConfig();
            }

            @Override
            public void error() {
                Notify.show(R.string.restore_fail);
            }
        }));
    }

    private void initConfig() {
        VodConfig.get().init().load(getCallback());
        LiveConfig.get().init().load();
        WallConfig.get().init().load();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onConfigEvent(ConfigEvent event) {
        if (event.type() != ConfigEvent.Type.COMMON) return;
        mBinding.vodUrl.setText(VodConfig.getDesc());
        mBinding.liveUrl.setText(LiveConfig.getDesc());
        mBinding.wallUrl.setText(WallConfig.getDesc());
    }

    // 分屏/外部改值后回到本页刷新显示，不等隐藏再显示
    @Override
    public void onResume() {
        super.onResume();
        if (getView() != null && !isHidden()) initView();
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        if (hidden) return;
        setCacheText();
        mBinding.debugText.setText(Setting.getSwitch(LogSession.get().isRunning()));
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        EventBus.getDefault().unregister(this);
    }
}
