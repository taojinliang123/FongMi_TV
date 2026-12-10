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
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.ui.base.BaseActivity;
import com.fongmi.android.tv.ui.dialog.BufferDialog;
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
        setVisible();
        updateEngine();
        updateDecode();
        updateParallel();
        mBinding.engine.requestFocus();
        mBinding.adblockText.setText(Setting.getSwitch(Setting.isAdblock()));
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
        mBinding.background.setOnClickListener(this::onBackground);
        mBinding.buffer.setOnClickListener(this::onBuffer);
        mBinding.preload.setOnClickListener(this::onPreloadSetting);
        mBinding.ua.setOnClickListener(this::onUa);
    }

    private void setVisible() {
        boolean exo = PlayerSetting.isExo();
        boolean mpv = PlayerSetting.isMpv(); // 【新增】获取是否是MPV状态
        
        if (PlayerSetting.isBackgroundPiP()) PlayerSetting.putBackground(1);
        
        mBinding.buffer.setVisibility(exo ? View.VISIBLE : View.GONE);
        
        // 【核心修复】如果是 MPV，隐藏“解码”那一行（因为 MPV 走底层配置）
        mBinding.decode.setVisibility(mpv ? View.GONE : View.VISIBLE); 
        
        mBinding.mpvConf.setVisibility(View.GONE);
        int nextFocusDownId = exo ? R.id.buffer : R.id.ua;
        mBinding.adblock.setNextFocusDownId(nextFocusDownId);
        mBinding.background.setNextFocusDownId(nextFocusDownId);
        mBinding.ua.setNextFocusUpId(exo ? R.id.buffer : View.NO_ID);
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
        if (PlayerSetting.isMpv()) return; // MPV 时禁止点击
        PlayerSetting.putDecoderMode(decodeEngine(), C.TRACK_TYPE_VIDEO, DECODE_MODES[(decodeIndex() + 1) % DECODE_MODES.length]);
        updateDecode();
    }

    private void updateDecode() {
        decode = new String[]{ResUtil.getString(R.string.decoder_mode_auto), ResUtil.getString(R.string.decoder_mode_hardware), ResUtil.getString(R.string.decoder_mode_software)};
        
        // 【修改】如果是 MPV，随便给个提示文字，反正被隐藏了看不到
        if (PlayerSetting.isMpv()) {
            mBinding.decodeLabel.setText("MPV解码");
            mBinding.decodeText.setText("硬件");
            return;
        }
        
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
            updateEngine();
            updateDecode();
            setVisible();
        }
    }
}
