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
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

/**
 * Remote control for a live DLNA cast session. Closing this dialog keeps
 * casting; reopening the cast entry brings it back. Stop returns playback
 * to the phone at the TV's position (episode switching goes through local
 * playback, then cast again).
 */
public class CastControlDialog extends BaseBottomSheetDialog implements DLNACastSession.Listener {

    private DialogCastControlBinding binding;
    private String sourceUrl;
    private boolean seeking;
    private boolean volumeSeeking;
    private boolean ended;

    public static void show(FragmentActivity activity) {
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof CastControlDialog) return;
        new CastControlDialog().show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding(@NonNull LayoutInflater inflater, @Nullable ViewGroup container) {
        return binding = DialogCastControlBinding.inflate(inflater, container, false);
    }

    @Override
    protected void initView() {
        DLNACastSession session = DLNACastSession.get();
        CastVideo video = session.getVideo();
        sourceUrl = video == null ? null : video.url();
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
        boolean seekable = duration > 0;
        binding.seek.setEnabled(seekable);
        if (!seeking) {
            binding.seek.setProgress(seekable ? (int) Math.min(1000, session.getPositionMs() * 1000 / duration) : 0);
            binding.position.setText(Util.timeMs(session.getPositionMs()));
        }
        binding.duration.setText(seekable ? Util.timeMs(duration) : "--:--");
        boolean volume = session.hasVolumeControl() && session.getVolume() >= 0;
        binding.volume.setEnabled(volume);
        binding.volumeLabel.setText(volume ? getString(R.string.cast_volume) : getString(R.string.cast_volume_unsupported));
        if (volume && !volumeSeeking) binding.volume.setProgress(session.getVolume());
    }

    @Override
    public void onSessionChanged() {
        refresh();
    }

    @Override
    public void onSessionEnded(boolean resumeLocal, long positionMs, String message) {
        ended = true;
        if (message != null) Notify.show(message);
        if (resumeLocal) resumeLocal(positionMs);
        dismissAllowingStateLoss();
    }

    @Override
    public void onSessionError(String message) {
        Notify.show(message);
        refresh();
    }

    private void resumeLocal(long positionMs) {
        PlaybackService service = Server.get().getService();
        PlayerManager player = service == null ? null : service.player();
        if (player == null || player.isReleased() || player.isEmpty()) return;
        if (sourceUrl != null && !sourceUrl.equals(player.getUrl())) return;
        if (player.isLive()) player.play();
        else player.replay(positionMs);
    }

    @Override
    public void onDestroyView() {
        DLNACastSession.get().removeListener(this);
        super.onDestroyView();
        binding = null;
    }
}
