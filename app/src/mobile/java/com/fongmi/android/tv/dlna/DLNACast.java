package com.fongmi.android.tv.dlna;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.CastVideo;
import com.fongmi.android.tv.utils.ResUtil;

import org.jupnp.controlpoint.ActionCallback;
import org.jupnp.controlpoint.ControlPoint;
import org.jupnp.model.action.Action;
import org.jupnp.model.action.ActionArgumentValue;
import org.jupnp.model.action.ActionInvocation;
import org.jupnp.model.message.UpnpResponse;
import org.jupnp.model.meta.RemoteService;
import org.jupnp.model.types.UnsignedIntegerFourBytes;
import org.jupnp.model.types.UnsignedIntegerTwoBytes;
import org.jupnp.support.contentdirectory.DIDLParser;
import org.jupnp.support.model.DIDLContent;
import org.jupnp.support.model.ProtocolInfo;
import org.jupnp.support.model.Res;
import org.jupnp.support.model.item.VideoItem;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Low-level AVTransport/RenderingControl action execution for casting.
 * Every action gets a watchdog: a TV that never answers must surface as a
 * timeout instead of leaving the caller pending forever, and a late reply
 * after the timeout (or after cancellation) is dropped.
 */
public final class DLNACast {

    public static final long ACTION_TIMEOUT_MS = 10_000;

    private DLNACast() {
    }

    public interface Result {
        void success(ActionInvocation invocation);

        void failure(String message);
    }

    /** Handle for one in-flight action; cancel() drops its result. */
    public static final class Pending {
        private final AtomicBoolean done = new AtomicBoolean();
        private volatile Runnable watchdog;

        public void cancel() {
            done.set(true);
            Runnable w = watchdog;
            if (w != null) App.removeCallbacks(w);
        }

        boolean finish() {
            Runnable w = watchdog;
            if (w != null) App.removeCallbacks(w);
            return done.compareAndSet(false, true);
        }
    }

    public static Pending execute(ControlPoint control, RemoteService service, String actionName,
                                  Map<String, Object> inputs, long timeoutMs, Result result) {
        Pending pending = new Pending();
        Action<?> action = service == null ? null : service.getAction(actionName);
        if (control == null || action == null) {
            App.post(() -> {
                if (pending.finish()) result.failure(ResUtil.getString(R.string.device_offline));
            });
            return pending;
        }
        ActionInvocation invocation = new ActionInvocation(action);
        try {
            invocation.setInput("InstanceID", new UnsignedIntegerFourBytes(0));
            if (inputs != null) inputs.forEach(invocation::setInput);
        } catch (Exception e) {
            App.post(() -> {
                if (pending.finish()) result.failure(message(e.getMessage()));
            });
            return pending;
        }
        Runnable watchdog = () -> {
            if (pending.finish()) result.failure(ResUtil.getString(R.string.cast_timeout));
        };
        pending.watchdog = watchdog;
        App.post(watchdog, timeoutMs);
        try {
        control.execute(new ActionCallback(invocation) {
            @Override
            public void success(ActionInvocation i) {
                App.post(() -> {
                    if (pending.finish()) result.success(i);
                });
            }

            @Override
            public void failure(ActionInvocation i, UpnpResponse response, String msg) {
                App.post(() -> {
                    if (pending.finish()) result.failure(message(msg));
                });
            }
        });
        } catch (RuntimeException e) {
            // A synchronous throw from the UPnP stack must surface as a
            // failure callback, not crash the caller (dialog/session).
            App.post(() -> {
                if (pending.finish()) result.failure(message(e.getMessage()));
            });
        }
        return pending;
    }

    /** jUPnP failure messages are often null/empty; never surface silence. */
    public static String message(String msg) {
        return msg == null || msg.isBlank() ? ResUtil.getString(R.string.cast_failed) : msg.trim();
    }

