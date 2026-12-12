package is.xyz.mpv;

import android.content.Context;
import android.graphics.Bitmap;
import android.view.Surface;

import androidx.annotation.NonNull;

/**
 * is.xyz.mpv 封装 —— JNI 桥接，符号与 libplayer.so / libmpv.so 严格对齐。
 * 注意：native 方法签名不可随意改动，否则会 No implementation found。
 */
@SuppressWarnings("unused")
public class MPVLib {

    // 静态块自动加载 so：先 mpv 后 player（顺序不能反）
    static {
        String[] libs = {"mpv", "player"};
        for (String lib : libs) {
            try {
                android.util.Log.e("MPV", "正在加载: " + lib);
                System.loadLibrary(lib);
                android.util.Log.e("MPV", "加载成功: " + lib);
            } catch (Throwable t) {
                android.util.Log.e("MPV", "加载失败: " + lib, t);
            }
        }
    }

    // ===== 生命周期 =====
    public static native void create(Context appctx);
    public static native void init();
    public static native void destroy();

    // ===== Surface =====
    public static native void attachSurface(Surface surface);
    public static native void detachSurface();

    // ===== 命令 / 选项 =====
    public static native void command(String[] cmd);
    public static native int setOptionString(String name, String value);

    // ===== 属性读写 =====
    public static native int getPropertyInt(String property);
    public static native void setPropertyInt(String property, int value);
    public static native Double getPropertyDouble(String property);
    public static native void setPropertyDouble(String property, double value);
    public static native Boolean getPropertyBoolean(String property);
    public static native void setPropertyBoolean(String property, boolean value);
    public static native String getPropertyString(String property);
    public static native int setPropertyString(String property, String value);
    public static native void observeProperty(String property, int format);

    // ===== 缩略图 =====
    public static native Bitmap grabThumbnail(int dimension);

    // ===== 事件观察者 =====
    private static final java.util.List<EventObserver> observers = new java.util.ArrayList<>();

    public static void addObserver(EventObserver o) {
        synchronized (observers) { observers.add(o); }
    }
    public static void removeObserver(EventObserver o) {
        synchronized (observers) { observers.remove(o); }
    }

    // 以下由 native 层回调，分发给所有 observer（方法名/签名固定，勿改）
    @SuppressWarnings("unused")
    public static void eventProperty(@NonNull String property) {
        synchronized (observers) { for (EventObserver o : observers) o.eventProperty(property); }
    }
    @SuppressWarnings("unused")
    public static void eventProperty(@NonNull String property, long value) {
        synchronized (observers) { for (EventObserver o : observers) o.eventProperty(property, value); }
    }
    @SuppressWarnings("unused")
    public static void eventProperty(@NonNull String property, boolean value) {
        synchronized (observers) { for (EventObserver o : observers) o.eventProperty(property, booleanToInt(value)); }
    }
    @SuppressWarnings("unused")
    public static void eventProperty(@NonNull String property, double value) {
        synchronized (observers) { for (EventObserver o : observers) o.eventProperty(property, value); }
    }
    @SuppressWarnings("unused")
    public static void eventProperty(@NonNull String property, @NonNull String value) {
        synchronized (observers) { for (EventObserver o : observers) o.eventProperty(property, value); }
    }
    @SuppressWarnings("unused")
    public static void event(int eventId) {
        synchronized (observers) { for (EventObserver o : observers) o.event(eventId); }
    }

    private static int booleanToInt(boolean b) { return b ? 1 : 0; }

    public interface EventObserver {
        void eventProperty(@NonNull String property);
        void eventProperty(@NonNull String property, long value);
        void eventProperty(@NonNull String property, boolean value);
        void eventProperty(@NonNull String property, double value);
        void eventProperty(@NonNull String property, @NonNull String value);
        void event(int eventId);
    }

    // ===== 常量 =====
    public static final class mpvFormat {
        public static final int MPV_FORMAT_NONE = 0;
        public static final int MPV_FORMAT_STRING = 1;
        public static final int MPV_FORMAT_OSD_STRING = 2;
        public static final int MPV_FORMAT_FLAG = 3;
        public static final int MPV_FORMAT_INT64 = 4;
        public static final int MPV_FORMAT_DOUBLE = 5;
        public static final int MPV_FORMAT_NODE = 6;
    }

    public static final class mpvEventId {
        public static final int MPV_EVENT_NONE = 0;
        public static final int MPV_EVENT_SHUTDOWN = 1;
        public static final int MPV_EVENT_LOG_MESSAGE = 2;
        public static final int MPV_EVENT_START_FILE = 6;
        public static final int MPV_EVENT_END_FILE = 7;
        public static final int MPV_EVENT_FILE_LOADED = 8;
        public static final int MPV_EVENT_VIDEO_RECONFIG = 17;
        public static final int MPV_EVENT_AUDIO_RECONFIG = 18;
        public static final int MPV_EVENT_SEEK = 20;
        public static final int MPV_EVENT_PLAYBACK_RESTART = 21;
        public static final int MPV_EVENT_PROPERTY_CHANGE = 22;
    }
}
