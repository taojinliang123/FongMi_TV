package com.fongmi.android.tv.player.effect.audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import com.fongmi.android.tv.setting.AudioSetting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 音频软件处理（EXO 管线）：声道模式（立体下混/单声道/左右反转/只左/只右）、
 * 平衡、中置增益、前级衰减、增益提升、响度与稳定性（动态压缩）。
 * 输出声道数与输入一致，设置切换即时生效无需重配管线。
 * 仅处理 PCM16 与 float，其余编码直通（直通/透传时管线本身不走这里）。
 */
public final class ChannelMixAudioProcessor extends BaseAudioProcessor {

    private volatile boolean bypass;
    private float envelope;

    public void setBypass(boolean bypass) {
        this.bypass = bypass;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws AudioProcessor.UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            // 编码直通（AC3/EAC3 等）不处理：返回 NOT_SET 让管线旁路本处理器，抛异常会报 Failed Runtime Check
            return AudioFormat.NOT_SET;
        }
        return inputAudioFormat;
    }

    @Override
    protected void onFlush() {
        envelope = 0;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int channels = inputAudioFormat.channelCount;
        if (bypass || !inputBuffer.hasRemaining()) {
            passThrough(inputBuffer);
            return;
        }
        Params params = new Params(channels);
        if (!params.active) {
            passThrough(inputBuffer);
            return;
        }
        if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) processFloat(inputBuffer, params);
        else processPcm16(inputBuffer, params);
    }

    private void passThrough(ByteBuffer inputBuffer) {
        ByteBuffer output = replaceOutputBuffer(inputBuffer.remaining());
        // replaceOutputBuffer 可能复用输入 buffer 本身，自拷贝会抛 The source buffer is this buffer
        if (output != inputBuffer) output.put(inputBuffer);
        else output.position(output.limit());
        output.flip();
    }

    private void processPcm16(ByteBuffer input, Params params) {
        int channels = params.channels;
        int frameSize = channels * 2;
        int frames = input.remaining() / frameSize;
        ByteBuffer output = replaceOutputBuffer(frames * frameSize);
        output.order(ByteOrder.nativeOrder());
        input.order(ByteOrder.nativeOrder());
        float[] frame = new float[channels];
        for (int i = 0; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) frame[ch] = input.getShort() / 32768f;
            process(frame, params);
            for (int ch = 0; ch < channels; ch++) output.putShort((short) Math.round(clamp(frame[ch]) * 32767f));
        }
        output.flip();
    }

    private void processFloat(ByteBuffer input, Params params) {
        int channels = params.channels;
        int frameSize = channels * 4;
        int frames = input.remaining() / frameSize;
        ByteBuffer output = replaceOutputBuffer(frames * frameSize);
        output.order(ByteOrder.nativeOrder());
        input.order(ByteOrder.nativeOrder());
        float[] frame = new float[channels];
        for (int i = 0; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) frame[ch] = input.getFloat();
            process(frame, params);
            for (int ch = 0; ch < channels; ch++) output.putFloat(clamp(frame[ch]));
        }
        output.flip();
    }

    private void process(float[] frame, Params params) {
        int channels = params.channels;
        if (channels >= 2) mix(frame, params.mode, channels);
        if (params.centerGain != 1f && channels > 2) frame[2] *= params.centerGain;
        if ((params.balanceLeft != 1f || params.balanceRight != 1f) && channels >= 2) {
            frame[0] *= params.balanceLeft;
            frame[1] *= params.balanceRight;
        }
        float peak = 0;
        for (float sample : frame) peak = Math.max(peak, Math.abs(sample));
        float gain = params.gain;
        if (params.ratio > 1f) {
            // 包络跟随：快攻慢放，阈值以上按 ratio 压缩，响度另加 makeup 提升
            float coefficient = peak > envelope ? 0.01f : 0.0005f;
            envelope += coefficient * (peak - envelope);
            if (envelope > params.threshold) {
                float compressed = params.threshold + (envelope - params.threshold) / params.ratio;
                gain *= compressed / envelope;
            }
            gain *= params.makeup;
        }
        if (gain != 1f) for (int ch = 0; ch < channels; ch++) frame[ch] *= gain;
    }

    private void mix(float[] frame, int mode, int channels) {
        switch (mode) {
            case AudioSetting.CHANNEL_MONO -> {
                float sum = 0;
                for (float sample : frame) sum += sample;
                float mono = sum / channels;
                for (int ch = 0; ch < channels; ch++) frame[ch] = mono;
            }
            case AudioSetting.CHANNEL_REVERSE -> {
                float left = frame[0];
                frame[0] = frame[1];
                frame[1] = left;
            }
            case AudioSetting.CHANNEL_LEFT -> fillFront(frame, frame[0]);
            case AudioSetting.CHANNEL_RIGHT -> fillFront(frame, frame[1]);
            case AudioSetting.CHANNEL_STEREO -> {
                // 多声道下混到前左右：中置均分、环绕衰减叠加，其余静音
                float left = frame[0];
                float right = frame[1];
                if (channels > 2) {
                    left += frame[2] / 2;
                    right += frame[2] / 2;
                }
                if (channels > 4) left += frame[4] / 2;
                if (channels > 5) right += frame[5] / 2;
                frame[0] = left;
                frame[1] = right;
                for (int ch = 2; ch < channels; ch++) frame[ch] = 0;
            }
        }
    }

    private void fillFront(float[] frame, float sample) {
        frame[0] = sample;
        frame[1] = sample;
        for (int ch = 2; ch < frame.length; ch++) frame[ch] = 0;
    }

    private float clamp(float value) {
        return Math.max(-1f, Math.min(1f, value));
    }

    private static float millibelToGain(int millibel) {
        return (float) Math.pow(10, millibel / 2000.0);
    }

    private static final class Params {

        final int channels;
        final int mode;
        final float centerGain;
        final float balanceLeft;
        final float balanceRight;
        final float gain;
        final float ratio;
        final float threshold;
        final float makeup;
        final boolean active;

        Params(int channels) {
            this.channels = channels;
            mode = AudioSetting.resolveChannelMode(AudioSetting.getChannelMode(), channels);
            centerGain = AudioSetting.isCenterGainAvailable(channels) ? millibelToGain(AudioSetting.getCenterGain()) : 1f;
            int balance = AudioSetting.canBalanceChannel(mode) ? AudioSetting.getBalance() : 0;
            balanceLeft = balance > 0 ? 1f - balance / 100f : 1f;
            balanceRight = balance < 0 ? 1f + balance / 100f : 1f;
            gain = millibelToGain(AudioSetting.getPreamp() + AudioSetting.getBoost());
            int stability = AudioSetting.getStability();
            boolean loudness = AudioSetting.isLoudnessEnabled();
            ratio = loudness ? 3f : stability > 0 ? 1f + stability / 100f * 3f : 1f;
            threshold = loudness ? 0.125f : 0.25f;
            makeup = loudness ? 2f : 1f;
            active = mode != AudioSetting.CHANNEL_AUTO || centerGain != 1f || balance != 0 || gain != 1f || ratio > 1f;
        }
    }
}
