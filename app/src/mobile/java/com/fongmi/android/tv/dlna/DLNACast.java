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
import org.jupnp.support.model.DIDLObject;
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
        return new UnsignedIntegerTwoBytes(Math.max(0, Math.min(100, volume)));
    }

    public static String formatMs(long ms) {
        if (ms <= 0) return "00:00:00";
        long s = ms / 1000;
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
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
     * no standard subtitle channel and many TVs ignore it), and the header
     * JSON stays in description for renderers that understand it — the
     * reliable header path is the phone-side CastProxy, not this field.
     */
    public static String buildMetaData(CastVideo video, String effectiveUrl, String effectiveSubtitleUrl) {
        try {
            DIDLContent content = new DIDLContent();
            Res res = new Res(new ProtocolInfo(protocolInfo(video, effectiveUrl)), 0L, effectiveUrl);
            if (video.duration() > 0) res.setDuration(formatMs(video.duration()));
            VideoItem item = new VideoItem("0", "-1", video.name(), "", res);
            if (effectiveSubtitleUrl != null && !effectiveSubtitleUrl.isEmpty()) {
                item.addResource(new Res(new ProtocolInfo("http-get:*:" + subtitleMime(video) + ":*"), 0L, effectiveSubtitleUrl));
            }
            if (!video.headers().isEmpty()) item.addProperty(new DIDLObject.Property.DC.DESCRIPTION(App.gson().toJson(video.headers())));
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
        String format = video.format();
        if (format != null && format.contains("/")) return format.split(";")[0].trim();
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
        return "video/*";
    }

    private static String protocolInfo(CastVideo video, String url) {
        return "http-get:*:" + mimeType(video, url) + ":DLNA.ORG_OP=01;DLNA.ORG_CI=0";
    }
}
