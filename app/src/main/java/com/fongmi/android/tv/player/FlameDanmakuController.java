package com.fongmi.android.tv.player;

import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;
import androidx.media3.common.Player;
import androidx.media3.ui.PlayerView;

import com.fongmi.android.tv.setting.DanmakuOptions;
import com.github.catvod.net.OkHttp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import master.flame.danmaku.controller.DrawHandler;
import master.flame.danmaku.danmaku.model.BaseDanmaku;
import master.flame.danmaku.danmaku.model.DanmakuTimer;
import master.flame.danmaku.danmaku.model.IDrawingCache;
import master.flame.danmaku.danmaku.model.android.DanmakuContext;
import master.flame.danmaku.ui.widget.DanmakuView;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 弹幕渲染控制器（DanmakuFlameMaster 实现）。
 * 点播弹幕：按 Uri 拉取内容 → FlameDanmakuParser.parseContent 解析 → DanmakuView 渲染，
 * 播放/暂停/进度与 Player 同步；直播弹幕经 post() 实时添加；sendNow() 为用户发送弹幕。
 * DanmakuOptions 中滚动区域/行距/间隔、投影样式细节、彩色/渐变颜色模式在
 * DanmakuFlameMaster 无一一对应能力，映射为最接近行为（见 createContext 与报告）。
 */
