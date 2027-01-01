package com.fongmi.android.tv.dlna;

import android.content.Context;

import androidx.media3.common.C;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.CastVideo;
import com.fongmi.android.tv.bean.Device;
import com.fongmi.android.tv.player.PlayerManager;
import com.fongmi.android.tv.player.extractor.Source;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.server.process.CastProxy;
import com.fongmi.android.tv.service.PlaybackService;
import com.fongmi.android.tv.utils.ResUtil;

import org.jupnp.controlpoint.ControlPoint;
import org.jupnp.model.action.ActionInvocation;
import org.jupnp.model.meta.RemoteService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * One DLNA cast session: start handshake with playback confirmation,
 * delayed initial seek, then a control channel (pause/resume/stop/seek/
 * volume) kept in sync by polling GetTransportInfo/GetPositionInfo.
 * Singleton because the session outlives the dialogs that display it.
 *
 * Every callback is generation-guarded, control actions are optimistic
 * with latest-wins sequencing, polling is strictly sequential with an
 * offline verdict, and the session itself (not whichever dialog happens
 * to be open) resumes local playback when it ends.
 */
public class DLNACastSession {

    public enum State {IDLE, STARTING, PLAYING, PAUSED, BUFFERING, ENDED}

    public interface StartListener {
        void onStarted(List<String> notices);

        void onFailed(String message);
    }

    public interface Listener {
        void onSessionChanged();

        /** Session over; local resume has already been handled by the session. */
        void onSessionEnded(boolean resumeLocal, long positionMs, String message);

        void onSessionError(String message);
    }

    /** How a finished session ended, for a dialog that (re)opens after the fact. */
    public record Ended(boolean resumeLocal, long positionMs, String message, long at) {
    }

    private static final long POLL_MS = 2000;
    private static final long CONFIRM_DEADLINE_MS = 25_000;
    private static final long CONFIRM_INTERVAL_MS = 800;
    private static final int SEEK_ATTEMPTS = 3;
    private static final long SEEK_RETRY_MS = 1500;
    private static final int POLL_FAILURE_LIMIT = 4;
    private static final long STOPPED_GRACE_MS = 20_000;
    private static final long CONTROL_STOPPED_SHIELD_MS = 15_000;

    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final Runnable poll = this::poll;

