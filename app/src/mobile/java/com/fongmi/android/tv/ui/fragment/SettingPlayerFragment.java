package com.fongmi.android.tv.ui.fragment;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.FragmentSettingPlayerBinding;
import com.fongmi.android.tv.impl.BufferListener;
import com.fongmi.android.tv.impl.UaListener;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.setting.MagnetSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.VideoSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.ui.activity.HomeActivity;
import com.fongmi.android.tv.ui.base.BaseFragment;
import com.fongmi.android.tv.ui.dialog.BufferDialog;
import com.fongmi.android.tv.ui.dialog.MagnetSettingDialogs;
import com.fongmi.android.tv.ui.dialog.UaDialog;
import com.fongmi.android.tv.utils.ResUtil;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class SettingPlayerFragment extends BaseFragment implements UaListener, BufferListener {

    private static final DecodeMode[] DECODE_MODES = {DecodeMode.AUTO, DecodeMode.HARDWARE, DecodeMode.SOFTWARE};

    private FragmentSettingPlayerBinding mBinding;
    private String[] background;
    private String[] engine;
    private String[] decode;

    public static SettingPlayerFragment newInstance() {
        return new SettingPlayerFragment();
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return mBinding = FragmentSettingPlayerBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        // 旧版本/备份双开残留：显示前先解互斥，不再双显「开」等下次构造播放器
        if (VideoSetting.isAnyHdrToSdrEnabled() && OutputSetting.isTunnel()) OutputSetting.putTunnel(false);
        setVisible();
        updateEngine();
        updateDecode();
        updateParallel();
        mBinding.adblockText.setText(Setting.getSwitch(Setting.isAdblock()));
        mBinding.adblockEnhanceText.setText(Setting.getSwitch(Setting.isAdblockEnhance()));
        mBinding.adblockEnhance.setVisibility(Setting.isAdblock() ? View.VISIBLE : View.GONE);
        mBinding.autoSwitchText.setText(Setting.getSwitch(Setting.isAutoSwitchSource()));
        updateHdrToSdr();
        updateMagnet();
        mBinding.bufferText.setText(String.valueOf(PlayerSetting.getBuffer()));
        mBinding.backgroundText.setText((background = ResUtil.getStringArray(R.array.select_background))[PlayerSetting.getBackground()]);
    }

    @Override
    protected void initEvent() {
        mBinding.engine.setOnClickListener(this::setEngine);
        mBinding.decode.setOnClickListener(this::setDecode);
        mBinding.parallel.setOnClickListener(this::setParallel);
        mBinding.output.setOnClickListener(this::onOutput);
        mBinding.adblock.setOnClickListener(this::setAdblock);
        mBinding.adblockEnhance.setOnClickListener(this::setAdblockEnhance);
        mBinding.autoSwitch.setOnClickListener(this::setAutoSwitch);
        mBinding.hdrToSdrVod.setOnClickListener(view -> setHdrToSdr(false));
        mBinding.hdrToSdrLive.setOnClickListener(view -> setHdrToSdr(true));
        mBinding.magnetEngine.setOnClickListener(view -> MagnetSettingDialogs.showEngine(requireActivity(), this::updateMagnet));
        mBinding.magnetTrackerSubs.setOnClickListener(view -> MagnetSettingDialogs.showTrackerSubs(requireActivity()));
        mBinding.magnetProxy.setOnClickListener(view -> MagnetSettingDialogs.showProxy(requireActivity()));
        mBinding.magnetWindow.setOnClickListener(view -> MagnetSettingDialogs.showWindow(requireActivity(), this::updateMagnet));
        mBinding.magnetHttpAnnounces.setOnClickListener(view -> MagnetSettingDialogs.showHttpAnnounces(requireActivity(), this::updateMagnet));
        mBinding.magnetConnections.setOnClickListener(view -> MagnetSettingDialogs.showConnections(requireActivity(), this::updateMagnet));
        mBinding.magnetDownloadLimit.setOnClickListener(view -> MagnetSettingDialogs.showDownloadLimit(requireActivity(), this::updateMagnet));
        mBinding.magnetParseIdle.setOnClickListener(view -> MagnetSettingDialogs.showParseIdle(requireActivity(), this::updateMagnet));
        mBinding.magnetDownloadIdle.setOnClickListener(view -> MagnetSettingDialogs.showDownloadIdle(requireActivity(), this::updateMagnet));
        mBinding.background.setOnClickListener(this::onBackground);
        mBinding.buffer.setOnClickListener(this::onBuffer);
        mBinding.preload.setOnClickListener(this::onPreload);
        mBinding.ua.setOnClickListener(this::onUa);
    }

    private void setVisible() {
        boolean exo = PlayerSetting.isExo();
        mBinding.mpvConf.setVisibility(View.GONE);
        mBinding.parallel.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.buffer.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.hdrToSdrVod.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.hdrToSdrLive.setVisibility(exo ? View.VISIBLE : View.GONE);
    }

    private void setEngine(View view) {
        PlayerSetting.putEngine(PlayerSetting.nextEngine());
        updateEngine();
        updateDecode();
        setVisible();
    }

    private void updateEngine() {
        engine = ResUtil.getStringArray(R.array.select_engine);
        mBinding.engineText.setText(engine[PlayerSetting.getEngine()]);
    }

    // 解码行跟随当前引擎：EXO 时读写 EXO 的视频解码模式，IJK 时读写 IJK 的
    private int decodeEngine() {
        return PlayerSetting.isIjk() ? PlayerSetting.ENGINE_IJK : PlayerSetting.ENGINE_EXO;
    }

    private void setDecode(View view) {
        new MaterialAlertDialogBuilder(requireActivity()).setTitle(PlayerSetting.isIjk() ? R.string.player_ijk_decode : R.string.player_exo_decode).setNegativeButton(R.string.dialog_negative, null).setSingleChoiceItems(decode, decodeIndex(), (dialog, which) -> {
            PlayerSetting.putDecoderMode(decodeEngine(), C.TRACK_TYPE_VIDEO, DECODE_MODES[which]);
            updateDecode();
            dialog.dismiss();
        }).show();
    }

    private void updateDecode() {
        decode = new String[]{getString(R.string.decoder_mode_auto), getString(R.string.decoder_mode_hardware), getString(R.string.decoder_mode_software)};
        mBinding.decodeLabel.setText(PlayerSetting.isIjk() ? R.string.player_ijk_decode : R.string.player_exo_decode);
        mBinding.decodeText.setText(decode[decodeIndex()]);
    }

    private void setParallel(View view) {
        new MaterialAlertDialogBuilder(requireActivity()).setTitle(R.string.player_parallel).setNegativeButton(R.string.dialog_negative, null).setSingleChoiceItems(parallelLabels(), parallelIndex(), (dialog, which) -> {
            PlayerSetting.putParallelThreads(PlayerSetting.PARALLEL_THREAD_OPTIONS[which]);
            updateParallel();
            dialog.dismiss();
        }).show();
    }

    private void updateParallel() {
        mBinding.parallelText.setText(parallelLabels()[parallelIndex()]);
    }

    private String[] parallelLabels() {
        int[] options = PlayerSetting.PARALLEL_THREAD_OPTIONS;
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = options[i] == 0 ? getString(R.string.player_parallel_off) : String.valueOf(options[i]);
        return labels;
    }

    private int parallelIndex() {
        int[] options = PlayerSetting.PARALLEL_THREAD_OPTIONS;
        for (int i = 0; i < options.length; i++) if (options[i] == PlayerSetting.getParallelThreads()) return i;
        return 0;
    }

    private int decodeIndex() {
        DecodeMode mode = PlayerSetting.getDecoderMode(decodeEngine(), C.TRACK_TYPE_VIDEO);
        if (mode == DecodeMode.FFMPEG) mode = DecodeMode.SOFTWARE;
        for (int i = 0; i < DECODE_MODES.length; i++) if (DECODE_MODES[i] == mode) return i;
        return 0;
    }

    private void onBuffer(View view) {
        BufferDialog.show(this);
    }

    @Override
    public void setBuffer(int times) {
        mBinding.bufferText.setText(String.valueOf(times));
        PlayerSetting.putBuffer(times);
    }

    private void onBackground(View view) {
        new MaterialAlertDialogBuilder(requireActivity()).setTitle(R.string.player_background).setNegativeButton(R.string.dialog_negative, null).setSingleChoiceItems(background, PlayerSetting.getBackground(), (dialog, which) -> {
            mBinding.backgroundText.setText(background[which]);
            PlayerSetting.putBackground(which);
            dialog.dismiss();
        }).show();
    }

    private void setAdblock(View view) {
        Setting.putAdblock(!Setting.isAdblock());
        mBinding.adblockText.setText(Setting.getSwitch(Setting.isAdblock()));
        mBinding.adblockEnhance.setVisibility(Setting.isAdblock() ? View.VISIBLE : View.GONE);
    }

    private void setAdblockEnhance(View view) {
        Setting.putAdblockEnhance(!Setting.isAdblockEnhance());
        mBinding.adblockEnhanceText.setText(Setting.getSwitch(Setting.isAdblockEnhance()));
    }

    // 影视/直播分开两开关，与画质面板高级页对应当前上下文那一个：开转换自动关隧道
    // （VideoSetting 内互斥），播放中经偏好监听即时生效
    private void setHdrToSdr(boolean live) {
        boolean tunnelWasOn = OutputSetting.isTunnel();
        VideoSetting.putHdrToSdrEnabled(live, !VideoSetting.isHdrToSdrEnabled(live));
        if (VideoSetting.isHdrToSdrEnabled(live) && tunnelWasOn) Notify.show(R.string.player_hdr_to_sdr_tunnel_off);
        updateHdrToSdr();
    }

    private void updateHdrToSdr() {
        mBinding.hdrToSdrVodText.setText(Setting.getSwitch(VideoSetting.isHdrToSdrEnabled(false)));
        mBinding.hdrToSdrLiveText.setText(Setting.getSwitch(VideoSetting.isHdrToSdrEnabled(true)));
    }

    private void setAutoSwitch(View view) {
        Setting.putAutoSwitchSource(!Setting.isAutoSwitchSource());
        mBinding.autoSwitchText.setText(Setting.getSwitch(Setting.isAutoSwitchSource()));
        updateMagnet();
    }

    // 选迅雷时收起 Tracker 订阅/代理，选 torrent 或迅雷+torrent 时展开
    private void updateMagnet() {
        mBinding.magnetEngineText.setText(MagnetSettingDialogs.engineLabels(requireActivity())[MagnetSetting.getEngine()]);
        int visibility = MagnetSetting.useTorrent() ? View.VISIBLE : View.GONE;
        mBinding.magnetTrackerSubs.setVisibility(visibility);
        mBinding.magnetProxy.setVisibility(visibility);
        mBinding.magnetWindow.setVisibility(visibility);
        mBinding.magnetHttpAnnounces.setVisibility(visibility);
        mBinding.magnetConnections.setVisibility(visibility);
        mBinding.magnetDownloadLimit.setVisibility(visibility);
        mBinding.magnetParseIdle.setVisibility(visibility);
        mBinding.magnetDownloadIdle.setVisibility(visibility);
        mBinding.magnetWindowText.setText(String.valueOf(MagnetSetting.getWindowPieces()));
        mBinding.magnetHttpAnnouncesText.setText(String.valueOf(MagnetSetting.getHttpAnnounces()));
        mBinding.magnetConnectionsText.setText(String.valueOf(MagnetSetting.getConnections()));
        mBinding.magnetDownloadLimitText.setText(MagnetSetting.getDownloadLimitKb() == 0 ? getString(R.string.player_magnet_unlimited) : String.valueOf(MagnetSetting.getDownloadLimitKb()));
        mBinding.magnetParseIdleText.setText(String.valueOf(MagnetSetting.getParseIdleMinutes()));
        mBinding.magnetDownloadIdleText.setText(String.valueOf(MagnetSetting.getDownloadIdleSeconds()));
    }

    private void onPreload(View view) {
        ((HomeActivity) requireActivity()).change(4);
    }

    private void onOutput(View view) {
        ((HomeActivity) requireActivity()).change(5);
    }

    private void onUa(View view) {
        UaDialog.show(this);
    }

    @Override
    public void setUa(String ua) {
        Setting.putUa(ua);
    }

    // 分屏/外部改值后回到本页刷新显示，不等隐藏再显示
    @Override
    public void onResume() {
        super.onResume();
        if (getView() != null && !isHidden()) initView();
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        if (!hidden) initView();
    }
}
