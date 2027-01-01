package com.fongmi.android.tv.ui.dialog;

import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.Constant;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.CastVideo;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.bean.History;
import com.fongmi.android.tv.dlna.DLNACast;
import com.fongmi.android.tv.dlna.DLNACastSession;
import com.fongmi.android.tv.impl.Callback;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.ResUtil;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

import java.io.IOException;
import java.util.List;

import okhttp3.Call;
import okhttp3.FormBody;
import okhttp3.OkHttpClient;
import okhttp3.Response;

public class CastDialog extends DeviceDialog {

    private static final String TAG = "cast_dialog";
    private static boolean showing;
    /** App-device cast has no session object; remember it so a second cast cannot double-play. */
    private static volatile String appCastUrl;

    private final OkHttpClient client;

    private CastVideo video;
    private boolean fm;
    private boolean live;
    private Call appCall;
    private PlayerManager pausedPlayer;
    private boolean resumeOnCancel;

    public CastDialog() {
        client = OkHttp.client(Constant.TIMEOUT_SYNC);
    }

    public static CastDialog create(PlayerManager player) {
        return createInternal(player, player.isVod(), false);
    }

    public static CastDialog createLive(PlayerManager player) {
        return createInternal(player, false, true);
    }

    private static CastDialog createInternal(PlayerManager player, boolean app, boolean live) {
        CastDialog dialog = new CastDialog();
        dialog.fm = app;
        dialog.live = live;
        dialog.video = CastVideo.create(player, dialog.fm ? player.getPosition() : C.TIME_UNSET);
        Bundle args = new Bundle();
        args.putBoolean("app", dialog.fm);
        args.putBoolean("live", dialog.live);
        args.putString("video", App.gson().toJson(dialog.video));
        args.putString("config", Config.vod().toString());
        dialog.setArguments(args);
        return dialog;
    }

    public CastDialog history(History history) {
        String id = history.getVodId();
        String fd = history.getVodId();
        if (fd.startsWith("/")) fd = Server.get().getAddress() + "/file" + fd.replace(Path.rootPath(), "");
        if (fd.startsWith("file")) fd = Server.get().getAddress() + "/" + CastVideo.encodePath(fd.replace(Path.rootPath(), "").replace("://", ""));
        if (fd.contains("127.0.0.1")) fd = fd.replace("127.0.0.1", Util.getIp());
        requireArguments().putString("history", history.toString().replace(id, fd));
        return this;
    }

    public void show(FragmentActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (activity.getSupportFragmentManager().isStateSaved()) return;
        // A cast session is already running (including still starting):
        // the cast entry becomes its remote control, never a second
        // device list that could start a parallel cast.
        if (DLNACastSession.get().isActive()) {
            CastControlDialog.show(activity);
            return;
        }
        if (showing) return;
        for (Fragment f : activity.getSupportFragmentManager().getFragments()) if (f instanceof CastDialog) return;
        showing = true;
        try {
            show(activity.getSupportFragmentManager(), TAG);
        } catch (IllegalStateException e) {
            showing = false;
        }
    }

    @Override
    public void onDestroyView() {
        showing = false;
        super.onDestroyView();
    }

    @Override
    protected boolean includeAppDevices() {
        return fm;
    }

    @Override
    protected void initView() {
        showing = true;
        Bundle args = requireArguments();
        fm = args.getBoolean("app");
        live = args.getBoolean("live");
        video = App.gson().fromJson(args.getString("video"), CastVideo.class);
        super.initView();
        binding.title.setText(R.string.device_cast_title);
    }

    @Override
    protected boolean includeDlnaDevices() {
        return true;
    }

    @Override
    public void onItemClick(Device item) {
        requestLocalNetwork(() -> cast(item));
    }

    private PlayerManager currentPlayer() {
        PlaybackService service = Server.get().getService();
        PlayerManager player = service == null ? null : service.player();
        if (player == null || player.isReleased() || player.isEmpty()) return null;
        return player;
    }

    /**
     * Snapshot at the moment of casting, not when the dialog opened:
     * local playback kept going while devices were searched, and may even
     * have advanced to the next episode.
     */
    private void cast(Device item) {
        if (!accepts(item)) return;
        if (DLNACastSession.get().isActive()) {
            dismissAllowingStateLoss();
            FragmentActivity activity = getActivity();
            if (activity != null) CastControlDialog.show(activity);
            return;
        }
        PlayerManager player = currentPlayer();
        if (player == null) {
            // Never cast the stale snapshot captured when the dialog opened.
            Notify.show(R.string.cast_episode_changed);
            return;
        }
        // 普通渐进流直播 isLive()=false（无直播窗口），不能靠它判直播页：
        // 直播弹窗以显式 live 标记为准，不再误报「已切换集数」；
        // 点播弹窗下播放器已变成直播流才算页面已切换
        if (!live && player.isLive()) {
            Notify.show(R.string.cast_episode_changed);
            return;
        }
        if (appCastUrl != null) {
            if (appCastUrl.equals(player.getUrl()) && !player.isPlaying()) {
                Notify.show(R.string.cast_already_casting);
                return;
            }
            appCastUrl = null;
        }
        CastVideo fresh = CastVideo.create(player, fm ? player.getPosition() : C.TIME_UNSET);
        if (live && !fresh.live()) fresh = new CastVideo(fresh.name(), fresh.url(), fresh.position(), fresh.headers(),
                fresh.duration(), fresh.subtitleUrl(), fresh.subtitleMime(), fresh.drm(), fresh.danmaku(),
                fresh.speed(), fresh.format(), fresh.originalUrl(), true, fresh.wasPlaying(), fresh.size());
        if (!item.isDLNA() && video != null && !fresh.originalUrl().equals(video.originalUrl())) {
            // App casting sends the history captured with the dialog; if the
            // episode changed underneath, that would cast the old episode.
            Notify.show(R.string.cast_episode_changed);
            return;
        }
        video = fresh;
        int id = beginOperation(item, R.string.device_cast_pending);
        if (id == 0) return;
        if (item.isDLNA()) castDlna(item, id, player);
        else castApp(item, id, player);
    }