    private State state = State.IDLE;
    private Device device;
    private CastVideo video;
    private String proxyUrl;
    private String subtitleProxyUrl;
    private ControlPoint control;
    private RemoteService avt;
    private RemoteService rendering;
    private DLNACast.Pending pending;
    private DLNACast.Pending controlPending;
    private DLNACast.Pending volumePending;
    private int generation;
    private int controlSeq;
    private int volumeSeq;
    private int userControlSeq;
    private long positionMs;
    private long durationMs;
    private long positionUpdatedAt;
    private int volume = -1;
    private int volumeMin;
    private int volumeMax = 100;
    private boolean sourceKeepAlive;
    private boolean serverKeepAlive;
    private boolean seekNoticeShown;
    private boolean playSent;
    private boolean desiredPaused;
    private boolean transportSupported = true;
    private boolean positionSupported = true;
    private long startedAt;
    private long lastControlAt;
    private long seekSuppressUntil;
    private long estimateBasePosition;
    private long estimateBaseAt;
    private int stoppedPolls;
    private long stoppedSince;
    private int pollFailures;
    private int pollCount;
    private boolean pollInFlight;
    private boolean stopping;
    private Ended lastEnded;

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
        return rendering != null && DLNACast.hasAction(rendering, "SetVolume");
    }

    public boolean hasPauseControl() {
        return DLNACast.hasAction(avt, "Pause");
    }

    public boolean hasSeekControl() {
        return DLNACast.hasAction(avt, "Seek");
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** Returns and clears the last ended record (dialog reopened/rotated after the session ended). */
    public Ended consumeEnded() {
        Ended ended = lastEnded;
        lastEnded = null;
        return ended;
    }

    public void start(Context context, Device target, CastVideo castVideo, StartListener listener) {
        if (isActive()) {
            listener.onFailed(ResUtil.getString(R.string.cast_failed));
            return;
        }
        if (castVideo.drm()) {
            listener.onFailed(ResUtil.getString(R.string.cast_drm_unsupported));
            return;
        }
        if (castVideo.url() == null || castVideo.url().isEmpty()
                || castVideo.url().startsWith("file") || castVideo.url().contains("127.0.0.1")) {
            // No LAN address to rewrite to: handing the TV a loopback/file
            // URL would fail silently on the TV side.
            listener.onFailed(ResUtil.getString(R.string.device_offline));
            return;
        }
        int gen = ++generation;
        lastEnded = null;
        boolean acquired = false;
        try {
            DLNACastManager manager = DLNACastManager.get();
            manager.acquireSession(context);
            acquired = true;
            control = manager.getControlPoint();
            avt = manager.findAVTransport(target);
            rendering = manager.findRenderingControl(target);
            if (control == null || avt == null) {
                cleanup();
                listener.onFailed(ResUtil.getString(R.string.device_offline));
                return;
            }
            device = target;
            video = castVideo;
            state = State.STARTING;
            positionMs = castVideo.live() || castVideo.position() == C.TIME_UNSET ? 0 : Math.max(0, castVideo.position());
            durationMs = castVideo.live() || castVideo.duration() == C.TIME_UNSET ? 0 : Math.max(0, castVideo.duration());
            positionUpdatedAt = System.currentTimeMillis();
            volume = -1;
            int[] range = DLNACast.volumeRange(rendering);
            volumeMin = range[0];
            volumeMax = range[1];
            stoppedPolls = 0;
            stoppedSince = 0;
            pollFailures = 0;
            pollCount = 0;
            pollInFlight = false;
            stopping = false;
            playSent = false;
            desiredPaused = false;
            controlSeq = 0;
            userControlSeq = 0;
            lastControlAt = 0;
            seekSuppressUntil = 0;
            seekNoticeShown = false;
            transportSupported = DLNACast.hasAction(avt, "GetTransportInfo");
            positionSupported = DLNACast.hasAction(avt, "GetPositionInfo");
            PlayerManager.setCastActive(true);
            List<String> notices = new ArrayList<>();
            String effectiveUrl = prepareUrl(castVideo, manager.findDeviceIp(target), notices);
            // Only a local stream needs the extractor (magnet/thunder task)
            // held; a proxied remote stream must not keep an old local
            // download running. The server is held whenever the TV fetches
            // anything from this phone.
            if (castVideo.isLocal() || castVideo.subtitleIsLocal()) {
                Source.get().acquireKeepAlive();
                sourceKeepAlive = true;
            }
            if (castVideo.isLocal() || castVideo.subtitleIsLocal() || proxyUrl != null || subtitleProxyUrl != null) {
                Server.get().acquireKeepAlive();
                serverKeepAlive = true;
            }
            if (!castVideo.subtitleUrl().isEmpty()) notices.add(ResUtil.getString(R.string.cast_subtitle_notice));
            if (castVideo.danmaku()) notices.add(ResUtil.getString(R.string.cast_danmaku_notice));
            if (Math.abs(castVideo.speed() - 1f) > 0.01f) notices.add(ResUtil.getString(R.string.cast_speed_notice));
            notifyChanged();
            pending = DLNACast.execute(control, avt, "SetAVTransportURI",
                    Map.of("CurrentURI", effectiveUrl, "CurrentURIMetaData",
                            DLNACast.buildMetaData(castVideo, effectiveUrl,
                                    subtitleProxyUrl != null ? subtitleProxyUrl : castVideo.subtitleUrl())),
                    DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
                        @Override
                        public void success(ActionInvocation i) {
                            if (gen == generation && state == State.STARTING) play(gen, listener, notices);
                        }

                        @Override
                        public void failure(String message) {
                            if (gen == generation && state == State.STARTING) failStart(listener, message);
                        }
                    });
        } catch (RuntimeException e) {
            // prepare/register/acquire must not leak holds or a stuck
            // STARTING session with a pending dialog.
            if (gen == generation) {
                if (acquired) cleanup();
                listener.onFailed(DLNACast.message(e.getMessage()));
                notifyChanged();
            }
        }
    }

    private String prepareUrl(CastVideo castVideo, String tvIp, List<String> notices) {
        proxyUrl = null;
        subtitleProxyUrl = null;
        String effective = castVideo.url();
        boolean dash = DLNACast.isDash(castVideo, castVideo.url());
        if (!castVideo.headers().isEmpty() && !castVideo.isLocal()) {
            if (dash) {
                notices.add(ResUtil.getString(R.string.cast_headers_not_carried));
            } else {
                proxyUrl = CastProxy.register(castVideo.url(), castVideo.headers(), tvIp);
                if (proxyUrl == null) notices.add(ResUtil.getString(R.string.cast_headers_not_carried));
                else effective = proxyUrl;
            }
        }
        // The subtitle is proxied whenever it needs headers or is local,
        // independent of whether the main stream went through the proxy.
        if (!castVideo.subtitleUrl().isEmpty()
                && (!castVideo.headers().isEmpty() || castVideo.subtitleIsLocal())) {
            subtitleProxyUrl = CastProxy.register(castVideo.subtitleUrl(), castVideo.headers(), tvIp);
        }
        return effective;
    }

    private void play(int gen, StartListener listener, List<String> notices) {
        playSent = true;
        pending = DLNACast.execute(control, avt, "Play", Map.of("Speed", "1"), DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen == generation && state == State.STARTING) confirm(gen, listener, notices, System.currentTimeMillis() + CONFIRM_DEADLINE_MS);
            }

            @Override
            public void failure(String message) {
                if (gen == generation && state == State.STARTING) failStart(listener, message);
            }
        });
    }

    /**
     * Play being accepted is not playback. Confirm via GetTransportInfo
     * (falling back to GetPositionInfo) within a bounded deadline; a slow
     * TV reporting STOPPED/TRANSITIONING while loading is waited out, and
     * persistent silence is a failure, never assumed PLAYING.
     */
    private void confirm(int gen, StartListener listener, List<String> notices, long deadline) {
        if (!transportSupported && !positionSupported) {
            // The TV exposes no state query at all; Play success is all
            // there is. Polling degrades to position estimation and the
            // user stop path.
            started(gen, listener, notices, "PLAYING");
            return;
        }
        String action = transportSupported ? "GetTransportInfo" : "GetPositionInfo";
        pending = DLNACast.execute(control, avt, action, null, 3000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || state != State.STARTING) return;
                if (!transportSupported) {
                    applyPosition(i);
                    started(gen, listener, notices, "PLAYING");
                    return;
                }
                String transport = normalize(DLNACast.output(i, "CurrentTransportState"));
                if (transport.equals("PLAYING") || transport.equals("PAUSED_PLAYBACK")) {
                    started(gen, listener, notices, transport);
                } else if (System.currentTimeMillis() >= deadline) {
                    if (transport.equals("TRANSITIONING")) started(gen, listener, notices, transport);
                    else failStart(listener, ResUtil.getString(R.string.cast_failed));
                } else {
                    App.post(() -> {
                        if (gen == generation && state == State.STARTING) confirm(gen, listener, notices, deadline);
                    }, CONFIRM_INTERVAL_MS);
                }
            }

            @Override
            public void failure(String message) {
                if (gen != generation || state != State.STARTING) return;
                if (System.currentTimeMillis() >= deadline) {
                    failStart(listener, ResUtil.getString(R.string.cast_timeout));
                } else {
                    App.post(() -> {
                        if (gen == generation && state == State.STARTING) confirm(gen, listener, notices, deadline);
                    }, CONFIRM_INTERVAL_MS);
                }
            }
        });
    }

    private void started(int gen, StartListener listener, List<String> notices, String transport) {
        if (gen != generation) return;
        state = transport.equals("PAUSED_PLAYBACK") ? State.PAUSED
                : transport.equals("TRANSITIONING") ? State.BUFFERING : State.PLAYING;
        desiredPaused = state == State.PAUSED;
        startedAt = System.currentTimeMillis();
        estimateBasePosition = positionMs;
        estimateBaseAt = startedAt;
        listener.onStarted(notices);
        notifyChanged();
        fetchVolume(gen);
        App.post(poll, POLL_MS);
        long target = video == null ? 0 : video.position();
        if (!video.live() && target > 3000 && target != C.TIME_UNSET) {
            App.post(() -> {
                if (gen == generation && isActive() && userControlSeq == 0) initialSeek(gen, target, 0);
            }, 800);
        }
    }

    private void initialSeek(int gen, long target, int attempt) {
        // Any user control (seek/pause/resume) cancels the initial seek:
        // it must never drag the user back to the cast point.
        if (gen != generation || !isActive() || userControlSeq > 0 || desiredPaused) return;
        if (positionSupported && positionUpdatedAt > startedAt && Math.abs(positionMs - target) <= 5000) return;
        controlPending = executeSeek(target, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || !isActive() || userControlSeq > 0) return;
                positionMs = target;
                positionUpdatedAt = System.currentTimeMillis();
                estimateBasePosition = target;
                estimateBaseAt = positionUpdatedAt;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                if (gen != generation || !isActive() || userControlSeq > 0) return;
                if (attempt + 1 < SEEK_ATTEMPTS) App.post(() -> initialSeek(gen, target, attempt + 1), SEEK_RETRY_MS);
                else if (!seekNoticeShown) {
                    seekNoticeShown = true;
                    notifyError(ResUtil.getString(R.string.cast_seek_failed));
                }
            }
        });
    }

    private void failStart(StartListener listener, String message) {
        // SetURI/Play may have reached the TV even though we call this a
        // failure: stop it (with detached retries) or both sides play.
        stopTvDetached(control, avt, device, generation);
        cleanup();
        listener.onFailed(DLNACast.message(message));
        notifyChanged();
    }

    /** Cancels a start still in flight (dialog closed/rotated): stop the TV, drop late replies. */
    public void cancelStart() {
        if (state != State.STARTING) return;
        generation++;
        if (pending != null) pending.cancel();
        stopTvDetached(control, avt, device, generation);
        cleanup();
        notifyChanged();
    }

    /**
     * Best-effort Stop with retries, detached from the session. Retries
     * stop as soon as a new session for the same TV is active, so a late
     * retry can never kill a fresh cast. A Play that only executes after
     * its watchdog timed out is caught by the later retries.
     */
    private void stopTvDetached(ControlPoint cp, RemoteService service, Device target, int ownerGen) {
        if (cp == null || service == null || !DLNACast.hasAction(service, "Stop")) return;
        String uuid = target == null ? "" : target.getUuid();
        stopTvAttempt(cp, service, uuid, ownerGen, 0);
    }

    private void stopTvAttempt(ControlPoint cp, RemoteService service, String uuid, int ownerGen, int attempt) {
        // Skip only when a *newer* session owns this TV; the ending
        // session itself (same generation) must still stop it.
        if (isActive() && generation != ownerGen && device != null && uuid.equals(device.getUuid())) return;
        DLNACast.execute(cp, service, "Stop", null, 3000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                // One delayed re-stop catches a Play that executed late.
                if (attempt == 0) App.post(() -> stopTvAttempt(cp, service, uuid, ownerGen, 2), 6000);
            }

            @Override
            public void failure(String message) {
                if (attempt < 2) App.post(() -> stopTvAttempt(cp, service, uuid, ownerGen, attempt + 1), attempt == 0 ? 1500 : 6000);
            }
        });
    }

    public void pause() {
        if (!isActive() || state == State.PAUSED || state == State.STARTING) return;
        if (!hasPauseControl()) {
            notifyError(ResUtil.getString(R.string.cast_pause_unsupported));
            return;
        }
        int gen = generation;
        int seq = ++controlSeq;
        userControlSeq++;
        State previous = state;
        desiredPaused = true;
        state = State.PAUSED;
        lastControlAt = System.currentTimeMillis();
        freezeEstimate();
        notifyChanged();
        if (controlPending != null) controlPending.cancel();
        controlPending = DLNACast.execute(control, avt, "Pause", null, DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || seq != controlSeq || !isActive()) return;
                state = State.PAUSED;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                if (gen != generation || seq != controlSeq || !isActive()) return;
                desiredPaused = false;
                state = previous;
                resumeEstimate();
                notifyError(message);
                notifyChanged();
            }
        });
    }

    public void resume() {
        if (!isActive() || state == State.PLAYING || state == State.STARTING) return;
        int gen = generation;
        int seq = ++controlSeq;
        userControlSeq++;
        State previous = state;
        desiredPaused = false;
        state = State.PLAYING;
        stoppedPolls = 0;
        stoppedSince = 0;
        lastControlAt = System.currentTimeMillis();
        resumeEstimate();
        notifyChanged();
        if (controlPending != null) controlPending.cancel();
        controlPending = DLNACast.execute(control, avt, "Play", Map.of("Speed", "1"), DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || seq != controlSeq || !isActive()) return;
                state = State.PLAYING;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                if (gen != generation || seq != controlSeq || !isActive()) return;
                desiredPaused = true;
                state = previous;
                freezeEstimate();
                notifyError(message);
                notifyChanged();
            }
        });
    }

    public void seekTo(long targetMs) {
        if (!isActive() || targetMs < 0 || state == State.STARTING) return;
        if (!hasSeekControl()) {
            notifyError(ResUtil.getString(R.string.cast_seek_unsupported));
            return;
        }
        int gen = generation;
        int seq = ++controlSeq;
        userControlSeq++;
        long previous = positionMs;
        positionMs = targetMs;
        positionUpdatedAt = System.currentTimeMillis();
        estimateBasePosition = targetMs;
        estimateBaseAt = positionUpdatedAt;
        lastControlAt = positionUpdatedAt;
        seekSuppressUntil = positionUpdatedAt + 4000;
        notifyChanged();
        if (controlPending != null) controlPending.cancel();
        controlPending = executeSeek(targetMs, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || seq != controlSeq || !isActive()) return;
                positionMs = targetMs;
                notifyChanged();
            }

            @Override
            public void failure(String message) {
                if (gen != generation || seq != controlSeq || !isActive()) return;
                positionMs = previous;
                seekSuppressUntil = 0;
                notifyError(ResUtil.getString(R.string.cast_seek_failed));
                notifyChanged();
            }
        });
    }

    private DLNACast.Pending executeSeek(long targetMs, DLNACast.Result result) {
        return DLNACast.execute(control, avt, "Seek",
                Map.of("Unit", "REL_TIME", "Target", DLNACast.formatMs(targetMs)),
                DLNACast.ACTION_TIMEOUT_MS, result);
    }

    public void setVolume(int value) {
        if (!isActive() || !hasVolumeControl()) return;
        int gen = generation;
        int seq = ++volumeSeq;
        int clamped = Math.max(0, Math.min(100, value));
        int previous = volume;
        volume = clamped;
        notifyChanged();
        int deviceValue = volumeMin + (int) Math.round((volumeMax - volumeMin) * clamped / 100.0);
        if (volumePending != null) volumePending.cancel();
        volumePending = DLNACast.execute(control, rendering, "SetVolume",
                Map.of("Channel", "Master", "DesiredVolume", DLNACast.volumeInput(deviceValue)),
                DLNACast.ACTION_TIMEOUT_MS, new DLNACast.Result() {
                    @Override
                    public void success(ActionInvocation i) {
                        if (gen != generation || seq != volumeSeq || !isActive()) return;
                        volume = clamped;
                        notifyChanged();
                    }

                    @Override
                    public void failure(String message) {
                        if (gen != generation || seq != volumeSeq || !isActive()) return;
                        volume = previous;
                        notifyError(message);
                        notifyChanged();
                    }
                });
    }

    private void fetchVolume(int gen) {
        if (rendering == null || !DLNACast.hasAction(rendering, "GetVolume")) return;
        DLNACast.execute(control, rendering, "GetVolume", Map.of("Channel", "Master"), 5000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation || !isActive()) return;
                try {
                    int raw = Integer.parseInt(DLNACast.output(i, "CurrentVolume").trim());
                    volume = volumeMax > volumeMin
                            ? Math.max(0, Math.min(100, (int) Math.round((raw - volumeMin) * 100.0 / (volumeMax - volumeMin))))
                            : Math.max(0, Math.min(100, raw));
                    notifyChanged();
                } catch (NumberFormatException ignored) {
                }
            }

            @Override
            public void failure(String message) {
                // Retried by polling; the slider stays enabled meanwhile.
            }
        });
    }

    /** User stops casting from the phone; local playback resumes at the TV's fresh position. */
    public void stop() {
        if (!isActive() || stopping) return;
        stopping = true;
        int gen = generation;
        App.removeCallbacks(poll);
        if (pending != null) pending.cancel();
        if (controlPending != null) controlPending.cancel();
        if (state == State.STARTING || !positionSupported) {
            stopAndEnd(gen, positionMs);
            return;
        }
        // Fresh position first: the polled value can be seconds stale.
        DLNACast.execute(control, avt, "GetPositionInfo", null, 2000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen != generation) return;
                applyPosition(i);
                stopAndEnd(gen, positionMs);
            }

            @Override
            public void failure(String message) {
                if (gen != generation) return;
                stopAndEnd(gen, positionMs);
            }
        });
    }

    private void stopAndEnd(int gen, long position) {
        ControlPoint cp = control;
        RemoteService service = avt;
        Device target = device;
        if (cp == null || service == null || !DLNACast.hasAction(service, "Stop")) {
            endSession(gen, true, position, ResUtil.getString(R.string.cast_stop_unconfirmed));
            return;
        }
        DLNACast.execute(cp, service, "Stop", null, 3000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen == generation) endSession(gen, true, position, null);
            }

            @Override
            public void failure(String message) {
                if (gen != generation) return;
                DLNACast.execute(cp, service, "Stop", null, 3000, new DLNACast.Result() {
                    @Override
                    public void success(ActionInvocation i2) {
                        if (gen == generation) endSession(gen, true, position, null);
                    }

                    @Override
                    public void failure(String message2) {
                        if (gen != generation) return;
                        // TV may still be playing: keep retrying detached
                        // and tell the user instead of silently double-playing.
                        stopTvDetached(cp, service, target, gen);
                        endSession(gen, true, position, ResUtil.getString(R.string.cast_stop_unconfirmed));
                    }
                });
            }
        });
    }

    private void poll() {
        if (!isActive() || state == State.STARTING || stopping) return;
        if (pollInFlight) {
            // Strictly sequential: a slow TV must not accumulate overlapping
            // polls whose stale replies overwrite newer state.
            App.post(poll, POLL_MS);
            return;
        }
        pollInFlight = true;
        int gen = generation;
        pollCount++;
        if (transportSupported) {
            DLNACast.execute(control, avt, "GetTransportInfo", null, 4000, new DLNACast.Result() {
                @Override
                public void success(ActionInvocation i) {
                    if (gen != generation || !isActive()) {
                        // 旧代次回调不得清新会话的在途标记（会致重叠轮询）
                        if (gen == generation) pollInFlight = false;
                        return;
                    }
                    pollFailures = 0;
                    onTransport(normalize(DLNACast.output(i, "CurrentTransportState")), gen);
                    if (gen == generation && isActive()) pollPosition(gen, false);
                    else pollInFlight = false;
                }

                @Override
                public void failure(String message) {
                    if (gen != generation || !isActive()) {
                        // 旧代次回调不得清新会话的在途标记（会致重叠轮询）
                        if (gen == generation) pollInFlight = false;
                        return;
                    }
                    if (positionSupported) pollPosition(gen, true);
                    else onPollFailure(gen);
                }
            });
        } else if (positionSupported) {
            pollPosition(gen, false);
        } else {
            pollInFlight = false;
            updateEstimate();
            notifyChanged();
            App.post(poll, POLL_MS);
        }
        if (pollCount % 5 == 0) fetchVolume(gen);
    }

    private void pollPosition(int gen, boolean transportFailed) {
        if (!positionSupported) {
            pollInFlight = false;
            updateEstimate();
            notifyChanged();
            App.post(poll, POLL_MS);
            return;
        }
        DLNACast.execute(control, avt, "GetPositionInfo", null, 4000, new DLNACast.Result() {
            @Override
            public void success(ActionInvocation i) {
                if (gen == generation) pollInFlight = false;
                if (gen != generation || !isActive()) return;
                pollFailures = 0;
                if (System.currentTimeMillis() >= seekSuppressUntil) applyPosition(i);
                notifyChanged();
                App.post(poll, POLL_MS);
            }

            @Override
            public void failure(String message) {
                if (gen == generation) pollInFlight = false;
                if (gen != generation || !isActive()) return;
                if (!transportFailed) {
                    // Transport answered this round; position alone
                    // failing is not offline.
                    updateEstimate();
                    notifyChanged();
                    App.post(poll, POLL_MS);
                } else {
                    onPollFailure(gen);
                }
            }
        });
    }

    private void onPollFailure(int gen) {
        pollInFlight = false;
        if (gen != generation || !isActive()) return;
        pollFailures++;
        rebind();
        if (pollFailures >= POLL_FAILURE_LIMIT) {
            // TV powered off / off the network: end the session and give
            // playback back to the phone instead of polling forever with
            // local paused and proxy/keep-alive held.
            endSession(gen, true, positionMs, ResUtil.getString(R.string.cast_tv_offline));
            return;
        }
        App.post(poll, POLL_MS);
    }

    /** UPnP service may have restarted under us; re-resolve control/services by device. */
    private void rebind() {
        if (device == null) return;
        DLNACastManager manager = DLNACastManager.get();
        ControlPoint cp = manager.getControlPoint();
        RemoteService newAvt = manager.findAVTransport(device);
        if (cp != null && newAvt != null && (cp != control || newAvt != avt)) {
            control = cp;
            avt = newAvt;
            RemoteService newRendering = manager.findRenderingControl(device);
            if (newRendering != null) rendering = newRendering;
            transportSupported = DLNACast.hasAction(avt, "GetTransportInfo");
            positionSupported = DLNACast.hasAction(avt, "GetPositionInfo");
        }
    }

    private void onTransport(String transport, int gen) {
        switch (transport) {
            case "PLAYING" -> {
                if (!desiredPaused) state = State.PLAYING;
                stoppedPolls = 0;
                stoppedSince = 0;
            }
            case "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> {
                state = State.PAUSED;
                stoppedPolls = 0;
                stoppedSince = 0;
            }
            case "TRANSITIONING" -> {
                if (state != State.PAUSED) state = State.BUFFERING;
                stoppedPolls = 0;
                stoppedSince = 0;
            }
            case "STOPPED", "NO_MEDIA_PRESENT" -> {
                long now = System.currentTimeMillis();
                if (desiredPaused) {
                    // Some TVs report STOPPED for a paused stream.
                    state = State.PAUSED;
                    stoppedPolls = 0;
                    stoppedSince = 0;
                } else if (now - startedAt <= STOPPED_GRACE_MS || now - lastControlAt <= CONTROL_STOPPED_SHIELD_MS) {
                    // Still loading, or buffering after a seek/resume.
                    if (state == State.PLAYING) state = State.BUFFERING;
                } else {
                    if (stoppedSince == 0) stoppedSince = now;
                    if (++stoppedPolls >= 3 && now - stoppedSince >= 4000) {
                        boolean fresh = now - positionUpdatedAt <= POLL_MS * 3;
                        boolean finished = fresh && durationMs > 0 && positionMs >= durationMs - 3000;
                        endSession(gen, !finished, positionMs,
                                ResUtil.getString(finished ? R.string.cast_ended : R.string.cast_stopped_tv));
                        return;
                    }
                    state = State.BUFFERING;
                }
            }
            default -> {
                // Unknown/empty state: keep current, do not guess.
            }
        }
        notifyChanged();
    }

    private void applyPosition(ActionInvocation i) {
        long rel = DLNACast.parseTime(DLNACast.output(i, "RelTime"));
        long track = DLNACast.parseTime(DLNACast.output(i, "TrackDuration"));
        if (rel >= 0) {
            positionMs = rel;
            positionUpdatedAt = System.currentTimeMillis();
            estimateBasePosition = rel;
            estimateBaseAt = positionUpdatedAt;
        }
        if (track > 0 && (video == null || !video.live())) durationMs = track;
    }

    private void freezeEstimate() {
        updateEstimate();
        estimateBasePosition = positionMs;
        estimateBaseAt = System.currentTimeMillis();
    }

    private void resumeEstimate() {
        estimateBasePosition = positionMs;
        estimateBaseAt = System.currentTimeMillis();
    }

    /** Position estimate for TVs without GetPositionInfo, so stop/resume is not stuck at the cast point. */
    private void updateEstimate() {
        if (positionSupported) return;
        if (state == State.PLAYING && estimateBaseAt > 0) {
            long estimated = estimateBasePosition + (System.currentTimeMillis() - estimateBaseAt);
            if (durationMs > 0) estimated = Math.min(estimated, durationMs);
            positionMs = Math.max(0, estimated);
        }
    }

    private static String normalize(String transport) {
        return transport == null ? "" : transport.trim().toUpperCase(Locale.US);
    }

    /**
     * Ends the session: resume local playback first (while keep-alives and
     * the service are still intact), then release everything, then notify.
     * Runs regardless of which dialog is open, so closing the control
     * dialog never strands local playback.
     */
    private void endSession(int gen, boolean resumeLocal, long position, String message) {
        if (gen != generation) return;
        generation++;
        App.removeCallbacks(poll);
        CastVideo endedVideo = video;
        if (resumeLocal && endedVideo != null) resumeLocalPlayback(endedVideo, position);
        lastEnded = new Ended(resumeLocal, position, message, System.currentTimeMillis());
        cleanup();
        notifyEnded(resumeLocal, position, message);
    }

    private void resumeLocalPlayback(CastVideo endedVideo, long position) {
        PlaybackService service = Server.get().getService();
        PlayerManager player = service == null ? null : service.player();
        if (player == null || player.isReleased() || player.isEmpty()) return;
        // Compare against the player's own URL, not the LAN-transformed
        // one handed to the TV (local/magnet/file streams never matched).
        if (endedVideo.originalUrl() != null && !endedVideo.originalUrl().equals(player.getUrl())) return;
        boolean foreground = App.activity() != null;
        player.resumeFromCast(position, endedVideo.live(), endedVideo.wasPlaying(), foreground);
    }

    private void cleanup() {
        App.removeCallbacks(poll);
        // 在途控制动作一并取消：离线/结束清理后不得仍在电视上执行旧指令
        if (pending != null) pending.cancel();
        if (controlPending != null) controlPending.cancel();
        if (volumePending != null) volumePending.cancel();
        volumePending = null;
        PlayerManager.setCastActive(false);
        if (proxyUrl != null) CastProxy.unregister(proxyUrl);
        if (subtitleProxyUrl != null) CastProxy.unregister(subtitleProxyUrl);
        proxyUrl = null;
        subtitleProxyUrl = null;
        if (sourceKeepAlive) Source.get().releaseKeepAlive();
        if (serverKeepAlive) Server.get().releaseKeepAlive();
        sourceKeepAlive = false;
        serverKeepAlive = false;
        state = state == State.IDLE ? State.IDLE : State.ENDED;
        device = null;
        video = null;
        control = null;
        avt = null;
        rendering = null;
        pending = null;
        controlPending = null;
        pollInFlight = false;
        stopping = false;
        desiredPaused = false;
        DLNACastManager.get().releaseSession();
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
