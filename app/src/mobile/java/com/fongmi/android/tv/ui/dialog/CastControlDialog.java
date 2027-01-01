package com.fongmi.android.tv.ui.dialog;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.CastVideo;
import com.fongmi.android.tv.databinding.DialogCastControlBinding;
import com.fongmi.android.tv.dlna.DLNACastSession;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

/**
 * Remote control for a live DLNA cast session. Closing this dialog keeps
 * casting; reopening the cast entry brings it back. Stop returns playback
 * to the phone at the TV's position (episode switching goes through local
 * playback, then cast again).
 */
public class CastControlDialog extends BaseBottomSheetDialog implements DLNACastSession.Listener {

    private static final String TAG = "cast_control";
    private static boolean showing;

    private DialogCastControlBinding binding;
    private boolean seeking;
    private boolean volumeSeeking;
    private boolean ended;

    public static void show(FragmentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (activity.getSupportFragmentManager().isStateSaved()) return;
        if (showing) return;
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof CastControlDialog) return;
        showing = true;
        try {
            new CastControlDialog().show(activity.getSupportFragmentManager(), TAG);
        } catch (IllegalStateException e) {
            showing = false;
        }
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogCastControlBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        showing = true;
        DLNACastSession session = DLNACastSession.get();
        CastVideo video = session.getVideo();
        if (!session.isActive()) {
            // Session ended while this dialog was being (re)created
            // (rotation/background): local resume was already handled by
            // the session; just surface the outcome and close.
            DLNACastSession.Ended endedRecord = session.consumeEnded();
            ended = true;
            if (endedRecord != null && endedRecord.message() != null) Notify.show(endedRecord.message());
            dismissAllowingStateLoss();
            return;
        }
        if (session.getDevice() != null) binding.title.setText(getString(R.string.cast_control_title, session.getDevice().getDisplayName()));
        if (video != null) binding.name.setText(video.name());
        session.addListener(this);
        refresh();
    }

    @Override
    protected void initEvent() {
        binding.playPause.setOnClickListener(v -> {
            DLNACastSession session = DLNACastSession.get();
            if (session.getState() == DLNACastSession.State.PAUSED) session.resume();
            else session.pause();
        });
        binding.stop.setOnClickListener(v -> DLNACastSession.get().stop());
        binding.close.setOnClickListener(v -> dismiss());
        binding.seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) binding.position.setText(Util.timeMs(seekTarget(progress)));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                seeking = false;
                DLNACastSession.get().seekTo(seekTarget(bar.getProgress()));
            }
        });
        binding.volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                volumeSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                volumeSeeking = false;
                DLNACastSession.get().setVolume(bar.getProgress());
            }
        });
    }

    private long seekTarget(int progress) {
        long duration = DLNACastSession.get().getDurationMs();
        return duration > 0 ? duration * progress / 1000 : 0;
    }

    private void refresh() {
        if (binding == null || ended) return;
        DLNACastSession session = DLNACastSession.get();
        if (!session.isActive()) return;
        boolean paused = session.getState() == DLNACastSession.State.PAUSED;
        binding.playPause.setText(paused ? R.string.play : R.string.pause);
        binding.state.setText(session.getState() == DLNACastSession.State.PAUSED ? R.string.cast_paused
                : session.getState() == DLNACastSession.State.BUFFERING || session.getState() == DLNACastSession.State.STARTING
                ? R.string.cast_buffering : R.string.cast_playing);
        long duration = session.getDurationMs();
        boolean seekable = duration > 0 && session.hasSeekControl();
        binding.seek.setEnabled(seekable);
        if (!seeking) {
            binding.seek.setProgress(seekable ? (int) Math.min(1000, session.getPositionMs() * 1000 / duration) : 0);
            binding.position.setText(Util.timeMs(session.getPositionMs()));
        }
        binding.duration.setText(seekable ? Util.timeMs(duration) : "--:--");
        boolean volume = session.hasVolumeControl();
        binding.volume.setEnabled(volume);
        binding.volumeLabel.setText(volume ? getString(R.string.cast_volume) : getString(R.string.cast_volume_unsupported));
        if (volume && !volumeSeeking && session.getVolume() >= 0) binding.volume.setProgress(session.getVolume());
    }

    @Override
    public void onSessionChanged() {
        refresh();
    }

    @Override
    public void onSessionEnded(boolean resumeLocal, long positionMs, String message) {
        // Local resume is owned by the session (it must happen even when
        // this dialog is closed); here we only surface and close.
        ended = true;
        DLNACastSession.get().consumeEnded();
        if (message != null) Notify.show(message);
        dismissAllowingStateLoss();
    }

    @Override
    public void onSessionError(String message) {
        Notify.show(message);
        refresh();
    }

    @Override
    public void onDestroyView() {
        showing = false;
        DLNACastSession.get().removeListener(this);
        super.onDestroyView();
        binding = null;
    }
}
