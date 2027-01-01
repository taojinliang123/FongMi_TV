package com.fongmi.android.tv.dlna;

import android.content.Context;

import androidx.media3.common.C;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.CastVideo;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.server.process.CastProxy;
import com.fongmi.android.tv.utils.ResUtil;

import org.jupnp.controlpoint.ControlPoint;
import org.jupnp.model.action.ActionInvocation;
import org.jupnp.model.meta.RemoteService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * One DLNA cast session: start handshake with playback confirmation,
 * delayed initial seek, then a control channel (pause/resume/stop/seek/
 * volume) kept in sync by polling GetTransportInfo/GetPositionInfo.
 * Singleton because the session outlives the dialogs that display it.
 */
public class DLNACastSession {

    public enum State {IDLE, STARTING, PLAYING, PAUSED, BUFFERING, ENDED}

    public interface StartListener {
        void onStarted(List<String> notices);

        void onFailed(String message);
    }

    public interface Listener {
        void onSessionChanged();

        /** Session over. resumeLocal=true means the TV stopped early/failed and local playback should continue at positionMs. */
        void onSessionEnded(boolean resumeLocal, long positionMs, String message);

        void onSessionError(String message);
    }

    private static final long POLL_MS = 2000;
    private static final long CONFIRM_INTERVAL_MS = 1000;
    private static final int CONFIRM_ATTEMPTS = 8;
    private static final int SEEK_ATTEMPTS = 4;
    private static final long SEEK_RETRY_MS = 1500;

    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Runnable poll = this::poll;

    private State state = State.IDLE;
    private Device device;
    private CastVideo video;
    private String effectiveUrl;
    private String proxyUrl;
    private String subtitleProxyUrl;
    private ControlPoint control;
    private RemoteService avt;
    private RemoteService rendering;
    private DLNACast.Pending pending;
    private int generation;
    private long positionMs;
    private long durationMs;
    private int volume = -1;
    private boolean keepAlive;
    private boolean seekNoticeShown;
    private long startedAt;
    private int stoppedPolls;
    private int pollCount;

    public static DLNACastSession get() {
        return Loader.INSTANCE;
    }

    public boolean isActive() {
        return state == State.STARTING || state == State.PLAYING || state == State.PAUSED || state == State.BUFFERING;
    }

    public boolean isStarting() {
        return state == State.STARTING;
    }

    public State getState() {
        return state;
    }

    public Device getDevice() {
        return device;
    }

    public CastVideo getVideo() {
        return video;
    }

