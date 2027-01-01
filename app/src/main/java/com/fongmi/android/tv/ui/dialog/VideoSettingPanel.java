package com.fongmi.android.tv.ui.dialog;

import static com.fongmi.android.tv.ui.dialog.SettingPanelViews.applyEnabled;

import android.view.View;
import android.widget.CompoundButton;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.databinding.DialogVideoSettingBinding;
import com.fongmi.android.tv.databinding.ViewSettingSliderBinding;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.effect.video.VideoEffectPreset;
import com.fongmi.android.tv.player.effect.video.VideoEffectProfile;
import com.fongmi.android.tv.setting.DolbyVisionPolicy;
import com.fongmi.android.tv.setting.OutputSetting;
import com.fongmi.android.tv.setting.PlayerSetting;
import com.fongmi.android.tv.setting.VideoSetting;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.SliderUtil;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.utils.Task;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.slider.Slider;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.MoreExecutors;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

final class VideoSettingPanel implements Player.Listener {

    private static final int TAB_ADVANCED = 2;
    private static final int[][] PRESETS = {
            {VideoEffectPreset.OFF, R.id.presetOriginal},
            {VideoEffectPreset.NATURAL, R.id.presetNatural},
            {VideoEffectPreset.VIVID, R.id.presetVivid},
            {VideoEffectPreset.CLEAR, R.id.presetClear},
            {VideoEffectPreset.BRIGHT, R.id.presetBright},
            {VideoEffectPreset.CINEMA, R.id.presetCinema},
            {VideoEffectPreset.SOFT, R.id.presetSoft},
            {VideoEffectPreset.WARM, R.id.presetWarm},
            {VideoEffectPreset.COOL, R.id.presetCool},
            {VideoEffectPreset.COMFORT, R.id.presetComfort},
            {VideoEffectPreset.ANIME, R.id.presetAnime},
            {VideoEffectPreset.SPORT, R.id.presetSport},
            {VideoEffectPreset.GAME, R.id.presetGame},
            {VideoEffectPreset.CUSTOM, R.id.presetCustom},
    };

    private final DialogVideoSettingBinding binding;
    private final PlayerManager player;
    // 事件源可更新：面板开着时引擎被替换，格式类事件转绑新播放器（见 refreshEventSource）
    @Nullable private Player eventSource;
    private int currentTab;
    private boolean previewOriginal;
    private boolean effectsSupported;
    private String effectsError;
    private boolean released;
    @Nullable private Runnable stopObservingVideoEffect;
    private List<Integer> lastEffectsErrors = List.of();
    private List<Integer> lastHdrErrors = List.of();
    private boolean decoderRefreshScheduled;
    // 面板开着时每秒刷新灰掉原因里的解码器名/fps 快照（缓冲期打开看到的低 fps 不再冻住）
    private final Runnable decoderRefresh = this::refreshDecoderText;

    VideoSettingPanel(DialogVideoSettingBinding binding, PlayerManager player) {
        this.binding = binding;
        this.player = player;
        this.eventSource = player.getVideoSettingEventSource();
    }

    void bind() {
        binding.motion.getRoot().setVisibility(View.GONE);
        updatePresetCheck();
        bindSliders();
        bindAdvanced();
        SettingPanelViews.bindCompare(binding.compare, this::previewOriginal);
        bindReset();
        SettingPanelViews.bindPlaybackTabs(binding.tabGroup, getTabs(), this::showTab);
        updateControls();
        if (eventSource != null) eventSource.addListener(this);
        // 解码器切 FFmpeg/安全解码、DRM 会话、输入格式变化时刷新灰度与勾选，不等重开面板
        stopObservingVideoEffect = player.observeVideoEffect(this::onVideoEffectChanged);
        scheduleDecoderRefresh();
    }

    private void scheduleDecoderRefresh() {
        if (released || decoderRefreshScheduled) return;
        decoderRefreshScheduled = true;
        binding.getRoot().postDelayed(decoderRefresh, 1000);
    }

