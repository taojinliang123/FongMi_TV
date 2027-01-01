package com.fongmi.android.tv.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;

import androidx.media3.common.C;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.ActivitySettingPlayerBinding;
import com.fongmi.android.tv.impl.BufferListener;
import com.fongmi.android.tv.impl.UaListener;
import com.fongmi.android.tv.player.DecodeMode;
import com.fongmi.android.tv.setting.MagnetSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.VideoSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.dialog.BufferDialog;
import com.fongmi.android.tv.ui.dialog.MagnetSettingDialogs;
import com.fongmi.android.tv.ui.dialog.UaDialog;
import com.fongmi.android.tv.utils.ResUtil;

public class SettingPlayerActivity extends BaseActivity implements UaListener, BufferListener {

    private static final DecodeMode[] DECODE_MODES = {DecodeMode.AUTO, DecodeMode.HARDWARE, DecodeMode.SOFTWARE};

    private ActivitySettingPlayerBinding mBinding;
    private String[] engine;
    private String[] decode;

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, SettingPlayerActivity.class));
    }

    @Override
    protected ViewBinding getBinding() {
        return mBinding = ActivitySettingPlayerBinding.inflate(getLayoutInflater());
    }

    @Override
    protected void initView(Bundle savedInstanceState) {
        if (VideoSetting.isAnyHdrToSdrEnabled() && OutputSetting.isTunnel()) OutputSetting.putTunnel(false);
        setVisible();
        updateEngine();
        updateDecode();
        updateParallel();
        mBinding.engine.requestFocus();
        mBinding.adblockText.setText(Setting.getSwitch(Setting.isAdblock()));
        mBinding.adblockEnhanceText.setText(Setting.getSwitch(Setting.isAdblockEnhance()));
        mBinding.autoSwitchText.setText(Setting.getSwitch(Setting.isAutoSwitchSource()));
        updateHdrToSdr();
        updateMagnet();
        mBinding.bufferText.setText(String.valueOf(PlayerSetting.getBuffer()));
        mBinding.backgroundText.setText(Setting.getSwitch(PlayerSetting.isBackgroundOn()));
    }

    @Override
    protected void initEvent() {
        mBinding.engine.setOnClickListener(this::setEngine);
        mBinding.decode.setOnClickListener(this::setDecode);
        mBinding.parallel.setOnClickListener(this::setParallel);
        mBinding.output.setOnClickListener(this::onOutputSetting);
        mBinding.adblock.setOnClickListener(this::setAdblock);
        mBinding.adblockEnhance.setOnClickListener(this::setAdblockEnhance);
        mBinding.autoSwitch.setOnClickListener(this::setAutoSwitch);
        mBinding.hdrToSdrVod.setOnClickListener(view -> setHdrToSdr(false));
        mBinding.hdrToSdrLive.setOnClickListener(view -> setHdrToSdr(true));
        mBinding.magnetEngine.setOnClickListener(view -> MagnetSettingDialogs.showEngine(this, this::updateMagnet));
        mBinding.magnetTrackerSubs.setOnClickListener(view -> MagnetSettingDialogs.showTrackerSubs(this));
        mBinding.magnetProxy.setOnClickListener(view -> MagnetSettingDialogs.showProxy(this));
        mBinding.magnetWindow.setOnClickListener(view -> MagnetSettingDialogs.showWindow(this, this::updateMagnet));
        mBinding.magnetHttpAnnounces.setOnClickListener(view -> MagnetSettingDialogs.showHttpAnnounces(this, this::updateMagnet));
        mBinding.magnetConnections.setOnClickListener(view -> MagnetSettingDialogs.showConnections(this, this::updateMagnet));
        mBinding.magnetDownloadLimit.setOnClickListener(view -> MagnetSettingDialogs.showDownloadLimit(this, this::updateMagnet));
        mBinding.magnetParseIdle.setOnClickListener(view -> MagnetSettingDialogs.showParseIdle(this, this::updateMagnet));
        mBinding.magnetDownloadIdle.setOnClickListener(view -> MagnetSettingDialogs.showDownloadIdle(this, this::updateMagnet));
        mBinding.background.setOnClickListener(this::onBackground);
        mBinding.buffer.setOnClickListener(this::onBuffer);
        mBinding.preload.setOnClickListener(this::onPreloadSetting);
        mBinding.ua.setOnClickListener(this::onUa);
        // 双列行回程对称：从右列（预载/后台）下行到整行后，上行回到来时的右列，
        // 不再固定回左列多走一步
        mBinding.output.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) mBinding.hdrToSdrVod.setNextFocusUpId(R.id.output);
        });
        mBinding.preload.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) mBinding.hdrToSdrVod.setNextFocusUpId(R.id.preload);
        });
        mBinding.adblock.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) {
                mBinding.adblockEnhance.setNextFocusUpId(R.id.adblock);
                mBinding.autoSwitch.setNextFocusUpId(Setting.isAdblock() ? R.id.adblockEnhance : R.id.adblock);
            }
        });
        mBinding.background.setOnFocusChangeListener((view, hasFocus) -> {
            if (hasFocus) mBinding.autoSwitch.setNextFocusUpId(R.id.background);
        });
    }

    private void setVisible() {
        boolean exo = PlayerSetting.isExo();
        if (PlayerSetting.isBackgroundPiP()) PlayerSetting.putBackground(1);
        mBinding.parallel.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.buffer.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.hdrToSdrVod.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.hdrToSdrLive.setVisibility(exo ? View.VISIBLE : View.GONE);
        mBinding.output.setNextFocusDownId(exo ? R.id.hdrToSdrVod : R.id.adblock);
        mBinding.preload.setNextFocusDownId(exo ? R.id.hdrToSdrVod : R.id.background);
        mBinding.adblock.setNextFocusUpId(exo ? R.id.hdrToSdrLive : R.id.output);
        mBinding.background.setNextFocusUpId(exo ? R.id.hdrToSdrLive : R.id.preload);
        mBinding.mpvConf.setVisibility(View.GONE);
        mBinding.decode.setNextFocusDownId(exo ? R.id.parallel : R.id.output);
        mBinding.output.setNextFocusUpId(exo ? R.id.parallel : R.id.decode);
        boolean adblock = Setting.isAdblock();
        mBinding.adblockEnhance.setVisibility(adblock ? View.VISIBLE : View.GONE);
        mBinding.adblock.setNextFocusDownId(adblock ? R.id.adblockEnhance : R.id.autoSwitch);
        mBinding.background.setNextFocusDownId(R.id.autoSwitch);
        mBinding.adblockEnhance.setNextFocusUpId(R.id.adblock);
        mBinding.adblockEnhance.setNextFocusDownId(R.id.autoSwitch);
        mBinding.autoSwitch.setNextFocusUpId(adblock ? R.id.adblockEnhance : R.id.adblock);
        mBinding.autoSwitch.setNextFocusDownId(R.id.magnetEngine);
        mBinding.magnetEngine.setNextFocusUpId(R.id.autoSwitch);
        // ua/buffer up-chain is owned by updateMagnet(); do not overwrite it here, or
        // returning from a sub-page / toggling adblock under IJK clears it to NO_ID.
    }

    // 选迅雷时收起 Tracker 订阅/代理，选 torrent 或迅雷+torrent 时展开，焦点链随之切换
    private void updateMagnet() {
        mBinding.magnetEngineText.setText(MagnetSettingDialogs.engineLabels(this)[MagnetSetting.getEngine()]);
        boolean torrent = MagnetSetting.useTorrent();
        int visibility = torrent ? View.VISIBLE : View.GONE;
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
        int below = PlayerSetting.isExo() ? R.id.buffer : R.id.ua;
        mBinding.magnetEngine.setNextFocusDownId(torrent ? R.id.magnetTrackerSubs : below);
        mBinding.magnetTrackerSubs.setNextFocusUpId(R.id.magnetEngine);
        mBinding.magnetTrackerSubs.setNextFocusDownId(R.id.magnetProxy);
        mBinding.magnetProxy.setNextFocusUpId(R.id.magnetTrackerSubs);
        mBinding.magnetProxy.setNextFocusDownId(R.id.magnetWindow);
        mBinding.magnetWindow.setNextFocusUpId(R.id.magnetProxy);
        mBinding.magnetWindow.setNextFocusDownId(R.id.magnetHttpAnnounces);
        mBinding.magnetHttpAnnounces.setNextFocusUpId(R.id.magnetWindow);
        mBinding.magnetHttpAnnounces.setNextFocusDownId(R.id.magnetConnections);
        mBinding.magnetConnections.setNextFocusUpId(R.id.magnetHttpAnnounces);
        mBinding.magnetConnections.setNextFocusDownId(R.id.magnetDownloadLimit);
        mBinding.magnetDownloadLimit.setNextFocusUpId(R.id.magnetConnections);
        mBinding.magnetDownloadLimit.setNextFocusDownId(R.id.magnetParseIdle);
        mBinding.magnetParseIdle.setNextFocusUpId(R.id.magnetDownloadLimit);
        mBinding.magnetParseIdle.setNextFocusDownId(R.id.magnetDownloadIdle);
        mBinding.magnetDownloadIdle.setNextFocusUpId(R.id.magnetParseIdle);
        mBinding.magnetDownloadIdle.setNextFocusDownId(below);
        mBinding.buffer.setNextFocusUpId(torrent ? R.id.magnetDownloadIdle : R.id.magnetEngine);
        mBinding.ua.setNextFocusUpId(PlayerSetting.isExo() ? R.id.buffer : torrent ? R.id.magnetDownloadIdle : R.id.magnetEngine);
    }

    private void setEngine(View view) {
        PlayerSetting.putEngine(PlayerSetting.nextEngine());
        updateEngine();
        updateDecode();
        setVisible();
        updateMagnet();
    }

    private void updateEngine() {
        engine = ResUtil.getStringArray(R.array.select_engine);
        mBinding.engineText.setText(engine[PlayerSetting.getEngine()]);
    }

    private int decodeEngine() {
        return PlayerSetting.isIjk() ? PlayerSetting.ENGINE_IJK : PlayerSetting.ENGINE_EXO;
    }

    private void setDecode(View view) {
        PlayerSetting.putDecoderMode(decodeEngine(), C.TRACK_TYPE_VIDEO, DECODE_MODES[(decodeIndex() + 1) % DECODE_MODES.length]);
        updateDecode();
    }

    private void updateDecode() {
        decode = new String[]{ResUtil.getString(R.string.decoder_mode_auto), ResUtil.getString(R.string.decoder_mode_hardware), ResUtil.getString(R.string.decoder_mode_software)};
        mBinding.decodeLabel.setText(PlayerSetting.isIjk() ? R.string.player_ijk_decode : R.string.player_exo_decode);
        mBinding.decodeText.setText(decode[decodeIndex()]);
    }

    private void setParallel(View view) {
        int[] options = PlayerSetting.PARALLEL_THREAD_OPTIONS;
        PlayerSetting.putParallelThreads(options[(parallelIndex() + 1) % options.length]);
        updateParallel();
    }

    private void updateParallel() {
        mBinding.parallelText.setText(parallelLabels()[parallelIndex()]);
    }

    private String[] parallelLabels() {
        int[] options = PlayerSetting.PARALLEL_THREAD_OPTIONS;
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = options[i] == 0 ? ResUtil.getString(R.string.player_parallel_off) : String.valueOf(options[i]);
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
        PlayerSetting.putBackground(PlayerSetting.isBackgroundOn() ? 0 : 1);
        mBinding.backgroundText.setText(Setting.getSwitch(PlayerSetting.isBackgroundOn()));
    }

    private void setAdblock(View view) {
        Setting.putAdblock(!Setting.isAdblock());
        mBinding.adblockText.setText(Setting.getSwitch(Setting.isAdblock()));
        setVisible();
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

    private void onPreloadSetting(View view) {
        SettingPreloadActivity.start(this);
    }

    private void onOutputSetting(View view) {
        SettingOutputActivity.start(this);
    }

    private void onUa(View view) {
        UaDialog.show(this);
    }

    @Override
    public void setUa(String ua) {
        Setting.putUa(ua);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mBinding != null) {
            if (VideoSetting.isAnyHdrToSdrEnabled() && OutputSetting.isTunnel()) OutputSetting.putTunnel(false);
            updateEngine();
            updateDecode();
            setVisible();
            updateHdrToSdr();
        }
    }
}