public final class FlameDanmakuController {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private DanmakuView view;
    private Player player;
    private DanmakuContext context;
    private DanmakuOptions options = DanmakuOptions.DEFAULT;
    private OkHttpClient client;
    private Uri source;
    private boolean enabled = true;
    private boolean prepared;
    private boolean closed;
    private int generation;
    private List<DanmakuItem> items = List.of();

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            syncPlayState();
        }

        @Override
        public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
            syncPlayState();
        }

        @Override
        public void onPositionDiscontinuity(Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
            if (view != null && prepared) view.seekTo(newPosition.positionMs);
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) syncPlayState();
        }
    };

    private final DrawHandler.Callback drawCallback = new DrawHandler.Callback() {
        @Override
        public void prepared() {
            prepared = true;
            if (view == null) return;
            view.start(player == null ? 0 : Math.max(0, player.getCurrentPosition()));
            syncPlayState();
            if (!enabled) view.hide();
        }

        @Override
        public void startProgress(long startTime) {
        }

        @Override
        public void updateTimer(DanmakuTimer timer) {
        }

        @Override
        public void danmakuShown(BaseDanmaku danmaku) {
        }

        @Override
        public void drawingFinished() {
        }
    };

    public void bind(PlayerView playerView, DanmakuView danmakuView) {
        if (closed) return;
        if (view != danmakuView) {
            releaseView();
            view = danmakuView;
            view.setCallback(drawCallback);
            view.enableDanmakuDrawingCache(true);
            if (!enabled) view.hide();
            prepared = false;
        }
        Player current = playerView.getPlayer();
        if (player != current) {
            if (player != null) player.removeListener(playerListener);
            player = current;
            if (player != null) player.addListener(playerListener);
        }
        if (source != null && !prepared) load(source, generation);
    }

    public void setOkHttpClient(OkHttpClient client) {
        this.client = client;
    }

    public void setConfig(DanmakuOptions config) {
        if (closed || config == null) return;
        options = config;
        if (view != null && prepared) prepare(items);
    }

    public DanmakuOptions getConfig() {
        return options;
    }

    public void setEnabled(boolean enabled) {
        if (closed || this.enabled == enabled) return;
        this.enabled = enabled;
        if (view == null) return;
        if (enabled) {
            view.show();
            syncPlayState();
        } else {
            view.hide();
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setDataSource(@Nullable Uri uri) {
        if (closed) return;
        if (uri == null ? source == null : uri.equals(source)) {
            if (uri != null && view != null && !prepared) load(uri, generation);
            return;
        }
        source = uri;
        int token = ++generation;
        items = List.of();
        prepared = false;
        if (uri == null) {
            clearView();
            return;
        }
        if (view != null) load(uri, token);
    }

    public List<DanmakuItem> getItems() {
        return items;
    }

    /** 直播弹幕入口（LiveDanmaku 的 emit）。 */
    public void post(DanmakuItem item) {
        if (closed || item == null) return;
        main.post(() -> addItem(item, 100));
    }

    /** 用户即时发送的弹幕。 */
    public void sendNow(String text) {
        if (closed || text == null || text.isBlank()) return;
        post(new DanmakuItem(text, 0, DanmakuItem.TYPE_SCROLL, Color.WHITE, 0, null));
    }

    public void close() {
        if (closed) return;
        closed = true;
        generation++;
        executor.shutdownNow();
        main.removeCallbacksAndMessages(null);
        if (player != null) player.removeListener(playerListener);
        player = null;
        releaseView();
    }

    private void releaseView() {
        prepared = false;
        context = null;
        if (view != null) {
            view.release();
            view = null;
        }
    }

    private void clearView() {
        prepared = false;
        if (view != null) {
            view.removeAllDanmakus(true);
            view.hide();
        }
    }

    private void load(Uri uri, int token) {
        executor.execute(() -> {
            List<DanmakuItem> loaded = fetch(uri);
            main.post(() -> {
                if (closed || token != generation || view == null) return;
                items = loaded;
                prepare(loaded);
            });
        });
    }

    private List<DanmakuItem> fetch(Uri uri) {
        try {
            OkHttpClient httpClient = client != null ? client : OkHttp.player();
            Request request = new Request.Builder().url(uri.toString()).build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful() || response.body() == null) return List.of();
                return FlameDanmakuParser.parseContent(response.body().string());
            }
        } catch (Exception e) {
            return List.of();
        }
    }

    private void prepare(List<DanmakuItem> data) {
        if (view == null || closed) return;
        prepared = false;
        context = createContext(options);
        view.prepare(new FlameDanmakuParser(data, options), context);
        if (enabled) view.show();
        else view.hide();
    }

    private void addItem(DanmakuItem item, long delayMs) {
        if (view == null || context == null || !enabled) return;
        if (!isVisible(item.type())) return;
        BaseDanmaku danmaku = context.mDanmakuFactory.createDanmaku(item.type(), context);
        if (danmaku == null) return;
        danmaku.text = item.text();
        danmaku.setTime(view.getCurrentTime() + delayMs + options.timeOffsetMs);
        float density = view.getContext().getResources().getDisplayMetrics().density;
        danmaku.textSize = (item.size() > 0 ? item.size() : 25f) * Math.max(0.1f, density - 0.6f) * options.textScale;
        danmaku.textColor = item.color();
        danmaku.priority = 0;
        danmaku.isLive = true;
        view.addDanmaku(danmaku);
    }

    private boolean isVisible(int type) {
        return switch (type) {
            case DanmakuItem.TYPE_SCROLL -> options.showScroll;
            case DanmakuItem.TYPE_BOTTOM -> options.showBottom;
            case DanmakuItem.TYPE_TOP -> options.showTop;
            case DanmakuItem.TYPE_REVERSE -> options.showReverse;
            default -> true;
        };
    }

    private void syncPlayState() {
        if (view == null || !prepared) return;
        if (player != null && player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_ENDED) view.resume();
        else view.pause();
    }

    private static DanmakuContext createContext(DanmakuOptions options) {
        DanmakuContext context = DanmakuContext.create();
        Typeface typeface = options.typeface;
        if (options.textBold) typeface = Typeface.create(typeface == null ? Typeface.DEFAULT : typeface, Typeface.BOLD);
        if (typeface != null) context.setTypeface(typeface);
        switch (options.styleMode) {
            case DanmakuOptions.STYLE_NONE -> context.setDanmakuStyle(IDrawingCache.STYLE_NONE, 0f);
            case DanmakuOptions.STYLE_SHADOW -> context.setDanmakuStyle(IDrawingCache.STYLE_SHADOW, Math.max(0f, (1f - options.shadowTransparency) * 4f));
            case DanmakuOptions.STYLE_PROJECTION -> context.setDanmakuStyle(IDrawingCache.STYLE_PROJECTION, Math.max(1f, options.projectionOffsetXMultiplier * 100f), Math.max(1f, options.projectionOffsetYMultiplier * 100f), Math.max(0f, (1f - options.projectionTransparency) * 255f));
            default -> context.setDanmakuStyle(IDrawingCache.STYLE_STROKE, Math.max(1f, options.strokeWidthMultiplier * 25f));
        }
        context.setScaleTextSize(options.textScale);
        context.setDanmakuTransparency(1f - options.transparency);
        context.setScrollSpeedFactor(Math.clamp(8000f / Math.max(1, options.durationMs), 0.2f, 4f));
        Map<Integer, Integer> lines = new HashMap<>();
        if (options.maxScrollLines > 0) lines.put(BaseDanmaku.TYPE_SCROLL_RL, options.maxScrollLines);
        if (options.maxTopLines > 0) lines.put(BaseDanmaku.TYPE_FIX_TOP, options.maxTopLines);
        if (options.maxBottomLines > 0) lines.put(BaseDanmaku.TYPE_FIX_BOTTOM, options.maxBottomLines);
        if (!lines.isEmpty()) context.setMaximumLines(lines);
        context.setDuplicateMergingEnabled(false);
        return context;
    }
}
