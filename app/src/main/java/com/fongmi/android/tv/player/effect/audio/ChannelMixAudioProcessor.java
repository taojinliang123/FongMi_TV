package com.fongmi.android.tv.player.effect.audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import com.fongmi.android.tv.setting.AudioSetting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 声道模式软件处理（EXO 管线）：立体下混/单声道/左右反转/只左/只右。
 * 输出声道数与输入一致（下混只保留前左右、其余静音），模式切换即时生效无需重配管线。
 * 仅处理 PCM16 与 float，其余编码直通（直通/透传时管线本身不走这里）。
 */
public final class ChannelMixAudioProcessor extends BaseAudioProcessor {

    private volatile boolean bypass;

    public void setBypass(boolean bypass) {
        this.bypass = bypass;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat) throws AudioProcessor.UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw new AudioProcessor.UnhandledAudioFormatException(inputAudioFormat);
        }
        return inputAudioFormat;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int mode = bypass ? AudioSetting.CHANNEL_AUTO : AudioSetting.resolveChannelMode(AudioSetting.getChannelMode(), inputAudioFormat.channelCount);
        int channels = inputAudioFormat.channelCount;
        if (mode == AudioSetting.CHANNEL_AUTO || channels < 2 || !inputBuffer.hasRemaining()) {
            ByteBuffer output = replaceOutputBuffer(inputBuffer.remaining());
            output.put(inputBuffer);
            output.flip();
            return;
        }
        if (inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT) processFloat(inputBuffer, mode, channels);
        else processPcm16(inputBuffer, mode, channels);
    }

    private void processPcm16(ByteBuffer input, int mode, int channels) {
        int frameSize = channels * 2;
        int frames = input.remaining() / frameSize;
        ByteBuffer output = replaceOutputBuffer(frames * frameSize);
        output.order(ByteOrder.nativeOrder());
        input.order(ByteOrder.nativeOrder());
        short[] frame = new short[channels];
        for (int i = 0; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) frame[ch] = input.getShort();
            mix(frame, mode, channels);
            for (int ch = 0; ch < channels; ch++) output.putShort(frame[ch]);
        }
        output.flip();
    }

    private void processFloat(ByteBuffer input, int mode, int channels) {
        int frameSize = channels * 4;
        int frames = input.remaining() / frameSize;
        ByteBuffer output = replaceOutputBuffer(frames * frameSize);
        output.order(ByteOrder.nativeOrder());
        input.order(ByteOrder.nativeOrder());
        float[] frame = new float[channels];
        for (int i = 0; i < frames; i++) {
            for (int ch = 0; ch < channels; ch++) frame[ch] = input.getFloat();
            mix(frame, mode, channels);
            for (int ch = 0; ch < channels; ch++) output.putFloat(frame[ch]);
        }
        output.flip();
    }

    private void mix(short[] frame, int mode, int channels) {
        switch (mode) {
            case AudioSetting.CHANNEL_MONO -> {
                int sum = 0;
                for (short sample : frame) sum += sample;
                short mono = (short) (sum / channels);
                for (int ch = 0; ch < channels; ch++) frame[ch] = mono;
            }
            case AudioSetting.CHANNEL_REVERSE -> {
                short left = frame[0];
                frame[0] = frame[1];
                frame[1] = left;
            }
            case AudioSetting.CHANNEL_LEFT -> fillFront(frame, frame[0]);
            case AudioSetting.CHANNEL_RIGHT -> fillFront(frame, frame[1]);
            case AudioSetting.CHANNEL_STEREO -> {
                // 多声道下混到前左右：中置均分、环绕衰减叠加，其余静音
                int left = frame[0];
                int right = frame[1];
                if (channels > 2) {
                    left += frame[2] / 2;
                    right += frame[2] / 2;
                }
                if (channels > 4) {
                    left += frame[4] / 2;
                    right += frame[5] / 2;
                }
                frame[0] = clamp(left);
                frame[1] = clamp(right);
                for (int ch = 2; ch < channels; ch++) frame[ch] = 0;
            }
        }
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
                float left = frame[0];
                float right = frame[1];
                if (channels > 2) {
                    left += frame[2] / 2;
                    right += frame[2] / 2;
                }
                if (channels > 4) {
                    left += frame[4] / 2;
                    right += frame[5] / 2;
                }
                frame[0] = clamp(left);
                frame[1] = clamp(right);
                for (int ch = 2; ch < channels; ch++) frame[ch] = 0;
            }
        }
    }

    private void fillFront(short[] frame, short sample) {
        frame[0] = sample;
        frame[1] = sample;
        for (int ch = 2; ch < frame.length; ch++) frame[ch] = 0;
    }

    private void fillFront(float[] frame, float sample) {
        frame[0] = sample;
        frame[1] = sample;
        for (int ch = 2; ch < frame.length; ch++) frame[ch] = 0;
    }

    private short clamp(int value) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
    }

    private float clamp(float value) {
        return Math.max(-1f, Math.min(1f, value));
    }
}