    public long getPositionMs() {
        return positionMs;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public int getVolume() {
        return volume;
    }

    public boolean hasVolumeControl() {
        return rendering != null;
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public void start(Context context, Device target, CastVideo castVideo, StartListener listener) {
        if (isActive()) {
            listener.onFailed(ResUtil.getString(R.string.cast_failed));
            return;
        }
        if (castVideo.drm()) {
            // DLNA cannot carry Widevine/DRM licences; fail loudly instead
            // of handing the TV a stream it will silently refuse.
            listener.onFailed(ResUtil.getString(R.string.cast_drm_unsupported));
            return;
        }
        DLNACastManager manager = DLNACastManager.get();
        manager.acquireSession(context);
        control = manager.getControlPoint();
        avt = manager.findAVTransport(target);
        rendering = manager.findRenderingControl(target);
        if (control == null || avt == null) {
            manager.releaseSession();
            listener.onFailed(ResUtil.getString(R.string.device_offline));
            return;
        }
        int gen = ++generation;
        device = target;
        video = castVideo;
        state = State.STARTING;
        positionMs = Math.max(0, castVideo.position());
        durationMs = castVideo.position() == C.TIME_UNSET ? 0 : Math.max(0, castVideo.duration());
        volume = -1;
        stoppedPolls = 0;
        pollCount = 0;
        seekNoticeShown = false;
        List<String> notices = new ArrayList<>();
        effectiveUrl = prepareUrl(castVideo, notices);
        if (castVideo.isLocal() || proxyUrl != null) {
            Source.get().acquireKeepAlive();
            Server.get().acquireKeepAlive();
            keepAlive = true;
        }
        if (!castVideo.subtitleUrl().isEmpty()) notices.add(ResUtil.getString(R.string.cast_subtitle_notice));
        if (castVideo.danmaku()) notices.add(ResUtil.getString(R.string.cast_danmaku_notice));
        if (Math.abs(castVideo.speed() - 1f) > 0.01f) notices.add(ResUtil.getString(R.string.cast_speed_notice));
        notifyChanged();
        pending = DLNACast.execute(control, avt, "SetAVTransportURI",
                Map.of("CurrentURI", effectiveUrl, "CurrentURIMetaData", DLNACast.buildMetaData(castVideo, effectiveUrl, subtitleProxyUrl != null ? subtitleProxyUrl : castVideo.subtitleUrl())),
                DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
                    @Override
                    public void success(ActionInvocation i) {
                        if (gen == generation) play(gen, listener, notices);
                    }

                    @Override
                    public void failure(String message) {
                        if (gen == generation) failStart(listener, message);
                    }
                });
    }

    private String prepareUrl(CastVideo castVideo, List<String> notices) {
        proxyUrl = null;
        subtitleProxyUrl = null;
        if (castVideo.headers().isEmpty() || castVideo.isLocal()) return castVideo.url();
        String mime = DLNACast.mimeType(castVideo, castVideo.url());
        if ("application/dash+xml".equals(mime)) {
            // Rewriting a DASH manifest (BaseURL/segment templates) through
            // the phone proxy is not reliable; hand over the direct URL and
            // say headers could not be carried.
            notices.add(ResUtil.getString(R.string.cast_headers_not_carried));
            return castVideo.url();
        }
        proxyUrl = CastProxy.register(castVideo.url(), castVideo.headers());
        if (proxyUrl != null && !castVideo.subtitleUrl().isEmpty() && !castVideo.subtitleUrl().contains("127.0.0.1")) {
            subtitleProxyUrl = CastProxy.register(castVideo.subtitleUrl(), castVideo.headers());
        }
        if (proxyUrl == null) {
            notices.add(ResUtil.getString(R.string.cast_headers_not_carried));
            return castVideo.url();
        }
        return proxyUrl;
    }

    private void play(int gen, StartListener listener, List<String> notices) {
        pending = DLNACast.execute(control, avt, "Play", Map.of("Speed", "1"), DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen == generation) confirm(gen, listener, notices, 0);
            }

            @Override
            public void failure(String message) {
                if (gen == generation) failStart(listener, message);
            }
        });
    }

    /**
     * Play being accepted is not playback: some TVs accept then fail to
     * fetch/decode. Confirm via GetTransportInfo before reporting success,
     * so the caller can keep/resume local playback on failure.
     */
    private void confirm(int gen, StartListener listener, List<String> notices, int attempt) {
        pending = DLNACast.execute(control, avt, "GetTransportInfo", null, 5000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation) return;
                String transport = DLNACast.output(i, "CurrentTransportState");
                if (transport.equals("PLAYING") || transport.equals("PAUSED_PLAYBACK")) {
                    started(gen, listener, notices, transport);
                } else if (attempt + 1 >= CONFIRM_ATTEMPTS) {
                    if (transport.equals("TRANSITIONING")) started(gen, listener, notices, transport);
                    else failStart(listener, ResUtil.getString(R.string.cast_failed));
                } else {
                    App.post(() -> {
                        if (gen == generation) confirm(gen, listener, notices, attempt + 1);
                    }, CONFIRM_INTERVAL_MS);
                }
            }

            @Override
            public void failure(String message) {
                if (gen != generation) return;
                // TVs that do not implement GetTransportInfo: Play success is
                // all we have; polling will still catch an early stop.
                if (attempt >= 1) started(gen, listener, notices, "PLAYING");
                else App.post(() -> {
                    if (gen == generation) confirm(gen, listener, notices, attempt + 1);
                }, CONFIRM_INTERVAL_MS);
            }
        });
    }

    private void started(int gen, StartListener listener, List<String> notices, String transport) {
        state = transport.equals("PAUSED_PLAYBACK") ? State.PAUSED : transport.equals("TRANSITIONING") ? State.BUFFERING : State.PLAYING;
        startedAt = System.currentTimeMillis();
        listener.onStarted(notices);
        notifyChanged();
        fetchVolume(gen);
        App.post(poll, POLL_MS);
        long target = video.position();
        if (target > 3000 && target != C.TIME_UNSET) {
            // Seek right after Play is commonly rejected while the TV is
            // still buffering; wait, retry, and never treat seek failure as
            // cast failure (that used to leave both sides playing).
            App.post(() -> {
                if (gen == generation && isActive()) initialSeek(gen, target, 0);
            }, 800);
        }
    }

    private void initialSeek(int gen, long target, int attempt) {
        executeSeek(target, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                positionMs = target;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                if (gen != generation || !isActive()) return;
                if (attempt + 1 < SEEK_ATTEMPTS) App.post(() -> {
                    if (gen == generation && isActive()) initialSeek(gen, target, attempt + 1);
                }, SEEK_RETRY_MS);
                else if (!seekNoticeShown) {
                    seekNoticeShown = true;
                    notifyError(ResUtil.getString(R.string.cast_seek_failed));
                }
            }
        });
    }

    private void failStart(StartListener listener, String message) {
        cleanup();
        listener.onFailed(DLNACast.message(message));
        notifyChanged();
    }

    /** Cancels a start still in flight (dialog closed/rotated): stop the TV best-effort, drop late replies. */
    public void cancelStart() {
        if (state != State.STARTING) return;
        generation++;
        if (pending != null) pending.cancel();
        if (control != null && avt != null) DLNACast.execute(control, avt, "Stop", null, 3000, ignore());
        cleanup();
        notifyChanged();
    }

    public void pause() {
        if (!isActive() || state == State.PAUSED) return;
        DLNACast.execute(control, avt, "Pause", null, DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                state = State.PAUSED;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                notifyError(message);
            }
        });
    }

    public void resume() {
        if (!isActive() || state == State.PLAYING) return;
        DLNACast.execute(control, avt, "Play", Map.of("Speed", "1"), DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                state = State.PLAYING;
                stoppedPolls = 0;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                notifyError(message);
            }
        });
    }

    public void seekTo(long targetMs) {
        if (!isActive() || targetMs < 0) return;
        executeSeek(targetMs, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                positionMs = targetMs;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                notifyError(ResUtil.getString(R.string.cast_seek_failed));
            }
        });
    }

    private void executeSeek(long targetMs, DLNACast.Result result) {
        DLNACast.execute(control, avt, "Seek",
                Map.of("Unit", "REL_TIME", "Target", DLNACast.formatMs(targetMs)),
                DLNACast.ACTION_TIMEOUT_MS, result);
    }

    public void setVolume(int value) {
        if (!isActive() || rendering == null) return;
        int clamped = Math.max(0, Math.min(100, value));
        DLNACast.execute(control, rendering, "SetVolume",
                Map.of("Channel", "Master", "DesiredVolume", DLNACast.volumeInput(clamped)),
                DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
                    @Override
                    public void success(ActionInvocation i) {
                        volume = clamped;
                        notifyChanged();
                    }

                    @Override
                    public void failure(String message) {
                        notifyError(message);
                    }
                });
    }

    private void fetchVolume(int gen) {
        if (rendering == null) return;
        DLNACast.execute(control, rendering, "GetVolume", Map.of("Channel", "Master"), 5000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation) return;
                try {
                    volume = Math.max(0, Math.min(100, Integer.parseInt(DLNACast.output(i, "CurrentVolume").trim())));
                    notifyChanged();
                } catch (NumberFormatException ignored) {
                }
            }

            @Override
            public void failure(String message) {
            }
        });
    }

    /** User stops casting from the phone; local playback resumes at the TV position. */
    public void stop() {
        if (!isActive()) return;
        long position = positionMs;
        generation++;
        App.removeCallbacks(poll);
        if (pending != null) pending.cancel();
        if (control != null && avt != null) DLNACast.execute(control, avt, "Stop", null, 5000, ignore());
        cleanup();
        notifyEnded(true, position, null);
    }

    private void poll() {
        if (!isActive() || state == State.STARTING) return;
        int gen = generation;
        pollCount++;
        DLNACast.execute(control, avt, "GetTransportInfo", null, 5000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen == generation && isActive()) onTransport(DLNACast.output(i, "CurrentTransportState"));
            }

            @Override
            public void failure(String message) {
            }
        });
        DLNACast.execute(control, avt, "GetPositionInfo", null, 5000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || !isActive()) return;
                long rel = DLNACast.parseTime(DLNACast.output(i, "RelTime"));
                long track = DLNACast.parseTime(DLNACast.output(i, "TrackDuration"));
                if (rel >= 0) positionMs = rel;
                if (track > 0) durationMs = track;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
            }
        });
        if (pollCount % 5 == 0) fetchVolume(gen);
        App.post(poll, POLL_MS);
    }

    private void onTransport(String transport) {
        if (transport.equals("PLAYING")) {
            state = State.PLAYING;
            stoppedPolls = 0;
        } else if (transport.equals("PAUSED_PLAYBACK") || transport.equals("PAUSED_RECORDING")) {
            state = State.PAUSED;
            stoppedPolls = 0;
        } else if (transport.equals("TRANSITIONING")) {
            if (state != State.PAUSED) state = State.BUFFERING;
            stoppedPolls = 0;
        } else if (transport.equals("STOPPED") || transport.equals("NO_MEDIA_PRESENT")) {
            // Grace period: right after start some TVs report STOPPED
            // while still loading. Two stopped polls after that mean the
            // TV gave up or was stopped on the TV side.
            if (System.currentTimeMillis() - startedAt > 8000 && ++stoppedPolls >= 2) {
                boolean finished = durationMs > 0 && positionMs >= durationMs - 5000;
                long position = positionMs;
                generation++;
                App.removeCallbacks(poll);
                cleanup();
                notifyEnded(!finished, position,
                        ResUtil.getString(finished ? R.string.cast_ended : R.string.cast_stopped_tv));
                return;
            }
        }
        notifyChanged();
    }

    private void cleanup() {
        App.removeCallbacks(poll);
        if (proxyUrl != null) CastProxy.unregister(proxyUrl);
        if (subtitleProxyUrl != null) CastProxy.unregister(subtitleProxyUrl);
        proxyUrl = null;
        subtitleProxyUrl = null;
        if (keepAlive) {
            Source.get().releaseKeepAlive();
            Server.get().releaseKeepAlive();
        }
        keepAlive = false;
        state = State.IDLE;
        device = null;
        video = null;
        effectiveUrl = null;
        control = null;
        avt = null;
        rendering = null;
        pending = null;
        DLNACastManager.get().releaseSession();
    }

    private DLNACast.Result ignore() {
        return new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
            }

            @Override
            public void failure(String message) {
            }
        };
    }

    private void notifyChanged() {
        for (Listener listener : listeners) listener.onSessionChanged();
    }

    private void notifyEnded(boolean resumeLocal, long position, String message) {
        for (Listener listener : listeners) listener.onSessionEnded(resumeLocal, position, message);
        notifyChanged();
    }

    private void notifyError(String message) {
        String text = DLNACast.message(message);
        for (Listener listener : listeners) listener.onSessionError(text);
    }

    private static class Loader {
        static final DLNACastSession INSTANCE = new DLNACastSession();
    }
}