    public static String output(ActionInvocation invocation, String name) {
        try {
            ActionArgumentValue value = invocation.getOutput(name);
            Object v = value == null ? null : value.getValue();
            return v == null ? "" : v.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static Object volumeInput(int volume) {
        return new UnsignedIntegerTwoBytes(Math.max(0, volume));
    }

    public static boolean hasAction(RemoteService service, String name) {
        try {
            return service != null && service.getAction(name) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Declared Volume range of the renderer (not every TV uses 0-100); defaults to 0-100. */
    public static int[] volumeRange(RemoteService rendering) {
        try {
            org.jupnp.model.meta.StateVariable<?> variable = rendering == null ? null : rendering.getStateVariable("Volume");
            org.jupnp.model.meta.StateVariableAllowedValueRange range = variable == null ? null : variable.getTypeDetails().getAllowedValueRange();
            if (range != null) {
                long min = range.getMinimum();
                long max = range.getMaximum();
                if (max > min) return new int[]{(int) Math.max(0, min), (int) Math.min(65535, max)};
            }
        } catch (RuntimeException ignored) {
        }
        return new int[]{0, 100};
    }

    public static String formatMs(long ms) {
        if (ms <= 0) return "00:00:00.000";
        long s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d:%02d.%03d", s / 3600, (s % 3600) / 60, s % 60, ms % 1000);
    }

    /** Parses DLNA REL_TIME / duration values ("H:MM:SS[.fff]", "NOT_IMPLEMENTED", …); -1 when unknown. */
    public static long parseTime(String value) {
        if (value == null) return -1;
        String[] parts = value.trim().split(":");
        if (parts.length != 3) return -1;
        try {
            double seconds = Double.parseDouble(parts[2]);
            return (Long.parseLong(parts[0]) * 3600 + Long.parseLong(parts[1]) * 60) * 1000 + Math.round(seconds * 1000);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * DIDL metadata for the renderer. protocolInfo carries the real mime
     * type (a hard-coded video/* makes some TVs refuse HLS/DASH), an
     * external subtitle is offered as a second res (best effort: DLNA has
     * no standard subtitle channel and many TVs ignore it).
     */
    public static String buildMetaData(CastVideo video, String effectiveUrl, String effectiveSubtitleUrl) {
        try {
            DIDLContent content = new DIDLContent();
            Res res = new Res(new ProtocolInfo(protocolInfo(video, effectiveUrl)), Math.max(0, video.size()), effectiveUrl);
            if (video.duration() > 0) res.setDuration(formatMs(video.duration()));
            VideoItem item = new VideoItem("0", "-1", video.name(), "", res);
            if (effectiveSubtitleUrl != null && !effectiveSubtitleUrl.isEmpty()) {
                item.addResource(new Res(new ProtocolInfo("http-get:*:" + subtitleMime(video) + ":*"), 0L, effectiveSubtitleUrl));
            }
            // Headers are deliberately NOT embedded in the DIDL description:
            // they can carry Cookie/Authorization and DIDL travels in clear
            // text to (and is often logged by) the renderer. The phone-side
            // CastProxy is the only header path.
            content.addItem(item);
            return new DIDLParser().generate(content);
        } catch (Exception e) {
            return "";
        }
    }

    private static String subtitleMime(CastVideo video) {
        String mime = video.subtitleMime();
        if (mime != null && mime.contains("/")) return mime.split(";")[0].trim();
        String path = video.subtitleUrl().split("[?#]")[0].toLowerCase(Locale.US);
        if (path.endsWith(".vtt")) return "text/vtt";
        if (path.endsWith(".ass") || path.endsWith(".ssa")) return "text/x-ssa";
        return "text/srt";
    }

    public static String mimeType(CastVideo video, String url) {
        // The URL extension wins over the declared format: sources often
        // mislabel format (e.g. an .mpd declared video/mp4), and a wrong
        // mime makes TVs refuse the stream outright.
        String path = url == null ? "" : url.split("[?#]")[0].toLowerCase(Locale.US);
        if (path.endsWith(".m3u8") || path.endsWith(".m3u")) return "application/vnd.apple.mpegurl";
        if (path.endsWith(".mpd")) return "application/dash+xml";
        if (path.endsWith(".mp4") || path.endsWith(".m4v")) return "video/mp4";
        if (path.endsWith(".mkv")) return "video/x-matroska";
        if (path.endsWith(".webm")) return "video/webm";
        if (path.endsWith(".avi")) return "video/x-msvideo";
        if (path.endsWith(".mov")) return "video/quicktime";
        if (path.endsWith(".flv")) return "video/x-flv";
        if (path.endsWith(".ts") || path.endsWith(".m2ts")) return "video/mp2t";
        if (path.endsWith(".mp3")) return "audio/mpeg";
        if (path.endsWith(".m4a") || path.endsWith(".aac")) return "audio/mp4";
        if (path.endsWith(".flac")) return "audio/flac";
        String format = video == null ? null : video.format();
        if (format != null && format.contains("/")) return format.split(";")[0].trim().toLowerCase(Locale.US);
        return "video/*";
    }

    public static boolean isDash(CastVideo video, String url) {
        return "application/dash+xml".equals(mimeType(video, url));
    }

    public static boolean isHls(CastVideo video, String url) {
        return "application/vnd.apple.mpegurl".equals(mimeType(video, url));
    }

    private static String protocolInfo(CastVideo video, String url) {
        // OP digits are time-seek/range support. Claiming range support for
        // HLS/DASH/live makes some TVs issue Range requests the playlist
        // endpoint cannot honour and then refuse to play.
        String op = video.live() || isHls(video, url) || isDash(video, url) ? "00" : "11";
        return "http-get:*:" + mimeType(video, url) + ":DLNA.ORG_OP=" + op + ";DLNA.ORG_CI=0";
    }
}