    private void refreshDecoderText() {
        decoderRefreshScheduled = false;
        if (released) return;
        if (binding.unsupported.getVisibility() == View.VISIBLE && !lastEffectsErrors.isEmpty()) {
            binding.unsupported.setText(joinErrors(lastEffectsErrors));
        }
        if (binding.hdrToSdrUnsupported.getVisibility() == View.VISIBLE && !lastHdrErrors.isEmpty()) {
            binding.hdrToSdrUnsupported.setText(joinErrors(lastHdrErrors));
        }
        scheduleDecoderRefresh();
    }

    private void onVideoEffectChanged() {
        binding.getRoot().post(() -> {
            if (!released) updateControls();
        });
    }

    // 引擎替换后把 Player.Listener 转绑到新事件源，tracks/首帧/尺寸事件不丢；
    // 解码器类事件由 PlayerManager 的效果监听分发转绑，两路在 updateControls 前对齐
    private void refreshEventSource() {
        Player current = player.getVideoSettingEventSource();
        if (current == eventSource) return;
        if (eventSource != null) eventSource.removeListener(this);
        eventSource = current;
        if (eventSource != null && !released) eventSource.addListener(this);
    }

    void release() {
        released = true;
        binding.getRoot().removeCallbacks(decoderRefresh);
        decoderRefreshScheduled = false;
        if (stopObservingVideoEffect != null) stopObservingVideoEffect.run();
        stopObservingVideoEffect = null;
        if (eventSource != null) eventSource.removeListener(this);
        binding.tabGroup.clearOnButtonCheckedListeners();
        binding.tunnel.setOnCheckedChangeListener(null);
        binding.hdrToSdr.setOnCheckedChangeListener(null);
        binding.dolbyVisionGroup.setOnCheckedStateChangeListener(null);
        previewOriginal(false);
    }

