package com.fongmi.android.tv.ui.custom;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.util.Util;
import androidx.media3.ui.DefaultTimeBar;
import androidx.media3.ui.TimeBar;

import java.util.Formatter;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * 播放进度条（应用本地实现）：位置文本 + DefaultTimeBar + 时长文本，
 * 子视图 id 沿用官方 exo_position/exo_progress/exo_duration。绑定 Player 后周期刷新进度；
 * setDurationSupplier 可覆盖时长来源（网页播放场景）。
 */
public class SeekBarView extends LinearLayout implements TimeBar.OnScrubListener {

    private static final long UPDATE_INTERVAL_MS = 500;

    private final TextView positionView;
    private final DefaultTimeBar timeBar;
    private final TextView durationView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final StringBuilder formatBuilder = new StringBuilder();
    private final Formatter formatter = new Formatter(formatBuilder, Locale.getDefault());

    @Nullable private Player player;
    @Nullable private Supplier<Long> durationSupplier;
    private boolean scrubbing;
    private boolean started;

    private final Runnable updater = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            if (started) handler.postDelayed(this, UPDATE_INTERVAL_MS);
        }
    };

    public SeekBarView(Context context) {
        this(context, null);
    }

    public SeekBarView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SeekBarView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        float density = context.getResources().getDisplayMetrics().density;
        positionView = createLabel(context, androidx.media3.ui.R.id.exo_position);
        durationView = createLabel(context, androidx.media3.ui.R.id.exo_duration);
        timeBar = new DefaultTimeBar(context, null);
        timeBar.setId(androidx.media3.ui.R.id.exo_progress);
        timeBar.setFocusable(true);
        LayoutParams barParams = new LayoutParams(0, Math.round(32 * density), 1f);
        barParams.leftMargin = Math.round(8 * density);
        barParams.rightMargin = Math.round(8 * density);
        addView(positionView);
        addView(timeBar, barParams);
        addView(durationView);
        timeBar.addListener(this);
        updateProgress();
    }

    private static TextView createLabel(Context context, int id) {
        TextView view = new TextView(context);
        view.setId(id);
        view.setTextColor(Color.WHITE);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        view.setText("00:00");
        return view;
    }

    public void setPlayer(@Nullable Player player) {
        this.player = player;
        updateProgress();
    }

    @Nullable
    public Player getPlayer() {
        return player;
    }

    public DefaultTimeBar getTimeBar() {
        return timeBar;
    }

    public void setDurationSupplier(@Nullable Supplier<Long> supplier) {
        durationSupplier = supplier;
        updateProgress();
    }

    @Override
    public void onScrubStart(TimeBar bar, long position) {
        scrubbing = true;
    }

    @Override
    public void onScrubMove(TimeBar bar, long position) {
        scrubbing = true;
        positionView.setText(format(position));
    }

    @Override
    public void onScrubStop(TimeBar bar, long position, boolean canceled) {
        scrubbing = false;
        // 拖动结束必须真正 seek（原实现只复位标志，进度条拖了等于没拖）
        if (!canceled && player != null && player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) player.seekTo(position);
        updateProgress();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        started = true;
        handler.removeCallbacks(updater);
        handler.post(updater);
    }

    @Override
    protected void onDetachedFromWindow() {
        started = false;
        handler.removeCallbacks(updater);
        super.onDetachedFromWindow();
    }

    private void updateProgress() {
        if (scrubbing) return;
        long duration = resolveDuration();
        long position = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        long buffered = player == null ? 0 : Math.max(0, player.getBufferedPosition());
        if (duration != C.TIME_UNSET && duration > 0) {
            timeBar.setDuration(duration);
            timeBar.setPosition(Math.min(position, duration));
            timeBar.setBufferedPosition(Math.min(buffered, duration));
            durationView.setText(format(duration));
        } else {
            timeBar.setDuration(0);
            timeBar.setPosition(0);
            timeBar.setBufferedPosition(0);
            durationView.setText(format(0));
        }
        positionView.setText(format(position));
    }

    private long resolveDuration() {
        if (durationSupplier != null) {
            Long supplied = durationSupplier.get();
            if (supplied != null) return supplied;
        }
        return player == null ? C.TIME_UNSET : player.getDuration();
    }

    private String format(long timeMs) {
        return Util.getStringForTime(formatBuilder, formatter, Math.max(0, timeMs));
    }
}
