package com.fongmi.android.tv.player.effect.audio;

import android.media.audiofx.Equalizer;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;

import com.fongmi.android.tv.setting.AudioSetting;

/**
 * 音频效果（官方路径）：
 * 均衡器改用系统 android.media.audiofx.Equalizer，挂在播放器当前音频会话上，
 * 把 AudioSetting 的 10 段电平（millibel）按中心频率就近映射到设备均衡器频段。
 * 声道模式由 ChannelMixAudioProcessor 软件处理；平衡/中置增益/响度/稳定性/增益提升等无系统等价物，设置项保留但不生效。
 */
public final class ExoAudioEffectController {

    private final ChannelMixAudioProcessor channelProcessor = new ChannelMixAudioProcessor();
    private Equalizer equalizer;
    private int sessionId = -1;

    /** 声道模式软件处理（下混/单声道/反转/只左/只右），插入 EXO 音频管线。 */
    public AudioProcessor getProcessor() {
        return channelProcessor;
    }

    public boolean apply(ExoPlayer player, boolean bypass) {
        channelProcessor.setBypass(bypass);
        if (bypass) {
            release();
            return true;
        }
        boolean hasEffect = AudioSetting.isEnabled() || AudioSetting.getDialogue() != 0;
        short[] levels = hasEffect ? AudioSetting.getAppliedLevels(AudioEffectBands.STANDARD) : new short[0];
        boolean allZero = true;
        for (short level : levels) if (level != 0) {
            allZero = false;
            break;
        }
        if (levels.length == 0 || allZero) {
            release();
            return true;
        }
        int session = player.getAudioSessionId();
        if (session <= 0) return false;
        try {
            if (equalizer == null || sessionId != session) {
                release();
                equalizer = new Equalizer(0, session);
                sessionId = session;
            }
            short[] range = equalizer.getBandLevelRange();
            int bandCount = equalizer.getNumberOfBands();
            for (int i = 0; i < levels.length; i++) {
                int band = nearestBand(equalizer, bandCount, AudioEffectBands.STANDARD.getCenterFrequency(i) / 1000);
                if (band < 0) continue;
                short level = (short) Math.clamp(levels[i], range[0], range[1]);
                equalizer.setBandLevel((short) band, level);
            }
            equalizer.setEnabled(true);
            return true;
        } catch (RuntimeException e) {
            release();
            return false;
        }
    }

    private static int nearestBand(Equalizer equalizer, int bandCount, int frequencyHz) {
        int best = -1;
        int bestDistance = Integer.MAX_VALUE;
        for (short band = 0; band < bandCount; band++) {
            int distance = Math.abs(equalizer.getCenterFreq(band) / 1000 - frequencyHz);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = band;
            }
        }
        return best;
    }

    public void release() {
        if (equalizer != null) {
            try {
                equalizer.release();
            } catch (RuntimeException ignored) {
            }
            equalizer = null;
        }
        sessionId = -1;
    }
}