    @Override
    public void onEvents(Player source, Player.Events events) {
        if (source != player.getVideoSettingEventSource()) return;
        if (events.containsAny(Player.EVENT_TRACKS_CHANGED, Player.EVENT_RENDERED_FIRST_FRAME, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_VIDEO_SIZE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) {
            updateControls();
        }
    }

    private void bindAdvanced() {
        // 打开面板只同步显示：隧道+HDR 双开的互斥解在播放绑定/起播层完成，
        // 面板打开不触发 changeDecoder、不清预载
        // 两开关监听常绑，可用性在回调内判定（变可用不用等重开面板）
        binding.tunnel.setOnCheckedChangeListener(this::onTunnelChanged);
        binding.hdrToSdr.setOnCheckedChangeListener(this::onHdrToSdrChanged);
        bindDolbyVision();
        binding.mpvOutput.getRoot().setVisibility(View.GONE);
    }

    private void onHdrToSdrChanged(CompoundButton button, boolean enabled) {
        if (enabled && !player.canSetHdrToSdr()) {
            syncSwitches();
            return;
        }
        boolean tunnelWasOn = OutputSetting.isTunnel();
        player.setHdrToSdrEnabled(enabled); // 开转换自动关隧道（互斥）
        if (enabled && tunnelWasOn) Notify.show(R.string.player_hdr_to_sdr_tunnel_off);
        updateControls();
    }

    // 回写两开关勾选状态（互斥自动关掉另一开关、外部改设置、解码器事件后同步；摘监听避免回写触发）
    private void syncSwitches() {
        binding.tunnel.setOnCheckedChangeListener(null);
        binding.hdrToSdr.setOnCheckedChangeListener(null);
        binding.tunnel.setChecked(OutputSetting.isTunnel() && !VideoSetting.isAnyHdrToSdrEnabled()); // 双开残留时按互斥口径显示，不双显开
        binding.hdrToSdr.setChecked(player.isHdrToSdrEnabled());
        binding.hdrToSdrLabel.setText(player.isLiveContext() ? R.string.player_hdr_to_sdr_live : R.string.player_hdr_to_sdr_vod);
        binding.tunnel.setOnCheckedChangeListener(this::onTunnelChanged);
        binding.hdrToSdr.setOnCheckedChangeListener(this::onHdrToSdrChanged);
    }

    private void bindDolbyVision() {
        String[] modes = ResUtil.getStringArray(R.array.select_dolby_vision_output);
        binding.dolbyVisionAuto.setText(modes[DolbyVisionPolicy.AUTO]);
        binding.dolbyVisionOn.setText(modes[DolbyVisionPolicy.ASSUME_SUPPORTED]);
        binding.dolbyVisionOff.setText(modes[DolbyVisionPolicy.ASSUME_UNSUPPORTED]);
        updateDolbyVision();
        binding.dolbyVisionGroup.setOnCheckedStateChangeListener(this::onDolbyVisionChecked);
    }

    private void updateDolbyVision() {
        Chip chip = switch (getDisplayedDolbyVisionPolicy()) {
            case DolbyVisionPolicy.ASSUME_SUPPORTED -> binding.dolbyVisionOn;
            case DolbyVisionPolicy.ASSUME_UNSUPPORTED -> binding.dolbyVisionOff;
            default -> binding.dolbyVisionAuto;
        };
        binding.dolbyVisionGroup.check(chip.getId());
    }

    @DolbyVisionPolicy.Mode
    private int getDisplayedDolbyVisionPolicy() {
        return OutputSetting.getDolbyVisionPolicy();
    }

    private void onTunnelChanged(CompoundButton button, boolean enabled) {
        if (enabled && !player.canSetTunneling()) {
            syncSwitches();
            return;
        }
        boolean hdrWasOn = VideoSetting.isAnyHdrToSdrEnabled();
        player.setTunnelingEnabled(enabled); // 开隧道自动关 HDR 转 SDR（互斥）
        if (enabled && hdrWasOn) Notify.show(R.string.player_tunnel_hdr_to_sdr_off);
        updateControls();
    }

    private void onDolbyVisionChecked(ChipGroup group, List<Integer> checkedIds) {
        if (checkedIds.isEmpty()) return;
        int chipId = checkedIds.get(0);
        int mode = DolbyVisionPolicy.AUTO;
        if (chipId == R.id.dolbyVisionOn) mode = DolbyVisionPolicy.ASSUME_SUPPORTED;
        else if (chipId == R.id.dolbyVisionOff) mode = DolbyVisionPolicy.ASSUME_UNSUPPORTED;
        if (mode == getDisplayedDolbyVisionPolicy()) return;
        refreshEventSource();
        Futures.addCallback(player.setDolbyVisionPolicy(eventSource, mode), Task.callback(
                result -> onDolbyVisionFinished(null), this::onDolbyVisionFinished), MoreExecutors.directExecutor());
    }

    private void onDolbyVisionFinished(@Nullable Throwable error) {
        if (released) return;
        updateDolbyVision();
        updateControls();
        if (error != null && !(error instanceof CancellationException)) Notify.show(Notify.getError(R.string.player_dolby_vision_output, error));
    }

    private void onPresetChecked(ChipGroup group, List<Integer> checkedIds) {
        if (checkedIds.isEmpty()) updatePresetCheck();
        else applyPreset(group, checkedIds.get(0));
    }

    private void applyPreset(ChipGroup group, int chipId) {
        SettingPanelViews.clearOtherPresets(getPresetGroups(), group, this::onPresetChecked);
        previewOriginal(false);
        setVideoSetting(presetForChip(chipId));
        updateSliderValues(VideoSetting.getProfile());
        updateControls();
    }

    private void updatePresetCheck() {
        SettingPanelViews.checkPreset(getPresetGroups(), chipForPreset(getAppliedPreset()), this::onPresetChecked);
    }

    private ChipGroup[] getPresetGroups() {
        return new ChipGroup[]{binding.presetBasicGroup, binding.presetBoostGroup, binding.presetToneGroup, binding.presetSceneGroup, binding.presetCustomGroup};
    }

    private void bindSliders() {
        VideoEffectProfile profile = VideoSetting.getProfile();
        setupSlider(binding.saturation, R.string.video_effect_saturation, VideoSetting.MIN_SATURATION, VideoSetting.MAX_SATURATION, 0.01f, profile.getSaturation(), "%.2f", VideoSetting::putSaturation);
        setupSlider(binding.contrast, R.string.video_effect_contrast, VideoSetting.MIN_CONTRAST, VideoSetting.MAX_CONTRAST, 0.01f, profile.getContrast(), "%.2f", VideoSetting::putContrast);
        setupSlider(binding.brightness, R.string.video_effect_brightness, VideoSetting.MIN_BRIGHTNESS, VideoSetting.MAX_BRIGHTNESS, 0.005f, profile.getBrightness(), "%+.3f", VideoSetting::putBrightness);
        setupSlider(binding.gamma, R.string.video_effect_gamma, VideoSetting.MIN_GAMMA, VideoSetting.MAX_GAMMA, 0.01f, profile.getGamma(), "%.2f", VideoSetting::putGamma);
        setupSlider(binding.hue, R.string.video_effect_hue, VideoSetting.MIN_HUE, VideoSetting.MAX_HUE, 1.0f, profile.getHue(), "%+.0f", VideoSetting::putHue);
        setupSlider(binding.temperature, R.string.video_effect_temperature, VideoSetting.MIN_TEMPERATURE, VideoSetting.MAX_TEMPERATURE, 1.0f, profile.getTemperature(), "%+.0f", VideoSetting::putTemperature);
        setupSlider(binding.sharpness, R.string.video_effect_sharpness, VideoSetting.MIN_SHARPNESS, VideoSetting.MAX_SHARPNESS, 0.01f, profile.getSharpness(), "%.2f", VideoSetting::putSharpness);
        setupSlider(binding.shadow, R.string.video_effect_shadow, VideoSetting.MIN_SHADOW, VideoSetting.MAX_SHADOW, 0.01f, profile.getShadowLift(), "%.2f", VideoSetting::putShadow);
    }

    private void bindReset() {
        binding.reset.setOnClickListener(this::onReset);
        binding.reset.setOnLongClickListener(this::onResetLong);
    }

    private boolean onResetLong(View view) {
        resetAll();
        return true;
    }

    private void onReset(View view) {
        previewOriginal(false);
        if (currentTab == 0) resetPreset();
        else if (currentTab == TAB_ADVANCED) resetAdvanced();
        else resetAdjust();
    }

    // 高级页重置：关 HDR 转 SDR、关隧道、杜比视界策略回自动（长按全重置共用同一口径）
    private void resetAdvanced() {
        resetAdvancedSettings();
        updateDolbyVision();
        updateControls();
    }

    private void resetAdvancedSettings() {
        if (player.isHdrToSdrEnabled()) player.setHdrToSdrEnabled(false);
        if (OutputSetting.isTunnel()) player.setTunnelingEnabled(false);
        if (OutputSetting.getDolbyVisionPolicy() != DolbyVisionPolicy.AUTO) {
            refreshEventSource();
            Futures.addCallback(player.setDolbyVisionPolicy(eventSource, DolbyVisionPolicy.AUTO), Task.callback(
                    result -> onDolbyVisionFinished(null), this::onDolbyVisionFinished), MoreExecutors.directExecutor());
        }
    }

    private void resetPreset() {
        VideoSetting.putPreset(VideoEffectPreset.OFF);
        syncControls();
        apply();
    }

    private void resetAdjust() {
        VideoSetting.putCustomProfile(VideoEffectProfile.off());
        if (VideoSetting.isEnabled()) VideoSetting.putPreset(VideoEffectPreset.CUSTOM);
        syncControls();
        apply();
    }

    // 长按全重置与高级页重置口径统一：画质+HDR 转 SDR 之外，隧道关、杜比视界策略回自动
    private void resetAll() {
        previewOriginal(false);
        VideoSetting.reset();
        resetAdvancedSettings();
        updateDolbyVision();
        syncControls();
        apply();
    }

    private void setupSlider(ViewSettingSliderBinding item, int titleRes, float from, float to, float step, float initial, String format, Consumer<Float> setter) {
        item.title.setText(titleRes);
        Slider slider = item.slider;
        slider.setContentDescription(item.title.getText());
        float clamped = SliderUtil.snap(initial, from, to, step);
        slider.clearOnChangeListeners();
        slider.setValueFrom(from);
        slider.setValueTo(to);
        slider.setStepSize(step);
        slider.setLabelFormatter(value -> format(value, format));
        SliderUtil.setValue(slider, clamped);
        item.value.setText(format(clamped, format));
        slider.addOnChangeListener((source, value, fromUser) -> {
            if (!fromUser) return;
            previewOriginal(false);
            float snapped = SliderUtil.snap(source, value);
            setter.accept(snapped);
            item.value.setText(format(snapped, format));
            switchToCustom();
            apply();
        });
    }

    private void updateSliderValues(VideoEffectProfile profile) {
        setSliderValue(binding.saturation, profile.getSaturation(), "%.2f");
        setSliderValue(binding.contrast, profile.getContrast(), "%.2f");
        setSliderValue(binding.brightness, profile.getBrightness(), "%+.3f");
        setSliderValue(binding.gamma, profile.getGamma(), "%.2f");
        setSliderValue(binding.hue, profile.getHue(), "%+.0f");
        setSliderValue(binding.temperature, profile.getTemperature(), "%+.0f");
        setSliderValue(binding.sharpness, profile.getSharpness(), "%.2f");
        setSliderValue(binding.shadow, profile.getShadowLift(), "%.2f");
    }

    private void setSliderValue(ViewSettingSliderBinding item, float value, String format) {
        float snapped = SliderUtil.snap(item.slider, value);
        SliderUtil.setValue(item.slider, snapped);
        item.value.setText(format(snapped, format));
    }

    private void switchToCustom() {
        if (VideoSetting.isEnabled() && VideoSetting.getPreset() == VideoEffectPreset.CUSTOM) return;
        VideoSetting.putCustomProfile(getCurrentProfile());
        VideoSetting.putPreset(VideoEffectPreset.CUSTOM);
        updatePresetCheck();
        updateControls();
    }

    private VideoEffectProfile getCurrentProfile() {
        VideoEffectProfile profile = VideoSetting.getProfile();
        float shadow = binding.shadow.slider.getValue();
        float temperature = binding.temperature.slider.getValue();
        float sharpness = supportsSharpness() ? binding.sharpness.slider.getValue() : profile.getSharpness();
        return VideoEffectProfile.custom(binding.saturation.slider.getValue(), binding.contrast.slider.getValue(), binding.brightness.slider.getValue(), sharpness, shadow, binding.gamma.slider.getValue(), binding.hue.slider.getValue(), temperature);
    }

    private void updateControls() {
        refreshEventSource();
        boolean sharpnessSupported = supportsSharpness();
        effectsSupported = canSetVideoSetting();
        // 对比预览按住期间解码器切到不支持状态时不硬取消预览：效果层已自行清效果，
        // 预览状态保留到松手（compare 保持可用以便收到松手事件），避免画面跳变与预览卡死
        effectsError = effectsSupported ? null : getUnsupportedText();
        boolean enabled = effectsSupported && VideoSetting.isEnabled();
        updateEffectActions();
        binding.temperature.getRoot().setVisibility(View.VISIBLE);
        binding.sharpness.getRoot().setVisibility(sharpnessSupported ? View.VISIBLE : View.GONE);
        binding.shadow.getRoot().setVisibility(View.VISIBLE);
        applyEnabled(binding.presetSection, effectsSupported);
        syncSwitches();
        binding.tunnelRow.setVisibility(player.canSetTunneling() ? View.VISIBLE : View.GONE);
        // IJK 无效果通道、FFmpeg 软解/DRM 转换不生效时灰掉并显示原因（多因并列）；隧道不挡（开转换自动关隧道）
        boolean hdrSupported = isPlayerAvailable() && player.canSetHdrToSdr();
        applyEnabled(binding.hdrToSdrRow, hdrSupported);
        lastHdrErrors = hdrSupported ? List.of() : player.getHdrToSdrErrors();
        String hdrError = hdrSupported ? null : joinErrors(lastHdrErrors);
        // 已选 SDR 变体时转换无事可做，提示已选 SDR 变体，避免以为开关没生效
        if (hdrError == null && player.isHdrToSdrEnabled() && player.isSdrVariantSelected()) {
            hdrError = binding.getRoot().getContext().getString(R.string.player_hdr_to_sdr_sdr_variant);
        }
        binding.hdrToSdrUnsupported.setVisibility(hdrError != null ? View.VISIBLE : View.GONE);
        if (hdrError != null) binding.hdrToSdrUnsupported.setText(hdrError);
        applyEnabled(binding.saturation.getRoot(), enabled);
        applyEnabled(binding.contrast.getRoot(), enabled);
        applyEnabled(binding.brightness.getRoot(), enabled);
        applyEnabled(binding.gamma.getRoot(), false); // 官方 Media3 无伽马等价物，死设置不可选
        applyEnabled(binding.hue.getRoot(), enabled);
        applyEnabled(binding.temperature.getRoot(), enabled);
        applyEnabled(binding.sharpness.getRoot(), enabled && sharpnessSupported);
        applyEnabled(binding.shadow.getRoot(), false); // 官方 Media3 无暗部提升等价物，死设置不可选
        ensureFocusVisible();
    }

    // 电视焦点回落：解码器事件把当前聚焦行灰掉/隐藏后，焦点移到相邻可用控件，不让遥控器焦点消失
    private void ensureFocusVisible() {
        if (!Util.isLeanback() || released) return;
        View focused = binding.getRoot().findFocus();
        if (focused == null || (focused.isShown() && focused.isEnabled())) return;
        List<View> order = focusOrder();
        int index = order.indexOf(focused);
        for (int distance = 1; distance < order.size(); distance++) {
            if (requestFocusIfUsable(order, index + distance)) return;
            if (requestFocusIfUsable(order, index - distance)) return;
        }
        for (View candidate : order) if (requestFocusIfUsable(candidate)) return;
    }

    private boolean requestFocusIfUsable(List<View> order, int index) {
        return index >= 0 && index < order.size() && requestFocusIfUsable(order.get(index));
    }

    private boolean requestFocusIfUsable(View candidate) {
        if (!candidate.isShown() || !candidate.isEnabled() || !candidate.isFocusable()) return false;
        return candidate.requestFocus();
    }

    // 面板内视觉顺序的焦点候选（页眉+标签+当前页控件），回落时按与原焦点距离由近及远找
    private List<View> focusOrder() {
        List<View> order = new java.util.ArrayList<>();
        order.add(binding.compare);
        order.add(binding.reset);
        order.add(binding.tabPreset);
        order.add(binding.tabAdjust);
        order.add(binding.tabAdvanced);
        if (currentTab == TAB_ADVANCED) {
            order.add(binding.tunnel);
            order.add(binding.hdrToSdr);
            order.add(binding.dolbyVisionAuto);
            order.add(binding.dolbyVisionOn);
            order.add(binding.dolbyVisionOff);
        } else if (currentTab == 1) {
            order.add(binding.saturation.slider);
            order.add(binding.contrast.slider);
            order.add(binding.brightness.slider);
            order.add(binding.hue.slider);
            order.add(binding.temperature.slider);
        } else {
            for (int[] preset : PRESETS) {
                View chip = binding.getRoot().findViewById(preset[1]);
                if (chip != null) order.add(chip);
            }
        }
        return order;
    }

    private void updateEffectActions() {
        boolean effectsTab = currentTab != TAB_ADVANCED;
        boolean visible = effectsError != null && effectsTab;
        // 对比预览：画质效果开着，或只开 HDR 转 SDR 且当前确为 HDR（按住看原画）时可用，高级页同样可用；
        // 预览按住期间保持可用，确保松手事件能结束预览（状态中途变不支持不硬取消）
        applyEnabled(binding.compare, previewOriginal || (effectsSupported && VideoSetting.isEnabled()) || player.hasHdrToSdrContent());
        // 重置三页都可用（高级页重置关 HDR/隧道/杜比策略）
        applyEnabled(binding.reset, true);
        binding.unsupported.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) binding.unsupported.setText(effectsError);
    }