    private void castDlna(Device item, int id, PlayerManager player) {
        // Pause local first: if the TV then fails, local resumes; if it
        // succeeds there is no double playback while confirming.
        pausedPlayer = player;
        resumeOnCancel = player != null && player.isPlaying();
        if (player != null) player.pause();
        DLNACastSession.get().start(requireActivity(), item, video, new DLNACastSession.StartListener() {
            @Override
            public void onStarted(List<String> notices) {
                resumeOnCancel = false;
                pausedPlayer = null;
                if (!completeOperation(id)) return;
                FragmentActivity activity = getActivity();
                dismissAllowingStateLoss();
                if (!notices.isEmpty()) Notify.show(String.join("\n", notices));
                // Backgrounded/state-saved: showing a dialog now would
                // crash; the session is live and the cast entry reopens
                // its control when the user returns.
                if (activity != null && !activity.isFinishing()
                        && !activity.getSupportFragmentManager().isStateSaved()) {
                    CastControlDialog.show(activity);
                }
            }

            @Override
            public void onFailed(String message) {
                resumeLocal();
                if (completeOperation(id)) Notify.show(DLNACast.message(message));
            }
        });
    }

    private void castApp(Device item, int id, PlayerManager player) {
        // Pause local while pending, like DLNA: otherwise both sides play
        // until the app device answers.
        pausedPlayer = player;
        resumeOnCancel = player != null && player.isPlaying();
        if (player != null) player.pause();
        Callback callback = getCallback(id, player);
        appCall = OkHttp.newCall(client, item.getIp().concat("/action?do=cast"), buildBody(player));
        appCall.enqueue(callback);
    }

    private void resumeLocal() {
        if (resumeOnCancel && pausedPlayer != null && !pausedPlayer.isReleased()) pausedPlayer.play();
        resumeOnCancel = false;
        pausedPlayer = null;
    }

    @Override
    protected void onOperationCancelled() {
        // Dialog closed/rotated while pending: cancel the whole chain so
        // it cannot complete behind the user's back (double/half cast).
        boolean appPending = appCall != null;
        if (appCall != null) appCall.cancel();
        appCall = null;
        DLNACastSession.get().cancelStart();
        if (appPending) {
            // The request may already have reached the app device, which
            // has no stop endpoint: do not resume local into a double
            // play; leave it paused and say so.
            resumeOnCancel = false;
            pausedPlayer = null;
            Notify.show(R.string.cast_app_cancel_unconfirmed);
        } else {
            resumeLocal();
        }
    }

    private Callback getCallback(int id, PlayerManager player) {
        MediaItem source = player == null ? null : player.getCurrentMediaItem();
        return new Callback() {
            @Override
            public void success() {
                resumeOnCancel = false;
                pausedPlayer = null;
                if (!completeOperation(id)) return;
                appCastUrl = player == null ? null : player.getUrl();
                if (source != null && !player.isReleased() && source == player.getCurrentMediaItem()
                        && getActivity() instanceof CastDialog.Listener listener) listener.onCasted();
                dismissAllowingStateLoss();
            }

            @Override
            public void error(String msg) {
                resumeLocal();
                if (completeOperation(id)) Notify.show(DLNACast.message(msg));
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                try (Response res = response) {
                    boolean accepted = res.isSuccessful() && res.body() != null && res.body().string().equals("OK");
                    App.post(() -> {
                        if (accepted) success();
                        else error(ResUtil.getString(R.string.device_offline));
                    });
                } catch (IOException e) {
                    onFailure(call, e);
                }
            }

            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                if (!call.isCanceled()) App.post(() -> error(e.getMessage()));
            }
        };
    }

    private FormBody buildBody(PlayerManager player) {
        History history = History.objectFrom(requireArguments().getString("history"));
        if (player != null && history != null) history.setPosition(player.getPosition());
        // Config captured with the dialog, not whatever is current now:
        // pairing a fresh config with the captured history casts wrong.
        String config = requireArguments().getString("config");
        return new FormBody.Builder().add("device", Device.get().toString())
                .add("config", config == null ? Config.vod().toString() : config)
                .add("history", history == null ? "" : history.toString()).build();
    }

    public interface Listener {

        void onCasted();
    }
}