    private void apply() {
        if (isPlayerAvailable()) player.refreshVideoSetting();
    }

    private void syncControls() {
        syncSwitches();
        updatePresetCheck();
        bindSliders();
        updateControls();
    }

    private void setVideoSetting(int preset) {
        if (!isPlayerAvailable()) VideoSetting.putPreset(preset);
        else player.setVideoSetting(preset);
    }

    private boolean canSetVideoSetting() {
        return isPlayerAvailable() && player.canSetVideoSetting();
    }

    private boolean supportsSharpness() {
        return player.supportsVideoSharpness();
    }

    private String getUnsupportedText() {
        lastEffectsErrors = isPlayerAvailable() ? player.getVideoSettingErrors() : List.of();
        String text = joinErrors(lastEffectsErrors);
        return text != null ? text : ResUtil.getString(R.string.error_video_effect_unsupported);
    }

    // 多因并列显示（每因一行，三语文案复用现有字符串资源）；
    // 只在解码器相关原因（FFmpeg 软解 / IJK 无效果通道的通用不支持）时附实际解码器名，
    // 隧道/DRM/杜比直通灰掉与解码器无关，不附以免误导
    @Nullable
    private String joinErrors(List<Integer> errors) {
        if (errors == null || errors.isEmpty()) return null;
        StringBuilder builder = new StringBuilder();
        for (int error : errors) {
            if (builder.length() > 0) builder.append('\n');
            builder.append(ResUtil.getString(error));
        }
        boolean decoderRelated = errors.contains(R.string.error_video_effect_ffmpeg)
                || errors.contains(R.string.error_hdr_to_sdr_ffmpeg)
                || errors.contains(R.string.error_video_effect_unsupported)
                || errors.contains(R.string.error_hdr_to_sdr_unsupported);
        String decoderName = decoderRelated && isPlayerAvailable() ? player.getVideoDecoderName() : null;
        // 预判/已释放/未知等标注名自带说明，不再加「当前解码器」前缀冒充正在跑的解码器
        if (decoderName != null && !decoderName.isEmpty()) builder.append('\n').append(decoderName.contains("(") || decoderName.contains("（")
                ? decoderName : ResUtil.getString(R.string.player_video_decoder_name, decoderName));
        return builder.toString();
    }

    private boolean isPlayerAvailable() {
        return !player.isReleased();
    }

    private void showTab(int index) {
        View[] roots = {binding.presetSection, binding.adjustSection, binding.advancedSection};
        MaterialButton[] tabs = getTabs();
        for (int i = 0; i < roots.length; i++) roots[i].setVisibility(index == i ? View.VISIBLE : View.GONE);
        currentTab = index;
        updateEffectActions();
        ensureFocusVisible();
        int focusId = tabs[index].getId();
        binding.reset.setNextFocusDownId(focusId);
        binding.compare.setNextFocusDownId(focusId);
    }

    private MaterialButton[] getTabs() {
        return new MaterialButton[]{binding.tabPreset, binding.tabAdjust, binding.tabAdvanced};
    }

    private void previewOriginal(boolean original) {
        if (previewOriginal == original) return;
        previewOriginal = original;
        binding.compare.setSelected(original);
        if (!isPlayerAvailable()) return;
        player.previewVideoSetting(original);
    }

    private int chipForPreset(int preset) {
        for (int[] item : PRESETS) if (item[0] == preset) return item[1];
        return View.NO_ID;
    }

    private int presetForChip(int chipId) {
        for (int[] item : PRESETS) if (item[1] == chipId) return item[0];
        return VideoEffectPreset.CUSTOM;
    }

    private int getAppliedPreset() {
        return VideoSetting.isEnabled() ? VideoSetting.getPreset() : VideoEffectPreset.OFF;
    }

    private String format(float value, String format) {
        return String.format(Locale.getDefault(), format, value);
    }
}
